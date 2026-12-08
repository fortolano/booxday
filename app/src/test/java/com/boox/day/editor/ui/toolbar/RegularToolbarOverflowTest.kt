package com.boox.day.editor.ui.toolbar

import android.app.Application
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Owner's decision (31 Oct 2026): on the Go 10.3's Tasks tab, Task AI is on the bar and the full screen
 * switch goes into ≡; Memos keeps the full screen switch on the bar.
 *
 * Runs on Robolectric: the toolbar sizes ask the screen for its size (the Palma check, Dec 2026).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RegularToolbarOverflowTest {

    private val go103Width = 773.dp  // 385 dpi

    @Test
    fun go103TasksBarHasTaskAiAndFullScreenInMenu() {
        assertEquals(
            setOf(BarTool.FullScreen),
            regularToolbarOverflow(barWidth = go103Width, isMemos = false, hasPageNav = true)
        )
    }

    @Test
    fun go103MemosBarKeepsFullScreen() {
        assertEquals(
            setOf(BarTool.MeetingNotes, BarTool.Insert),
            regularToolbarOverflow(barWidth = go103Width, isMemos = true, hasPageNav = true)
        )
    }

    @Test
    fun noteMaxUses44dpPageChevronsWithNoOverflow() {
        val noteMaxWidth = 997.dp
        assertEquals(44.dp, regularNavChevronWidth(noteMaxWidth))
        assertEquals(
            emptySet<BarTool>(),
            regularToolbarOverflow(barWidth = noteMaxWidth, isMemos = false, hasPageNav = true)
        )
        assertEquals(
            emptySet<BarTool>(),
            regularToolbarOverflow(barWidth = noteMaxWidth, isMemos = true, hasPageNav = true)
        )
    }
}
