package com.boox.day.editor

import android.app.Application
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import com.boox.day.editor.MemoOffscreenInk.Edges
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The arrows at the screen edge (Dec 2026): one for each side that has writing beyond the screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoOffscreenInkTest {
    // A Go 10.3 page on the Note Mini C's Memos view (1536 x 1151)
    private val page = RectF(40f, 60f, 1835f, 1980f)
    private fun at(x: Float, y: Float) = MemoOffscreenInk.edges(page, Offset(x, y), 1536, 1151)

    @Test fun `each side with writing beyond the screen has a mark, and only those`() {
        assertEquals(Edges(left = false, top = false, right = true, bottom = true), at(0f, 0f))
        assertEquals(Edges(left = true, top = false, right = true, bottom = true), at(68f, 24f))
        // The far corner: 1835 - 1536 = 299, 1980 - 1151 = 829
        assertEquals(Edges(left = true, top = true, right = false, bottom = false), at(299f, 829f))
    }

    @Test fun `writing that ends at the edge is on screen, and an empty page has no marks`() {
        assertEquals(Edges.NONE, MemoOffscreenInk.edges(RectF(0f, 0f, 1546f, 1160f), Offset.Zero, 1536, 1151))
        assertEquals(Edges.NONE, MemoOffscreenInk.edges(null, Offset.Zero, 1536, 1151))
    }
}
