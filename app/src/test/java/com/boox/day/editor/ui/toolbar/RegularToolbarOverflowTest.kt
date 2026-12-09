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
    fun go103AndMiniCTasksBarsPutAddTaskInTheTaskToolsMenu() {
        // Owner, 8 Dec 2026: Add task leaves the bar first (into the task tools menu); the room it leaves
        // brings the full screen switch back, so Memos and Tasks show the same row of icons
        assertEquals(
            setOf(BarTool.QuickAdd),
            regularToolbarOverflow(barWidth = go103Width, isMemos = false, hasPageNav = true)
        )
        assertEquals(
            setOf(BarTool.QuickAdd),
            regularToolbarOverflow(barWidth = 819.dp, isMemos = false, hasPageNav = true)  // Note Mini C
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
        // 13-inch tablets (Note Max, Tab X C): every tool on the bar, Add task too (owner, 8 Dec 2026)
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
