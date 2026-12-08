package com.boox.day.editor

import android.app.Application
import android.graphics.RectF
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.MemoView.Opening
import com.boox.day.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which view a memo page opens in on each tablet, and where a long or wide page is split into
 * parts (Dec 2026, decision G of the cross-device plan, its table 3.2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoViewTest {
    // A page written edge to edge on the Go 10.3: the widest in the test set, 1,835 px
    private val go103Page = RectF(40f, 60f, 1835f, 2300f)

    private fun line(y: Float, height: Float = 40f, x1: Float = 60f, x2: Float = 700f) = Stroke(
        size = 5f, pen = Pen.BALLPEN, top = y, bottom = y + height, left = x1, right = x2,
        points = listOf(StrokePoint(x1, y), StrokePoint(x2, y + height)), pageId = "memo-view-test"
    )

    @Test fun `a Go 10_3 page opens as the table says on each of the six screens`() {
        val expected = listOf(
            "Go 10.3" to (1860 to Opening.REAL_SIZE),
            "Note Air6 C" to (1860 to Opening.REAL_SIZE),
            "Note Mini C" to (1536 to Opening.WHOLE_PAGE),                // 84%
            "Go 7" to (1264 to Opening.WHOLE_PAGE_SIDEWAYS_TIP),          // 69%
            "Go 6" to (1072 to Opening.WHOLE_PAGE_SIDEWAYS_TIP),          // 58%
            "Palma 3" to (824 to Opening.OVERVIEW),                       // 45%
        )
        for ((device, case) in expected) {
            val (width, opening) = case
            assertEquals(device, opening, MemoView.opening(MemoView.fit(go103Page, width)))
        }
        assertEquals(1536f / 1835f, MemoView.fit(go103Page, 1536), 0.0001f)
    }

    @Test fun `the thresholds are 100, 75 and 55 percent`() {
        assertEquals(Opening.REAL_SIZE, MemoView.opening(1f))
        assertEquals(Opening.WHOLE_PAGE, MemoView.opening(0.99f))
        assertEquals(Opening.WHOLE_PAGE, MemoView.opening(0.75f))
        assertEquals(Opening.WHOLE_PAGE_SIDEWAYS_TIP, MemoView.opening(0.74f))
        assertEquals(Opening.WHOLE_PAGE_SIDEWAYS_TIP, MemoView.opening(0.55f))
        assertEquals(Opening.OVERVIEW, MemoView.opening(0.54f))
    }

    @Test fun `fit is measured from the content, not from the tablet that wrote it`() {
        // A Go 10.3 memo that uses only the left 60% of the page fits a Go 7
        assertEquals(1f, MemoView.fit(RectF(40f, 60f, 1116f, 900f), 1264))
        // An empty page fits everywhere
        assertEquals(1f, MemoView.fit(null, 824))
        // A line that ends at the edge has bounds a little past it: still the writer's own real size
        assertEquals(1f, MemoView.fit(RectF(40f, 60f, 1863f, 900f), 1860))
        // Ink left of the page's corner needs room too
        assertEquals(1000f / 1250f, MemoView.fit(RectF(-250f, 0f, 1000f, 500f), 1000), 0.0001f)
    }

    @Test fun `a page that fits the view is one part`() {
        val plan = MemoView.plan(RectF(40f, 60f, 1000f, 700f), blankRows = listOf(300f), viewWidth = 1072, viewHeight = 789)
        assertEquals(Opening.REAL_SIZE, plan.opening)
        assertEquals(1, plan.parts.size)
        assertEquals(1, MemoView.parts(null, emptyList(), 1072, 789).size)
    }

    @Test fun `parts never cut a stroke when a blank row lies inside the screenful`() {
        // 30 lines of writing, 40 px tall, every 110 px: a blank band between each pair
        val ink = (0 until 30).map { line(y = 50f + it * 110f) }
        val bounds = SheetGeometry.contentBounds(ink)!!
        val rows = SheetGeometry.blankRows(ink)
        for (viewHeight in listOf(789, 1320, 500, 333)) {
            val parts = MemoView.parts(bounds, rows, viewWidth = 1072, viewHeight = viewHeight)
            assertTrue(parts.size > 1)
            assertEquals(0f, parts.first().top)
            assertEquals(bounds.bottom, parts.last().bottom)
            parts.zipWithNext { above, below ->
                assertEquals(above.bottom, below.top)                         // nothing skipped
                assertTrue(above.height() <= viewHeight)                      // each part fits the screen
                val cut = above.bottom
                assertFalse("a line is sliced at $cut", ink.any { it.top < cut && cut < it.bottom })
            }
        }
    }

    @Test fun `something taller than the screen is cut at the screen's end, and the next part goes on from there`() {
        // One line, then a drawing 2,000 px tall, then a line
        val ink = listOf(line(y = 50f), line(y = 200f, height = 2000f), line(y = 2300f))
        val bounds = SheetGeometry.contentBounds(ink)!!
        val parts = MemoView.parts(bounds, SheetGeometry.blankRows(ink), viewWidth = 1072, viewHeight = 700)
        // The first cut is in the blank band above the drawing (90..200), so the drawing starts a part
        assertEquals(145f, parts[0].bottom)
        // Inside the drawing there is no blank row: whole screenfuls
        assertEquals(845f, parts[1].bottom)
        assertEquals(1545f, parts[2].bottom)
        // The next screenful ends at 2245, inside the blank band below the drawing (2200..2300)
        assertEquals(2245f, parts[3].bottom)
        assertEquals(5, parts.size)
        assertEquals(bounds.bottom, parts.last().bottom)
    }

    @Test fun `a page wider than the view is stepped left to right within each band`() {
        // The Go 10.3 page at real size on the Palma 3 (824 wide): three columns that cover it all
        val parts = MemoView.parts(go103Page, blankRows = emptyList(), viewWidth = 824, viewHeight = 2400)
        assertEquals(3, parts.size)
        assertEquals(0f, parts[0].left)
        assertEquals(1835f, parts[2].right, 0.01f)
        parts.zipWithNext { a, b -> assertTrue(b.left > a.left && b.left <= a.right) }
        parts.forEach { assertEquals(824f, it.width(), 0.01f) }
    }

    @Test fun `the shrunk page moves only when it is longer than the screen, and only to its last ink`() {
        // The Go 10.3 page (ink down to 2300) on the Palma 3 (824 x 1060): 45%, a screenful shows 2360 page px
        val palma = MemoView.fit(go103Page, 824)
        val still = MemoView.wholePageTops(go103Page, 1060, palma)
        assertEquals(0f, still.start)
        assertEquals(0f, still.endInclusive)                         // all of it is on screen: nothing to move
        // On the Go 6 (1072 x 789): 58%, a screenful shows 1350 page px of the 2300
        val go6 = MemoView.fit(go103Page, 1072)
        val moves = MemoView.wholePageTops(go103Page, 789, go6)
        assertEquals(0f, moves.start)
        assertEquals(2300f + MemoView.WHOLE_PAGE_END_ROOM_PX - 789f / go6, moves.endInclusive, 0.01f)
        assertTrue(moves.endInclusive > 0f)
        // An empty page does not move
        assertEquals(0f, MemoView.wholePageTops(null, 789, 1f).endInclusive)
    }

    @Test fun `the whole page view steps down by parts of its own scale`() {
        // The Go 10.3 page on the Go 6 (1072 x 789) at fit-to-width: a screenful shows 789 / fit page pixels
        val fit = MemoView.fit(go103Page, 1072)
        val parts = MemoView.parts(go103Page, emptyList(), viewWidth = 1072, viewHeight = 789, scale = fit)
        val screenful = 789f / fit
        assertEquals(1, parts.map { it.left }.distinct().size)       // one column: the width fits by definition
        assertEquals(screenful, parts[0].height(), 0.01f)
        assertEquals(kotlin.math.ceil(2300f / screenful).toInt(), parts.size)
    }
}
