package com.boox.day.tasks

import android.util.Log
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskInkOrigin
import com.boox.day.data.db.TaskInkSchema
import com.boox.day.data.db.decodeStrokePoints
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.data.db.isUndecodable
import com.boox.day.devicesync.HlcTimestamp
import com.boox.day.editor.utils.Pen
import com.boox.day.editor.utils.getDominantRowIndex
import java.util.Date
import java.util.UUID
import kotlin.math.abs

/**
 * This tablet's Tasks rows, as far as placing ink in them needs: the Tasks canvas height and top
 * offset of the normal view (10 rows per page), and the writing area right of the control column.
 */
data class TaskRows(
    val canvasHeight: Float,
    val topOffset: Float,
    val writingLeft: Float,
    val writingWidth: Float
) {
    val rowHeight: Float get() = (canvasHeight - topOffset).coerceAtLeast(100f) / ROWS

    fun row(rowIndex: Int): TaskInkFit.Row =
        TaskInkFit.Row(left = writingLeft, top = topOffset + rowIndex * rowHeight, width = writingWidth, height = rowHeight)

    /** The row a stroke on a task page belongs to: the one holding most of it (the app's one rule). */
    fun rowOf(stroke: Stroke): Int = getDominantRowIndex(stroke, canvasHeight, ROWS, topOffset)

    companion object {
        const val ROWS = 10
    }
}

/**
 * The one true copy of task ink (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1).
 *
 * `task_ink_origin` holds each task stroke as it was written; the `Stroke` row with the same id is
 * this tablet's fitted copy, built from it with [TaskInkFit]. This object is the only code that
 * writes the originals and the only code that builds fitted copies from them:
 *
 * - [adoptNewInk]: ink written here (the pen, eraser pieces, a stroke put back by undo or the lasso)
 *   gets its original by undoing the task's fit on this tablet.
 * - [storeRemote] / [fitTask]: ink from another tablet is stored as it arrives, then fitted here.
 * - [carry]: a moved, sorted or copied task takes its originals along to its new stroke ids.
 * - [refitAll] / [fitWaitingInk]: this tablet's rows changed, or became known for the first time.
 *
 * Nothing here runs on the pen's path. Every function is a few indexed queries when there is
 * nothing to do. Callers run it off the main thread, inside their own transaction when they have one.
 */
object TaskInkStore {
    private const val TAG = "TaskInkStore"
    private const val CHUNK = 500

    /** A fitted copy that was written: [before] null when it did not exist. */
    class Refit(val before: Stroke?, val after: Stroke)

    // ── Reading ─────────────────────────────────────────────────────────────────────────────────

    /** The task has handwriting, whether or not this tablet has placed it in a row yet. */
    fun hasInk(db: AppDatabase, task: Task): Boolean =
        task.syncTaskId?.let { db.taskInkOriginDao().taskHasInk(it) } == true

    fun hasInk(db: AppDatabase, syncTaskId: String): Boolean = db.taskInkOriginDao().taskHasInk(syncTaskId)

    /**
     * For every piece of code that asks "is this row empty?" before it writes into a row, clears
     * it or deletes it: a row whose task has handwriting is not empty, also while the ink has not
     * been placed in the row here yet (it arrived before this tablet's rows were known). Such a row
     * has no strokes to see; reusing it would overwrite the task, and deleting it would delete the
     * task on every tablet. One indexed lookup, and only for rows that carry a task id.
     */
    fun rowHoldsInk(task: Task): Boolean {
        val syncTaskId = task.syncTaskId ?: return false
        return AppDatabase.openOrNull()?.taskInkOriginDao()?.taskHasInk(syncTaskId) == true
    }

    /** The id a task gets when it first needs one (the rule Multi-Device Sync uses too). */
    fun newSyncTaskId(task: Task): String =
        task.templateId?.let { "rec:$it:${task.dayDate}" } ?: UUID.randomUUID().toString()

    // ── Ink written on this tablet ──────────────────────────────────────────────────────────────

    /** Ink that has no original yet, with the original it would get. [origin]'s task id is blank when [task] has none. */
    class NewInk(val task: Task, val origin: TaskInkOrigin)

    /**
     * Every stroke on a task page that has no original, with the original it should get: the stroke
     * taken back through its task's fit on this tablet, into the task's ink space. A task with no
     * ink yet takes this tablet's row box as its own, so its ink is kept exactly where it was
     * written. Nothing is written here.
     *
     * [rows] must be the rows the strokes were placed with. Days on full screen pages are left for
     * later ([isDayReflowed]).
     */
    fun newInk(
        db: AppDatabase,
        rows: TaskRows,
        isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }
    ): List<NewInk> {
        val origins = db.taskInkOriginDao()
        val newIds = origins.getTaskStrokeIdsWithoutOrigin()
        if (newIds.isEmpty()) return emptyList()
        val taskDao = db.taskDao()
        val found = mutableListOf<NewInk>()
        val strokes = db.strokeDao().getByIds(newIds).filter { !it.isUndecodable && it.points.isNotEmpty() }
        for ((pageId, pageStrokes) in strokes.groupBy { it.pageId }) {
            val pageTasks = taskDao.getTasksForPageId(pageId)
            val day = pageTasks.firstOrNull()?.dayDate ?: continue
            if (isDayReflowed(day)) continue
            val taskOfRow = pageTasks.associateBy { it.rowIndex }
            for ((rowIndex, rowStrokes) in pageStrokes.groupBy { rows.rowOf(it) }) {
                val task = taskOfRow[rowIndex] ?: continue
                val known = task.syncTaskId?.let { origins.getForTask(it) }.orEmpty()
                val row = rows.row(rowIndex)
                // The fit the ink on screen was built with; a task with no ink yet is written in this row's box
                val box = boxOf(known) ?: Box(rows.writingWidth, rows.rowHeight)
                val scale = known.firstNotNullOfOrNull { it.fittedScale }
                    ?: fitOf(known, row)?.scale
                    ?: 1f
                val fit = TaskInkFit.Fit(scale, row)
                for (stroke in rowStrokes) {
                    found += NewInk(task, originOf(stroke, task.syncTaskId.orEmpty(), fit, box) ?: continue)
                }
            }
        }
        return found
    }

    /**
     * Gives every stroke on a task page that has no original one ([newInk]) and stores it. A row
     * with ink gets a `syncTaskId` if it has none. Returns the number of strokes adopted.
     */
    fun adoptNewInk(
        db: AppDatabase,
        rows: TaskRows,
        localDeviceId: String,
        isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }
    ): Int {
        val origins = db.taskInkOriginDao()
        // A task cleared or deleted here leaves no originals behind; ink still in its row is new ink of that row
        origins.deleteWithoutTask()
        if (origins.getTaskStrokeIdsWithoutOrigin().isEmpty()) return 0
        TaskInkSchema.createTriggers(db.openHelper.writableDatabase)
        return db.runInTransaction<Int> {
            val taskDao = db.taskDao()
            val syncDao = db.deviceSyncDao()
            val idOfTask = HashMap<String, String>()
            val found = newInk(db, rows, isDayReflowed)
            for (ink in found) {
                val syncTaskId = idOfTask.getOrPut(ink.task.id) {
                    ink.task.syncTaskId ?: newSyncTaskId(ink.task).also { taskDao.setSyncTaskId(ink.task.id, it) }
                }
                // A stroke sync already knows (ink from an older build) keeps where it came from
                val meta = syncDao.getMeta(DeviceSyncEntityType.STROKE, ink.origin.strokeId)
                origins.upsert(
                    ink.origin.copy(
                        syncTaskId = syncTaskId,
                        originDeviceId = meta?.originDeviceId ?: localDeviceId,
                        hlc = meta?.lastHlc.orEmpty()
                    )
                )
            }
            found.size
        }
    }

    private fun originOf(stroke: Stroke, syncTaskId: String, fit: TaskInkFit.Fit, box: Box): TaskInkOrigin? {
        val inkPoints = stroke.points.map { fit.toInk(it, box.height) }
        val blob = runCatching { encodeStrokePoints(inkPoints) }.getOrElse {
            Log.w(TAG, "A task stroke could not be stored as an original: ${it.javaClass.simpleName}")
            return null
        }
        return TaskInkOrigin(
            strokeId = stroke.id,
            syncTaskId = syncTaskId,
            points = blob,
            size = fit.inkSize(stroke.size),
            frameWidth = box.width,
            frameHeight = box.height,
            originDeviceId = "",
            hlc = "",
            pen = stroke.pen.name,
            color = stroke.color,
            maxPressure = stroke.maxPressure,
            top = fit.inkY(stroke.top, box.height),
            bottom = fit.inkY(stroke.bottom, box.height),
            left = fit.inkX(stroke.left),
            right = fit.inkX(stroke.right),
            createdAt = stroke.createdAt.time,
            fittedScale = fit.scale
        )
    }

    // ── Ink from another tablet, or from a backup ───────────────────────────────────────────────

    /**
     * Stores a stroke as another tablet sent it. [frameLeft]/[frameTop] say where the sender's
     * points start: 0/0 for an original (the bytes are kept as they are), the row's place on the
     * sender's page for a payload of an older build (the points are moved into the row's box once).
     * The fitted copy is built by [fitTask].
     */
    fun storeRemote(
        db: AppDatabase,
        strokeId: String,
        syncTaskId: String,
        sb1: ByteArray,
        points: List<StrokePoint>,
        size: Float,
        pen: String,
        color: Int,
        maxPressure: Int,
        top: Float,
        bottom: Float,
        left: Float,
        right: Float,
        frameLeft: Float,
        frameTop: Float,
        frameWidth: Float,
        frameHeight: Float,
        createdAt: Long,
        originDeviceId: String,
        hlc: String
    ): Boolean {
        val isOriginal = frameLeft == 0f && frameTop == 0f
        val blob = if (isOriginal) sb1 else runCatching {
            encodeStrokePoints(
                points.map { it.copy(x = TaskInkFit.storable(it.x - frameLeft), y = TaskInkFit.storable(it.y - frameTop)) }
            )
        }.getOrElse { return false }
        TaskInkSchema.createTriggers(db.openHelper.writableDatabase)
        val origins = db.taskInkOriginDao()
        origins.upsert(
            TaskInkOrigin(
                strokeId = strokeId,
                syncTaskId = syncTaskId,
                points = blob,
                size = size,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                originDeviceId = originDeviceId,
                hlc = hlc,
                pen = pen,
                color = color,
                maxPressure = maxPressure,
                top = top - frameTop,
                bottom = bottom - frameTop,
                left = left - frameLeft,
                right = right - frameLeft,
                createdAt = createdAt,
                // Stays what it was until fitTask builds the copy again
                fittedScale = origins.get(strokeId)?.fittedScale
            )
        )
        return true
    }

    /**
     * Builds this tablet's fitted copies of one task from its originals: creates the missing
     * `Stroke` rows and moves the ones that are not where the fit puts them (same ids, no delete).
     * Nothing is written for a copy that is already right, so on the tablet that wrote the ink this
     * changes nothing. Returns what was written, for the caller's caches.
     */
    fun fitTask(db: AppDatabase, rows: TaskRows, syncTaskId: String, now: Date = Date()): List<Refit> {
        val origins = db.taskInkOriginDao()
        val ink = origins.getForTask(syncTaskId)
        if (ink.isEmpty()) return emptyList()
        val task = db.taskDao().getBySyncTaskId(syncTaskId) ?: return emptyList()
        if (PagePersistenceGate.isDeleting(task.pageId)) return emptyList()
        val fit = fitOf(ink, rows.row(task.rowIndex)) ?: return emptyList()
        val strokeDao = db.strokeDao()
        val existing = strokeDao.getByIds(ink.map { it.strokeId }).associateBy { it.id }
        val written = mutableListOf<Refit>()
        val fittedIds = mutableListOf<String>()
        // No stroke is written to a page that is being deleted
        PagePersistenceGate.withWrite(task.pageId) {
        for (origin in ink) {
            val points = runCatching { decodeStrokePoints(origin.points) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val before = existing[origin.strokeId]
            if (before?.isUndecodable == true) continue
            val after = Stroke(
                id = origin.strokeId,
                size = fit.rowSize(origin.size),
                pen = Pen.fromString(origin.pen),
                color = origin.color,
                maxPressure = origin.maxPressure,
                top = fit.rowY(origin.top, origin.frameHeight),
                bottom = fit.rowY(origin.bottom, origin.frameHeight),
                left = fit.rowX(origin.left),
                right = fit.rowX(origin.right),
                points = points.map { fit.toRow(it, origin.frameHeight) },
                pageId = task.pageId,
                createdAt = Date(origin.createdAt),
                updatedAt = now
            )
            fittedIds += origin.strokeId
            if (before != null && sameInk(before, after)) continue
            if (before != null) strokeDao.update(after) else strokeDao.create(after)
            written += Refit(before, after)
        }
        fittedIds.chunked(CHUNK).forEach { origins.setFittedScale(it, fit.scale) }
        } ?: return emptyList()
        return written
    }

    /** Fits the ink that arrived before this tablet's rows were known. */
    fun fitWaitingInk(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }): List<Refit> {
        val waiting = db.taskInkOriginDao().getTasksWithUnfittedInk()
        if (waiting.isEmpty()) return emptyList()
        return db.runInTransaction<List<Refit>> { waiting.flatMap { fitUnlessReflowed(db, rows, it, isDayReflowed) } }
    }

    /** Fits every task's ink again: this tablet's rows changed. */
    fun refitAll(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }): List<Refit> {
        val tasks = db.taskInkOriginDao().getTasksWithInk()
        if (tasks.isEmpty()) return emptyList()
        return db.runInTransaction<List<Refit>> { tasks.flatMap { fitUnlessReflowed(db, rows, it, isDayReflowed) } }
    }

    private fun fitUnlessReflowed(db: AppDatabase, rows: TaskRows, syncTaskId: String, isDayReflowed: (String) -> Boolean): List<Refit> {
        val day = db.taskDao().getBySyncTaskId(syncTaskId)?.dayDate ?: return emptyList()
        return if (isDayReflowed(day)) emptyList() else fitTask(db, rows, syncTaskId)
    }

    /**
     * A check for debug builds: the fitted copies that are not where their original and the task's
     * fit put them. Every path that moves task ink is meant to go through this object or to shift
     * a whole task by rows; a count above zero means one did not. Days on full screen pages are
     * skipped (their rows are elsewhere for now).
     */
    fun countDrifted(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }): Int {
        val origins = db.taskInkOriginDao()
        var drifted = 0
        for (syncTaskId in origins.getTasksWithInk()) {
            val task = db.taskDao().getBySyncTaskId(syncTaskId) ?: continue
            if (isDayReflowed(task.dayDate)) continue
            val ink = origins.getForTask(syncTaskId).filter { it.fittedScale != null }
            if (ink.isEmpty()) continue
            val shown = db.strokeDao().getByIds(ink.map { it.strokeId }).associateBy { it.id }
            val row = rows.row(task.rowIndex)
            for (origin in ink) {
                val stroke = shown[origin.strokeId] ?: continue
                val points = runCatching { decodeStrokePoints(origin.points) }.getOrNull() ?: continue
                val fit = TaskInkFit.Fit(origin.fittedScale!!, row)
                val expected = stroke.copy(points = points.map { fit.toRow(it, origin.frameHeight) }, size = fit.rowSize(origin.size))
                if (!sameInk(stroke, expected)) drifted++
            }
        }
        return drifted
    }

    // ── A task changes rows, or is copied ───────────────────────────────────────────────────────

    /**
     * A move, sort or copy makes new strokes from a task's strokes ([oldToNew], old id to new id):
     * each new stroke takes the original of the stroke it was made from, unchanged. Call it before
     * the old strokes are deleted. [toSyncTaskId]: the copy's task, when the ink is copied to
     * another task; null when the task itself moves.
     */
    fun carry(db: AppDatabase, oldToNew: List<Pair<String, String>>, toSyncTaskId: String? = null) {
        if (oldToNew.isEmpty()) return
        val origins = db.taskInkOriginDao()
        val known = oldToNew.map { it.first }.chunked(CHUNK).flatMap { origins.getByIds(it) }.associateBy { it.strokeId }
        if (known.isEmpty()) return
        TaskInkSchema.createTriggers(db.openHelper.writableDatabase)
        origins.upsertAll(
            oldToNew.mapNotNull { (old, new) ->
                // A new stroke id has not been sent yet, whoever wrote the ink
                known[old]?.copy(strokeId = new, syncTaskId = toSyncTaskId ?: known.getValue(old).syncTaskId, hlc = "")
            }
        )
    }

    /** The task is gone: its originals go, and the ids of its strokes are returned for the caller to delete. */
    fun removeTask(db: AppDatabase, syncTaskId: String): List<String> {
        val origins = db.taskInkOriginDao()
        val ids = origins.getForTask(syncTaskId).map { it.strokeId }
        if (ids.isNotEmpty()) origins.deleteForTask(syncTaskId)
        return ids
    }

    // ── The fit of a task on this tablet ────────────────────────────────────────────────────────

    private class Box(val width: Float, val height: Float)

    /**
     * The row box a task was written in: the box of its earliest stroke. Two tablets that both
     * wrote a task's first ink while offline agree on it once they have each other's strokes.
     */
    private fun boxOf(ink: List<TaskInkOrigin>): Box? =
        ink.minWithOrNull(
            Comparator<TaskInkOrigin> { a, b ->
                // Ink not sent yet has no sync time: it sorts after everything that has one
                if (a.hlc.isEmpty() != b.hlc.isEmpty()) return@Comparator if (a.hlc.isEmpty()) 1 else -1
                HlcTimestamp.compareRaw(a.hlc, b.hlc)
            }.thenBy { it.strokeId }
        )?.let { Box(it.frameWidth, it.frameHeight) }

    private fun fitOf(ink: List<TaskInkOrigin>, row: TaskInkFit.Row): TaskInkFit.Fit? {
        val box = boxOf(ink) ?: return null
        return TaskInkFit.fit(
            ink.map { TaskInkFit.Extent(right = it.right, top = it.top, bottom = it.bottom, boxHeight = it.frameHeight) },
            box.width, box.height, row
        )
    }

    /** The fitted copy is where the fit puts it (points are stored to a hundredth of a pixel). */
    private fun sameInk(a: Stroke, b: Stroke): Boolean {
        if (a.pageId != b.pageId || a.points.size != b.points.size || abs(a.size - b.size) > 0.001f) return false
        for (i in a.points.indices) {
            if (abs(a.points[i].x - b.points[i].x) > SAME_POINT_PX || abs(a.points[i].y - b.points[i].y) > SAME_POINT_PX) return false
        }
        return true
    }

    private const val SAME_POINT_PX = 0.011f
}
