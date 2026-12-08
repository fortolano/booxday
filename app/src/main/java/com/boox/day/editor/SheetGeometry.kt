package com.boox.day.editor

import android.graphics.RectF
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.Image
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.TextAnnotation
import kotlin.math.max

/**
 * Where a page's content is (Dec 2026): the one answer for moving the view, the "more below" mark,
 * exports and page pictures. There were three copies, and two of them left out text boxes and file
 * chips, so a typed note below the screen showed no mark.
 *
 * Page pixels. Everything on the page counts: ink, pictures, file chips and text boxes.
 */
object SheetGeometry {

    /** What the page covers; null when it holds nothing. */
    fun contentBounds(
        strokes: List<Stroke>,
        images: List<Image> = emptyList(),
        attachments: List<Attachment> = emptyList(),
        textAnnotations: List<TextAnnotation> = emptyList(),
    ): RectF? {
        var bounds: RectF? = null
        fun add(left: Float, top: Float, right: Float, bottom: Float) {
            bounds?.union(left, top, right, bottom) ?: run { bounds = RectF(left, top, right, bottom) }
        }
        strokes.forEach { add(it.left, it.top, it.right, it.bottom) }
        images.forEach { add(it.x.toFloat(), it.y.toFloat(), (it.x + it.width).toFloat(), (it.y + it.height).toFloat()) }
        attachments.forEach { add(it.x.toFloat(), it.y.toFloat(), (it.x + it.width).toFloat(), (it.y + it.height).toFloat()) }
        textAnnotations.forEach { add(it.x, it.y, it.x + it.width, it.y + it.height) }
        return bounds
    }

    /** The middle of each blank band between things on the page, top to bottom: where a page can be cut. */
    fun blankRows(
        strokes: List<Stroke>,
        images: List<Image> = emptyList(),
        attachments: List<Attachment> = emptyList(),
        textAnnotations: List<TextAnnotation> = emptyList(),
    ): List<Float> {
        val spans = strokes.map { it.top to it.bottom } +
            images.map { it.y.toFloat() to (it.y + it.height).toFloat() } +
            attachments.map { it.y.toFloat() to (it.y + it.height).toFloat() } +
            textAnnotations.map { it.y to it.y + it.height }
        val rows = mutableListOf<Float>()
        var reached = Float.NaN
        for ((top, bottom) in spans.sortedBy { it.first }) {
            if (!reached.isNaN() && top > reached) rows += (reached + top) / 2f
            reached = if (reached.isNaN()) bottom else max(reached, bottom)
        }
        return rows
    }
}
