package com.boox.day.editor

import android.app.Application
import android.graphics.RectF
import com.boox.day.editor.MemoView.Opening
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which view a memo page opens in on each tablet, and how far a shrunk page can be moved
 * (Dec 2026, decision G of the cross-device plan, its table 3.2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoViewTest {
    // A page written edge to edge on the Go 10.3: the widest in the test set, 1,835 px
    private val go103Page = RectF(40f, 60f, 1835f, 2300f)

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
}
