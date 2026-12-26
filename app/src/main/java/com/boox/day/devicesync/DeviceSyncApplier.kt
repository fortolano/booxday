package com.boox.day.devicesync

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.PagePersistenceWriter
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Folder
import com.boox.day.data.db.Image
import com.boox.day.data.db.Kv
import com.boox.day.data.db.LocalCalendar
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Notebook
import com.boox.day.data.db.Page
import com.boox.day.data.db.RecurringTaskException
import com.boox.day.data.db.RecurringTaskTemplate
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.SyncBlobState
import com.boox.day.data.db.SyncEntityMeta
import com.boox.day.data.db.SyncOutboxOp
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.db.SyncTombstone
import com.boox.day.data.db.Task
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskPagination
import com.boox.day.data.db.TextAnnotation
import com.boox.day.data.db.UnifiedOcrPage
import com.boox.day.data.db.UnifiedOcrText
import com.boox.day.data.db.decodeStrokePoints
import com.boox.day.data.ensureBackgroundsFolder
import com.boox.day.editor.utils.Pen
import com.boox.day.ocr.model.UnifiedOcrStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Date
import java.util.UUID

sealed class ApplyOutcome {
    data class Applied(val summary: RemoteApplySummary) : ApplyOutcome()
    data class MassDeletePaused(val nonEmptyDeleteCount: Int) : ApplyOutcome()
}

/** A batch could not be written. Nothing of it was kept and the peer's cursor did not move: it is tried again. */
class SyncApplyFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A batch can't be placed yet (the Tasks rows were never measured on this device); tried again later. */
class SyncApplyDeferredException(message: String) : Exception(message)

/**
 * Transactional, idempotent, echo-safe remote operation applier (§5.5, §7).
 *
 * - Runs inside `PagePersistenceWriter` + `DeviceSyncSchema.runWithRemoteApplyGuard(db)` so local
 *   delete triggers never echo remote changes back into `sync_outbox_op`.
 * - Enforces the mass-delete circuit breaker (`> 20` non-empty pages/tasks/local events).
 * - Keeps remote Task strokes as they were written (`tasks/TaskInkStore`) and builds this tablet's
 *   fitted copy from them; leaves Memo strokes in natural 1:1 physical pixels with full 32-bit
 *   ARGB colour preserved.
 * - Never waits for a screen to be opened: a tablet whose Tasks rows were never laid out stores
 *   the task and its ink at once and fits the ink when the rows become known.
 * - Atomically transfers/drops `task_sync_link` before mutating `task` rows so `task_sync_row_deleted`
 *   never fires spurious Google Tasks / Microsoft To Do / CalDAV deletions.
 */
class DeviceSyncApplier(
    private val context: Context,
    private val db: AppDatabase,
    private val localDeviceId: String,
    private val hlc: HybridLogicalClock,
    private val geometryProvider: () -> LocalDeviceGeometry = { LocalDeviceGeometry.fromDevice(context) },
    private val activeMemoPageIdProvider: () -> String? = { null },
    private val serializeWrites: Boolean = true,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The pen touched the screen moments ago: ink may still be in memory, not in the database. */
    private val isStylusActive: () -> Boolean = {
        com.boox.day.editor.DrawCanvas.isStylusActiveWithin(LiveCanvasReloader.STYLUS_IDLE_GUARD_MS)
    },
    /** Days whose Tasks are on full screen pages now: their rows are somewhere else until it is closed. */
    private val reflowedDays: () -> Set<String> = { TaskPagination.reflowedDays() },
    /** Notes that landed on top of each other: the offers this tablet shows, and what it tells the others. */
    private val overlapStore: com.boox.day.editor.MemoOverlapStore = com.boox.day.editor.MemoOverlapStore.get(context)
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Only independent content may be shown ahead of a missing file. Stage all or none. */
    internal fun canStage(batch: SyncBatchEnvelope): Boolean = batch.ops.all { op ->
        when (op.type) {
            DeviceSyncOpType.TASK_UPSERT -> decodePayload<TaskPayload>(op)?.let {
                it.parentSyncTaskId == null && it.templateId == null && it.externalSyncLink == null
            } == true
            DeviceSyncOpType.PAGE_UPSERT -> decodePayload<PagePayload>(op)?.let {
                it.notebookId == null && it.parentFolderId == null && it.linkedEventRef == null
            } == true
            // Day pages can create bare page rows. Task ink is stored by stable task identity,
            // even when its row is still in transit. Neither requires a parent to be present.
            DeviceSyncOpType.DAY_PAGE_UPSERT, DeviceSyncOpType.STROKE_ADD -> true
            else -> false
        }
    }

    /** The cursor and every write in this file commit together, including on repeated retries. */
    suspend fun applyBatch(
        envelope: SyncBatchEnvelope,
        peerCursorUpdate: SyncPeerCursor? = null,
        allowMassDeletes: Boolean = false,
        /**
         * The last upload of this tablet the sender had read, by its own record in the cloud; null
         * when not known. Ink this tablet uploaded after that was not on the sender's screen when
         * it wrote what this batch brings.
         */
        senderHasReadMySeq: Long? = null
    ): ApplyOutcome = applyInternal(
        remoteDeviceId = envelope.deviceId,
        ops = envelope.ops.also { this.senderHasReadMySeq = senderHasReadMySeq },
        tombstones = emptyList(),
        peerCursorUpdate = peerCursorUpdate,
        allowMassDeletes = allowMassDeletes
    ).also { outcome ->
        // What the sender found while it applied: the same offer on this tablet. The note it moves
        // is the sender's, the one that reached the cloud second.
        // A hint only: unreadable, or not storable, it is dropped; the batch is in either way.
        // The page may come in a later file, so it is not asked for here: an offer is checked
        // against the page's ink when the page is shown.
        if (outcome is ApplyOutcome.Applied && envelope.overlaps != null) {
            runCatching {
                for (note in json.decodeFromJsonElement<List<MemoOverlapNote>>(envelope.overlaps)) {
                    if (note.pageId.isBlank()) continue
                    overlapStore.addOffer(note.pageId, moveIds = note.senderNote, otherIds = note.otherNote)
                }
            }.onFailure { Log.w(TAG, "Overlap notes not read: ${it.javaClass.simpleName}") }
        }
    }

    /** Set for the batch being applied (batches are applied one at a time). */
    @Volatile private var senderHasReadMySeq: Long? = null

    suspend fun applySnapshot(
        snapshot: SyncSnapshotEnvelope,
        peerCursorsToUpdate: List<SyncPeerCursor> = emptyList(),
        allowMassDeletes: Boolean = false
    ): ApplyOutcome = applyInternal(
        remoteDeviceId = snapshot.createdByDeviceId,
        ops = snapshot.ops,
        tombstones = snapshot.tombstones,
        peerCursorUpdate = null,
        extraPeerCursors = peerCursorsToUpdate,
        allowMassDeletes = allowMassDeletes
    )

    private suspend fun applyInternal(
        remoteDeviceId: String,
        ops: List<SyncWireOp>,
        tombstones: List<SyncTombstoneWire>,
        peerCursorUpdate: SyncPeerCursor?,
        extraPeerCursors: List<SyncPeerCursor> = emptyList(),
        allowMassDeletes: Boolean
    ): ApplyOutcome {
        // "Applied" is only ever reported by applyBlocking itself. The write queue swallows what a
        // write throws, so the failure is carried out by hand: reporting a rolled-back batch as
        // applied let the next file move the cursor past it, and its ops were gone for good.
        var outcome: ApplyOutcome? = null
        var failure: Throwable? = null
        val work: () -> Unit = {
            try {
                outcome = applyBlocking(
                    remoteDeviceId = remoteDeviceId,
                    ops = ops,
                    tombstones = tombstones,
                    peerCursorUpdate = peerCursorUpdate,
                    extraPeerCursors = extraPeerCursors,
                    allowMassDeletes = allowMassDeletes
                )
            } catch (t: Throwable) {
                failure = t
            }
        }
        if (serializeWrites) {
            // The write runs on the writer's own scope. If this cycle is cancelled (sync turned off)
            // it still waits for the write, so nothing is written after the cycle has let go.
            val job = PagePersistenceWriter.submit("device-sync-apply") { work() }
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { job.join() }
        } else {
            work()
        }
        failure?.let { t ->
            if (t is SyncApplyDeferredException || t is kotlinx.coroutines.CancellationException) throw t
            throw SyncApplyFailedException("Remote batch could not be written: ${t.javaClass.simpleName}", t)
        }
        return outcome ?: throw SyncApplyFailedException(uiText(R.string.message_remote_batch_was_not_written))
    }

    private fun applyBlocking(
        remoteDeviceId: String,
        ops: List<SyncWireOp>,
        tombstones: List<SyncTombstoneWire>,
        peerCursorUpdate: SyncPeerCursor?,
        extraPeerCursors: List<SyncPeerCursor>,
        allowMassDeletes: Boolean
    ): ApplyOutcome {
        // 1. Pre-check Mass-Delete Circuit Breaker before mutating DB (AC-5, §7.2)
        if (!allowMassDeletes) {
            val nonEmptyDeletes = countNonEmptyIncomingDeletes(ops)
            if (nonEmptyDeletes > SyncProtocol.MASS_DELETE_THRESHOLD) {
                return ApplyOutcome.MassDeletePaused(nonEmptyDeletes)
            }
        }

        // 2. Sort ops deterministically by dependency rank -> HLC -> opId
        val orderedOps = ops.sortedWith(
            compareBy<SyncWireOp>(
                { opDependencyRank(it.type) },
                { it.hlc },
                { it.opId }
            )
        )

        val modifiedPageIds = LinkedHashSet<String>()
        val modifiedMemoDays = LinkedHashSet<String>()
        val modifiedTaskDays = LinkedHashSet<String>()
        val modifiedEventDays = LinkedHashSet<String>()
        var settingsChanged = false
        val reminders = ReminderChanges()
        var appliedCount = 0

        val pendingParentTaskLinks = mutableListOf<Pair<String, String?>>() // (childSyncTaskId, parentSyncTaskId)
        val pendingDayMeta = LinkedHashMap<String, PendingDayMeta>()
        // Tasks whose ink changed in this batch: their copies on this tablet are fitted once, at the end
        val inkChangedTasks = LinkedHashSet<String>()
        // Memo strokes this batch brought that were not here before (not a moved one arriving again)
        val newMemoStrokes = mutableListOf<Stroke>()

        // A day open in full screen has its tasks on pages of more rows for now. A task placed there
        // by page and row would end in the wrong row, so the batch waits until full screen is closed
        // (the user is looking at that day; nothing else on this tablet is waited for).
        val fullScreenDays = reflowedDays()
        if (fullScreenDays.isNotEmpty() && touchesTaskDay(orderedOps, fullScreenDays)) {
            throw SyncApplyDeferredException("A Tasks day is open in full screen")
        }

        // Keep the batch and cursor together until recovery has put the latest local ink
        // back into Room. In particular, a local retry must not undo an incoming deletion.
        if (com.boox.day.data.UnsavedStrokes.hasFailedSaves() && orderedOps.any {
                it.type == DeviceSyncOpType.STROKE_ADD || it.type == DeviceSyncOpType.STROKE_DELETE ||
                    it.type == DeviceSyncOpType.PAGE_DELETE || it.type == DeviceSyncOpType.DAY_PAGE_DELETE ||
                    it.type == DeviceSyncOpType.TASK_UPSERT || it.type == DeviceSyncOpType.TASK_MOVE ||
                    it.type == DeviceSyncOpType.TASK_DELETE
            }) throw SyncApplyDeferredException("Waiting for local handwriting to save")

        DeviceSyncSchema.runWithRemoteApplyGuard(db) {
            val syncDao = db.deviceSyncDao()
            val geometry = geometryProvider()
            val now = clock()

            // Observe incoming HLCs so local HLC stays causally ahead
            for (op in orderedOps) {
                hlc.receiveRaw(op.hlc)
            }
            for (tb in tombstones) {
                hlc.receiveRaw(tb.deletedHlc)
            }

            // Record snapshot tombstones first (so older ops don't resurrect deleted entities)
            for (tb in tombstones) {
                val existingTb = syncDao.getTombstone(tb.entityType, tb.entityId)
                if (existingTb == null || HlcTimestamp.compareRaw(tb.deletedHlc, existingTb.deletedHlc) > 0) {
                    syncDao.upsertTombstone(
                        SyncTombstone(tb.entityType, tb.entityId, tb.deletedHlc, tb.deletedAt)
                    )
                }
            }

            val links = BatchEventLinks(db)
            val linkedPages = mutableMapOf<String, Pair<String, PagePayload>>()
            for (op in orderedOps) {
                val didApply = when (op.type) {
                    DeviceSyncOpType.FOLDER_UPSERT -> applyFolderUpsert(op, remoteDeviceId)
                    DeviceSyncOpType.FOLDER_DELETE -> applyFolderDelete(op, now)

                    DeviceSyncOpType.NOTEBOOK_UPSERT -> applyNotebookUpsert(op, remoteDeviceId, now)
                    DeviceSyncOpType.NOTEBOOK_DELETE -> applyNotebookDelete(op, now)

                    DeviceSyncOpType.PAGE_UPSERT -> applyPageUpsert(
                        op, remoteDeviceId, links, linkedPages,
                        now, modifiedPageIds
                    )
                    DeviceSyncOpType.PAGE_DELETE -> applyPageDelete(op, now, modifiedPageIds, modifiedMemoDays)

                    DeviceSyncOpType.DAY_PAGE_UPSERT -> applyDayPageUpsert(
                        op, remoteDeviceId, modifiedPageIds, modifiedMemoDays, pendingDayMeta
                    )
                    DeviceSyncOpType.DAY_PAGE_DELETE -> applyDayPageDelete(op, now, modifiedMemoDays)

                    DeviceSyncOpType.RECURRING_TEMPLATE_UPSERT -> applyRecurringTemplateUpsert(op, remoteDeviceId)
                    DeviceSyncOpType.RECURRING_TEMPLATE_DELETE -> applyRecurringTemplateDelete(op, now)

                    DeviceSyncOpType.RECURRING_EXCEPTION_UPSERT -> applyRecurringExceptionUpsert(op, remoteDeviceId)
                    DeviceSyncOpType.RECURRING_EXCEPTION_DELETE -> applyRecurringExceptionDelete(op, now)

                    DeviceSyncOpType.LOCAL_CALENDAR_UPSERT -> applyLocalCalendarUpsert(op, remoteDeviceId)
                    DeviceSyncOpType.LOCAL_CALENDAR_DELETE -> applyLocalCalendarDelete(op, now)

                    DeviceSyncOpType.LOCAL_EVENT_UPSERT -> applyLocalEventUpsert(
                        op, remoteDeviceId, modifiedEventDays, reminders
                    )
                    DeviceSyncOpType.LOCAL_EVENT_DELETE -> applyLocalEventDelete(op, now, modifiedEventDays, reminders)

                    DeviceSyncOpType.TASK_UPSERT, DeviceSyncOpType.TASK_MOVE -> applyTaskUpsert(
                        op, remoteDeviceId, geometry, modifiedPageIds, modifiedTaskDays, pendingParentTaskLinks,
                        inkChangedTasks, reminders
                    )
                    DeviceSyncOpType.TASK_DELETE -> applyTaskDelete(
                        op, remoteDeviceId, geometry, now, modifiedPageIds, modifiedTaskDays, reminders
                    )

                    DeviceSyncOpType.STROKE_ADD -> applyStrokeAdd(
                        op, remoteDeviceId, geometry, modifiedPageIds, modifiedMemoDays, modifiedTaskDays, inkChangedTasks,
                        newMemoStrokes
                    )
                    DeviceSyncOpType.STROKE_DELETE -> applyStrokeDelete(
                        op, remoteDeviceId, now, modifiedPageIds, modifiedMemoDays, modifiedTaskDays, inkChangedTasks
                    )

                    DeviceSyncOpType.TEXT_UPSERT -> applyTextUpsert(op, remoteDeviceId, modifiedPageIds, modifiedMemoDays)
                    DeviceSyncOpType.TEXT_DELETE -> applyTextDelete(op, now, modifiedPageIds, modifiedMemoDays)

                    DeviceSyncOpType.IMAGE_UPSERT -> applyImageUpsert(op, remoteDeviceId, now, modifiedPageIds, modifiedMemoDays)
                    DeviceSyncOpType.IMAGE_DELETE -> applyImageDelete(op, now, modifiedPageIds, modifiedMemoDays)

                    DeviceSyncOpType.ATTACHMENT_UPSERT -> applyAttachmentUpsert(op, remoteDeviceId, modifiedPageIds, modifiedMemoDays)
                    DeviceSyncOpType.ATTACHMENT_DELETE -> applyAttachmentDelete(op, now, modifiedPageIds, modifiedMemoDays)

                    DeviceSyncOpType.SETTINGS_PATCH -> {
                        val changed = applySettingsPatch(op, remoteDeviceId, reminders)
                        if (changed) settingsChanged = true
                        changed
                    }

                    DeviceSyncOpType.OCR_UPSERT -> applyOcrUpsert(op, remoteDeviceId)

                    // Returning false is for a known, already superseded edit. An unknown change
                    // must roll back the batch and leave its cursor available to a newer build.
                    else -> throw SyncIntegrityException(uiText(R.string.message_update_booxday_to_read_this_change))
                }
                if (didApply) {
                    appliedCount++
                    if (op.type == DeviceSyncOpType.LOCAL_EVENT_UPSERT || op.type == DeviceSyncOpType.LOCAL_EVENT_DELETE) {
                        links.invalidate(op.entityId)
                    }
                }
            }

            // A page can precede its local event. Refresh only a changed reference, without
            // reordering writes or restoring metadata from a page deleted later in this batch.
            for ((pageId, entry) in linkedPages) {
                val (eventId, page) = entry
                val finalRef = links.export(eventId)
                if (page.linkedEventRef == finalRef) continue
                val previous = syncDao.getMeta(DeviceSyncEntityType.PAGE, pageId) ?: continue
                val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(page.copy(linkedEventRef = finalRef)))
                syncDao.upsertMeta(previous.copy(contentHash = hash))
            }

            // Day hashes are settled after the batch's pages and ink are in (see finalizeDayPageMeta).
            finalizeDayPageMeta(pendingDayMeta)

            // Second pass: resolve Task parentSyncTaskId -> local parentTaskId now that all tasks exist
            for ((childSyncId, parentSyncId) in pendingParentTaskLinks) {
                val child = db.taskDao().getBySyncTaskId(childSyncId) ?: continue
                val resolvedParentId = parentSyncId?.let { db.taskDao().getBySyncTaskId(it)?.id }
                if (child.parentTaskId != resolvedParentId) {
                    db.taskDao().setParentTask(child.id, resolvedParentId, Date(now))
                }
            }

            // Atomically advance peer cursor(s) inside the same transaction
            peerCursorUpdate?.let { syncDao.upsertPeerCursor(it) }
            for (cursor in extraPeerCursors) {
                syncDao.upsertPeerCursor(cursor)
            }
        }

        // After the transaction: it reads only, and a failure here must not undo the batch
        runCatching { recordOverlaps(newMemoStrokes) }
            .onFailure { Log.w(TAG, "Overlap check failed: ${it.javaClass.simpleName}") }

        // This tablet's copies of the task ink that changed, now that the batch is in and its tasks
        // sit in their rows. After the transaction, not inside it: a copy is written with its
        // page's lock taken first and the database inside (TaskInkStore), and the start-up re-fit
        // takes them in that order on another thread; waiting for a page here with the database
        // held would leave the two waiting for each other. If the app stops between the two, the
        // originals are in and are fitted at the next start. Rows never laid out here: the
        // originals wait and are fitted the first time the rows are known (TasksInkLayout).
        geometryProvider().taskRowsOrNull()?.let { rows ->
            for (syncTaskId in inkChangedTasks) {
                val written = TaskInkStore.fitTask(db, rows, syncTaskId, Date(clock()))
                if (written.isEmpty()) continue
                for (refit in written) {
                    refit.before?.let { modifiedPageIds += it.pageId }
                    modifiedPageIds += refit.after.pageId
                }
                db.taskDao().getBySyncTaskId(syncTaskId)?.let { modifiedTaskDays += it.dayDate }
            }
        }

        return ApplyOutcome.Applied(
            RemoteApplySummary(
                appliedOps = appliedCount,
                modifiedPageIds = modifiedPageIds,
                modifiedMemoDays = modifiedMemoDays,
                modifiedTaskDays = modifiedTaskDays,
                modifiedEventDays = modifiedEventDays,
                settingsChanged = settingsChanged,
                reminders = reminders
            )
        )
    }

    // ── Circuit Breaker Pre-Check ───────────────────────────────────────────────────────────

    private fun countNonEmptyIncomingDeletes(ops: List<SyncWireOp>): Int {
        val syncDao = db.deviceSyncDao()
        val geometry = geometryProvider()
        val seenKeys = HashSet<String>()
        var count = 0
        for (op in ops) {
            val key = "${op.entityType}:${op.entityId}"
            if (!seenKeys.add(key)) continue
            val localMeta = syncDao.getMeta(op.entityType, op.entityId)
            if (localMeta != null && HlcTimestamp.compareRaw(op.hlc, localMeta.lastHlc) < 0) continue

            when (op.type) {
                DeviceSyncOpType.PAGE_DELETE -> {
                    if (db.pageDao().getById(op.entityId) != null && db.strokeDao().pageHasAnyContent(op.entityId)) {
                        count++
                    }
                }
                DeviceSyncOpType.TASK_DELETE -> {
                    val task = db.taskDao().getBySyncTaskId(op.entityId)
                    if (task != null) {
                        val hasInk = TaskInkStore.hasInk(db, task) || taskStrokes(task, geometry).isNotEmpty()
                        if (DeviceSyncScanner.taskHasSyncableContent(task) || hasInk) {
                            count++
                        }
                    }
                }
                DeviceSyncOpType.LOCAL_EVENT_DELETE -> {
                    val evt = runBlocking { db.localEventDao().getById(op.entityId) }
                    if (evt != null && DeviceSyncScanner.isStrictlyLocalEvent(evt)) {
                        count++
                    }
                }
            }
        }
        return count
    }

    // ── Entity Handlers ─────────────────────────────────────────────────────────────────────

    private fun isBlockedByTombstone(entityType: String, entityId: String, opHlc: String): Boolean {
        val tb = db.deviceSyncDao().getTombstone(entityType, entityId) ?: return false
        return tb.deletedHlc.isNotEmpty() && HlcTimestamp.compareRaw(tb.deletedHlc, opHlc) >= 0
    }

    private fun isStaleEntityOp(entityType: String, entityId: String, opHlc: String): Boolean {
        val meta = db.deviceSyncDao().getMeta(entityType, entityId) ?: return false
        return HlcTimestamp.compareRaw(opHlc, meta.lastHlc) <= 0
    }

    private fun applyFolderUpsert(op: SyncWireOp, remoteDeviceId: String): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.FOLDER, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.FOLDER, op.entityId, op.hlc)) return false
        val payload = decodePayload<FolderPayload>(op) ?: return false
        val existing = db.folderDao().getAllFolders().firstOrNull { it.id == payload.id }
        val safeParentId = payload.parentFolderId?.takeIf { pid ->
            db.folderDao().getAllFolders().any { it.id == pid }
        }
        val entity = Folder(
            id = payload.id,
            title = payload.title,
            parentFolderId = safeParentId,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(clock())
        )
        if (existing == null) db.folderDao().create(entity) else db.folderDao().update(entity)
        val canonicalPayload = payload.copy(parentFolderId = safeParentId)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonicalPayload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.FOLDER, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.FOLDER, payload.id)
        return true
    }

    private fun applyFolderDelete(op: SyncWireOp, now: Long): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.FOLDER, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        db.folderDao().delete(op.entityId)
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.FOLDER, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.FOLDER, op.entityId, op.hlc, now))
        return true
    }

    private fun applyNotebookUpsert(op: SyncWireOp, remoteDeviceId: String, now: Long): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.NOTEBOOK, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.NOTEBOOK, op.entityId, op.hlc)) return false
        val payload = decodePayload<NotebookPayload>(op) ?: return false
        val existing = db.notebookDao().getById(payload.id)
        val resolvedBg = resolveIncomingBackground(
            payload.defaultBackground,
            payload.defaultBackgroundBlobSha256,
            payload.defaultBackgroundRelativePath,
            now
        )
        val safeParentId = payload.parentFolderId?.takeIf { pid ->
            db.folderDao().getAllFolders().any { it.id == pid }
        }
        val mergedPageIds = if (existing != null) {
            (existing.pageIds + payload.pageIds).distinct()
        } else {
            payload.pageIds.distinct()
        }
        val entity = Notebook(
            id = payload.id,
            title = payload.title,
            openPageId = existing?.openPageId ?: mergedPageIds.firstOrNull(),
            pageIds = mergedPageIds,
            parentFolderId = safeParentId,
            defaultBackground = resolvedBg,
            defaultBackgroundType = payload.defaultBackgroundType,
            linkedExternalUri = existing?.linkedExternalUri,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(now)
        )
        if (existing == null) db.notebookDao().create(entity) else db.notebookDao().update(entity)
        val canonical = payload.copy(
            pageIds = mergedPageIds,
            parentFolderId = safeParentId,
            defaultBackground = payload.defaultBackgroundBlobSha256?.let { "blob:$it" } ?: resolvedBg
        )
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonical))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.NOTEBOOK, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.NOTEBOOK, payload.id)
        return true
    }

    private fun applyNotebookDelete(op: SyncWireOp, now: Long): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.NOTEBOOK, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        db.notebookDao().delete(op.entityId)
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.NOTEBOOK, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.NOTEBOOK, op.entityId, op.hlc, now))
        return true
    }

    private fun applyPageUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        links: BatchEventLinks,
        linkedPages: MutableMap<String, Pair<String, PagePayload>>,
        now: Long,
        modifiedPageIds: MutableSet<String>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.PAGE, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.PAGE, op.entityId, op.hlc)) return false
        if (PagePersistenceGate.isDeleting(op.entityId)) return false
        val payload = decodePayload<PagePayload>(op) ?: return false

        val existing = db.pageDao().getById(payload.id)
        val resolvedBg = resolveIncomingBackground(
            payload.background,
            payload.backgroundBlobSha256,
            payload.backgroundRelativePath,
            now
        )
        val resolvedEventId = links.resolve(payload.linkedEventRef)
        val unresolvedCalDavJson = if (payload.linkedEventRef?.kind == "CALDAV" && resolvedEventId == null) {
            json.encodeToString(payload.linkedEventRef)
        } else {
            null
        }
        val safeNotebookId = payload.notebookId?.takeIf { db.notebookDao().getById(it) != null }
        val safeFolderId = payload.parentFolderId?.takeIf { pid ->
            db.folderDao().getAllFolders().any { it.id == pid }
        }
        val entity = Page(
            id = payload.id,
            scroll = existing?.scroll ?: 0,
            notebookId = safeNotebookId,
            background = resolvedBg,
            backgroundType = payload.backgroundType,
            parentFolderId = safeFolderId,
            linkedEventId = resolvedEventId ?: existing?.linkedEventId,
            authorCanvasWidth = payload.authorCanvasWidth ?: existing?.authorCanvasWidth,
            authorCanvasHeight = payload.authorCanvasHeight ?: existing?.authorCanvasHeight,
            authorDpi = payload.authorDpi ?: existing?.authorDpi,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(now)
        )
        PagePersistenceGate.withWrite(payload.id) {
            if (existing == null) db.pageDao().create(entity) else db.pageDao().update(entity)
        } ?: return false

        // Compute hash aligned with DeviceSyncScanner (using actual stored Page state)
        val exportRef = links.export(entity.linkedEventId)
        val canonicalPayload = PagePayload(
            id = entity.id,
            notebookId = entity.notebookId,
            parentFolderId = entity.parentFolderId,
            background = payload.backgroundBlobSha256?.let { "blob:$it" } ?: entity.background,
            backgroundType = entity.backgroundType,
            backgroundBlobSha256 = payload.backgroundBlobSha256,
            backgroundRelativePath = payload.backgroundRelativePath,
            linkedEventRef = exportRef,
            authorCanvasWidth = entity.authorCanvasWidth,
            authorCanvasHeight = entity.authorCanvasHeight,
            authorDpi = entity.authorDpi,
            createdAt = entity.createdAt.time
        )
        linkedPages.remove(entity.id)
        entity.linkedEventId?.let { linkedPages[entity.id] = it to canonicalPayload }
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonicalPayload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(
                entityType = DeviceSyncEntityType.PAGE,
                entityId = payload.id,
                lastHlc = op.hlc,
                fieldHlcsJson = null,
                contentHash = hash,
                originDeviceId = remoteDeviceId,
                extraMetaJson = unresolvedCalDavJson
            )
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.PAGE, payload.id)
        modifiedPageIds += payload.id
        return true
    }

    private fun applyPageDelete(
        op: SyncWireOp,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.PAGE, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false

        // The page's own HLC is from when it was made, so it says nothing about ink added since.
        // If this tablet has ink the other one never saw (not sent yet, or the pen is on the page
        // right now), the page is kept and sent again in full: writing wins over a delete made elsewhere.
        val syncDaoForDelete = db.deviceSyncDao()
        val penOnThisPage = activeMemoPageIdProvider() == op.entityId && isStylusActive()
        // (Only for a page this tablet has synced before: with no history at all, e.g. merging an old
        // restored backup, every stroke is "unseen" and a page deleted since would come back.)
        // "Unseen" ink: no meta yet, an add still in the outbox (the scan before this pull has already
        // given offline ink its meta), or stamped after the delete was made.
        if (db.pageDao().getById(op.entityId) != null &&
            (penOnThisPage ||
                (meta != null && (
                    syncDaoForDelete.countUntrackedStrokesOnPage(op.entityId) > 0 ||
                        syncDaoForDelete.countStrokesUnseenByDelete(op.entityId, op.hlc) > 0
                    )))
        ) {
            syncDaoForDelete.deleteMeta(DeviceSyncEntityType.PAGE, op.entityId)
            syncDaoForDelete.deleteStrokeMetaForPage(op.entityId)
            db.dayPageDao().getDateByPageId(op.entityId)?.let {
                syncDaoForDelete.deleteMeta(DeviceSyncEntityType.DAY_PAGE, it)
            }
            pagesKeptAgainstDelete += op.entityId
            HlcTimestamp.parse(op.hlc)?.let { hlc.advancePast(it) }
            return false
        }

        // Remove page reference from any DayPage or Notebook first
        for (dp in db.dayPageDao().getAllDayPages()) {
            if (op.entityId in dp.pageIds) {
                val remaining = dp.pageIds.filterNot { it == op.entityId }
                val newOpen = if (dp.openPageId == op.entityId) remaining.firstOrNull() else dp.openPageId
                if (remaining.isEmpty()) {
                    db.dayPageDao().delete(dp.date)
                } else {
                    db.dayPageDao().update(dp.copy(pageIds = remaining, openPageId = newOpen, updatedAt = Date(now)))
                }
                modifiedMemoDays += dp.date
            }
        }
        for (nb in db.notebookDao().getAllNotebooks()) {
            if (op.entityId in nb.pageIds) {
                val remaining = nb.pageIds.filterNot { it == op.entityId }
                val newOpen = if (nb.openPageId == op.entityId) remaining.firstOrNull() else nb.openPageId
                db.notebookDao().update(nb.copy(pageIds = remaining, openPageId = newOpen, updatedAt = Date(now)))
            }
        }
        db.pageDao().delete(op.entityId)
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.PAGE, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.PAGE, op.entityId, op.hlc, now))
        modifiedPageIds += op.entityId
        return true
    }

    /**
     * Pages a PAGE_DELETE of this pull did not remove (see applyPageDelete). Kept for the whole pull,
     * not one file: the deletes of a page's ink and of its day can be in later files. After the pull
     * the scan gives page, ink and day new stamps, and older deletes are then refused on those.
     */
    private val pagesKeptAgainstDelete = HashSet<String>()

    /** Called by the engine at the start of each sync cycle. */
    fun beginCycle() {
        pagesKeptAgainstDelete.clear()
        tasksKeptAgainstDelete.clear()
    }

    /** What the peers hold for a day after a DAY_PAGE op, kept until the batch's pages and ink are in. */
    private class PendingDayMeta(val remotePageIds: List<String>, val hlc: String, val remoteDeviceId: String)

    private fun applyDayPageUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>,
        pendingDayMeta: MutableMap<String, PendingDayMeta>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.DAY_PAGE, op.entityId, op.hlc)) return false
        val payload = decodePayload<DayPagePayload>(op) ?: return false
        val strokeDao = db.strokeDao()
        val syncDao = db.deviceSyncDao()
        val existing = db.dayPageDao().getByDate(payload.date)

        val tombstonedPages = syncDao.getAllTombstones()
            .filter { it.entityType == DeviceSyncEntityType.PAGE && it.deletedHlc.isNotEmpty() }
            .mapTo(HashSet()) { it.entityId }

        val orderHlcs = HashMap<String, String>()
        for (entry in payload.entries) {
            orderHlcs[entry.pageId] = entry.addedAtHlc
        }
        existing?.pageIds?.forEach { pid ->
            if (pid !in orderHlcs) {
                orderHlcs[pid] = syncDao.getMeta(DeviceSyncEntityType.PAGE, pid)?.lastHlc?.takeIf { it.isNotEmpty() } ?: op.hlc
            }
        }

        // The page under the pen may hold ink that is still only in memory: it is never judged "blank".
        val activeOpenPageId = activeMemoPageIdProvider()
        val pageUnderPen = activeOpenPageId?.takeIf { isStylusActive() }
        val liveRemoteIds = payload.pageIds.filterNot { it in tombstonedPages }.distinct()

        val mergeResult = if (existing == null) {
            SyncMergeEngine.DayPageMergeResult(liveRemoteIds, emptySet())
        } else {
            SyncMergeEngine.mergeDayPages(
                localPageIds = existing.pageIds,
                remotePageIds = payload.pageIds,
                pageHasContent = { pid -> pid == pageUnderPen || !isUntouchedBlankPage(pid, strokeDao) },
                remoteIsAutoCreatedEmpty = payload.isAutoCreatedEmpty,
                tombstonedPageIds = tombstonedPages,
                pageOrderHlc = orderHlcs
            )
        }

        if (mergeResult.mergedPageIds.isEmpty()) return false

        // Same pages as the peer (apart from blanks only this tablet has): take the peer's order, so two
        // tablets that sort differently can't send the day back and forth.
        // The order of the later change wins; if ours is the later one, the lists differ and
        // finalizeDayPageMeta makes the next scan send ours.
        val remoteIdSet = liveRemoteIds.toSet()
        val extras = mergeResult.mergedPageIds.filter { it !in remoteIdSet }
        val samePagesAsPeer = mergeResult.mergedPageIds.containsAll(liveRemoteIds) &&
            extras.all { isLocalOnlyBlankPage(it, strokeDao) }
        val localDayHlc = syncDao.getMeta(DeviceSyncEntityType.DAY_PAGE, payload.date)?.lastHlc
        val remoteOrderIsNewer = localDayHlc == null || HlcTimestamp.compareRaw(op.hlc, localDayHlc) > 0
        val mergedIds = when {
            samePagesAsPeer && remoteOrderIsNewer -> liveRemoteIds + extras
            samePagesAsPeer && existing != null && existing.pageIds.toSet() == mergeResult.mergedPageIds.toSet() ->
                existing.pageIds
            else -> mergeResult.mergedPageIds
        }

        // Ensure every kept pageId exists in Page table before persisting DayPage
        for (pid in mergedIds) {
            ensurePageRow(pid, payload.createdAt, remoteDeviceId)
        }

        val newOpen = when {
            existing?.openPageId != null && existing.openPageId in mergedIds -> existing.openPageId
            else -> mergedIds.first()
        }
        val dayEntity = DayPage(
            date = payload.date,
            pageIds = mergedIds,
            openPageId = newOpen,
            createdAt = existing?.createdAt ?: Date(payload.createdAt),
            updatedAt = Date(clock())
        )
        if (existing == null) db.dayPageDao().insert(dayEntity) else db.dayPageDao().update(dayEntity)

        // Delete dropped untouched auto-created blank local pages silently (inside remote apply guard).
        // CRITICAL: NEVER delete a page that is currently open on screen! If the user starts writing
        // in the millisecond before MainScreen swaps to the new page ID, deleting the Page row causes
        // PageView.saveStrokesToPersistLayer to silently drop every stroke. Leave the row intact while
        // mounted; LiveCanvasReloader immediately switches MainScreen to the canonical page ID.
        for (droppedId in mergeResult.droppedEmptyLocalPageIds) {
            if (droppedId != activeOpenPageId) {
                db.pageDao().delete(droppedId)
            }
            syncDao.deleteMeta(DeviceSyncEntityType.PAGE, droppedId)
            syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.PAGE, droppedId)
        }

        pendingDayMeta[payload.date] = PendingDayMeta(liveRemoteIds, op.hlc, remoteDeviceId)
        syncDao.deleteTombstone(DeviceSyncEntityType.DAY_PAGE, payload.date)
        modifiedMemoDays += payload.date
        modifiedPageIds.addAll(mergedIds)
        return true
    }

    /**
     * Records, for each day a DAY_PAGE op touched, what the PEERS hold. Done at the end of the batch,
     * when the pages and ink that came with it are in, so "is this page still a blank of ours" is
     * judged on the final state.
     * - This tablet's day (as peers should see it) equals the peer's list: the hash of that list is
     *   stored and the next scan sends nothing.
     * - It differs (this tablet has a page the peer doesn't): the hash of the PEER's list is stored,
     *   so the next scan sees a difference and sends the merged day. Storing the merged hash here
     *   (as before) marked a page the peer never heard of as already shared.
     */
    private fun finalizeDayPageMeta(pending: Map<String, PendingDayMeta>) {
        if (pending.isEmpty()) return
        val syncDao = db.deviceSyncDao()
        val strokeDao = db.strokeDao()
        for ((date, info) in pending) {
            val day = db.dayPageDao().getByDate(date) ?: continue
            val shared = DayPageSyncView.sharedPageIds(day.pageIds) { pid -> isLocalOnlyBlankPage(pid, strokeDao) }
            val prevMeta = syncDao.getMeta(DeviceSyncEntityType.DAY_PAGE, date)
            val mergedHlc = if (prevMeta != null && HlcTimestamp.compareRaw(prevMeta.lastHlc, info.hlc) > 0) {
                prevMeta.lastHlc
            } else {
                info.hlc
            }
            val peersHoldTheSame = shared == info.remotePageIds
            syncDao.upsertMeta(
                SyncEntityMeta(
                    DeviceSyncEntityType.DAY_PAGE,
                    date,
                    mergedHlc,
                    null,
                    DayPageSyncView.hash(date, if (peersHoldTheSame) shared else info.remotePageIds),
                    info.remoteDeviceId
                )
            )
            // A queued day op of ours is out of date either way: equal lists need none, and for a
            // difference the scan that follows every pull queues the merged day.
            syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.DAY_PAGE, date)
        }
    }

    /** Same rule as the scanner: a blank page made here that no other tablet has heard of. */
    private fun isLocalOnlyBlankPage(pageId: String, strokeDao: com.boox.day.data.db.StrokeDao): Boolean =
        db.deviceSyncDao().getMeta(DeviceSyncEntityType.PAGE, pageId) == null && isUntouchedBlankPage(pageId, strokeDao)

    /** The scanner's "untouched blank page": no ink, text, picture or attachment, plain background, no event. */
    private fun isUntouchedBlankPage(pageId: String, strokeDao: com.boox.day.data.db.StrokeDao): Boolean {
        val page = db.pageDao().getById(pageId) ?: return true
        return page.notebookId == null &&
            page.parentFolderId == null &&
            page.linkedEventId == null &&
            com.boox.day.data.model.PageBackgrounds.isPlain(page.background, page.backgroundType) &&
            db.attachmentDao().getByPageId(pageId).isEmpty() &&
            !strokeDao.pageHasAnyContent(pageId)
    }

    /**
     * Makes the page row a remote day, stroke, text or image needs when its own PAGE op has not
     * arrived. The marker meta tells the scanner the page is another tablet's: it is not treated as
     * a local blank and not sent from here with this screen's size on it.
     */
    private fun ensurePageRow(pageId: String, createdAt: Long, remoteDeviceId: String) {
        if (db.pageDao().getById(pageId) != null) return
        db.pageDao().create(Page(id = pageId, createdAt = Date(createdAt), updatedAt = Date(clock())))
        val syncDao = db.deviceSyncDao()
        if (syncDao.getMeta(DeviceSyncEntityType.PAGE, pageId) == null) {
            syncDao.upsertMeta(
                SyncEntityMeta(DeviceSyncEntityType.PAGE, pageId, "", null, DayPageSyncView.BARE_PAGE_HASH, remoteDeviceId)
            )
        }
    }

    private fun isTaskStroke(op: SyncWireOp): Boolean =
        runCatching { op.payload?.jsonObject?.get("pageKind")?.jsonPrimitive?.content == "TASK" }.getOrDefault(false)

    private fun applyDayPageDelete(op: SyncWireOp, now: Long, modifiedMemoDays: MutableSet<String>): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.DAY_PAGE, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        // A page of this day was just kept against a delete (it has ink the other tablet never saw):
        // the day stays with it, and the next scan sends both again.
        val day = db.dayPageDao().getByDate(op.entityId)
        if (day != null && day.pageIds.any { it in pagesKeptAgainstDelete }) {
            db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.DAY_PAGE, op.entityId)
            return false
        }
        db.dayPageDao().delete(op.entityId)
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.DAY_PAGE, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.DAY_PAGE, op.entityId, op.hlc, now))
        modifiedMemoDays += op.entityId
        return true
    }

    private fun applyRecurringTemplateUpsert(op: SyncWireOp, remoteDeviceId: String): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.RECURRING_TEMPLATE, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.RECURRING_TEMPLATE, op.entityId, op.hlc)) return false
        val payload = decodePayload<RecurringTemplatePayload>(op) ?: return false
        val entity = RecurringTaskTemplate(
            id = payload.id,
            title = payload.title,
            defaultPriority = payload.defaultPriority,
            defaultEstimatedMinutes = payload.defaultEstimatedMinutes,
            recurrenceType = payload.recurrenceType,
            daysOfWeek = payload.daysOfWeek,
            dayOfMonth = payload.dayOfMonth,
            intervalDays = payload.intervalDays,
            anchorDate = payload.anchorDate,
            endDate = payload.endDate,
            isActive = payload.isActive,
            isHabit = payload.isHabit,
            createdAt = payload.createdAt,
            updatedAt = clock()
        )
        db.recurringTaskTemplateDao().upsert(entity)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.RECURRING_TEMPLATE, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.RECURRING_TEMPLATE, payload.id)
        return true
    }

    private fun applyRecurringTemplateDelete(op: SyncWireOp, now: Long): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.RECURRING_TEMPLATE, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        db.recurringTaskTemplateDao().getById(op.entityId)?.let { db.recurringTaskTemplateDao().delete(it) }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.RECURRING_TEMPLATE, op.entityId)
        db.deviceSyncDao().upsertTombstone(
            SyncTombstone(DeviceSyncEntityType.RECURRING_TEMPLATE, op.entityId, op.hlc, now)
        )
        return true
    }

    private fun applyRecurringExceptionUpsert(op: SyncWireOp, remoteDeviceId: String): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.RECURRING_EXCEPTION, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.RECURRING_EXCEPTION, op.entityId, op.hlc)) return false
        val payload = decodePayload<RecurringExceptionPayload>(op) ?: return false
        if (db.recurringTaskTemplateDao().getById(payload.templateId) == null) return false
        val existing = db.recurringTaskExceptionDao().getForOccurrence(payload.templateId, payload.occurrenceDate)
        val entity = RecurringTaskException(
            id = existing?.id ?: payload.id,
            templateId = payload.templateId,
            occurrenceDate = payload.occurrenceDate,
            exceptionType = payload.exceptionType,
            createdAt = payload.createdAt,
            updatedAt = clock()
        )
        db.recurringTaskExceptionDao().insert(entity)
        val logicalKey = "${payload.templateId}:${payload.occurrenceDate}"
        val canonical = payload.copy(id = entity.id)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonical))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.RECURRING_EXCEPTION, logicalKey, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.RECURRING_EXCEPTION, logicalKey)
        return true
    }

    private fun applyRecurringExceptionDelete(op: SyncWireOp, now: Long): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.RECURRING_EXCEPTION, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        val parts = op.entityId.split(":", limit = 2)
        if (parts.size == 2) {
            db.recurringTaskExceptionDao().getForOccurrence(parts[0], parts[1])?.let {
                db.recurringTaskExceptionDao().delete(it)
            }
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.RECURRING_EXCEPTION, op.entityId)
        db.deviceSyncDao().upsertTombstone(
            SyncTombstone(DeviceSyncEntityType.RECURRING_EXCEPTION, op.entityId, op.hlc, now)
        )
        return true
    }

    private fun applyLocalCalendarUpsert(op: SyncWireOp, remoteDeviceId: String): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.LOCAL_CALENDAR, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.LOCAL_CALENDAR, op.entityId, op.hlc)) return false
        val payload = decodePayload<LocalCalendarPayload>(op) ?: return false
        val calDao = db.localCalendarDao()
        val allCals = runBlocking { calDao.getAll() }

        if (payload.isDefault || payload.id == SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID) {
            val existingDefault = allCals.firstOrNull { it.isDefault }
            if (existingDefault == null) {
                runBlocking {
                    calDao.insert(
                        LocalCalendar(
                            name = payload.name,
                            colorHex = payload.colorHex,
                            sortOrder = 0,
                            isDefault = true,
                            createdAt = payload.createdAt
                        )
                    )
                }
            } else {
                runBlocking {
                    calDao.update(existingDefault.copy(colorHex = payload.colorHex))
                }
            }
            val canonical = payload.copy(
                id = SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID,
                name = existingDefault?.name ?: payload.name,
                sortOrder = 0,
                isDefault = true,
                createdAt = existingDefault?.createdAt ?: payload.createdAt
            )
            val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonical))
            db.deviceSyncDao().upsertMeta(
                SyncEntityMeta(
                    DeviceSyncEntityType.LOCAL_CALENDAR,
                    SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID,
                    op.hlc, null, hash, remoteDeviceId
                )
            )
            return true
        }

        val existing = allCals.firstOrNull { it.id == payload.id }
        val otherNames = allCals.filter { it.id != payload.id }.mapTo(HashSet()) { it.name }
        val resolvedName = SyncMergeEngine.resolveCalendarNameCollision(payload.name, otherNames)
        val entity = LocalCalendar(
            id = payload.id,
            name = resolvedName,
            colorHex = payload.colorHex,
            sortOrder = payload.sortOrder.coerceAtLeast(1),
            isDefault = false,
            createdAt = payload.createdAt
        )
        runBlocking { if (existing == null) calDao.insert(entity) else calDao.update(entity) }
        val canonical = payload.copy(name = resolvedName, sortOrder = entity.sortOrder)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(canonical))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.LOCAL_CALENDAR, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.LOCAL_CALENDAR, payload.id)
        return true
    }

    private fun applyLocalCalendarDelete(op: SyncWireOp, now: Long): Boolean {
        if (op.entityId == SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID) return false
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.LOCAL_CALENDAR, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        runBlocking {
            val target = db.localCalendarDao().getById(op.entityId)
            if (target != null && !target.isDefault) {
                db.localCalendarDao().delete(target)
            }
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.LOCAL_CALENDAR, op.entityId)
        db.deviceSyncDao().upsertTombstone(
            SyncTombstone(DeviceSyncEntityType.LOCAL_CALENDAR, op.entityId, op.hlc, now)
        )
        return true
    }

    private fun applyLocalEventUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        modifiedEventDays: MutableSet<String>,
        reminders: ReminderChanges
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.LOCAL_EVENT, op.entityId, op.hlc)) return false
        val remotePayload = decodePayload<LocalEventPayload>(op) ?: return false
        val eventDao = db.localEventDao()
        val syncDao = db.deviceSyncDao()
        val existing = runBlocking { eventDao.getById(remotePayload.id) }
        // Safety guard: never overwrite an externally synced Google/Outlook/CalDAV event!
        if (existing != null && !DeviceSyncScanner.isStrictlyLocalEvent(existing)) return false

        val defaultCal = runBlocking { db.localCalendarDao().getDefault() }
        val prevMeta = syncDao.getMeta(DeviceSyncEntityType.LOCAL_EVENT, remotePayload.id)
        val prevFieldHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson)
        val remoteFieldHlcs = op.fieldHlcs.orEmpty()

        val (finalPayload, mergedFieldHlcs) = if (existing != null) {
            val localCalCanonical = when {
                existing.localCalendarId == null || existing.localCalendarId == defaultCal?.id ->
                    SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID
                else -> existing.localCalendarId
            }
            val localPayload = LocalEventPayload(
                id = existing.id,
                title = existing.title,
                dayId = existing.dayId,
                endDayId = existing.endDayId.ifEmpty { existing.dayId },
                startTime = existing.startTime,
                endTime = existing.endTime,
                isAllDay = existing.isAllDay,
                location = existing.location,
                description = existing.description,
                colorHex = existing.colorHex,
                attendees = existing.attendees,
                localCalendarId = localCalCanonical,
                linkedMemoPageId = existing.linkedMemoPageId,
                createdAt = existing.createdAt
            )
            SyncMergeEngine.mergeLocalEventFields(
                local = localPayload,
                localFieldHlcs = prevFieldHlcs,
                localFallbackHlc = prevMeta?.lastHlc ?: HlcTimestamp.ZERO.format(),
                remote = remotePayload,
                remoteFieldHlcs = remoteFieldHlcs,
                remoteFallbackHlc = op.hlc
            )
        } else {
            val initialHlcs = DeviceSyncScanner.ALL_LOCAL_EVENT_FIELDS.associateWith {
                remoteFieldHlcs[it] ?: op.hlc
            }
            remotePayload to initialHlcs
        }

        val resolvedLocalCalId = when (finalPayload.localCalendarId) {
            null, SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID -> defaultCal?.id
            else -> runBlocking { db.localCalendarDao().getById(finalPayload.localCalendarId)?.id } ?: defaultCal?.id
        }
        val entity = LocalEvent(
            id = finalPayload.id,
            title = finalPayload.title,
            dayId = finalPayload.dayId,
            endDayId = finalPayload.endDayId.ifEmpty { finalPayload.dayId },
            startTime = finalPayload.startTime,
            endTime = finalPayload.endTime,
            isAllDay = finalPayload.isAllDay,
            location = finalPayload.location,
            description = finalPayload.description,
            colorHex = finalPayload.colorHex,
            attendees = finalPayload.attendees,
            syncEnabled = false,
            syncStatus = SyncStatus.LOCAL_ONLY,
            providerId = "LOCAL",
            linkedMemoPageId = finalPayload.linkedMemoPageId,
            localCalendarId = resolvedLocalCalId,
            createdAt = finalPayload.createdAt,
            updatedAt = clock()
        )
        runBlocking { if (existing == null) eventDao.insert(entity) else eventDao.update(entity) }
        reminders.event(entity.id, existing, entity)

        val canonicalCal = when {
            resolvedLocalCalId == null || resolvedLocalCalId == defaultCal?.id ->
                SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID
            else -> resolvedLocalCalId
        }
        val canonicalPayload = finalPayload.copy(
            endDayId = entity.endDayId,
            localCalendarId = canonicalCal
        )
        val payloadJson = json.encodeToString(canonicalPayload)
        val hash = DeviceSyncScanner.sha256Hex(payloadJson)
        val maxHlc = listOfNotNull(prevMeta?.lastHlc, op.hlc).maxWith { a, b -> HlcTimestamp.compareRaw(a, b) }
        syncDao.upsertMeta(
            SyncEntityMeta(
                entityType = DeviceSyncEntityType.LOCAL_EVENT,
                entityId = entity.id,
                lastHlc = maxHlc,
                fieldHlcsJson = json.encodeToString(mergedFieldHlcs),
                contentHash = hash,
                originDeviceId = remoteDeviceId,
                extraMetaJson = payloadJson
            )
        )
        syncDao.updateUnbatchedOutboxPayload(DeviceSyncEntityType.LOCAL_EVENT, entity.id, payloadJson)
        syncDao.deleteTombstone(DeviceSyncEntityType.LOCAL_EVENT, entity.id)
        modifiedEventDays += entity.dayId
        if (existing != null && existing.dayId != entity.dayId) modifiedEventDays += existing.dayId
        return true
    }

    private fun applyLocalEventDelete(
        op: SyncWireOp, now: Long, modifiedEventDays: MutableSet<String>, reminders: ReminderChanges
    ): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.LOCAL_EVENT, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        val existing = runBlocking { db.localEventDao().getById(op.entityId) }
        if (existing != null && !DeviceSyncScanner.isStrictlyLocalEvent(existing)) return false
        if (existing != null) {
            runBlocking { db.localEventDao().deleteById(existing.id) }
            reminders.event(existing.id, existing, null)
            modifiedEventDays += existing.dayId
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.LOCAL_EVENT, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.LOCAL_EVENT, op.entityId, op.hlc, now))
        return true
    }

    // ── Tasks (Field-Level Merge, Slot Collision Auto-Displacement & Atomic TaskSync Interop) ──

    private fun applyTaskUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        geometry: LocalDeviceGeometry,
        modifiedPageIds: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>,
        pendingParentTaskLinks: MutableList<Pair<String, String?>>,
        inkChangedTasks: MutableSet<String>,
        reminders: ReminderChanges
    ): Boolean {
        val remotePayload = decodePayload<TaskPayload>(op) ?: return false
        val taskDao = db.taskDao()
        val syncDao = db.deviceSyncDao()

        // Check tombstone (allow newer edit HLC to revive)
        if (isBlockedByTombstone(DeviceSyncEntityType.TASK, remotePayload.syncTaskId, op.hlc)) return false

        // Match existing task by syncTaskId OR deterministic recurring (dayDate, templateId)
        var existing = taskDao.getBySyncTaskId(remotePayload.syncTaskId)
        if (existing == null && remotePayload.templateId != null) {
            existing = taskDao.getTasksForDay(remotePayload.dayDate)
                .firstOrNull { it.templateId == remotePayload.templateId }
            if (existing != null && existing.syncTaskId == null) {
                taskDao.setSyncTaskId(existing.id, remotePayload.syncTaskId)
                existing = existing.copy(syncTaskId = remotePayload.syncTaskId)
            }
        }
        // ... OR the same task held here under an id that never left this tablet
        if (existing == null && remotePayload.templateId == null) {
            existing = adoptTwinNeverSent(remotePayload)
        }

        val prevMeta = syncDao.getMeta(DeviceSyncEntityType.TASK, remotePayload.syncTaskId)
        val prevFieldHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson)
        val remoteFieldHlcs = op.fieldHlcs.orEmpty()

        val localLink = existing?.let { db.taskSyncDao().getLink(it.id)?.toWire() }
        val mergedResult: SyncMergeEngine.MergedTaskResult = if (existing != null) {
            val localParentSyncId = existing.parentTaskId?.let { taskDao.getById(it)?.syncTaskId }
            val localPayload = TaskPayload(
                syncTaskId = remotePayload.syncTaskId,
                dayDate = existing.dayDate,
                preferredPageIndex = existing.taskPageIndex,
                preferredRowIndex = existing.rowIndex,
                isCompleted = existing.isCompleted,
                priority = existing.priority,
                typedText = existing.typedText,
                recognizedText = existing.recognizedText,
                convertedText = existing.convertedText,
                parentSyncTaskId = localParentSyncId,
                dueDay = existing.dueDay,
                reminderMinuteOfDay = existing.reminderMinuteOfDay,
                estimatedMinutes = existing.estimatedMinutes,
                migrationCount = existing.migrationCount,
                originalDate = existing.originalDate,
                lastMigratedAt = existing.lastMigratedAt,
                templateId = existing.templateId,
                externalSyncLink = localLink,
                createdAt = existing.createdAt.time
            )
            SyncMergeEngine.mergeTaskFields(
                local = localPayload,
                localFieldHlcs = prevFieldHlcs,
                localFallbackHlc = prevMeta?.lastHlc ?: HlcTimestamp.ZERO.format(),
                remote = remotePayload,
                remoteFieldHlcs = remoteFieldHlcs,
                remoteFallbackHlc = op.hlc
            )
        } else {
            val initHlcs = DeviceSyncScanner.ALL_TASK_FIELDS.associateWith {
                remoteFieldHlcs[it] ?: op.hlc
            }
            SyncMergeEngine.MergedTaskResult(remotePayload, initHlcs, slotChanged = true)
        }

        // A task may be mirrored to a different account on this tablet. Never retarget that
        // account or discard its queued changes when the other tablet sends its own link.
        val incomingLink = remotePayload.externalSyncLink
        val preserveLocalLink = localLink != null &&
            (incomingLink == null || localLink.provider != incomingLink.provider ||
                !localLink.accountEmail.equals(incomingLink.accountEmail, ignoreCase = true) ||
                localLink.serverUrl != incomingLink.serverUrl)
        val merged = if (preserveLocalLink) {
            mergedResult.merged.copy(externalSyncLink = localLink)
        } else mergedResult.merged
        val targetSlot: Task = if (existing != null && !mergedResult.slotChanged) {
            existing
        } else {
            val desiredSlot = claimSlotForTask(
                syncTaskId = merged.syncTaskId,
                createdAt = merged.createdAt,
                dayDate = merged.dayDate,
                preferredPageIndex = merged.preferredPageIndex.coerceAtLeast(0),
                preferredRowIndex = merged.preferredRowIndex.coerceIn(0, 9),
                currentOwnerTaskId = existing?.id,
                geometry = geometry,
                modifiedPageIds = modifiedPageIds,
                modifiedTaskDays = modifiedTaskDays,
                reminders = reminders
            )
            if (existing != null && existing.id != desiredSlot.id) {
                // Move strokes + external link + child references from existing slot to desiredSlot
                moveTaskAttachmentsAndClearOldSlot(existing, desiredSlot, geometry, modifiedPageIds)
                modifiedTaskDays += existing.dayDate
                reminders.task(existing, null)
            }
            desiredSlot
        }

        // Apply merged fields onto targetSlot
        val safeTemplateId = merged.templateId?.takeIf { tplId ->
            db.recurringTaskTemplateDao().getById(tplId) != null &&
                taskDao.getTasksForDay(targetSlot.dayDate).none { it.templateId == tplId && it.id != targetSlot.id }
        }
        val updatedRow = targetSlot.copy(
            isCompleted = merged.isCompleted,
            priority = merged.priority,
            typedText = merged.typedText,
            recognizedText = merged.recognizedText,
            convertedText = merged.convertedText,
            dueDay = merged.dueDay,
            reminderMinuteOfDay = merged.reminderMinuteOfDay,
            estimatedMinutes = merged.estimatedMinutes,
            migrationCount = merged.migrationCount,
            originalDate = merged.originalDate,
            lastMigratedAt = merged.lastMigratedAt,
            templateId = safeTemplateId,
            syncTaskId = merged.syncTaskId,
            createdAt = Date(merged.createdAt),
            updatedAt = Date(clock())
        )
        taskDao.update(updatedRow)
        reminders.task(targetSlot, updatedRow)

        // Atomically apply external TaskSyncLink (Google Tasks / Microsoft To Do / CalDAV) without triggering outbox!
        if (!preserveLocalLink) applyExternalTaskSyncLink(updatedRow.id, merged.externalSyncLink)

        // Queue parent link resolution for second pass
        if (merged.parentSyncTaskId != null || updatedRow.parentTaskId != null) {
            pendingParentTaskLinks += merged.syncTaskId to merged.parentSyncTaskId
        }

        // Persist canonical metadata matching DeviceSyncScanner's exact hash (zero echo!)
        val canonicalPayload = merged.copy(
            dayDate = updatedRow.dayDate,
            preferredPageIndex = updatedRow.taskPageIndex,
            preferredRowIndex = updatedRow.rowIndex,
            templateId = safeTemplateId
        )
        val payloadJson = json.encodeToString(canonicalPayload)
        val hash = DeviceSyncScanner.sha256Hex(payloadJson)
        val maxHlc = listOfNotNull(prevMeta?.lastHlc, op.hlc).maxWith { a, b -> HlcTimestamp.compareRaw(a, b) }
        syncDao.upsertMeta(
            SyncEntityMeta(
                entityType = DeviceSyncEntityType.TASK,
                entityId = merged.syncTaskId,
                lastHlc = maxHlc,
                fieldHlcsJson = json.encodeToString(mergedResult.mergedFieldHlcs),
                contentHash = hash,
                originDeviceId = remoteDeviceId,
                extraMetaJson = payloadJson
            )
        )
        syncDao.updateUnbatchedOutboxPayload(DeviceSyncEntityType.TASK, merged.syncTaskId, payloadJson)
        syncDao.deleteTombstone(DeviceSyncEntityType.TASK, merged.syncTaskId)
        modifiedPageIds += updatedRow.pageId
        modifiedTaskDays += updatedRow.dayDate
        // Its ink is fitted to the row it sits in now (also ink that arrived before the task did)
        inkChangedTasks += merged.syncTaskId
        return true
    }

    /**
     * The task that arrives is already here, under an id no other tablet has seen: this tablet got
     * it from a backup without task identities (every backup up to 1.0.67), or was filled from a
     * backup before sync was turned on. Then the day, the time it was made and the words are the
     * same on both sides. It takes the arriving identity (its handwriting goes along) instead of
     * standing beside the arriving task as a second copy; the usual merge follows.
     *
     * Only an id that never left this tablet is given up: one another tablet may hold stays.
     */
    private fun adoptTwinNeverSent(remote: TaskPayload): Task? {
        val words = taskWords(remote.typedText, remote.convertedText, remote.recognizedText) ?: return null
        val taskDao = db.taskDao()
        val syncDao = db.deviceSyncDao()
        val inkDao = db.taskInkOriginDao()
        val candidates = taskDao.getTasksForDay(remote.dayDate).filter { local ->
            local.templateId == null &&
                local.createdAt.time == remote.createdAt &&
                taskWords(local.typedText, local.convertedText, local.recognizedText) == words &&
                neverSent(local.syncTaskId)
        }
        // The rows of a page are made in the same moment, so two tasks of a day with the same words
        // can also share that time: then it is the one in the arriving task's own row, and without
        // one there nothing is taken over (both stay, as before this rule).
        val twin = candidates.firstOrNull {
            it.taskPageIndex == remote.preferredPageIndex && it.rowIndex == remote.preferredRowIndex
        } ?: candidates.singleOrNull() ?: return null
        val ownId = twin.syncTaskId
        if (ownId != null) {
            val ink = inkDao.getForTask(ownId)
            // Handwriting that already went out names the own id on the other tablets: that id stays
            val inkAlreadySent = ink.any { origin ->
                origin.hlc.isNotEmpty() &&
                    syncDao.countUnbatchedOutboxForEntity(DeviceSyncEntityType.STROKE, origin.strokeId) == 0
            }
            if (inkAlreadySent) return null
            // What sync noted about the task goes on under the arriving id: with the times of its
            // fields, a field changed here since still wins the merge that follows
            syncDao.getMeta(DeviceSyncEntityType.TASK, ownId)?.let { syncDao.upsertMeta(it.copy(entityId = remote.syncTaskId)) }
            syncDao.deleteMeta(DeviceSyncEntityType.TASK, ownId)
            syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.TASK, ownId)
            // Its handwriting was noted and queued under the id that is given up: each stroke is
            // sent again from its original, under the arriving id (moveToTask marks them unsent)
            for (origin in ink) {
                syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.STROKE, origin.strokeId)
                syncDao.deleteMeta(DeviceSyncEntityType.STROKE, origin.strokeId)
            }
            inkDao.moveToTask(ownId, remote.syncTaskId)
            inkDao.moveRemovedToTask(ownId, remote.syncTaskId)
        }
        taskDao.setSyncTaskId(twin.id, remote.syncTaskId)
        return twin.copy(syncTaskId = remote.syncTaskId)
    }

    private fun taskWords(typed: String?, converted: String?, recognized: String?): String? =
        listOf(typed, converted, recognized).firstOrNull { !it.isNullOrBlank() }?.trim()

    /**
     * True for a task id made on this tablet that no other tablet can hold: sync has no record of
     * it yet, or its only record is the one made when it was first seen (every field stamped at
     * that one moment) and that change is still waiting to be uploaded.
     */
    private fun neverSent(syncTaskId: String?): Boolean {
        if (syncTaskId == null) return true
        val syncDao = db.deviceSyncDao()
        val meta = syncDao.getMeta(DeviceSyncEntityType.TASK, syncTaskId) ?: return true
        if (meta.originDeviceId != localDeviceId) return false
        if (parseFieldHlcs(meta.fieldHlcsJson).values.any { it != meta.lastHlc }) return false
        return syncDao.countUnbatchedOutbox(DeviceSyncEntityType.TASK, syncTaskId, meta.lastHlc) > 0
    }

    private fun applyTaskDelete(
        op: SyncWireOp,
        remoteDeviceId: String,
        geometry: LocalDeviceGeometry,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>,
        reminders: ReminderChanges
    ): Boolean {
        val syncDao = db.deviceSyncDao()
        val taskDao = db.taskDao()
        val meta = syncDao.getMeta(DeviceSyncEntityType.TASK, op.entityId)
        val existing = taskDao.getBySyncTaskId(op.entityId)

        // Concurrent edit-vs-delete protection (§7.1):
        // If local device has a newer edit OR an un-synced local edit in the outbox, keep local edit!
        val sql = db.openHelper.writableDatabase
        val hasLocalUnsyncedEdit = sql.query(
            "SELECT 1 FROM sync_outbox_op WHERE entityType = ? AND entityId = ? AND opType <> ? LIMIT 1",
            arrayOf(DeviceSyncEntityType.TASK, op.entityId, DeviceSyncOpType.TASK_DELETE)
        ).use { it.moveToFirst() }
        val hasNewerEdit = meta != null && HlcTimestamp.compareRaw(meta.lastHlc, op.hlc) > 0
        // Handwriting added to the task that the other tablet had not seen when it deleted it
        // (Dec 2026): not sent yet, or stamped after the delete. Writing more on a task changes
        // no task field, so the two checks above miss it.
        val hasUnseenInk = existing != null && sql.query(
            """SELECT o.hlc, EXISTS (SELECT 1 FROM sync_outbox_op q
                    WHERE q.entityType = ? AND q.entityId = o.strokeId AND q.opType = ?)
                FROM task_ink_origin o WHERE o.syncTaskId = ?""",
            arrayOf(DeviceSyncEntityType.STROKE, DeviceSyncOpType.STROKE_ADD, op.entityId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val stamp = cursor.getString(0)
                if (cursor.getInt(1) != 0 || stamp.isEmpty() || HlcTimestamp.compareRaw(stamp, op.hlc) > 0) return@use true
            }
            false
        }
        if (hasLocalUnsyncedEdit || hasNewerEdit || hasUnseenInk) {
            if (existing != null) keepTaskAgainstDelete(op, meta, remoteDeviceId, restampTask = !hasNewerEdit, now = now)
            return false
        }

        if (existing != null) {
            // A pen write can finish in the queue between the pre-pull scan and this batch.
            // Give the scanner a chance to adopt it before considering this delete again.
            if (isStylusActive()) throw SyncApplyDeferredException("Task delete waits for the pen")
            val rowStrokes = taskStrokes(existing, geometry)
            if (rowStrokes.any { syncDao.getMeta(DeviceSyncEntityType.STROKE, it.id) == null }) {
                throw SyncApplyDeferredException("Task delete waits for new ink")
            }
            // CRITICAL (§6.5): drop task_sync_link BEFORE mutating/clearing task so task_sync_row_deleted
            // never queues a duplicate external DELETE to Google Tasks / To Do / CalDAV!
            taskDao.dropSyncLink(existing.id)
            taskDao.dropQueuedSyncUpsert(existing.id)

            // Delete the task's ink: its fitted copies, ink in its row that has no original yet,
            // and the originals (also those not fitted here yet)
            val rowStrokeIds = LinkedHashSet(rowStrokes.map { it.id })
            rowStrokeIds += TaskInkStore.removeTask(db, op.entityId)
            if (rowStrokeIds.isNotEmpty()) {
                db.strokeDao().deleteByIdsOnPage(existing.pageId, rowStrokeIds.toList())
                for (sid in rowStrokeIds) {
                    syncDao.deleteMeta(DeviceSyncEntityType.STROKE, sid)
                    syncDao.upsertTombstone(SyncTombstone(DeviceSyncEntityType.STROKE, sid, op.hlc, now))
                }
            }

            taskDao.orphanChildren(existing.id)
            taskDao.clearTaskMetadataRow(existing.id, Date(now))
            taskDao.setSyncTaskId(existing.id, null)
            reminders.task(existing, null)
            modifiedPageIds += existing.pageId
            modifiedTaskDays += existing.dayDate
        } else {
            // Ink that arrived before its task and waited for it goes with the task
            TaskInkStore.removeTask(db, op.entityId)
        }
        syncDao.deleteMeta(DeviceSyncEntityType.TASK, op.entityId)
        syncDao.upsertTombstone(SyncTombstone(DeviceSyncEntityType.TASK, op.entityId, op.hlc, now))
        return true
    }

    /**
     * A task this tablet keeps although another tablet deleted it (Dec 2026). Keeping it is not
     * enough: the tablet that deleted it refuses an edit stamped before its delete, so the task
     * stayed on this tablet only; and the delete of the task's ink, sent with it, emptied the row
     * here while the task was kept. So, as for a page kept against its delete:
     * - the clock moves past the delete, and the task is queued again with a stamp after it
     *   ([restampTask]; not needed when the edit here is already the newer one), so every tablet
     *   takes the task back. Queued here, not left to the scan: an older update of the task from
     *   a third tablet, later in this pull, would make it look unchanged to the scan;
     * - its handwriting is sent again too (the other tablet deleted its copy), and the deletes of
     *   that ink which the SAME tablet sent with its task delete are refused for the rest of this
     *   pull ([tasksKeptAgainstDelete]). A stroke another tablet erased on purpose still goes.
     */
    private fun keepTaskAgainstDelete(
        op: SyncWireOp,
        meta: SyncEntityMeta?,
        deletedByDeviceId: String,
        restampTask: Boolean,
        now: Long
    ) {
        val syncDao = db.deviceSyncDao()
        tasksKeptAgainstDelete[op.entityId] = deletedByDeviceId
        HlcTimestamp.parse(op.hlc)?.let { hlc.advancePast(it) }
        if (restampTask && meta != null) {
            val payloadJson = meta.extraMetaJson
            if (payloadJson != null) {
                val ts = hlc.tick().format()
                syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.TASK, op.entityId)
                syncDao.insertOutboxOp(
                    SyncOutboxOp(
                        opId = UUID.randomUUID().toString(),
                        opType = DeviceSyncOpType.TASK_UPSERT,
                        entityType = DeviceSyncEntityType.TASK,
                        entityId = op.entityId,
                        hlc = ts,
                        payloadJson = payloadJson,
                        createdAt = now
                    )
                )
                syncDao.upsertMeta(meta.copy(lastHlc = ts))
            } else {
                // No copy of what was last sent: the scan after this pull finds the task "changed"
                syncDao.upsertMeta(meta.copy(contentHash = ""))
            }
        }
        // Its originals count as not sent: the scan sends them again, stamped after the ink's delete
        db.taskInkOriginDao().clearHlcForTask(op.entityId)
    }

    /**
     * Tasks a TASK_DELETE of this pull did not remove, with the tablet that sent the delete (see
     * [keepTaskAgainstDelete]); for the whole pull.
     */
    private val tasksKeptAgainstDelete = HashMap<String, String>()

    /**
     * Claims `(dayDate, preferredPageIndex, preferredRowIndex)` for a task, resolving slot collisions
     * deterministically (AC-3): earlier `createdAt` (tie-broken by `syncTaskId`) keeps the slot,
     * and the loser (plus all its strokes + `task_sync_link`) is automatically moved to the next free slot.
     */
    private fun claimSlotForTask(
        syncTaskId: String,
        createdAt: Long,
        dayDate: String,
        preferredPageIndex: Int,
        preferredRowIndex: Int,
        currentOwnerTaskId: String?,
        geometry: LocalDeviceGeometry,
        modifiedPageIds: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>,
        reminders: ReminderChanges
    ): Task {
        val pageRows = ensureTaskPageRows(dayDate, preferredPageIndex)
        val candidate = pageRows.first { it.rowIndex == preferredRowIndex }

        if (candidate.id == currentOwnerTaskId || candidate.syncTaskId == syncTaskId) {
            return candidate
        }

        val pageStrokes = db.strokeDao().getAllForPage(candidate.pageId)
        if (isRowFree(candidate, pageStrokes, geometry)) {
            return candidate
        }

        // Collision! Ensure occupant has a syncTaskId so deterministic tie-breaker can run.
        val occupantSyncId = candidate.syncTaskId ?: run {
            val assigned = candidate.templateId?.let { "rec:$it:${candidate.dayDate}" }
                ?: UUID.randomUUID().toString()
            db.taskDao().setSyncTaskId(candidate.id, assigned)
            assigned
        }
        val occupant = candidate.copy(syncTaskId = occupantSyncId)

        val incomingWins = SyncMergeEngine.incomingWinsSlotCollision(
            existingCreatedAt = occupant.createdAt.time,
            existingSyncTaskId = occupantSyncId,
            incomingCreatedAt = createdAt,
            incomingSyncTaskId = syncTaskId
        )

        return if (incomingWins) {
            // Displace existing occupant (plus its strokes + link) to next free slot!
            val destForOccupant = findNextFreeSlot(dayDate, preferredPageIndex, geometry)
            relocateTaskToFreeSlot(occupant, destForOccupant, geometry, modifiedPageIds, modifiedTaskDays)
            reminders.task(occupant, null)
            reminders.task(destForOccupant, occupant)
            // Reload cleared candidate slot
            db.taskDao().getById(candidate.id) ?: candidate
        } else {
            // Existing occupant stays; incoming task goes to next free slot!
            findNextFreeSlot(dayDate, preferredPageIndex, geometry)
        }
    }

    private fun relocateTaskToFreeSlot(
        source: Task,
        dest: Task,
        geometry: LocalDeviceGeometry,
        modifiedPageIds: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>
    ) {
        moveTaskAttachmentsAndClearOldSlot(source, dest, geometry, modifiedPageIds)
        val moved = dest.copy(
            isCompleted = source.isCompleted,
            priority = source.priority,
            typedText = source.typedText,
            recognizedText = source.recognizedText,
            convertedText = source.convertedText,
            parentTaskId = source.parentTaskId,
            dueDay = source.dueDay,
            reminderMinuteOfDay = source.reminderMinuteOfDay,
            estimatedMinutes = source.estimatedMinutes,
            migrationCount = source.migrationCount,
            originalDate = source.originalDate,
            lastMigratedAt = source.lastMigratedAt,
            templateId = source.templateId,
            syncTaskId = source.syncTaskId,
            createdAt = source.createdAt,
            updatedAt = Date(clock())
        )
        db.taskDao().update(moved)
        // Update stored sync_entity_meta for displaced task so scanner doesn't echo back redundant moves
        val sid = moved.syncTaskId
        if (sid != null) {
            val syncDao = db.deviceSyncDao()
            val prevMeta = syncDao.getMeta(DeviceSyncEntityType.TASK, sid)
            val link = db.taskSyncDao().getLink(moved.id)?.toWire()
            val parentSyncId = moved.parentTaskId?.let { db.taskDao().getById(it)?.syncTaskId }
            val updatedPayload = TaskPayload(
                syncTaskId = sid,
                dayDate = moved.dayDate,
                preferredPageIndex = moved.taskPageIndex,
                preferredRowIndex = moved.rowIndex,
                isCompleted = moved.isCompleted,
                priority = moved.priority,
                typedText = moved.typedText,
                recognizedText = moved.recognizedText,
                convertedText = moved.convertedText,
                parentSyncTaskId = parentSyncId,
                dueDay = moved.dueDay,
                reminderMinuteOfDay = moved.reminderMinuteOfDay,
                estimatedMinutes = moved.estimatedMinutes,
                migrationCount = moved.migrationCount,
                originalDate = moved.originalDate,
                lastMigratedAt = moved.lastMigratedAt,
                templateId = moved.templateId,
                externalSyncLink = link,
                createdAt = moved.createdAt.time
            )
            val payloadJson = json.encodeToString(updatedPayload)
            syncDao.upsertMeta(
                SyncEntityMeta(
                    entityType = DeviceSyncEntityType.TASK,
                    entityId = sid,
                    lastHlc = prevMeta?.lastHlc ?: hlc.current().format(),
                    fieldHlcsJson = prevMeta?.fieldHlcsJson,
                    contentHash = DeviceSyncScanner.sha256Hex(payloadJson),
                    originDeviceId = prevMeta?.originDeviceId ?: localDeviceId,
                    extraMetaJson = payloadJson
                )
            )
            syncDao.updateUnbatchedOutboxPayload(DeviceSyncEntityType.TASK, sid, payloadJson)
        }
        modifiedPageIds += dest.pageId
        modifiedTaskDays += dest.dayDate
    }

    private fun moveTaskAttachmentsAndClearOldSlot(
        source: Task,
        dest: Task,
        geometry: LocalDeviceGeometry,
        modifiedPageIds: MutableSet<String>
    ) {
        // The ink goes with its task by a plain shift. Its originals are untouched: they belong to
        // the task, not to a row.
        val fromFrame = geometry.rowFrame(source.rowIndex)
        val toFrame = geometry.rowFrame(dest.rowIndex)
        val strokesToMove = taskStrokes(source, geometry)
        for (stroke in strokesToMove) {
            val shifted = TaskStrokeProjector.translateToRow(stroke, fromFrame, toFrame, dest.pageId)
            db.strokeDao().update(shifted)
        }

        // Rekey task_sync_link and queued upserts BEFORE clearing source so triggers don't fire!
        db.taskDao().rekeySyncLink(source.id, dest.id)
        db.taskDao().rekeyQueuedSyncUpsert(source.id, dest.id)

        // Re-point any children pointing to source.id
        for (child in db.taskDao().getChildTasks(source.id)) {
            db.taskDao().setParentTask(child.id, dest.id, Date(clock()))
        }

        // Clear source slot silently (sync_apply_guard active)
        db.taskDao().clearTaskMetadataRow(source.id, Date(clock()))
        db.taskDao().setSyncTaskId(source.id, null)
        modifiedPageIds += source.pageId
        modifiedPageIds += dest.pageId
    }

    private fun ensureTaskPageRows(dayDate: String, pageIndex: Int): List<Task> {
        val taskDao = db.taskDao()
        val existing = taskDao.getTasksForPage(dayDate, pageIndex)
        if (existing.size == 10) return existing

        val pageId = existing.firstOrNull()?.pageId ?: UUID.randomUUID().toString()
        if (db.pageDao().getById(pageId) == null) {
            db.pageDao().create(Page(id = pageId, createdAt = Date(clock()), updatedAt = Date(clock())))
        }
        val existingRows = existing.mapTo(HashSet()) { it.rowIndex }
        val toInsert = (0 until 10).filterNot { it in existingRows }.map { row ->
            Task(dayDate = dayDate, taskPageIndex = pageIndex, rowIndex = row, pageId = pageId)
        }
        if (toInsert.isNotEmpty()) {
            taskDao.insertAll(toInsert)
        }
        return taskDao.getTasksForPage(dayDate, pageIndex)
    }

    private fun findNextFreeSlot(dayDate: String, startPageIndex: Int, geometry: LocalDeviceGeometry): Task {
        val taskDao = db.taskDao()
        val maxPage = maxOf(taskDao.getMaxTaskPageIndex(dayDate) ?: -1, startPageIndex)
        for (p in startPageIndex..maxPage) {
            val rows = ensureTaskPageRows(dayDate, p)
            val strokes = db.strokeDao().getAllForPage(rows.first().pageId)
            val free = rows.firstOrNull { isRowFree(it, strokes, geometry) }
            if (free != null) return free
        }
        // Check pages before startPageIndex if startPageIndex > 0
        for (p in 0 until startPageIndex) {
            val rows = ensureTaskPageRows(dayDate, p)
            val strokes = db.strokeDao().getAllForPage(rows.first().pageId)
            val free = rows.firstOrNull { isRowFree(it, strokes, geometry) }
            if (free != null) return free
        }
        // All existing pages full -> allocate new task page
        val newPageRows = ensureTaskPageRows(dayDate, maxPage + 1)
        return newPageRows.first { it.rowIndex == 0 }
    }

    private fun isRowFree(task: Task, pageStrokes: List<Stroke>, geometry: LocalDeviceGeometry): Boolean {
        if (task.syncTaskId != null) return false
        if (DeviceSyncScanner.taskHasSyncableContent(task)) return false
        // Any ink in the row keeps it taken. Rows never laid out here: no ink has been placed yet.
        val rows = geometry.taskRowsOrNull() ?: return true
        return pageStrokes.none { rows.rowOf(it) == task.rowIndex }
    }

    /**
     * The strokes on a task's page that are its ink: its fitted copies (they belong to it by their
     * originals, wherever they reach on the page), and ink in its row that has no original yet
     * (the row holding most of the stroke: the rule the rest of the app uses).
     */
    private fun taskStrokes(task: Task, geometry: LocalDeviceGeometry): List<Stroke> {
        val origins = db.taskInkOriginDao()
        val own = task.syncTaskId?.let { id -> origins.getForTask(id).mapTo(HashSet()) { it.strokeId } }.orEmpty()
        val rows = geometry.taskRowsOrNull()
        if (own.isEmpty() && rows == null) return emptyList()
        return db.strokeDao().getAllForPage(task.pageId).filter { stroke ->
            stroke.id in own || (rows != null && rows.rowOf(stroke) == task.rowIndex && origins.get(stroke.id) == null)
        }
    }

    /** Whether any op is about a task (or its ink) on one of [days]. */
    private fun touchesTaskDay(ops: List<SyncWireOp>, days: Set<String>): Boolean {
        val taskDao = db.taskDao()
        fun dayOfTask(syncTaskId: String?): String? = syncTaskId?.let { taskDao.getBySyncTaskId(it)?.dayDate }
        return ops.any { op ->
            when (op.type) {
                DeviceSyncOpType.TASK_UPSERT, DeviceSyncOpType.TASK_MOVE ->
                    decodePayload<TaskPayload>(op)?.dayDate in days || dayOfTask(op.entityId) in days
                DeviceSyncOpType.TASK_DELETE -> dayOfTask(op.entityId) in days
                DeviceSyncOpType.STROKE_ADD ->
                    isTaskStroke(op) && dayOfTask(decodePayload<StrokePayload>(op)?.syncTaskId) in days
                DeviceSyncOpType.STROKE_DELETE -> {
                    val pageId = runCatching { db.strokeDao().getById(op.entityId) }.getOrNull()?.pageId
                    val day = pageId?.let { taskDao.getDayDateByPageId(it) }
                        ?: dayOfTask(db.taskInkOriginDao().get(op.entityId)?.syncTaskId)
                    day in days
                }
                else -> false
            }
        }
    }

    private fun applyExternalTaskSyncLink(localTaskId: String, linkWire: ExternalTaskSyncLinkWire?) {
        val taskDao = db.taskDao()
        val taskSyncDao = db.taskSyncDao()
        taskDao.dropSyncLink(localTaskId)
        taskDao.dropQueuedSyncUpsert(localTaskId)
        if (linkWire == null) return
        // Ensure UNIQUE (provider, accountEmail, serverUrl, listId, remoteId) never collides with stale row
        val conflict = taskSyncDao.getLinkByRemote(
            linkWire.provider, linkWire.accountEmail, linkWire.serverUrl, linkWire.listId, linkWire.remoteId
        )
        if (conflict != null && conflict.taskId != localTaskId) {
            taskDao.dropSyncLink(conflict.taskId)
        }
        taskSyncDao.insertLink(linkWire.toEntity(localTaskId))
    }

    // ── Strokes (OR-Set Union, 1:1 Memo Pixels, One-Time Task Row Projection) ───────────────

    private fun applyStrokeAdd(
        op: SyncWireOp,
        remoteDeviceId: String,
        geometry: LocalDeviceGeometry,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>,
        inkChangedTasks: MutableSet<String>,
        newMemoStrokes: MutableList<Stroke>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.STROKE, op.entityId, op.hlc)) return false
        val syncDao = db.deviceSyncDao()
        val payload = decodePayload<StrokePayload>(op) ?: return false
        // A stroke keeps its id when it is moved with the lasso (removed and added again), so the
        // same id can arrive with new points. Same content, or an older op: nothing to do.
        // Newer and different: the stroke is replaced below.
        val knownStroke = syncDao.getMeta(DeviceSyncEntityType.STROKE, op.entityId)
        // Task ink this tablet shows without holding its original (a copy fitted by a build before
        // originals): the same add, read again, fills it in
        val missingOriginal = knownStroke != null && payload.pageKind == "TASK" &&
            db.taskInkOriginDao().get(op.entityId) == null
        if (knownStroke != null) {
            val order = HlcTimestamp.compareRaw(op.hlc, knownStroke.lastHlc)
            if (order < 0 || (order == 0 && !missingOriginal)) return false
        }
        if (knownStroke != null && !missingOriginal) {
            if (knownStroke.contentHash == DeviceSyncScanner.sha256Hex(json.encodeToString(payload))) {
                // Same ink, added again later: remember the later time, or a delete from in between
                // (arriving after this) would still remove it.
                syncDao.upsertMeta(knownStroke.copy(lastHlc = op.hlc))
                return false
            }
        }

        val sb1Bytes = Base64.decode(payload.sb1Base64, Base64.DEFAULT)
        val points = decodeStrokePoints(sb1Bytes)
        require(points.isNotEmpty()) { "Empty stroke in sync batch" }

        val pen = Pen.fromString(payload.pen)

        if (payload.pageKind == "TASK") {
            val syncTaskId = requireNotNull(payload.syncTaskId) { "Task stroke has no task identity" }
            // The task may not be here yet: it is in another tablet's file, read after this one
            // (one tablet made the task, another wrote on it). The original is kept by the task's
            // id and waits for it; dropping it here would lose it for good, since this file is not
            // read again. Only a task that was deleted after the stroke was written takes it along.
            val localTask = db.taskDao().getBySyncTaskId(syncTaskId)
            if (localTask == null) {
                val deleted = syncDao.getTombstone(DeviceSyncEntityType.TASK, syncTaskId)
                if (deleted != null && HlcTimestamp.compareRaw(deleted.deletedHlc, op.hlc) >= 0) return false
            }
            if (localTask != null && PagePersistenceGate.isDeleting(localTask.pageId)) return false

            // The stroke is kept as it was written (tasks/TaskInkStore): an original arrives with its
            // row box at 0/0, a payload of an older build with the row's place on the sender's page.
            // This tablet's copy is fitted at the end of the batch, with the rest of the task's ink.
            val frame = payload.taskRowFrame ?: localTask?.let { task ->
                geometry.taskRowsOrNull()?.row(task.rowIndex)?.let {
                    // No box at all (never sent by any build): read as written in this tablet's row
                    TaskRowFrameWire(task.rowIndex, it.top, it.height, it.left, it.width)
                }
            } ?: throw SyncApplyDeferredException(uiText(R.string.message_task_ink_waits_for_its_row))
            val previousTask = db.taskInkOriginDao().get(payload.id)?.syncTaskId
            val stored = TaskInkStore.storeRemote(
                db,
                strokeId = payload.id,
                syncTaskId = syncTaskId,
                sb1 = sb1Bytes,
                points = points,
                size = payload.size,
                pen = payload.pen,
                color = payload.color,
                maxPressure = payload.maxPressure,
                top = payload.top,
                bottom = payload.bottom,
                left = payload.left,
                right = payload.right,
                frameLeft = frame.drawLeftPx,
                frameTop = frame.rowTopPx,
                frameWidth = frame.drawWidthPx,
                frameHeight = frame.rowHeightPx,
                createdAt = payload.createdAt,
                originDeviceId = remoteDeviceId,
                hlc = op.hlc
            )
            check(stored) { "Could not store a task stroke" }
            inkChangedTasks += syncTaskId
            // The same stroke moved here from another task: that task's ink changed too
            previousTask?.let { inkChangedTasks += it }

            val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
            syncDao.upsertMeta(
                SyncEntityMeta(DeviceSyncEntityType.STROKE, payload.id, op.hlc, null, hash, remoteDeviceId)
            )
            localTask?.let { modifiedTaskDays += it.dayDate }
            return true
        }

        // MEMO stroke: preserve natural 1:1 physical pixels + exact 32-bit ARGB color!
        if (PagePersistenceGate.isDeleting(payload.pageId)) return false
        ensurePageRow(payload.pageId, payload.createdAt, remoteDeviceId)
        val stroke = Stroke(
            id = payload.id,
            size = payload.size,
            pen = pen,
            color = payload.color,
            maxPressure = payload.maxPressure,
            top = payload.top,
            bottom = payload.bottom,
            left = payload.left,
            right = payload.right,
            points = points,
            pageId = payload.pageId,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(clock())
        )
        PagePersistenceGate.withWrite(payload.pageId) {
            db.strokeDao().create(stroke)
        } ?: return false

        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
        syncDao.upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.STROKE, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        modifiedPageIds += payload.pageId
        db.dayPageDao().getDateByPageId(payload.pageId)?.let { modifiedMemoDays += it }
        if (knownStroke == null) newMemoStrokes += stroke
        return true
    }

    /**
     * Two tablets wrote in the same place of a memo page while apart (cross-device plan phase 4):
     * ink this batch brought lies on ink written here that has not reached the cloud. Only this
     * tablet can know it: the one that uploaded first sees nothing unusual. So the offer is kept
     * here and the other tablets are told with the next upload. No stroke is touched.
     */
    private fun recordOverlaps(newMemoStrokes: List<Stroke>) {
        if (newMemoStrokes.isEmpty()) return
        val syncDao = db.deviceSyncDao()
        // Not seen by the sender when it wrote: ink still waiting here, and ink this tablet had
        // uploaded but the sender had not read (two tablets syncing at the same moment both find
        // their queue empty when the other's ink comes)
        val unsent = (
            syncDao.getPendingStrokeAddIds() + syncDao.getUntrackedStrokeIds() +
                (senderHasReadMySeq?.let { overlapStore.uploadedAfter(it) } ?: emptySet())
            ).toSet()
        if (unsent.isEmpty()) return
        fun ink(strokes: List<Stroke>) = strokes.map {
            com.boox.day.editor.MemoOverlap.Ink(it.id, android.graphics.RectF(it.left, it.top, it.right, it.bottom))
        }
        for ((pageId, arrived) in newMemoStrokes.groupBy { it.pageId }) {
            val arrivedIds = arrived.map { it.id }.toSet()
            val mine = db.strokeDao().getAllForPage(pageId).filter { it.id in unsent && it.id !in arrivedIds }
            if (mine.isEmpty()) continue
            val theirNote = com.boox.day.editor.MemoOverlap.otherNote(ink(arrived), ink(mine))
            if (theirNote.isEmpty()) continue
            val myNote = com.boox.day.editor.MemoOverlap.otherNote(ink(mine), theirNote)
            if (myNote.isEmpty()) continue
            overlapStore.addOffer(pageId, moveIds = theirNote.map { it.id }, otherIds = myNote.map { it.id })
            overlapStore.addNoteToSend(
                MemoOverlapNote(pageId, senderNote = myNote.map { it.id }, otherNote = theirNote.map { it.id })
            )
        }
    }

    private fun applyStrokeDelete(
        op: SyncWireOp,
        remoteDeviceId: String,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>,
        modifiedTaskDays: MutableSet<String>,
        inkChangedTasks: MutableSet<String>
    ): Boolean {
        val syncDao = db.deviceSyncDao()
        // Deletes run after the adds of a batch: a delete older than the stroke we hold belongs to
        // the stroke's earlier life (it was moved, i.e. removed and added again) and must not take it.
        val knownStroke = syncDao.getMeta(DeviceSyncEntityType.STROKE, op.entityId)
        if (knownStroke != null && HlcTimestamp.compareRaw(op.hlc, knownStroke.lastHlc) < 0) return false
        val existingStroke = runCatching { db.strokeDao().getById(op.entityId) }.getOrNull()
        // The page was just kept against its delete: it comes back whole, not with only the new ink.
        if (existingStroke != null && existingStroke.pageId in pagesKeptAgainstDelete) return false
        // Task ink: the original goes with the stroke (also one this tablet has not fitted yet), and
        // the rest of the task's ink is fitted again without it
        val inkOrigin = db.taskInkOriginDao().get(op.entityId)
        // The task was just kept against its delete: the ink the same tablet deleted with it stays
        if (inkOrigin != null && tasksKeptAgainstDelete[inkOrigin.syncTaskId] == remoteDeviceId) return false
        if (existingStroke != null) {
            db.strokeDao().deleteAll(listOf(existingStroke.id))
            modifiedPageIds += existingStroke.pageId
            db.taskDao().getDayDateByPageId(existingStroke.pageId)?.let { modifiedTaskDays += it }
            db.dayPageDao().getDateByPageId(existingStroke.pageId)?.let { modifiedMemoDays += it }
        }
        if (inkOrigin != null) {
            db.taskInkOriginDao().delete(listOf(op.entityId))
            inkChangedTasks += inkOrigin.syncTaskId
        }
        // Deleted on another tablet: nothing here replaces it, so nothing is kept of it
        db.taskInkOriginDao().deleteRemoved(listOf(op.entityId))
        syncDao.deleteMeta(DeviceSyncEntityType.STROKE, op.entityId)
        val knownTombstone = syncDao.getTombstone(DeviceSyncEntityType.STROKE, op.entityId)
        if (knownTombstone == null || HlcTimestamp.compareRaw(op.hlc, knownTombstone.deletedHlc) > 0) {
            syncDao.upsertTombstone(SyncTombstone(DeviceSyncEntityType.STROKE, op.entityId, op.hlc, now))
        }
        return true
    }

    // ── Text Annotations, Images, Attachments ───────────────────────────────────────────────

    private fun applyTextUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.TEXT_ANNOTATION, op.entityId, op.hlc)) return false
        val payload = decodePayload<TextAnnotationPayload>(op) ?: return false
        if (PagePersistenceGate.isDeleting(payload.pageId)) return false
        ensurePageRow(payload.pageId, payload.createdAt, remoteDeviceId)
        val syncDao = db.deviceSyncDao()
        val existing = runBlocking { db.textAnnotationDao().getById(payload.id) }
        val prevMeta = syncDao.getMeta(DeviceSyncEntityType.TEXT_ANNOTATION, payload.id)

        // "Changed here since the last sync" means an edit of ours is still waiting to be sent.
        // (Judged by "we wrote it last and the text differs", every edit made on the other tablet
        // to a box written here produced a "[Conflict copy]".)
        val localModified = existing != null &&
            prevMeta != null &&
            existing.content != payload.content &&
            syncDao.countOutboxForEntity(DeviceSyncEntityType.TEXT_ANNOTATION, payload.id) > 0

        val merge = if (existing != null && prevMeta != null) {
            val localPayload = TextAnnotationPayload(
                id = existing.id,
                pageId = existing.pageId,
                content = existing.content,
                x = existing.x,
                y = existing.y,
                width = existing.width,
                height = existing.height,
                fontSize = existing.fontSize,
                fontFamily = existing.fontFamily,
                fontWeight = existing.fontWeight,
                fontStyle = existing.fontStyle,
                textColor = existing.textColor,
                backgroundColor = existing.backgroundColor,
                textAlign = existing.textAlign,
                padding = existing.padding,
                spans = existing.spans,
                sourceFormat = existing.sourceFormat,
                sourceType = existing.sourceType,
                sourceStrokeIds = existing.sourceStrokeIds,
                recognitionLanguage = existing.recognitionLanguage,
                recognitionConfidence = existing.recognitionConfidence,
                createdAt = existing.createdAt.time
            )
            SyncMergeEngine.mergeTextAnnotation(
                local = localPayload,
                localHlc = prevMeta.lastHlc,
                localWasModifiedSinceSync = localModified,
                remote = payload,
                remoteHlc = op.hlc
            )
        } else {
            SyncMergeEngine.TextAnnotationMergeResult(payload, op.hlc, null)
        }

        val winnerEntity = merge.winner.toEntity(clock())
        runBlocking { db.textAnnotationDao().insert(winnerEntity) }
        val winnerJson = json.encodeToString(merge.winner)
        syncDao.upsertMeta(
            SyncEntityMeta(
                DeviceSyncEntityType.TEXT_ANNOTATION,
                merge.winner.id,
                merge.winnerHlc,
                null,
                DeviceSyncScanner.sha256Hex(winnerJson),
                remoteDeviceId,
                extraMetaJson = merge.winner.content
            )
        )

        merge.conflictCopy?.let { copyPayload ->
            val copyEntity = copyPayload.toEntity(clock())
            runBlocking { db.textAnnotationDao().insert(copyEntity) }
            val copyJson = json.encodeToString(copyPayload)
            syncDao.upsertMeta(
                SyncEntityMeta(
                    DeviceSyncEntityType.TEXT_ANNOTATION,
                    copyPayload.id,
                    merge.winnerHlc,
                    null,
                    DeviceSyncScanner.sha256Hex(copyJson),
                    remoteDeviceId,
                    extraMetaJson = copyPayload.content
                )
            )
        }
        syncDao.deleteTombstone(DeviceSyncEntityType.TEXT_ANNOTATION, payload.id)
        modifiedPageIds += payload.pageId
        db.dayPageDao().getDateByPageId(payload.pageId)?.let { modifiedMemoDays += it }
        return true
    }

    private fun applyTextDelete(
        op: SyncWireOp,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.TEXT_ANNOTATION, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        val existing = runBlocking { db.textAnnotationDao().getById(op.entityId) }
        if (existing != null) {
            runBlocking { db.textAnnotationDao().deleteById(existing.id) }
            modifiedPageIds += existing.pageId
            db.dayPageDao().getDateByPageId(existing.pageId)?.let { modifiedMemoDays += it }
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.TEXT_ANNOTATION, op.entityId)
        db.deviceSyncDao().upsertTombstone(
            SyncTombstone(DeviceSyncEntityType.TEXT_ANNOTATION, op.entityId, op.hlc, now)
        )
        return true
    }

    private fun applyImageUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.IMAGE, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.IMAGE, op.entityId, op.hlc)) return false
        val payload = decodePayload<ImagePayload>(op) ?: return false
        if (PagePersistenceGate.isDeleting(payload.pageId)) return false
        ensurePageRow(payload.pageId, payload.createdAt, remoteDeviceId)

        val resolvedUri = if (payload.blobSha256 != null) {
            val safeSubpath = payload.relativeSubpath
                ?.takeIf { !it.contains("..") && !it.startsWith("/") }
                ?: "${payload.blobSha256}.${payload.originalExt ?: "png"}"
            val localFile = File(File(context.filesDir, "booxdaydb/images"), safeSubpath)
            registerPendingBlobIfMissing(
                sha256 = payload.blobSha256,
                kind = "IMAGE",
                localRelPath = "images/$safeSubpath",
                mimeType = payload.mimeType ?: "image/png",
                file = localFile
            )
            Uri.fromFile(localFile).toString()
        } else {
            payload.externalUri
        }

        val entity = Image(
            id = payload.id,
            x = payload.x,
            y = payload.y,
            height = payload.height,
            width = payload.width,
            uri = resolvedUri,
            pageId = payload.pageId,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(now)
        )
        db.ImageDao().create(entity)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.IMAGE, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.IMAGE, payload.id)
        modifiedPageIds += payload.pageId
        db.dayPageDao().getDateByPageId(payload.pageId)?.let { modifiedMemoDays += it }
        return true
    }

    private fun applyImageDelete(
        op: SyncWireOp,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.IMAGE, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        val existing = runCatching { db.ImageDao().getById(op.entityId) }.getOrNull()
        if (existing != null) {
            db.ImageDao().deleteAll(listOf(existing.id))
            modifiedPageIds += existing.pageId
            db.dayPageDao().getDateByPageId(existing.pageId)?.let { modifiedMemoDays += it }
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.IMAGE, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.IMAGE, op.entityId, op.hlc, now))
        return true
    }

    private fun applyAttachmentUpsert(
        op: SyncWireOp,
        remoteDeviceId: String,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        if (isBlockedByTombstone(DeviceSyncEntityType.ATTACHMENT, op.entityId, op.hlc)) return false
        if (isStaleEntityOp(DeviceSyncEntityType.ATTACHMENT, op.entityId, op.hlc)) return false
        val payload = decodePayload<AttachmentPayload>(op) ?: return false
        if (PagePersistenceGate.isDeleting(payload.pageId)) return false
        ensurePageRow(payload.pageId, payload.createdAt, remoteDeviceId)
        val entity = Attachment(
            id = payload.id,
            x = payload.x,
            y = payload.y,
            width = payload.width,
            height = payload.height,
            filePath = payload.sourceFilePath,
            displayName = payload.displayName,
            fileType = payload.fileType,
            pageId = payload.pageId,
            createdAt = Date(payload.createdAt),
            updatedAt = Date(clock())
        )
        db.attachmentDao().create(entity)
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.ATTACHMENT, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        db.deviceSyncDao().deleteTombstone(DeviceSyncEntityType.ATTACHMENT, payload.id)
        modifiedPageIds += payload.pageId
        db.dayPageDao().getDateByPageId(payload.pageId)?.let { modifiedMemoDays += it }
        return true
    }

    private fun applyAttachmentDelete(
        op: SyncWireOp,
        now: Long,
        modifiedPageIds: MutableSet<String>,
        modifiedMemoDays: MutableSet<String>
    ): Boolean {
        val meta = db.deviceSyncDao().getMeta(DeviceSyncEntityType.ATTACHMENT, op.entityId)
        if (meta != null && HlcTimestamp.compareRaw(op.hlc, meta.lastHlc) < 0) return false
        val existing = db.attachmentDao().getById(op.entityId)
        if (existing != null) {
            db.attachmentDao().deleteAll(listOf(existing.id))
            modifiedPageIds += existing.pageId
            db.dayPageDao().getDateByPageId(existing.pageId)?.let { modifiedMemoDays += it }
        }
        db.deviceSyncDao().deleteMeta(DeviceSyncEntityType.ATTACHMENT, op.entityId)
        db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.ATTACHMENT, op.entityId, op.hlc, now))
        return true
    }

    // ── Portable Settings & Optional OCR Reuse ──────────────────────────────────────────────

    private fun applySettingsPatch(op: SyncWireOp, remoteDeviceId: String, reminders: ReminderChanges): Boolean {
        val payload = decodePayload<SettingsPatchPayload>(op) ?: return false
        val kvDao = db.kvDao()
        val syncDao = db.deviceSyncDao()

        return when (payload.settingKey) {
            PortableSettingsCodec.KEY_APP_SETTINGS -> {
                val localSettings = kvDao.get(APP_SETTINGS_KEY)?.let {
                    runCatching { json.decodeFromString(AppSettings.serializer(), it.value) }.getOrNull()
                } ?: AppSettings(version = 1)
                val prevMeta = syncDao.getMeta(DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_APP_SETTINGS)
                val localHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson)
                val remoteFieldHlcs = payload.fields.keys.associateWith {
                    op.fieldHlcs?.get(it) ?: op.hlc
                }
                val (merged, mergedHlcs) = PortableSettingsCodec.mergeAppSettings(
                    localSettings = localSettings,
                    localFieldHlcs = localHlcs,
                    remoteFields = payload.fields,
                    remoteFieldHlcs = remoteFieldHlcs,
                    fallbackRemoteHlc = op.hlc
                )
                kvDao.set(Kv(APP_SETTINGS_KEY, json.encodeToString(AppSettings.serializer(), merged)))
                reminders.settings(localSettings, merged)
                val fieldMap = PortableSettingsCodec.toFieldMap(merged)
                val fieldMapJson = json.encodeToString(fieldMap)
                val maxHlc = listOfNotNull(prevMeta?.lastHlc, op.hlc).maxWith { a, b -> HlcTimestamp.compareRaw(a, b) }
                syncDao.upsertMeta(
                    SyncEntityMeta(
                        entityType = DeviceSyncEntityType.SETTINGS,
                        entityId = PortableSettingsCodec.KEY_APP_SETTINGS,
                        lastHlc = maxHlc,
                        fieldHlcsJson = json.encodeToString(mergedHlcs),
                        contentHash = DeviceSyncScanner.sha256Hex(fieldMapJson),
                        originDeviceId = remoteDeviceId,
                        extraMetaJson = fieldMapJson
                    )
                )
                val mergedPatchJson = json.encodeToString(
                    SettingsPatchPayload(
                        settingKey = PortableSettingsCodec.KEY_APP_SETTINGS,
                        fields = fieldMap
                    )
                )
                syncDao.updateUnbatchedOutboxPayload(
                    DeviceSyncEntityType.SETTINGS,
                    PortableSettingsCodec.KEY_APP_SETTINGS,
                    mergedPatchJson
                )
                true
            }
            PortableSettingsCodec.KEY_AI_PREFERENCES -> {
                if (isStaleEntityOp(DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_AI_PREFERENCES, op.hlc)) {
                    return false
                }
                val remoteJson = payload.rawValueJson ?: return false
                val sanitized = PortableSettingsCodec.sanitizeAiPreferences(remoteJson) ?: return false
                kvDao.set(Kv(PortableSettingsCodec.KEY_AI_PREFERENCES, sanitized))
                syncDao.upsertMeta(
                    SyncEntityMeta(
                        DeviceSyncEntityType.SETTINGS,
                        PortableSettingsCodec.KEY_AI_PREFERENCES,
                        op.hlc, null,
                        DeviceSyncScanner.sha256Hex(sanitized),
                        remoteDeviceId
                    )
                )
                true
            }
            PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS -> {
                val remoteJson = payload.rawValueJson ?: return false
                val localJson = kvDao.get(PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS)?.value
                val mergedJson = PortableSettingsCodec.mergeMemoActionItems(localJson, remoteJson)
                kvDao.set(Kv(PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS, mergedJson))
                val prevMeta = syncDao.getMeta(DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS)
                val maxHlc = listOfNotNull(prevMeta?.lastHlc, op.hlc).maxWith { a, b -> HlcTimestamp.compareRaw(a, b) }
                syncDao.upsertMeta(
                    SyncEntityMeta(
                        DeviceSyncEntityType.SETTINGS,
                        PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS,
                        maxHlc, null,
                        DeviceSyncScanner.sha256Hex(mergedJson),
                        remoteDeviceId
                    )
                )
                true
            }
            else -> false
        }
    }

    private fun applyOcrUpsert(op: SyncWireOp, remoteDeviceId: String): Boolean {
        if (isStaleEntityOp(DeviceSyncEntityType.OCR, op.entityId, op.hlc)) return false
        val payload = decodePayload<OcrPagePayload>(op) ?: return false
        // STRICT (§2.1, §12 Phase 5): ONLY sync MEMO and TASK OCR — NEVER BOOX_NOTE!
        if (payload.sourceType != "MEMO" && payload.sourceType != "TASK") return false

        val ocrDao = db.unifiedOcrDao()
        val existingPage = runBlocking { ocrDao.getOcrPage(payload.id) }
        if (existingPage != null && existingPage.ocrAt >= payload.ocrAt &&
            existingPage.status == UnifiedOcrStatus.SUCCESS.name
        ) {
            return false
        }
        val ocrPage = UnifiedOcrPage(
            id = payload.id,
            sourceType = payload.sourceType,
            sourceId = payload.sourceId,
            pageId = payload.pageId,
            sourceCreatedAt = payload.sourceCreatedAt,
            sourceModifiedAt = payload.sourceModifiedAt,
            ocrVersion = payload.ocrVersion,
            ocrAt = payload.ocrAt,
            status = UnifiedOcrStatus.SUCCESS.name,
            textHash = payload.textHash,
            firstIndexedAt = existingPage?.firstIndexedAt?.takeIf { it > 0L } ?: payload.ocrAt
        )
        val ocrText = UnifiedOcrText(
            id = payload.id,
            sourceType = payload.sourceType,
            sourceId = payload.sourceId,
            pageId = payload.pageId,
            text = payload.text,
            textNormalized = payload.textNormalized,
            cleanText = payload.text,
            language = payload.language,
            wordCount = payload.wordCount,
            confidence = payload.confidence ?: 0.9f,
            synopsis = payload.synopsis,
            updatedAt = payload.updatedAt
        )
        runBlocking {
            ocrDao.upsertOcrPage(ocrPage)
            ocrDao.upsertOcrText(ocrText) // Room FTS4 triggers automatically update unified_ocr_fts!
        }
        val hash = DeviceSyncScanner.sha256Hex(json.encodeToString(payload))
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(DeviceSyncEntityType.OCR, payload.id, op.hlc, null, hash, remoteDeviceId)
        )
        return true
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────────────────

    private fun resolveIncomingBackground(
        rawBackground: String,
        blobSha256: String?,
        relativePath: String?,
        now: Long
    ): String {
        if (blobSha256 == null) return rawBackground
        val safeRel = relativePath?.takeIf { !it.contains("..") && !it.startsWith("/") }
            ?: "$blobSha256.png"
        val bgFile = File(ensureBackgroundsFolder(context), safeRel)
        registerPendingBlobIfMissing(
            sha256 = blobSha256,
            kind = "BACKGROUND",
            localRelPath = "backgrounds/$safeRel",
            mimeType = DeviceSyncScanner.mimeTypeForExt(safeRel.substringAfterLast('.', "")),
            file = bgFile
        )
        return bgFile.absolutePath
    }

    private fun registerPendingBlobIfMissing(
        sha256: String,
        kind: String,
        localRelPath: String,
        mimeType: String,
        file: File
    ) {
        val syncDao = db.deviceSyncDao()
        val existing = syncDao.getBlobState(sha256)
        var existsLocally = file.isFile && file.length() > 0L
        if (existing != null && !existsLocally && existing.localPath != localRelPath) {
            // The same picture is already on this tablet under another name (one blob row per
            // content): copy it, or this second place would stay empty forever.
            val known = File(File(context.filesDir, "booxdaydb"), existing.localPath)
            if (known.isFile && known.length() > 0L) {
                runCatching {
                    file.parentFile?.mkdirs()
                    known.copyTo(file, overwrite = true)
                }
                existsLocally = file.isFile && file.length() > 0L
            }
        }
        if (existing == null) {
            syncDao.upsertBlobState(
                SyncBlobState(
                    sha256 = sha256,
                    kind = kind,
                    localPath = localRelPath,
                    sizeBytes = if (existsLocally) file.length() else 0L,
                    mimeType = mimeType,
                    uploaded = true, // Already exists in cloud (remote device uploaded it)
                    verifiedAt = if (existsLocally) clock() else 0L // 0L signals BlobManager to download!
                )
            )
        }
    }

    private fun parseFieldHlcs(raw: String?): Map<String, String> =
        raw?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }.orEmpty()

    private inline fun <reified T> decodePayload(op: SyncWireOp): T? =
        json.decodeFromJsonElement<T>(requireNotNull(op.payload) { "Missing payload for ${op.type}" })

    private fun TextAnnotationPayload.toEntity(now: Long): TextAnnotation = TextAnnotation(
        id = id,
        content = content,
        x = x,
        y = y,
        width = width,
        height = height,
        fontSize = fontSize,
        fontFamily = fontFamily,
        fontWeight = fontWeight,
        fontStyle = fontStyle,
        textColor = textColor,
        backgroundColor = backgroundColor,
        textAlign = textAlign,
        padding = padding,
        spans = spans,
        sourceFormat = sourceFormat,
        pageId = pageId,
        sourceType = sourceType,
        sourceStrokeIds = sourceStrokeIds,
        recognitionLanguage = recognitionLanguage,
        recognitionConfidence = recognitionConfidence,
        createdAt = Date(createdAt),
        updatedAt = Date(now)
    )

    companion object {
        private const val TAG = "DeviceSyncApplier"

        private fun opDependencyRank(opType: String): Int = when (opType) {
            DeviceSyncOpType.FOLDER_UPSERT,
            DeviceSyncOpType.LOCAL_CALENDAR_UPSERT,
            DeviceSyncOpType.RECURRING_TEMPLATE_UPSERT -> 0

            DeviceSyncOpType.NOTEBOOK_UPSERT,
            DeviceSyncOpType.PAGE_UPSERT,
            DeviceSyncOpType.RECURRING_EXCEPTION_UPSERT,
            DeviceSyncOpType.LOCAL_EVENT_UPSERT -> 1

            DeviceSyncOpType.DAY_PAGE_UPSERT,
            DeviceSyncOpType.TASK_UPSERT,
            DeviceSyncOpType.TASK_MOVE -> 2

            DeviceSyncOpType.STROKE_ADD,
            DeviceSyncOpType.TEXT_UPSERT,
            DeviceSyncOpType.IMAGE_UPSERT,
            DeviceSyncOpType.ATTACHMENT_UPSERT,
            DeviceSyncOpType.SETTINGS_PATCH,
            DeviceSyncOpType.OCR_UPSERT -> 3

            // Deletes run after upserts so HLC comparisons determine final state cleanly. Among them the
            // page goes first, then what was on it, then its day: a page kept against its delete
            // (ink the other tablet never saw) keeps its ink and its day.
            // A task goes before its ink, for the same reason (see keepTaskAgainstDelete).
            DeviceSyncOpType.PAGE_DELETE -> 4
            DeviceSyncOpType.TASK_DELETE -> 5
            DeviceSyncOpType.DAY_PAGE_DELETE -> 7
            else -> 6
        }
    }
}
