package com.boox.day.editor.utils

import com.boox.day.data.db.Stroke

/**
 * Where a ticked task's strike-through goes (Dec 2026): through the middle of its handwriting, not
 * the middle of its row. Writing that sits high or low in the row was left with the line under or
 * over it, looking like a second ruled line (the owner, 8 Dec 2026, on the Palma 3, Go 6 and
 * Note Mini C). Pure: strokes in, one number per row out.
 */
object TaskStrikeLine {

    /** The line stays this far inside the row, whatever the ink does. */
    private const val EDGE = 0.15f

    /**
     * For each row that holds ink, the middle of that ink as a share of the row's height (0 = the
     * row's top line, 1 = its bottom line). Rows are those of [getDominantRowIndex]: [rowCount]
     * rows under [topOffset] on a canvas [canvasHeight] tall.
     */
    fun middles(strokes: List<Stroke>, canvasHeight: Float, rowCount: Int, topOffset: Float): Map<Int, Float> {
        if (rowCount <= 0 || canvasHeight <= topOffset) return emptyMap()
        val rowHeight = (canvasHeight - topOffset) / rowCount
        return strokes
            .groupBy { getDominantRowIndex(it, canvasHeight, rowCount, topOffset) }
            .filterKeys { it in 0 until rowCount }
            .mapValues { (row, ink) ->
                val middle = (ink.minOf { it.top } + ink.maxOf { it.bottom }) / 2f
                ((middle - (topOffset + row * rowHeight)) / rowHeight).coerceIn(EDGE, 1f - EDGE)
            }
    }
}
