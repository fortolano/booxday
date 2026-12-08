# BooxDay: Cross-Device Content Plan

**Status:** approved by the owner on 7 Dec 2026, with decisions A to J taken as recommended and K and L decided the same day (section 4). Phase 0 is done (7 Dec 2026). Phase 1 is built, tested, reviewed and checked on three tablets (7 Dec 2026) and is on `main`; two tablet checks are left open (see its "done when" list). Phase 2 is built and tested (7 Dec 2026) and is on `main`; its pen check on a tablet is the owner's (see its "done when" list). The phase 1 tablet checks also found and fixed three faults of Multi-Device Sync itself (see "Found on the tablets" under phase 1).
**Baseline:** `main` at `2890c18` (version 1.0.67, database v36). Multi-Device Sync is merged and switched on in release builds, but no release with it has gone out.
**Research behind it:** `docs/CROSS_DEVICE_CONTENT_RESEARCH.html` (open it in a browser; it has the device table, the comparison with other apps and the pictures). Private copy: https://claude.ai/artifact/EYRfupEzZSWhoXtMHLi5FQ
**Related:** `BOOXDAY_MULTI_DEVICE_SYNC_PLAN.md` (repo root). This plan keeps the memo half of its decision D2 and proposes changing the tasks half.

---

## 0. How to use this document

This is the execution guide for coding sessions. Read it with the project's local `CLAUDE.md`, which holds the working rules, device notes and release steps. If this plan and `CLAUDE.md` disagree, stop and ask the owner.

**For a coding agent, in order:**

1. Read sections 1 to 6 once.
2. Find the first phase in the table below that is not done.
3. Check section 4. Its decisions are taken. Anything it does not cover is asked first: a recommendation is not a yes.
4. Do the phase's tasks in order and tick its "done when" list.
5. At the end of a phase, update the table below and section 4.

**Evidence labels:**

| Label | Meaning |
|---|---|
| Confirmed | Read in the code at `2890c18`. Not necessarily seen on a tablet. |
| Measured | Read from a tablet's data or screen on 7 Dec 2026 (only the Note Mini C was connected). |
| Inferred | Follows from the code but was not run. Prove it before fixing it. |
| Proposed | A design in this plan, approved with it on 7 Dec 2026. UI wording and looks are still shown to the owner one element at a time. |

Paths are relative to `app/src/main/java/com/boox/day/` unless they start with `app/`, `docs/` or a repo-root file. Line numbers are from `2890c18` and will drift, so search by name.

### Phase status

| Phase | Name | Size (estimate) | Blocked by | Status |
|---|---|---|---|---|
| 0 | Check and decide | Small, no app changes | Tablets swapped by the owner | **Done 7 Dec 2026.** W3, W4, W6, W7, W8 confirmed, W4 on the owner's tablets (2.6); the Note Mini C measured and the test set collected (2.7). The Go 10.3's `authorDpi` was read on 7 Dec 2026, once it had synced: 385 (2.6, W2) |
| 1 | One true copy of task ink | Medium to large | Phase 0's checks | **Done 7 Dec 2026, on `main`** (database v37). Open: a fresh install and a closed-app sync seen on a tablet. See "What was built" and "Found on the tablets" under phase 1 |
| 2 | Sheet geometry groundwork | Small to medium | none | **Done 7 Dec 2026, on `main`.** Nothing visible changes. Open: the owner draws with each pen once on a tablet. See "What was built" under phase 2 |
| 3 | Reading a wider page on a smaller screen | Medium to large | Phase 2; the owner's pick for I, on tablets | **Built and on `main` (8 Dec 2026), not released.** A page wider than the screen opens shrunk in plain black (decision I), moves with two fingers, a tap goes to real size with arrows at the edges, "Show whole page" in the menu is the way back; Help topic and a one-time tip. The owner dropped stepping by parts. Seen on the Palma 3, Note Mini C and Go 6 (the drag by the owner on the Go 6). Open: see "Built so far" under phase 3 |
| 4 | Writing across sizes | Medium | Phase 3 | **Built and on `main` (8 Dec 2026), not released.** A pen touch on a shrunk page goes to real size; two notes written apart in the same spot are found at sync and offered on both tablets ("Notes from two tablets overlap here." / Leave It / Move It Below); "Add note" skipped by the owner. Independent review done, findings fixed. Tried by the owner on the Go 6 and Palma 3. Open: see "Built so far" under phase 4 |
| 5 | Tasks on every size | Medium | Phase 1 | **Done and on `main` (8 Dec 2026), not released.** Task ink from another tablet leaves 15% air in the row (owner's pick); text rows skipped by the owner; the fit's edge cases checked. Task 3 (sync a task's place as its order) stays unbuilt: optional, and it needs its own decision |
| 6 | Sideways reading | Large | Phases 3 and 4 | **Not built: skipped by the owner, 8 Dec 2026.** A tap on the shrunk page gives real size at that spot and two fingers move it; to be looked at again only if reading Go 10.3 pages on the small tablets proves a nuisance in real use |
| 7 | Experiments behind an evidence gate | Optional | Phase 0's test set | **Not built: left by the owner, 8 Dec 2026.** Optional, and its test needs about 30 real pages the tablets do not hold |

Sizes: small is days, medium a week or two, large several weeks. The owner approved this order and the release grouping in decision J.

### Rules that bite in this work

- **The pen paths are protected.** `CLAUDE.md` lists them under "Protected fixes" and "Hot paths". This plan adds no code to `onRawDrawingTouchPointMoveReceived` or `handleDraw`, and it keeps the live canvas at scale 1 (section 3). If a phase seems to need a change there, stop and ask.
- **Gesture defaults are protected.** Double tap stays None by default (palm rejection). This plan uses no new default gesture on the writing canvas.
- **`MainScreen` is at 16,238 of 16,383 code units** and `SharedToolbar` at 12,297. Every new block goes in its own composable or inside `SplitOutOfMainScreen { }` / `SplitOutDialogs { }` / `SplitOutOfSharedToolbar { }`. Measure with `dexdump` before each merge.
- **Dead zoom code stays dead.** `PageView.updateZoom`, `updateScroll` and `simpleUpdateZoom` are not revived (see 2.3 for why).
- **UI changes go one element at a time**, proposed to the owner first (`CLAUDE.md` rule 5). Every label in this plan is a proposal.
- **Database:** any schema change needs the version bump, a migration, the exported schema and a migration test. No `INSERT OR REPLACE` on rows with triggers or children.
- **Tests stay focused** (`CLAUDE.md` rule 7): one test per decision or risk, run only the classes for the code that changed, the wider group once before a merge.
- **Independent review** (owner's standing rule): phases 1 and 4 touch sync and can lose data, so each gets one independent review after it is built and checked.

---

## 1. Goal and scope

**Goal:** one true copy of every memo and task, stored at its real physical size, with each device choosing how to show it. Nothing a device does to *show* content may change what is stored or synced.

### In scope

- How a memo written on one screen size is shown, navigated and added to on another.
- How handwritten task ink is stored, synced and fitted to each device's rows.
- The six target devices: Go 10.3, Note Air6 C, Note Mini C, Go 7, Go 6, Palma 3.
- Fixing the weak spots found during the research, once each is confirmed (2.6).

### Out of scope

- Changing how sync transports, merges or orders operations (the op log, HLC clock, Drive/OneDrive/WebDAV).
- Pinch zoom on the writing canvas.
- Rotating the whole app to landscape. Phase 6 is a sideways *reading view* only.
- BOOX Notes integration, exports, backups: they already handle pages wider than the screen (2.2).
- Devices that are not 300 ppi. The model allows for them (3.1) but no phase builds it.

### Terms used in this plan

| Term | Meaning |
|---|---|
| Sheet | A memo page as stored: strokes, text boxes and pictures on a plane with no fixed size. |
| Sheet unit | 1/300 inch. One pixel on all six devices. |
| Real size | Shown at 1 sheet unit = 1 screen pixel. The only state in which the pen writes on a memo. |
| Fit | Screen width ÷ the width the page's content really uses. 100% or more means the page fits. |
| Whole page view | Proposed name for the read-only view that shows a page shrunk to fit. It grows out of today's page map. |
| Part | One screenful of a sheet when stepping down it. A part is a view; it is never a database page. |
| Task ink space | Proposed. The one coordinate space all of a task's ink lives in, measured from the start of the row's writing area. |
| Fitted copy | A task's ink as placed in this device's row. Derived from the original, never uploaded. |

---

## 2. What the app does today (verified)

### 2.1 The devices

| Device | Pixels (upright) | ppi | Real size, mm | Width vs Go 10.3 | Width held sideways | Pen |
|---|---|---|---|---|---|---|
| Go 10.3 | 1860 × 2480 | 300 | 157.5 × 210.0 | 100% | 133% | Wacom-type (first model) or InkSense Plus (Gen II) |
| Note Air6 C | 1860 × 2480 | 300 (colour 150) | 157.5 × 210.0 | 100% | 133% | Pen3 with tilt |
| Note Mini C | 1536 × 2048 | 300 (the tablet reports 320; a line traced along a bank card on 7 Dec 2026 fits 300, see 2.7) | 130.0 × 173.4 | 83% | 110% | InkSight, in the box |
| Go 7 | 1264 × 1680 | 300 | 107.0 × 142.2 | 68% | 90% | Optional InkSense / InkSense Plus |
| Go 6 | 1072 × 1448 | 300 | 90.8 × 122.6 | 58% | 78% | None on the first model; optional InkSense Plus on Gen II |
| Palma 3 | 824 × 1648 | 300 | 69.8 × 139.5 | 44% | 89% | Optional InkSense Plus |

All report 4,096 pressure levels. Sources and what was not verified are in the research report, section 1.

### 2.2 Memo ink and pages

- **Confirmed.** A stroke is points in page pixels, a thickness in pixels and its bounds (`data/db/Stroke.kt:23-53`). The pen writes 5 px, which is 0.42 mm (`editor/state/EditorState.kt:150`). There is no per-stroke record of the device.
- **Confirmed.** A page has no size. `Page` carries `authorCanvasWidth/Height/authorDpi` since v36 (`data/db/Page.kt:40-42`); only picture and PDF backgrounds and export read them (`editor/drawing/backgrounds.kt:297-318`).
- **Confirmed.** `authorDpi` is filled from `metrics.densityDpi` (`devicesync/DeviceSyncScanner.kt`, `LocalDeviceGeometry.fromDevice`). `AppDensity` sets that to 385 on 10.3-inch tablets, so those pages record 385 while the panel is 300.
- **Confirmed.** The view may go anywhere there is content: `editor/MemoViewport.pageArea` is the full screen page plus the content bounds plus a margin. Zoom is 1.
- **Confirmed.** Export and AI page pictures already grow to the content (`io/MemoPageRenderer.frame`, `contentBounds`), and `MemoPageRenderer.blankRows` finds the blank bands where a page can be cut.
- **Measured (Note Mini C, after syncing with the Palma 3).** Pages written on the Palma have ink up to 771 px across, Mini C pages up to 1,468 px, both 5.0 px thick. Memo ink arrives unchanged.

### 2.3 Moving around, zoom, rotation

- **Confirmed.** Two-finger drag moves the view on either axis with an axis lock (`editor/state/MemoPanGesture.kt`, `editor/MemoNavigator.kt` `beginDrag`/`moveBy`/`endDrag`). A small map shows during the drag.
- **Confirmed.** The stand-alone page map already does most of what a whole page view needs: it closes the pen layer (`DrawCanvas.beginMapSession`/`endMapSession`), draws the page shrunk from the loaded strokes (`editor/MemoMapRenderer.kt`, cached by page content version), and a tap jumps the real-size view to that spot (`MemoNavigator.mapTap` → `PageView.jumpTo`). It is 22% × 60% of the view and reachable only in debug builds (`editor/ui/toolbar/Toolbar.kt:2506`).
- **Confirmed.** The only off-screen hint is "more below" (`ui/views/MainScreen.kt:5085-5104`, `ui/FullScreenState.kt`, `editor/ui/toolbar/FullScreenButton.kt`). It counts strokes and pictures only, ignores the scroll position and runs only in the normal view. There is no hint for ink to the right.
- **Confirmed.** Three copies of "where is the content": `MemoPageRenderer.contentBounds`, a private `MemoNavigator.contentBounds`, and `pageContentBottom` in MainScreen. `PageDataManager.computeWidth` and `recomputeHeight` look at strokes only.
- **Confirmed.** `PageView` has a `zoomLevel`, and some code honours it (`copyInput`, pen width × zoom at `DrawCanvas.kt:2469`). Many places do not: page-coordinate rectangles are passed as screen rectangles (`DrawCanvas.kt` 798, 817-858, 917), `panBy` shifts the bitmap as if 1 page px were 1 screen px, picture placement, the page-cut path, `SelectionState`, and the bitmap cache key has no scale. **A zoomed writing canvas would need all of these fixed inside protected code. This plan avoids that.**
- **Confirmed.** All three activities are locked upright in `AndroidManifest.xml`.
- **Confirmed.** Bitmaps are the size of the view (`PageView.windowedBitmap`), never the size of the page. Page pictures are not saved while the view is moved (`PageDataManager.persistPageBitmap` skips when scroll ≠ 0).
- **Confirmed.** The Palma already has its own layout pieces (`LayoutProfiles.isPalmaScreen`, `editor/ui/toolbar/PalmaToolbars.kt`, `EInkTheme.Palma`).

### 2.4 Task ink

- **Confirmed.** Task ink is ordinary strokes on a device-local task page. A stroke belongs to a row by where it sits vertically. Two different rules decide that: sync uses the stroke's midpoint on a 10-row grid (`DeviceSyncScanner.strokeBelongsToRow`), the rest of the app uses the largest overlap (`getDominantRowIndex` in `editor/utils/TaskStrokeMigration.kt`).
- **Confirmed.** Row size is per device: row height = (Tasks canvas height − top offset) ÷ 10; the writing width is the canvas width minus the control column (152 dp, 116 dp on compact screens, 88 dp on the Palma: `editor/ui/TasksOverlay.kt:66`, `EInkTheme`). Measured on the Mini C: canvas height 1,149 px, so rows of about 115 px.
- **Confirmed.** On arrival, `devicesync/TaskStrokeProjector.projectToTargetRow` scales task ink by `min(row height ratio, writing width ratio)`, limited to 0.15-4.0, and clamps every point into the row. The result is saved as the stroke; the original points are dropped (`DeviceSyncApplier.applyStrokeAdd`, 1571-1690). The scale comes from the rows, not the writing: Go 10.3 → Palma 3 is 0.44 for any task.
- **Measured.** The Mini C holds task strokes 5.42 px thick, where the pen writes 5.0: ink enlarged about 8% on arrival.
- **Confirmed.** Fitted copies go back out as if they were originals in ordinary use:
  - Every move, sort or copy of a task rebuilds its strokes with new ids (`createMigratedStrokes`, `editor/utils/TaskStrokeMigration.kt:216`; callers in `data/db/Task.kt`: `moveTaskWithStrokesInTransaction`, `moveTaskRowsInTransaction`, `moveAllTasksFromPage`, `reorderTasksWithStrokes`, the copy paths). The scanner then sends a delete for the old ids and an add for the new ones, built from this device's fitted geometry.
  - `TasksInkLayout.rescaleAll` rewrites every task stroke with delete-then-insert when the Tasks canvas height changes, which sends them all again.
  - Sync snapshots serialise every stroke, including fitted ones, with the compacting device's row frame (`CompactionManager.kt:467-500`).
- **Confirmed.** Strokes moved with `strokeDao.update` (full screen re-paging in `TaskPagination.reflowDay`, slot displacement in the applier) keep their id and are not sent again.
- **Confirmed.** `DeviceSyncApplier` never checks `TaskPagination.isReflowed`, so a remote task change is placed on a 10-row grid even when that day is open on 17-row pages. Only the screen refresh is deferred (`LiveCanvasReloader`).
- **Confirmed.** A device whose Tasks screen was never shown holds back any batch that contains task ink, memo changes included (`DeviceSyncApplier.kt:209-213`).
- **Confirmed.** A row can already show typed text: `TaskTypedTextOverlay` (`editor/ui/TaskDrawingAreaOverlay.kt:65`) draws `typedText`, else `convertedText`. `recognizedText` is deliberately not shown in the row (comment near line 100).
- **Confirmed.** Full screen already re-pages a day from 10 rows to about 17 and back, moving ink without scaling (`tasks/TaskPagination.kt`). The Palma uses its own full screen row height.

### 2.5 Sync format facts that matter here

- **Confirmed.** A stroke op carries the points, the size, the bounds and, for task ink, `taskRowFrame {rowIndex, rowTopPx, rowHeightPx, drawLeftPx, drawWidthPx}` (`devicesync/SyncWireModels.kt:153-179`).
- **Confirmed.** `protocolVersion` is 1 and readers reject anything higher. Unknown fields are ignored. A new optional field inside an op's payload is safe for an older build; a new field on the op itself breaks the batch hash (`SyncBatchCodec.kt:55-58, 173`).
- **Confirmed.** `sync_entity_meta.originDeviceId` records which device made each stroke. `extraMetaJson` is unused for strokes.
- **Confirmed.** Sync has not been released. The only devices running older sync builds are the owner's test tablets, and the Sync dialog has a Re-sync action.

### 2.6 Weak spots to confirm and fix

| # | Weak spot | Evidence | Fixed in |
|---|---|---|---|
| W1 | No sign of ink off to the right; page map is debug-only | Confirmed | Phase 3 |
| W2 | `authorDpi` records the app's layout density, not the panel's | Confirmed in code. Measured on the Note Mini C: its pages hold 300 (the layout density) while its panel reports 320. The Go 10.3's pages hold 385 (read 7 Dec 2026, 36 pages at 1860 x 2480), again the layout density, on a 300 ppi panel; the Palma 3's hold 300 at 824 x 1648 | Phase 2 |
| W3 | Task ink is rewritten on arrival, with a row-based shrink and clamping | **Confirmed** (test, 7 Dec 2026): a short Go 10.3 task arrives on the Palma 3 with a 2.21 px line (44%); a tail below the row line is flattened (height ÷ width 5.5 becomes 4.0). Measured: Palma ink is 5.42 px on the Mini C | Phase 1 |
| W4 | Fitted task ink is sent back out on move, sort, copy, rescale and in snapshots | **Confirmed on tablets** (7 Dec 2026): "Task I", written on the Note Mini C, was moved to another day on the Palma 3. The Mini C's 12 original strokes were deleted by the Palma and replaced by its copies: pen line 5.0 px became 2.85 px, the writing 440 px wide became 245 px (56%). **Confirmed** (tests): the same after a move in the simulation (4.91 px line back on the writer), and a tablet whose Tasks rows change height sends its re-fitted ink out. Snapshots: confirmed in code | Phase 1 |
| W5 | Page templates stay at the first writer's width | Confirmed in code (`resolveBackgroundWidthPx`): picture and PDF backgrounds only; lined and grid pages are not affected. **Can't happen today** (checked 7 Dec 2026): every day page is made with a built-in background (`data/db/DayPage.kt`, `backgroundType = "native"`), the only background picker sets a built-in one (`Toolbar.kt`, `NativeBackgroundDialog`), and nothing in the app gives a page or a notebook a picture or PDF background | Dropped in phase 2; comes back only if picture or PDF templates are ever offered |
| W6 | A Tasks day open in full screen is not protected when remote task changes arrive | **Confirmed** (test, 7 Dec 2026): a task sent for page 2, row 3 lands in row 10 of that page once full screen is closed | Phase 1 |
| W7 | Task ink of different writers in one row is fitted with different scales, so it loses its alignment | **Confirmed** (test, 7 Dec 2026): a tick joined to the end of a Go 10.3 line on the Palma 3 lands 480 px away from it on the Go 10.3 | Phase 1 |
| W8 | A device that never showed Tasks holds back every batch that contains task ink, memo changes included, until the user opens Tasks once. It also sends no task ink until then | **Confirmed** (test, 7 Dec 2026): neither the memo nor the task of such a batch arrives. Not seen on a tablet (that needs a fresh install, which wipes the tablet's data): the fix is checked on a tablet in phase 1 | Phase 1 (decision K: remove the hold) |

The tests are `devicesync/CrossDeviceTaskInkTest` (branch `cross-device-phase1`): seven cases, each failing on the baseline for the weak spot it names. Phase 1 makes them pass (the class has twelve cases now; `devicesync/TaskInkHardCasesTest` holds the twelve from the independent review).

### 2.7 Phase 0 measurements (7 Dec 2026)

- **Note Mini C panel.** A line traced along the long edge of a bank card (85.6 mm, straight for 79.2 mm between its rounded corners) is 974 px long. At 300 ppi that is 82.5 mm, between the two; at 320 ppi it would be 77.3 mm, shorter than the straight part of the edge. So the panel is 300 ppi as listed, and the 320 the tablet reports is not its real density. Either way it is inside the 10% band of 3.1. No ruler was at hand; phase 4's 100 mm check needs one.
- **Device table for S2.** All six devices are taken as 300 ppi (2.1). Only the Note Mini C was in doubt and it is settled above.
- **Test set.** `..\booxday-release\cross-device-test-set\` (out of git), with a README that lists each page's content width and each handwritten task. Four tablets: the Note Mini C and the Go 10.3 as copied on 7 Dec 2026, and copies of the Go 10.3 and the Go 6 from 23 Oct 2026. 17 memo pages with ink (up to 1,835 px wide) and about 26 handwritten task rows (the longest 1,244 px of writing, wider than the Palma 3's whole writing area). Short of the 30 memo pages asked for: the owner's tablets hold little real writing, and most Go 10.3 ink is the promo demo data. Phase 7's test needs more real pages before it can run.
- **Go 10.3.** On 7 Dec 2026 it got a debug build of main (1.0.67) over the 1.0.63 release, in place, with the owner's word that all the tablets are for development. It was meant to stay out of sync until the phase 1 build existed; it was joined to the sync space with that main build the same day. It got the phase 1 debug build on 7 Dec 2026 (in place, database v37): no crash, its 406 task strokes byte-for-byte unchanged, each given its original (22 tasks, box 1494.25 x 138.36), queued to be sent once more as written; the 35 task strokes it holds from the Palma 3's older build are left as shown, without an original. A copy from after the update is in the test set (`go103-2026-12-07-phase1`).

`CLAUDE.md` rule 2 applies: a confirmed bug is fixed in the same work. Rule 4 applies too: state the root cause with evidence before each fix.

---

## 3. The model (decision A, accepted 7 Dec 2026)

### 3.1 Three rules

1. **Content is stored once, in real-size units.** The unit is 1/300 inch. Today's pixels are exactly that on all six devices, so existing memos already comply and nothing is converted.
2. **A view decides what a device shows:** how big, which part, which way up. View state lives on the device. It is never saved into the page and never synced.
3. **Memo writing happens at real size** and goes into the sheet at the spot the user sees (decision B, accepted).

For a future screen that is not 300 ppi, one number per model (its true ppi, checked with a ruler) converts between its pixels and sheet units. Within about 10% of 300 a screen is treated as real size so ink is never re-sampled for a difference nobody can see. That covers the Note Mini C whichever of its two figures is right.

### 3.2 Memos: one sheet, three ways to look at it

| View | What it is | Pen | Built on |
|---|---|---|---|
| Real size | Today's canvas, unchanged | Writes | `DrawCanvas`, `PageView` at scale 1 |
| Whole page | The page shrunk to the screen width, read-only. Tap a spot to go to real size there | Off | The page map (`MemoNavigator` map session, `MemoMapRenderer` or `MemoPageRenderer`) |
| Sideways (phase 6) | The whole page view turned a quarter turn, for the small devices | Off | The whole page view |

**Why the shrunken view is a separate read-only surface (Proposed).** Writing at real size only means the canvas never needs a scale. Making the canvas itself zoom would mean repairing every place in 2.3 that assumes 1 page pixel = 1 screen pixel, inside the protected pen code. The page map already proves the other route: pen layer off, a picture drawn from the strokes, tap to jump.

**Choosing the view when a page opens (decision G, accepted as a starting point):**

| Fit | Opens as |
|---|---|
| 100% or more | Real size. Nothing changes from today |
| 75% to 100% | Whole page, no prompt |
| 55% to 75% | Whole page, with a tip that sideways reads better (once phase 6 exists) |
| under 55% | Whole page as an overview; sideways or typed text is the reading view |

Fit is measured from the content, not from which tablet wrote the page: a Go 10.3 memo that uses only the left 60% of the page opens at real size on a Go 7.

**Parts (dropped by the owner, 8 Dec 2026: no stepping by parts anywhere; two fingers move the page at real size and in the whole page view, and "Show whole page" in the toolbar menu shows the rest. What follows is the plan as first written).** At real size on a page taller or wider than the view, the user steps by parts as well as dragging. Part boundaries are placed in blank rows (`MemoPageRenderer.blankRows`), so a line is never sliced when a blank row is within reach. The counter reads "Page 1 · part 2 of 3" (wording is the owner's call). Stepping is `PageView.jumpTo`, which already exists.

### 3.3 Tasks: a list item with its own ink (decisions C and H, accepted)

- **A task's ink lives in one space per task**, measured from the start of its row's writing area, in sheet units. Every stroke of that task, whoever wrote it, is in that one space.
- **Each device keeps the original** (points, thickness, and the row box it was written in) in a side table, and builds the fitted copy for its own row from it. The `Stroke` table keeps holding the fitted copy, so the canvas, eraser, lasso, recognition and re-paging keep working unchanged.
- **One fit per task per device.** A uniform scale of at most 1 and a shift, the same for every stroke of the task, with no clamping, so it can be reversed exactly:
  - On a device whose row box equals the task's own, the fit is "no change": ink stays where it was written.
  - Otherwise: scale = the smaller of 1, (local writing width ÷ the ink's right edge) and (half the local row height ÷ how far the ink reaches from the row's middle line). Position: left edge to left edge, middle line to middle line.
- **Sync sends and receives only originals.** The existing wire fields already describe "ink plus the box it was written in" (`points` + `taskRowFrame`), so the format needs no new required field (4, decision D).
- **Ink created on a device from existing ink** (eraser pieces, a moved or copied task) is mapped back through the reverse of that device's fit and inherits the task's box. Nothing drifts.
- **Ink the user writes on top of a shrunken task** (decision H): recommended that it is mapped back the same way, so it stays aligned with what it annotates, at the cost of being larger on the device where the task is at real size.

### 3.4 How an edit travels

| Edit on the small device | What is stored | What the large device sees |
|---|---|---|
| Add ink to a memo at real size | New strokes at their sheet position | The ink in the same place, same size, 5 px line. Nothing else moves |
| Erase | The stroke's id is removed (or replaced by its pieces) | The same strokes gone |
| Step through parts, open the whole page view, turn sideways | Nothing | Nothing |
| Tick a task, change its text or day | Task fields, as today | As today |
| Add ink to a task | The stroke in the task's ink space | The ink aligned with the rest of that task's ink |

---

## 4. Decisions (all taken 7 Dec 2026)

| # | Decision | Recommended | Status | Blocks |
|---|---|---|---|---|
| A | Adopt "one sheet at real size, a view per device" | Yes | **Accepted 7 Dec 2026** | Everything |
| B | Memo writing only at real size | Yes. Other apps allow writing while shrunk, and their ink then changes size between devices | Accepted as recommended, 7 Dec 2026 | Phase 4 |
| C | Change the tasks half of sync decision D2: keep the original task ink, fit it for display | Yes | Accepted as recommended, 7 Dec 2026 | Phases 1, 5 |
| D | Do phase 1 before sync's first public release | Yes. Before a release the only fitted copies are on the owner's tablets and a Re-sync clears them; after it, users' tablets need repairing too | Accepted as recommended, 7 Dec 2026 | Phase 1 timing |
| E | Build sideways reading for the small devices | Yes, after phases 3 and 4 | Accepted as recommended, 7 Dec 2026 | Phase 6 |
| F | Typed-text view of memos and word re-wrap | Experiments only, shipped only if the test in phase 7 passes | Accepted as recommended, 7 Dec 2026 | Phase 7 |
| G | The fit thresholds (75% and 55%) | Start there; adjust after seeing real pages on the Go 6 and Palma 3 | Accepted as recommended, 7 Dec 2026. The numbers may be adjusted after real pages are seen on the Go 6 and Palma 3 | Phase 3 |
| H | Ink written over a shrunken task: map it back so it stays aligned (it is then larger on the big tablet), or keep the pen off a shrunken task | Map it back | Accepted as recommended, 7 Dec 2026 | Phases 1, 5 |
| I | How the whole page view is drawn: plain black lines (as the page map is today, works in the fast screen mode) or smooth grey edges with the slower, cleaner screen mode | Decide on the Go 6 and Palma 3 after seeing both | Accepted as recommended, 7 Dec 2026: build both behind a debug switch, then the owner picks on the tablets. **Picked 8 Dec 2026: plain black** (no screen flash; the owner's view and the recommendation agreed). Seen on the Palma 3, not on the Go 6 | Phase 3 |
| J | Release grouping | Phase 1 with the first sync release; phases 2 to 4 together; 5 and 6 each on their own | Accepted as recommended, 7 Dec 2026 | Releases |
| K | Sync never waits for a screen to be opened (W8) | Remove the hold in phase 1 | **Decided by the owner, 7 Dec 2026:** memos and tasks flow to and from a device whether or not the user ever opens Memos or Tasks there. Everything is there when they do open it | Phase 1 |
| L | Put the original task ink in backups | Yes, as an added section; the backup format number stays | **Decided by the owner, 7 Dec 2026:** yes | Phase 1 |

The owner approved the plan "as recommended" on 7 Dec 2026, so the Recommended column is the decision for B to J. Decisions K and L were added the same day. One thing still comes back to the owner during the work, by design: the look of the whole page view (I, on tablets in phase 3). A new decision that comes up is recorded here with its date, and in the project memory.

---

## 5. Implementation sequence

```
Phase 0  check and decide
   │
Phase 1  one true copy of task ink ── before the first sync release (decision D)
   │
Phase 2  sheet geometry groundwork ── no visible change
   │
Phase 3  whole page view, parts, edge marks ── reading
   │
Phase 4  write here, add note, overlap check ── writing
   │
Phase 5  tasks on every size        Phase 6  sideways reading        Phase 7  experiments
```

Phases 1 and 2 touch different code and can run side by side if two sessions are available (phase 1: `devicesync/`, `data/db/`, `editor/utils/TaskStrokeMigration.kt`, `editor/utils/TasksInkLayout.kt`; phase 2: `editor/`, `io/`, `ui/`). Phases 5, 6 and 7 are independent of each other.

---

## 6. Shared components (new, Proposed)

| # | Component | Where | Used by | Notes |
|---|---|---|---|---|
| S1 | `SheetGeometry`: one function for a page's content bounds (strokes, pictures, attachments, text boxes) and its blank rows | `editor/` (pure Kotlin + `RectF`) | Phases 2, 3, 4 | Replaces the three copies in 2.3. `MemoPageRenderer.contentBounds`/`blankRows` move here or delegate to it |
| S2 | `DevicePanel`: model → pixels, true ppi, class (large, medium, small tablet, handheld) | `compat/` or `ui/theme/` | Phases 2, 3, 5, 6 | A small table for the six devices, with a safe fallback for unknown models (treat as 300). `LayoutProfiles` keeps its job for layout; this is for physical size |
| S3 | `MemoView`: given content bounds, view size and device class, returns the fit, the opening view and the list of parts | `editor/` (pure) | Phases 3, 4, 6 | All thresholds in one place (decision G) |
| S4 | `MemoOffscreenInk`: which edges have ink beyond them, for the view shown now | `editor/` (pure) + a small composable | Phase 3 | Replaces `memoHasMoreBelow` and its MainScreen computation |
| S5 | `TaskInkFit`: the fit and its reverse for one task on one device | `tasks/` (pure) | Phases 1, 5 | Replaces `TaskStrokeProjector.projectToTargetRow`. `translateToRow` stays for same-device row moves |
| S6 | `task_ink_origin` table and its DAO | `data/db/` | Phase 1 | See phase 1 |
| S7 | `TaskInkStore`: the only code that writes the origin table and rebuilds fitted copies | `tasks/` | Phases 1, 5 | Called by the applier, the scanner's reconcile step, `createMigratedStrokes` and `TasksInkLayout` |

---

## 7. Phases

### Phase 0: Check and decide

No app changes. For the tablet items the owner swaps the tablets on the one USB port.

**Tasks**

1. **Ruler test.** Draw a 100 mm line on a memo on the Go 10.3, sync, and measure it on each tablet at real size. Settles the Note Mini C's 300 vs 320 question and fills S2.
2. **Confirm W2:** read `authorDpi` from a Go 10.3 database copy (expect 385).
3. **Confirm W4 on two tablets:** write a task on A, sync to B, move it to another day on B, sync back; compare A's stroke bytes before and after. Then change B's Tasks canvas height (full screen on and off does not count; the normal view height must change) and repeat.
4. **Confirm W5, W6, W7** with one small case each. **See W8 once** before it is removed: a fresh install with sync on that stays on Memos, while another tablet sends a memo and a handwritten task.
5. **Collect a test set:** about 30 real memo pages and 30 handwritten tasks from the owner's tablets, as database copies kept on the PC and out of git. Note for each page its content width, so the fit table (decision G) can be checked against real pages.

**Done when:** each weak spot is marked Confirmed or dropped in 2.6; S2's table is filled from measurements.

---

### Phase 1: One true copy of task ink

Decisions C, D and H are taken. Independent review: yes (sync, data).

**What changes for the user:** task handwriting looks the same on the tablet that wrote it as before. On other tablets a short task shows at real size where it used to be shrunk, and ink no longer changes a little each time a task is moved or a tablet re-fits its rows.

**Design**

- New table `task_ink_origin` (database v37), one row per task stroke:
  `strokeId` (primary key), `syncTaskId`, `points` (blob, in task ink space), `size`, `frameWidth`, `frameHeight` (the task's row box), `originDeviceId`, `hlc`. Indexed by `syncTaskId`. It goes into backups (decision L, below).
- `Stroke` rows for task ink stay as they are: the fitted copy in page pixels.
- `TaskInkStore` (S7) rules:
  1. **Arrival** (`DeviceSyncApplier.applyStrokeAdd`): save the payload into `task_ink_origin` unchanged, converting an old-style payload by subtracting its frame's `drawLeftPx`/`rowTopPx`. Then rebuild the fitted copies of that task with `TaskInkFit`.
  2. **Local pen ink, eraser pieces** (a task stroke with no origin row, found by the scanner before it builds ops): origin = the stroke mapped back through the reverse of the task's current fit. If the task has no ink yet, its box is this device's row box.
  3. **Move, sort, copy** (`createMigratedStrokes`, the single place new ids are made): copy the origin rows to the new ids unchanged. A move changes the task's row, never its ink.
  4. **Row geometry change** (`TasksInkLayout.ensureInkMatchesRows`): rebuild fitted copies from origins with `strokeDao.update`. `rescaleAll` and its delete-then-insert go away for strokes that have an origin.
  5. **Upload** (scanner and `CompactionManager` snapshots): task stroke payloads are built from origin rows only: points in task ink space, `taskRowFrame = {rowIndex, rowTopPx: 0, rowHeightPx: frameHeight, drawLeftPx: 0, drawWidthPx: frameWidth}`, plus an optional payload field marking it as an original. An older build reads this with its current code and fits it as before.
  6. **Two devices write a task's first ink while offline:** the task's box is the one from the earlier stroke (by HLC); the other device's strokes keep their coordinates, lined up by the row's middle line.
- **Originals in backups (decision L).** A backup must be able to bring task handwriting back exactly as written, on any size of tablet:
  - `sync/BackupSchema.kt`: an added `taskInkOrigins` section with a default of empty, the way `taskSyncLinks` was added. `BackupData.CURRENT_VERSION` stays, so older app versions still restore these backups and skip the section (the schema's own note says they do; prove it with a test).
  - `sync/ExportService.kt` writes the section; `sync/ImportService.kt` restores it, keeps it when it clears the sync metadata (origins are content, not sync state), and rebuilds the fitted copies for the restoring device's rows, at once if its row size is known and otherwise when the rows are first laid out (as in decision K).
  - A backup without the section (made by an older version) restores as today; its task strokes get origin rows from the reconcile step.
  - Local, Drive and OneDrive backups all go through the same export, so all three carry it.
- One row-membership rule: sync uses the same "largest overlap" rule as the rest of the app (`getDominantRowIndex`), so a stroke the app shows in a row is the stroke sync sends for it.
- `DeviceSyncApplier` checks `TaskPagination.isReflowed(date)` and defers task ops for that day until full screen closes (W6), the way `LiveCanvasReloader` already defers the refresh.
- **Sync never waits for a screen (decision K, W8).** With originals stored, nothing about receiving or sending needs this device's row size:
  - Remove the hold in `DeviceSyncApplier` (`SyncApplyDeferredException` when `!tasksMeasured`, around 209-213). A batch with task ink is applied at once: the task, its fields and text, and the ink's origin rows. Memo changes in the same batch are never delayed.
  - Fitted copies are built when the row size is known: at apply time if this device has measured or saved its rows, otherwise the first time the Tasks rows are laid out (the place that sets `GlobalAppSettings.tasksCanvasHeight`, and `TasksInkLayout.ensureInkMatchesRows`). This also covers a background sync with the app closed.
  - The scanner and snapshots no longer skip task ink on a device with unmeasured rows: payloads come from origin rows, which need no local geometry.
  - Until the fitted copy exists, a task with ink still counts as handwritten wherever the app asks (for example the tasks feed's handwritten-row check): read that from the origin rows.

**Tasks**

1. `TaskInkFit` (S5) with tests first: fit then reverse returns the input within 0.01 px; a short Go 10.3 task fits a Palma 3 row at scale 1; a long one shrinks to exactly fit; nothing is clamped; same row box gives "no change".
2. Table, DAO, `MIGRATION_36_37`, exported schema, `Migration36To37Test` (same pattern as `Migration35To36Test`).
3. `TaskInkStore` and the five call sites above. Re-read each file right before editing.
4. Scanner and snapshot payloads from origins; the reconcile step for strokes without an origin row.
5. Applier: store, rebuild, the full screen deferral, the single row rule, and the hold removed (decision K) with the lazy build of fitted copies.
6. Backup: the `taskInkOrigins` section, export, import and the rebuild after restore (decision L).
7. Existing fitted copies from other tablets (origin device is not this one and there is no origin row): keep them, and let a Re-sync from the tablet that wrote them fill the origins. Before a release this affects only the owner's test tablets.
8. Extend `MultiDeviceSyncSimulationTest`: add Go 7 and Note Air6 C profiles; new cases below.

**Done when**

- [x] Task ink sent A → B → A is byte-for-byte unchanged on A, including after B moved the task to another day and sorted the day.
- [x] A third device that joins from B's snapshot gets A's original, not B's fitted copy.
- [x] After B's Tasks canvas height changes, B uploads no stroke ops.
- [x] Ink that pokes outside its row keeps its shape on every device.
- [x] A two-word Go 10.3 task shows at scale 1 on the Palma 3 profile; `ac3` still holds (inside the row, clear of the control column, inside the screen).
- [x] Strokes two devices added to one task stay aligned with each other on both.
- [x] A remote task change that arrives while that day is in full screen is applied after full screen closes, in the right row.
- [x] An older-build payload (page-pixel points with its frame) is accepted and shown.
- [x] A device that has never shown Tasks applies a batch holding a memo and a handwritten task at once: the memo is on screen, the task exists with its text, and its ink origin is stored. Opening Tasks later shows the handwriting, fitted, with no further sync.
- [x] The same device, still without ever showing Tasks, is the source of a snapshot: a third device joining from it gets the task ink originals.
- [x] A background sync with the app closed applies task ink without waiting for the app to be opened. (By test: the saved rows are read from the database when the screen never loaded the settings, and a tablet with unknown rows stores the originals at once. Not yet seen on a tablet.)
- [ ] On tablets: a fresh install with sync on that stays on Memos receives another tablet's memo and task; the task and its handwriting are there the first time Tasks is opened.
- [x] A backup and restore on the same device brings every task ink original back byte-for-byte.
- [x] A Go 10.3 backup restored on the Palma 3 profile shows its handwritten tasks fitted to the Palma's rows, and "update other devices from this backup" sends the originals, not the fitted copies.
- [x] A backup made before this change restores as it does today.
- [x] A backup with the new section decodes with the previous version's schema (the section is skipped, nothing else is lost).
- [x] One real backup and restore on a tablet, with a handwritten task that came from another tablet. (7 Dec 2026, Note Mini C, twice. The first run exposed the restore faults below. The second, on the fixed build: the backup carried all 458 originals and every task's identity; after the restore the app stopped at "Sync Paused After Backup Restore"; after "Merge With Synced Data" all 50 tasks with words were the same tasks in the same rows on the three tablets, the 458 originals byte for byte the same, no ink without an original.)
- [x] On two tablets: write, sync, move, sort, sync back; the ink looks unchanged on the writer. (7 Dec 2026: a task written with the pen on the Note Mini C, 17 strokes; on the Palma 3 it was moved to 10 Dec, moved back and given priority A. After the sync back the Mini C holds the same 17 originals byte for byte and the same fitted strokes byte for byte; the Palma 3 shows it at 87%. There is no Sort command on that screen and the priority change did not reorder the day, so a sort was not exercised on a tablet; it is covered by test.)
- [x] Wider test group once: `devicesync.*`, `tasks.*`, `data.db.*`.

**Found on the tablets (7 Dec 2026), and fixed**

These are faults of Multi-Device Sync as it was on `main`, not of the task ink work; they were found by the tablet checks of this phase.

1. **A row detail changed on another tablet did not show.** A priority set on the Palma 3 was saved on the Note Mini C and the Go 10.3 but not shown until the app restarted: sync writes task rows past `TaskRepository`'s page cache and only asked the screen to reload, which read the remembered page. `LiveCanvasReloader` now forgets the day's remembered pages when a remote change is committed (`CrossDeviceTaskInkTest.priorityChangedOnAnotherTablet_showsOnADayAlreadyOpenHere`). Seen fixed on the three tablets (32 priority changes followed live).
2. **A restore on a synced tablet doubled every typed task on all tablets**, and in Google Tasks and Microsoft To Do (49 tasks; 28 copies in the services with a link, 11 more in To Do without one). Two causes:
   - the pause that waits for the user's choice after a restore was written with `apply()` and lost when the app restarted 27 ms later, so sync ran unasked. It is now saved with `commit()`, before the restore changes a row, after a running sync round has ended (`PostRestoreSyncGate.beginRestore`); Re-Sync All no longer lifts it;
   - a backup did not carry `Task.syncTaskId`, so restored tasks were sent as new tasks. Backups carry it now (an added field, format number unchanged). For a backup without it, a task arriving from another tablet takes over the local task with the same day, creation time and words whose own id never left this tablet (`DeviceSyncApplier.adoptTwinNeverSent`).
   Tests: `TaskInkBackupTest` (the incident replayed, a backup from before identities, two rows with one id), `PostRestoreSyncPauseTest`. Reviewed by GPT 6.2 Astra; its findings on the first version were applied (pause before the restore, handwriting queued under the id given up, two same-word tasks made in the same moment, a duplicate id in a file, stale cache after pre-warming).
3. **Clean-up of the tablets.** Each tablet's database was put back from the copy made before the restore, the phone-service copies were deleted through the app's own outbox, and a snapshot was made so the bad op files are no longer read. Copies of every step are in the test set (`*-incident`, `*-clean`, `*-before-restore-2`, `*-final`).

**Still open after this (not fixed here):**

- A backup from before task identities, restored on the tablet that first sent those tasks, then merged: a tablet does not read its own sync files back, so nothing arrives to take over and those tasks are sent again as new ones. The same gap means "Merge" does not bring back what this tablet itself wrote after the backup. Needs the merge to read the tablet's own files; its own piece of work.
- Two tablets of one sync space using two different task services (here Google Tasks on the Go 10.3, Microsoft To Do on the Mini C): a task carries one link, the two services take it from each other, and copies without a link are left in a service. This is how the 11 To Do leftovers came about.
- A restore reads handwritten tasks again, and the words can come out differently ("Much better" became "Muchbek").
- Not seen on a tablet: a fresh install that stays on Memos (needs a wipe), and a sync with the app closed (BOOX freezes the app when it is closed from adb).

**What was built (7 Dec 2026), and the rulings made on the way**

Code: `tasks/TaskInkFit.kt` (S5), `tasks/TaskInkStore.kt` (S7), `data/db/TaskInkOrigin.kt` (S6, with `TaskInkSchema`), `devicesync/TaskInkWire.kt`, and the changes in `DeviceSyncScanner`, `DeviceSyncApplier`, `CompactionManager`, `TasksInkLayout`, `data/db/Task.kt`, `ExportService`, `ImportService`. Tests: `TaskInkFitTest`, `Migration36To37Test`, `CrossDeviceTaskInkTest`, `TaskInkHardCasesTest`, `TaskInkBackupTest`, and `ac3` on six screens.

Where the build differs from the design above (each is a ruling; none changes what the owner decided):

1. **More columns than listed.** `task_ink_origin` also keeps the pen, colour, pressure range, bounds and creation time (a fitted copy has to be rebuilt from the original alone), and `fittedScale`, which stays on the tablet: the scale its copy was last built with (null: no copy built here yet).
2. **A second small table, `task_ink_removed`** (also v37). The delete trigger on `Stroke` moves a removed original there until `TaskInkStore` has looked at the new ink. Without it, erasing the only stroke of a shrunken task in pieces, moving all its ink with the lasso, or undo made the task smaller for good on the tablet that wrote it. Pieces go back through the fit the task had; a stroke put back unchanged gets its original back byte for byte, also when sync has looked in between. Kept by age (30 days); when a task has no ink left, the strokes that went last say how it was fitted.
3. **The fit is sticky.** Ink written on a tablet is taken back through the scale its task is shown at there (`fittedScale`, decision H). A re-fit happens when ink arrives, when the rows change, after a restore and at the first layout.
4. **The task's box is picked by when its strokes were written** (their own creation time), not by sync time as rule 6 above says: a move, a sort, a copy or a restore gives strokes new ids and sends them again, and the pick must not change with that.
5. **Task ink is sent from the originals that have not been sent yet**, not from `Stroke` rows: a tablet that never laid out Tasks sends what it holds too. A sync reset and a restore mark every original unsent.
6. **Copies from a build before originals (task 7).** A copy this tablet fitted of a stroke another tablet wrote is left as shown and is never sent, in ops or snapshots. The writer's tablet, once on this build, sends each of its own task strokes once more, as written, and that takes the copy's place. **No Re-sync is needed**, and none should be done to "repair" things on a tablet that only holds copies. A task whose only ink is such a copy still counts as having ink (it must not look empty and be deleted everywhere).
7. **Ink that arrives before its task** (one tablet made the task, another wrote on it, a third reads the second one's file first) is kept by the task's id and fitted when the task arrives; a snapshot carries it on.
8. **A day on full screen pages:** a batch that touches it waits as a whole (W6), no snapshot is made meanwhile, and ink on a page of more than ten rows is not given an original until the day is back on pages of ten.
9. **The rows sync reads stored ink with** are the ones `TasksInkLayout` last fitted it to and saved, not a fresh measurement (the ink has not moved to that yet); a background run with the app closed reads them from the database.
10. **Backups** (decision L): the section is keyed by the task's row id (a backup holds no sync ids); the export writes stored originals and works out the missing ones without storing anything; a restore gives each task with handwriting a new sync id, fits the ink to this tablet's rows when they are known and then records these rows in the restored settings.
11. **Locks:** a fitted copy is written with the page's lock taken first and the transaction inside it, the order the editor saves pen strokes in. Sync fits the ink a file changed after its own transaction, never inside it.
12. **Clean-up of originals without a task** only takes ones this tablet had placed in a row (the task was cleared and its ink left there). Ones never placed are waiting for their task; clearing a task (`TaskDao.clearTaskMetadata`) and sync's task delete remove them.

**Independent review** (GPT 6.2 Astra, 7 Dec 2026): 15 findings, then one second look at the critical ones (9 points). Fixed, each with a test that failed first: 1, 2, 3, 5, 7, 8, 9, 12, 13, 14 and the unsafe half of 10; from the second look: sync against the start-up re-fit (locks), undo after sync has looked, the clean-up of waiting ink, the snapshot check repeated after the rows are read, and a damaged file naming a memo stroke. Running the new code on copies of the tablets' own data (Go 10.3: 406 task strokes in 22 tasks) found one more: a comparison a hundredth of a pixel too strict, fixed. Left as they are:

- Finding 10, the rest: a backup made while a day is on full screen pages holds that day's newest ink as strokes only, without originals (it is restored as ink from before originals).
- Finding 11: in the first seconds after the very first start, a task whose ink is not placed yet is skipped by bulk move, copy and Break Down.
- Finding 15: the smallest scale (0.05) is a floor for damaged data, not reachable with real ink.
- Second look, on copies from a build before originals: the mark "this is a copy, not an original" is what sync knows about the stroke, so it is lost when such a tablet moves the task, starts a new sync space or restores a backup before the writer's originals have arrived; a snapshot made by the older build can also fill an original with that build's fitted points. Only the owner's two test tablets hold such copies (no release has had sync). **Handled by procedure:** install this build on every tablet in the sync space, let each sync once, and only then move tasks, restore or re-sync on them; a tablet that joins later joins from a snapshot made by this build.
- Second look: an eraser piece of a stroke that reaches into the next row is given to the task of the row it mostly lies in (the rule for all ink written here), not to the task its stroke belonged to.
- Findings 4 and 6 are about Multi-Device Sync as it is on `main`, for all content and not task ink: a tablet that was away longer than the 90-day window keeps what was erased meanwhile, and "Merge with current synced data" after a restore gives restored tasks new sync ids. Put to the owner as work of its own.

**Risks**

| Risk | Guard |
|---|---|
| A fitted copy and its origin drift apart after a path this plan missed | A debug-only check that rebuilds the fitted copy from the origin and compares; log, never crash (`TaskInkStore.countDrifted`, run by `TasksInkLayout` once per start) |
| Task ink loses its origin through a code path that deletes and recreates strokes | `createMigratedStrokes` is the only id-changing path today (Confirmed); add a test that fails if a task stroke exists without an origin after each repository move |
| Hash or batch rejection on an older build | The marker is inside the payload only (2.5); covered by the older-build test |

---

### Phase 2: Sheet geometry groundwork

Nothing visible changes.

**Tasks**

1. `SheetGeometry` (S1). Point `MemoNavigator`, `MemoPageRenderer`, the "more below" computation and `PageDataManager.computeWidth`/`recomputeHeight` at it. Text boxes and attachments now count everywhere.
2. `DevicePanel` (S2) from phase 0's measurements.
3. W2: write the panel's true ppi into `authorDpi` for new pages; when reading, treat a stored 385 as 300. No schema change.
4. W5 (if confirmed): the template's width follows the page's content width when that is wider than the first writer's.
5. `MemoView` (S3) as pure code with tests. Not used on screen yet.

**Done when**

- [x] `MemoViewportTest`, `MemoMapRendererTest`, `MemoPageExportTest` and `MemoPageContentTest` pass unchanged (13, 4, 17 and 7 cases, 7 Dec 2026).
- [x] One new test per component: bounds include a text box right of all ink (`editor/SheetGeometryTest`); `MemoView` returns the table in 3.2 for the six screen sizes; parts never cut a stroke when a blank row exists inside the screenful (`editor/MemoViewTest`); the device table and the saved ppi (`compat/DevicePanelTest`).
- [x] A page whose only content beyond the screen is a text box can be reached by dragging. **It already could:** `MemoNavigator`'s own copy counted text boxes and file chips. What ignored them was the "more below" mark (ink and pictures only) and the page's height and width (ink only); those count everything now. Pinned by `SheetGeometryTest`.
- [ ] Every pen draws and redraws on one tablet; the pen feels unchanged (no protected code was edited, so no latency re-measure is needed). **Half done:** the build runs on the Go 10.3, the Note Mini C and the Palma 3 without a crash and redraws the ink already on the page. Drawing with each pen needs the owner's hand.

**What was built (7 Dec 2026)**

- **`editor/SheetGeometry`** (S1): `contentBounds` and `blankRows` over ink, pictures, file chips and text boxes. `PageDataManager.contentBounds(pageId)` is the loaded page's answer; `MemoNavigator`, MainScreen's "more below" check, `PageDataManager.recomputeHeight`/`computeWidth` and `MemoPageRenderer.contentBounds`/`blankRows` all read it.
- **`compat/DevicePanel`** (S2): the tablets by their panel pixels (Go 10.3 and Note Air6 C share one entry), 300 ppi each, with a size class (large, medium, small tablet, handheld). An unknown screen is taken as 300 ppi and sized by its short side. **By pixels, not by model name:** the pixels are known for all six, the model strings were never collected for the Go 7, and two models share a panel.
- **W2:** `LocalDeviceGeometry.fromDevice` records `DevicePanel.of(w, h).ppi`, so a new page on a 10.3-inch tablet says 300. `Page.writtenPpi` (`data/db/Page.kt`) is the way to read it and turns an old 385 into 300. Stored values are left as they are; nothing draws from this figure yet. Not seen on a tablet: a new page's saved figure.
- **W5:** dropped, see 2.6.
- **`editor/MemoView`** (S3): `fit` (1 when the page fits, else view width ÷ the width the content needs; also the whole page view's scale), `opening` (100%, 75%, 55%), `parts` (bands that end in a blank row whenever one is inside the screenful; left to right within a band when the page is wider than the view; takes a scale, so the whole page view can step by its own screenfuls) and `plan`. Not used on screen yet. (`parts` and `plan` were removed in phase 3, 8 Dec 2026, when the owner dropped stepping by parts; `wholePageTops` took their place.)

**Choices made while building (the owner can reverse each)**

- Content up to 12 px (1 mm) past the view still counts as fitting (`MemoView.EDGE_SLACK_PX`): a line that ends at the screen edge has bounds a little beyond it, and without the slack the writer's own page would open shrunk.
- `MemoView` does not take the device class: table 3.2 has no row that depends on it. Phase 6 adds it if sideways is offered on the small devices only.
- Fit counts from the page's left edge (or further left when ink lies there), so a narrow note written far to the right still needs its full distance from the edge.

---

### Phase 3: Reading a wider page on a smaller screen

Decision G is taken; decision I is taken too (plain black, 8 Dec 2026). UI goes to the owner one element at a time.

**What changes for the user:** a memo written on a bigger tablet opens with the whole width visible. A tap goes to real size at that spot. Marks at the screen edge show when there is ink beyond it. ~~A long or wide page can be stepped through in parts.~~ (Dropped by the owner, 8 Dec 2026: two fingers move the page.)

**Tasks**

1. **Whole page view.** Grow the page map into a view that fills the Memos area at fit-to-width scale:
   - Session, pen-off and tap-to-jump come from `MemoNavigator` (`openMap`, `beginMapSession`, `mapTap`, `closeMap`). Register it with `UnifiedOverlayRegistry` like other overlays.
   - Picture: `MemoPageRenderer.drawMemoPage` into a view-sized bitmap through `canvas.scale`, off the main thread, cached by page id + content version + size. It must draw markers the way the canvas does (it does not pass `markerDots` today). Decision I picks plain black or smooth grey.
   - Taller than the view at that scale: ~~step down by parts; no free scrolling~~ **changed by the owner, 8 Dec 2026:** it moves up and down with the two-finger drag the real-size page already has, with no buttons, swipe or part label; a hint at the bottom ("Drag with two fingers to see more", the look of the app's toast) stays until the page is moved.
2. **Opening rule** from `MemoView` (3.2). Pages that fit open exactly as today.
3. ~~**Parts at real size.**~~ **Dropped by the owner, 8 Dec 2026:** two fingers already move the page at real size, and "Show whole page" shows the rest. `MemoView.parts` and `plan` are removed. As first written: Next and previous part controls beside the page counter (`Toolbar.kt` `pageNav`, and `PalmaPageNavControl` in `PalmaToolbars.kt`). New toolbar code goes in `SplitOutOfSharedToolbar { }`.
4. **Edge marks** (S4) on all four sides, replacing "more below". ~~Tapping a mark steps one part that way.~~ (No parts any more: what a tap on a mark does, if anything, is the owner's call when the marks are shown.)
5. **A way back to the whole page view** from real size: the toolbar entry that is debug-only today, shown only when the page does not fit.
6. Remote changes while the view is open: redraw from the new content version; keep the reader on the same sheet position, not the same part number.
7. Render tests for the view at the six sizes (pattern: `ui/Phase4UiPolishRenderTest`, add a Palma profile), looked at once by eye.
8. Help text and a first-time tip, wording approved by the owner.

**Done when**

- [ ] A memo written edge to edge on the Go 10.3 opens on each smaller device with all of its ink visible and no gesture.
- [ ] A memo that fits opens exactly as it does today on every device.
- [x] ~~No part boundary crosses a stroke when a blank row is inside the screenful.~~ No parts any more (owner, 8 Dec 2026).
- [x] Opening, paging and closing the view writes no database rows and queues no sync ops (assert on `sync_outbox_op` and the tables' counts). Checked on the Palma 3, 8 Dec 2026: the database copied before and after opening the shrunk page, a tap, "Show whole page" and a tap again: all 42 tables the same row for row, both outboxes empty.
- [ ] No bitmap larger than the view is created; opening the view is one screen refresh; ~~a step is one refresh~~ (no steps: a two-finger drag draws at most one picture every 100 ms).
- [ ] The pen writes normally right after leaving the view (the page map's finish is reused; check on the Go 10.3 and the Note Air6 C, which has the hardware display controller).
- [ ] Method sizes measured: `MainScreen` and `SharedToolbar` under their limits.
- [ ] On tablets: Go 10.3 page on the Palma 3 and on the Note Mini C.

**Built so far (7 Dec 2026, branch `cross-device-phase3`)**

- **The picture:** `editor/MemoWholePage.kt`. `WholePageFrame` is one screenful (a part of the page at the fit-to-width scale); `MemoWholePageRenderer` draws it into a bitmap the size of the view in plain black: ink as unsmoothed black lines at least a pixel wide, markers as the canvas's dots, no screen flash. (A second look, smooth grey with one clean refresh, was built for the owner's pick and removed on 8 Dec 2026 when plain black was picked.) A part's picture ends where the next part begins. Cached by page, content version and part. Test: `editor/MemoWholePageRendererTest`.
- **The session:** `MemoNavigator.showWholePageFromMenu`/`wholePageTap`/`wholePageDragBy`/`closeWholePage`, on the page map's own session (`beginMapSession`/`endMapSession`, so the pen layer is off and comes back the same way). It opens on the part that holds what the real-size view shows. A page, tab or full screen change closes it (`closeMap` closes either). Only for a page wider than the view.
- **On screen:** `editor/ui/MemoWholePageView.kt`, placed beside the page map in MainScreen's canvas host. A tap goes to real size with that spot in the middle. **Moving a long page (owner, 8 Dec 2026):** two fingers drag it up and down (`MemoNavigator.wholePageDragBy`; the range is `MemoView.wholePageTops`, from the page's top to 60 px under its last ink; one picture at a time, at least 100 ms apart). It never moves sideways. The hint "Drag with two fingers to see more" shows only when the shrunk page is longer than the screen and leaves at the first drag; the owner asked for the hint and approved these words on 8 Dec 2026. The parts, the swipe and the "Part 1 of 2" label are gone. **Not checked on a tablet:** the drag and the hint (they need a page both wider and longer than the screen, on the Go 6 or Note Mini C, and two real fingers); how the drag looks on the e-ink screen.
- **The way back (task 5, owner, 8 Dec 2026):** "Show whole page" in the toolbar menu (≡), in every build, only on a Memos page wider than the screen that is shown at real size (`MemoNavigator.canShowWholePage`, `showWholePageFromMenu`; `toolbarMenuTools` in `Toolbar.kt`). The debug-only "Whole page" entry is gone. Seen on the Palma 3: the item is there on the 7 Dec page after a tap and brings the shrunk page back; it is not there on a page that fits.
- **Found on the Palma 3 and fixed:** a map session asked for right after the toolbar menu closed was refused, because the Palma's pen layer comes back about a third of a second after its menu has gone (the page map had the same fault there). `MemoNavigator.beginMapSessionWhenReady` waits for it.
- **Seen on the Palma 3** (the Note Mini C's 7 Dec page, 1,057 px wide, fit 78%): both looks draw, a tap on the line's right end goes to real size there with the pen back, switching to Tasks and back closes the view. Method sizes: `MainScreen` 12,124, `SharedToolbar` 12,292.
- **The opening rule (task 2, 8 Dec 2026):** `MemoNavigator.onPageShown`, called by `MemoNavigationEffects` when a Memos page or the Memos tab comes on screen: it waits for the page's content, and a page wider than the screen opens in the whole page view by itself. A page that fits is not touched. A full screen change puts the view back if it was open (`onCanvasResized`). Seen on the Palma 3: the 7 Dec page opens whole, 8 Dec (fits) opens as before. Not checked: the pen right after leaving the view, the app's cold start on a too-wide page, full screen. The sideways tip and the overview wording (the 75% and 55% steps) are not shown yet: wording is the owner's.
- **The page changes under the view (task 6, 8 Dec 2026):** while the view is open the navigator listens to the canvas's redraw signal (`DrawCanvas.forceUpdate`: a sync from another tablet, Undo on the toolbar) and draws the same place on the page again, at the new scale if the width changed; it closes when the page now fits. The pen stays off meanwhile (the canvas's redraw honours the open map session). Not checked on a tablet.
- **Removed (owner, 8 Dec 2026):** the two "Spike" entries in the debug toolbar menu (drag screen mode, frame gap). `PanSpikeSettings` now holds the released values only (Fast (X), 100 ms).
- **Seen on the Note Mini C (8 Dec 2026):** the Go 10.3's 29 Oct page (1,835 px wide, ink to 1,980) opens shrunk at 84% with the hint; a tap goes to real size and the menu has "Show whole page". The two-finger drag itself is the owner's to try. **Owner, 8 Dec 2026:** a page that opens shrunk no longer shows the old message "More of this page is below. Use Full screen to see it all." (`MainScreen` `pageOpensShrunk`); it showed first, in the hint's place. Seen: the Mini C and the Palma 3 show no old message on that page, the Go 10.3 (where the page fits) still does.
- **Edge marks (task 4, owner, 8 Dec 2026, from a sketch):** a small black arrow on white at the middle of each side that has content beyond the screen, only at real size on a page wider than this screen; normal pages are as before, with the arrow under the full screen button. `editor/MemoOffscreenInk` (pure, `MemoOffscreenInkTest`), `EdgeMarksState` and `MemoEdgeMarks` in `editor/ui/MemoWholePageView.kt` (drawn where the whole page view is when that is closed; takes no touches), set by `MemoNavigator.refreshEdgeMarks` at every session change, before the pen comes back. A tap on an arrow does nothing. `memoHasMoreBelow` stays (the owner kept normal pages as they are). Seen on the Note Mini C on the 29 Oct page after a tap: arrows on all four sides. Not checked: the arrows after a two-finger drag, the pen writing next to one, the Palma 3.
- **Seen on the Go 6 (8 Dec 2026, after it joined the sync space):** the Go 10.3's 29 Oct page opens shrunk at 58% with the hint (the range to move is 689 page px). The drag itself is the owner's to try.
- **Help and the tip (task 8, words approved by the owner, 8 Dec 2026):** Help has "Pages from a bigger tablet" at the end of its Memos section (`HelpDialog.kt`); the first page that opens shrunk on a tablet shows "A memo from a bigger tablet opens shrunk. Tap a spot to write there at real size." once (`MemoNavigator.showShrunkPageTipOnce`, device-only prefs `memo_viewport`). The tip seen on the Go 6 (two lines, then the two-finger hint in its place); the Help topic not looked at on a tablet.
- **Owner, 8 Dec 2026:** the two-finger drag on the shrunk page works on the Go 6.
- **Task 7 (render tests at six sizes) not written (8 Dec 2026):** the view was looked at on three real small screens instead (Palma 3, Note Mini C, Go 6), and `MemoViewTest` holds the opening table for all six. The Go 7 is the one small screen not seen.
- **Open after the merge:** the pen right after leaving the view on the Go 10.3 and the Note Air6 C (neither has a page wider than its screen: needs a page from the Note Max, or the Air6 C in hand); the arrows after a real-size drag and a pen stroke next to an arrow, by the owner's hand; the redraw when a sync changes a shrunk page; the Help topic on a tablet; full screen with a shrunk page; the sideways tip waits for phase 6.
- **Wider tests before the merge:** editor, io and tips, 175 pass (`RegularToolbarOverflowTest` was failing on `main` already, with no Resources in a plain JUnit run; it runs on Robolectric now). Method sizes: `MainScreen` 12,124, `SharedToolbar` 12,292.
- **Full screen (8 Dec 2026, before the 1.1.0 build):** on the Go 6 the full screen switch brought a shrunk page back at real size: the switch closed the view before the canvas changed (`FullScreenUi` `beforeChange` → `closeMap`), so `MemoNavigator.onCanvasResized` no longer saw it open. Fixed with `MemoNavigator.beforeCanvasResize` (it remembers the view was open); seen on the Go 6 going into full screen and coming back.
- **Removed (owner, 8 Dec 2026):** the magenta line the canvas drew at this screen's own right edge once the view was moved sideways (`drawMargin` and `showMargin` in `editor/drawing/backgrounds.kt`, an old guide from before this plan). Seen gone on the Note Mini C.

**Risks**

| Risk | Guard |
|---|---|
| Thin lines break up or ghost in the fast screen mode | Decision I is made on the tablets, with both variants built behind a debug switch first |
| The view opening by itself surprises the user | It opens only when the page does not fit; a one-time tip says why; one tap goes to real size |
| Pen layer left off after the view closes | Reuse `endMapSession`; add the case to the tablet check list |

---

### Phase 4: Writing across sizes

Decision B is taken. Independent review: yes (sync, data).

**Tasks**

1. **Write here:** in the whole page view, a tap or the first pen touch goes to real size centred on that spot (the tap part exists). The pen touch that triggered it draws nothing.
2. ~~**Add note**~~ **Skipped by the owner, 8 Dec 2026:** a tap on an empty spot of the shrunk page, or a two-finger drag, already does it; one more menu item was not worth it. As first written: an action that goes to real size at the first free space below the lowest content, at the left edge. Label and place are the owner's call.
3. **Overlap check after a merge:** when applied remote strokes overlap strokes this device wrote since its last sync on the same page, record it on the device (not synced) and show a line on that page offering to move the other tablet's block down. Moving keeps the stroke ids, which sync already carries (`lassoMovedStroke_sameId_arrivesAtItsNewPlace`).
4. Tests: the overlap rule as pure code; one simulation case with two devices adding offline to the same blank area.

**Done when**

- [ ] The 100 mm line from phase 0, drawn on any device, measures 100 mm within 2 mm on every other, and the pen line is 5 px on each.
- [ ] After a small device adds a note, every older stroke on the page is byte-for-byte unchanged on the large device.
- [x] Two offline notes in the same spot are flagged on both devices after sync, never silently stacked; "move below" arrives on the other device. (`MemoOverlapSyncTest`; not yet tried on tablets.)
- [x] ~~"Add note" on a Palma 3 lands inside the Palma's width, below everything, on a page written on a Go 10.3.~~ No Add note (owner, 8 Dec 2026).

**Built so far (8 Dec 2026, branch `cross-device-phase4`, not on `main`)**

- **Task 1:** a pen touch on the whole page view goes to real size there at once (`MemoWholePageView`: a stylus or eraser pointer calls `wholePageTap` on the down and the rest of that touch is swallowed; a finger still taps on lift). Built, not tried with a pen.
- **Task 3, built (8 Dec 2026).** Sync finds its changes by scanning, so a stroke has no reliable "written before the other was seen" time. The tablet that applies another tablet's new memo strokes onto ink of its own that the sender had not seen knows the overlap: ink still in its outbox, and ink it uploaded after the last upload of its that the sender had read (`DeviceDescriptor.peerAcks`; this catches two tablets syncing at the same moment). It keeps an offer on the device (`editor/MemoOverlapStore`, prefs `memo_overlaps`, never in a backup, cleared when the sync space changes) and tells the others with its next upload: `SyncBatchEnvelope.overlaps`, raw JSON outside `ops` and their hash, read leniently, so an older build ignores it and an unreadable hint never stops a batch. This replaces "record it on the device (not synced)": the tablet that uploaded first can never find the overlap by itself, against the done-when line. No stroke is changed by finding it (`DeviceSyncApplier.recordOverlaps`, after the transaction).
- **The rule:** `editor/MemoOverlap` (pure): the other note is the arrived ink lying on mine, with the rest of the arrived ink within a line above or below it and not off to the side. Each tablet offers to move the other one's note; if both are moved apart, the note with the greater first stroke id leaves room for the other, so they cannot land on each other again.
- **On the page:** `MemoOverlapOffer` in `editor/ui/MemoWholePageView.kt`, the toast's look with two actions, words approved by the owner: "A note from another tablet is on top of your writing here." / "Leave It" / "Move It Below". It shows while the two notes still overlap (`MemoNavigator.refreshOverlapOffer`, at page open and after a sync redraw), at real size and over the shrunk page. Move It Below moves what is still on top, under everything, with its stroke ids (`PageView.replaceStrokes`; sync carries it as a move) and goes on the toolbar's Undo.
- **Tests:** `editor/MemoOverlapTest` (5), `devicesync/MemoOverlapSyncTest` (2: two tablets apart, both offered, nothing changed by finding it, the move arrives; a note next to the other is no overlap). The sync test group, 79, passes.
- **Independent review (GPT 6.2 Astra, high, 8 Dec 2026):** nothing lost by the first build, seven findings. Fixed: a damaged hint could stop a good batch; two tablets syncing at the same moment both missed the overlap; both tablets moving apart stacked the notes again; ink in another column on the same line moved with the note; ink already moved clear was moved again; the hint was dropped when its page had not arrived yet; a lost upload reply sent the hint twice; the store was not cleared with the sync space and had one lock per instance. **Left, as rulings:** Undo of the move after another tablet has changed the same strokes puts the old ink back, as Undo of a lasso move does today (the page's undo list is not cleared by a sync: a gap older than this work; cost if wrong: a moved note returns to where it was, or an erased stroke returns). An upload whose reply was lost counts as unseen once more (a rare extra offer). The simultaneous-sync path has no simulation test (the harness runs whole cycles).
- **Tried by the owner on the Go 6 and Palma 3 (8 Dec 2026):** the message showed on both and Move It Below moved the note on both. Changed after it: the words are now "Notes from two tablets overlap here." (the first wording broke into two lines; the owner asked for shorter, the exact words are Claude's pick and the owner's to change), on one line, or words over the two actions under 540 dp (Palma); the note moves to the first free space under the two notes instead of under everything on the page (`MemoOverlap.moveDownBy` with the page's other content as obstacles, gap 36 px). The bar stays until one action is picked; it is per page and shows when that page is on screen. A tablet on an older build shows the stacked notes with no offer (the Go 10.3 and Note Mini C that day): it ignored the hint, and gets the move when one of the others makes it.
- **Owner, 8 Dec 2026:** the shorter words and the nearer move are good on the Go 6 and Palma 3. Wider tests before the merge: editor, devicesync and io, 248 pass.
- **The offer is for the whole memo (owner, 8 Dec 2026, after the merge; branch `overlap-per-day`):** page by page was too much to ask. The bar shows on whichever of the day's pages is on screen while any of them still has two notes on top of each other, with the words "Notes from two tablets overlap in this memo." (Claude's pick for the wider meaning; the owner's to change), and Leave It or Move It Below is carried out on every page of that day (`MemoNavigator.overlappingPages`, `moveOverlapBelow`, `moveOnPageNotOnScreen`: one transaction per page in the page writer's queue, so sync picks each up as a move). Undo covers the page on screen only. An offer whose ink has not arrived is kept and not shown. Built and installed; not tried by hand with two pages.
- **Open after the merge:** the 100 mm ruler line (first done-when item; phase 0 settled the panels at 300 ppi with a bank card, the ruler was never used); the build on the Go 10.3 and Note Mini C (asleep at the time); a pen held down on the shrunk page (task 1) may leave stray ink when the page turns to real size.

---

### Phase 5: Tasks on every size

Phase 1 must be done.

**Tasks**

1. ~~**Text-first rows on the handheld**~~ **Skipped by the owner, 8 Dec 2026:** real Go 10.3 tasks on the Palma 3 and Go 6 are readable as shrunk handwriting, and recognised text can be wrong; to be looked at again only if a real task turns out too small to read. As first written: when a task's fit is below about 60%, show its text in the row (typed, converted, else recognised) with a small mark that handwriting exists, and the handwriting in the task card. Showing recognised text in a row is new (2.4): propose the look to the owner first.
2. **Edge cases of the fit:** a task whose ink is taller than the local row; a task with ink left of the writing area; an empty task with a box but no ink. **Checked 8 Dec 2026, no change needed:** tall ink is scaled between the row's lines (`tallInk_shrinksUntilItIsBetweenTheRowsLines`); nothing is clamped, so ink left of the writing area keeps its shape and place relative to the row, as on the tablet that wrote it (`nothingIsClamped_theShapeOfInkOutsideTheBoxIsKept`); a task with no ink has scale 1 (`TaskInkFit.fit`, first line).
   - **Owner's wish (7 Dec 2026, seen on the Palma 3):** a fitted task fills its row right up to the edges ("SHORT TASK" from the Note Mini C ends on the row's last pixel, at 87%). The owner would like it a little smaller, to leave some air in the row; about 15% was mentioned. Not decided: propose the look here (a margin inside the row, or a flat reduction) and let the owner pick on the tablet. It is display only (one number in `TaskInkFit`), so nothing stored or synced changes.
   - **Built, and kept at 15% by the owner (8 Dec 2026, on `main`):** ink from another tablet may fill 85% of the row's width and height (`TaskInkFit.AIR`), so it ends with air before the row's end and between its lines; ink written on this tablet is not touched. `TaskInkFit.RULE_VERSION` 2: each tablet makes its copies again from the originals once (`TasksInkLayout.fitRuleChanged`, device-only prefs `task_ink_fit`). Seen on the Palma 3: "SHORT TASK" from the Note Mini C is smaller and ends well before the edge. Task ink tests (38) pass.
   - **Ticked tasks (owner, 8 Dec 2026, on `main`):** a ticked task's line was drawn at the middle of the row, so under writing that sits high in its row (the Go 10.3 demo tasks, on every tablet) it looked like a second ruled line. It now goes through the middle of the row's handwriting (`editor/utils/TaskStrikeLine`) and is drawn into the page with the ink (`pageDrawing.drawCompletedStrikes`), in the ink's own grey: as a thin grey line in the Compose layer it came out pure black on the Go 6 whatever its colour. Ticked handwriting and its line are #B8B8B8, and #808080 on the Palma 3 (the owner: the Palma's near black was wrong, the light grey too light on its screen). A ticked row of typed text keeps a Compose line, as dark as its text. Also on the Palma 3 (owner: its lines were too strong): the task column's vertical line takes the row lines' grey, and the checkbox and priority button borders are thinner. Seen on the Palma 3 and the Go 6; a ticked typed task was not looked at.
3. **Later, optional:** sync a task's place as its order in the day's list, not as page and row, so each device pages its own number of rows. Full screen re-paging shows the local half of this already. This changes the task wire fields and needs its own decision.

**Done when**

- [x] No task ink is cut off or under the control column on any of the six sizes (render test + the Palma 3 and Go 6 on a tablet). Seen 8 Dec 2026 on the Palma 3 and the Go 6 (the Go 10.3's 29 Oct tasks, and the Note Mini C's "SHORT TASK"); the fit tests hold the rule for any row. No render test at the six sizes was written.
- [x] ~~A long Go 10.3 task on the Palma 3 is readable as text, and its handwriting opens in one tap.~~ No text rows (owner, 8 Dec 2026).
- [x] ~~Recognised text shown in a row is never saved as the task's typed text.~~ No recognised text is shown in a row.

---

### Phase 6: Sideways reading

Phases 3 and 4 must be done.

**Tasks**

1. The whole page view drawn a quarter turn, with taps mapped back, on the Go 6, Go 7 and Palma 3. The app stays upright; only this view turns.
2. Entry: a control in the whole page view; where the device has a rotation sensor, offer it when the device is turned (never switch without the user's action until the owner has tried it).
3. Moving down the page as in phase 3 (two fingers; stepping by parts was dropped by the owner on 8 Dec 2026).
4. Read-only. Writing sideways is a separate decision after this ships.
5. Later, optional: on the large tablets held sideways, two parts side by side.

**Done when**

- [ ] A full-width Go 10.3 memo reads top to bottom on a Palma 3 with downward steps only, at 89%.
- [ ] Leaving the view returns to the upright app with the pen working.

---

### Phase 7: Experiments behind an evidence gate

Optional.

- **Typed-text view of a memo**, where the page has already been read for search.
- **Word re-wrap:** show a wide page's words re-wrapped at real size.

**Ship only if:** on the 30 real pages from phase 0, at least 95% of lines keep their word order, and the owner prefers it to sideways reading in a side-by-side look. Otherwise drop it. Same rule as the AI options test of 29 Oct 2026.

---

### Definition of done (every phase from 1 on)

- Root cause stated with file and line for every bug fixed (`CLAUDE.md` rule 4).
- Focused tests pass; the phase's wider group ran once.
- `MainScreen` and `SharedToolbar` method sizes measured when either file changed.
- Checked on at least one tablet pair, or "not checked" said plainly in the report.
- The phase table and section 4 updated; `CLAUDE.md` updated where a rule or a key file changed.

---

## 8. Test strategy

### Automated

| Area | Tests |
|---|---|
| Task ink | `TaskInkFitTest` (new), `Migration36To37Test` (new), `MultiDeviceSyncSimulationTest` (extended: six profiles, round trip, snapshot join, mixed writers, full screen day, older-build payload), `DeviceSyncScannerTest`, `TaskPaginationTest`, `PalmaTaskPaginationTest` |
| Sheet and views | `SheetGeometryTest`, `MemoViewTest`, `MemoOffscreenInkTest` (new); `MemoViewportTest`, `MemoMapRendererTest`, `MemoPageExportTest` (existing, must stay green) |
| Screens | One render test per new view at the six sizes |

### On tablets

| Pair | Why |
|---|---|
| Go 10.3 ↔ Palma 3 | The widest gap (44%), and the two shapes |
| Note Mini C ↔ Palma 3 | The pair already set up for live sync |
| Note Air6 C | Hardware display controller: the pen after leaving a pen-off view |
| Go 6 | The narrowest tablet layout; no pen on the first model |

The PC has one USB port for tablets, so the owner swaps them. Judge by what arrives on the other tablet, not by "sync complete" in the log.

### Data integrity checks used throughout

- Byte comparison of a stroke's stored points before and after a round trip.
- Row counts and `sync_outbox_op` before and after any view-only action: both must be unchanged.
- `pragma integrity_check` on a database copy after each migration run.

---

## 9. Migration and backward compatibility

| What | Effect |
|---|---|
| Existing memos | Unchanged. Their pixels are already sheet units |
| Existing handwritten tasks on the tablet that wrote them | Unchanged. An origin row is made for each stroke the first time sync scans it |
| Fitted task ink already received from another tablet | Kept as shown and never sent. Replaced by the original when the tablet that wrote it next syncs with this build (it sends its own task strokes once more); no Re-sync needed |
| A tablet on an older sync build | Keeps syncing. It reads the new task payloads with its current code. Before the first sync release this means only the owner's tablets |
| Database | v36 → v37, two new tables (`task_ink_origin`, `task_ink_removed`), no changes to existing rows |
| Sync format | No protocol number change. One optional marker inside the stroke payload |
| Backups and restore | Unchanged for memos. Backups gain an added section with the original task ink (decision L); the format number stays, older backups restore as today, and older app versions skip the section |
| Exports | Unchanged |

---

## 10. Documentation, website, release

- **Help:** a short topic on memos from a bigger tablet (whole page view, parts, edge marks, add note), written when phase 3 ships.
- **What's new and the website:** per the release steps in `CLAUDE.md`. No new data leaves the tablet in any phase, so the privacy page needs no change.
- **`CLAUDE.md`:** add the model's three rules and the new key files when phase 1 and phase 3 land.

---

## 11. Where this plan refines the research report

| Report said | Plan says | Why |
|---|---|---|
| A "lens" transform shared by drawing, pen input, eraser and selection | The writing canvas stays at scale 1; the shrunken view is a separate read-only surface built on the page map | The canvas's zoom support is half-finished and sits in protected pen code (2.3). Writing only at real size means it never needs a scale |
| Double tap for real size | A single tap inside the read-only view; no new gesture on the writing canvas | Double tap is None by default as palm rejection, a protected setting |
| Smooth grey edges for the shrunken view | Decision I, made on the tablets | The page map draws plain black on purpose, because grey dithers in the fast screen mode |
| A resized task copy "can" travel back out | It does in ordinary use: every move, sort or copy of a task re-uploads its ink from the local copy | Confirmed in the code after the report was written (2.4) |
| Each task stroke keeps its own row box | One ink space per task, shared by all its strokes | Ink from two tablets in one row would otherwise lose its alignment (W7) |
