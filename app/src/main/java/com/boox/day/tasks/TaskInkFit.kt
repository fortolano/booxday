package com.boox.day.tasks

import com.boox.day.data.db.StrokePoint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * How a task's handwriting is shown in one tablet's row (docs/CROSS_DEVICE_CONTENT_PLAN.md, 3.3).
 *
 * A task's ink is kept as it was written, in "task ink space": x from the start of the row's
 * writing area, y from the top of the row box it was written in, 1 unit = 1/300 inch (one pixel on
 * every supported tablet). Each tablet shows it in its own row through one fit per task: one scale
 * of at most 1 and one shift, the same for every stroke of the task. Nothing is clamped, so the fit
 * can be undone exactly and ink a tablet adds on top of a shrunken task goes back into the task's
 * space lined up with the rest.
 *
 * Strokes of one task can come from row boxes of different heights (two tablets that both wrote its
 * first ink while offline). They are lined up by the middle line of their boxes, so a stroke's y is
 * always used as its distance from the middle of its own box.
 *
 * Pure code: no database, no Android.
 */
object TaskInkFit {

    /** A row's writing area: where it sits on a tablet's task page (page pixels). */
    data class Row(val left: Float, val top: Float, val width: Float, val height: Float)

    /** How far one original stroke reaches inside the row box it was written in. */
    data class Extent(val right: Float, val top: Float, val bottom: Float, val boxHeight: Float)

    /** The fit of one task in one row. [scale] 1 = shown at the size it was written. */
    data class Fit(val scale: Float, val row: Row) {

        /** A point of the original ink (box of height [boxHeight]) as shown in the row. */
        fun toRow(point: StrokePoint, boxHeight: Float): StrokePoint =
            point.copy(x = storable(rowX(point.x)), y = storable(rowY(point.y, boxHeight)))

        /** A point as shown in the row, back in the ink space of a box of height [boxHeight]. */
        fun toInk(point: StrokePoint, boxHeight: Float): StrokePoint =
            point.copy(x = storable(inkX(point.x)), y = storable(inkY(point.y, boxHeight)))

        fun rowX(inkX: Float): Float = row.left + scale * inkX
        fun rowY(inkY: Float, boxHeight: Float): Float = row.top + row.height / 2f + scale * (inkY - boxHeight / 2f)
        fun inkX(rowX: Float): Float = (rowX - row.left) / scale
        fun inkY(rowY: Float, boxHeight: Float): Float = (rowY - row.top - row.height / 2f) / scale + boxHeight / 2f

        /** Pen line thickness in the row, and back. */
        fun rowSize(inkSize: Float): Float = inkSize * scale
        fun inkSize(rowSize: Float): Float = rowSize / scale
    }

    /**
     * The fit of a task whose ink reaches [ink] (every original stroke of the task), written in a
     * box of [boxWidth] x [boxHeight], in [row].
     *
     * - The row is the box the task was written in: no change, ink stays where it was written, also
     *   where it pokes out of the row.
     * - Any other row: the largest scale up to 1 at which the ink ends inside the row's writing
     *   width and stays between the row's lines, measured from the middle line, with some air left
     *   ([AIR]: the owner, 7 Dec 2026, on a task that ended on the row's last pixel). Left edge on
     *   left edge, middle line on middle line.
     */
    fun fit(ink: Collection<Extent>, boxWidth: Float, boxHeight: Float, row: Row): Fit {
        if (ink.isEmpty() || sameBox(boxWidth, boxHeight, row.width, row.height)) return Fit(1f, row)
        val right = ink.maxOf { it.right }
        val reach = ink.maxOf { max(abs(it.top - it.boxHeight / 2f), abs(it.bottom - it.boxHeight / 2f)) }
        var scale = 1f
        val widthRoom = row.width * AIR
        val halfHeightRoom = row.height / 2f * AIR
        if (right > widthRoom) scale = min(scale, widthRoom / right)
        if (reach > halfHeightRoom) scale = min(scale, halfHeightRoom / reach)
        return Fit(scale.coerceAtLeast(MIN_SCALE), row)
    }

    /** Two row boxes are the same when they differ by less than half a pixel. */
    fun sameBox(widthA: Float, heightA: Float, widthB: Float, heightB: Float): Boolean =
        abs(widthA - widthB) < SAME_BOX_PX && abs(heightA - heightB) < SAME_BOX_PX

    /**
     * [value] as it survives storage. Stroke points are stored as whole hundredths, cut (not rounded)
     * towards zero by EncodePolyline, so 30.07 held as a float (30.0699997…) would be stored as 30.06.
     * The exact hundredth pushed 0.004 away from zero is always stored as that hundredth.
     */
    fun storable(value: Float): Float {
        val hundredths = Math.round(value * 100.0)
        return ((hundredths + if (hundredths < 0) -0.4 else 0.4) / 100.0).toFloat()
    }

    private const val SAME_BOX_PX = 0.5f

    /**
     * The share of a row's width and height that ink from another tablet may fill: the rest is air
     * at the row's end and between its lines. Display only: nothing stored or synced depends on it.
     */
    const val AIR = 0.85f

    /** Raised when the fit changes: every tablet then fits its copies again once ([TasksInkLayout]). */
    const val RULE_VERSION = 2

    /** A floor only against nonsense input (a stroke far outside its row); real ink stays well above. */
    private const val MIN_SCALE = 0.05f
}
