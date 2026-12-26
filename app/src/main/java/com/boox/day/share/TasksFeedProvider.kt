package com.boox.day.share

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.KvProxy
import com.boox.day.editor.utils.calculateRowBounds
import com.boox.day.editor.utils.hasIntentionalInk
import com.boox.day.tasks.TaskPagination
import java.time.LocalDate

/**
 * Read-only feed of BooxDay tasks for other apps on the device (launchers, widgets,
 * assistants). Off by default (Decision D1 / D9): external apps receive an empty cursor until
 * enabled in Settings → Preferences → Tasks feed for other apps. Internal callers
 * ([com.boox.day.today.DayDigestLoader]) query [TasksFeedQuery] directly so sleep screen and
 * daily notes always work regardless of the external toggle.
 *
 *   content://com.boox.day.tasks/due    open tasks due today or overdue
 *   content://com.boox.day.tasks/today  every task with content on today's page
 *   content://com.boox.day.tasks/open   all open tasks with content (newest day first)
 *
 * Optional query parameter `limit` (1..200, default 50). Columns: see [TasksFeedContract].
 */
class TasksFeedProvider : ContentProvider() {

    private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(TasksFeedContract.AUTHORITY, TasksFeedContract.PATH_DUE, DUE)
        addURI(TasksFeedContract.AUTHORITY, TasksFeedContract.PATH_TODAY, TODAY)
        addURI(TasksFeedContract.AUTHORITY, TasksFeedContract.PATH_OPEN, OPEN)
    }

    // Opening the database here would slow app start-up; it is opened on first query.
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val match = matcher.match(uri)
        if (match == UriMatcher.NO_MATCH) return null
        val context = context ?: return null
        val out = MatrixCursor(TasksFeedContract.COLUMNS)
        out.setNotificationUri(context.contentResolver, TasksFeedContract.BASE_URI)

        if (!isExternalFeedEnabled(context)) {
            return out
        }

        val limit = uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 200) ?: 50
        val today = LocalDate.now().toString()
        // /today?day=yyyy-MM-dd: another day's tasks
        val day = uri.getQueryParameter("day")?.takeIf { runCatching { LocalDate.parse(it) }.isSuccess } ?: today
        val mode = when (match) {
            DUE -> TasksFeedQuery.Mode.DUE
            TODAY -> TasksFeedQuery.Mode.TODAY
            else -> TasksFeedQuery.Mode.OPEN
        }

        val rows = TasksFeedQuery.query(context, mode = mode, day = day, today = today, limit = limit)
        rows.forEachIndexed { idx, row ->
            out.addRow(arrayOf<Any?>(
                idx.toLong(),
                row.taskId,
                row.title,
                if (row.handwrittenOnly) 1 else 0,
                row.dayDate,
                row.dueDay,
                if (row.completed) 1 else 0,
                row.priority,
                if (row.overdue) 1 else 0,
                row.parentTaskId,
                row.updatedAt,
            ))
        }
        return out
    }

    override fun getType(uri: Uri): String? =
        if (matcher.match(uri) == UriMatcher.NO_MATCH) null
        else "vnd.android.cursor.dir/vnd.com.boox.day.task"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw readOnly()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw readOnly()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw readOnly()

    private fun readOnly() = UnsupportedOperationException("The BooxDay tasks feed is read-only")

    companion object {
        private const val DUE = 1
        private const val TODAY = 2
        private const val OPEN = 3

        /**
         * Reads the opt-in external feed toggle safely in both warm and cold ContentProvider processes.
         * When [GlobalAppSettings.loaded] is false (cold process), reads directly from Room KV storage.
         */
        fun isExternalFeedEnabled(context: Context): Boolean {
            if (GlobalAppSettings.loaded) {
                return GlobalAppSettings.current.tasksFeedEnabled
            }
            return runCatching {
                KvProxy(context.applicationContext).get(APP_SETTINGS_KEY, AppSettings.serializer())?.tasksFeedEnabled
            }.getOrNull() ?: false
        }
    }
}

/**
 * Shared task query used by both [TasksFeedProvider] (gated, capped) and internal
 * [com.boox.day.today.DayDigestLoader] (always allowed, uncapped) so both apply the exact same
 * handwritten-row rule ([HandwrittenRows]).
 */
internal object TasksFeedQuery {
    val HANDWRITTEN: String get() = uiText(R.string.label_handwritten_task)

    // Same "slot has content" rule BooxDay uses for its own task counts.
    private const val HAS_CONTENT = "(isCompleted = 1 OR priority != '' OR typedText IS NOT NULL OR convertedText IS NOT NULL " +
        "OR (recognizedText IS NOT NULL AND recognizedText != '') OR parentTaskId IS NOT NULL OR dueDay IS NOT NULL)"

    // Handwriting that arrived from another tablet before this tablet's Tasks rows were ever laid
    // out: kept as written (task_ink_origin), not placed in the row yet, so there are no strokes to find.
    private const val INK_WAITS = "(syncTaskId IS NOT NULL AND EXISTS (SELECT 1 FROM task_ink_origin " +
        "WHERE task_ink_origin.syncTaskId = task.syncTaskId AND task_ink_origin.fittedScale IS NULL))"

    enum class Mode { DUE, TODAY, OPEN }

    data class Row(
        val taskId: String,
        val title: String,
        val fullText: String?,
        val handwrittenOnly: Boolean,
        val dayDate: String,
        val dueDay: String?,
        val completed: Boolean,
        val priority: String,
        val overdue: Boolean,
        val parentTaskId: String?,
        val updatedAt: Long?,
        val syncTaskId: String? = null, // Internal identity only. Not part of the public cursor.
    )

    fun query(
        context: Context,
        mode: Mode,
        day: String = LocalDate.now().toString(),
        today: String = LocalDate.now().toString(),
        limit: Int? = null,
    ): List<Row> {
        val where = when (mode) {
            Mode.DUE -> "isCompleted = 0 AND dueDay IS NOT NULL AND dueDay <= ?"
            Mode.TODAY -> "dayDate = ?"
            Mode.OPEN -> "isCompleted = 0"
        }
        val order = when (mode) {
            Mode.DUE -> "dueDay ASC, dayDate ASC, taskPageIndex ASC, rowIndex ASC"
            Mode.TODAY -> "taskPageIndex ASC, rowIndex ASC"
            Mode.OPEN -> "dayDate DESC, taskPageIndex ASC, rowIndex ASC"
        }
        val args: Array<Any> = when (mode) {
            Mode.OPEN -> emptyArray()
            Mode.TODAY -> arrayOf(day)
            Mode.DUE -> arrayOf(today)
        }
        val sql = """
            SELECT id, typedText, convertedText, recognizedText, dayDate, dueDay,
                   isCompleted, priority, parentTaskId, updatedAt,
                   $HAS_CONTENT AS hasContent, pageId, rowIndex,
                   $INK_WAITS AS inkWaits, syncTaskId
            FROM task
            WHERE $where AND ($HAS_CONTENT OR $INK_WAITS OR EXISTS (SELECT 1 FROM stroke WHERE stroke.pageId = task.pageId))
            ORDER BY $order
        """.trimIndent()

        val out = mutableListOf<Row>()
        val db = AppDatabase.getDatabase(context).openHelper.readableDatabase
        val handwriting = HandwrittenRows(context, db)
        db.query(SimpleSQLiteQuery(sql, args)).use { c ->
            while ((limit == null || out.size < limit) && c.moveToNext()) {
                // A row with nothing typed is a task when it holds handwriting: ink in the row, or
                // handwriting from another tablet that is not placed in the row here yet
                if (c.getInt(10) == 0 && c.getInt(13) == 0 &&
                    !handwriting.inRow(c.getString(11), c.getString(4), c.getInt(12))
                ) continue
                val full = listOf(c.getString(2), c.getString(1), c.getString(3))
                    .firstOrNull { !it.isNullOrBlank() }?.trim()
                val title = full?.lineSequence()?.first()?.take(300) ?: HANDWRITTEN
                val dueDay = c.getString(5)
                val completed = c.getInt(6) != 0
                out += Row(
                    taskId = c.getString(0),
                    title = title,
                    fullText = full,
                    handwrittenOnly = full == null,
                    dayDate = c.getString(4),
                    dueDay = dueDay,
                    completed = completed,
                    priority = c.getString(7).orEmpty(),
                    overdue = !completed && dueDay != null && dueDay < today,
                    parentTaskId = c.getString(8),
                    updatedAt = if (c.isNull(9)) null else c.getLong(9),
                    syncTaskId = c.getString(14),
                )
            }
        }
        return out
    }
}

/**
 * Tasks rows holding intentional handwriting (hasIntentionalInk, the rule the app uses for a row's
 * content), on the row geometry the stored Tasks ink belongs to (TasksInkLayout). Reads each page's
 * stroke bounds once, never the points. No geometry yet (Tasks never shown): no row counts as handwritten.
 * Also used by task sync (tasksync/TaskSyncScanner), which checks [known] first.
 */
internal class HandwrittenRows(context: Context, private val db: SupportSQLiteDatabase) {
    private val settings = GlobalAppSettings.current.takeIf { it.tasksInkCanvasHeight > 0f }
        ?: runCatching { KvProxy(context).get(APP_SETTINGS_KEY, AppSettings.serializer()) }.getOrNull()
    private val canvasHeight = settings?.tasksInkCanvasHeight ?: 0f
    private val topOffset = settings?.tasksInkTopOffset ?: 0f
    private val inkByPage = HashMap<String, List<FloatArray>>()

    /** False until Tasks has been shown once: then [inRow] can't tell and says false. */
    val known: Boolean get() = canvasHeight > topOffset

    fun inRow(pageId: String, day: String, rowIndex: Int): Boolean {
        if (canvasHeight <= topOffset) return false
        // Full screen Tasks (Oct 2026): the day full screen shows is on pages of more rows of the same height
        val rows = TaskPagination.rowsPerPage(day)
        if (rowIndex !in 0 until rows) return false
        val bounds = calculateRowBounds(rowIndex, TaskPagination.rowsHeight(canvasHeight, rows, topOffset), rows, topOffset)
        val ink = inkByPage.getOrPut(pageId) {
            db.query("SELECT top, bottom FROM stroke WHERE pageId = ?", arrayOf(pageId)).use { c ->
                List(c.count) { c.moveToNext(); floatArrayOf(c.getFloat(0), c.getFloat(1)) }
            }
        }
        return hasIntentionalInk(ink, bounds, { it[0] }, { it[1] })
    }
}
