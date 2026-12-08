package com.boox.day.tasks

import com.boox.day.data.db.StrokePoint
import com.boox.day.tasks.TaskInkFit.Extent
import com.boox.day.tasks.TaskInkFit.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * The fit of a task's ink into a tablet's row (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1 task 1).
 * Row boxes: Go 10.3 = 1494.25 x 140 px behind a 365.75 px control column, Palma 3 = 659 x 94 px
 * behind 165 px.
 */
class TaskInkFitTest {

    private val go103Width = 1494.25f
    private val go103Height = 140f
    private val palmaRow = Row(left = 165f, top = 80f + 3 * 94f, width = 659f, height = 94f)
    private val go103Row = Row(left = 365.75f, top = 120f + 2 * 140f, width = go103Width, height = go103Height)

    private fun extent(right: Float, top: Float, bottom: Float, boxHeight: Float = go103Height) =
        Extent(right, top, bottom, boxHeight)

    @Test
    fun shortGo103Task_fitsAPalma3RowAtRealSize() {
        // Two words: 300 px long, 40 px tall around the middle line of the 140 px row
        val fit = TaskInkFit.fit(listOf(extent(right = 300f, top = 50f, bottom = 90f)), go103Width, go103Height, palmaRow)
        assertEquals(1f, fit.scale, 0f)
        // Left edge on left edge, middle line on middle line
        assertEquals(palmaRow.left + 40f, fit.rowX(40f), 0.001f)
        assertEquals(palmaRow.top + 47f, fit.rowY(70f, go103Height), 0.001f)
    }

    @Test
    fun longTask_shrinksUntilItsEndLeavesAirAtTheRowsEnd() {
        val fit = TaskInkFit.fit(listOf(extent(right = 1400f, top = 40f, bottom = 100f)), go103Width, go103Height, palmaRow)
        assertEquals(659f * TaskInkFit.AIR / 1400f, fit.scale, 0.0001f)
        // The owner, 7 Dec 2026: a fitted task must not end on the row's last pixel
        assertEquals("the ink ends with air before the row's right end", palmaRow.left + palmaRow.width * TaskInkFit.AIR, fit.rowX(1400f), 0.01f)
    }

    @Test
    fun tallInk_shrinksUntilItIsBetweenTheRowsLines() {
        // Writing that fills the Go 10.3 row from 5 px to 135 px: it reaches 65 px from the middle line
        val fit = TaskInkFit.fit(listOf(extent(right = 300f, top = 5f, bottom = 135f)), go103Width, go103Height, palmaRow)
        assertEquals(47f * TaskInkFit.AIR / 65f, fit.scale, 0.0001f)
        // Air above and below: the ink fills the middle 85% of the row's height
        val air = palmaRow.height * (1f - TaskInkFit.AIR) / 2f
        assertEquals(palmaRow.top + air, fit.rowY(5f, go103Height), 0.01f)
        assertEquals(palmaRow.top + palmaRow.height - air, fit.rowY(135f, go103Height), 0.01f)
    }

    @Test
    fun sameRowBox_changesNothing_evenForInkOutsideTheRow() {
        // A tail 30 px below the row line, on the tablet that wrote it
        val fit = TaskInkFit.fit(listOf(extent(right = 1600f, top = -12f, bottom = 170f)), go103Width, go103Height, go103Row)
        assertEquals(1f, fit.scale, 0f)
        val shown = fit.toRow(StrokePoint(x = 160f, y = 170f), go103Height)
        assertEquals(go103Row.left + 160f, shown.x, 0.005f)
        assertEquals(go103Row.top + 170f, shown.y, 0.005f)
    }

    @Test
    fun nothingIsClamped_theShapeOfInkOutsideTheBoxIsKept() {
        // The same tail seen on the Palma 3: it limits the scale but every point keeps its place in the shape
        val ink = listOf(extent(right = 170f, top = 60f, bottom = 170f))
        val fit = TaskInkFit.fit(ink, go103Width, go103Height, palmaRow)
        val a = fit.toRow(StrokePoint(x = 150f, y = 60f), go103Height)
        val b = fit.toRow(StrokePoint(x = 170f, y = 115f), go103Height)
        val c = fit.toRow(StrokePoint(x = 160f, y = 170f), go103Height)
        assertEquals("height ÷ width", 110f / 20f, (c.y - a.y) / (b.x - a.x), 0.05f)
        assertEquals("the middle point stays where it was along the stroke", 0.5f, (b.y - a.y) / (c.y - a.y), 0.005f)
        assertTrue("the lowest point is on the row's bottom line, not beyond", c.y <= palmaRow.top + palmaRow.height + 0.01f)
    }

    @Test
    fun fitThenReverse_returnsThePoint() {
        val random = Random(7)
        val rows = listOf(palmaRow, go103Row, Row(left = 285f, top = 100f + 9 * 115f, width = 1251f, height = 115f))
        for (scale in listOf(1f, 0.83f, 0.4707f, 0.15f)) for (row in rows) {
            val fit = TaskInkFit.Fit(scale, row)
            repeat(200) {
                val x = random.nextFloat() * 1600f - 60f
                val y = random.nextFloat() * 220f - 40f
                assertEquals(x, fit.inkX(fit.rowX(x)), 0.01f)
                assertEquals(y, fit.inkY(fit.rowY(y, go103Height), go103Height), 0.01f)
            }
            assertEquals(5f, fit.inkSize(fit.rowSize(5f)), 0.0001f)
        }
    }

    @Test
    fun strokesFromBoxesOfDifferentHeights_areLinedUpByTheirMiddleLines() {
        // One stroke on the middle line of a 140 px box, one on the middle line of a 94 px box
        val fit = TaskInkFit.fit(
            listOf(extent(300f, 60f, 80f, boxHeight = 140f), extent(500f, 37f, 57f, boxHeight = 94f)),
            go103Width, go103Height, palmaRow
        )
        assertEquals(fit.rowY(70f, 140f), fit.rowY(47f, 94f), 0.001f)
    }

    @Test
    fun storable_survivesTheHundredthsCutOfStorage() {
        for (value in listOf(30.07f, 0f, 0.004f, -30.07f, -0.019f, 1234.56f, 0.995f)) {
            val stored = (TaskInkFit.storable(value).toDouble() * 100.0).toInt() / 100.0   // EncodePolyline's cut
            assertTrue("$value is stored as $stored", abs(stored - Math.round(value * 100.0) / 100.0) < 1e-9)
        }
    }
}
