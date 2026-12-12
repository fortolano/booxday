package com.boox.day.devicesync

import android.content.Context
import android.util.Base64
import com.boox.day.diagnostics.Log
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.computeStrokeMask
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.data.db.isUndecodable
import com.boox.day.data.ensureBackgroundsFolder
import com.boox.day.devicesync.transport.RemoteWriteResult
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.ocr.model.UnifiedOcrStatus
import com.boox.day.sync.BackupArchive
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskPagination
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import java.util.UUID

sealed class CompactionResult {
    data object Skipped : CompactionResult()
    data class Compacted(
        val epoch: Long,
        val snapshotOpsCount: Int,
        val tombstonesIncluded: Int,
        val prunedOwnOpFiles: Int
    ) : CompactionResult()
    data class Aborted(val reason: String) : CompactionResult()
}

/**
 * Opportunistic log compaction & base snapshot builder (§4.8, AC-10).
 *
 * - Builds a complete canonical `SyncSnapshotEnvelope` from live Tier 1 Room state + 90-day tombstones
 *   + combined `vectorClock`, uploads it to `Sync/snapshots/`, and atomically advances `manifest.json`.
 * - Strictly preserves the single-writer invariant: prunes ONLY this device's OWN `ops/<deviceId>/`
 *   files whose `seq <= vectorClock[deviceId]` AND that every other active peer (seen within 90 days)
 *   has already acked (`peerAcks[deviceId] >= seq`) or superseded via `appliedSnapshotEpoch >= epoch`.
 * - Dormant devices offline > 90 days automatically fall back to the snapshot on reconnect without
 *   losing their local unuploaded outbox edits (AC-10).
 */
class CompactionManager(
    private val context: Context,
    private val db: AppDatabase,
    private val identityStore: DeviceIdentityStore,
    private val hlc: HybridLogicalClock,
    private val geometryProvider: () -> LocalDeviceGeometry = { LocalDeviceGeometry.fromDevice(context) },
    private val minOpFilesToCompact: Int = DEFAULT_MIN_OP_FILES,
    private val minIntervalBetweenCompactionsMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val activePeerWindowMs: Long = DEFAULT_RETENTION_MS,
    private val tombstoneRetentionMs: Long = DEFAULT_RETENTION_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Days on full screen pages now (their tasks sit on other pages and rows for the moment). */
    private val reflowedDays: () -> Set<String> = { TaskPagination.reflowedDays() }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun compactIfNeeded(
        transport: SyncTransport,
        manifest: SyncManifest,
        allDescriptors: List<DeviceDescriptor>,
        force: Boolean = false,
        restoreHlc: String? = null
    ): CompactionResult {
        val now = clock()
        val bumpRestoreEpoch = restoreHlc != null
        val coverOnly = identityStore.needsCoverageSnapshot && !bumpRestoreEpoch
        if (!force && !coverOnly && identityStore.lastCompactionAt > 0L &&
            (now - identityStore.lastCompactionAt) < minIntervalBetweenCompactionsMs
        ) {
            return CompactionResult.Skipped
        }
        // A snapshot says where every task sits. A day on full screen pages has its tasks on other
        // pages and rows for now (page 2, row 4 is page 1, row 14 there): a tablet joining from
        // such a snapshot would put them in the wrong rows. It is made once the day is back.
        if (reflowedDays().isNotEmpty()) {
            return if (force) CompactionResult.Aborted("A Tasks day is open in full screen") else CompactionResult.Skipped
        }

        val identity = identityStore.ensureIdentity()
        val deviceId = identity.deviceId

        if (!force && !coverOnly) {
            // This runs after EVERY sync cycle, so "nothing to do" must cost no network call: the op
            // files not yet covered by a snapshot are counted from what the cycle already read
            // (each device's last number minus the number the last snapshot covers).
            val uncompacted = allDescriptors.sumOf { desc ->
                if (!desc.active && desc.deviceId != deviceId) 0L
                else (desc.lastSeq - (manifest.vectorClock[desc.deviceId] ?: 0L)).coerceAtLeast(0L)
            }
            if (uncompacted < minOpFilesToCompact) return CompactionResult.Skipped
            // A try that failed (another tablet got there first, upload refused) is not repeated every cycle.
            if (lastAttemptAt > 0L && (now - lastAttemptAt) in 0 until RETRY_AFTER_FAILED_ATTEMPT_MS) {
                return CompactionResult.Skipped
            }
        }
        lastAttemptAt = now

        val ownOpFiles = if (coverOnly) emptyList() else transport.listOpFiles(deviceId, afterSeq = 0L)
        val currentRemoteManifest = transport.readManifest()
        val baseManifest = currentRemoteManifest?.content ?: manifest
        if (baseManifest.syncSpaceId != manifest.syncSpaceId) return CompactionResult.Aborted("Sync space changed")
        if (!SyncBatchCodec.supportsManifest(baseManifest)) {
            return CompactionResult.Aborted("Update BooxDay to read this sync folder")
        }
        if (!bumpRestoreEpoch) {
            // A snapshot replaces the previous one for every tablet that joins later, so it may only be
            // made from a database that holds at least what the previous one held: the restored backup
            // it stands for must be loaded here, and every peer applied at least as far.
            if (baseManifest.restoreEpoch > identityStore.appliedRestoreEpoch) return CompactionResult.Skipped
            val applied = db.deviceSyncDao().getAllPeerCursors().associate { it.peerDeviceId to it.lastAppliedSeq }
            val behind = baseManifest.vectorClock.any { (peerId, seq) ->
                peerId != deviceId && (applied[peerId] ?: 0L) < seq
            }
            if (behind) return CompactionResult.Skipped
        }
        val nextEpoch = baseManifest.latestSnapshotEpoch + 1L
        val nextRestoreEpoch = if (bumpRestoreEpoch) baseManifest.restoreEpoch + 1L else baseManifest.restoreEpoch

        // The clock says exactly what THIS database holds: our own uploads and what we applied of each
        // peer. Numbers from the previous manifest are not carried over: another tablet may have
        // applied more of a peer than we have, and a snapshot that claims those ops without holding
        // them makes every device that loads it skip them for good.
        val syncDao = db.deviceSyncDao()
        val vectorClock = LinkedHashMap<String, Long>()
        vectorClock[deviceId] = identityStore.lastUploadedSeq
        for (cursor in syncDao.getAllPeerCursors()) {
            vectorClock[cursor.peerDeviceId] = cursor.lastAppliedSeq
        }

        // Exclude expired tombstones from this snapshot, but keep them locally until publication.
        val retentionCutoff = if (coverOnly) 0L else now - tombstoneRetentionMs

        val (snapshotOps, snapshotTombstones) = buildCanonicalSnapshotContents(retentionCutoff, now, restoreHlc)
        // Full screen may have been opened while the cloud was being read: what was just read
        // could hold that day's full screen pages and rows. Nothing has been uploaded yet.
        if (reflowedDays().isNotEmpty()) {
            return if (force) CompactionResult.Aborted("A Tasks day is open in full screen") else CompactionResult.Skipped
        }
        val geometry = geometryProvider()
        val snapshotFileName = SyncBatchCodec.snapshotFileName(nextEpoch, deviceId)
        val snapshot = SyncSnapshotEnvelope(
            protocolVersion = SyncProtocol.VERSION,
            encryption = SyncProtocol.ENCRYPTION_NONE,
            syncSpaceId = baseManifest.syncSpaceId,
            epoch = nextEpoch,
            restoreEpoch = nextRestoreEpoch,
            createdByDeviceId = deviceId,
            createdAtWallMs = now,
            vectorClock = vectorClock,
            tombstoneWatermarkHlc = hlc.current().format(),
            authorDevice = AuthorDeviceInfo(
                model = identityStore.deviceName,
                canvasWidthPx = geometry.canvasWidthPx,
                canvasHeightPx = geometry.canvasHeightPx,
                physicalDpi = geometry.physicalDpi
            ),
            opsSha256 = SyncBatchCodec.computeOpsSha256(snapshotOps),
            ops = snapshotOps,
            tombstones = snapshotTombstones
        )

        val tmpDir = File(context.cacheDir, "device_sync_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "compact_${UUID.randomUUID()}.json.gz")
        val readBack = File(tmpDir, "verify_${UUID.randomUUID()}.json.gz")
        try {
            SyncBatchCodec.encodeSnapshotToFile(snapshot, tmpFile)
            val remote = transport.uploadSnapshot(snapshotFileName, tmpFile)
            // The next step can make this the only surviving copy. Verify the entire file,
            // including the restore epoch and tombstones outside the operations checksum.
            transport.downloadFile(remote, readBack)
            if (readBack.length() != tmpFile.length() ||
                DeviceSyncScanner.sha256File(readBack) != DeviceSyncScanner.sha256File(tmpFile)
            ) {
                return CompactionResult.Aborted("Could not verify the uploaded sync snapshot")
            }
        } finally {
            readBack.delete()
            tmpFile.delete()
        }

        val updatedManifest = baseManifest.copy(
            latestSnapshotEpoch = nextEpoch,
            latestSnapshotFile = snapshotFileName,
            vectorClock = vectorClock,
            restoreEpoch = nextRestoreEpoch
        )
        when (transport.updateManifest(updatedManifest, currentRemoteManifest?.etag)) {
            is RemoteWriteResult.Written -> Unit
            is RemoteWriteResult.PreconditionFailed, is RemoteWriteResult.AlreadyExists -> {
                return CompactionResult.Aborted("Manifest updated concurrently by another device")
            }
        }

        if (coverOnly) {
            // A fresh space can start at e.g. 41. Supply an authoritative baseline without
            // treating the unused numbers as proof that any remote history may be pruned.
            identityStore.needsCoverageSnapshot = false
            lastAttemptAt = 0L
            return CompactionResult.Compacted(nextEpoch, snapshotOps.size, snapshotTombstones.size, 0)
        }

        syncDao.pruneTombstonesOlderThan(retentionCutoff)
        // Safely prune ONLY own op files acked by every active peer (seen within activePeerWindowMs)
        val ownSeqInSnapshot = vectorClock[deviceId] ?: 0L
        val activeOtherPeers = allDescriptors.filter { desc ->
            desc.deviceId != deviceId &&
                desc.active &&
                (now - desc.lastSeenAt) <= activePeerWindowMs
        }
        val safePruneSeq = if (activeOtherPeers.isEmpty()) {
            ownSeqInSnapshot
        } else {
            val minPeerAck = activeOtherPeers.minOf { peer ->
                if (peer.appliedSnapshotEpoch >= nextEpoch) ownSeqInSnapshot
                else peer.peerAcks[deviceId] ?: 0L
            }
            minOf(ownSeqInSnapshot, minPeerAck)
        }

        var pruned = 0
        for (opFile in ownOpFiles) {
            if (opFile.seq <= safePruneSeq) {
                runCatching {
                    transport.deleteFile(opFile.remoteIdOrPath)
                    pruned++
                }.onFailure {
                    Log.w(TAG, "Failed pruning own compacted op seq=${opFile.seq}: ${it.javaClass.simpleName}")
                }
            }
        }

        // Keep the new snapshot and the one before it; older ones (and leftovers of failed tries) go.
        runCatching {
            for (old in transport.listSnapshots()) {
                if (old.epoch < nextEpoch - 1L) transport.deleteFile(old.remoteIdOrPath)
            }
        }.onFailure { Log.w(TAG, "Old snapshot cleanup skipped: ${it.javaClass.simpleName}") }

        identityStore.appliedRestoreEpoch = maxOf(identityStore.appliedRestoreEpoch, nextRestoreEpoch)
        identityStore.lastCompactionAt = now
        lastAttemptAt = 0L
        return CompactionResult.Compacted(
            epoch = nextEpoch,
            snapshotOpsCount = snapshotOps.size,
            tombstonesIncluded = snapshotTombstones.size,
            prunedOwnOpFiles = pruned
        )
    }

    private fun buildCanonicalSnapshotContents(
        tombstoneCutoffMs: Long,
        now: Long,
        restoreHlc: String?
    ): Pair<List<SyncWireOp>, List<SyncTombstoneWire>> {
        val syncDao = db.deviceSyncDao()
        val geometry = geometryProvider()
        // An explicitly published restore starts fresh, without clearing local sync records
        // while the upload can still fail. Ordinary snapshots keep each edit's original stamp.
        val metaMap = if (restoreHlc != null) emptyMap() else syncDao.getAllMeta().associateBy { it.entityType to it.entityId }
        val fallbackHlc = restoreHlc ?: hlc.current().format()
        val ops = mutableListOf<SyncWireOp>()

        fun hlcOf(type: String, id: String): String =
            metaMap[type to id]?.lastHlc?.takeIf { it.isNotEmpty() } ?: fallbackHlc
        fun fieldHlcsOf(type: String, id: String): Map<String, String>? =
            metaMap[type to id]?.fieldHlcsJson?.let { raw ->
                runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
            }

        fun addOp(
            opType: String,
            entityType: String,
            entityId: String,
            payloadElem: kotlinx.serialization.json.JsonElement
        ) {
            ops += SyncWireOp(
                opId = "snap:${entityType}:${entityId}",
                type = opType,
                entityType = entityType,
                entityId = entityId,
                hlc = hlcOf(entityType, entityId),
                payload = payloadElem,
                fieldHlcs = fieldHlcsOf(entityType, entityId)
            )
        }

        val allAccounts = runBlocking { db.connectedAccountDao().getActiveAccounts() }
        val accountsById = allAccounts.associateBy { it.id }
        val allLocalCalendars = runBlocking { db.localCalendarDao().getAll() }
        val defaultLocalCalId = allLocalCalendars.firstOrNull { it.isDefault }?.id
        val strictlyLocalEvents = runBlocking { db.localEventDao().getAllEvents() }
            .filter(DeviceSyncScanner::isStrictlyLocalEvent)
        val strictlyLocalEventIds = strictlyLocalEvents.mapTo(HashSet()) { it.id }
        val calendarEventsById = runBlocking {
            db.calendarEventDao().getAll().associate { it.id to (it.providerId to it.accountEmail) }
        }

        // Folders
        for (f in db.folderDao().getAllFolders()) {
            addOp(
                DeviceSyncOpType.FOLDER_UPSERT, DeviceSyncEntityType.FOLDER, f.id,
                json.encodeToJsonElement(FolderPayload(f.id, f.title, f.parentFolderId, f.createdAt.time))
            )
        }

        // Notebooks
        val bgDir = ensureBackgroundsFolder(context).canonicalFile
        for (nb in db.notebookDao().getAllNotebooks()) {
            val bgBlob = findBlobForBackground(nb.defaultBackground, bgDir)
            addOp(
                DeviceSyncOpType.NOTEBOOK_UPSERT, DeviceSyncEntityType.NOTEBOOK, nb.id,
                json.encodeToJsonElement(
                    NotebookPayload(
                        id = nb.id,
                        title = nb.title,
                        pageIds = nb.pageIds,
                        parentFolderId = nb.parentFolderId,
                        defaultBackground = bgBlob?.let { "blob:${it.first}" } ?: nb.defaultBackground,
                        defaultBackgroundType = nb.defaultBackgroundType,
                        defaultBackgroundBlobSha256 = bgBlob?.first,
                        defaultBackgroundRelativePath = bgBlob?.second,
                        createdAt = nb.createdAt.time
                    )
                )
            )
        }

        // Tasks lookup. Ink written here that has no original yet gets one first (a snapshot can be
        // made right after a restore, before any scan), so no handwriting is left out.
        db.taskInkOriginDao().deleteWithoutTask()
        geometry.taskRowsOrNull()?.let { TaskInkStore.adoptNewInk(db, it, identityStore.ensureIdentity().deviceId) }
        val allTasks = db.taskDao().getAllTasks()
        val taskPageIds = allTasks.mapTo(HashSet()) { it.pageId }
        val taskLinksByTaskId = db.taskSyncDao().getAllLinks().associateBy { it.taskId }
        val taskIdToSyncId = allTasks.mapNotNull { t -> t.syncTaskId?.let { t.id to it } }.toMap()

        // Pages (non-task). As in the scanner, a blank page made here that was never sent stays out,
        // unless its day would be left with no page at all.
        val strokeDaoForBlank = db.strokeDao()
        val allPagesById = db.pageDao().getAllPages().associateBy { it.id }
        val attachmentPageIds = db.attachmentDao().getAllAttachments().mapTo(HashSet()) { it.pageId }
        val localOnlyBlankCache = HashMap<String, Boolean>()
        fun isLocalOnlyBlank(pageId: String): Boolean = localOnlyBlankCache.getOrPut(pageId) {
            val page = allPagesById[pageId]
            page != null &&
                !metaMap.containsKey(DeviceSyncEntityType.PAGE to pageId) &&
                page.notebookId == null &&
                page.parentFolderId == null &&
                page.linkedEventId == null &&
                com.boox.day.data.model.PageBackgrounds.isPlain(page.background, page.backgroundType) &&
                pageId !in attachmentPageIds &&
                !strokeDaoForBlank.pageHasAnyContent(pageId)
        }
        val allDayPagesForSnapshot = db.dayPageDao().getAllDayPages()
        // A day that is only this tablet's untouched blank page was never sent: not in a snapshot either.
        val unsentBlankDays = allDayPagesForSnapshot.filter { dp ->
            dp.pageIds.size == 1 && isLocalOnlyBlank(dp.pageIds[0]) &&
                !metaMap.containsKey(DeviceSyncEntityType.DAY_PAGE to dp.date)
        }.mapTo(HashSet()) { it.date }
        val sharedIdsByDate = allDayPagesForSnapshot.filter { it.date !in unsentBlankDays }.associate { dp ->
            dp.date to DayPageSyncView.sharedPageIds(dp.pageIds, ::isLocalOnlyBlank)
        }
        val keptBlankIds = sharedIdsByDate.values.flatMapTo(HashSet()) { it }
        for (p in allPagesById.values) {
            if (p.id in taskPageIds) continue
            if (isLocalOnlyBlank(p.id) && p.id !in keptBlankIds) continue
            val bgBlob = findBlobForBackground(p.background, bgDir)
            val linkedRef = PortableEventRef.export(
                linkedEventId = p.linkedEventId,
                localEventIds = strictlyLocalEventIds,
                calendarEventsById = calendarEventsById,
                accountsById = accountsById
            )
            addOp(
                DeviceSyncOpType.PAGE_UPSERT, DeviceSyncEntityType.PAGE, p.id,
                json.encodeToJsonElement(
                    PagePayload(
                        id = p.id,
                        notebookId = p.notebookId,
                        parentFolderId = p.parentFolderId,
                        background = bgBlob?.let { "blob:${it.first}" } ?: p.background,
                        backgroundType = p.backgroundType,
                        backgroundBlobSha256 = bgBlob?.first,
                        backgroundRelativePath = bgBlob?.second,
                        linkedEventRef = linkedRef,
                        authorCanvasWidth = p.authorCanvasWidth ?: geometry.canvasWidthPx,
                        authorCanvasHeight = p.authorCanvasHeight ?: geometry.canvasHeightPx,
                        authorDpi = p.authorDpi ?: geometry.physicalDpi,
                        createdAt = p.createdAt.time
                    )
                )
            )
        }

        // DayPages
        val strokeDao = db.strokeDao()
        for (dp in allDayPagesForSnapshot) {
            val sharedIds = sharedIdsByDate[dp.date] ?: continue
            val isEmptySingle = sharedIds.size == 1 && !strokeDao.pageHasAnyContent(sharedIds[0])
            addOp(
                DeviceSyncOpType.DAY_PAGE_UPSERT, DeviceSyncEntityType.DAY_PAGE, dp.date,
                json.encodeToJsonElement(
                    DayPagePayload(
                        date = dp.date,
                        pageIds = sharedIds,
                        entries = sharedIds.map { pid -> DayPageEntryWire(pid, hlcOf(DeviceSyncEntityType.PAGE, pid)) },
                        isAutoCreatedEmpty = isEmptySingle,
                        createdAt = dp.createdAt.time
                    )
                )
            )
        }

        // Recurring templates & exceptions
        for (tpl in db.recurringTaskTemplateDao().getAll()) {
            addOp(
                DeviceSyncOpType.RECURRING_TEMPLATE_UPSERT, DeviceSyncEntityType.RECURRING_TEMPLATE, tpl.id,
                json.encodeToJsonElement(
                    RecurringTemplatePayload(
                        id = tpl.id, title = tpl.title, defaultPriority = tpl.defaultPriority,
                        defaultEstimatedMinutes = tpl.defaultEstimatedMinutes, recurrenceType = tpl.recurrenceType,
                        daysOfWeek = tpl.daysOfWeek, dayOfMonth = tpl.dayOfMonth, intervalDays = tpl.intervalDays,
                        anchorDate = tpl.anchorDate, endDate = tpl.endDate, isActive = tpl.isActive,
                        isHabit = tpl.isHabit, createdAt = tpl.createdAt
                    )
                )
            )
        }
        for (exc in db.recurringTaskExceptionDao().getAll()) {
            val key = "${exc.templateId}:${exc.occurrenceDate}"
            addOp(
                DeviceSyncOpType.RECURRING_EXCEPTION_UPSERT, DeviceSyncEntityType.RECURRING_EXCEPTION, key,
                json.encodeToJsonElement(
                    RecurringExceptionPayload(exc.id, exc.templateId, exc.occurrenceDate, exc.exceptionType, exc.createdAt)
                )
            )
        }

        // Local calendars & strictly local events
        for (cal in allLocalCalendars) {
            val logicalId = if (cal.isDefault) SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID else cal.id
            addOp(
                DeviceSyncOpType.LOCAL_CALENDAR_UPSERT, DeviceSyncEntityType.LOCAL_CALENDAR, logicalId,
                json.encodeToJsonElement(
                    LocalCalendarPayload(logicalId, cal.name, cal.colorHex, cal.sortOrder, cal.isDefault, cal.createdAt)
                )
            )
        }
        for (evt in strictlyLocalEvents) {
            val calId = if (evt.localCalendarId == null || evt.localCalendarId == defaultLocalCalId) {
                SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID
            } else evt.localCalendarId
            addOp(
                DeviceSyncOpType.LOCAL_EVENT_UPSERT, DeviceSyncEntityType.LOCAL_EVENT, evt.id,
                json.encodeToJsonElement(
                    LocalEventPayload(
                        id = evt.id, title = evt.title, dayId = evt.dayId, endDayId = evt.endDayId.ifEmpty { evt.dayId },
                        startTime = evt.startTime, endTime = evt.endTime, isAllDay = evt.isAllDay,
                        location = evt.location, description = evt.description, colorHex = evt.colorHex,
                        attendees = evt.attendees, localCalendarId = calId,
                        linkedMemoPageId = evt.linkedMemoPageId, createdAt = evt.createdAt
                    )
                )
            )
        }

        // Tasks (only non-empty synced slots)
        for (task in allTasks) {
            val syncId = task.syncTaskId ?: continue
            addOp(
                DeviceSyncOpType.TASK_UPSERT, DeviceSyncEntityType.TASK, syncId,
                json.encodeToJsonElement(
                    TaskPayload(
                        syncTaskId = syncId,
                        dayDate = task.dayDate,
                        preferredPageIndex = task.taskPageIndex,
                        preferredRowIndex = task.rowIndex,
                        isCompleted = task.isCompleted,
                        priority = task.priority,
                        typedText = task.typedText,
                        recognizedText = task.recognizedText,
                        convertedText = task.convertedText,
                        parentSyncTaskId = task.parentTaskId?.let { taskIdToSyncId[it] },
                        dueDay = task.dueDay,
                        reminderMinuteOfDay = task.reminderMinuteOfDay,
                        estimatedMinutes = task.estimatedMinutes,
                        migrationCount = task.migrationCount,
                        originalDate = task.originalDate,
                        lastMigratedAt = task.lastMigratedAt,
                        templateId = task.templateId,
                        externalSyncLink = taskLinksByTaskId[task.id]?.toWire(),
                        createdAt = task.createdAt.time
                    )
                )
            )
        }

        // Strokes
        for (stroke in strokeDao.getAllStrokes()) {
            if (stroke.isUndecodable || stroke.points.isEmpty()) continue
            val sb1 = Base64.encodeToString(encodeStrokePoints(stroke.points, computeStrokeMask(stroke.points)), Base64.NO_WRAP)
            if (stroke.pageId in taskPageIds) {
                // Task ink is not taken from this tablet's fitted copies: see the originals below
                continue
            } else {
                addOp(
                    DeviceSyncOpType.STROKE_ADD, DeviceSyncEntityType.STROKE, stroke.id,
                    json.encodeToJsonElement(
                        StrokePayload(
                            id = stroke.id, pageId = stroke.pageId, pageKind = "MEMO",
                            pen = stroke.pen.name, color = stroke.color, size = stroke.size,
                            maxPressure = stroke.maxPressure, top = stroke.top, bottom = stroke.bottom,
                            left = stroke.left, right = stroke.right, sb1Base64 = sb1,
                            createdAt = stroke.createdAt.time
                        )
                    )
                )
            }
        }

        // Task ink, as it was written (tasks/TaskInkStore): a tablet that joins from this snapshot
        // gets each writer's original, whichever tablet made the snapshot and whether or not that
        // tablet has ever placed the ink in a row
        // Also an original still waiting for its task (the task is in a file this tablet has not
        // read): this snapshot stands for the file the stroke came in, so it has to carry it on
        for (origin in db.taskInkOriginDao().getAllOrigins()) {
            addOp(
                DeviceSyncOpType.STROKE_ADD, DeviceSyncEntityType.STROKE, origin.strokeId,
                json.encodeToJsonElement(origin.toStrokePayload())
            )
        }

        // Text annotations
        for (ta in runBlocking { db.textAnnotationDao().getAllAnnotations() }) {
            addOp(
                DeviceSyncOpType.TEXT_UPSERT, DeviceSyncEntityType.TEXT_ANNOTATION, ta.id,
                json.encodeToJsonElement(
                    TextAnnotationPayload(
                        id = ta.id, pageId = ta.pageId, content = ta.content, x = ta.x, y = ta.y,
                        width = ta.width, height = ta.height, fontSize = ta.fontSize, fontFamily = ta.fontFamily,
                        fontWeight = ta.fontWeight, fontStyle = ta.fontStyle, textColor = ta.textColor,
                        backgroundColor = ta.backgroundColor, textAlign = ta.textAlign, padding = ta.padding,
                        spans = ta.spans, sourceFormat = ta.sourceFormat, sourceType = ta.sourceType,
                        sourceStrokeIds = ta.sourceStrokeIds, recognitionLanguage = ta.recognitionLanguage,
                        recognitionConfidence = ta.recognitionConfidence, createdAt = ta.createdAt.time
                    )
                )
            )
        }

        // Images & Attachments
        for (img in db.ImageDao().getAllImages()) {
            val owned = BackupArchive.resolveOwnedImageFile(context, img.uri)
            val relPath = owned?.let { BackupArchive.relativeOwnedImagePath(context, it) }
            val sha = if (owned != null && owned.isFile && relPath != null) DeviceSyncScanner.sha256File(owned) else null
            val ext = relPath?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
            addOp(
                DeviceSyncOpType.IMAGE_UPSERT, DeviceSyncEntityType.IMAGE, img.id,
                json.encodeToJsonElement(
                    ImagePayload(
                        id = img.id, pageId = img.pageId, x = img.x, y = img.y, width = img.width, height = img.height,
                        blobSha256 = sha, mimeType = DeviceSyncScanner.mimeTypeForExt(ext),
                        originalExt = ext, relativeSubpath = relPath,
                        externalUri = if (sha == null) img.uri else null, createdAt = img.createdAt.time
                    )
                )
            )
        }
        for (att in db.attachmentDao().getAllAttachments()) {
            addOp(
                DeviceSyncOpType.ATTACHMENT_UPSERT, DeviceSyncEntityType.ATTACHMENT, att.id,
                json.encodeToJsonElement(
                    AttachmentPayload(
                        id = att.id, pageId = att.pageId, x = att.x, y = att.y, width = att.width, height = att.height,
                        displayName = att.displayName, fileType = att.fileType,
                        sourceFilePath = att.filePath, createdAt = att.createdAt.time
                    )
                )
            )
        }

        // Portable settings
        val kvDao = db.kvDao()
        kvDao.get(APP_SETTINGS_KEY)?.let { row ->
            runCatching { json.decodeFromString(AppSettings.serializer(), row.value) }.getOrNull()?.let { settings ->
                addOp(
                    DeviceSyncOpType.SETTINGS_PATCH, DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_APP_SETTINGS,
                    json.encodeToJsonElement(
                        SettingsPatchPayload(PortableSettingsCodec.KEY_APP_SETTINGS, PortableSettingsCodec.toFieldMap(settings))
                    )
                )
            }
        }
        kvDao.get(PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS)?.let { row ->
            addOp(
                DeviceSyncOpType.SETTINGS_PATCH, DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS,
                json.encodeToJsonElement(
                    SettingsPatchPayload(PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS, rawValueJson = row.value)
                )
            )
        }

        // Optional MEMO / TASK OCR reuse (never BOOX_NOTE)
        val ocrTextsById = db.unifiedOcrDao().getAllTexts().associateBy { it.id }
        for (ocrPage in db.unifiedOcrDao().getAllPages()) {
            if (ocrPage.sourceType != "MEMO" && ocrPage.sourceType != "TASK") continue
            if (ocrPage.status != UnifiedOcrStatus.SUCCESS.name) continue
            val textRow = ocrTextsById[ocrPage.id] ?: continue
            addOp(
                DeviceSyncOpType.OCR_UPSERT, DeviceSyncEntityType.OCR, ocrPage.id,
                json.encodeToJsonElement(
                    OcrPagePayload(
                        id = ocrPage.id,
                        sourceType = ocrPage.sourceType,
                        sourceId = ocrPage.sourceId,
                        pageId = ocrPage.pageId,
                        sourceCreatedAt = ocrPage.sourceCreatedAt,
                        sourceModifiedAt = ocrPage.sourceModifiedAt,
                        ocrVersion = ocrPage.ocrVersion,
                        ocrAt = ocrPage.ocrAt,
                        textHash = ocrPage.textHash,
                        text = textRow.text,
                        textNormalized = textRow.textNormalized,
                        synopsis = textRow.synopsis,
                        wordCount = textRow.wordCount,
                        confidence = textRow.confidence,
                        language = textRow.language,
                        updatedAt = textRow.updatedAt
                    )
                )
            )
        }

        // Recent tombstones (90-day retention)
        val tombstones = if (restoreHlc != null) emptyList() else syncDao.getRecentTombstones(tombstoneCutoffMs).map {
            SyncTombstoneWire(it.entityType, it.entityId, it.deletedHlc, it.deletedAt)
        }

        return ops to tombstones
    }

    private fun findBlobForBackground(background: String, bgDir: File): Pair<String, String>? {
        val candidate = runCatching { File(background).canonicalFile }.getOrNull() ?: return null
        val prefix = bgDir.path + File.separator
        if (!candidate.path.startsWith(prefix) || !candidate.isFile || !candidate.canRead()) return null
        val rel = runCatching { candidate.relativeTo(bgDir).path.replace('\\', '/') }.getOrNull() ?: return null
        return DeviceSyncScanner.sha256File(candidate) to rel
    }

    companion object {
        private const val TAG = "CompactionManager"
        const val DEFAULT_MIN_OP_FILES = 150
        const val DEFAULT_MIN_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val DEFAULT_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
        private const val RETRY_AFTER_FAILED_ATTEMPT_MS = 60L * 60L * 1000L

        /** When this process last started a compaction that has not finished well (0 = none). */
        @Volatile private var lastAttemptAt = 0L
    }
}
