package com.boox.day.devicesync

import android.util.Base64
import com.boox.day.data.db.TaskInkOrigin
import com.boox.day.tasks.TaskRows

/**
 * Task ink on the wire (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1): a tablet sends a task stroke
 * as it was written, never its own fitted copy.
 *
 * The payload is made from the original alone, so it is the same bytes whichever tablet sends it
 * and whatever row the task sits in there. An older build reads it with the code it has: points
 * with the box they were written in ([TaskRowFrameWire] at 0/0), which it fits as it always did.
 */
internal fun TaskInkOrigin.toStrokePayload(): StrokePayload = StrokePayload(
    id = strokeId,
    pageId = StrokePayload.TASK_INK_PAGE_ID,
    pageKind = "TASK",
    syncTaskId = syncTaskId,
    pen = pen,
    color = color,
    size = size,
    maxPressure = maxPressure,
    top = top,
    bottom = bottom,
    left = left,
    right = right,
    sb1Base64 = Base64.encodeToString(points, Base64.NO_WRAP),
    taskRowFrame = TaskRowFrameWire(
        rowIndex = 0,
        rowTopPx = 0f,
        rowHeightPx = frameHeight,
        drawLeftPx = 0f,
        drawWidthPx = frameWidth
    ),
    createdAt = createdAt,
    inkSpace = StrokePayload.INK_SPACE_TASK
)

/** This tablet's Tasks rows for placing ink, or null while they are a guess (never laid out here). */
internal fun LocalDeviceGeometry.taskRowsOrNull(): TaskRows? = if (tasksMeasured) taskRows() else null

internal fun LocalDeviceGeometry.taskRows(): TaskRows = TaskRows(
    canvasHeight = tasksCanvasHeightPx,
    topOffset = tasksTopOffsetPx,
    writingLeft = tasksControlColumnPx,
    writingWidth = tasksDrawWidthPx
)
