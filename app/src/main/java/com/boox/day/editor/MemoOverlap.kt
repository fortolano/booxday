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

    /** Room left between a moved note and what is above and below it (about 3 mm). */
    const val MOVED_NOTE_GAP_PX = 36f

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
            val left = block.minOf { it.bounds.left } - SAME_NOTE_GAP_PX
            val right = block.maxOf { it.bounds.right } + SAME_NOTE_GAP_PX
            // Near above or below, and not off to the side: a note in another column stays put
            val near = rest.filter {
                it.bounds.bottom >= top && it.bounds.top <= bottom && it.bounds.right >= left && it.bounds.left <= right
            }
            grew = near.isNotEmpty()
            block += near
            rest -= near.toSet()
        }
        return block
    }

    /**
     * How far down [note] moves: to the first free space under the two notes, as near as it can be
     * (the owner, 8 Dec 2026: not to the end of the page). [obstacles] is everything else on the
     * page; the two notes themselves are not in it.
     *
     * Each tablet offers to move the other one's note, so apart they can both be moved. They must
     * not land on each other again: of the two, the note with the smaller first stroke id takes the
     * first free space and the other one the next, worked out the same way on every tablet.
     */
    fun moveDownBy(note: List<Ink>, other: List<Ink>, obstacles: List<RectF>): Float {
        if (note.isEmpty()) return 0f
        val under = (note + other).maxOf { it.bounds.bottom }
        val first = if (other.isEmpty() || note.minOf { it.id } <= other.minOf { it.id }) note else other
        val firstTop = freeTopFrom(under + MOVED_NOTE_GAP_PX, first, obstacles)
        val top = if (first === note) firstTop else {
            val firstHeight = first.maxOf { it.bounds.bottom } - first.minOf { it.bounds.top }
            freeTopFrom(firstTop + firstHeight + MOVED_NOTE_GAP_PX, note, obstacles)
        }
        return (top - note.minOf { it.bounds.top }).coerceAtLeast(0f)
    }

    /** The highest place at or under [from] where [note], kept in its columns, touches nothing in [obstacles]. */
    private fun freeTopFrom(from: Float, note: List<Ink>, obstacles: List<RectF>): Float {
        val left = note.minOf { it.bounds.left }
        val right = note.maxOf { it.bounds.right }
        val height = note.maxOf { it.bounds.bottom } - note.minOf { it.bounds.top }
        val inTheWay = obstacles.filter { it.right > left && it.left < right }.sortedBy { it.top }
        var top = from
        for (o in inTheWay) {
            if (o.bottom + MOVED_NOTE_GAP_PX <= top) continue          // above the place
            if (o.top - MOVED_NOTE_GAP_PX >= top + height) break       // under it, and so is the rest
            top = maxOf(top, o.bottom + MOVED_NOTE_GAP_PX)
        }
        return top
    }
}
