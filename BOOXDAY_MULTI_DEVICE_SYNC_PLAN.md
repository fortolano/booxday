# BooxDay Multi-Device Synchronization Architecture and Implementation Plan

**Status:** Approved Architecture & Implementation Blueprint  
**Target Codebase:** BooxDay (`com.boox.day`, Room DB v35 → v36, `minSdk 29`, `targetSdk 35`, `compileSdk 36`)  
**Scope:** Serverless, offline-first, incremental bidirectional multi-device synchronization across BOOX e-ink devices over Google Drive, Personal OneDrive, and WebDAV/Nextcloud.

---

## 1. Executive Summary & Approved Architectural Decisions

BooxDay is a free, open-source, zero-server daily planner for Onyx BOOX e-ink devices. Users increasingly move across multiple BOOX devices with very different screen sizes and display technologies—for example, a **BOOX Go 10.3 Gen II** (10.3" monochrome), **BOOX Note Mini C** (7.8" Kaleido 3 colour), **BOOX Go 6 Gen II** (6" monochrome), and **BOOX Palma 3** (6.13" 1:2 portrait handheld).

This plan defines a **purpose-built, serverless multi-device synchronization engine** using an **append-only per-device operation log + content-addressed media blob store** running behind a unified `SyncTransport` abstraction over the user's own cloud storage. It requires **no dedicated backend server, no user accounts, no subscription, and no Google OAuth re-verification**, while remaining strictly separate from BooxDay's snapshot backup/restore system.

### 1.1 Owner-Approved Decisions

| # | Decision Area | Approved Choice | Key Rationale |
|---|---|---|---|
| **D1** | Cloud folder layout & Google Drive scope | **Visible universal `BooxDay/` folder** with **`Backup/`** and **`Sync/`** subfolders, using existing `drive.file` scope on Google Drive (plus `Apps/BooxDay/{Backup,Sync}` on Personal OneDrive and `<base>/BooxDay/{Backup,Sync}` on WebDAV), with **per-device writer subfolders** `Sync/ops/<deviceId>/` and **canonical device-independent data** (no resized per-device document copies). | Zero new Google OAuth consent or review; clean user-visible organization across all three clouds; single-writer-per-folder eliminates Google Drive API v3 concurrency races without multiplying cloud storage by device count. Legacy backups remain restorable. |
| **D2** | Cross-screen handwriting geometry | **Memos:** keep natural 1:1 physical scale + existing two-finger panning & Page Map (`MemoNavigator`/`MemoViewport`), fixing image/PDF backgrounds to follow authoring page width. **Tasks:** scale handwritten task ink uniformly per row on ingest to fit each device's row height and drawable width. | Modern BOOX screens (Go 10.3, Note Mini C, Go 6, Palma 3, Note Max) share ~300 ppi physical density, so 1:1 Memo pixels preserve readable physical handwriting size without shrinking Go 10.3 ink to 44% on Palma 3. Tasks rows have no horizontal pan and varying control-column widths, so row-relative uniform scaling prevents clipping and hidden ink. |
| **D3** | Supported v1 transports | **Google Drive + Personal OneDrive + WebDAV/Nextcloud** all in v1 behind one `SyncTransport` interface. | Covers Google users, personal Microsoft users, and privacy-focused/self-hosted Nextcloud/WebDAV users (reusing already-bundled `dav4jvm:2.2.1` + `AccountSecretStore` + TLS pinning). |
| **D4** | Encryption model for v1 | **Standard HTTPS in transit + cloud-provider encryption at rest** for zero-friction onboarding, with a versioned `encryption: "none"` envelope header ready for optional passphrase E2EE in a future release. | Matches existing Drive/OneDrive backup UX (sign in on second BOOX → enable Sync → data arrives) while avoiding wire-format breaks if passphrase E2EE is added later. |

### 1.2 Architectural Answer to Folder & Per-Device Subfolder Design (D1 Deep-Dive)

Two separate design questions exist inside `BooxDay/Sync/`:

1. **Should `Sync/` have per-device subfolders for write isolation? — YES (`Sync/ops/<deviceId>/` + `Sync/devices/<deviceId>.json`).**
   - **Verified Google Drive API v3 constraint:** Drive v3 dropped `etag` from the `File` resource and ignores HTTP `If-Match` headers on `files.update`, and natively allows duplicate filenames in the same folder. Any design where two BOOX tablets update the same shared file (e.g., `days/2026-12-05.json`) suffers silent last-write-wins overwrites or duplicate-file splits.
   - **Single-Writer Invariant:** Assigning each device its own append-only op folder (`Sync/ops/<deviceId>/`) and its own status descriptor (`Sync/devices/<deviceId>.json`) guarantees that **no two devices ever modify the same file** on Google Drive, OneDrive, or WebDAV. Every device appends immutable gzipped op batches to its own folder and reads every peer's folder incrementally (`seq > lastAppliedSeq[peerId]`).

2. **Should `Sync/` store per-device resized or display-adapted copies of documents? — NO.**
   - **Why canonical single-representation sync is strictly superior across Go 10.3, Note Mini C, Go 6, and Palma 3:**
     - **Zero N× storage/bandwidth multiplication:** Storing resized copies for 4 devices multiplies uploads, downloads, cloud quota, and battery drain by 4×, and breaks when adding a new device model (e.g., Note Max).
     - **Zero progressive coordinate drift:** BooxDay's `EncodePolyline.encode()` (`data/db/EncodePolyline.kt:22`) truncates coordinates toward zero by up to `0.01 px` per round-trip, and `TasksInkLayout.rescaleAll()` (`editor/utils/TasksInkLayout.kt:79-92`) destructively rewrites Y without X. Re-uploading rescaled copies across devices causes cumulative distortion.
     - **Full colour & pen fidelity across monochrome and Kaleido 3:** BooxDay already stores 32-bit ARGB colours (`Stroke.color`, `TextAnnotation.textColor`), `Pen` enum (8 pen types), and full `SB1` pressure/tilt/delta-time data regardless of screen colour capability. Monochrome BOOX devices render colour strokes cleanly in grayscale/dithered black dots (`useMarkerDots()`) without altering stored ARGB values—so colour ink drawn on a Note Mini C survives intact through a Go 10.3 or Palma 3 and returns to the Note Mini C in full colour.
     - **Display hardware differences are strictly runtime-local:** `SWEpdcManager` (Go 10.3, Go 6) vs. `HWEpdcManager` FPGA (`vendor.onyx.htcon` on Note Air 6C) and refresh modes affect live `DrawCanvas` rendering only, never persisted stroke data.
     - **One-time ingest transform (immutable strokes):** Because strokes in BooxDay are immutable once written (erasing deletes old stroke UUIDs and inserts new replacement UUIDs via `StrokeDao.replaceOnPage`), only the **authoring device** ever uploads a stroke's canonical wire payload. Receiving devices project Task strokes once on ingest into local canvas coordinates and never re-upload unmodified remote strokes.

---

## 2. Existing Codebase Architecture & Audit Findings

All paths are relative to `app/src/main/java/com/boox/day/` unless prefixed with repo root.

### 2.1 Database Structure (Room v35, 32 Entities + 1 FTS4 Virtual Table)

Database file: `context.filesDir/booxdaydb/app_database` (`data/dbUtils.kt:24-30`, `data/db/Db.kt:101-107, 308-309`). Schemas exported to `app/schemas/com.boox.day.data.db.AppDatabase/`. Public baseline is DB v25; no destructive fallback exists in any build (`Db.kt:357-359`).

#### Complete Sync Classification of All 32 Room Tables + Virtual Table + Disk Files + Preferences

| Tier | Table / Storage | Primary Key & Unique Constraints | Timestamps | Sync Treatment |
|---|---|---|---|---|
| **Tier 1: Synced Core Data** | `DayPage` (`data/db/DayPage.kt:24-31`) | PK `date` (`yyyy-MM-dd`); `pageIds: List<String>` (JSON) | `createdAt`, `updatedAt` (`Date`) | Synced with ordered-set merge + blank auto-page deduplication (`openPageId` kept device-local) |
| **Tier 1** | `Page` (`data/db/Page.kt:33-41`) | PK `id` (UUID); FK CASCADE `Folder`, `Notebook` | `createdAt`, `updatedAt` (`Date`) | Synced (`scroll` device-local; `linkedEventId` exported as portable `linkedEventRef`; adds nullable `authorCanvasWidth/Height/Dpi`) |
| **Tier 1** | `Stroke` (`data/db/Stroke.kt:31-53`) | PK `id` (UUID); FK CASCADE `Page` | `createdAt`, `updatedAt` (`Date`) | Synced as OR-Set (add UUID / tombstone UUID) using compact native `SB1` binary bytes + authoring geometry |
| **Tier 1** | `text_annotations` (`data/db/TextAnnotation.kt:25-61`) | PK `id` (UUID); FK CASCADE `Page` | `createdAt`, `updatedAt` (`Date`) | Synced with HLC entity/field merge + tombstone |
| **Tier 1** | `Image` (`data/db/Image.kt:27-45`) + `filesDir/booxdaydb/images/` | PK `id` (UUID); FK CASCADE `Page` | `createdAt`, `updatedAt` (`Date`) | Row synced + app-owned file synced as content-addressed blob `blobs/<sha256>.bin` |
| **Tier 1** | Custom backgrounds in `filesDir/booxdaydb/backgrounds/` (`data/dbUtils.kt:50-66`) | Referenced by `Page.background` / `Notebook.defaultBackground` | File mtime | App-owned background files synced as `blobs/<sha256>.bin` + remapped on target device |
| **Tier 1** | `Attachment` (`data/db/Attachment.kt:30-48`) | PK `id` (UUID); FK CASCADE `Page` | `createdAt`, `updatedAt` (`Date`) | Metadata row synced (`displayName`, `fileType`, placement, `filePath`); external `/sdcard` target file NOT uploaded (UI indicates unavailable if path absent on peer device) |
| **Tier 1** | `Folder` (`data/db/Folder.kt:24-34`), `Notebook` (`data/db/Notebook.kt:27-46`) | PK `id` (UUID); self/parent FK CASCADE | `createdAt`, `updatedAt` (`Date`) | Synced (ordered-set merge on `Notebook.pageIds`; `openPageId` device-local) |
| **Tier 1** | `task` (`data/db/Task.kt:81-136`) | PK `id` (NanoId); **UNIQUE `(dayDate, taskPageIndex, rowIndex)`**; **UNIQUE `(dayDate, templateId)`**; FK CASCADE `Page` | `createdAt`, `updatedAt` (`Date`) | Synced via stable logical `syncTaskId` decoupled from transient slot row + row-normalized stroke projection + slot collision auto-displacement |
| **Tier 1** | `recurring_task_template` (`RecurringTaskTemplate.kt:16-31`), `recurring_task_exception` (`RecurringTaskException.kt:25-32`) | PK `id` (NanoId); exception **UNIQUE `(templateId, occurrenceDate)`** | `createdAt`, `updatedAt` (`Long`) | Synced; materialized occurrences use deterministic logical key `rec:<templateId>:<dayDate>` |
| **Tier 1** | `local_calendars` (`LocalCalendar.kt:33-40`) | PK `id` (UUID); `isDefault` | `createdAt` (`Long`) | Synced with canonical `isDefault = true` mapping (prevents duplicate "Default" calendars across devices) |
| **Tier 1** | `local_events` (**local-only subset**, `LocalEvent.kt:53-95`) | PK `id` (UUID); UNIQUE `googleEventId` | `createdAt`, `updatedAt` (`Long`) | **ONLY rows where `providerId == "LOCAL" && !syncEnabled && providerEventId == null && googleEventId == null`** |
| **Tier 1 (interop)** | `task_sync_link` (`data/db/TaskSync.kt:46-83`) | PK `taskId`; UNIQUE `(provider, accountEmail, serverUrl, listId, remoteId)` | `syncedAt` (`Long`) | Travels atomically with its logical task (`syncTaskId`) to prevent duplicate external TaskSync creates across tablets |
| **Tier 1 (portable subset)** | `Kv` (`data/db/Kv.kt:32-36`) | PK `key` | Per-payload / HLC | Sync ONLY portable fields of `APP_SETTINGS` + `AI_PREFERENCES` + `memo_action_items` (see §5.4). Never sync raw `Kv` table! |
| **Tier 1 (optional cost-saver)** | `unified_ocr_page`, `unified_ocr_text` (`UnifiedOcr.kt`, **`MEMO`/`TASK` only**) | PK `{sourceType}_{sourceId}_{pageId}` | `sourceModifiedAt`, `updatedAt` (`Long`) | Optional Phase 5 optimization: sync `MEMO`/`TASK` OCR text so Device B avoids paying OpenRouter again to OCR the same memo page; triggers auto-populate `unified_ocr_text_fts` |
| **Tier 2: Externally Synced (NEVER Sync via BooxDay)** | `calendar_events`, `connected_accounts`, `calendar_selections`, `caldav_account`, `caldav_calendar`, `caldav_resource`, `caldav_task_file`, `task_sync_outbox`, `task_sync_list`, AND `local_events` rows with `providerId != "LOCAL" \|\| syncEnabled \|\| providerEventId != null \|\| googleEventId != null` | Provider IDs / per-device `accountId` | `syncedAt` / `lastSyncAt` | **Strictly excluded.** Google Calendar, Outlook, CalDAV, Google Tasks, and Microsoft To Do already sync directly to each tablet. |
| **Tier 3: Device-Local Derived Caches** | `unified_ocr_text_fts` (FTS4), `boox_note_index`, `boox_note_links` *(manual links optional future phase)*, `boox_note_semantic_aggregate`, `summary_cache`, `entity_cooccurrence`, `user_activity_pattern`, `filesDir/pages/previews/*`, `PageDataManager` caches | Various | Various | **Excluded.** Rebuilt locally from synced data + local `.ksync` BOOX Notes. |
| **Tier 4: Device-Local Secrets, Geometry & Prefs** | `AppSettings.tasksInkCanvasHeight`, `tasksInkTopOffset`, `syncMode`, `driveBackupEnabled`, `sleepScreenAgendaEnabled`, `dailyNotesEnabled`, `tasksFeedEnabled`, `lastLocalBackupTime`, `showWelcome`, `setupChecklist`, `lastStartDayReviewDay`, `lastActiveTab`, `ocrSettings` quotas; `UserApiKeyStore` (OpenRouter key), `AccountSecretStore` (CalDAV passwords), `boox_day_google_auth`, `outlook_accounts`, MSAL cache, `task_sync`, `export_folders`, `daily_notes`, `sleep_agenda`, `memo_viewport`, `tasks_pagination`, `boox_freeze_tip`, `my_day_widget`, `crash/`, `filesDir/shared/` | Device-scoped | N/A | **Strictly device-local.** Never transmitted; sync identity prefs excluded from Android Auto Backup (`backup_rules.xml` & `data_extraction_rules.xml`). |

### 2.2 Why Existing Backup / Export / Import Cannot Be Adapted for Multi-Device Sync

1. **Destructive whole-table replacement:** `ImportService` (`sync/ImportService.kt:324-330`) runs `DELETE FROM <table>` and bulk inserts; concurrent edits on a second tablet are wiped out, and deletions cannot be tracked without tombstones.
2. **Process kill for cache invalidation:** `PostRestore.invalidateCachesAndRestart()` (`sync/PostRestore.kt:17-42`) deletes all previews and calls `Runtime.getRuntime().exit(0)`. Background sync cannot kill the app while the user is reading or writing.
3. **Full-database transfer & lock overhead:** `ExportService` (`sync/ExportService.kt:100-297`) holds a single Room `withTransaction` lock while converting binary `SB1` strokes into verbose `pointsJson` text for the entire database.
4. **Device-local pollution:** `ExportService` exports all `Kv` rows raw (including `tasksInkCanvasHeight`, `tasksInkTopOffset`, and `BooxNoteIndexer` scan timestamps) and exports `local_events` containing per-device `ConnectedAccountEntity.id` nanoids, while omitting `filesDir/booxdaydb/backgrounds/`.
5. **Backup independence violation:** Syncing by overwriting backups turns accidental deletion on one tablet into permanent backup destruction.

### 2.3 Confirmed Existing Bugs & Architectural Hazards Relevant to Multi-Device Sync

The codebase audit identified **7 concrete issues** that directly impact cloud sync reliability and must be addressed in Phase 0 (Prerequisite Fixes):

1. **Google Drive single-account fragility (`sync/GoogleAuthManager.kt:184-194, 279-300`):** `getDriveCredential()`, `hasDriveScope()`, and `isSignedIn()` rely on `GoogleSignIn.getLastSignedInAccount(context)`. Adding a second Google Calendar account calls `googleSignInClient.signOut()` (`GoogleAuthManager.kt:236-242`), which silently breaks or switches Drive backup to another account. **Fix:** persist an explicit account email for Drive Backup and Drive Sync and authenticate via `GoogleAccountCredential.usingOAuth2(context, listOf(DriveScopes.DRIVE_FILE))` with `selectedAccount = Account(email, "com.google")`, matching `GoogleCalendarProvider` and `GoogleTasksAuth`.
2. **Google account removal revokes Drive & Tasks tokens (`sync/provider/GoogleCalendarProvider.kt:239-249`):** Removing the last Google calendar account calls `authManager.revokeAccess()`, globally revoking Drive and Tasks tokens even while Drive Backup, Multi-Device Sync, or Task Sync still uses that Google account. **Fix:** check active Drive Backup, Multi-Device Sync, and Google Tasks bindings before revoking (mirroring `OutlookCalendarProvider.removeAccount()` at `OutlookCalendarProvider.kt:250-255`).
3. **Outlook background workers never initialize MSAL (`sync/BackgroundSyncWorker.kt:54`, `sync/SyncWorker.kt:65-75`, `sync/outlook/OutlookAuthManager.kt:63`):** `MultiAccountSyncManager.create()` creates a fresh `OutlookAuthManager` without calling `initialize()`, so `isAccountValid()` returns `false` and background Outlook calendar sync always reports `NotSignedIn`. **Fix:** call `outlookAuthManager.initialize()` inside background sync paths (matching `MicrosoftGraph.forAccount()`).
4. **Missing `pageDao().relinkEvent()` on event ID transitions (`sync/LocalEventService.kt:557-576, 710-721`, `viewmodel/EventsViewModel.kt:1361-1464`, `data/db/LocalEventRepository.kt:498-526`):** Uploading an offline `PENDING_CREATE` event or moving a cloud event to local does not relink `Page.linkedEventId`, stranding event memos.
5. **CalDAV `Page.linkedEventId` embeds device-local `accountId` (`sync/caldav/CalDavEvents.kt:52-57`):** CalDAV event IDs have format `"caldav:$accountId:${hrefHash(href)}[:$occurrence]"`, where `$accountId` is a random per-device nanoid. Syncing raw `linkedEventId` fails to resolve on peer devices. **Fix:** serialize a portable `linkedEventRef` (`{kind:"CALDAV", serverUrl, email, hrefHash, occurrence}`).
6. **Image/PDF backgrounds rescale to current `SCREEN_WIDTH` (`editor/drawing/backgrounds.kt:299-396`):** `drawBitmapToCanvas` rescales backgrounds to `min(SCREEN_WIDTH, SCREEN_HEIGHT)`, detaching ink from templates when opened on a different BOOX screen width. **Fix:** scale backgrounds to `page.authorCanvasWidth ?: min(SCREEN_WIDTH, SCREEN_HEIGHT)`.
7. **Unbounded manual backup ZIP leak & Android Auto Backup gaps:** `DataBackupDialog.kt:303-328` and `LocalBackupService.kt:84-98` never delete temp ZIPs from `filesDir/booxdaydb/backups/`; `backup_rules.xml` & `data_extraction_rules.xml` must exclude `device_sync.xml` (and `outlook_accounts.xml` / device-local geometry prefs) so Android device transfer never clones a `deviceId` or stale MSAL pointers. Also `DriveBackupService` lacks `nextPageToken` pagination (`DriveBackupService.kt:203, 533`), and `BackupArchive` flattens subfoldered images (`BackupArchive.kt:95-126`).

### 2.4 Reusable Existing Components

| Existing Component | Location | How Multi-Device Sync Reuses It |
|---|---|---|
| `SingleFlight<K, V>` | `sync/SingleFlight.kt:17-52` | Process-wide sync coalescing with `startedSince` freshness watermark |
| `MicrosoftGraph` | `sync/microsoft/MicrosoftGraph.kt` | Shared Graph client with `If-Match`, `@odata.nextLink`/`@odata.deltaLink`, 401 silent refresh + retry, `Retry-After` handling, resumable `uploadPiece` |
| `CalDavConnection` TLS/Auth stack | `sync/caldav/CalDavConnection.kt:94-122` | HTTPS-only OkHttp + `BasicDigestAuthHandler` + `PinningTrustManager` (`"Trust This Server"`) + `dav4jvm:2.2.1` for WebDAV transport |
| `AccountSecretStore` | `security/AccountSecretStore.kt:30-111` | Fail-closed Android Keystore AES-256-GCM encryption for WebDAV sync credentials |
| `TaskSyncWatcher` pattern | `tasksync/TaskSyncWatcher.kt:24-113` | Room `InvalidationTracker` + pen-quiet debounce (`DrawCanvas.isStylusActiveWithin(5_000L)`) |
| `PagePersistenceWriter` & `PagePersistenceGate` | `data/PagePersistenceWriter.kt`, `data/PagePersistenceGate.kt` | Serializing sync DB writes safely with editor saves and page deletion locks |
| `MemoViewport` & `MemoNavigator` | `editor/MemoViewport.kt`, `editor/MemoNavigator.kt` | Two-finger panning and Page Map for 1:1 Memo pages wider than Go 6 / Palma 3 viewports |
| `BooxFreezeTip` | `ui/dialogs/BooxFreezeTip.kt` | One-time BOOX app-freeze & Wi-Fi sleep guidance |
| `SettingsDialogsHost` & `UnifiedOverlayRegistry` | `ui/views/SettingsDialogsHost.kt`, `ui/UnifiedOverlayRegistry.kt` | E-ink `Popup` hosting and Onyx raw-pen blocking without inflating `MainScreen` method size |

---

## 3. Evaluation of Synchronization Architectures

| Criterion | A. Automated Backup/Restore Reuse | B. Shared Mutable Cloud Files (Per-Day JSON) | C. Append-Only Per-Device Op Log + Content-Addressed Blobs *(Recommended & Approved)* | D. Managed Cloud DB / BaaS (Firebase / Supabase) |
|---|---|---|---|---|
| **Infrastructure cost** | \$0 | \$0 | **\$0** | Recurring hosting / read-write billing (scales with stroke volume) |
| **Privacy alignment ("no server")** | Full | Full | **Full** | Violates BooxDay's zero-server privacy commitment |
| **Offline-first & concurrent edits** | Fails (full DB overwrite) | Fails on Drive v3 (no `If-Match`, silent overwrites, duplicate filenames) | **Native** (single-writer per file, CRDT/HLC merge, zero race conditions) | Strong (server-mediated) |
| **Incremental transfer size** | 5–100+ MB per sync | 100 KB–5 MB per edited day | **2–50 KB per edit batch** (gzipped `SB1` binary strokes) | Very small |
| **Google Drive v3 safety** | Poor | Unsafe (no `If-Match`) | **100% safe** (immutable files, no shared writers) | N/A |
| **OneDrive & WebDAV parity** | Partial | Complex per-provider locking | **Identical protocol** across Drive, OneDrive, and WebDAV | N/A |
| **Backup independence** | Violated | Separate | **Strictly separated** (`Backup/` vs `Sync/`) | Separate |
| **Live UX (no app restart)** | Requires process kill | Feasible | **Live safe reload** with stylus-idle guard | Live push (when not BOOX-frozen) |
| **BOOX frozen/Wi-Fi-sleep reality** | Poor | Polling on wake | **Optimized for wake/resume/pen-quiet** | FCM push still blocked when BOOX freezes app or turns Wi-Fi off |
| **Engineering complexity** | Low (but broken) | Medium (brittle races) | **Medium-High** (6 structured phases, fully testable offline via `FakeSyncTransport`) | Medium + permanent server ops |

**Verdict:** **Architecture C** behind a pluggable `SyncTransport` interface (supporting Google Drive, Personal OneDrive, and WebDAV/Nextcloud in v1) is the strongest design for BooxDay: zero ongoing cost, zero server trust, provably race-free on Google Drive API v3, compact binary stroke sync, and clean separation from backups.

---

## 4. Recommended Architecture & Synchronization Protocol

### 4.1 High-Level Component Architecture

```mermaid
flowchart TB
    subgraph Local["BooxDay Tablet (Room DB v36 + App Storage)"]
        UI["MainScreen / DrawCanvas / TasksOverlay"]
        PW["PagePersistenceWriter + PagePersistenceGate"]
        DB[("Room SQLite v36\n(Core Tables + Sync Tables)")]
        WATCH["DeviceSyncWatcher\n(InvalidationTracker + Pen-Quiet Guard)"]
        ENGINE["DeviceSyncEngine\n(SingleFlight + HLC + Merge + Transform)"]
        RELOAD["LiveCanvasReloader\n(Cache Invalidation + Stylus-Gated Redraw)"]
        MEDIA["BlobManager\n(images/ + backgrounds/ SHA-256)"]
    end

    subgraph Transports["Pluggable SyncTransport Layer"]
        IFACE["SyncTransport Interface"]
        GD["GoogleDriveSyncTransport\n(drive.file, appProperties)"]
        OD["OneDriveSyncTransport\n(MicrosoftGraph, special/approot)"]
        WD["WebDavSyncTransport\n(dav4jvm, AccountSecretStore, TLS Pin)"]
    end

    subgraph Cloud["User's Cloud Storage (BooxDay/Sync/)"]
        MF["manifest.json"]
        DEV["devices/<deviceId>.json"]
        OPS["ops/<deviceId>/00000001_<uuid>.json.gz"]
        BLOBS["blobs/<sha256>.bin"]
        SNAP["snapshots/epoch_N_<deviceId>.json.gz"]
    end

    UI --> PW --> DB
    DB --> WATCH --> ENGINE
    ENGINE --> PW
    ENGINE --> RELOAD --> UI
    ENGINE --> MEDIA
    ENGINE --> IFACE
    IFACE --> GD & OD & WD
    GD & OD & WD --> MF & DEV & OPS & BLOBS & SNAP
```

### 4.2 Cloud Directory Structure (Universal Across All 3 Transports)

```text
BooxDay/                                  # Drive: My Drive/BooxDay/
│                                         # OneDrive: OneDrive/Apps/BooxDay/ (special/approot)
│                                         # WebDAV: <configured-base-url>/BooxDay/
├── Backup/                               # Independent snapshot backups (.zip) — NEVER touched by Sync
│   └── booxday_backup_yyyy-MM-dd_HHmmss.zip
└── Sync/                                 # Dedicated Multi-Device Sync namespace
    ├── manifest.json                     # { syncSpaceId, protocolVersion: 1, createdAt, createdByDeviceId, latestSnapshotEpoch }
    ├── devices/                          # Single-writer device status descriptors (1 file per device)
    │   ├── <deviceId-A>.json             # { deviceId, displayName, model, screenWidthPx, screenHeightPx, physicalDpi,
    │   │                                 #   appVersion, protocolVersion, lastSeq, peerAcks: {peerId: seq},
    │   │                                 #   lastSeenAt, active: true }
    │   └── <deviceId-B>.json
    ├── ops/                              # Single-writer append-only immutable operation batches
    │   ├── <deviceId-A>/
    │   │   ├── 00000001_<batchUuid>.json.gz
    │   │   └── 00000002_<batchUuid>.json.gz
    │   └── <deviceId-B>/
    │       └── 00000001_<batchUuid>.json.gz
    ├── blobs/                            # Shared content-addressed immutable binary media (images + custom backgrounds)
    │   └── <sha256>.bin                  # Deduplicated across all devices; uploaded once
    └── snapshots/                        # Periodic compacted base snapshots for fast onboarding & safe pruning
        └── epoch_000001_<deviceId>_<uuid>.json.gz
```

**Backward-compatible Backup coexistence:**
- **Google Drive:** New backups save to `BooxDay/Backup/`. `DriveBackupService.listBackups()` reads both `BooxDay/Backup/` and legacy root `"BooxDay Backups"` (if present), merging results sorted by `createdTime desc`. Legacy backups are never automatically moved or deleted.
- **OneDrive:** New backups save to `special/approot/Backup/`. `OneDriveBackupService.listBackups()` reads both `special/approot/Backup/` and legacy `.zip`/`.json` files directly in `special/approot/`, ignoring the `Sync/` subfolder.
- **WebDAV:** Optional backup target remains independent; `BooxDay/Sync/` never touches `BooxDay/Backup/`.

### 4.3 Bidirectional Sync Data Flow (Pull → Merge → Apply → Push)

```mermaid
sequenceDiagram
    participant DevA as Device A (Go 10.3)
    participant LocalDB as Room DB v36 (A)
    participant Cloud as BooxDay/Sync/ (Drive / OneDrive / WebDAV)
    participant DevB as Device B (Palma 3)

    Note over DevA: User writes memo stroke & ticks task
    DevA->>LocalDB: Write Stroke + Task via PagePersistenceWriter
    LocalDB-->>DevA: InvalidationTracker triggers DeviceSyncWatcher
    Note over DevA: Wait 10s quiet & stylus idle >= 5s
    DevA->>LocalDB: Snapshot dirty records -> sync_outbox_op (assign HLC)

    Note over DevA,Cloud: Sync Cycle (SingleFlight) — Phase 1: PULL FIRST
    DevA->>Cloud: Verify syncRoot & manifest.json (check not trashed)
    DevA->>Cloud: List devices/*.json -> discover peers & max seqs
    DevA->>Cloud: List ops/<peerId>/ where seq > peerCursor[peerId]
    Cloud-->>DevA: Download new immutable *.json.gz batches + missing blobs/<sha256>.bin
    DevA->>LocalDB: Verify SHA-256 -> Merge (HLC/OR-Set/Slot rules) -> Apply via PagePersistenceWriter
    DevA->>DevA: LiveCanvasReloader invalidates previews & redraws active page if stylus idle

    Note over DevA,Cloud: Phase 2: PUSH LOCAL OUTBOX
    DevA->>Cloud: Upload referenced new media -> blobs/<sha256>.bin (skip if exists)
    DevA->>Cloud: Upload immutable ops/<devA>/<nextSeq>_<uuid>.json.gz
    DevA->>Cloud: Update single-writer devices/<devA>.json (lastSeq + peerAcks)
    DevA->>LocalDB: Mark outbox ops acked & save lastSyncAt

    Note over DevB,Cloud: Device B wakes from sleep / opens app
    DevB->>Cloud: Pull ops/<devA>/<nextSeq>_<uuid>.json.gz + blobs
    DevB->>DevB: Transform Task strokes to Palma 3 row frame; keep Memo 1:1
    DevB->>DevB: Apply transactionally & reload UI
```

### 4.4 Hybrid Logical Clock (HLC) & Deterministic Ordering

BOOX tablets frequently drift from real wall time (e.g., manual clocks or timezone lag of 1+ hours). Relying on raw `System.currentTimeMillis()` causes edits from a slower-clock tablet to lose silently.

Every sync mutation is stamped with an **HLC triple**: `(wallMs: Long, counter: Int, deviceId: String)` serialized as fixed-width lexicographic string `"<13-digit-wallMs>-<4-digit-counter>-<deviceId>"`:
- **Local tick:** `nextWall = max(localWallMs, lastHlc.wallMs)`. If `nextWall == lastHlc.wallMs`, increment `counter`; else `counter = 0`.
- **On receive remote HLC `r`:** `nextWall = max(localWallMs, max(lastHlc.wallMs, r.wallMs))`. Advance `counter` strictly past both if equal. Reject/clamp absurd future remote timestamps (`> localWall + 24h`) with a diagnostic warning (`clockSkewDetected`) while still honoring causal ordering via `counter`.
- **Total order:** Compare `wallMs`, then `counter`, then `deviceId` lexicographically. Strictly deterministic across all devices with zero ambiguity.

### 4.5 Operation Batch Envelope & Wire Schema

Each immutable file in `Sync/ops/<deviceId>/<8-digit-seq>_<batchUuid>.json.gz` is UTF-8 JSON compressed with standard GZIP (typical edit batch: **2–30 KB**; hard cap **4 MiB compressed / 500 ops per batch**, automatically split into consecutive `seq` files during initial upload so WebDAV/PHP `413` and OneDrive simple-`PUT` 4 MiB thresholds are cleanly respected):

```json
{
  "protocolVersion": 1,
  "encryption": "none",
  "syncSpaceId": "uuid-v4",
  "deviceId": "uuid-v4",
  "seq": 42,
  "batchId": "uuid-v4",
  "createdAtWallMs": 1764950400000,
  "minHlc": "1764950400000-0000-devA",
  "maxHlc": "1764950400012-0003-devA",
  "authorDevice": {
    "model": "BOOX Go 10.3",
    "canvasWidthPx": 1860,
    "canvasHeightPx": 2480,
    "physicalDpi": 300
  },
  "opsSha256": "hex-sha256-of-canonical-ops-array",
  "ops": [ ... ]
}
```

#### Operation Types (`op.type`)

| Op Type | Entity Key | Payload Summary |
|---|---|---|
| `PAGE_UPSERT` / `PAGE_DELETE` | `pageId` | `notebookId`, `parentFolderId`, `background` (native key OR `blob:<sha256>`), `backgroundType`, `linkedEventRef`, `authorCanvasWidth`, `authorCanvasHeight`, `authorDpi`, `createdAt`, `updatedAt` |
| `DAY_PAGE_UPSERT` / `DAY_PAGE_DELETE` | `date` (`yyyy-MM-dd`) | `pageIds` (ordered list with per-page `addedAtHlc`), `isAutoCreatedEmpty` flag on initial blank pages |
| `STROKE_ADD` / `STROKE_DELETE` | `strokeId` | `pageId`, `pageKind` (`"MEMO"` \| `"TASK"`), `syncTaskId?` (for TASK), `pen`, `color`, `size`, `maxPressure`, `bounds`, `sb1Base64` (raw `SB1` binary bytes from SQLite — **no JSON polyline inflation!**), `taskRowFrame?` (`{rowIndex, rowTopPx, rowHeightPx, drawLeftPx, drawWidthPx}` for TASK strokes) |
| `TEXT_UPSERT` / `TEXT_DELETE` | `annotationId` | All `TextAnnotation` fields (`content`, `x/y/w/h`, typography, `spans`, `sourceFormat`, `sourceType`, `pageId`) |
| `IMAGE_UPSERT` / `IMAGE_DELETE` | `imageId` | `pageId`, `x/y/w/h`, `blobSha256`, `mimeType`, `originalExt`, `relativeSubpath?` |
| `ATTACHMENT_UPSERT` / `ATTACHMENT_DELETE` | `attachmentId` | `pageId`, `x/y/w/h`, `displayName`, `fileType`, `sourceFilePath` (metadata only; external file stays local) |
| `FOLDER_UPSERT` / `FOLDER_DELETE` | `folderId` | `title`, `parentFolderId` |
| `NOTEBOOK_UPSERT` / `NOTEBOOK_DELETE` | `notebookId` | `title`, `pageIds`, `parentFolderId`, `defaultBackground` (or `blob:<sha256>`), `defaultBackgroundType` |
| `TASK_UPSERT` / `TASK_MOVE` / `TASK_DELETE` | `syncTaskId` | `dayDate`, `preferredPageIndex`, `preferredRowIndex`, `isCompleted`, `priority`, `typedText`, `recognizedText`, `convertedText`, `parentSyncTaskId`, `dueDay`, `reminderMinuteOfDay`, `estimatedMinutes`, `migrationCount`, `originalDate`, `lastMigratedAt`, `templateId`, `externalSyncLink?` (atomic `TaskSyncLink` snapshot) |
| `RECURRING_TEMPLATE_UPSERT` / `DELETE` | `templateId` | All `RecurringTaskTemplate` fields |
| `RECURRING_EXCEPTION_UPSERT` / `DELETE` | `templateId + occurrenceDate` | All `RecurringTaskException` fields |
| `LOCAL_CALENDAR_UPSERT` / `DELETE` | `calendarId` (or `"__DEFAULT__"` if `isDefault`) | `name`, `colorHex`, `sortOrder`, `isDefault` |
| `LOCAL_EVENT_UPSERT` / `DELETE` | `eventId` | All `LocalEvent` core fields + `localCalendarId` (strictly local-only events!) |
| `SETTINGS_PATCH` | `settingKey` | Portable subset of `AppSettings` (per-field HLC map), `AI_PREFERENCES`, `memo_action_items` |
| `OCR_UPSERT` *(Phase 5)* | `{sourceType}_{sourceId}_{pageId}` | `MEMO`/`TASK` `UnifiedOcrPage` + `UnifiedOcrText` keyed by `sourceModifiedAt` |

### 4.6 Portable `linkedEventRef` (Fixes CalDAV Per-Device `accountId` Mismatch)

Because `Page.linkedEventId` holds provider event IDs for synced events and CalDAV embeds random per-device `accountId` (`"caldav:$accountId:${hrefHash}[:$occurrence]"` at `sync/caldav/CalDavEvents.kt:52-57`), `PAGE_UPSERT` serializes a typed `linkedEventRef`:
- `{"kind": "LOCAL", "localEventId": "<uuid>"}` → resolves directly to synced `local_events.id`.
- `{"kind": "GOOGLE", "providerEventId": "<googleId>"}` → resolves directly to `calendar_events.id`.
- `{"kind": "OUTLOOK", "providerEventId": "<outlookId>", "accountEmail": "<email>"}` → resolves to `calendar_events.id`.
- `{"kind": "CALDAV", "serverUrl": "<url>", "email": "<email>", "hrefHash": "<hash>", "occurrence": "<occ?>"}` → receiving device looks up its own `connected_accounts` row for `(CALDAV, serverUrl, email)` and reconstructs `"caldav:${localAccountId}:${hrefHash}[:$occurrence]"`. If that CalDAV account is not connected yet on the receiving device, the portable ref is preserved in `sync_entity_meta` and rebound automatically once the user connects that CalDAV account.

### 4.7 Cross-Device Handwriting & Multi-Screen Geometry Protocol (D2)

| Content Type | Authoring Storage | Cloud Wire Payload | Ingest Transform on Receiving Device | Round-Trip Drift? |
|---|---|---|---|---|
| **Memos Strokes, TextAnnotations, Images, Attachments** | Raw canvas pixels on authoring device | Original `SB1` bytes & coords + `Page.authorCanvasWidth/Height/Dpi` | **1:1 physical pixels (no rescaling).** On narrower devices (Go 6 `1072px`, Palma 3 `824px`), `MemoViewport.pageArea` automatically unlocks horizontal & vertical two-finger panning + Page Map (`MemoNavigator`). | **Zero** (strokes never re-encoded) |
| **Memos Image/PDF Backgrounds** | `filesDir/booxdaydb/backgrounds/` | Content-addressed `blobs/<sha256>.bin` + `Page.authorCanvasWidth` | Fix `backgrounds.kt:301` (`drawBitmapToCanvas`) to scale background bitmap to `page.authorCanvasWidth ?: min(SCREEN_WIDTH, SCREEN_HEIGHT)`, keeping templates pixel-locked to ink across all screens! | **Zero** |
| **Tasks Strokes** | Raw canvas pixels on local device's shared task `Page` | Original `SB1` bytes + `taskRowFrame {rowIndex, rowTopPx, rowHeightPx, drawLeftPx, drawWidthPx}` | Mapped **once on ingest** to target row `r`: `targetRowTop = localTopOffset + r * localRowHeight`, `targetDrawLeft = localControlColumnPx` (`365.75px` Go 10.3 / `285px` Note Mini C / `217.5px` Go 6 / `165px` Palma 3). Uniform aspect-preserving scale `s = min(localRowHeight / srcRowHeight, localDrawWidth / srcDrawWidth)` applied to `(dx, dy)` and `Stroke.size`, vertically centered in the target row! | **Zero** (receiving device never re-uploads remote strokes; moves emit `TASK_MOVE`, not new strokes) |
| **Tasks `tasksInkCanvasHeight` / `tasksInkTopOffset`** | `AppSettings` in local `Kv` | **NEVER SYNCED** | Remains strictly device-local so `TasksInkLayout` never triggers cross-device Y-scaling ping-pong! | **Eliminated** |
| **Kaleido 3 Colour ↔ Monochrome** | 32-bit ARGB `Stroke.color` / `TextAnnotation.textColor` | Exact 32-bit ARGB preserved | Monochrome devices render in grayscale/black dots without altering stored ARGB; Kaleido devices display original colour. | **Zero** |

> **Note on `EncodePolyline` 0.01 px quirk (`data/db/EncodePolyline.kt:22`):** For strokes transformed on Task ingest or shifted by `TASK_MOVE`, use rounded fixed-point encoding (applying `Math.round(v * 100.0)` instead of truncation, or fixing `EncodePolyline.encode` safely with a targeted unit test) so translated coordinates remain crisp without downward drift.

### 4.8 Compaction & Base Snapshot Protocol

To prevent unbounded growth of `Sync/ops/<deviceId>/`:
- **Trigger:** When total remote+local uncompacted op files across all peers exceed **150 files** OR oldest uncompacted op is **> 30 days old** (checked opportunistically at the end of a clean sync cycle, throttled to at most once per 24 h).
- **Snapshot creation:** Any device whose local DB has applied all active peers up to their latest `lastSeq` writes ONE immutable `Sync/snapshots/epoch_<6-digit>_<deviceId>_<uuid>.json.gz` containing:
  - `epoch`, `vectorClock: Map<deviceId, seq>` (exact seq watermark covered by this snapshot), `tombstoneWatermarkHlc`, all live Tier 1 entities (with `SB1` base64 strokes & `blob:<sha256>` refs), and tombstones newer than 90 days.
  - Updates `manifest.json` (`latestSnapshotEpoch`, `latestSnapshotFile`, `vectorClock`). *(Note: if two devices concurrently compact the same epoch, both snapshots are valid and immutable; readers deterministically pick highest `epoch`, tie-broken by `deviceId`.)*
- **Safe log pruning:** An op file `ops/<devId>/<seq>_*.json.gz` is deleted **only by its owning device `<devId>`** AND only when:
  1. `seq <= latestSnapshot.vectorClock[devId]`, AND
  2. Every active peer in `devices/*.json` (seen within the last 90 days) has `peerAcks[devId] >= seq` OR `appliedSnapshotEpoch >= latestSnapshotEpoch`.
- **Dormant device recovery (> 90 days offline):** If a device wakes up after its `peerCursor` was pruned, it sees `minAvailableSeq > peerCursor + 1`, downloads the latest `snapshots/epoch_*.json.gz`, merges it cleanly against any local offline outbox ops using HLC rules (preserving all offline work made on the dormant device!), advances its cursors to `snapshot.vectorClock`, and resumes incremental sync.

---

## 5. Required Database & Data Model Changes (Room DB v35 → v36)

All schema changes follow BooxDay's Room migration policy: bump `CURRENT_DB_VERSION = 36` (`DatabaseConstants.kt:3`), add `MIGRATION_35_36` in `Migrations.kt`, export `app/schemas/com.boox.day.data.db.AppDatabase/36.json`, add Robolectric migration tests (`Migration35To36Test`), and **never** use destructive fallback or `@Insert(onConflict = REPLACE)` on tables with triggers/FK children.

### 5.1 Additions to Existing Tables

1. **`Page` (`data/db/Page.kt`):**
   - `authorCanvasWidth: Int? = null`
   - `authorCanvasHeight: Int? = null`
   - `authorDpi: Int? = null`
   - Backfilled lazily on first edit or sync export from the authoring device's measured canvas dimensions.
2. **`task` (`data/db/Task.kt`):**
   - `syncTaskId: String? = null` (indexed, `UNIQUE` partial/nullable index or non-unique index enforced by `sync_logical_task`; `NULL` for empty pre-allocated slots, populated with UUIDv4 on first non-empty content write or deterministic `"rec:$templateId:$dayDate"` for recurring occurrences).
   - **Critical invariant:** `TaskRepository.transferTaskContent`, `moveTaskSchedulingTo`, and page sort/compaction move `syncTaskId` alongside content (right next to `moveSyncLink`), while `clearTaskMetadata` sets `syncTaskId = NULL` AFTER emitting a `TASK_DELETE` tombstone.

### 5.2 New Room Sync Tables (Device-Local — Excluded from `BackupSchema`)

```kotlin
// 1. Durable local change queue (never lost on crash/kill/offline)
@Entity(tableName = "sync_outbox_op", indices = [Index("entityType", "entityId"), Index("createdAt")])
data class SyncOutboxOp(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val opId: String,              // UUIDv4
    val opType: String,            // STROKE_ADD, TASK_UPSERT, etc.
    val entityType: String,        // PAGE, DAY_PAGE, STROKE, TASK, LOCAL_EVENT, ...
    val entityId: String,          // Primary logical key (syncTaskId for tasks)
    val hlc: String,               // Lexicographic HLC "wallMs-counter-deviceId"
    val payloadJson: String,       // Compact JSON payload (SB1 base64 for strokes)
    val blobSha256: String? = null,// Optional media dependency to upload before batch
    val createdAt: Long,
    val batchSeq: Long? = null     // Assigned when packed into a batch; cleared on retry
)

// 2. Per-entity last-known HLC & content hash (echo prevention + conflict merge + portable refs)
@Entity(tableName = "sync_entity_meta", primaryKeys = ["entityType", "entityId"])
data class SyncEntityMeta(
    val entityType: String,
    val entityId: String,
    val lastHlc: String,
    val fieldHlcsJson: String? = null, // Per-field HLC map for field-level merges (Task, LocalEvent, Settings)
    val contentHash: String,           // SHA-256 of last synced state (prevents echo loops!)
    val originDeviceId: String,        // Authoring device (prevents re-uploading unmodified remote strokes)
    val extraMetaJson: String? = null  // e.g., unresolved portable linkedEventRef for CalDAV
)

// 3. Explicit deletion tombstones (prevents resurrection of deleted items)
@Entity(tableName = "sync_tombstone", primaryKeys = ["entityType", "entityId"], indices = [Index("deletedAt")])
data class SyncTombstone(
    val entityType: String,
    val entityId: String,
    val deletedHlc: String,
    val deletedAt: Long
)

// 4. Per-peer incremental pull watermarks
@Entity(tableName = "sync_peer_cursor")
data class SyncPeerCursor(
    @PrimaryKey val peerDeviceId: String,
    val displayName: String,
    val model: String,
    val lastAppliedSeq: Long = 0,
    val appliedSnapshotEpoch: Long = 0,
    val lastSeenAt: Long = 0,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0
)

// 5. Local media blob tracking (dedup + resumable blob upload/download)
@Entity(tableName = "sync_blob_state", indices = [Index("localPath")])
data class SyncBlobState(
    @PrimaryKey val sha256: String,
    val kind: String,              // "IMAGE" | "BACKGROUND"
    val localPath: String,         // Relative path under filesDir/booxdaydb/
    val sizeBytes: Long,
    val mimeType: String,
    val uploaded: Boolean = false,
    val verifiedAt: Long = 0
)
```

### 5.3 Device-Only Sync Preferences & Cloned-Device-ID Protection

Stored in `SharedPreferences("device_sync")` (excluded in **both** `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`):
- `device_id`: UUIDv4 minted on first enable.
- `device_name`: Editable user label (defaults to `Build.MODEL`, e.g., `"BOOX Go 10.3"`, `"BOOX Palma 3"`).
- `keystore_binding_hmac`: HMAC verified against an Android Keystore key (`booxday_device_sync_bind_v1`, never backed up or transferred). If an OEM backup/transfer ever clones `device_sync.xml` to another tablet, HMAC verification fails → BooxDay automatically mints a fresh `device_id` and resets `last_uploaded_seq = 0` so two tablets can NEVER collide on the same `Sync/ops/<deviceId>/` folder!
- `sync_enabled`, `sync_transport` (`"GOOGLE_DRIVE"` | `"ONEDRIVE"` | `"WEBDAV"`), `sync_account_email` / `sync_msal_account_id` / `sync_webdav_url` + `sync_webdav_username` + `sync_webdav_cert_sha256` (password stored exclusively in `AccountSecretStore`), `sync_space_id`, `sync_root_id` (Drive folder ID cache), `last_uploaded_seq`, `last_hlc`, `last_sync_at`, `last_sync_error`, `paused_reason` (e.g., `TRASHED_FOLDER`, `MASS_DELETE_GUARD`, `AUTH_EXPIRED`), `sync_interval_hours`.

### 5.4 Portable vs. Device-Local `AppSettings` Split

Only user-intent planner preferences sync via `SETTINGS_PATCH` (per-field HLC); hardware/OS/account settings stay strictly local:

- **Synced (`AppSettings` portable fields + `Kv` keys):**
  - `firstDayOfWeek`, `dateFormat`, `timeFormat`, `showWeekNumbers`, `startTab`, `defaultNativeTemplate`, `scribbleToEraseEnabled`, `taskCrossOutEnabled`, `tipsEnabled`, `tipInterval`, `defaultTaskReminderHour`, `defaultTaskReminderMinute`, `defaultEventReminderMinutes`, `aiEnabled`, `aiModels`, `handwritingLanguage`, `voiceTextMode`, `exportChoices`, `quickNavPages`.
  - `Kv["AI_PREFERENCES"]` (kept options: suggestion count, vacation mode/end date, health/social toggles).
  - `Kv["memo_action_items"]` (handled/hidden memo action items, merged as set union per day).
- **Strictly Device-Local (NEVER synced):**
  - `tasksInkCanvasHeight`, `tasksInkTopOffset` (tablet geometry!)
  - `syncMode`, `defaultSyncEnabled`, `showSyncBadges`, `offlineChangesWarning`, `driveBackupEnabled`, `lastLocalBackupTime`
  - `showWelcome`, `onboardingDismissedAt`, `setupChecklist`, `lastActiveTab`, `lastStartDayReviewDay`
  - `taskNotificationsEnabled`, `eventNotificationsEnabled`, `sleepScreenAgendaEnabled`, `sleepScreenContent`, `dailyNotesEnabled`, `tasksFeedEnabled`, `ocrSettings` (quota/backfill counters), `booxNotesEnabled`, `debugMode`, `monochromeMode`, `simpleRendering`, `muPdfRendering`, `neoTools`, `toolbarPosition`, gestures (per-device hardware ergonomics).

### 5.5 Local Change Capture & Safe Live Apply Engine

1. **Change Capture (`DeviceSyncWatcher`):**
   - Registers Room `InvalidationTracker.Observer` on `["DayPage", "Page", "Stroke", "text_annotations", "Image", "Attachment", "Folder", "Notebook", "task", "recurring_task_template", "recurring_task_exception", "local_calendars", "local_events", "Kv"]` (reusing `TaskSyncWatcher`'s proven architecture).
   - **Delete capture:** Lightweight SQLite `AFTER DELETE` triggers (or DAO hooks in repository transactions) record tombstones into `sync_tombstone` + `sync_outbox_op` ONLY when a session-local `sync_applying_remote` flag table/temp pragma is NOT active (preventing remote applies from echoing back as local outbox ops!).
   - **Diff scanner (`DeviceSyncScanner`):** Runs off the main thread after **10 s debounce** AND **10 s ink quiet** AND `!DrawCanvas.isStylusActiveWithin(5_000L)`. Compares SHA-256 content hashes against `sync_entity_meta` (ignoring `updatedAt` churn from OCR or `TasksInkLayout`), enqueuing only real deltas into `sync_outbox_op`.
2. **Safe Live Apply (`DeviceSyncApplier` + `LiveCanvasReloader`):**
   - Never calls `PostRestore.invalidateCachesAndRestart()` (`Runtime.getRuntime().exit(0)`).
   - Splits incoming remote ops into **non-active pages** (applied immediately) and **currently open `DrawCanvas` page** (deferred if `DrawCanvas.isStylusActiveWithin(5_000L)` or `TaskPagination.isReflowed(day)`, applied automatically once stylus rests 5 s, user switches days, or exits full screen).
   - Acquires `PagePersistenceWriter.submit` + `PagePersistenceGate.withPageLock(pageId)` around the Room `withTransaction` apply block (with `sync_applying_remote = 1` so local triggers/echoes are suppressed).
   - After commit, `LiveCanvasReloader`:
     1. Cancels pending `PageDataManager.cancelPendingPersist(pageId)` for modified pages.
     2. Deletes disk previews (`filesDir/pages/previews/full/{pageId}*`, `thumbs/{pageId}`) and clears `PageDataManager.previewCache` and `imageBitmapCache` (for changed URIs).
     3. Invalidates `DayPageRepository.pageIdCache` and `TaskRepository.taskPageCache` for affected dates; calls `tabManager.refreshMemoPages()` if the open day's `DayPage` changed.
     4. For any modified `pageId` currently loaded in `PageDataManager`: reloads `Page`, `strokes`, `images`, `textAnnotations`, `attachments` from Room, refreshes `PageView.pageFromDb`, regenerates `windowedBitmap`, and emits `DrawCanvas.forceUpdate` (following the protected sparkle/ghosting cycle strictly while stylus is idle).
     5. Reschedules affected task/event notifications (`TaskNotificationScheduler`, `EventReminderChain`) and notifies `SleepAgenda`, `DailyNotes`, `MyDayWidget`, and `TasksFeedNotifier`.

---

## 6. Cloud Integration Requirements & Verified API Constraints

### 6.1 Unified `SyncTransport` Interface

```kotlin
interface SyncTransport {
    val providerId: SyncProviderId // GOOGLE_DRIVE, ONEDRIVE, WEBDAV
    suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState // Ready, FreshEmpty, TrashedOrMissing, AuthRequired
    suspend fun readManifest(): RemoteFile<SyncManifest>?
    suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult
    suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult
    suspend fun listDeviceDescriptors(): List<RemoteDeviceFile>
    suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray)
    suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile> // fully paginated!
    suspend fun downloadFile(remoteIdOrPath: String, destFile: File)
    suspend fun uploadOpFile(deviceId: String, fileName: String, localFile: File): String
    suspend fun deleteFile(remoteIdOrPath: String)
    suspend fun blobExists(sha256: String): Boolean
    suspend fun uploadBlob(sha256: String, localFile: File)
    suspend fun downloadBlob(sha256: String, destFile: File)
    suspend fun listSnapshots(): List<RemoteSnapshotFile>
    suspend fun uploadSnapshot(fileName: String, localFile: File): String
}
```

### 6.2 Google Drive Transport (`drive.file`, Visible `BooxDay/Sync/`)

- **OAuth & Verification:** Reuses existing non-sensitive `DriveScopes.DRIVE_FILE` already approved on BooxDay's verified Google Cloud OAuth project (zero new scope, zero Google re-verification, zero re-consent for existing Google users).
- **Per-account credential (fixes Bug #1):** Uses persisted `sync_google_email` with `GoogleAccountCredential.usingOAuth2(context, listOf(DriveScopes.DRIVE_FILE))` + `selectedAccount = Account(email, "com.google")`. Never calls `GoogleSignIn.getLastSignedInAccount()`.
- **Folder discovery & tamper resilience:**
  - Every folder created by BooxDay carries `appProperties`:
    - `booxdayRole = "root"` (`My Drive/BooxDay`)
    - `booxdayRole = "backup"` (`BooxDay/Backup`)
    - `booxdayRole = "syncRoot"` (`BooxDay/Sync`)
    - `booxdayRole = "syncDevices"`, `"syncOps"`, `"syncBlobs"`, `"syncSnapshots"`, and `"syncOpsDevice"` + `booxdayDeviceId = "<deviceId>"`.
  - Queries by `appProperties has { key='booxdayRole' and value='...' } and trashed=false` with `fields="nextPageToken, files(id, name, createdTime, trashed, size, md5Checksum, appProperties)"` and full `nextPageToken` pagination.
  - Survives user folder renames or moves in Drive UI cleanly.
  - **Duplicate folder race resolution:** If >1 folder matches `syncRoot` (or `syncOpsDevice` for a device), deterministically elect the oldest (`createdTime asc`, tie-broken by `id asc`), drain/read any files from duplicate folders into the canonical folder, and delete empty duplicates.
  - **Trashed/deleted folder protection:** If cached `syncRootId` returns `trashed=true` or `404` when `sync_space_id` was previously synced, return `SyncRootState.TrashedOrMissing` and pause sync with a recovery prompt (never silently recreate an empty folder!).
- **Rate limits & backoff:** Respects Drive's 1,000 req / 100 s per-user quota with exponential backoff + jitter on HTTP `429` / `403 (rateLimitExceeded/userRateLimitExceeded)` / `5xx`. Uses `files.list` scoped by parent folder ID and `name > '<lastSeqPrefix>'` / `appProperties` filtering to minimize API calls (typical quiet poll = **2 API calls**: list `devices/` + check changed peer `ops/`!).

### 6.3 Personal OneDrive Transport (`Files.ReadWrite.AppFolder`, `Apps/BooxDay/Sync/`)

- **OAuth & Account Scope (Verified Graph Constraint):** Uses `User.Read` + `Files.ReadWrite.AppFolder` (`MicrosoftScopes.BACKUP` in `sync/microsoft/MicrosoftGraph.kt:29`).
  - **Verified limitation:** Microsoft Graph supports `Files.ReadWrite.AppFolder` (`/me/drive/special/approot`) **only on Personal Microsoft Accounts (consumers)**, NOT on Microsoft 365 Work/School (`organizations`) accounts. The OneDrive Sync picker detects tenant type / `403`/`404` on `approot` and clearly guides Work/School users to connect a Personal Microsoft account, Google Drive, or WebDAV.
- **API Mechanics (reusing `MicrosoftGraph`):**
  - Directory tree inside `/me/drive/special/approot/Sync/`: `manifest.json`, `devices/<id>.json`, `ops/<id>/<file>`, `blobs/<sha256>.bin`, `snapshots/<file>`.
  - Uploads `< 4 MiB` (all normal op batches & small images): single-shot `PUT /me/drive/special/approot:/Sync/<path>:/content` (with `@microsoft.graph.conflictBehavior=replace` for `devices/<id>.json`, `fail` for immutable ops/blobs).
  - Uploads `>= 4 MiB` (large media blobs/snapshots): resumable upload session (`5 MiB` `PIECE_SIZE`, reusing `OneDriveBackupService`'s piece-retry logic).
  - Change detection: `GET /me/drive/special/approot:/Sync/devices:/children?$top=200&$select=id,name,size,eTag,lastModifiedDateTime` with `@odata.nextLink` pagination (or optional `/me/drive/special/approot/delta` with `410 Gone` fallback to full listing).
  - Automatic 401 silent refresh + single retry and `Retry-After` handling already built into `MicrosoftGraph`.

### 6.4 WebDAV / Nextcloud Transport (`dav4jvm:2.2.1`, `<base>/BooxDay/Sync/`)

- **Auth & Security:** Reuses `CalDavConnection`'s proven HTTPS-only policy (`NotHttps` rejects plain `http://`), `BasicDigestAuthHandler`, custom self-signed certificate pinning (`PinningTrustManager` + `"Trust This Server"` SHA-256 fingerprint), and `AccountSecretStore` AES-256-GCM password storage (`accountId = "sync_webdav"`).
- **Zero new Gradle dependencies:** Uses already-bundled `com.github.bitfireAT:dav4jvm:2.2.1` + `OkHttp 4.11.0`.
- **Protocol mapping:**
  - Folder creation: sequential `MKCOL` down `BooxDay/`, `BooxDay/Backup/`, `BooxDay/Sync/`, `devices/`, `ops/`, `ops/<deviceId>/`, `blobs/`, `snapshots/` (treating `405 Method Not Allowed` as already exists).
  - Listing: `PROPFIND` (`Depth: 1`, requesting `resourcetype`, `getetag`, `getcontentlength`, `getlastmodified`). Never uses `Depth: infinity` (blocked by Nextcloud).
  - File write/read/delete: standard `PUT` (with `If-None-Match: *` for immutable op/blob files where supported, falling back cleanly on `412`), `GET`, `DELETE`.
  - **Nextcloud / Reverse-Proxy Resilience (verified constraints):**
    - Cap batch size to `<= 4 MiB` compressed (and warn clearly if a single image/PDF background blob exceeds server `413 Request Entity Too Large` PHP/nginx limits).
    - Bound concurrent HTTP requests to **max 2** and apply exponential backoff on HTTP `429` / `503` to avoid triggering Nextcloud Brute-Force Protection or Fail2ban.
    - Helper preset in setup UI for Nextcloud URL formatting (`https://<host>/remote.php/dav/files/<username>/`) while accepting any standard RFC 4918 WebDAV URL.

### 6.5 External Calendar & External TaskSync Coexistence Rules

1. **Calendar Events:**
   - BooxDay Sync transmits **only** `local_calendars` and `local_events` where `providerId == "LOCAL" && !syncEnabled && providerEventId == null && googleEventId == null`.
   - Google Calendar, Outlook, and CalDAV events continue syncing directly from their providers to each tablet's `calendar_events`. No duplicate events can be created.
   - Meeting memos (`Page.linkedEventId`) sync via portable `linkedEventRef` (§4.6) so notes written on Device A for a Google/Outlook/CalDAV meeting immediately attach to that same meeting on Device B.
2. **Tasks + External TaskSync (Google Tasks / CalDAV VTODO / Microsoft To Do):**
   - `task_sync_link` travels atomically inside `TASK_UPSERT` (mapped via `syncTaskId` to local `task.id`).
   - When BooxDay Sync applies remote task updates/deletes on Device B, it updates/drops `task_sync_link` **before** mutating `task` inside the same transaction (just like `ImportService.kt:318-323` and `TaskSyncMerger.kt:199`), preventing `task_sync_row_deleted` from firing spurious remote `DELETE`s or hitting `MASS_DELETE_LIMIT = 20`.
   - `task_sync_link.contentHash` is stored matching the synced fields so Device B's `TaskSyncScanner` computes zero local diff and does not push duplicate creates to Google Tasks / To Do / CalDAV.
   - Recurring local templates (`recurring_task_template`) sync across devices and materialize under deterministic `syncTaskId = "rec:${templateId}:${dayDate}"`, eliminating double-materialization duplicates if two tablets open the same future day offline.

---

## 7. Conflict Resolution & Deletion Management

### 7.1 Per-Entity Merge & Conflict Matrix

| Entity | Conflict Scenario | Deterministic Resolution Rule | Data Loss? |
|---|---|---|---|
| **Memo `Stroke`** | Device A & Device B draw on the same memo page offline | **OR-Set union by `stroke.id`** (UUID). Both devices' strokes appear on the page. | Zero |
| **Memo `Stroke` erase** | Device A erases stroke `S1`; Device B adds stroke `S2` | `S1` tombstone deletes `S1`; `S2` stays. Erased strokes replaced by PreciseEraser have new UUIDs, so edits compose cleanly. | Zero |
| **`DayPage.pageIds`** | Both devices open `2026-12-05` offline and auto-create blank Page 1 (`uuid-A`, `uuid-B`) | **Smart blank-page collapse:** If one page is untouched/empty and the other has content (or both are empty), collapse to the canonical ID (content page wins; if both empty, lexicographically smaller `pageId` wins). If **both** have content, **ordered union** keeps both as Page 1 & Page 2! | Zero |
| **`Page` metadata** | Both devices change `background` or `linkedEventId` | Field-level HLC LWW. | Deterministic |
| **`TextAnnotation`** | Both devices edit same text box offline | If both modified `content` concurrently (divergent HLCs after common ancestor): preserve winner in original box AND create a non-overlapping adjacent conflict copy (`"[Conflict copy] ..."`) or field-level HLC merge for position/style vs content. *(Position/style: field-level HLC; concurrent text edits: conflict copy so zero prose is lost!)* | Zero |
| **`Image` / `Attachment`** | Concurrent move/resize on same item | Field-level HLC LWW; concurrent distinct inserts both preserved. | Zero |
| **`Task` (same logical task)** | Device A ticks completion; Device B changes due date or priority | **Field-level HLC merge** across `isCompleted`, `priority`, `dueDay`, `reminderMinuteOfDay`, `typedText`, `convertedText`, `recognizedText`, `parentSyncTaskId`, `estimatedMinutes`, `dayDate/slot`. Handwritten strokes on that task merge via Stroke OR-Set! | Zero |
| **`Task` (same visual slot, 2 different tasks)** | Device A & Device B both write a brand-new task into `(2026-12-05, page 0, row 0)` offline | **Slot collision auto-displacement:** Deterministic winner (earlier `createdHlc`) keeps `(2026-12-05, 0, 0)`. The second logical task (and all its handwritten strokes, translated vertically to the new row!) is automatically placed in the next free slot via `SlotAllocator` (creating a new task page if needed). | Zero |
| **`Task` delete vs. edit** | Device A clears a task; Device B edits it offline | If edit HLC > delete HLC, edit revives/wins; if delete HLC > edit HLC AND task was modified locally since last sync, protect against silent loss or keep newer HLC strictly (configurable; default: **edit wins over concurrent un-synced delete** when neither knew about the other, matching `TaskSyncKept.CHANGED_HERE`). | Zero |
| **`LocalCalendar`** | Both devices create `"Default"` (`isDefault = true`) with different UUIDs | **Canonical `"__DEFAULT__"` mapping:** All `isDefault = true` calendars unify to one Default calendar; events referencing `"__DEFAULT__"` rebind to local Default UUID. Custom calendars merge by `id` (field-level HLC; name collision appends `" (2)"`). | Zero |
| **`LocalEvent`** | Both devices edit same local-only event | Field-level HLC merge (`title`, `startTime/endTime/dayId/endDayId/isAllDay`, `location`, `description`, `colorHex`, `localCalendarId`). | Minimal/Zero |
| **`RecurringTaskTemplate` / `Exception`** | Concurrent edits / skip vs complete on same date | Template: field-level HLC. Exception: composite key `(templateId, occurrenceDate)`, HLC LWW. | Zero |
| **`AppSettings` (portable)** | Device A changes `firstDayOfWeek`; Device B changes `timeFormat` | Per-field HLC merge — both changes survive independently. | Zero |

### 7.2 Deletion Management & Safety Guards

- **Explicit tombstones (`sync_tombstone`):** Every user delete (page delete, stroke erase, task clear/delete, local event delete, image/annotation/attachment delete, recurring template delete) writes a tombstone with HLC and emits a `*_DELETE` op.
- **No zombie resurrection:** An incoming `UPSERT` for an entity with a local tombstone whose `deletedHlc > op.hlc` is ignored (except explicit concurrent edit-vs-delete protection above).
- **Tombstone garbage collection:** Tombstones are retained for **90 days** in compacted snapshots and local DB before pruning. Any device returning after > 90 days offline triggers snapshot reconciliation rather than re-emitting ancient deletes.
- **Mass-delete circuit breaker (reusing `TaskSyncSender`'s proven guardrail):** If a single pull batch would delete **> 20 non-empty pages, tasks, or local events**, Sync pauses with `PAUSED_MASS_DELETE` and asks the user to review ("Apply Remote Deletions" vs. "Keep Local Data" / "Create Backup First") before deleting local content.

---

## 8. Initial Synchronization, Migration & Backup Independence

### 8.1 Onboarding Flows

1. **Scenario A — First Device Enabling Multi-Device Sync (Cloud `BooxDay/Sync/` Empty):**
   - Creates `BooxDay/` → `Backup/` + `Sync/` (and subfolders `devices/`, `ops/<deviceId>/`, `blobs/`, `snapshots/`).
   - Writes `manifest.json` (`syncSpaceId`, `protocolVersion = 1`).
   - Runs streaming **Initial Seed**: hashes & uploads app-owned `images/` + custom `backgrounds/` to `blobs/<sha256>.bin`, generates `snapshots/epoch_000001_<deviceId>_<uuid>.json.gz` (plus baseline `sync_entity_meta` hashes locally), writes `devices/<deviceId>.json`, marks initial sync complete.
2. **Scenario B — Fresh Second BOOX Device Joining Existing Sync Space (Local DB Empty):**
   - Detects existing `BooxDay/Sync/manifest.json` + peer devices in `devices/*.json`.
   - Downloads latest `snapshots/epoch_*.json.gz` + any tail `ops/<peerId>/*.json.gz` after `snapshot.vectorClock`.
   - Applies transactionally (transforming Task strokes to the new device's screen geometry; keeping Memos 1:1).
   - Downloads referenced media `blobs/<sha256>.bin` in background priority order (today's ±7 days first so the user sees current memos/images immediately, older blobs right after!).
   - Registers its own `devices/<newDeviceId>.json`.
3. **Scenario C — Second Device WITH Existing Local Data Joining Existing Sync Space:**
   - Detects BOTH non-empty local data (counting non-empty memo pages, tasks, local events) AND existing remote `manifest.json`.
   - Shows a clear, non-alarming **Initial Sync Preview** popup (E-Ink `Popup`):
     - Explains: *"Found BooxDay data from [BOOX Go 10.3] in [Google Drive]. Your data from both devices will be merged safely—nothing will be overwritten."*
     - Offers optional 1-tap **"Save Local Backup First"** safety action alongside **`[Cancel]` `[Merge & Start Sync]`**.
   - Performs non-destructive merge: canonicalizes `Default` calendar, collapses untouched empty auto-created pages, auto-displaces any colliding Task slots, merges remote snapshot + tail ops, then uploads local-only items as `ops/<deviceB>/00000001_*.json.gz`.

### 8.2 Schema Migration & Backup Independence

- **DB v35 → v36 Migration:** Strictly additive (`ALTER TABLE Page ADD COLUMN ...`, `ALTER TABLE task ADD COLUMN syncTaskId TEXT DEFAULT NULL`, `CREATE TABLE sync_*`). Preserves 100% of existing user data; existing `BackupSchema` v5 restores remain backward-compatible.
- **Backup Independence:**
  - `BooxDay/Backup/` and `BooxDay/Sync/` are independent subsystems. Turning off Sync does not affect Auto Backup; turning off Backup does not affect Sync.
  - **Restoring a Backup while Multi-Device Sync is ON:** After `ImportService` restores a backup snapshot (which intentionally rolls back local state to an earlier point in time), `PostRestore` marks `sync_post_restore_pending = true` and **pauses automatic Sync** until the user chooses on restart:
    1. **`Keep Sync Paused`** (inspect the restored backup locally first — recommended default when inspecting old backups),
    2. **`Update Other Devices From This Backup`** (publishes a new authoritative restore epoch snapshot so peers intentionally roll back to the restored state), or
    3. **`Merge With Current Synced Data`** (merges the backup with newer cloud ops).
    This prevents an old backup restore from silently wiping newer cloud changes OR having cloud sync immediately overwrite the just-restored backup!

---

## 9. BOOX-Specific Execution, Power & Lifecycle Architecture

1. **Why Foreground + Wake Triggers Are Primary on BOOX:**
   - BOOX firmware freezes third-party apps (`enabled=3` in `dumpsys package`) and powers down Wi-Fi during sleep (`BooxFreezeTip.kt:161`). Even a server-backed push mechanism cannot wake a frozen/sleeping BOOX tablet.
   - Therefore, sync is designed to feel instantaneous through **5 event-driven foreground/lifecycle hooks**, backed by WorkManager catch-up:
     1. **App Startup (`BooxDayApp` / `MainScreen`):** Launches background Pull → Push **2.5 s after first canvas frame** (so launch latency and splash canvas draw are 0 ms impacted).
     2. **App Resume / Wake from Sleep (`ON_RESUME`):** Runs Pull → Push if `>= 60 s` elapsed since last successful sync OR local `sync_outbox_op` is non-empty.
     3. **Wi-Fi Reconnect Callback (`ConnectivityManager.NetworkCallback`):** While app is in foreground, triggers immediate Pull → Push as soon as BOOX restores Wi-Fi after waking from sleep.
     4. **Pen-Quiet Post-Edit Push (`DeviceSyncWatcher`):** Debounces **10 s after last DB write AND 10 s after last stroke AND `!DrawCanvas.isStylusActiveWithin(5_000L)`**, batching an entire writing session into 1 tiny gzipped upload. **Zero code added to `onRawDrawingTouchPointMoveReceived()` or `handleDraw()`.**
     5. **App Backgrounding (`MainActivity.onStop`):** If `sync_outbox_op` is non-empty, enqueues an immediate one-time `DeviceSyncPushWorker` (`NetworkType.CONNECTED`) so edits made right before closing the cover flush before sleep.
     6. **Manual "Sync Now":** Wired into the existing top-bar Sync button (and Sync settings card) to run immediate Pull → Push alongside calendar/task sync.
2. **Background WorkManager Catch-Up (When Unfrozen):**
   - `DeviceSyncPushWorker` (`OneTimeWorkRequest`, unique name `"device_sync_push"`, `ExistingWorkPolicy.KEEP`, `NetworkType.CONNECTED`, exponential backoff 30 s → 6 h): drains pending outbox once connectivity returns.
   - `DeviceSyncPeriodicWorker` (`PeriodicWorkRequest`, unique name `"device_sync_periodic"`, default every **1 h** or **4 h** user-selectable, `NetworkType.CONNECTED`, `requiresBatteryNotLow = true`): keeps unfrozen tablets fresh while awake.
   - Add Multi-Device Sync to `BooxFreezeTip.shouldShow` (`ui/dialogs/BooxFreezeTip.kt:64-87`) so BOOX users learn how to unfreeze BooxDay if they want closed-app background sync.
3. **Android 10–16 (`minSdk 29..36`) & Low-RAM BOOX Compatibility:**
   - Stream all JSON/GZIP reads & writes (`JsonReader`/`JsonWriter` + `GZIPInputStream`/`GZIPOutputStream`) to stay well within the Go 6's 256 MB `largeHeap` limit.
   - Respect `SQLITE_ID_CHUNK_SIZE = 900` (`DatabaseConstants.kt:9`) for all `IN (:ids)` queries (Android 10/11 SQLite 999 bind limit).
   - Never use JDK 21 / API 35 `List.removeFirst/removeLast/getFirst/getLast` (enforced by `validateAndroidListCompatibility` in `app/build.gradle:380-412`).
   - Run Robolectric tests with `@Config(sdk = [35])` (or `-Drobolectric.enabledSdks=35` on JDK 17).

---

## 10. User Experience & Settings UI Specification

All UI strictly follows `docs/DIALOG_RULEBOOK.md`, `docs/EINKTHEME_CHEATSHEET.md`, and BooxDay's e-ink UI constraints:
- **Compose `Popup` only** (never Android `Dialog`), **`.noRippleClickable {}`** (never `.clickable`), pure **`EInkTheme.*`** black/white tokens, minimum `44.dp` (`42.dp` compact) touch targets, singular dismiss mechanism, leftmost `EinkSecondaryButton` (`Cancel`/`Close`), middle destructive/secondary, rightmost `ActionButton` (specific verbs; never "OK"/"Yes"/"Confirm").
- **Method-size & pen-blocking safety:** Hosted inside `SettingsDialogsHost.kt` (new `multi_device_sync` dialog key registered with `UnifiedOverlayRegistry.Overlay`), keeping `MainScreen`'s root lambda and `SharedToolbar` untouched!

### 10.1 Settings Entry & Attention Badges
- **`SettingsMenu.kt`:** Add **"Multi-Device Sync"** under **Data** (right above `Data & Backup`, with a subtle attention dot when action is needed) — keeping Sync and Backup visibly distinct and adjacent.
- **`SettingsAttention.kt`:** Add `SettingsPlace.MULTI_DEVICE_SYNC`. Badge triggers ONLY on actionable user blockers when Sync is ON:
  - Cloud authentication expired (`Reconnect`),
  - Cloud `BooxDay/Sync` folder trashed/missing,
  - Sync paused by mass-delete circuit breaker or post-restore choice,
  - Repeated sync errors (`>= 3` consecutive failures).

### 10.2 Multi-Device Sync Dialog (`ui/dialogs/MultiDeviceSyncDialog.kt`)

1. **Off / Setup Flow (3 simple steps, minimal taps):**
   - **Step 1 — Choose Cloud Storage:** Radio/card list:
     - `Google Drive` *(reuses signed-in Google account with 1 tap, or offers Sign In; stores in `BooxDay/Sync`)*
     - `OneDrive (Personal account)` *(reuses connected personal Microsoft account, or signs in; clearly notes personal accounts only)*
     - `WebDAV / Nextcloud` *(HTTPS URL + username + app password form inside `KeyboardSafePopup`, reusing CalDAV's `"Trust This Server"` cert flow)*
   - **Step 2 — Device Name & Initial Reconciliation:**
     - Pre-filled editable device name (e.g., `"BOOX Go 10.3"`).
     - Automatic check of `BooxDay/Sync/manifest.json`:
       - Fresh cloud → `"Ready to start syncing your planner to BooxDay/Sync."` → `[Cancel]` `[Turn On Sync]`
       - Existing cloud, empty device → `"Found synced data from [BOOX Go 10.3]. Your memos, tasks, and local events will download automatically."` → `[Cancel]` `[Start Sync]`
       - Existing cloud + existing local data → `"Found synced data from [BOOX Go 10.3]. Both devices' data will be merged safely."` + optional `"Save Local Backup First"` → `[Cancel]` `[Merge & Start Sync]`
2. **On / Status View:**
   - **Status Header:** Clear static status line (no animated e-ink spinners; static `EinkLoadingDots` while syncing): e.g., `"Up to date · Last synced 2 min ago"`, `"Syncing… (3 changes)"`, `"Waiting for Wi-Fi · 5 changes saved locally"`, or actionable error banner with direct fix button (`Reconnect`, `Review Deletions`, `Recover Sync Folder`).
   - **Action Row:** `[Sync Now]` (primary) + `"Auto-sync: On (every 1 hr & on open)"` selector (`1 hr`, `4 hr`, `Manual + on open`).
   - **Cloud Account Card:** Shows provider (`Google Drive`, `OneDrive`, or `WebDAV`), account email/URL, folder path (`BooxDay/Sync`), and synced storage estimate.
   - **Connected Devices Card:** Lists every device from `sync_peer_cursor` + self (Device Name, Model, Screen size class, Last synced time) with ability to rename this device or remove an old/retired device from the list.
   - **Recovery & Turn Off Section:**
     - `Force Full Re-Sync` (rebuilds local sync cursors & merges latest snapshot + all ops safely without deleting local data),
     - `Copy Sync Diagnostics` (copies sanitized status/error counters—zero user content, emails partially redacted—for troubleshooting),
     - `Turn Off Sync` (confirmation dialog explaining local data and cloud files remain intact).

---

## 11. Security, Privacy & Data Integrity Safeguards

1. **Zero Secret Leakage:** OpenRouter API keys (`UserApiKeyStore`), CalDAV/WebDAV passwords (`AccountSecretStore`), OAuth/MSAL tokens, and `boox_day_google_auth` are strictly excluded from all sync payloads and logs.
2. **Encrypted Local Credential Storage:** WebDAV sync passwords use `AccountSecretStore` (Android Keystore AES-256-GCM, fail-closed); Google and Microsoft tokens remain managed by Google Play Services and MSAL.
3. **End-to-End Integrity:**
   - Every op batch includes `opsSha256`; receiving devices verify SHA-256 before parsing/applying.
   - Every media blob is named `<sha256>.bin`; downloads verify SHA-256 into a `.tmp` file before atomic rename into `filesDir/booxdaydb/images/` or `backgrounds/`.
   - All Room applies run inside a single `db.withTransaction { ... }` with `PRAGMA foreign_key_check` assertions in debug/tests and `PagePersistenceWriter` serialization.
4. **Interrupted Transfer & Crash Idempotency:**
   - Because op files are immutable and uniquely named `<seq>_<batchUuid>.json.gz`, an interrupted upload leaves `batchSeq` uncommitted in `sync_outbox_op` and retries safely; if the previous upload actually completed before the drop, the peer deduplicates by `opId` (`sync_entity_meta`) and `seq`.
   - Receiving devices only advance `sync_peer_cursor.lastAppliedSeq` inside the same Room transaction that applies that batch's ops! Crash mid-apply rolls back both data and cursor atomically.
5. **Log Redaction (Mandatory Rule):** Never log stroke points, memo text, task text, event titles, OCR text, passwords, tokens, or raw JSON payloads at `Log.w`/`Log.e` (release builds retain warnings/errors and crash reports attach the last 150 lines). Log only op counts, batch seqs, byte lengths, and error codes.
6. **Privacy Policy Update (Required Before Release):** Update both `docs/google-verification/site/privacy/index.html` and live `booxday.com/privacy.html` (with owner wording approval) to describe Multi-Device Sync on Google Drive (`BooxDay/Sync`), OneDrive (`OneDrive > Apps > BooxDay > Sync`), and user-configured WebDAV servers.

---

## 12. Phased Implementation Roadmap (Agent-Executable)

Each phase is independently buildable, testable with focused JVM/Robolectric unit tests, and leaves the app shippable with Multi-Device Sync gated behind `BuildConfig.MULTI_DEVICE_SYNC_ENABLED` until Phase 6 completes.

| Phase | Name | Dependencies | Complexity | Est. Effort | Primary Deliverables |
|---|---|---|---|---|---|
| **Phase 0** | Prerequisite Fixes & Hardening | None | Low–Med | 2–3 days | Fix Google Drive per-account credential (`getDriveCredential`), `GoogleCalendarProvider.removeAccount` token guard, `OutlookAuthManager.initialize()` in workers, `pageDao.relinkEvent` gaps, `backgrounds.kt` author-width scaling, manual backup temp-ZIP leak, `backup_rules.xml` exclusions, Drive `nextPageToken` pagination. |
| **Phase 1** | DB v36 Schema, HLC, Device Identity & Change Capture | Phase 0 | Medium | 4–5 days | Room DB v35→v36 migration + exported `36.json`, new `sync_*` tables, `Page` author dimensions, `task.syncTaskId`, `HybridLogicalClock`, Keystore-bound `DeviceIdentityStore`, `DeviceSyncWatcher` + `DeviceSyncScanner` + delete triggers + portable `AppSettings` splitter. |
| **Phase 2** | Sync Engine Core, Merge Rules, Geometry Transform & Safe Live Apply | Phase 1 | High | 6–8 days | Wire codec (gzipped JSON + raw `SB1` base64 + SHA-256), HLC/OR-Set/slot-displacement merge engine, Task row-normalized uniform stroke transform, Memo 1:1 preservation, `LocalCalendar` default unification, `DayPage` blank-page collapse, portable `linkedEventRef`, `DeviceSyncApplier` + `LiveCanvasReloader` + `FakeSyncTransport` multi-device simulator. |
| **Phase 3** | `SyncTransport` Interface & Google Drive Transport (`BooxDay/Sync`) | Phase 2 | Medium | 4–5 days | `SyncTransport` contract, `GoogleDriveSyncTransport` (`drive.file`, `appProperties` folder tagging, duplicate-folder canonical election & drain, trashed-folder detection, exponential backoff), `BooxDay/Backup` + legacy `"BooxDay Backups"` dual-read coexistence in `DriveBackupService`. |
| **Phase 4** | Personal OneDrive & WebDAV/Nextcloud Transports | Phase 3 | Medium | 5–6 days | `OneDriveSyncTransport` (`MicrosoftGraph`, `Apps/BooxDay/Sync/`, `<4 MiB` `PUT` + `>=4 MiB` upload sessions, personal-account guard, legacy root backup coexistence in `OneDriveBackupService`); `WebDavSyncTransport` (`dav4jvm`, `MKCOL`, `PROPFIND Depth:1`, `PUT`/`GET`/`DELETE`, TLS pinning + `AccountSecretStore`, bounded concurrency & `413`/`429` handling). |
| **Phase 5** | Media Blobs, Compaction Snapshots, External TaskSync Interop & Memo OCR Reuse | Phase 4 | Medium–High | 4–5 days | `BlobManager` (content-addressed `images/` + `backgrounds/` with ±7-day priority download), compaction epoch snapshot generator & safe peer-ACK log pruner, dormant-device resync, atomic `task_sync_link` sync + trigger suppression, deterministic recurring keys, optional `MEMO`/`TASK` OCR reuse, post-restore sync pause gate. |
| **Phase 6** | E-Ink Settings UI, Onboarding, BOOX Lifecycle Triggers & Privacy Policy | Phase 5 | Medium | 4–5 days | `MultiDeviceSyncDialog` (`SettingsDialogsHost` + `UnifiedOverlayRegistry`), `SettingsMenu` & `SettingsAttention` hooks, onboarding & merge-preview popups, Connected Devices & Recovery UI, startup/resume/Wi-Fi-reconnect/`onStop` hooks + `DeviceSyncPushWorker` + `DeviceSyncPeriodicWorker` + `BooxFreezeTip` update, Privacy Policy draft + tablet verification. |

**Total Estimated Effort:** ~29–37 engineering days (~6–7.5 weeks across 7 incremental phases).

### Detailed Per-Phase File Map & Exit Criteria

- **Phase 0 files:** `sync/GoogleAuthManager.kt`, `sync/DriveBackupService.kt`, `sync/provider/GoogleCalendarProvider.kt`, `sync/BackgroundSyncWorker.kt`, `sync/SyncWorker.kt`, `sync/LocalEventService.kt`, `viewmodel/EventsViewModel.kt`, `data/db/LocalEventRepository.kt`, `editor/drawing/backgrounds.kt`, `ui/dialogs/DataBackupDialog.kt`, `sync/LocalBackupService.kt`, `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml`.  
  *Exit check:* Focused unit tests (`GoogleDriveCredentialTest`, `GoogleRemoveAccountPreservesDriveTest`, `OutlookWorkerInitTest`, `EventMemoRelinkTest`, `BackgroundAuthorWidthTest`) pass; zero regressions on existing `sync.*` tests.
- **Phase 1 files:** `data/db/DatabaseConstants.kt`, `data/db/Db.kt`, `data/db/Migrations.kt`, `data/db/Page.kt`, `data/db/Task.kt`, `data/db/DeviceSyncEntities.kt` (new), `app/schemas/.../36.json`, new package `devicesync/` (`HybridLogicalClock.kt`, `DeviceIdentity.kt`, `PortableSettings.kt`, `DeviceSyncWatcher.kt`, `DeviceSyncScanner.kt`).  
  *Exit check:* `Migration35To36Test` (v29→36 & v35→36), `HybridLogicalClockTest`, `DeviceIdentityCloneTest`, `DeviceSyncScannerTest` pass on JVM/Robolectric (`sdk = [35]`).
- **Phase 2 files:** `devicesync/` (`SyncWireModels.kt`, `SyncBatchCodec.kt`, `TaskStrokeProjector.kt`, `SyncMergeEngine.kt`, `PortableEventRef.kt`, `DeviceSyncApplier.kt`, `LiveCanvasReloader.kt`, `DeviceSyncEngine.kt`).  
  *Exit check:* Multi-device simulation suite (`MultiDeviceSyncSimulationTest`) passes 100% of simultaneous-edit, clock-skew, task-slot-collision, blank-day-collapse, 4-screen-geometry, and live-reload tests using in-memory `FakeSyncTransport`.
- **Phase 3 files:** `devicesync/transport/` (`SyncTransport.kt`, `GoogleDriveSyncTransport.kt`), `sync/DriveBackupService.kt` (dual-read `BooxDay/Backup` + legacy `"BooxDay Backups"`).  
  *Exit check:* `GoogleDriveSyncTransportTest` (duplicate folders, trashed root, pagination, 429 backoff, `appProperties` rename survival) + `DriveBackupLegacyCoexistenceTest` pass.
- **Phase 4 files:** `devicesync/transport/` (`OneDriveSyncTransport.kt`, `WebDavSyncTransport.kt`), `sync/OneDriveBackupService.kt` (dual-read `Apps/BooxDay/Backup` + legacy root).  
  *Exit check:* `OneDriveSyncTransportTest` (`MockWebServer`: `<4 MiB` PUT, `>=4 MiB` upload session, 401 refresh, 410 delta reset, Work/School 403/404 handling) + `WebDavSyncTransportTest` (`MockWebServer` HTTPS + self-signed cert pin, `MKCOL`, `PROPFIND`, `PUT`, `413`, `429`).
- **Phase 5 files:** `devicesync/` (`BlobManager.kt`, `CompactionManager.kt`, `TaskSyncInterop.kt`, `PostRestoreSyncGate.kt`), `sync/ImportService.kt`, `sync/PostRestore.kt`.  
  *Exit check:* `BlobDeduplicationTest`, `CompactionAndDormantDeviceTest`, `TaskSyncNoDuplicateLoopTest`, `PostRestoreSyncPauseTest` pass.
- **Phase 6 files:** `devicesync/` (`DeviceSyncScheduler.kt`, `DeviceSyncPushWorker.kt`, `DeviceSyncPeriodicWorker.kt`, `DeviceSyncLifecycle.kt`), `BooxDayApp.kt`, `MainActivity.kt`, `ui/dialogs/MultiDeviceSyncDialog.kt`, `ui/views/SettingsDialogsHost.kt`, `ui/calendar/SettingsMenu.kt`, `ui/attention/SettingsAttention.kt`, `ui/dialogs/BooxFreezeTip.kt`, `docs/google-verification/site/privacy/index.html`.  
  *Exit check:* Compose render tests across Go 10.3, Go 6, and Palma 3 screen sizes (`MultiDeviceSyncRenderTest`), `SettingsAttentionTest`, `MainScreen` & `SharedToolbar` dex method-size verification (`< 16,383` units), plus physical multi-tablet verification across owner's BOOX devices.

---

## 13. Comprehensive Testing & Acceptance Criteria

### 13.1 Automated JVM / Robolectric Test Suite (Focused by Risk, `@Config(sdk = [35])`)

Build a deterministic **`FakeSyncTransport`** supporting fault injection (mid-upload disconnects, HTTP 429/500/412, Google Drive duplicate folder creation, folder trashing, arbitrary peer clock skew) and 4 virtual screen profiles (**Go 10.3** `1860×2480`, **Note Mini C** `1536×2048`, **Go 6** `1072×1448`, **Palma 3** `824×1648`).

### 13.2 Mandatory Acceptance Criteria

| # | Scenario | Acceptance Criterion (Must Pass 100%) |
|---|---|---|
| **AC-1** | **Simultaneous Memo Ink Edits** | Device A (Go 10.3) and Device B (Note Mini C) draw different strokes (including Kaleido colour + Brush/Pencil/Marker) on the same day's Memo page while offline. After both sync, **all strokes from both devices appear**, original ARGB colours & SB1 pressure/tilt remain intact, and zero strokes are duplicated or lost. |
| **AC-2** | **Simultaneous Blank-Day Auto-Creation** | Device A and Device B both open a new date offline (generating different `Page.id`s). Case 1: only Device A writes → collapses to 1 page on both devices. Case 2: both write → both pages survive as Page 1 & Page 2 on both devices. |
| **AC-3** | **Simultaneous Task Slot Collision & Multi-Screen Geometry** | Device A (Go 10.3, control column `365.75px`) and Device B (Palma 3, control column `165px`) both handwrite different tasks in row 0 of the same day offline. After sync: **both tasks survive** (one in row 0, one cleanly displaced to row 1), every handwritten task fits inside its target row bounds with preserved aspect ratio, zero ink hides under Go 10.3's control column, and zero ink clips off Palma 3's right edge. |
| **AC-4** | **Task Field Merge & Move Across Devices** | Device A ticks a task complete while Device B sets its priority to `A` and due date offline. Both changes survive. Moving a handwritten task to tomorrow on Device B moves its ink cleanly on Device A without re-uploading stroke bytes or losing recognition. |
| **AC-5** | **Deletion & Tombstone Consistency** | Deleting a memo page, erasing a stroke, clearing a task, or deleting a local event on Device A deletes it on Device B after sync and **never resurrects** when Device B syncs back. Deleting > 20 items triggers the mass-delete safety pause on peers. |
| **AC-6** | **Calendar & External TaskSync Non-Duplication** | With Google/Outlook/CalDAV calendars connected on both tablets + Task Sync enabled, creating/editing/deleting synced events and tasks creates **zero duplicates** in `calendar_events`, `local_events`, Google Tasks, Microsoft To Do, or CalDAV; tablet-only `LocalEvent`s sync across both tablets; meeting memos (`Page.linkedEventId`, including CalDAV meetings) stay attached on both tablets. |
| **AC-7** | **Offline Multi-Day Queue & Interrupted Transfers** | 50 offline edits (strokes, images, tasks, local events, deletes) survive app kill, reboot, and 3 forced mid-upload/mid-download network drops; once online, all 50 converge identically with zero corrupt rows and zero duplicate ops. |
| **AC-8** | **Clock Skew Resilience** | Device A's clock set 2 hours behind Device B's clock (mirroring real BOOX drift): sequential edits A → B → A still converge in causal order via HLC without Device A's newer edit being dropped. |
| **AC-9** | **Auth Expiry & Trashed Folder Recovery** | Revoking Google/OneDrive token or changing WebDAV password transitions status cleanly to `Reconnect` without losing queued local ops; re-authenticating resumes automatically. Trashing `BooxDay/Sync` in Google Drive pauses sync with recovery prompt instead of wiping data or silently creating an orphan empty folder. |
| **AC-10** | **Device Replacement & Dormant Device Catch-Up** | A fresh 3rd tablet joining after compaction downloads 1 snapshot + tail ops and matches Devices A & B completely. A tablet returning after 120 days offline with 5 new offline edits reconciles via snapshot without losing its 5 offline edits. |
| **AC-11** | **Backup Independence & Restore Safety** | Creating/deleting backups in `BooxDay/Backup/` does not disturb `BooxDay/Sync/`. Restoring a legacy backup pauses Sync on restart and prompts the user before overwriting or merging cloud state. |
| **AC-12** | **BOOX UX, Pen Latency & Method-Size Invariants** | Drawing on `DrawCanvas` while a sync runs shows **0 dropped pen points**, zero e-ink flash mid-stroke (remote redraw deferred until 5 s pen-idle), zero ghost ink through Sync popups (`UnifiedOverlayRegistry`), `MainScreen` & `SharedToolbar` remain `< 16,383` dex code units, and waking a sleeping/re-opened BOOX tablet automatically catches up within seconds of Wi-Fi reconnect. |

---

## 14. Assumptions, Technical Limitations, Unresolved Questions & Risks

### 14.1 Verified Technical Limitations & Mitigations

| Limitation (Verified) | Impact | Concrete Mitigation in This Plan |
|---|---|---|
| **Google Drive API v3 has no `If-Match` / `etag` and allows duplicate filenames** | Shared mutable files would race and lose data | Single-writer per-device `ops/<deviceId>/` + `devices/<deviceId>.json` + `appProperties` folder tagging + deterministic duplicate-folder drain |
| **Google Drive `drive.file` folder is user-visible** | User could accidentally rename, move, or trash `BooxDay/Sync` | Identify folders by `appProperties` (survives rename/move); pause with recovery prompt if trashed/404 instead of recreating empty sync root |
| **Microsoft Graph `Files.ReadWrite.AppFolder` does NOT support Work/School accounts** | Microsoft 365 organizational accounts cannot use OneDrive AppFolder sync | Detect and show clear plain-English message directing Work/School users to a Personal Microsoft Account, Google Drive, or WebDAV |
| **Nextcloud / WebDAV PHP `upload_max_filesize` & reverse-proxy `413`/`429` limits** | Monolithic uploads or parallel storms fail | Cap compressed op batches at `<= 4 MiB`, limit WebDAV concurrency to 2, exponential backoff on `429`/`503`, surface clear message on `413` for oversized media blobs |
| **BOOX freezes background apps (`enabled=3`) and kills Wi-Fi in sleep** | Closed-app periodic WorkManager sync will not fire while frozen/asleep | Make startup (+2.5 s), `ON_RESUME`, Wi-Fi reconnect, pen-quiet post-edit, and `onStop` flush primary triggers; surface `BooxFreezeTip` |
| **External `Attachment.filePath` points to `/sdcard/...` books/PDFs** | Multi-hundred-MB external EPUBs/PDFs cannot be uploaded silently into sync | Sync attachment metadata/chip placement; if target path is absent on peer tablet, render chip with clear `"File not on this device"` notice rather than crashing |
| **`EncodePolyline.encode()` truncates instead of rounding (`0.01 px`)** | Re-encoded strokes drift downward by `0.01 px` per save | Immutable strokes never re-encode on wire; fix rounding for one-time Task ingest projection & `TASK_MOVE` shifts |
| **Android Auto Backup / OEM Device Transfer can clone `SharedPreferences`** | Cloning `deviceId` to a new tablet would break the single-writer invariant | Exclude `device_sync.xml` from `backup_rules.xml` & `data_extraction_rules.xml` AND validate Android Keystore HMAC binding on startup |

### 14.2 Remaining Open Questions / Future Follow-Ups (Post-v1 Candidates)

1. **Optional Manual `boox_note_links` Sync (Future Phase):** If a user also runs Onyx Cloud Sync so `.ksync` BOOX Notes share `noteUniqueId` across tablets, syncing `boox_note_links` where `isManualLink == true` (applied only when `noteUniqueId` exists locally) can be added cleanly as a new op type (`BOOX_NOTE_LINK_UPSERT`) without schema breakage.
2. **Optional Client-Side Passphrase E2EE (Future Phase):** The wire envelope reserves `"encryption": "none"` so `"encryption": "aes256gcm-v1"` (Argon2id/PBKDF2 key derivation + per-file random IV + AAD) can be added later as an opt-in privacy toggle.
3. **Sync Conflict History UI (Optional Enhancement):** In v1, concurrent TextAnnotation conflicts create a visible adjacent conflict copy and Task slot collisions auto-displace cleanly; a dedicated "Recent Sync Activity" log view can be added later if users request audit visibility.

### 14.3 Key Risks & Mitigations

- **Risk 1: `LiveCanvasReloader` causing e-ink ghosting or interrupting active writing.**  
  *Mitigation:* Hard 5-second stylus-idle gate (`DrawCanvas.isStylusActiveWithin(5_000L)`), full-screen reflow gate (`TaskPagination.isReflowed`), reuse existing protected `DrawCanvas.forceUpdate` close→blit→delay(100)→open path only while idle, and zero additions to per-stroke hot paths.
- **Risk 2: Task Sync loop between BooxDay Sync and external Google Tasks / To Do / CalDAV.**  
  *Mitigation:* Atomic `task_sync_link` transfer with matching `contentHash`, trigger suppression during remote apply, deterministic recurring IDs, and dedicated multi-device + external-TaskSync loop-prevention tests in Phase 5.
- **Risk 3: `MainScreen` / `SharedToolbar` exceeding ART's 16,383 dex instruction limit.**  
  *Mitigation:* Host all Sync UI in `SettingsDialogsHost.kt` and standalone `ui/dialogs/MultiDeviceSyncDialog.kt`; verify dex method sizes with `dexdump` in Phase 6 before release.
- **Risk 4: Existing users losing visibility of pre-v1.0.68 `"BooxDay Backups"` on Drive or root OneDrive ZIPs.**  
  *Mitigation:* Dual-read backward compatibility in `DriveBackupService` and `OneDriveBackupService` (new backups write to `BooxDay/Backup/`, restore lists both new and legacy locations).
