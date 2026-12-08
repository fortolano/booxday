package com.boox.day.editor

import android.app.Application
import com.boox.day.SCREEN_HEIGHT
import com.boox.day.SCREEN_WIDTH
import com.boox.day.data.PageDataManager
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.Image
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.TextAnnotation
import com.boox.day.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One answer to "where is this page's content" (Dec 2026). Text boxes and file chips count
 * everywhere: the page's height and width, the "more below" mark and how far the view may move.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SheetGeometryTest {
    private val pageId = "sheet-geometry-test-page"

    private fun line(x1: Float, x2: Float, y: Float) = Stroke(
        size = 5f, pen = Pen.BALLPEN, top = y - 3f, bottom = y + 3f, left = x1, right = x2,
        points = (0..10).map { StrokePoint(x1 + (x2 - x1) * it / 10f, y) }, pageId = pageId
    )

    private fun textBox(x: Float, y: Float, width: Float = 300f, height: Float = 80f) =
        TextAnnotation(content = "typed", x = x, y = y, width = width, height = height, pageId = pageId)

    @Test fun `bounds include a text box right of all ink`() {
        val bounds = SheetGeometry.contentBounds(
            strokes = listOf(line(100f, 700f, 200f)),
            textAnnotations = listOf(textBox(x = 1500f, y = 150f)),
        )!!
        assertEquals(100f, bounds.left)
        assertEquals(1800f, bounds.right)
        assertEquals(150f, bounds.top)
        assertEquals(230f, bounds.bottom)
    }

    @Test fun `pictures and file chips count, and an empty page has no bounds`() {
        assertNull(SheetGeometry.contentBounds(emptyList()))
        val bounds = SheetGeometry.contentBounds(
            strokes = emptyList(),
            images = listOf(Image(x = 50, y = 900, width = 400, height = 300, pageId = pageId)),
            attachments = listOf(Attachment(x = 600, y = 2000, filePath = "/x.pdf", displayName = "x", fileType = "pdf", pageId = pageId)),
        )!!
        assertEquals(50f, bounds.left)
        assertEquals(940f, bounds.right)
        assertEquals(900f, bounds.top)
        assertEquals(2130f, bounds.bottom)
    }

    @Test fun `a blank row is the middle of each empty band, and a text box in the band fills it`() {
        val ink = listOf(line(100f, 700f, 200f), line(100f, 700f, 600f))
        assertEquals(listOf(400f), SheetGeometry.blankRows(ink))
        // A text box from 300 to 500 leaves two bands: 203..300 and 500..597
        assertEquals(
            listOf(251.5f, 548.5f),
            SheetGeometry.blankRows(ink, textAnnotations = listOf(textBox(x = 100f, y = 300f, height = 200f))),
        )
        // One that overlaps both lines leaves none
        assertEquals(
            emptyList<Float>(),
            SheetGeometry.blankRows(ink, textAnnotations = listOf(textBox(x = 100f, y = 190f, height = 420f))),
        )
    }

    @Test fun `the loaded page's height and width count a text box beyond all ink`() {
        val farRight = SCREEN_WIDTH + 900f
        val farDown = SCREEN_HEIGHT + 1200f
        PageDataManager.setStrokes(pageId, listOf(line(100f, 700f, 200f)))
        PageDataManager.setImages(pageId, emptyList())
        PageDataManager.setAttachments(pageId, emptyList())
        PageDataManager.setTextAnnotations(pageId, listOf(textBox(x = farRight, y = farDown)))
        try {
            val bounds = PageDataManager.contentBounds(pageId)!!
            assertEquals(farRight + 300f, bounds.right)
            assertEquals(farDown + 80f, bounds.bottom)
            assertEquals((farDown + 80f + 50f).toInt(), PageDataManager.recomputeHeight(pageId))
            assertEquals((farRight + 300f + 50f).toInt(), PageDataManager.computeWidth(pageId))
        } finally {
            PageDataManager.removePage(pageId)
        }
    }

    @Test fun `a page whose only content below the screen is a text box can be reached by dragging`() {
        val w = 1072
        val h = 700
        PageDataManager.setStrokes(pageId, emptyList())
        PageDataManager.setImages(pageId, emptyList())
        PageDataManager.setAttachments(pageId, emptyList())
        PageDataManager.setTextAnnotations(pageId, listOf(textBox(x = 100f, y = 2400f)))
        try {
            val area = MemoViewport.pageArea(w, h, h, PageDataManager.contentBounds(pageId), margin = 90f)
            val limits = MemoViewport.scrollLimits(area, w, h)
            assertTrue(MemoViewport.canMove(limits))
            // The view can go far enough down to show the whole box
            assertTrue(area.bottom >= 2480f)
        } finally {
            PageDataManager.removePage(pageId)
        }
    }
}
