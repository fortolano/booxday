package com.boox.day.ui.dialogs

import org.junit.Assert.assertEquals
import org.junit.Test

/** What the startup window shows as on (owner's rules, 10 Dec 2026). */
class StartupPermissionsTest {

    @Test
    fun `reminders show on only when BooxDay's reminders and Android's notifications are both on`() {
        assertEquals(emptySet<StartupPermission>(), startupAllowed(files = false, remindersOn = true, notifications = false, microphone = false))
        assertEquals(emptySet<StartupPermission>(), startupAllowed(files = false, remindersOn = false, notifications = true, microphone = false))
        assertEquals(setOf(StartupPermission.REMINDERS), startupAllowed(files = false, remindersOn = true, notifications = true, microphone = false))
    }

    @Test
    fun `files and microphone follow what Android allows`() {
        assertEquals(
            setOf(StartupPermission.FILES, StartupPermission.MICROPHONE),
            startupAllowed(files = true, remindersOn = false, notifications = false, microphone = true)
        )
    }
}
