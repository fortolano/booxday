package com.boox.day.editor.drawing

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundAuthorWidthTest {

    @Test
    fun usesAuthorCanvasWidthOverCurrentScreenWidth() {
        // Page authored on BOOX Go 10.3 (1860px wide), opened on BOOX Palma 3 (824px wide)
        assertEquals(
            1860,
            resolveBackgroundWidthPx(authorCanvasWidth = 1860, fallbackScreenWidth = 824, fallbackScreenHeight = 1648)
        )
        // Opened on BOOX Go 6 (1072px wide)
        assertEquals(
            1860,
            resolveBackgroundWidthPx(authorCanvasWidth = 1860, fallbackScreenWidth = 1072, fallbackScreenHeight = 1448)
        )
    }

    @Test
    fun fallsBackToScreenShortSideWhenAuthorWidthMissingOrInvalid() {
        assertEquals(
            824,
            resolveBackgroundWidthPx(authorCanvasWidth = null, fallbackScreenWidth = 824, fallbackScreenHeight = 1648)
        )
        assertEquals(
            1072,
            resolveBackgroundWidthPx(authorCanvasWidth = 0, fallbackScreenWidth = 1448, fallbackScreenHeight = 1072)
        )
        assertEquals(
            1072,
            resolveBackgroundWidthPx(authorCanvasWidth = -10, fallbackScreenWidth = 1072, fallbackScreenHeight = 1448)
        )
    }
}
