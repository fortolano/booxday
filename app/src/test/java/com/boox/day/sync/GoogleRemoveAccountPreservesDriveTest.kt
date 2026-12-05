package com.boox.day.sync

import com.boox.day.sync.provider.GoogleCalendarProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleRemoveAccountPreservesDriveTest {

    @Test
    fun revokesOnlyWhenNoOtherGoogleFeatureUsesAccount() {
        assertTrue(
            GoogleCalendarProvider.shouldRevokeGoogleAccess(
                driveBackupUsesGoogle = false,
                googleTasksActive = false,
                multiDeviceSyncUsesGoogle = false
            )
        )
        assertFalse(
            "Drive backup active must keep Google tokens",
            GoogleCalendarProvider.shouldRevokeGoogleAccess(
                driveBackupUsesGoogle = true,
                googleTasksActive = false,
                multiDeviceSyncUsesGoogle = false
            )
        )
        assertFalse(
            "Google Tasks active must keep Google tokens",
            GoogleCalendarProvider.shouldRevokeGoogleAccess(
                driveBackupUsesGoogle = false,
                googleTasksActive = true,
                multiDeviceSyncUsesGoogle = false
            )
        )
        assertFalse(
            "Multi-Device Sync on Google Drive must keep Google tokens",
            GoogleCalendarProvider.shouldRevokeGoogleAccess(
                driveBackupUsesGoogle = false,
                googleTasksActive = false,
                multiDeviceSyncUsesGoogle = true
            )
        )
    }
}
