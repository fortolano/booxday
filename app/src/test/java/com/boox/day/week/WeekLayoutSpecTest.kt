package com.boox.day.week

import com.boox.day.ui.theme.LayoutProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D7: tablets keep two columns of four cells; Palma 3 switches to one column of seven bands. */
class WeekLayoutSpecTest {
    @Test
    fun everyTabletGetsAtLeastFiveLinesADay() {
        val sizes = listOf(572 to 772, 674 to 896, 773 to 1031, 997 to 1330)
        sizes.forEach { (w, h) ->
            val spec = WeekLayoutSpec.of(w, h)
            assertTrue("$w x $h", spec.linesPerDay >= 5)
            assertFalse("Tablet $w x $h must stay 2-column", spec.singleColumn)
            assertFalse("Tablet $w x $h must not trigger Palma breakpoint", LayoutProfiles.isPalmaDimensions(w.toFloat(), h.toFloat()))
        }
        assertTrue(WeekLayoutSpec.of(572, 772).compact)
        assertFalse(WeekLayoutSpec.of(674, 896).compact)
    }

    @Test
    fun palmaSwitchesToSingleColumnSevenBandsWithoutTouchingGo6() {
        assertTrue(LayoutProfiles.isPalmaDimensions(439.5f, 878.9f))
        assertTrue(LayoutProfiles.isPalmaDimensions(440f, 834f))
        assertFalse(LayoutProfiles.isPalmaDimensions(572f, 772f))

        val palmaFull = WeekLayoutSpec.of(440, 880)
        assertTrue(palmaFull.singleColumn)
        assertTrue(palmaFull.compact)
        assertTrue("Palma full height fits >= 3 lines/day, got ${palmaFull.linesPerDay}", palmaFull.linesPerDay >= 3)

        val palmaWithSysBars = WeekLayoutSpec.of(440, 834)
        assertTrue(palmaWithSysBars.singleColumn)
        assertTrue("Palma with Android bars fits >= 3 lines/day, got ${palmaWithSysBars.linesPerDay}", palmaWithSysBars.linesPerDay >= 3)
    }

    @Test
    fun aBusyDayOpensWholeWhereTheScreenAllows() {
        assertEquals(10, WeekLayoutSpec.sheetRows(772))
        assertEquals(14, WeekLayoutSpec.sheetRows(1031))
    }

    @Test
    fun timesFollowTheSettingAndTheSize() {
        assertEquals("9:00 AM", WeekLayoutSpec.timeText(540, use24Hour = false, compact = false))
        assertEquals("9a", WeekLayoutSpec.timeText(540, use24Hour = false, compact = true))
        assertEquals("12:30p", WeekLayoutSpec.timeText(750, use24Hour = false, compact = true))
        assertEquals("12a", WeekLayoutSpec.timeText(0, use24Hour = false, compact = true))
        assertEquals("13:00", WeekLayoutSpec.timeText(780, use24Hour = true, compact = true))
    }
}
