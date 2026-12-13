package com.boox.day.tasks

import com.boox.day.diagnostics.Log
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskInkOrigin
import com.boox.day.data.db.TaskInkRemoved
import com.boox.day.data.db.TaskInkSchema
import com.boox.day.data.db.decodeStrokePoints
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.data.db.isUndecodable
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
 *   gets its original by undoing the task's fit on this tablet. A copy this tablet holds of a
 *   stroke another tablet wrote is never taken for an original.
 * - [storeRemote] / [fitTask]: ink from another tablet is stored as it arrives, then fitted here.
 * - [carry]: a moved, sorted or copied task takes its originals along to its new stroke ids.
 * - [refitAll] / [fitWaitingInk]: this tablet's rows changed, or became known for the first time.
 *
 * Nothing here runs on the pen's path. Every function is a few indexed queries when there is
 * nothing to do. Callers run it off the main thread.
 *
 * Locks: a fitted copy is written with the page's lock taken first and the database transaction
 * inside it ([fitTask]), the order the editor saves pen strokes in. A caller that already holds a
 * transaction must be the app's one page writer (sync's applier is), or the two could wait for
 * each other.
 */
object TaskInkStore {
    private const val TAG = "TaskInkStore"
    private const val CHUNK = 500

    /** How long a removed original is kept for the strokes that replace it ([TaskInkRemoved]). */
    private const val REMOVED_KEPT_MS = 30L * 24 * 60 * 60 * 1000

    /** Strokes removed within this time of the last one went with it (the trigger's clock counts seconds). */
    private const val REMOVED_TOGETHER_MS = 3_000L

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
     * later ([isDayReflowed], and any page of more than ten rows: its rows are laid out differently).
     */
    fun newInk(
        db: AppDatabase,
        rows: TaskRows,
        isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }
    ): List<NewInk> = findNewInk(db, rows, isDayReflowed)

    private fun findNewInk(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean): List<NewInk> {
        val origins = db.taskInkOriginDao()
        val newIds = origins.getTaskStrokeIdsWithoutOrigin()
        if (newIds.isEmpty()) return emptyList()
        val taskDao = db.taskDao()
        val found = mutableListOf<NewInk>()
        val strokes = newIds.chunked(CHUNK).flatMap { db.strokeDao().getByIds(it) }
            .filter { !it.isUndecodable && it.points.isNotEmpty() }
        val removedById = newIds.chunked(CHUNK).flatMap { origins.getRemovedByIds(it) }.associateBy { it.strokeId }
        for ((pageId, pageStrokes) in strokes.groupBy { it.pageId }) {
            val pageTasks = taskDao.getTasksForPageId(pageId)
            val day = pageTasks.firstOrNull()?.dayDate ?: continue
            if (isDayReflowed(day) || pageTasks.any { it.rowIndex >= TaskRows.ROWS }) continue
            val taskOfRow = pageTasks.associateBy { it.rowIndex }
            for ((rowIndex, rowStrokes) in pageStrokes.groupBy { rows.rowOf(it) }) {
                val task = taskOfRow[rowIndex] ?: continue
                val row = rows.row(rowIndex)
                val known = task.syncTaskId?.let { origins.getForTask(it) }.orEmpty()
                // Every stroke of the task was just replaced (the eraser on its only stroke, the
                // lasso, undo): what was removed still says which box its ink is in and at what
                // scale it is shown here. Without it the new strokes would be taken as written at
                // this size, and the task would shrink for good on the tablet that wrote it.
                val reference = known.ifEmpty { task.syncTaskId?.let { lastRemoved(origins.getRemovedForTask(it)) }.orEmpty() }
                // A task with no ink at all is written in this row's box
                val box = boxOf(reference) ?: Box(rows.writingWidth, rows.rowHeight)
                val scale = reference.firstNotNullOfOrNull { it.fittedScale }
                    ?: fitOf(reference, row)?.scale
                    ?: 1f
                val fit = TaskInkFit.Fit(scale, row)
                for (stroke in rowStrokes) {
                    // A stroke that is back as it was (undo) gets its original back byte for byte
                    val origin = removedById[stroke.id]?.let { unchanged(stroke, it, row) }
                        ?: originOf(stroke, fit, box)
                        ?: continue
                    found += NewInk(task, origin.copy(syncTaskId = task.syncTaskId.orEmpty()))
                }
            }
        }
        return found
    }

    /** The task's ink as it was when its last strokes went (what was removed earlier may be from another fit). */
    private fun lastRemoved(removed: List<TaskInkRemoved>): List<TaskInkOrigin> {
        val last = removed.maxOfOrNull { it.removedAt } ?: return emptyList()
        return removed.filter { last - it.removedAt <= REMOVED_TOGETHER_MS }.map { it.toOrigin() }
    }

    /** [removed]'s original, when [stroke] is its fitted copy again, unchanged. */
    private fun unchanged(stroke: Stroke, removed: TaskInkRemoved, row: TaskInkFit.Row): TaskInkOrigin? {
        if (removed.strokeId != stroke.id) return null
        val scale = removed.fittedScale ?: return null
        val points = runCatching { decodeStrokePoints(removed.points) }.getOrNull() ?: return null
        val fit = TaskInkFit.Fit(scale, row)
        val asFitted = stroke.copy(
            size = fit.rowSize(removed.size),
            pen = Pen.fromString(removed.pen),
            color = removed.color,
            maxPressure = removed.maxPressure,
            points = points.map { fit.toRow(it, removed.frameHeight) }
        )
        return if (sameInk(stroke, asFitted)) removed.toOrigin() else null
    }

    /**
     * Gives every stroke on a task page that has no original one ([newInk]) and stores it, not
     * sent yet. A row with ink gets a `syncTaskId` if it has none. Returns the number of strokes
     * adopted.
     *
     * A stroke sync knows as written by another tablet is left alone: it is this tablet's fitted
     * copy of that stroke, kept from a build before originals. It stays as it is shown and is
     * never sent; the writer's original takes its place when it arrives (DeviceSyncApplier). A
     * stroke this tablet wrote and an older build sent is adopted and sent once more, as written.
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
        origins.pruneRemoved(System.currentTimeMillis() - REMOVED_KEPT_MS)
        if (origins.getTaskStrokeIdsWithoutOrigin().isEmpty()) return 0
        TaskInkSchema.createTriggers(db.openHelper.writableDatabase)
        return db.runInTransaction<Int> {
            val taskDao = db.taskDao()
            val syncDao = db.deviceSyncDao()
            val idOfTask = HashMap<String, String>()
            val found = findNewInk(db, rows, isDayReflowed)
            var adopted = 0
            for (ink in found) {
                val strokeId = ink.origin.strokeId
                val meta = syncDao.getMeta(DeviceSyncEntityType.STROKE, strokeId)
                if (meta != null && meta.originDeviceId != localDeviceId) {
                    // Deleted here and put back (undo, the lasso) since sync last looked: it is this tablet's ink now
                    val putBackHere = syncDao.getTombstone(DeviceSyncEntityType.STROKE, strokeId)?.deletedHlc?.isEmpty() == true
                    if (!putBackHere) continue
                }
                val syncTaskId = idOfTask.getOrPut(ink.task.id) {
                    ink.task.syncTaskId ?: newSyncTaskId(ink.task).also { taskDao.setSyncTaskId(ink.task.id, it) }
                }
                origins.upsert(
                    ink.origin.copy(
                        syncTaskId = syncTaskId,
                        originDeviceId = ink.origin.originDeviceId.ifEmpty { localDeviceId },
                        hlc = ""
                    )
                )
                adopted++
            }
            adopted
        }
    }

    private fun originOf(stroke: Stroke, fit: TaskInkFit.Fit, box: Box): TaskInkOrigin? {
        val inkPoints = stroke.points.map { fit.toInk(it, box.height) }
        val blob = runCatching { encodeStrokePoints(inkPoints) }.getOrElse {
            Log.w(TAG, "A task stroke could not be stored as an original: ${it.javaClass.simpleName}")
            return null
        }
        return TaskInkOrigin(
            strokeId = stroke.id,
            syncTaskId = "",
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
                // Stays what it was until fitTask builds the copy again; a stroke that now belongs
                // to another task has no copy in that task's row yet
                fittedScale = origins.get(strokeId)?.takeIf { it.syncTaskId == syncTaskId }?.fittedScale
            )
        )
        return true
    }

    /**
     * Builds this tablet's fitted copies of one task from its originals: creates the missing
     * `Stroke` rows and moves the ones that are not where the fit puts them (same ids, no delete).
     * Nothing is written for a copy that is already right, so on the tablet that wrote the ink this
     * changes nothing. Returns what was written, for the caller's caches.
     *
     * The page's lock is taken first and the transaction inside it (see the class comment); the
     * task's ink is read inside both, so a stroke the pen erases meanwhile is not put back.
     */
    fun fitTask(db: AppDatabase, rows: TaskRows, syncTaskId: String, now: Date = Date()): List<Refit> {
        if (!db.taskInkOriginDao().taskHasInk(syncTaskId)) return emptyList()
        val pageId = db.taskDao().getBySyncTaskId(syncTaskId)?.pageId ?: return emptyList()
        // No stroke is written to a page that is being deleted
        return PagePersistenceGate.withWrite(pageId) {
            db.runInTransaction<List<Refit>> { fitTaskOnPage(db, rows, syncTaskId, pageId, now) }
        } ?: emptyList()
    }

    private fun fitTaskOnPage(db: AppDatabase, rows: TaskRows, syncTaskId: String, pageId: String, now: Date): List<Refit> {
        val origins = db.taskInkOriginDao()
        val taskDao = db.taskDao()
        val task = taskDao.getBySyncTaskId(syncTaskId)?.takeIf { it.pageId == pageId } ?: return emptyList()
        val ink = origins.getForTask(syncTaskId)
        val fit = fitOf(ink, rows.row(task.rowIndex)) ?: return emptyList()
        val strokeDao = db.strokeDao()
        val existing = ink.map { it.strokeId }.chunked(CHUNK).flatMap { strokeDao.getByIds(it) }.associateBy { it.id }
        val isTaskPage = HashMap<String, Boolean>()
        val written = mutableListOf<Refit>()
        val fittedIds = mutableListOf<String>()
        for (origin in ink) {
            val points = runCatching { decodeStrokePoints(origin.points) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val before = existing[origin.strokeId]
            if (before?.isUndecodable == true) continue
            // A stroke with this id on a page that is not a Tasks page is someone else's ink (a
            // damaged backup could say so): it is never moved
            if (before != null && before.pageId != pageId &&
                !isTaskPage.getOrPut(before.pageId) { taskDao.getTasksForPageId(before.pageId).isNotEmpty() }
            ) continue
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
                pageId = pageId,
                createdAt = Date(origin.createdAt),
                updatedAt = now
            )
            fittedIds += origin.strokeId
            if (before != null && sameInk(before, after)) continue
            if (before != null) strokeDao.update(after) else strokeDao.create(after)
            written += Refit(before, after)
        }
        fittedIds.chunked(CHUNK).forEach { origins.setFittedScale(it, fit.scale) }
        return written
    }

    /** Fits the ink that arrived before this tablet's rows were known. */
    fun fitWaitingInk(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }): List<Refit> =
        db.taskInkOriginDao().getTasksWithUnfittedInk().flatMap { fitUnlessReflowed(db, rows, it, isDayReflowed) }

    /** Fits every task's ink again: this tablet's rows changed. */
    fun refitAll(db: AppDatabase, rows: TaskRows, isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) }): List<Refit> =
        db.taskInkOriginDao().getTasksWithInk().flatMap { fitUnlessReflowed(db, rows, it, isDayReflowed) }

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
                if (!samePlace(stroke, expected)) drifted++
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
        origins.deleteRemovedForTask(syncTaskId)
        return ids
    }

    // ── The fit of a task on this tablet ────────────────────────────────────────────────────────

    private class Box(val width: Float, val height: Float)

    /**
     * The row box a task was written in: the box of its earliest stroke, by the time it was
     * written. That time is the stroke's own and travels with it, so every tablet picks the same
     * box, and a move, a sort, a copy or a restore (which give strokes new ids and send them
     * again) does not change the pick.
     */
    private fun boxOf(ink: List<TaskInkOrigin>): Box? =
        ink.minWithOrNull(compareBy<TaskInkOrigin> { it.createdAt }.thenBy { it.frameHeight }.thenBy { it.frameWidth })
            ?.let { Box(it.frameWidth, it.frameHeight) }

    private fun fitOf(ink: List<TaskInkOrigin>, row: TaskInkFit.Row): TaskInkFit.Fit? {
        val box = boxOf(ink) ?: return null
        return TaskInkFit.fit(
            ink.map { TaskInkFit.Extent(right = it.right, top = it.top, bottom = it.bottom, boxHeight = it.frameHeight) },
            box.width, box.height, row
        )
    }

    /** The fitted copy is the stroke the fit gives: the same place, and the same pen, colour and pressure. */
    internal fun sameInk(a: Stroke, b: Stroke): Boolean {
        if (a.pen != b.pen || a.color != b.color || a.maxPressure != b.maxPressure || !samePlace(a, b)) return false
        for (i in a.points.indices) {
            val p = a.points[i]
            val q = b.points[i]
            if (p.tiltX != q.tiltX || p.tiltY != q.tiltY || p.dt != q.dt) return false
            // Pressure is stored as a whole number
            if ((p.pressure == null) != (q.pressure == null) || abs((p.pressure ?: 0f) - (q.pressure ?: 0f)) >= 1f) return false
        }
        return true
    }

    /**
     * Where the fit puts it. Points are stored to a hundredth of a pixel, and a row does not start
     * on one: ink taken into its box and back can land a hundredth off (two roundings), plus the
     * small push [TaskInkFit.storable] adds. That is still the same ink, and it is left as stored.
     */
    private fun samePlace(a: Stroke, b: Stroke): Boolean {
        if (a.pageId != b.pageId || a.points.size != b.points.size || abs(a.size - b.size) > 0.001f) return false
        for (i in a.points.indices) {
            if (abs(a.points[i].x - b.points[i].x) > SAME_POINT_PX || abs(a.points[i].y - b.points[i].y) > SAME_POINT_PX) return false
        }
        return true
    }

    private const val SAME_POINT_PX = 0.016f
}
