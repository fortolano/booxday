package com.boox.day.editor

import android.app.Application
import android.graphics.RectF
import com.boox.day.editor.MemoOverlap.Ink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Two tablets wrote in the same place while apart (Dec 2026): which ink is the other tablet's note. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoOverlapTest {
    private fun ink(id: String, left: Float, top: Float, right: Float, bottom: Float) = Ink(id, RectF(left, top, right, bottom))

    // This tablet's note: one line of writing at 900 to 950
    private val mine = listOf(ink("m1", 60f, 900f, 300f, 950f), ink("m2", 320f, 905f, 600f, 948f))

    @Test fun `a note written in the same place is the other note, with its second line`() {
        val arrived = listOf(
            ink("a1", 80f, 910f, 400f, 955f),     // on top of mine
            ink("a2", 80f, 980f, 500f, 1030f),    // its second line, clear of mine
            ink("far", 80f, 300f, 500f, 350f),    // something else the other tablet wrote, higher up
        )
        assertEquals(setOf("a1", "a2"), MemoOverlap.otherNote(arrived, mine).map { it.id }.toSet())
    }

    @Test fun `ink next to mine, or elsewhere on the page, is not in the way`() {
        assertTrue(MemoOverlap.otherNote(listOf(ink("below", 60f, 1000f, 600f, 1050f)), mine).isEmpty())
        // Ends where mine begins: they touch, no more
        assertTrue(MemoOverlap.otherNote(listOf(ink("touch", 60f, 850f, 600f, 903f)), mine).isEmpty())
        assertTrue(MemoOverlap.otherNote(emptyList(), mine).isEmpty())
        assertTrue(MemoOverlap.otherNote(listOf(ink("a", 80f, 910f, 400f, 955f)), emptyList()).isEmpty())
    }

    @Test fun `a note in another column on the same line is not part of it`() {
        val arrived = listOf(ink("a1", 80f, 910f, 400f, 955f), ink("right", 1200f, 905f, 1700f, 950f))
        assertEquals(listOf("a1"), MemoOverlap.otherNote(arrived, mine).map { it.id })
    }

    @Test fun `the moved note goes just under the two notes, not to the end of the page`() {
        val gap = MemoOverlap.MOVED_NOTE_GAP_PX
        val a = listOf(ink("a1", 80f, 910f, 400f, 955f))
        // Something far lower on the page does not pull the note down to it
        val farBelow = listOf(RectF(60f, 2000f, 900f, 2050f))
        assertEquals(955f + gap - 910f, MemoOverlap.moveDownBy(a, mine, farBelow), 0.01f)
    }

    @Test fun `ink right under the notes is stepped over, ink beside the note is not in the way`() {
        val gap = MemoOverlap.MOVED_NOTE_GAP_PX
        val a = listOf(ink("a1", 80f, 910f, 400f, 955f))
        val lineUnder = RectF(60f, 970f, 700f, 1020f)          // where the note would land
        val beside = RectF(900f, 960f, 1500f, 1200f)           // another column
        assertEquals(1020f + gap - 910f, MemoOverlap.moveDownBy(a, mine, listOf(lineUnder, beside)), 0.01f)
    }

    @Test fun `when each tablet moves the other one's note, the two do not land on each other`() {
        val gap = MemoOverlap.MOVED_NOTE_GAP_PX
        val a = listOf(ink("a1", 80f, 910f, 400f, 955f))
        for (obstacles in listOf(emptyList(), listOf(RectF(60f, 970f, 700f, 1400f)))) {
            // One tablet moves a, the other moves mine, each from the page as it was
            val aDown = MemoOverlap.moveDownBy(a, mine, obstacles)
            val mineDown = MemoOverlap.moveDownBy(mine, a, obstacles)
            val aTop = 910f + aDown; val aBottom = 955f + aDown
            val mineTop = 900f + mineDown; val mineBottom = 950f + mineDown
            assertTrue(aBottom + gap <= mineTop + 0.01f || mineBottom + gap <= aTop + 0.01f)
            assertTrue(aTop >= 955f + gap && mineTop >= 955f + gap)
            obstacles.forEach { assertTrue(aTop >= it.bottom + gap && mineTop >= it.bottom + gap) }
        }
    }
}
