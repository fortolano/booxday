package com.boox.day.devicesync

import com.boox.day.data.db.Stroke
import com.boox.day.tasks.TaskInkFit

/**
 * Moves task ink with its task from one row to another on this tablet.
 *
 * Fitting ink from another tablet into a row is `tasks/TaskInkFit` (it replaced the one-time
 * projection that used to live here: docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1).
 */
object TaskStrokeProjector {

    /** Translates a Task stroke vertically between rows on the SAME device (e.g. slot collision / TASK_MOVE). */
    fun translateToRow(
        stroke: Stroke,
        fromFrame: TaskRowFrameWire,
        toFrame: TaskRowFrameWire,
        targetPageId: String
    ): Stroke {
        val dy = toFrame.rowTopPx - fromFrame.rowTopPx
        if (dy == 0f && stroke.pageId == targetPageId) return stroke
        // A plain shift: nothing is pulled back inside the row, so ink that pokes out keeps its shape
        return stroke.copy(
            pageId = targetPageId,
            points = stroke.points.map { it.copy(x = TaskInkFit.storable(it.x), y = TaskInkFit.storable(it.y + dy)) },
            top = stroke.top + dy,
            bottom = stroke.bottom + dy
        )
    }
}
