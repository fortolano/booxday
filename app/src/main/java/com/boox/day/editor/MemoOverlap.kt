package com.boox.day.editor

import android.graphics.RectF

/**
 * Two tablets wrote in the same place of a memo page while apart (Dec 2026, cross-device plan
 * phase 4). Pure: stroke boxes in page pixels in, the answer out. Nothing here is saved or synced.
 */
object MemoOverlap {

    data class Ink(val id: String, val bounds: RectF)

    /** Boxes that only touch, or share a sliver this thin, are neighbours, not one on top of the other. */
    const val TOUCH_SLACK_PX = 6f

    /** Arrived ink this close above or below the block is the same note (about a line of writing). */
    const val SAME_NOTE_GAP_PX = 60f

    /** Room left between the page's last content and a note moved below it. */
    const val MOVED_NOTE_GAP_PX = 60f

    private fun onTop(a: RectF, b: RectF): Boolean =
        minOf(a.right, b.right) - maxOf(a.left, b.left) > TOUCH_SLACK_PX &&
            minOf(a.bottom, b.bottom) - maxOf(a.top, b.top) > TOUCH_SLACK_PX

    /**
     * The other tablet's note that landed on writing of this tablet: the [arrived] strokes that lie
     * on top of [mine], with the rest of the arrived ink that belongs to the same note (within a
     * line above or below it). Empty when nothing overlaps. Arrived ink elsewhere on the page is
     * left out: it is not in the way.
     */
    fun otherNote(arrived: List<Ink>, mine: List<Ink>): List<Ink> {
        val block = arrived.filter { a -> mine.any { onTop(a.bounds, it.bounds) } }.toMutableList()
        if (block.isEmpty()) return emptyList()
        val rest = arrived.filterNot { it in block }.toMutableList()
        var grew = true
        while (grew) {
            val top = block.minOf { it.bounds.top } - SAME_NOTE_GAP_PX
            val bottom = block.maxOf { it.bounds.bottom } + SAME_NOTE_GAP_PX
            val near = rest.filter { it.bounds.bottom >= top && it.bounds.top <= bottom }
            grew = near.isNotEmpty()
            block += near
            rest -= near.toSet()
        }
        return block
    }

    /** How far down a note with [noteTop] moves to sit under everything on the page ([contentBottom]). */
    fun moveDownBy(noteTop: Float, contentBottom: Float): Float =
        (contentBottom + MOVED_NOTE_GAP_PX - noteTop).coerceAtLeast(0f)
}
