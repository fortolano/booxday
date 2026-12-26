package com.boox.day.sync

import android.content.Context
import androidx.room.withTransaction
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.InkRecovery
import com.boox.day.data.UnsavedStrokes
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.TaskDueDates
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Folder
import com.boox.day.devicesync.PostRestoreSyncGate
import com.boox.day.data.db.Image
import com.boox.day.APP_SETTINGS_KEY
import kotlinx.serialization.json.jsonObject
import com.boox.day.data.db.Kv
import com.boox.day.data.db.LocalCalendar
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Notebook
import com.boox.day.data.db.Page
import com.boox.day.data.db.RecurringTaskException
import com.boox.day.data.db.RecurringTaskTemplate
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.SummaryCache
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskInkOrigin
import com.boox.day.data.db.TaskInkSchema
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.decodeStrokePoints
import com.boox.day.data.db.isUndecodableStrokePoints
import com.boox.day.devicesync.LocalDeviceGeometry
import com.boox.day.devicesync.taskRowsOrNull
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskRows
import android.util.Base64
import com.boox.day.data.db.TextAnnotation
import com.boox.day.data.db.UnifiedOcrPage
import com.boox.day.data.db.UnifiedOcrText
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.editor.utils.Pen
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Date

private const val TAG = "ImportService"

private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

// JSON decoder for stroke points
private val strokePointsJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private const val STROKE_INSERT_BATCH = 200

/** Section key in the backup file -> table it restores. */
private val SECTION_TABLES = linkedMapOf(
    "folders" to "Folder",
    "notebooks" to "Notebook",
    "pages" to "Page",
    "dayPages" to "DayPage",
    "recurringTaskTemplates" to "recurring_task_template",
    "recurringTaskExceptions" to "recurring_task_exception",
    "tasks" to "task",
    "taskSyncLinks" to "task_sync_link",
    "strokes" to "Stroke",
    "taskInkOrigins" to "task_ink_origin",
    "textAnnotations" to "text_annotations",
    "images" to "Image",
    "attachments" to "Attachment",
    "localCalendars" to "local_calendars",
    "localEvents" to "local_events",
    "settings" to "Kv",
    "ocrPages" to "unified_ocr_page",
    "ocrTexts" to "unified_ocr_text",
    "summaryCache" to "summary_cache"
)

/**
 * Children are emptied before their parents. Task sync links are not listed: a restore that brings
 * back tasks or links empties them itself, before any task row goes (see restoreBackup). Task ink
 * originals are not listed either: they go with their strokes and tasks (see restoreBackup).
 */
private val CLEAR_ORDER = listOf(
    "recurringTaskExceptions", "tasks", "strokes", "textAnnotations", "images", "attachments",
    "dayPages", "pages", "notebooks", "folders", "recurringTaskTemplates",
    "localEvents", "localCalendars", "settings", "ocrTexts", "ocrPages", "summaryCache"
)

/** ON DELETE CASCADE links: emptying the parent table also deletes these child rows. */
private val CASCADES = listOf(
    Triple("folders", "notebooks", "parentFolderId"),
    Triple("folders", "pages", "parentFolderId"),
    Triple("notebooks", "pages", "notebookId"),
    Triple("pages", "tasks", "pageId"),
    Triple("pages", "strokes", "pageId"),
    Triple("pages", "textAnnotations", "pageId"),
    Triple("pages", "images", "pageId"),
    Triple("pages", "attachments", "pageId"),
    Triple("recurringTaskTemplates", "recurringTaskExceptions", "templateId")
)

private val SECTION_LABELS = mapOf(
    "folders" to R.string.recovery_section_folder,
    "notebooks" to R.string.recovery_section_notebook,
    "pages" to R.string.recovery_section_page,
    "dayPages" to R.string.label_day_page,
    "recurringTaskTemplates" to R.string.label_repeating_task,
    "recurringTaskExceptions" to R.string.message_repeating_task_exception,
    "tasks" to R.string.recovery_section_task,
    "taskSyncLinks" to R.string.message_task_sync_link,
    "strokes" to R.string.recovery_section_stroke,
    "taskInkOrigins" to R.string.message_handwritten_task_stroke,
    "textAnnotations" to R.string.label_text_box,
    "images" to R.string.recovery_section_image,
    "attachments" to R.string.recovery_section_attachment,
    "localCalendars" to R.string.recovery_section_calendar,
    "localEvents" to R.string.recovery_section_event,
    "settings" to R.string.recovery_section_setting,
    "ocrPages" to R.string.recovery_section_ocr_page,
    "ocrTexts" to R.string.recovery_section_ocr_text,
    "summaryCache" to R.string.recovery_section_summary
)

private fun label(section: String) = SECTION_LABELS[section]?.let { uiText(it) } ?: section

/** Anything in the file that would stop it from restoring completely. */
private class BackupRejected(message: String) : Exception(message)

/**
 * Import Service for BooxDay backup restore (formats v1-v3, see BackupSchema.kt).
 *
 * Restore is all-or-nothing:
 * 1. The whole file is read and checked first: every row decodes, every stroke's points can be
 *    stored, no key appears twice, and every reference to a folder/notebook/page/repeating task
 *    resolves. Nothing is written if anything is wrong.
 * 2. Then, in ONE transaction, the tables that have a section in the file are emptied and every
 *    row is inserted. The first error rolls everything back, leaving the database unchanged.
 * Tables without a section in the file are never emptied (e.g. repeating tasks when restoring a
 * v2 file). The file is read as a stream (twice), so it never has to fit in memory.
 *
 * v3 files restore event sync metadata; v1/v2 events come back local-only, with endDayId = dayId.
 * Callers must restart the app after a successful restore (see PostRestore) - every in-memory
 * cache and the page previews on disk still describe the old data.
 */
class ImportService(
    private val context: Context,
    // This tablet's Tasks rows, or null while they were never laid out (tests pass their own)
    private val taskRows: () -> TaskRows? = { LocalDeviceGeometry.fromDevice(context).taskRowsOrNull() },
    // Test seam: instrumented tests pass an in-memory database. The app always uses the singleton.
    private val databaseProvider: () -> AppDatabase = { AppDatabase.getDatabase(context) }
) {

    /**
     * Result of import operation.
     */
    sealed class ImportResult {
        data class Success(
            val eventsRestored: Int,
            val tasksRestored: Int,
            val pagesRestored: Int,
            val strokesRestored: Int,
            // v2 counts
            val notebooksRestored: Int = 0,
            val foldersRestored: Int = 0,
            val attachmentsRestored: Int = 0,
            val settingsRestored: Int = 0,
            val ocrPagesRestored: Int = 0,
            val ocrTextsRestored: Int = 0,
            val summariesRestored: Int = 0
        ) : ImportResult()
        data class Error(val message: String) : ImportResult()
    }

    /**
     * Preview of backup contents before importing.
     */
    data class BackupPreview(
        val metadata: BackupMetadata,
        val eventCount: Int,
        val taskCount: Int,
        val pageCount: Int,
        val strokeCount: Int,
        val calendarCount: Int,
        // v2 counts
        val notebookCount: Int = 0,
        val folderCount: Int = 0,
        val attachmentCount: Int = 0,
        val settingCount: Int = 0,
        val ocrPageCount: Int = 0,
        val ocrTextCount: Int = 0,
        val summaryCount: Int = 0,
        val bundledMediaCount: Int = 0,
        val warnings: List<String> = emptyList()
    )

    /**
     * Count the backup's contents without importing (rows are skipped, not decoded).
     */
    suspend fun previewBackup(jsonContent: String): Result<BackupPreview> =
        previewBackup { jsonContent.byteInputStream() }

    suspend fun previewBackup(source: () -> InputStream): Result<BackupPreview> = withContext(Dispatchers.IO) {
        var spooled: java.io.File? = null
        try {
            spooled = BackupArchive.spoolToTempFile(context, source)
            val manifest = BackupArchive.readManifest(spooled)
            var metadata: BackupMetadata? = null
            val counts = HashMap<String, Int>()
            readBackupFile({ BackupArchive.openJsonStream(spooled) }) { key, reader ->
                when (key) {
                    "metadata" -> metadata = decodeValue(reader, BackupMetadata.serializer())
                    in SECTION_TABLES -> counts[key] = (counts[key] ?: 0) + countElements(reader)
                    else -> reader.skipValue()
                }
            }
            val meta = metadata ?: throw BackupRejected(uiText(R.string.message_this_file_is_not_a_booxday_backup))
            if (meta.version > BackupData.CURRENT_VERSION) {
                throw BackupRejected(
                    uiText(R.string.recovery_unsupported_version, meta.version, BackupData.CURRENT_VERSION)
                )
            }
            Result.success(
                BackupPreview(
                    metadata = meta,
                    eventCount = counts["localEvents"] ?: 0,
                    taskCount = counts["tasks"] ?: 0,
                    pageCount = counts["pages"] ?: 0,
                    strokeCount = counts["strokes"] ?: 0,
                    calendarCount = counts["localCalendars"] ?: 0,
                    notebookCount = counts["notebooks"] ?: 0,
                    folderCount = counts["folders"] ?: 0,
                    attachmentCount = counts["attachments"] ?: 0,
                    settingCount = counts["settings"] ?: 0,
                    ocrPageCount = counts["ocrPages"] ?: 0,
                    ocrTextCount = counts["ocrTexts"] ?: 0,
                    summaryCount = counts["summaryCache"] ?: 0,
                    bundledMediaCount = manifest?.media?.size ?: 0,
                    warnings = manifest?.warnings.orEmpty()
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to preview backup: ${e.javaClass.simpleName}", e)
            Result.failure(e)
        } finally {
            spooled?.delete()
        }
    }

    /**
     * Restore data from backup JSON held in memory.
     */
    suspend fun restoreBackup(
        jsonContent: String,
        clearExisting: Boolean = true
    ): ImportResult = restoreBackup({ jsonContent.byteInputStream() }, clearExisting)

    /**
     * Restore data directly from a local file (ZIP archive or legacy JSON), avoiding RAM buffering.
     */
    suspend fun restoreBackup(
        file: java.io.File,
        clearExisting: Boolean = true
    ): ImportResult = restoreBackup({ file.inputStream() }, clearExisting)

    /**
     * Restore data from a backup stream (ZIP archive or legacy JSON).
     * Spools [source] ONCE into a private temp snapshot so validation, DB import, and media extraction
     * always read the exact same bytes (H9 / Decision D2).
     *
     * @param source Opens the backup stream; called ONCE to spool into private temp storage
     * @param clearExisting If true (default), the tables the backup covers are emptied first
     * @return ImportResult indicating success or failure. On failure nothing was changed.
     */
    suspend fun restoreBackup(
        source: () -> InputStream,
        clearExisting: Boolean = true
    ): ImportResult = withContext(Dispatchers.IO) {
        var spooled: java.io.File? = null
        var extractedMedia: BackupArchive.ExtractedMedia? = null
        var syncPause: PostRestoreSyncGate.RestoreInProgress? = null
        var rowsReplaced = false
        try {
            Log.i(TAG, "Starting backup restore...")
            val db = databaseProvider()

            // 0. Spool input ONCE into a private immutable snapshot file before validation/import
            spooled = try {
                BackupArchive.spoolToTempFile(context, source)
            } catch (e: IOException) {
                throw BackupRejected(uiText(R.string.recovery_read_failed, e.message))
            }

            // 1. Validate archive manifest (if ZIP) and the whole JSON payload before touching DB or files.
            val check = BackupCheck(db, clearExisting)
            try {
                readBackupFile({ BackupArchive.openJsonStream(spooled) }) { key, reader -> check.read(key, reader) }
            } catch (e: IOException) {
                throw BackupRejected(uiText(R.string.recovery_damaged, e.message))
            }
            check.finish()
            Log.i(TAG, "Backup checked: version ${check.version}, sections ${check.present}")

            // 1b. If ZIP archive, extract bundled media into a private staging directory before DB writes
            extractedMedia = try {
                BackupArchive.extractBundledImagesToStaging(context, spooled)
            } catch (e: IOException) {
                throw BackupRejected(uiText(R.string.recovery_damaged_media, e.message))
            }

            // 1c. Multi-Device Sync stands still before a row changes: paused on disk, and a round that
            //     was running has ended (it would read and send a half-restored database). It stays
            //     paused after the restart, until the user chooses what happens with the restored data.
            syncPause = PostRestoreSyncGate.beginRestore(context)

            // 2. One transaction: empty the tables the file covers, then insert every row.
            //    Foreign keys are checked once all rows are in (v2 files list tasks before
            //    pages), and checked explicitly so a violation rolls back instead of failing COMMIT.
            val counts = db.withTransaction {
                if (("pages" in check.present || "strokes" in check.present || "tasks" in check.present) &&
                    UnsavedStrokes.hasOutstandingEdits()) {
                    throw BackupRejected(uiText(R.string.recovery_writing_pending))
                }
                val sql = db.openHelper.writableDatabase
                sql.execSQL("PRAGMA defer_foreign_keys = ON")
                // Suppress Multi-Device Sync delete triggers during restore and drop stale local sync state (AC-11)
                DeviceSyncSchema.createTriggers(sql)
                DeviceSyncSchema.setRemoteApplyActive(sql, true)
                try {
                    val deviceSyncDao = db.deviceSyncDao()
                    deviceSyncDao.clearOutbox()
                    deviceSyncDao.clearAllMeta()
                    deviceSyncDao.clearAllTombstones()
                    deviceSyncDao.clearAllPeerCursors()
                    deviceSyncDao.clearAllBlobStates()

                    // Task sync: restored tasks get only the links in the file. Emptied before any task
                    // row goes, so the row-deleted trigger queues no remote deletes; the outbox described
                    // the old rows; the device's pull cursors are newer than the restored tasks.
                    if ("tasks" in check.present || "taskSyncLinks" in check.present) {
                        val taskSync = db.taskSyncDao()
                        taskSync.clearLinks()
                        taskSync.clearOutbox()
                        taskSync.resetPullCursors()
                    }
                    // Task ink originals describe the tasks and strokes on this tablet: when those are
                    // replaced, the originals go too (also the ones not placed in a row yet). The file
                    // brings its own back; a file from before originals leaves none, and its task
                    // strokes get theirs from where they are, the next time they are looked at.
                    TaskInkSchema.createTriggers(sql)
                    // (When only strokes are replaced, each original goes with its stroke; ones not
                    // placed in a row yet belong to tasks that stay, and stay with them.)
                    if (clearExisting && ("tasks" in check.present || "taskInkOrigins" in check.present)) {
                        db.taskInkOriginDao().deleteAll()
                    }
                    // Sync starts over after a restore: every original left is to be sent again
                    db.taskInkOriginDao().clearAllHlc()
                    if (clearExisting) {
                        for (section in CLEAR_ORDER) {
                            if (section !in check.present) continue
                            if (section == "settings") {
                                // These receipts refer only to local files, never to the planner in a backup.
                                sql.execSQL("DELETE FROM Kv WHERE `key` NOT GLOB ?", arrayOf(InkRecovery.RECEIPT_PREFIX + "*"))
                            } else {
                                sql.execSQL("DELETE FROM `${SECTION_TABLES.getValue(section)}`")
                            }
                        }
                    }
                    val writer = BackupWriter(db, context, extractedMedia)
                    readBackupFile({ BackupArchive.openJsonStream(spooled) }) { key, reader -> writer.read(key, reader) }
                    writer.finishTaskInk()
                    // The strokes this restore deleted are replaced by the file's, not by new ink
                    db.taskInkOriginDao().clearRemoved()
                    for (section in check.present) {
                        sql.query("PRAGMA foreign_key_check(`${SECTION_TABLES.getValue(section)}`)").use { cursor ->
                            if (cursor.moveToFirst()) {
                                throw IllegalStateException(
                                    uiText(R.string.message_restored_rows_reference_missing_rows, cursor.getString(0), cursor.getString(2))
                                )
                            }
                        }
                    }
                    // 3. The pictures go in place as the transaction's last step: one that can't
                    //    throws, the rows roll back and the files are put back (finally: discard),
                    //    so "not restored" always means nothing changed.
                    extractedMedia?.publish(context)
                    writer.counts
                } finally {
                    DeviceSyncSchema.setRemoteApplyActive(sql, false)
                }
            }

            rowsReplaced = true
            extractedMedia?.finish()
            extractedMedia = null

            // Task handwriting is fitted to this tablet's rows from the originals in the file, at
            // once when the rows are known (the file can come from a tablet of another size);
            // otherwise the first time they are laid out (TasksInkLayout), as for ink that syncs in.
            runCatching {
                taskRows()?.let { rows ->
                    TaskInkStore.fitWaitingInk(db, rows)
                    // The file's settings say which rows ITS tablet's ink was laid out for. Every
                    // task stroke has just been placed in this tablet's rows from its original, so
                    // that record now has to say this tablet's rows: a background sync reads it.
                    // (A file from before originals keeps its record: its ink is still laid out
                    // for those rows, and is moved to this tablet's at the next start.)
                    if ("settings" in check.present && db.taskInkOriginDao().getTaskStrokeIdsWithoutOrigin().isEmpty()) {
                        recordInkRows(db, rows)
                    }
                }
            }.onFailure { Log.w(TAG, "Task ink not fitted after the restore: ${it.javaClass.simpleName}") }

            // Pause Multi-Device Sync if enabled so restart prompts the user before pushing/pulling (AC-11)
            PostRestoreSyncGate.markRestoreCompleted(context)

            Log.i(TAG, "Backup restore complete: $counts")
            ImportResult.Success(
                eventsRestored = counts["localEvents"] ?: 0,
                tasksRestored = counts["tasks"] ?: 0,
                pagesRestored = counts["pages"] ?: 0,
                strokesRestored = counts["strokes"] ?: 0,
                notebooksRestored = counts["notebooks"] ?: 0,
                foldersRestored = counts["folders"] ?: 0,
                attachmentsRestored = counts["attachments"] ?: 0,
                settingsRestored = counts["settings"] ?: 0,
                ocrPagesRestored = counts["ocrPages"] ?: 0,
                ocrTextsRestored = counts["ocrTexts"] ?: 0,
                summariesRestored = counts["summaryCache"] ?: 0
            )
        } catch (e: BackupRejected) {
            Log.e(TAG, "Backup not restored: ${e.message}")
            if (!rowsReplaced) syncPause?.cancel()
            ImportResult.Error(e.message ?: uiText(R.string.message_the_backup_can_t_be_restored))
        } catch (e: Exception) {
            Log.e(TAG, "Backup restore failed: ${e.javaClass.simpleName}", e)
            if (!rowsReplaced) syncPause?.cancel()
            ImportResult.Error(e.message ?: uiText(R.string.message_unknown_error_during_restore))
        } finally {
            extractedMedia?.discard()
            spooled?.delete()
        }
    }

    /**
     * Pass 1. Decodes every row and records what the import pass will need, without writing.
     */
    /** The rows the restored task ink is laid out for, in the restored settings (AppSettings.tasksInk*). */
    private fun recordInkRows(db: AppDatabase, rows: TaskRows) {
        val kvDao = db.kvDao()
        val stored = kvDao.get(APP_SETTINGS_KEY)?.value ?: return
        val settings = runCatching { Json.parseToJsonElement(stored).jsonObject }.getOrNull() ?: return
        val updated = JsonObject(
            settings + mapOf(
                "tasksInkCanvasHeight" to JsonPrimitive(rows.canvasHeight),
                "tasksInkTopOffset" to JsonPrimitive(rows.topOffset)
            )
        )
        kvDao.set(Kv(APP_SETTINGS_KEY, updated.toString()))
    }

    private class BackupCheck(private val db: AppDatabase, private val clearExisting: Boolean) {
        val present = LinkedHashSet<String>()
        var version = 0
            private set
        private var sawMetadata = false
        private val ids = HashMap<String, HashSet<String>>()
        private val references = HashMap<String, HashSet<String>>()
        private val taskSlots = HashSet<String>()
        private val exceptionSlots = HashSet<String>()
        private val googleEventIds = HashSet<String>()
        private val remoteTaskIds = HashSet<String>()

        fun read(key: String, reader: JsonReader) {
            if (key == "metadata") {
                version = decodeValue(reader, BackupMetadata.serializer()).version
                sawMetadata = true
                return
            }
            if (key !in SECTION_TABLES) {
                reader.skipValue()
                return
            }
            present += key
            when (key) {
                "folders" -> forEachElement(reader, key, BackupFolder.serializer()) {
                    id(key, it.id); ref("folders", it.parentFolderId)
                }
                "notebooks" -> forEachElement(reader, key, BackupNotebook.serializer()) {
                    id(key, it.id); ref("folders", it.parentFolderId)
                }
                "pages" -> forEachElement(reader, key, BackupPage.serializer()) {
                    id(key, it.id); ref("notebooks", it.notebookId); ref("folders", it.parentFolderId)
                }
                "dayPages" -> forEachElement(reader, key, BackupDayPage.serializer()) { id(key, it.date) }
                "recurringTaskTemplates" -> forEachElement(reader, key, BackupRecurringTaskTemplate.serializer()) {
                    id(key, it.id)
                }
                "recurringTaskExceptions" -> forEachElement(reader, key, BackupRecurringTaskException.serializer()) {
                    id(key, it.id)
                    ref("recurringTaskTemplates", it.templateId)
                    if (!exceptionSlots.add("${it.templateId}|${it.occurrenceDate}")) {
                        throw BackupRejected(
                            uiText(R.string.recovery_duplicate_repeat_exception, it.templateId, it.occurrenceDate)
                        )
                    }
                }
                "tasks" -> forEachElement(reader, key, BackupTask.serializer()) {
                    id(key, it.id)
                    ref("pages", it.pageId)
                    if (!taskSlots.add("${it.dayDate}|${it.taskPageIndex}|${it.rowIndex}")) {
                        throw BackupRejected(
                            uiText(R.string.recovery_duplicate_task_row, it.rowIndex + 1, it.dayDate, it.taskPageIndex + 1)
                        )
                    }
                }
                "taskSyncLinks" -> forEachElement(reader, key, BackupTaskSyncLink.serializer()) {
                    id(key, it.taskId)
                    ref("tasks", it.taskId)
                    if (!remoteTaskIds.add("${it.provider}|${it.accountEmail}|${it.serverUrl}|${it.listId}|${it.remoteId}")) {
                        throw BackupRejected(uiText(R.string.recovery_duplicate_task_link, it.remoteId))
                    }
                }
                "strokes" -> forEachElement(reader, key, BackupStroke.serializer()) {
                    id(key, it.id)
                    ref("pages", it.pageId)
                    val points = decodePoints(it)
                    try {
                        encodeStrokePoints(points)
                    } catch (e: Exception) {
                        throw BackupRejected(uiText(R.string.recovery_stroke_save_failed, it.id, e.message))
                    }
                }
                "taskInkOrigins" -> forEachElement(reader, key, BackupTaskInkOrigin.serializer()) {
                    id(key, it.strokeId)
                    ref("tasks", it.taskId)
                    if (decodeTaskInk(it) == null) throw BackupRejected(uiText(R.string.recovery_stroke_read_failed, it.strokeId))
                }
                "textAnnotations" -> forEachElement(reader, key, BackupTextAnnotation.serializer()) {
                    id(key, it.id); ref("pages", it.pageId)
                }
                "images" -> forEachElement(reader, key, BackupImage.serializer()) {
                    id(key, it.id); ref("pages", it.pageId)
                }
                "attachments" -> forEachElement(reader, key, BackupAttachment.serializer()) {
                    id(key, it.id); ref("pages", it.pageId)
                }
                "localCalendars" -> forEachElement(reader, key, BackupLocalCalendar.serializer()) { id(key, it.id) }
                "localEvents" -> forEachElement(reader, key, BackupLocalEvent.serializer()) {
                    id(key, it.id)
                    if (SyncStatus.entries.none { status -> status.name == it.syncStatus }) {
                        throw BackupRejected(uiText(R.string.recovery_unknown_sync_status, it.id, it.syncStatus))
                    }
                    val googleId = it.googleEventId
                    if (googleId != null && !googleEventIds.add(googleId)) {
                        throw BackupRejected(uiText(R.string.recovery_duplicate_event_link, googleId))
                    }
                }
                "settings" -> forEachElement(reader, key, BackupSetting.serializer()) { id(key, it.key) }
                "ocrPages" -> forEachElement(reader, key, BackupOcrPage.serializer()) { id(key, it.id) }
                "ocrTexts" -> forEachElement(reader, key, BackupOcrText.serializer()) { id(key, it.id) }
                "summaryCache" -> forEachElement(reader, key, BackupSummary.serializer()) { id(key, it.id) }
            }
        }

        fun finish() {
            if (!sawMetadata) throw BackupRejected(uiText(R.string.message_this_file_is_not_a_booxday_backup))
            if (version > BackupData.CURRENT_VERSION) {
                throw BackupRejected(
                    uiText(R.string.message_backup_version_is_newer_than_this_app_supports, version, BackupData.CURRENT_VERSION)
                )
            }
            for ((parent, referenced) in references) {
                val inFile = ids[parent].orEmpty()
                // Rows of a table the restore doesn't replace stay in the database.
                val tableIsKept = !clearExisting || parent !in present
                for (id in referenced) {
                    if (id in inFile) continue
                    if (tableIsKept && existsInDatabase(parent, id)) continue
                    throw BackupRejected(uiText(R.string.recovery_missing_reference, label(parent), id))
                }
            }
            if (clearExisting) {
                for ((parent, child, column) in CASCADES) {
                    if (parent in present && child !in present && hasRows(child, column)) {
                        throw BackupRejected(
                            uiText(R.string.message_this_backup_has_no_data_restoring_it_would, label(child), label(child))
                        )
                    }
                }
            }
        }

        private fun id(section: String, value: String) {
            if (!ids.getOrPut(section) { HashSet() }.add(value)) {
                throw BackupRejected(uiText(R.string.recovery_duplicate_entry, label(section), value))
            }
        }

        private fun ref(parentSection: String, value: String?) {
            if (value != null) references.getOrPut(parentSection) { HashSet() }.add(value)
        }

        private fun existsInDatabase(section: String, id: String): Boolean =
            db.query("SELECT EXISTS(SELECT 1 FROM `${SECTION_TABLES.getValue(section)}` WHERE id = ?)", arrayOf<Any?>(id))
                .use { it.moveToFirst() && it.getInt(0) == 1 }

        private fun hasRows(section: String, column: String): Boolean =
            db.query("SELECT EXISTS(SELECT 1 FROM `${SECTION_TABLES.getValue(section)}` WHERE `$column` IS NOT NULL)", null)
                .use { it.moveToFirst() && it.getInt(0) == 1 }
    }

    /**
     * Pass 2. Inserts every row; runs inside the restore transaction.
     */
    private class BackupWriter(
        private val db: AppDatabase,
        private val context: Context,
        private val extractedMedia: BackupArchive.ExtractedMedia?
    ) {
        val counts = HashMap<String, Int>()
        private val strokeBatch = ArrayList<Stroke>(STROKE_INSERT_BATCH)
        private val taskInk = ArrayList<BackupTaskInkOrigin>()

        /**
         * Task ink originals are stored once the whole file is in (their tasks may come later in
         * it). A task keeps the sync id the file gives it; a file from before sync ids were in backups
         * gives none, so there each task with handwriting gets a new one here.
         * No fitted copy is recorded: the strokes in the file were fitted for the tablet that made
         * the backup, and are fitted for this one after the restore.
         */
        fun finishTaskInk() {
            if (taskInk.isEmpty()) return
            val taskDao = db.taskDao()
            val syncIdOfTask = HashMap<String, String?>()
            val origins = taskInk.mapNotNull { row ->
                val syncTaskId = syncIdOfTask.getOrPut(row.taskId) {
                    val task = taskDao.getById(row.taskId) ?: return@getOrPut null
                    task.syncTaskId ?: TaskInkStore.newSyncTaskId(task).also { taskDao.setSyncTaskId(task.id, it) }
                } ?: return@mapNotNull null
                TaskInkOrigin(
                    strokeId = row.strokeId,
                    syncTaskId = syncTaskId,
                    points = decodeTaskInk(row) ?: return@mapNotNull null,
                    size = row.size,
                    frameWidth = row.frameWidth,
                    frameHeight = row.frameHeight,
                    originDeviceId = row.originDeviceId,
                    hlc = "",
                    pen = row.pen,
                    color = row.color,
                    maxPressure = row.maxPressure,
                    top = row.top,
                    bottom = row.bottom,
                    left = row.left,
                    right = row.right,
                    createdAt = row.createdAt
                )
            }
            // A stroke with that id on a page that is not a Tasks page is a memo stroke (a damaged
            // file): the original is dropped, or the memo stroke would be sent as task ink
            val taskPages = HashSet(taskDao.getAllTaskPageIds())
            val misplaced = origins.map { it.strokeId }.chunked(500)
                .flatMap { db.strokeDao().getByIds(it) }
                .filter { it.pageId !in taskPages }
                .mapTo(HashSet()) { it.id }
            origins.filter { it.strokeId !in misplaced }
                .chunked(STROKE_INSERT_BATCH).forEach { db.taskInkOriginDao().upsertAll(it) }
            taskInk.clear()
        }

        suspend fun read(key: String, reader: JsonReader) {
            if (key !in SECTION_TABLES) {
                reader.skipValue()  // metadata, unknown keys
                return
            }
            val inserted = when (key) {
                "folders" -> forEachElement(reader, key, BackupFolder.serializer()) { db.folderDao().create(it.toEntity()) }
                "notebooks" -> forEachElement(reader, key, BackupNotebook.serializer()) { db.notebookDao().create(it.toEntity()) }
                "pages" -> forEachElement(reader, key, BackupPage.serializer()) { db.pageDao().create(it.toEntity()) }
                "dayPages" -> forEachElement(reader, key, BackupDayPage.serializer()) { db.dayPageDao().insert(it.toEntity()) }
                "recurringTaskTemplates" -> forEachElement(reader, key, BackupRecurringTaskTemplate.serializer()) {
                    db.recurringTaskTemplateDao().insert(it.toEntity())
                }
                "recurringTaskExceptions" -> forEachElement(reader, key, BackupRecurringTaskException.serializer()) {
                    db.recurringTaskExceptionDao().insert(it.toEntity())
                }
                "tasks" -> forEachElement(reader, key, BackupTask.serializer()) { row ->
                    val task = row.toEntity()
                    // One task per identity: a row claiming one that a task already has (a damaged
                    // or hand-made file, or a task that stayed) comes in as a task of its own
                    val taken = task.syncTaskId != null && db.taskDao().getBySyncTaskId(task.syncTaskId) != null
                    db.taskDao().insert(if (taken) task.copy(syncTaskId = null) else task)
                }
                "taskSyncLinks" -> forEachElement(reader, key, BackupTaskSyncLink.serializer()) {
                    db.taskSyncDao().insertLink(it.toEntity())
                }
                "strokes" -> {
                    val n = forEachElement(reader, key, BackupStroke.serializer()) {
                        strokeBatch += it.toEntity()
                        if (strokeBatch.size >= STROKE_INSERT_BATCH) flushStrokes()
                    }
                    flushStrokes()
                    n
                }
                "taskInkOrigins" -> forEachElement(reader, key, BackupTaskInkOrigin.serializer()) { taskInk += it }
                "textAnnotations" -> forEachElement(reader, key, BackupTextAnnotation.serializer()) {
                    db.textAnnotationDao().insert(it.toEntity())
                }
                "images" -> forEachElement(reader, key, BackupImage.serializer()) { backupImage ->
                    val entity = backupImage.toEntity()
                    // Rebind bundled app-owned memo images to this device's filesDir/booxdaydb/images/
                    val fileName = BackupArchive.extractOwnedImageFileName(entity.uri)
                    val rebound = if (fileName != null && extractedMedia != null && fileName in extractedMedia.fileNames) {
                        entity.copy(uri = extractedMedia.targetUriFor(context, fileName))
                    } else {
                        entity
                    }
                    db.ImageDao().create(rebound)
                }
                "attachments" -> forEachElement(reader, key, BackupAttachment.serializer()) { db.attachmentDao().create(it.toEntity()) }
                "localCalendars" -> forEachElement(reader, key, BackupLocalCalendar.serializer()) {
                    db.localCalendarDao().insert(it.toEntity())
                }
                "localEvents" -> forEachElement(reader, key, BackupLocalEvent.serializer()) { db.localEventDao().insert(it.toEntity()) }
                "settings" -> forEachElement(reader, key, BackupSetting.serializer()) {
                    if (!it.key.startsWith(InkRecovery.RECEIPT_PREFIX)) db.kvDao().set(Kv(key = it.key, value = it.value))
                }
                "ocrPages" -> forEachElement(reader, key, BackupOcrPage.serializer()) { db.unifiedOcrDao().upsertOcrPage(it.toEntity()) }
                "ocrTexts" -> forEachElement(reader, key, BackupOcrText.serializer()) { db.unifiedOcrDao().upsertOcrText(it.toEntity()) }
                "summaryCache" -> forEachElement(reader, key, BackupSummary.serializer()) { db.summaryCacheDao().save(it.toEntity()) }
                else -> error("No importer for section $key")
            }
            counts[key] = (counts[key] ?: 0) + inserted
        }

        private fun flushStrokes() {
            if (strokeBatch.isEmpty()) return
            db.strokeDao().create(strokeBatch.toList())
            strokeBatch.clear()
        }
    }
}

/** The stored points of a backed-up task stroke, or null when they are not a readable stroke. */
private fun decodeTaskInk(row: BackupTaskInkOrigin): ByteArray? {
    val bytes = runCatching { Base64.decode(row.pointsSb1, Base64.DEFAULT) }.getOrNull() ?: return null
    val points = runCatching { decodeStrokePoints(bytes) }.getOrNull() ?: return null
    return bytes.takeIf { points.isNotEmpty() && !points.isUndecodableStrokePoints() }
}

// ========== Streaming JSON helpers ==========

/** Reads the top-level object of a backup file, handing each member to [onEntry], which must consume it. */
private suspend fun readBackupFile(
    source: () -> InputStream,
    onEntry: suspend (key: String, reader: JsonReader) -> Unit
) {
    source().use { input ->
        val reader = JsonReader(InputStreamReader(input.buffered(), Charsets.UTF_8))
        reader.isLenient = true
        reader.beginObject()
        while (reader.hasNext()) {
            onEntry(reader.nextName(), reader)
        }
        reader.endObject()
    }
}

/** Decodes the elements of one section array one at a time. Returns how many there were. */
private inline fun <T> forEachElement(
    reader: JsonReader,
    section: String,
    serializer: KSerializer<T>,
    action: (T) -> Unit
): Int {
    var count = 0
    reader.beginArray()
    while (reader.hasNext()) {
        val element = readJsonElement(reader)
        val item = try {
            json.decodeFromJsonElement(serializer, element)
        } catch (e: SerializationException) {
            throw BackupRejected(
                uiText(R.string.recovery_invalid_row, label(section).replaceFirstChar { it.uppercase() }, count + 1, e.message)
            )
        } catch (e: IllegalArgumentException) {
            throw BackupRejected(
                uiText(R.string.recovery_invalid_row, label(section).replaceFirstChar { it.uppercase() }, count + 1, e.message)
            )
        }
        action(item)
        count++
    }
    reader.endArray()
    return count
}

private fun <T> decodeValue(reader: JsonReader, serializer: KSerializer<T>): T = try {
    json.decodeFromJsonElement(serializer, readJsonElement(reader))
} catch (e: SerializationException) {
    throw BackupRejected(uiText(R.string.recovery_invalid_header, e.message))
}

private fun countElements(reader: JsonReader): Int {
    var count = 0
    reader.beginArray()
    while (reader.hasNext()) {
        reader.skipValue()
        count++
    }
    reader.endArray()
    return count
}

/** One JSON value from the stream as a kotlinx JsonElement (numbers keep their exact text). */
private fun readJsonElement(reader: JsonReader): JsonElement = when (reader.peek()) {
    JsonToken.BEGIN_OBJECT -> {
        val members = LinkedHashMap<String, JsonElement>()
        reader.beginObject()
        while (reader.hasNext()) members[reader.nextName()] = readJsonElement(reader)
        reader.endObject()
        JsonObject(members)
    }
    JsonToken.BEGIN_ARRAY -> {
        val items = ArrayList<JsonElement>()
        reader.beginArray()
        while (reader.hasNext()) items += readJsonElement(reader)
        reader.endArray()
        JsonArray(items)
    }
    JsonToken.STRING -> JsonPrimitive(reader.nextString())
    JsonToken.NUMBER -> JsonPrimitive(reader.nextString().toBigDecimal())
    JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
    JsonToken.NULL -> {
        reader.nextNull()
        JsonNull
    }
    else -> throw BackupRejected(uiText(R.string.label_unexpected_at, reader.peek(), reader.path))
}

private fun decodePoints(stroke: BackupStroke): List<StrokePoint> {
    val points = try {
        strokePointsJson.decodeFromString(ListSerializer(StrokePoint.serializer()), stroke.pointsJson)
    } catch (e: Exception) {
        throw BackupRejected(uiText(R.string.recovery_invalid_points, stroke.id, e.message))
    }
    if (points.isEmpty()) throw BackupRejected(uiText(R.string.recovery_missing_points, stroke.id))
    return points
}

// ========== Row mapping (every column) ==========

private fun BackupFolder.toEntity() = Folder(
    id = id,
    title = title,
    parentFolderId = parentFolderId,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupNotebook.toEntity() = Notebook(
    id = id,
    title = title,
    openPageId = openPageId,
    pageIds = pageIds,
    parentFolderId = parentFolderId,
    defaultBackground = defaultBackground,
    defaultBackgroundType = defaultBackgroundType,
    linkedExternalUri = linkedExternalUri,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupPage.toEntity() = Page(
    id = id,
    notebookId = notebookId,
    scroll = scroll,
    background = background,
    backgroundType = backgroundType,
    parentFolderId = parentFolderId,
    linkedEventId = linkedEventId,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupDayPage.toEntity(): DayPage {
    val restoredAt = Date()
    return DayPage(
        date = date,
        pageIds = pageIds,
        openPageId = openPageId,
        createdAt = createdAt?.let { Date(it) } ?: restoredAt,
        updatedAt = updatedAt?.let { Date(it) } ?: restoredAt
    )
}

private fun BackupRecurringTaskTemplate.toEntity() = RecurringTaskTemplate(
    id = id,
    title = title,
    defaultPriority = defaultPriority,
    defaultEstimatedMinutes = defaultEstimatedMinutes,
    recurrenceType = recurrenceType,
    daysOfWeek = daysOfWeek,
    dayOfMonth = dayOfMonth,
    intervalDays = intervalDays,
    anchorDate = anchorDate,
    endDate = endDate,
    isActive = isActive,
    isHabit = isHabit,
    createdAt = createdAt,
    updatedAt = updatedAt
)

private fun BackupRecurringTaskException.toEntity() = RecurringTaskException(
    id = id,
    templateId = templateId,
    occurrenceDate = occurrenceDate,
    exceptionType = exceptionType,
    createdAt = createdAt,
    updatedAt = updatedAt
)

private fun BackupTask.toEntity() = Task(
    id = id,
    dayDate = dayDate,
    taskPageIndex = taskPageIndex,
    rowIndex = rowIndex,
    pageId = pageId,
    isCompleted = isCompleted,
    priority = priority,
    typedText = typedText,
    recognizedText = recognizedText,
    convertedText = convertedText,
    parentTaskId = parentTaskId,
    migrationCount = migrationCount,
    originalDate = originalDate,
    lastMigratedAt = lastMigratedAt,
    estimatedMinutes = estimatedMinutes,
    // v4 files carry dueDay; <= v3 files carry epoch-ms dueDate (converted in this zone)
    dueDay = dueDay ?: TaskDueDates.fromMillis(dueDate),
    reminderMinuteOfDay = reminderMinuteOfDay,
    templateId = templateId,
    syncTaskId = syncTaskId,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupTaskSyncLink.toEntity() = TaskSyncLink(
    taskId = taskId,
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
    orphanedAt = orphanedAt,
    syncedAt = syncedAt,
    // A v30 backup has no remoteParentId: the two were the same then (MIGRATION_30_31)
    remoteParentId = remoteParentId ?: syncedParentRemoteId,
    keptOnTablet = keptOnTablet,
    keptReason = keptReason,
    syncedPriority = syncedPriority,
    syncedReminder = syncedReminder
)

private fun BackupStroke.toEntity() = Stroke(
    id = id,
    pageId = pageId,
    // Unknown pen names (e.g. from a newer app) fall back to the ballpoint, as before.
    pen = runCatching { Pen.valueOf(pen) }.getOrDefault(Pen.BALLPEN),
    color = color,
    size = size,
    maxPressure = maxPressure,
    top = top,
    bottom = bottom,
    left = left,
    right = right,
    points = decodePoints(this),
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupTextAnnotation.toEntity() = TextAnnotation(
    id = id,
    pageId = pageId,
    content = content,
    spans = spans,
    sourceFormat = sourceFormat,
    sourceType = sourceType,
    sourceStrokeIds = sourceStrokeIds,
    recognitionLanguage = recognitionLanguage,
    recognitionConfidence = recognitionConfidence,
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
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupImage.toEntity() = Image(
    id = id,
    pageId = pageId,
    uri = uri,
    x = x,
    y = y,
    width = width,
    height = height,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupAttachment.toEntity() = Attachment(
    id = id,
    pageId = pageId,
    x = x,
    y = y,
    width = width,
    height = height,
    filePath = filePath,
    displayName = displayName,
    fileType = fileType,
    createdAt = Date(createdAt),
    updatedAt = Date(updatedAt)
)

private fun BackupLocalCalendar.toEntity() = LocalCalendar(
    id = id,
    name = name,
    colorHex = colorHex,
    sortOrder = sortOrder,
    isDefault = isDefault,
    createdAt = createdAt
)

private fun BackupLocalEvent.toEntity() = LocalEvent(
    id = id,
    title = title,
    dayId = dayId,
    // v1/v2 files have no end day; "" means "same as dayId" elsewhere in the app too.
    endDayId = endDayId?.takeIf { it.isNotEmpty() } ?: dayId,
    startTime = startTime,
    endTime = endTime,
    isAllDay = isAllDay,
    location = location,
    description = description,
    colorHex = colorHex,
    attendees = attendees,
    syncEnabled = syncEnabled,
    syncStatus = SyncStatus.valueOf(syncStatus),
    googleEventId = googleEventId,
    googleCalendarId = googleCalendarId,
    googleCalendarName = googleCalendarName,
    providerId = providerId,
    accountId = accountId,
    accountEmail = accountEmail,
    providerEventId = providerEventId,
    providerCalendarId = providerCalendarId,
    providerCalendarName = providerCalendarName,
    lastSyncedAt = lastSyncedAt,
    serverEtag = serverEtag,
    isReadOnly = isReadOnly,
    createdAt = createdAt,
    updatedAt = updatedAt,
    linkedMemoPageId = linkedMemoPageId,
    localCalendarId = localCalendarId
)

private fun BackupOcrPage.toEntity() = UnifiedOcrPage(
    id = id,
    sourceType = sourceType,
    sourceId = sourceId,
    pageId = pageId,
    sourceCreatedAt = sourceCreatedAt,
    sourceModifiedAt = sourceModifiedAt,
    ocrVersion = ocrVersion,
    ocrAt = ocrAt,
    status = status,
    failCount = failCount,
    lastError = lastError,
    textHash = textHash,
    semanticHash = semanticHash,
    firstIndexedAt = firstIndexedAt
)

private fun BackupOcrText.toEntity() = UnifiedOcrText(
    id = id,
    sourceType = sourceType,
    sourceId = sourceId,
    pageId = pageId,
    // Raw OCR Output
    text = text,
    textNormalized = textNormalized,
    cleanText = cleanText,
    language = language,
    wordCount = wordCount,
    confidence = confidence,
    // Semantic Bundle
    docStyle = docStyle,
    keywordsJson = keywordsJson,
    keyPhrasesJson = keyPhrasesJson,
    keySentencesJson = keySentencesJson,
    entitiesJson = entitiesJson,
    actionItemsJson = actionItemsJson,
    temporalSignalsJson = temporalSignalsJson,
    topicsJson = topicsJson,
    synopsis = synopsis,
    // Domain + Intent Classification
    domain = domain,
    domainConfidence = domainConfidence,
    intentsJson = intentsJson,
    subdomainHint = subdomainHint,
    classificationExplainJson = classificationExplainJson,
    // Source Linkage
    sourceTitle = sourceTitle,
    sourcePath = sourcePath,
    sourceDate = sourceDate,
    sourceTimestamp = sourceTimestamp,
    // Versioning
    semanticVersion = semanticVersion,
    updatedAt = updatedAt
)

private fun BackupSummary.toEntity() = SummaryCache(
    id = id,
    type = type,
    dateKey = dateKey,
    rangeStart = rangeStart,
    rangeEnd = rangeEnd,
    taskCount = taskCount,
    completedCount = completedCount,
    lastUpdatedAt = lastUpdatedAt,
    contentHash = contentHash,
    resultJson = resultJson,
    generatedAt = generatedAt,
    validHours = validHours
)
