package com.boox.day.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DayPageNavigationTest {
    private val day = DayPage("2026-12-12", listOf("a", "b", "c"), openPageId = "c")

    @Test fun arrowsUseTheVisiblePageAndOnlyAppendFromTheEnd() {
        assertNull(day.navigationIndex("a", -1, null))
        assertEquals(0, day.navigationIndex("b", -1, null))
        assertEquals(1, day.navigationIndex("a", 1, null))
        assertEquals(3, day.navigationIndex("c", 1, null))
        val afterAppend = day.copy(pageIds = day.pageIds + "d", openPageId = "d")
        assertEquals("d", afterAppend.pageIds[afterAppend.navigationIndex("c", 1, null)!!])
    }

    @Test fun directTargetsUseTheCurrentListAndIgnoreRemovedPages() {
        assertEquals(2, day.navigationIndex("b", 0, "c"))
        assertNull(day.navigationIndex("a", 0, "removed"))
        assertNull(day.navigationIndex("removed", 1, null))
        assertNull(day.navigationIndex("b", 0, "b"))
    }
}
