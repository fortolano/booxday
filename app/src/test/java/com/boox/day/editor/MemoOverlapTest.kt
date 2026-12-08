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

    @Test fun `the moved note goes under everything on the page, and never up`() {
        assertEquals(1030f + MemoOverlap.MOVED_NOTE_GAP_PX - 910f, MemoOverlap.moveDownBy(noteTop = 910f, contentBottom = 1030f), 0.01f)
        assertEquals(0f, MemoOverlap.moveDownBy(noteTop = 2000f, contentBottom = 1030f), 0.01f)
    }
}
