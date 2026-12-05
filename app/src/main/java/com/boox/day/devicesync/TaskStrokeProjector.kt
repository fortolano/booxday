package com.boox.day.devicesync

import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import kotlin.math.min
import kotlin.math.round

/**
 * One-time cross-screen Task stroke geometry projection (Owner Decision D2, §4.7).
 *
 * - Uniform aspect-preserving scale `s = min(targetRowHeight / srcRowHeight, targetDrawWidth / srcDrawWidth)`
 *   anchored to the receiving tablet's control-column width (`targetFrame.drawLeftPx`) and vertically
 *   centered in the target row.
 * - Guarantees zero ink hides under Go 10.3's wide control column (`365.75px`) and zero ink clips
 *   off Palma 3's narrow right edge (`824px`).
 * - Rounds projected coordinates to 0.01 px to prevent `EncodePolyline` truncation drift.
 * - Memos strokes NEVER pass through this projector (Memos preserve natural 1:1 physical pixels).
 */
object TaskStrokeProjector {

    data class ProjectedStroke(
        val points: List<StrokePoint>,
        val size: Float,
        val top: Float,
        val bottom: Float,
        val left: Float,
        val right: Float
    )

    fun projectToTargetRow(
        points: List<StrokePoint>,
        srcSize: Float,
        srcFrame: TaskRowFrameWire,
        targetFrame: TaskRowFrameWire
    ): ProjectedStroke {
        require(points.isNotEmpty()) { "Cannot project empty stroke" }
        val srcH = srcFrame.rowHeightPx.coerceAtLeast(1f)
        val srcW = srcFrame.drawWidthPx.coerceAtLeast(1f)
        val dstH = targetFrame.rowHeightPx.coerceAtLeast(1f)
        val dstW = targetFrame.drawWidthPx.coerceAtLeast(1f)

        val scale = min(dstH / srcH, dstW / srcW).coerceIn(0.15f, 4.0f)
        val scaledSrcH = srcH * scale
        val verticalCenterPad = ((dstH - scaledSrcH) / 2f).coerceAtLeast(0f)

        val minX = targetFrame.drawLeftPx
        val maxX = targetFrame.drawLeftPx + dstW
        val minY = targetFrame.rowTopPx
        val maxY = targetFrame.rowTopPx + dstH

        var top = Float.POSITIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY

        val projected = points.map { p ->
            val relX = (p.x - srcFrame.drawLeftPx).coerceAtLeast(0f)
            val relY = (p.y - srcFrame.rowTopPx).coerceIn(0f, srcH)
            val nx = roundHundredths((targetFrame.drawLeftPx + relX * scale).coerceIn(minX, maxX))
            val ny = roundHundredths((targetFrame.rowTopPx + verticalCenterPad + relY * scale).coerceIn(minY, maxY))
            if (ny < top) top = ny
            if (ny > bottom) bottom = ny
            if (nx < left) left = nx
            if (nx > right) right = nx
            p.copy(x = nx, y = ny)
        }

        val scaledSize = roundHundredths((srcSize * scale).coerceAtLeast(0.5f))
        return ProjectedStroke(
            points = projected,
            size = scaledSize,
            top = top,
            bottom = bottom,
            left = left,
            right = right
        )
    }

    /** Translates a Task stroke vertically between rows on the SAME device (e.g. slot collision / TASK_MOVE). */
    fun translateToRow(
        stroke: Stroke,
        fromFrame: TaskRowFrameWire,
        toFrame: TaskRowFrameWire,
        targetPageId: String
    ): Stroke {
        val dy = toFrame.rowTopPx - fromFrame.rowTopPx
        if (dy == 0f && stroke.pageId == targetPageId) return stroke
        val minY = toFrame.rowTopPx
        val maxY = toFrame.rowTopPx + toFrame.rowHeightPx
        var top = Float.POSITIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        val shifted = stroke.points.map { p ->
            val ny = roundHundredths((p.y + dy).coerceIn(minY, maxY))
            val nx = roundHundredths(p.x)
            if (ny < top) top = ny
            if (ny > bottom) bottom = ny
            if (nx < left) left = nx
            if (nx > right) right = nx
            p.copy(x = nx, y = ny)
        }
        return stroke.copy(
            pageId = targetPageId,
            points = shifted,
            top = top,
            bottom = bottom,
            left = left,
            right = right
        )
    }

    private fun roundHundredths(v: Float): Float = (round(v * 100.0) / 100.0).toFloat()
}
