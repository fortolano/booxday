package com.boox.day.devicesync

import android.content.Context
import android.util.Base64
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.SCREEN_HEIGHT
import com.boox.day.SCREEN_WIDTH
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Attachment
import com.boox.day.data.model.PageBackgrounds
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.Folder
import com.boox.day.data.db.Image
import com.boox.day.data.db.LocalCalendar
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Notebook
import com.boox.day.data.db.RecurringTaskException
import com.boox.day.data.db.RecurringTaskTemplate
import com.boox.day.data.db.SQLITE_ID_CHUNK_SIZE
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.SyncBlobState
import com.boox.day.data.db.SyncEntityMeta
import com.boox.day.data.db.SyncOutboxOp
import com.boox.day.data.db.SyncTombstone
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.TextAnnotation
import com.boox.day.data.db.computeStrokeMask
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.data.db.isUndecodable
import com.boox.day.data.ensureBackgroundsFolder
import com.boox.day.editor.ui.TASKS_CONTROL_COLUMN_WIDTH
import com.boox.day.editor.utils.tasksTopOffset
import com.boox.day.ocr.model.UnifiedOcrStatus
import com.boox.day.ui.convertDpToPixel
import com.boox.day.sync.BackupArchive
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskPagination
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Local screen/task-layout metrics for the authoring device.
 * Injectable so multi-device simulation tests can run Go 10.3, Note Mini C, Go 6, and Palma 3.
 */
data class LocalDeviceGeometry(
    val canvasWidthPx: Int,
    val canvasHeightPx: Int,
    val physicalDpi: Int = 300,
    val tasksCanvasHeightPx: Float,
    val tasksTopOffsetPx: Float,
    val tasksControlColumnPx: Float,
    /**
     * False when the Tasks rows were never laid out on this device (a fresh install, or a background
     * job before the screen was ever shown) and the numbers above are a guess. With a guess, ink
     * can't be matched to task rows: nothing about handwritten tasks is decided or sent then.
     */
    val tasksMeasured: Boolean = true
) {
    val tasksRowHeightPx: Float
        get() = ((tasksCanvasHeightPx - tasksTopOffsetPx).coerceAtLeast(100f)) / 10f

    val tasksDrawWidthPx: Float
        get() = (canvasWidthPx - tasksControlColumnPx).coerceAtLeast(100f)

    fun rowFrame(rowIndex: Int): TaskRowFrameWire {
        val rowHeight = tasksRowHeightPx
        return TaskRowFrameWire(
            rowIndex = rowIndex,
            rowTopPx = tasksTopOffsetPx + rowIndex * rowHeight,
            rowHeightPx = rowHeight,
            drawLeftPx = tasksControlColumnPx,
            drawWidthPx = tasksDrawWidthPx
        )
    }

    companion object {
        fun fromDevice(context: Context): LocalDeviceGeometry {
            val metrics = context.resources.displayMetrics
            val w = (if (SCREEN_WIDTH > 0) SCREEN_WIDTH else metrics.widthPixels).coerceAtLeast(320)
            val h = (if (SCREEN_HEIGHT > 0) SCREEN_HEIGHT else metrics.heightPixels).coerceAtLeast(320)
            // The rows the stored task ink is laid out for: the ones TasksInkLayout last fitted it to
            // and saved. Only TasksInkLayout moves ink to newly measured rows, a moment after they
            // are laid out; until then the ink is still on the saved ones, and reading it with the
            // new measurement would give a stroke the wrong row and a wrong original. The
            // measurement stands in only while nothing has been saved yet.
            val saved = savedSettings()
            val hasSavedRows = saved.tasksInkCanvasHeight > 100f
            val knownTaskH = if (hasSavedRows) saved.tasksInkCanvasHeight else GlobalAppSettings.tasksCanvasHeight.takeIf { it > 100f }
            val measuredTaskH = knownTaskH ?: (h * 0.62f)
            val measuredTop = (if (hasSavedRows) saved.tasksInkTopOffset.takeIf { it > 0f } else null)
                ?: GlobalAppSettings.tasksTopOffsetPx.takeIf { it > 0f }
                ?: tasksTopOffset()
            val controlCol = runCatching { convertDpToPixel(TASKS_CONTROL_COLUMN_WIDTH, context) }
                .getOrElse { w * 0.2f }
            return LocalDeviceGeometry(
                canvasWidthPx = w,
                canvasHeightPx = h,
                // The panel's own ppi, never metrics.densityDpi: that is the app's layout density
                // (385 on 10.3-inch screens), which is not what a page is measured in
                physicalDpi = com.boox.day.compat.DevicePanel.of(w, h).ppi,
                tasksCanvasHeightPx = measuredTaskH,
                tasksTopOffsetPx = measuredTop,
                tasksControlColumnPx = controlCol,
                tasksMeasured = knownTaskH != null
            )
        }

        /**
         * The saved settings: the ones the screen loaded, or, in a process that never showed the
         * screen (a background sync with BooxDay closed), read from the open database. So a
         * background run knows this tablet's rows and places arriving task ink at once.
         */
        private fun savedSettings(): AppSettings {
            if (GlobalAppSettings.loaded) return GlobalAppSettings.current
            val stored = runCatching {
                AppDatabase.openOrNull()?.kvDao()?.get(APP_SETTINGS_KEY)?.value
                    ?.let { savedSettingsJson.decodeFromString(AppSettings.serializer(), it) }
            }.getOrNull()
            return stored ?: GlobalAppSettings.current
        }

        private val savedSettingsJson = Json { ignoreUnknownKeys = true }
    }
}

/**
 * Scans Tier 1 Room tables for content-hash deltas against `sync_entity_meta` and unstamped
 * `sync_tombstone` rows, emitting compact HLC-stamped operations into `sync_outbox_op` (§5.5).
 *
 * Guarantees:
 * - Zero echo loops: content hashes exclude device-local churn (`scroll`, `openPageId`, `updatedAt`).
 * - Never re-uploads unmodified remote strokes (`originDeviceId != localDeviceId`).
 * - Strictly excludes externally synced `local_events` (`providerId != "LOCAL" || syncEnabled || providerEventId != null || googleEventId != null`).
 * - Skips days temporarily reflowed in full-screen Tasks (`TaskPagination.isReflowed(day)`).
 */
class DeviceSyncScanner(
    private val context: Context,
    private val db: AppDatabase,
    private val deviceId: String,
    private val hlc: HybridLogicalClock,
    private val geometryProvider: () -> LocalDeviceGeometry = { LocalDeviceGeometry.fromDevice(context) },
    private val isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) },
    private val includeOcrReuse: Boolean = true,
    private val clock: () -> Long = System::currentTimeMillis,
    /** See [DeviceIdentityStore.preSyncBaselinePending]; the default is "decide from the database". */
    private val preSyncBaselinePending: () -> Boolean? = { null },
    private val onPreSyncBaselineDone: () -> Unit = {}
) {
    data class ScanResult(
        val enqueuedOps: Int,
        val stampedTombstones: Int
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun scan(dirtyTables: Set<String>? = null): ScanResult {
        // The first look at content from before sync is always a full scan.
        val baseline = preSyncBaselinePending() ?: (db.deviceSyncDao().countMeta() == 0)
        val scope = if (baseline) null else dirtyTables
        val result = scanInTransaction(scope, baseline, prepareMediaDigests(scope))
        if (baseline) onPreSyncBaselineDone()
        return result
    }

    private fun scanInTransaction(
        dirtyTables: Set<String>?, preSyncBaseline: Boolean, fileDigests: MediaDigests
    ): ScanResult = db.runInTransaction<ScanResult> {
        val syncDao = db.deviceSyncDao()
        val now = clock()
        val geometry = geometryProvider()
        // Stroke meta is left out: one row per stroke, tens of thousands on a long-used tablet, and this
        // runs seconds after the pen rests. New strokes are found in SQL (getUntrackedStrokeIds).
        val existingMeta = syncDao.getAllMetaExcept(DeviceSyncEntityType.STROKE)
            .associateBy { it.entityType to it.entityId }.toMutableMap()
        var enqueued = 0
        var stampedDeletes = 0

        // The first scan after turning sync on, after a full re-sync, or after "merge with synced data"
        // following a restore ([preSyncBaseline]). What it finds for the first time was not edited
        // just now, so it must not be stamped "now": an old backup would beat everything newer in the
        // cloud, and a tablet joining with default settings would overwrite the settings of the
        // tablets already in sync. It gets a stamp that is below every real edit (see [preSyncStamp]).
        // An item sync already knows (it has meta) was really edited and gets a real stamp.
        val preSync = preSyncStamp(now)
        fun stamp(knownToSync: Boolean): String =
            if (preSyncBaseline && !knownToSync) preSync else hlc.tick().format()

        val dirtyLower = dirtyTables?.mapTo(HashSet()) { it.lowercase() }
        fun isDirty(vararg tables: String): Boolean =
            dirtyLower == null || tables.any { it.lowercase() in dirtyLower }

        val scanFolders = isDirty("Folder")
        val scanNotebooks = isDirty("Notebook")
        val scanPagesAndDays = dirtyLower == null || dirtyLower.any { it in PAGE_TABLES }
        val scanRecurring = isDirty("recurring_task_template", "recurring_task_exception")
        val scanTasks = isDirty("task", "Stroke", "task_ink_origin")
        val scanStrokes = isDirty("Stroke", "task", "task_ink_origin")
        val scanTexts = isDirty("text_annotations")
        val scanImages = isDirty("Image")
        val scanAttachments = isDirty("Attachment")
        val scanLocalCalendars = isDirty("local_calendars")
        val scanLocalEvents = isDirty("local_events", "local_calendars")
        val scanSettings = isDirty("Kv")
        val scanOcr = includeOcrReuse && isDirty("unified_ocr_page", "unified_ocr_text")

        fun emitOp(
            entityType: String,
            entityId: String,
            opType: String,
            payloadJson: String,
            contentHash: String,
            blobSha256: String? = null,
            fieldHlcsJson: String? = null,
            extraMetaJson: String? = null
        ): String {
            val ts = stamp(knownToSync = existingMeta.containsKey(entityType to entityId))
            syncDao.deleteUnbatchedOutboxForEntity(entityType, entityId)
            syncDao.insertOutboxOp(
                SyncOutboxOp(
                    opId = UUID.randomUUID().toString(),
                    opType = opType,
                    entityType = entityType,
                    entityId = entityId,
                    hlc = ts,
                    payloadJson = payloadJson,
                    blobSha256 = blobSha256,
                    createdAt = now
                )
            )
            val updatedMeta = SyncEntityMeta(
                entityType = entityType,
                entityId = entityId,
                lastHlc = ts,
                fieldHlcsJson = fieldHlcsJson,
                contentHash = contentHash,
                originDeviceId = deviceId,
                extraMetaJson = extraMetaJson
            )
            syncDao.upsertMeta(updatedMeta)
            existingMeta[entityType to entityId] = updatedMeta
            // Clear any older tombstone if entity was recreated locally
            syncDao.deleteTombstone(entityType, entityId)
            enqueued++
            return ts
        }

        // 0. Stamp and enqueue pending delete tombstones captured by SQLite AFTER DELETE triggers
        val unstamped = syncDao.getUnstampedTombstones()
        for (tombstone in unstamped) {
            val deleteOpType = DeviceSyncOpType.deleteOpFor(tombstone.entityType) ?: continue
            // Never broadcast deletes for untouched blank pages/days that were never synced
            val wasPreviouslySynced = existingMeta.containsKey(tombstone.entityType to tombstone.entityId)
            if (!wasPreviouslySynced &&
                (tombstone.entityType == DeviceSyncEntityType.PAGE || tombstone.entityType == DeviceSyncEntityType.DAY_PAGE)
            ) {
                syncDao.deleteTombstone(tombstone.entityType, tombstone.entityId)
                continue
            }
            val ts = hlc.tick().format()
            syncDao.upsertTombstone(tombstone.copy(deletedHlc = ts, deletedAt = now))
            syncDao.deleteUnbatchedOutboxForEntity(tombstone.entityType, tombstone.entityId)
            syncDao.insertOutboxOp(
                SyncOutboxOp(
                    opId = UUID.randomUUID().toString(),
                    opType = deleteOpType,
                    entityType = tombstone.entityType,
                    entityId = tombstone.entityId,
                    hlc = ts,
                    payloadJson = "{}",
                    createdAt = now
                )
            )
            syncDao.deleteMeta(tombstone.entityType, tombstone.entityId)
            existingMeta.remove(tombstone.entityType to tombstone.entityId)
            stampedDeletes++
            enqueued++
        }

        // Lookup tables loaded lazily only when needed by active dirty sections
        val allLocalCalendars = if (scanLocalCalendars || scanLocalEvents) {
            runBlocking { db.localCalendarDao().getAll() }
        } else emptyList()
        val defaultLocalCalId = allLocalCalendars.firstOrNull { it.isDefault }?.id
        val allLocalEvents = if (scanLocalEvents) {
            runBlocking { db.localEventDao().getAllEvents() }
        } else emptyList()
        val strictlyLocalEvents = allLocalEvents.filter(::isStrictlyLocalEvent)
        val links = BatchEventLinks(db, if (scanLocalEvents) strictlyLocalEvents.mapTo(HashSet()) { it.id } else null)

        // 1. Folders
        if (scanFolders) {
            for (folder in db.folderDao().getAllFolders()) {
                val payload = FolderPayload(
                    id = folder.id,
                    title = folder.title,
                    parentFolderId = folder.parentFolderId,
                    createdAt = folder.createdAt.time
                )
                val payloadJson = json.encodeToString(payload)
                val hash = sha256Hex(payloadJson)
                if (existingMeta[DeviceSyncEntityType.FOLDER to folder.id]?.contentHash != hash) {
                    emitOp(DeviceSyncEntityType.FOLDER, folder.id, DeviceSyncOpType.FOLDER_UPSERT, payloadJson, hash)
                }
            }
        }

        // 2. Notebooks
        val allNotebooks = if (scanNotebooks || scanPagesAndDays) db.notebookDao().getAllNotebooks() else emptyList()
        if (scanNotebooks) {
            for (notebook in allNotebooks) {
                val bgBlob = resolveBackgroundBlob(notebook.defaultBackground, syncDao, now, fileDigests)
                val payload = NotebookPayload(
                    id = notebook.id,
                    title = notebook.title,
                    pageIds = notebook.pageIds,
                    parentFolderId = notebook.parentFolderId,
                    defaultBackground = bgBlob?.let { "blob:${it.first}" } ?: notebook.defaultBackground,
                    defaultBackgroundType = notebook.defaultBackgroundType,
                    defaultBackgroundBlobSha256 = bgBlob?.first,
                    defaultBackgroundRelativePath = bgBlob?.second,
                    createdAt = notebook.createdAt.time
                )
                val payloadJson = json.encodeToString(payload)
                val hash = sha256Hex(payloadJson)
                if (existingMeta[DeviceSyncEntityType.NOTEBOOK to notebook.id]?.contentHash != hash) {
                    emitOp(
                        DeviceSyncEntityType.NOTEBOOK, notebook.id, DeviceSyncOpType.NOTEBOOK_UPSERT,
                        payloadJson, hash, blobSha256 = bgBlob?.first
                    )
                }
            }
        }

        // 3. Task pages lookup (needed to separate Memo pages/strokes from Task pages/strokes)
        val needTasksLookup = scanPagesAndDays || scanTasks || scanStrokes
        // Task ink is sent as it was written (tasks/TaskInkStore). Ink written here since the last
        // look gets its original first, before the tasks are read: a row with new ink gets its task
        // id there. That step needs this tablet's real rows; everything after it does not, so a
        // tablet whose Tasks rows were never laid out still sends and counts the ink it holds.
        val inkOrigins = db.taskInkOriginDao()
        if (needTasksLookup) {
            val rows = geometry.taskRowsOrNull()
            if (rows == null) inkOrigins.deleteWithoutTask()
            else TaskInkStore.adoptNewInk(db, rows, deviceId, isDayReflowed)
        }
        val allTasks = if (needTasksLookup) db.taskDao().getAllTasks() else emptyList()
        val taskPageIds = allTasks.mapTo(HashSet()) { it.pageId }
        val tasksByPageId = allTasks.groupBy { it.pageId }
        // A task has ink when it has originals. Ink in its row that has none counts too (a copy
        // kept from a build before originals, a stroke that could not be stored): a task must
        // never look empty, and be deleted on every tablet, while handwriting sits in its row.
        val tasksWithInk = HashSet<String>()
        if (scanTasks) {
            tasksWithInk += inkOrigins.getTasksWithInk()
            geometry.taskRowsOrNull()?.let { rows ->
                val loose = inkOrigins.getTaskStrokeIdsWithoutOrigin()
                for (stroke in loose.chunked(500).flatMap { db.strokeDao().getByIds(it) }) {
                    val row = rows.rowOf(stroke)
                    tasksByPageId[stroke.pageId]?.firstOrNull { it.rowIndex == row }?.syncTaskId?.let { tasksWithInk += it }
                }
            }
        }
        val taskLinksByTaskId = if (scanTasks) db.taskSyncDao().getAllLinks().associateBy { it.taskId } else emptyMap()

        val strokeDao = db.strokeDao()
        val allAttachments = if (scanPagesAndDays || scanAttachments) db.attachmentDao().getAllAttachments() else emptyList()

        // 4 & 5. Pages + DayPages (NEVER sync untouched blank auto-created single-page days or orphan blank pages!)
        if (scanPagesAndDays) {
            val attachmentPageIds = allAttachments.mapTo(HashSet()) { it.pageId }
            val allPages = db.pageDao().getAllPages()
            val allDayPages = db.dayPageDao().getAllDayPages()
            val dayPageIds = allDayPages.flatMapTo(HashSet()) { it.pageIds }
            val notebookPageIds = allNotebooks.flatMapTo(HashSet()) { it.pageIds }

            // Only a day's pages and orphan memos need the local-blank test. Keep the answer
            // inside this transaction: the first stroke on a blank page must count on the next scan.
            val candidates = allPages.asSequence().filter { page ->
                (page.id in dayPageIds || (page.id !in taskPageIds && page.id !in notebookPageIds)) &&
                    !existingMeta.containsKey(DeviceSyncEntityType.PAGE to page.id) &&
                    page.notebookId == null &&
                    page.parentFolderId == null &&
                    page.linkedEventId == null &&
                    PageBackgrounds.isPlain(page.background, page.backgroundType) &&
                    page.id !in attachmentPageIds
            }.map { it.id }
            val contentByPage = HashMap<String, Boolean>()
            for (chunk in candidates.chunked(SQLITE_ID_CHUNK_SIZE)) {
                val populated = strokeDao.getPagesWithContentChunk(chunk).toHashSet()
                for (id in chunk) contentByPage[id] = id in populated
            }
            // No entry means the page was not a candidate. Never treat that as blank.
            fun isLocalOnlyBlank(pageId: String): Boolean = contentByPage[pageId] == false

            val skippedBlankPageIds = HashSet<String>()
            val skippedBlankDayDates = HashSet<String>()
            val sharedIdsByDate = HashMap<String, List<String>>()
            for (dp in allDayPages) {
                if (dp.pageIds.size == 1 &&
                    !existingMeta.containsKey(DeviceSyncEntityType.DAY_PAGE to dp.date) &&
                    isLocalOnlyBlank(dp.pageIds[0])
                ) {
                    skippedBlankDayDates += dp.date
                    skippedBlankPageIds += dp.pageIds[0]
                    continue
                }
                val shared = DayPageSyncView.sharedPageIds(dp.pageIds, ::isLocalOnlyBlank)
                sharedIdsByDate[dp.date] = shared
                for (pid in dp.pageIds) if (pid !in shared) skippedBlankPageIds += pid
            }

            // 4. Pages (skip internal task stroke container pages and untouched blank day/orphan pages)
            for (page in allPages) {
                if (page.id in taskPageIds) continue
                if (page.id in skippedBlankPageIds) continue
                // A row made only because a remote day or stroke named the page: its real PAGE op
                // belongs to the tablet that made it, and sending ours would stamp this screen's size on it.
                if (existingMeta[DeviceSyncEntityType.PAGE to page.id]?.contentHash == DayPageSyncView.BARE_PAGE_HASH) continue
                if (page.id !in dayPageIds && page.id !in notebookPageIds && isLocalOnlyBlank(page.id)) continue
                val authorW = page.authorCanvasWidth ?: geometry.canvasWidthPx
                val authorH = page.authorCanvasHeight ?: geometry.canvasHeightPx
                val authorDpi = page.authorDpi ?: geometry.physicalDpi
                if (page.authorCanvasWidth == null || page.authorCanvasHeight == null || page.authorDpi == null) {
                    db.pageDao().updateAuthorDimensions(page.id, authorW, authorH, authorDpi)
                }
                val bgBlob = resolveBackgroundBlob(page.background, syncDao, now, fileDigests)
                val linkedRef = links.export(page.linkedEventId)
                val payload = PagePayload(
                    id = page.id,
                    notebookId = page.notebookId,
                    parentFolderId = page.parentFolderId,
                    background = bgBlob?.let { "blob:${it.first}" } ?: page.background,
                    backgroundType = page.backgroundType,
                    backgroundBlobSha256 = bgBlob?.first,
                    backgroundRelativePath = bgBlob?.second,
                    linkedEventRef = linkedRef,
                    authorCanvasWidth = authorW,
                    authorCanvasHeight = authorH,
                    authorDpi = authorDpi,
                    createdAt = page.createdAt.time
                )
                val payloadJson = json.encodeToString(payload)
                val hash = sha256Hex(payloadJson)
                if (existingMeta[DeviceSyncEntityType.PAGE to page.id]?.contentHash != hash) {
                    emitOp(
                        DeviceSyncEntityType.PAGE, page.id, DeviceSyncOpType.PAGE_UPSERT,
                        payloadJson, hash, blobSha256 = bgBlob?.first
                    )
                }
            }

            // 5. DayPages
            for (dayPage in allDayPages) {
                if (dayPage.date in skippedBlankDayDates) continue
                val prevMeta = existingMeta[DeviceSyncEntityType.DAY_PAGE to dayPage.date]
                val sharedIds = sharedIdsByDate[dayPage.date] ?: dayPage.pageIds
                // Emptiness is intentionally absent from the shared day hash. Check it only
                // when sending a changed day, after the untouched-blank filtering above.
                val hash = DayPageSyncView.hash(dayPage.date, sharedIds)
                if (prevMeta?.contentHash == hash) continue
                val isEmptySingle = sharedIds.singleOrNull()?.let { id ->
                    !(contentByPage[id] ?: strokeDao.pageHasAnyContent(id))
                } ?: false
                val payload = DayPagePayload(
                    date = dayPage.date,
                    pageIds = sharedIds,
                    entries = sharedIds.map { pid ->
                        val pageHlc = existingMeta[DeviceSyncEntityType.PAGE to pid]?.lastHlc?.takeIf { it.isNotEmpty() }
                            ?: prevMeta?.lastHlc
                            ?: hlc.current().format()
                        DayPageEntryWire(pid, pageHlc)
                    },
                    isAutoCreatedEmpty = isEmptySingle,
                    createdAt = dayPage.createdAt.time
                )
                emitOp(
                    DeviceSyncEntityType.DAY_PAGE, dayPage.date, DeviceSyncOpType.DAY_PAGE_UPSERT,
                    json.encodeToString(payload), hash
                )
            }
        }

        // 6. Recurring templates & exceptions
        if (scanRecurring) {
            for (tpl in db.recurringTaskTemplateDao().getAll()) {
            val payload = RecurringTemplatePayload(
                id = tpl.id,
                title = tpl.title,
                defaultPriority = tpl.defaultPriority,
                defaultEstimatedMinutes = tpl.defaultEstimatedMinutes,
                recurrenceType = tpl.recurrenceType,
                daysOfWeek = tpl.daysOfWeek,
                dayOfMonth = tpl.dayOfMonth,
                intervalDays = tpl.intervalDays,
                anchorDate = tpl.anchorDate,
                endDate = tpl.endDate,
                isActive = tpl.isActive,
                isHabit = tpl.isHabit,
                createdAt = tpl.createdAt
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.RECURRING_TEMPLATE to tpl.id]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.RECURRING_TEMPLATE, tpl.id,
                    DeviceSyncOpType.RECURRING_TEMPLATE_UPSERT, payloadJson, hash
                )
            }
        }

        for (exc in db.recurringTaskExceptionDao().getAll()) {
            val logicalKey = "${exc.templateId}:${exc.occurrenceDate}"
            val payload = RecurringExceptionPayload(
                id = exc.id,
                templateId = exc.templateId,
                occurrenceDate = exc.occurrenceDate,
                exceptionType = exc.exceptionType,
                createdAt = exc.createdAt
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.RECURRING_EXCEPTION to logicalKey]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.RECURRING_EXCEPTION, logicalKey,
                    DeviceSyncOpType.RECURRING_EXCEPTION_UPSERT, payloadJson, hash
                )
            }
        }

        } // end scanRecurring

        // 7. Tasks (skip reflowed full-screen days; assign stable syncTaskId lazily to non-empty slots)
        val taskIdToSyncTaskId = HashMap<String, String>()
        if (scanTasks) {
            val activeTasks = mutableListOf<Pair<Task, String>>()

            for (task in allTasks) {
            if (isDayReflowed(task.dayDate)) continue
            val rowHasInk = task.syncTaskId != null && task.syncTaskId in tasksWithInk
            val hasContent = taskHasSyncableContent(task) || rowHasInk
            if (!hasContent && task.syncTaskId == null) continue
            if (!hasContent && task.syncTaskId != null) {
                // "The row looks empty" deletes the task on every tablet, so it has to be certain:
                // - the rows must be measured (a guessed layout matches no ink to any row), and
                // - the task must be one this tablet last wrote. A task that came from another tablet
                //   looks empty here until its ink arrives (the ink can be in a later file), and
                //   deleting it then would wipe it on the tablet it was written on.
                val taskMeta = existingMeta[DeviceSyncEntityType.TASK to task.syncTaskId]
                if (!geometry.tasksMeasured || taskMeta == null || taskMeta.originDeviceId != deviceId) continue
                // Slot became empty without clearTaskMetadata (e.g. erased): emit TASK_DELETE and detach
                val syncId = task.syncTaskId
                db.taskDao().setSyncTaskId(task.id, null)
                val ts = hlc.tick().format()
                syncDao.upsertTombstone(SyncTombstone(DeviceSyncEntityType.TASK, syncId, ts, now))
                syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.TASK, syncId)
                syncDao.insertOutboxOp(
                    SyncOutboxOp(
                        opId = UUID.randomUUID().toString(),
                        opType = DeviceSyncOpType.TASK_DELETE,
                        entityType = DeviceSyncEntityType.TASK,
                        entityId = syncId,
                        hlc = ts,
                        payloadJson = "{}",
                        createdAt = now
                    )
                )
                syncDao.deleteMeta(DeviceSyncEntityType.TASK, syncId)
                existingMeta.remove(DeviceSyncEntityType.TASK to syncId)
                enqueued++
                continue
            }

            val syncId = task.syncTaskId ?: run {
                val assigned = if (task.templateId != null) {
                    "rec:${task.templateId}:${task.dayDate}"
                } else {
                    UUID.randomUUID().toString()
                }
                db.taskDao().setSyncTaskId(task.id, assigned)
                assigned
            }
            taskIdToSyncTaskId[task.id] = syncId
            activeTasks += task to syncId
        }

        for ((task, syncId) in activeTasks) {
            val parentSyncId = task.parentTaskId?.let { taskIdToSyncTaskId[it] ?: db.taskDao().getById(it)?.syncTaskId }
            val link = taskLinksByTaskId[task.id]?.toWire()
            val payload = TaskPayload(
                syncTaskId = syncId,
                dayDate = task.dayDate,
                preferredPageIndex = task.taskPageIndex,
                preferredRowIndex = task.rowIndex,
                isCompleted = task.isCompleted,
                priority = task.priority,
                typedText = task.typedText,
                recognizedText = task.recognizedText,
                convertedText = task.convertedText,
                parentSyncTaskId = parentSyncId,
                dueDay = task.dueDay,
                reminderMinuteOfDay = task.reminderMinuteOfDay,
                estimatedMinutes = task.estimatedMinutes,
                migrationCount = task.migrationCount,
                originalDate = task.originalDate,
                lastMigratedAt = task.lastMigratedAt,
                templateId = task.templateId,
                externalSyncLink = link,
                createdAt = task.createdAt.time
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            val prevMeta = existingMeta[DeviceSyncEntityType.TASK to syncId]
            if (prevMeta?.contentHash != hash) {
                val prevFieldHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson)
                val ts = stamp(knownToSync = prevMeta != null)
                val updatedFieldHlcs = prevFieldHlcs.toMutableMap()
                val prevPayload = prevMeta?.extraMetaJson?.let {
                    runCatching { json.decodeFromString(TaskPayload.serializer(), it) }.getOrNull()
                }
                for (field in diffTaskFields(prevPayload, payload)) {
                    updatedFieldHlcs[field] = ts
                }
                val fieldHlcsJson = json.encodeToString(updatedFieldHlcs)
                val opType = if (prevPayload != null &&
                    (prevPayload.dayDate != payload.dayDate ||
                        prevPayload.preferredPageIndex != payload.preferredPageIndex ||
                        prevPayload.preferredRowIndex != payload.preferredRowIndex)
                ) {
                    DeviceSyncOpType.TASK_MOVE
                } else {
                    DeviceSyncOpType.TASK_UPSERT
                }
                syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.TASK, syncId)
                syncDao.insertOutboxOp(
                    SyncOutboxOp(
                        opId = UUID.randomUUID().toString(),
                        opType = opType,
                        entityType = DeviceSyncEntityType.TASK,
                        entityId = syncId,
                        hlc = ts,
                        payloadJson = payloadJson,
                        createdAt = now
                    )
                )
                val newMeta = SyncEntityMeta(
                    entityType = DeviceSyncEntityType.TASK,
                    entityId = syncId,
                    lastHlc = ts,
                    fieldHlcsJson = fieldHlcsJson,
                    contentHash = hash,
                    originDeviceId = deviceId,
                    extraMetaJson = payloadJson
                )
                syncDao.upsertMeta(newMeta)
                existingMeta[DeviceSyncEntityType.TASK to syncId] = newMeta
                syncDao.deleteTombstone(DeviceSyncEntityType.TASK, syncId)
                enqueued++
            }
        }
        } // end scanTasks

        // 8. Strokes (immutable OR-Set; NEVER re-upload unmodified remote strokes!)
        // Fast ID-only diff avoids loading & decoding SB1 point blobs for already-synced strokes!
        if (scanStrokes) {
            // Task ink is sent from its originals alone, never from the copies this tablet shows:
            // every original not sent yet (written, moved, copied or restored here, or all of
            // them after sync started over). That needs no fitted copy, so a tablet whose Tasks
            // rows were never laid out sends the ink it holds too. An original whose task is not
            // here, or is on full screen pages for now, waits.
            val taskOfSyncId = allTasks.filter { it.syncTaskId != null }.associateBy { it.syncTaskId }
            for (origin in inkOrigins.getUnsent()) {
                val task = taskOfSyncId[origin.syncTaskId] ?: continue
                if (isDayReflowed(task.dayDate)) continue
                val payloadJson = json.encodeToString(origin.toStrokePayload())
                val sentAt = emitOp(
                    DeviceSyncEntityType.STROKE, origin.strokeId, DeviceSyncOpType.STROKE_ADD,
                    payloadJson, sha256Hex(payloadJson)
                )
                inkOrigins.setHlc(origin.strokeId, sentAt)
            }

            val newStrokeIds = syncDao.getUntrackedStrokeIds()
            for (stroke in strokeDao.getByIds(newStrokeIds)) {
                if (stroke.isUndecodable || stroke.points.isEmpty()) continue

            val isTaskPage = stroke.pageId in taskPageIds
            if (isTaskPage) {
                // Sent above from its original, or not at all
                continue
            } else {
                val sb1Bytes = encodeStrokePoints(stroke.points, computeStrokeMask(stroke.points))
                val payload = StrokePayload(
                    id = stroke.id,
                    pageId = stroke.pageId,
                    pageKind = "MEMO",
                    pen = stroke.pen.name,
                    color = stroke.color,
                    size = stroke.size,
                    maxPressure = stroke.maxPressure,
                    top = stroke.top,
                    bottom = stroke.bottom,
                    left = stroke.left,
                    right = stroke.right,
                    sb1Base64 = Base64.encodeToString(sb1Bytes, Base64.NO_WRAP),
                    createdAt = stroke.createdAt.time
                )
                val payloadJson = json.encodeToString(payload)
                emitOp(
                    DeviceSyncEntityType.STROKE, stroke.id, DeviceSyncOpType.STROKE_ADD,
                    payloadJson, sha256Hex(payloadJson)
                )
            }
        }
        } // end scanStrokes

        // 9. Text annotations
        if (scanTexts) {
        for (ta in runBlocking { db.textAnnotationDao().getAllAnnotations() }) {
            val payload = TextAnnotationPayload(
                id = ta.id,
                pageId = ta.pageId,
                content = ta.content,
                x = ta.x,
                y = ta.y,
                width = ta.width,
                height = ta.height,
                fontSize = ta.fontSize,
                fontFamily = ta.fontFamily,
                fontWeight = ta.fontWeight,
                fontStyle = ta.fontStyle,
                textColor = ta.textColor,
                backgroundColor = ta.backgroundColor,
                textAlign = ta.textAlign,
                padding = ta.padding,
                spans = ta.spans,
                sourceFormat = ta.sourceFormat,
                sourceType = ta.sourceType,
                sourceStrokeIds = ta.sourceStrokeIds,
                recognitionLanguage = ta.recognitionLanguage,
                recognitionConfidence = ta.recognitionConfidence,
                createdAt = ta.createdAt.time
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.TEXT_ANNOTATION to ta.id]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.TEXT_ANNOTATION, ta.id, DeviceSyncOpType.TEXT_UPSERT,
                    payloadJson, hash, extraMetaJson = payload.content
                )
            }
        }
        } // end scanTexts

        // 10. Images (app-owned files tracked in sync_blob_state; external URIs synced as ref only)
        if (scanImages) {
        for (img in db.ImageDao().getAllImages()) {
            val owned = BackupArchive.resolveOwnedImageFile(context, img.uri)
            val relPath = owned?.let { BackupArchive.relativeOwnedImagePath(context, it) }
            val blobSha = if (owned != null && owned.isFile && owned.canRead() && relPath != null) {
                registerLocalBlob(owned, "IMAGE", "images/$relPath", syncDao, now, fileDigests)
            } else {
                null
            }
            val ext = relPath?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
            val payload = ImagePayload(
                id = img.id,
                pageId = img.pageId,
                x = img.x,
                y = img.y,
                width = img.width,
                height = img.height,
                blobSha256 = blobSha,
                mimeType = mimeTypeForExt(ext),
                originalExt = ext,
                relativeSubpath = relPath,
                externalUri = if (blobSha == null) img.uri else null,
                createdAt = img.createdAt.time
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.IMAGE to img.id]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.IMAGE, img.id, DeviceSyncOpType.IMAGE_UPSERT,
                    payloadJson, hash, blobSha256 = blobSha
                )
            }
        }
        } // end scanImages

        // 11. Attachments (metadata only; external /sdcard file NOT uploaded)
        if (scanAttachments) {
        for (att in allAttachments) {
            val payload = AttachmentPayload(
                id = att.id,
                pageId = att.pageId,
                x = att.x,
                y = att.y,
                width = att.width,
                height = att.height,
                displayName = att.displayName,
                fileType = att.fileType,
                sourceFilePath = att.filePath,
                createdAt = att.createdAt.time
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.ATTACHMENT to att.id]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.ATTACHMENT, att.id, DeviceSyncOpType.ATTACHMENT_UPSERT,
                    payloadJson, hash
                )
            }
        }
        } // end scanAttachments

        // 12. Local calendars (canonicalize isDefault = true to "__DEFAULT__")
        if (scanLocalCalendars) {
        for (cal in allLocalCalendars) {
            val logicalId = if (cal.isDefault) SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID else cal.id
            val payload = LocalCalendarPayload(
                id = logicalId,
                name = cal.name,
                colorHex = cal.colorHex,
                sortOrder = cal.sortOrder,
                isDefault = cal.isDefault,
                createdAt = cal.createdAt
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            if (existingMeta[DeviceSyncEntityType.LOCAL_CALENDAR to logicalId]?.contentHash != hash) {
                emitOp(
                    DeviceSyncEntityType.LOCAL_CALENDAR, logicalId, DeviceSyncOpType.LOCAL_CALENDAR_UPSERT,
                    payloadJson, hash
                )
            }
        }
        } // end scanLocalCalendars

        // 13. Strictly local-only local_events (NEVER sync Google/Outlook/CalDAV events!)
        if (scanLocalEvents) {
        for (evt in strictlyLocalEvents) {
            val canonicalCalId = when {
                evt.localCalendarId == null -> SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID
                evt.localCalendarId == defaultLocalCalId -> SyncProtocol.DEFAULT_CALENDAR_CANONICAL_ID
                else -> evt.localCalendarId
            }
            val payload = LocalEventPayload(
                id = evt.id,
                title = evt.title,
                dayId = evt.dayId,
                endDayId = evt.endDayId.ifEmpty { evt.dayId },
                startTime = evt.startTime,
                endTime = evt.endTime,
                isAllDay = evt.isAllDay,
                location = evt.location,
                description = evt.description,
                colorHex = evt.colorHex,
                attendees = evt.attendees,
                localCalendarId = canonicalCalId,
                linkedMemoPageId = evt.linkedMemoPageId,
                createdAt = evt.createdAt
            )
            val payloadJson = json.encodeToString(payload)
            val hash = sha256Hex(payloadJson)
            val prevMeta = existingMeta[DeviceSyncEntityType.LOCAL_EVENT to evt.id]
            if (prevMeta?.contentHash != hash) {
                val prevFieldHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson)
                val ts = stamp(knownToSync = prevMeta != null)
                val updatedFieldHlcs = prevFieldHlcs.toMutableMap()
                val prevPayload = prevMeta?.extraMetaJson?.let {
                    runCatching { json.decodeFromString(LocalEventPayload.serializer(), it) }.getOrNull()
                }
                for (field in diffLocalEventFields(prevPayload, payload)) {
                    updatedFieldHlcs[field] = ts
                }
                syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.LOCAL_EVENT, evt.id)
                syncDao.insertOutboxOp(
                    SyncOutboxOp(
                        opId = UUID.randomUUID().toString(),
                        opType = DeviceSyncOpType.LOCAL_EVENT_UPSERT,
                        entityType = DeviceSyncEntityType.LOCAL_EVENT,
                        entityId = evt.id,
                        hlc = ts,
                        payloadJson = payloadJson,
                        createdAt = now
                    )
                )
                val newMeta = SyncEntityMeta(
                    entityType = DeviceSyncEntityType.LOCAL_EVENT,
                    entityId = evt.id,
                    lastHlc = ts,
                    fieldHlcsJson = json.encodeToString(updatedFieldHlcs),
                    contentHash = hash,
                    originDeviceId = deviceId,
                    extraMetaJson = payloadJson
                )
                syncDao.upsertMeta(newMeta)
                existingMeta[DeviceSyncEntityType.LOCAL_EVENT to evt.id] = newMeta
                syncDao.deleteTombstone(DeviceSyncEntityType.LOCAL_EVENT, evt.id)
                enqueued++
            }
        }
        } // end scanLocalEvents

        // 14. Portable Kv keys ONLY (APP_SETTINGS portable subset, AI_PREFERENCES kept options, memo_action_items)
        if (scanSettings) {
        val kvDao = db.kvDao()
        kvDao.get(APP_SETTINGS_KEY)?.let { row ->
            val settings = runCatching { json.decodeFromString(AppSettings.serializer(), row.value) }.getOrNull()
            if (settings != null) {
                val fieldMap = PortableSettingsCodec.toFieldMap(settings)
                val hash = sha256Hex(json.encodeToString(fieldMap))
                val prevMeta = existingMeta[DeviceSyncEntityType.SETTINGS to PortableSettingsCodec.KEY_APP_SETTINGS]
                if (prevMeta?.contentHash != hash) {
                    val prevFields = prevMeta?.extraMetaJson?.let {
                        runCatching { json.decodeFromString<Map<String, JsonElement>>(it) }.getOrNull()
                    }.orEmpty()
                    val prevHlcs = parseFieldHlcs(prevMeta?.fieldHlcsJson).toMutableMap()
                    // Settings this device has never synced are its defaults (or its own old choices),
                    // not a change made now: they must not replace the settings of tablets already in sync.
                    val ts = if (prevMeta == null) preSync else hlc.tick().format()
                    val changedFields = linkedMapOf<String, JsonElement>()
                    for ((k, v) in fieldMap) {
                        if (prevFields[k] != v || prevMeta == null) {
                            changedFields[k] = v
                            prevHlcs[k] = ts
                        }
                    }
                    if (changedFields.isNotEmpty()) {
                        val patch = SettingsPatchPayload(
                            settingKey = PortableSettingsCodec.KEY_APP_SETTINGS,
                            fields = changedFields
                        )
                        val patchJson = json.encodeToString(patch)
                        syncDao.deleteUnbatchedOutboxForEntity(DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_APP_SETTINGS)
                        syncDao.insertOutboxOp(
                            SyncOutboxOp(
                                opId = UUID.randomUUID().toString(),
                                opType = DeviceSyncOpType.SETTINGS_PATCH,
                                entityType = DeviceSyncEntityType.SETTINGS,
                                entityId = PortableSettingsCodec.KEY_APP_SETTINGS,
                                hlc = ts,
                                payloadJson = patchJson,
                                createdAt = now
                            )
                        )
                        val newMeta = SyncEntityMeta(
                            entityType = DeviceSyncEntityType.SETTINGS,
                            entityId = PortableSettingsCodec.KEY_APP_SETTINGS,
                            lastHlc = ts,
                            fieldHlcsJson = json.encodeToString(prevHlcs),
                            contentHash = hash,
                            originDeviceId = deviceId,
                            extraMetaJson = json.encodeToString(fieldMap)
                        )
                        syncDao.upsertMeta(newMeta)
                        existingMeta[DeviceSyncEntityType.SETTINGS to PortableSettingsCodec.KEY_APP_SETTINGS] = newMeta
                        enqueued++
                    }
                }
            }
        }

        kvDao.get(PortableSettingsCodec.KEY_AI_PREFERENCES)?.let { row ->
            val sanitized = PortableSettingsCodec.sanitizeAiPreferences(row.value)
            if (sanitized != null) {
                val hash = sha256Hex(sanitized)
                if (existingMeta[DeviceSyncEntityType.SETTINGS to PortableSettingsCodec.KEY_AI_PREFERENCES]?.contentHash != hash) {
                    val patch = SettingsPatchPayload(
                        settingKey = PortableSettingsCodec.KEY_AI_PREFERENCES,
                        rawValueJson = sanitized
                    )
                    emitOp(
                        DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_AI_PREFERENCES,
                        DeviceSyncOpType.SETTINGS_PATCH, json.encodeToString(patch), hash
                    )
                }
            }
        }

        kvDao.get(PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS)?.let { row ->
            val hash = sha256Hex(row.value)
            if (existingMeta[DeviceSyncEntityType.SETTINGS to PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS]?.contentHash != hash) {
                val patch = SettingsPatchPayload(
                    settingKey = PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS,
                    rawValueJson = row.value
                )
                emitOp(
                    DeviceSyncEntityType.SETTINGS, PortableSettingsCodec.KEY_MEMO_ACTION_ITEMS,
                    DeviceSyncOpType.SETTINGS_PATCH, json.encodeToString(patch), hash
                )
            }
        }
        } // end scanSettings

        // 15. Optional MEMO / TASK OCR reuse (strictly excludes BOOX_NOTE; prevents duplicate OpenRouter OCR bills)
        if (scanOcr) {
            val ocrTextsById = db.unifiedOcrDao().getAllTexts().associateBy { it.id }
            for (ocrPage in db.unifiedOcrDao().getAllPages()) {
                if (ocrPage.sourceType != "MEMO" && ocrPage.sourceType != "TASK") continue
                if (ocrPage.status != UnifiedOcrStatus.SUCCESS.name) continue
                val textRow = ocrTextsById[ocrPage.id] ?: continue
                val payload = OcrPagePayload(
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
                val payloadJson = json.encodeToString(payload)
                val hash = sha256Hex(payloadJson)
                if (existingMeta[DeviceSyncEntityType.OCR to ocrPage.id]?.contentHash != hash) {
                    emitOp(
                        DeviceSyncEntityType.OCR, ocrPage.id, DeviceSyncOpType.OCR_UPSERT,
                        payloadJson, hash
                    )
                }
            }
        }

        ScanResult(enqueuedOps = enqueued, stampedTombstones = stampedDeletes)
    }

    // Only paths are read here. The transaction still reads each current entity, resolves
    // ownership again and validates the file generation before using a precomputed digest.
    private fun prepareMediaDigests(dirtyTables: Set<String>?): MediaDigests {
        val digests = MediaDigests()
        val dirty = dirtyTables?.mapTo(HashSet()) { it.lowercase() }
        fun paths(query: String): List<String> = db.openHelper.readableDatabase.query(query).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        fun background(path: String) {
            val candidate = ownedBackground(path) ?: return
            digests.prepare(candidate)
        }
        if (dirty == null || "notebook" in dirty) {
            paths("SELECT DISTINCT defaultBackground FROM Notebook WHERE defaultBackground LIKE '/%'").forEach(::background)
        }
        if (dirty == null || dirty.any { it in PAGE_TABLES }) {
            paths("SELECT DISTINCT background FROM Page WHERE background LIKE '/%'").forEach(::background)
        }
        if (dirty == null || "image" in dirty) {
            paths("SELECT DISTINCT uri FROM Image WHERE uri IS NOT NULL").forEach { uri ->
                BackupArchive.resolveOwnedImageFile(context, uri)?.let { digests.prepare(it) }
            }
        }
        return digests
    }

    /** Per scan only. A renamed replacement or a concurrent edit invalidates the digest. */
    private class MediaDigests {
        private data class Stamp(
            val device: Long, val inode: Long, val bytes: Long,
            val modified: android.system.StructTimespec, val changed: android.system.StructTimespec
        )

        private val cache = mutableMapOf<File, Pair<Stamp, String>>()

        private fun stamp(file: File): Stamp? = runCatching {
            val stat = android.system.Os.stat(file.absolutePath)
            Stamp(stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtim, stat.st_ctim)
        }.getOrNull()

        fun prepare(file: File) {
            if (file in cache || !file.isFile || !file.canRead()) return
            val before = stamp(file) ?: return
            val digest = try { sha256File(file) } catch (_: java.io.IOException) { return }
            if (before == stamp(file)) cache[file] = before to digest
        }

        fun current(file: File): String {
            val saved = cache[file]
            if (saved != null && saved.first == stamp(file)) return saved.second
            return sha256File(file)
        }
    }

    private fun ownedBackground(background: String): File? {
        if (background.isBlank() || background in NATIVE_BACKGROUNDS) return null
        val bgDir = ensureBackgroundsFolder(context).canonicalFile
        val file = runCatching { File(background).canonicalFile }.getOrNull() ?: return null
        return file.takeIf { it.path.startsWith(bgDir.path + File.separator) && it.isFile && it.canRead() }
    }

    private fun resolveBackgroundBlob(
        background: String,
        syncDao: com.boox.day.data.db.DeviceSyncDao,
        now: Long,
        fileDigests: MediaDigests
    ): Pair<String, String>? {
        val candidate = ownedBackground(background) ?: return null
        val bgDir = ensureBackgroundsFolder(context).canonicalFile
        val rel = runCatching { candidate.relativeTo(bgDir).path.replace('\\', '/') }.getOrNull() ?: return null
        val sha = registerLocalBlob(candidate, "BACKGROUND", "backgrounds/$rel", syncDao, now, fileDigests)
        return sha to rel
    }

    private fun registerLocalBlob(
        file: File,
        kind: String,
        relativeUnderDb: String,
        syncDao: com.boox.day.data.db.DeviceSyncDao,
        now: Long,
        fileDigests: MediaDigests
    ): String {
        val sha = fileDigests.current(file)
        val existing = syncDao.getBlobState(sha)
        if (existing == null) {
            syncDao.upsertBlobState(
                SyncBlobState(
                    sha256 = sha,
                    kind = kind,
                    localPath = relativeUnderDb,
                    sizeBytes = file.length(),
                    mimeType = mimeTypeForExt(file.extension),
                    uploaded = false,
                    verifiedAt = now
                )
            )
        }
        return sha
    }

    private fun parseFieldHlcs(raw: String?): Map<String, String> =
        raw?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }.orEmpty()

    /**
     * The stamp for content that existed before this device had any sync history.
     * - It is far below any real edit (real stamps are the wall clock, about 1.7e12 ms; this is below
     *   1e12), so anything actually edited, on any tablet, at any time, wins over it.
     * - Between two tablets that both bring such content for the same item, the one that joined
     *   EARLIER gets the higher stamp and wins: the tablets already in sync keep their version.
     */
    private fun preSyncStamp(nowMs: Long): String =
        HlcTimestamp(
            wallMs = (PRE_SYNC_STAMP_CEILING_MS - nowMs / 1000L).coerceAtLeast(0L),
            counter = 0,
            deviceId = deviceId
        ).format()

    companion object {
        private const val PRE_SYNC_STAMP_CEILING_MS = 1_000_000_000_000L

        private val PAGE_TABLES = setOf("page", "daypage", "stroke", "text_annotations", "image", "attachment")
        private val NATIVE_BACKGROUNDS = setOf("blank", "dotted", "lined", "squared", "hexed", "iris")

        /** Tier 1 local-only event guard (§2.1, §6.5): excludes every synced/external calendar event. */
        fun isStrictlyLocalEvent(event: LocalEvent): Boolean =
            event.providerId == "LOCAL" &&
                !event.syncEnabled &&
                event.providerEventId == null &&
                event.googleEventId == null

        fun taskHasSyncableContent(task: Task): Boolean =
            !task.typedText.isNullOrBlank() ||
                !task.convertedText.isNullOrBlank() ||
                !task.recognizedText.isNullOrBlank() ||
                task.isCompleted ||
                task.priority.isNotBlank() ||
                task.dueDay != null ||
                task.reminderMinuteOfDay != null ||
                task.estimatedMinutes != null ||
                task.templateId != null

        fun strokeBelongsToRow(stroke: Stroke, frame: TaskRowFrameWire): Boolean {
            val midY = (stroke.top + stroke.bottom) / 2f
            return midY >= frame.rowTopPx && midY < frame.rowTopPx + frame.rowHeightPx
        }

        fun diffTaskFields(prev: TaskPayload?, curr: TaskPayload): Set<String> {
            if (prev == null) return ALL_TASK_FIELDS
            val changed = LinkedHashSet<String>()
            if (prev.dayDate != curr.dayDate || prev.preferredPageIndex != curr.preferredPageIndex || prev.preferredRowIndex != curr.preferredRowIndex) {
                changed += "slot"
            }
            if (prev.isCompleted != curr.isCompleted) changed += "isCompleted"
            if (prev.priority != curr.priority) changed += "priority"
            if (prev.typedText != curr.typedText) changed += "typedText"
            if (prev.recognizedText != curr.recognizedText) changed += "recognizedText"
            if (prev.convertedText != curr.convertedText) changed += "convertedText"
            if (prev.parentSyncTaskId != curr.parentSyncTaskId) changed += "parentSyncTaskId"
            if (prev.dueDay != curr.dueDay) changed += "dueDay"
            if (prev.reminderMinuteOfDay != curr.reminderMinuteOfDay) changed += "reminderMinuteOfDay"
            if (prev.estimatedMinutes != curr.estimatedMinutes) changed += "estimatedMinutes"
            if (prev.migrationCount != curr.migrationCount || prev.originalDate != curr.originalDate || prev.lastMigratedAt != curr.lastMigratedAt) {
                changed += "rollover"
            }
            if (prev.templateId != curr.templateId) changed += "templateId"
            if (prev.externalSyncLink != curr.externalSyncLink) changed += "externalSyncLink"
            return changed
        }

        val ALL_TASK_FIELDS = setOf(
            "slot", "isCompleted", "priority", "typedText", "recognizedText", "convertedText",
            "parentSyncTaskId", "dueDay", "reminderMinuteOfDay", "estimatedMinutes",
            "rollover", "templateId", "externalSyncLink"
        )

        fun diffLocalEventFields(prev: LocalEventPayload?, curr: LocalEventPayload): Set<String> {
            if (prev == null) return ALL_LOCAL_EVENT_FIELDS
            val changed = LinkedHashSet<String>()
            if (prev.title != curr.title) changed += "title"
            if (prev.dayId != curr.dayId || prev.endDayId != curr.endDayId || prev.startTime != curr.startTime || prev.endTime != curr.endTime || prev.isAllDay != curr.isAllDay) {
                changed += "schedule"
            }
            if (prev.location != curr.location) changed += "location"
            if (prev.description != curr.description) changed += "description"
            if (prev.colorHex != curr.colorHex) changed += "colorHex"
            if (prev.attendees != curr.attendees) changed += "attendees"
            if (prev.localCalendarId != curr.localCalendarId) changed += "localCalendarId"
            if (prev.linkedMemoPageId != curr.linkedMemoPageId) changed += "linkedMemoPageId"
            return changed
        }

        val ALL_LOCAL_EVENT_FIELDS = setOf(
            "title", "schedule", "location", "description", "colorHex", "attendees", "localCalendarId", "linkedMemoPageId"
        )

        fun sha256Hex(text: String): String =
            sha256Bytes(text.toByteArray(Charsets.UTF_8))

        fun sha256Bytes(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        fun sha256File(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().toHexString()
        }

        fun mimeTypeForExt(ext: String?): String = when (ext?.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }
}

internal fun TaskSyncLink.toWire(): ExternalTaskSyncLinkWire = ExternalTaskSyncLinkWire(
    provider = provider,
    accountEmail = accountEmail,
    serverUrl = serverUrl,
    listId = listId,
    remoteId = remoteId,
    remoteVersion = remoteVersion,
    syncedTitle = syncedTitle,
    syncedCompleted = syncedCompleted,
    syncedDueDay = syncedDueDay,
    syncedParentRemoteId = syncedParentRemoteId,
    contentHash = contentHash,
    remoteUndated = remoteUndated,
    syncedAt = syncedAt,
    remoteParentId = remoteParentId,
    keptOnTablet = keptOnTablet,
    keptReason = keptReason,
    syncedPriority = syncedPriority,
    syncedReminder = syncedReminder
)

internal fun ExternalTaskSyncLinkWire.toEntity(localTaskId: String): TaskSyncLink = TaskSyncLink(
    taskId = localTaskId,
    provider = provider,
    accountEmail = accountEmail,
    serverUrl = serverUrl,
    listId = listId,
    remoteId = remoteId,
    remoteVersion = remoteVersion,
    syncedTitle = syncedTitle,
    syncedCompleted = syncedCompleted,
    syncedDueDay = syncedDueDay,
    syncedParentRemoteId = syncedParentRemoteId,
    contentHash = contentHash,
    remoteUndated = remoteUndated,
    syncedAt = syncedAt,
    remoteParentId = remoteParentId,
    keptOnTablet = keptOnTablet,
    keptReason = keptReason,
    syncedPriority = syncedPriority,
    syncedReminder = syncedReminder
)
