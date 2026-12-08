package com.boox.day.editor

import android.graphics.RectF
import androidx.compose.ui.geometry.Offset

/**
 * Which edges of the view have content beyond them (Dec 2026, cross-device plan phase 3, S4): the
 * marks shown at real size on a page wider than this screen. Pure: page pixels in, four answers
 * out. Nothing here is saved or synced.
 */
object MemoOffscreenInk {

    data class Edges(val left: Boolean, val top: Boolean, val right: Boolean, val bottom: Boolean) {
        val any: Boolean get() = left || top || right || bottom

        companion object {
            val NONE = Edges(left = false, top = false, right = false, bottom = false)
        }
    }

    /**
     * [content] is everything on the page; the view shows [viewWidth] × [viewHeight] page pixels
     * from [scroll]. Content within [MemoView.EDGE_SLACK_PX] of an edge counts as on screen, as it
     * does for the fit.
     */
    fun edges(content: RectF?, scroll: Offset, viewWidth: Int, viewHeight: Int): Edges {
        if (content == null || viewWidth <= 0 || viewHeight <= 0) return Edges.NONE
        val slack = MemoView.EDGE_SLACK_PX
        return Edges(
            left = content.left < scroll.x - slack,
            top = content.top < scroll.y - slack,
            right = content.right > scroll.x + viewWidth + slack,
            bottom = content.bottom > scroll.y + viewHeight + slack,
        )
    }
}
