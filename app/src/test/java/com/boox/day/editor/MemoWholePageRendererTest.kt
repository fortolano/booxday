package com.boox.day.editor

import android.app.Application
import android.graphics.Color
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.PageDataManager
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.MemoWholePageRenderer.Look
import com.boox.day.editor.utils.Pen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The whole page view's picture (Dec 2026): a page written on a wider tablet, shrunk to this
 * screen's width, in a bitmap no larger than the view, with its ink where it belongs in both looks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MemoWholePageRendererTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val pageId = "whole-page-test"

    // A Go 10.3 page (1860 wide) on a Go 6 view (1072 x 789): scale 1072 / 1860
    private val scale = 1072f / 1860f
    private val first = WholePageFrame(RectF(0f, 0f, 1860f, 1200f), scale, 1072, 789)

    private fun line(x1: Float, y1: Float, x2: Float, y2: Float, size: Float = 5f) = Stroke(
        size = size, pen = Pen.BALLPEN, top = minOf(y1, y2), bottom = maxOf(y1, y2), left = minOf(x1, x2), right = maxOf(x1, x2),
        points = (0..40).map { StrokePoint(x1 + (x2 - x1) * it / 40f, y1 + (y2 - y1) * it / 40f) }, pageId = pageId
    )

    private fun isDark(color: Int) = Color.red(color) < 128

    private fun show(vararg strokes: Stroke) {
        PageDataManager.setStrokes(pageId, strokes.toList())
        PageDataManager.setImages(pageId, emptyList())
        PageDataManager.setAttachments(pageId, emptyList())
        PageDataManager.setTextAnnotations(pageId, emptyList())
        PageDataManager.invalidatePreviewCache(pageId)
    }

    @After fun forget() {
        PageDataManager.removePage(pageId)
    }

    @Test fun `ink at the page's right edge is on the picture, in both looks, and the picture is the view's size`() {
        // A line across the whole Go 10.3 page, and one near its right edge
        show(line(40f, 400f, 1820f, 400f), line(1700f, 800f, 1800f, 800f))
        for (look in Look.values()) {
            val picture = MemoWholePageRenderer.render(context, pageId, first, look)
            assertEquals(1072, picture.width)
            assertEquals(789, picture.height)
            // (1750, 800) on the page is (1008.6, 461) on the view
            val x = (1750f * scale).toInt()
            val y = (800f * scale).toInt()
            assertTrue("$look: ink near the right edge", (-2..2).any { isDark(picture.getPixel(x, y + it)) })
            assertTrue("$look: the long line", (-2..2).any { isDark(picture.getPixel(300, (400f * scale).toInt() + it)) })
            assertEquals("$look: empty paper stays white", Color.WHITE, picture.getPixel(300, 100))
        }
    }

    @Test fun `the plain look has no grey, and a hairline is still a whole line`() {
        show(line(100f, 300f, 1700f, 900f, size = 1f))
        val picture = MemoWholePageRenderer.render(context, pageId, first, Look.PLAIN_BLACK)
        val pixels = IntArray(picture.width * picture.height).also { picture.getPixels(it, 0, picture.width, 0, 0, picture.width, picture.height) }
        assertTrue(pixels.all { it == Color.WHITE || it == Color.BLACK })
        // Every column the line crosses has ink: it is not broken up by the shrinking
        val from = (120f * scale).toInt()
        val to = (1680f * scale).toInt()
        assertTrue((from..to).all { x -> (0 until picture.height).any { y -> pixels[y * picture.width + x] == Color.BLACK } })
    }

    @Test fun `a later part starts at its own top and shows nothing of the next one`() {
        show(line(100f, 1300f, 900f, 1300f), line(100f, 1900f, 900f, 1900f))
        // The second part: page rows 1200 to 1600
        val second = WholePageFrame(RectF(0f, 1200f, 1860f, 1600f), scale, 1072, 789)
        val picture = MemoWholePageRenderer.render(context, pageId, second, Look.PLAIN_BLACK)
        val y = ((1300f - 1200f) * scale).toInt()
        assertTrue((-2..2).any { isDark(picture.getPixel(300, y + it)) })
        // The line at 1900 belongs to the next part
        val pixels = IntArray(picture.width * picture.height).also { picture.getPixels(it, 0, picture.width, 0, 0, picture.width, picture.height) }
        val below = ((1600f - 1200f) * scale).toInt() + 1
        assertTrue((below until picture.height).all { row -> (0 until picture.width).all { pixels[row * picture.width + it] == Color.WHITE } })
        // A tap on the picture gives the page point under it
        assertEquals(Offset(300f / scale, 1200f + 100f / scale), second.toPage(Offset(300f, 100f)))
    }

    @Test fun `the picture is drawn again only after the page, the part or the look changes`() {
        show(line(40f, 400f, 1820f, 400f))
        val picture = MemoWholePageRenderer.render(context, pageId, first, Look.PLAIN_BLACK)
        assertSame(picture, MemoWholePageRenderer.render(context, pageId, first, Look.PLAIN_BLACK))
        assertNotSame(picture, MemoWholePageRenderer.render(context, pageId, first, Look.SMOOTH_GREY))
        val again = MemoWholePageRenderer.render(context, pageId, first, Look.PLAIN_BLACK)
        show(line(40f, 500f, 1820f, 500f))
        assertNotSame(again, MemoWholePageRenderer.render(context, pageId, first, Look.PLAIN_BLACK))
    }
}
