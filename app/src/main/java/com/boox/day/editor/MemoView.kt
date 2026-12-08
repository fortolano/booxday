package com.boox.day.editor

import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.min

/**
 * How a memo page is looked at on this screen (Dec 2026): whether it fits, which view it opens in
 * and where it is split into parts. Every threshold is here (decision G of the cross-device plan).
 * Pure: page pixels in, page pixels out. Nothing here is saved or synced.
 *
 * Fit is measured from the content, not from which tablet wrote the page: a Go 10.3 memo that uses
 * only the left 60% of the page fits a Go 7.
 */
object MemoView {

    enum class Opening {
        /** The page fits: today's canvas, nothing changes. */
        REAL_SIZE,
        /** Shrunk to the screen width, read-only. */
        WHOLE_PAGE,
        /** Whole page, with a tip that turning the tablet sideways reads better. */
        WHOLE_PAGE_SIDEWAYS_TIP,
        /** Whole page as an overview only: too small to read. */
        OVERVIEW,
    }

    data class Plan(val fit: Float, val opening: Opening, val parts: List<RectF>)

    /** At or above this share of real size the whole page is readable as it is. */
    const val WHOLE_PAGE_MIN_FIT = 0.75f

    /** Below this the whole page is only an overview. */
    const val READABLE_MIN_FIT = 0.55f

    /**
     * Content this far past the view still counts as fitting (1 mm): a line that ends at the
     * edge has bounds a little beyond it, and that must not open the writer's own page shrunk.
     */
    const val EDGE_SLACK_PX = 12f

    /**
     * How much of real size the page gets when its whole width is on screen: 1 when it fits, else
     * the view's width ÷ the width the content needs. This is also the whole page view's scale.
     */
    fun fit(content: RectF?, viewWidth: Int): Float {
        if (content == null || viewWidth <= 0) return 1f
        val needed = content.right - min(0f, content.left)
        return if (needed <= viewWidth + EDGE_SLACK_PX) 1f else viewWidth / needed
    }

    fun opening(fit: Float): Opening = when {
        fit >= 1f -> Opening.REAL_SIZE
        fit >= WHOLE_PAGE_MIN_FIT -> Opening.WHOLE_PAGE
        fit >= READABLE_MIN_FIT -> Opening.WHOLE_PAGE_SIDEWAYS_TIP
        else -> Opening.OVERVIEW
    }

    /**
     * The page as a list of parts, each at most one screenful at [scale], in reading order: top to
     * bottom, and left to right within a band when the page is wider than the view.
     *
     * A band ends in a blank row whenever one lies inside the screenful, so a line of writing is
     * never sliced there; only something taller than the screen itself is cut. [blankRows] comes
     * from [SheetGeometry.blankRows]. An empty page is one part.
     */
    fun parts(content: RectF?, blankRows: List<Float>, viewWidth: Int, viewHeight: Int, scale: Float = 1f): List<RectF> {
        val screenW = viewWidth / scale
        val screenH = viewHeight / scale
        if (content == null || screenW <= 0f || screenH <= 0f) return listOf(RectF(0f, 0f, screenW, screenH))

        val top = min(0f, content.top)
        val cuts = mutableListOf(top)
        var start = top
        while (content.bottom - start > screenH + EDGE_SLACK_PX) {
            val limit = start + screenH
            val cut = blankRows.lastOrNull { it > start && it <= limit } ?: limit
            cuts += cut
            start = cut
        }
        cuts += content.bottom

        val left = min(0f, content.left)
        val width = content.right - left
        val lefts = if (width <= screenW + EDGE_SLACK_PX) {
            listOf(left)
        } else {
            val columns = ceil(width / screenW).toInt()
            (0 until columns).map { left + it * (width - screenW) / (columns - 1) }
        }

        return cuts.zipWithNext().flatMap { (bandTop, bandBottom) ->
            lefts.map { RectF(it, bandTop, it + screenW, bandBottom) }
        }
    }

    /** Room left under the last ink when the whole page view is moved to its end. */
    const val WHOLE_PAGE_END_ROOM_PX = 60f

    /**
     * The whole page view shows one screenful of the shrunk page, and a page still longer than the
     * screen is moved up and down with two fingers (the owner's choice, 8 Dec 2026: the gesture the
     * real-size page already has, no buttons). This is the range its top can take, in page pixels:
     * one value when the whole shrunk page is on screen.
     */
    fun wholePageTops(content: RectF?, viewHeight: Int, scale: Float): ClosedFloatingPointRange<Float> {
        val first = min(0f, content?.top ?: 0f)
        val screenH = viewHeight / scale
        if (content == null || content.bottom - first <= screenH + EDGE_SLACK_PX) return first..first
        return first..(content.bottom + WHOLE_PAGE_END_ROOM_PX - screenH)
    }

    /** Fit, opening view and the parts at real size, for a page with [content] on this view. */
    fun plan(content: RectF?, blankRows: List<Float>, viewWidth: Int, viewHeight: Int): Plan {
        val fit = fit(content, viewWidth)
        return Plan(fit, opening(fit), parts(content, blankRows, viewWidth, viewHeight))
    }
}
