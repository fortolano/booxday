package com.boox.day.editor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PalmaTabHandoffTest {
    @Test fun onlyNativePalma3TabChangesUseTheSinglePost() {
        assertTrue(usePalmaTabHandoff("Palma3", false, true, androidPen = false))
        assertTrue(usePalmaTabHandoff("Palma3", true, false, androidPen = false))
        assertFalse(usePalmaTabHandoff("NoteMiniC", false, true, androidPen = false))
        assertFalse(usePalmaTabHandoff("Go6_2", true, false, androidPen = false))
        assertFalse(usePalmaTabHandoff("Palma3", null, true, androidPen = false))
        assertFalse(usePalmaTabHandoff("Palma3", true, true, androidPen = false))
        assertFalse(usePalmaTabHandoff("Palma3", true, false, androidPen = true))
    }
}
