package com.boox.day.editor.utils

import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A ticked task's strike-through crosses its handwriting, wherever that sits in the row (Dec 2026). */
class TaskStrikeLineTest {
    private fun ink(top: Float, bottom: Float) = Stroke(
        size = 5f, pen = Pen.BALLPEN, top = top, bottom = bottom, left = 60f, right = 400f,
        points = listOf(StrokePoint(60f, top), StrokePoint(400f, bottom)), pageId = "tasks"
    )

    // Ten rows of 100 px under a 2 px offset
    private fun middles(vararg strokes: Stroke) = TaskStrikeLine.middles(strokes.toList(), 1002f, 10, 2f)

    @Test fun `the line goes through the middle of the writing, not the middle of the row`() {
        // Writing high in the first row (10 to 60 of its 100), and in the lower part of the fourth
        val at = middles(ink(12f, 42f), ink(30f, 62f), ink(352f, 392f))
        assertEquals(0.35f, at[0]!!, 0.001f)
        assertEquals(0.70f, at[3]!!, 0.001f)
        assertNull("a row with no ink keeps its own middle", at[1])
    }

    @Test fun `writing squeezed against a row's line does not take the strike onto that line`() {
        assertEquals(0.85f, middles(ink(290f, 300f))[2]!!, 0.001f)
        assertEquals(0.15f, middles(ink(203f, 209f))[2]!!, 0.001f)
    }
}
