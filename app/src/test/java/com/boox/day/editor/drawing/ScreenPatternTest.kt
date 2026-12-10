package com.boox.day.editor.drawing

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.geometry.Offset
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.model.PageBackgrounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The memo canvas's page patterns (9 Dec 2026): a reader found only Dotted showed on a BOOX Gen 2
 * tablet, because lines were 1-pixel mid-grey and the canvas is shown in black and white. The screen
 * patterns must be black and white pixels only, in the places the old patterns used (every 80 page
 * pixels, nothing along the page's top or left edge), so ink written on a line stays on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenPatternTest {

    private fun draw(background: String, scroll: Offset = Offset.Zero, size: Int = 400): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.RED)  // anything not painted over shows
        assertTrue(drawScreenPattern(canvas, background, scroll, 1f))
        return bitmap
    }

    private fun Bitmap.isBlack(x: Int, y: Int) = getPixel(x, y) == Color.BLACK

    private fun assertOnlyBlackAndWhite(bitmap: Bitmap, name: String) {
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val pixel = bitmap.getPixel(x, y)
            assertTrue("$name: pixel ($x, $y) is ${Integer.toHexString(pixel)}", pixel == Color.BLACK || pixel == Color.WHITE)
        }
    }

    @Test
    fun everyPatternIsBlackAndWhitePixelsOnly() {
        for (background in listOf("lined", "squared", "dotted")) {
            assertOnlyBlackAndWhite(draw(background), background)
            assertOnlyBlackAndWhite(draw(background, Offset(13f, 37f)), "$background scrolled")
        }
    }

    @Test
    fun linesSitWhereTheyAlwaysWere() {
        val lined = draw("lined")
        assertTrue(lined.isBlack(0, 80))
        assertTrue(lined.isBlack(2, 160))
        assertFalse("every other pixel: reads as a fine line, lighter than ink", lined.isBlack(1, 80))
        assertFalse("no line along the top edge", (0 until 400).any { lined.isBlack(it, 0) })
        assertFalse(lined.isBlack(0, 79))
        assertFalse(lined.isBlack(0, 81))

        val squared = draw("squared")
        assertTrue(squared.isBlack(80, 2))
        assertTrue(squared.isBlack(80, 80))
        assertTrue("rows run to the left edge", squared.isBlack(0, 80))
        assertFalse("no column along the left edge", (1 until 400).filter { it % 80 != 0 }.any { squared.isBlack(0, it) })

        // Moved down 37 and right 13 page pixels: the page's line at 80 is 43 pixels down the screen
        val moved = draw("lined", Offset(13f, 37f))
        assertTrue((0 until 400).any { moved.isBlack(it, 43) })
        assertFalse((0 until 400).any { moved.isBlack(it, 42) || moved.isBlack(it, 44) })
    }

    @Test
    fun dotsAreThreeByThreeAtTheGridPoints() {
        val dotted = draw("dotted")
        for (dy in -1..1) for (dx in -1..1) assertTrue(dotted.isBlack(160 + dx, 80 + dy))
        assertFalse(dotted.isBlack(158, 80))
        assertFalse(dotted.isBlack(160, 82))
        assertFalse("no dots along the edges", dotted.isBlack(0, 80) || dotted.isBlack(80, 0) || dotted.isBlack(1, 1))
    }

    @Test
    fun blankHasNoScreenPatternAndDrawsNothing() {
        val bitmap = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        assertFalse(drawScreenPattern(Canvas(bitmap), "blank", Offset.Zero, 1f))
        assertEquals(0, bitmap.getPixel(5, 5))
    }

    @Test
    fun newPagesStartWithTheChosenPatternAndOnlyAKnownOne() {
        assertEquals("lined", PageBackgrounds.forNewPage(AppSettings(version = 1, defaultNativeTemplate = "lined")))
        assertEquals("blank", PageBackgrounds.forNewPage(AppSettings(version = 1, defaultNativeTemplate = "hexed")))
        assertEquals("blank", PageBackgrounds.forNewPage(AppSettings(version = 1, defaultNativeTemplate = "/sdcard/x.png")))
        // Multi-Device Sync: an empty page with a plain pattern is still an untouched page
        assertTrue(PageBackgrounds.isPlain("squared", "native"))
        assertFalse(PageBackgrounds.isPlain("hexed", "native"))
        assertFalse(PageBackgrounds.isPlain("lined", "image"))
    }
}
