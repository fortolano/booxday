package com.boox.day.data.db

import com.boox.day.data.PageDataManager
import com.boox.day.data.UnsavedStrokes
import com.boox.day.editor.utils.groupStrokesByRow
import com.boox.day.editor.utils.tasksTopOffset
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskPagination

/** Detached Room values. Moving a stroke can change its points without changing its id. */
internal data class TaskEdit(val task: Task, val ink: Map<String, Stroke>) {
    val occupied: Boolean get() = ink.isNotEmpty() || !task.typedText.isNullOrBlank() ||
        !task.convertedText.isNullOrBlank() || !task.recognizedText.isNullOrBlank() ||
        task.isCompleted || task.priority.isNotEmpty() || task.parentTaskId != null

    fun stillMatches(other: TaskEdit): Boolean =
        task.sameContentAs(other.task) && ink == other.ink &&
            (task.recognizedText == other.task.recognizedText || ink.isNotEmpty())
}

// OCR may materialize recognizedText during the preview itself. An ink edit is
// guarded by the stored strokes too. A newly occupied slot must never pass as empty.
private fun Task.sameContentAs(other: Task): Boolean =
    id == other.id && pageId == other.pageId && dayDate == other.dayDate &&
        taskPageIndex == other.taskPageIndex && rowIndex == other.rowIndex &&
        syncTaskId == other.syncTaskId && parentTaskId == other.parentTaskId &&
        templateId == other.templateId && typedText == other.typedText &&
        convertedText == other.convertedText && isCompleted == other.isCompleted &&
        priority == other.priority && (recognizedText == other.recognizedText ||
            (recognizedText.isNullOrBlank() && !other.recognizedText.isNullOrBlank()))

/**
 * Never wait for the ink writer inside a Room transaction. If a stroke is on
 * screen but not yet stored (or the reverse for erase), leave the source intact.
 * A cold page has no cache and is read directly from Room.
 */
internal fun AppDatabase.settledTaskInk(pageId: String): List<Stroke>? {
    if (UnsavedStrokes.hasPending(pageId)) return null
    val saved = strokeDao().getAllForPage(pageId)
    if (saved.any { it.isUndecodable }) return null
    if (PageDataManager.isPageLoaded(pageId)) {
        // A sync can have committed while the canvas refresh is deferred. Compare
        // at storage precision, but keep the independent DB values for the preview.
        val visible = PageDataManager.getStrokes(pageId)
        if (saved.size != visible.size) return null
        val byId = visible.associateBy { it.id }
        for (stroke in saved) {
            if (!TaskInkStore.sameInk(stroke, byId[stroke.id] ?: return null)) return null
        }
    }
    return saved.takeUnless { UnsavedStrokes.hasPending(pageId) }
}

/** One page read per edit or transaction, even for a ten-row breakdown. */
internal class TaskEdits(private val db: AppDatabase, private val normalHeight: Float) {
    private val inkByPage = mutableMapOf<String, Map<Int, List<Stroke>>>()

    fun read(expected: Task): TaskEdit? {
        val fresh = db.taskDao().getById(expected.id) ?: return null
        if (!expected.sameContentAs(fresh)) return null
        return readStored(fresh)
    }

    /** The caller has already read the row in the current transaction. */
    fun readStored(fresh: Task): TaskEdit? {
        val count = TaskPagination.rowsPerPage(fresh.dayDate)
        if (fresh.rowIndex !in 0 until count) return null
        val height = TaskPagination.rowsHeight(normalHeight, count, tasksTopOffset())
        if (height <= tasksTopOffset()) return null
        val rows = inkByPage.getOrPut(fresh.pageId) {
            val strokes = db.settledTaskInk(fresh.pageId) ?: return null
            groupStrokesByRow(strokes, height, rowCount = count)
        }
        val ink = rows[fresh.rowIndex].orEmpty().associateBy { it.id }
        // A remote original may have arrived before local row fitting.
        if (ink.isEmpty() && TaskInkStore.rowHoldsInk(fresh)) return null
        return TaskEdit(fresh, ink)
    }
}
