package com.boox.day.ui.dialogs

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.devicesync.CloudPreviewInfo
import com.boox.day.devicesync.DeviceSyncRuntime
import com.boox.day.devicesync.DeviceSyncUiStatus
import com.boox.day.devicesync.SyncPausedReason
import com.boox.day.devicesync.SyncProviderId
import com.boox.day.devicesync.SyncRunResult
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.ui.attention.AttentionInputs
import com.boox.day.ui.attention.SettingsAttentionRules
import com.boox.day.ui.attention.SettingsPlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies Phase 6 E-Ink UI layout across Go 10.3, Go 6, and Palma 3 screen widths,
 * plus `SettingsAttentionRules`, `BooxFreezeTip.shouldShow`, and privacy-safe diagnostics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w1200dp-h2400dp-mdpi")
class MultiDeviceSyncRenderTest {

    private data class TabletProfile(val name: String, val widthDp: Int, val density: Float)

    private val tablets = listOf(
        TabletProfile("Go 10.3", widthDp = 773, density = 385f / 160f),
        TabletProfile("Go 6", widthDp = 572, density = 300f / 160f),
        TabletProfile("Palma 3", widthDp = 439, density = 300f / 160f)
    )

    private fun measureCard(profile: TabletProfile, content: @Composable () -> Unit): Rect {
        var measured = Rect.Zero
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(profile.density, 1f)) {
                Box(
                    Modifier
                        .width(profile.widthDp.dp)
                        .background(Color.White)
                ) {
                    Box(Modifier.onGloballyPositioned { measured = it.boundsInRoot() }) {
                        content()
                    }
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        return measured
    }

    @Test
    fun allSyncScreensRenderCleanlyOnGo103_Go6_and_Palma3() {
        val samplePeers = listOf(
            SyncPeerCursor(
                peerDeviceId = "peer-minic-1234",
                displayName = "BOOX Note Mini C",
                model = "NoteMiniC",
                lastAppliedSeq = 14,
                appliedSnapshotEpoch = 1,
                lastSeenAt = 1_765_000_000_000L,
                screenWidthPx = 1536,
                screenHeightPx = 2048
            )
        )
        val connectedStatus = DeviceSyncUiStatus(
            enabled = true,
            lastSyncSummary = "Updated memos from BOOX Note Mini C",
            provider = SyncProviderId.GOOGLE_DRIVE,
            accountLabel = "alex@gmail.com",
            deviceId = "dev-go103-abcd",
            deviceName = "BOOX Go 10.3",
            intervalHours = 1,
            lastSyncAt = 1_765_000_000_000L,
            peers = samplePeers
        )

        val cases: List<Pair<String, Pair<DeviceSyncUiStatus, SyncDialogScreen>>> = listOf(
            "choose-cloud" to (DeviceSyncUiStatus() to SyncDialogScreen.ChooseCloud),
            "webdav-form" to (DeviceSyncUiStatus() to SyncDialogScreen.WebDavForm),
            "trust-cert" to (DeviceSyncUiStatus() to SyncDialogScreen.TrustServerCert(
                url = "https://nc.local", username = "alex", password = "pw",
                sha256 = "AA:BB:CC:DD:EE:FF", subject = "CN=nc.local"
            )),
            "merge-preview" to (DeviceSyncUiStatus(deviceName = "BOOX Go 10.3") to SyncDialogScreen.MergePreview(
                provider = SyncProviderId.GOOGLE_DRIVE,
                preview = CloudPreviewInfo(
                    rootState = SyncRootState.Ready("space-1", "root-1"),
                    remotePeerNames = listOf("Note Mini C"),
                    localPageCount = 5,
                    localTaskCount = 8,
                    localEventCount = 2
                ),
                googleEmail = "alex@gmail.com"
            )),
            "dashboard" to (connectedStatus to SyncDialogScreen.ConnectedDashboard),
            "dashboard-syncing" to (connectedStatus.copy(isSyncing = true, syncPhase = "Getting updates from BOOX Note Mini C") to SyncDialogScreen.ConnectedDashboard),
            "connected-devices" to (connectedStatus to SyncDialogScreen.ConnectedDevices),
            "options-recovery" to (connectedStatus to SyncDialogScreen.OptionsAndRecovery),
            "confirm-turn-off" to (connectedStatus to SyncDialogScreen.ConfirmTurnOff),
            "confirm-remove-peer" to (connectedStatus to SyncDialogScreen.ConfirmRemovePeer(samplePeers.first())),
            "post-restore" to (connectedStatus.copy(pausedReason = SyncPausedReason.POST_RESTORE) to SyncDialogScreen.ConnectedDashboard),
            "mass-delete" to (connectedStatus.copy(pausedReason = SyncPausedReason.MASS_DELETE_GUARD, pendingMassDeleteCount = 27) to SyncDialogScreen.ConnectedDashboard),
            "trashed-folder" to (connectedStatus.copy(pausedReason = SyncPausedReason.TRASHED_FOLDER) to SyncDialogScreen.ConnectedDashboard)
        )

        for (tablet in tablets) {
            val maxWidthPx = tablet.widthDp * tablet.density + 2f
            for ((label, statePair) in cases) {
                val (status, screen) = statePair
                val bounds = measureCard(tablet) {
                    MultiDeviceSyncDialogCard(status = status, screen = screen)
                }
                assertTrue("${tablet.name}/$label width must be > 0", bounds.width > 0f)
                assertTrue("${tablet.name}/$label height must be > 0", bounds.height > 0f)
                assertTrue(
                    "${tablet.name}/$label width (${bounds.width}) overflowed viewport ($maxWidthPx)",
                    bounds.width <= maxWidthPx
                )
            }
        }
    }

    @Test
    fun settingsAttention_includesMultiDeviceSyncOnlyWhenActionable() {
        val base = AttentionInputs(
            aiEnabled = false,
            hasKey = false,
            failingPicks = 0,
            remindersOn = false,
            notificationsAllowed = true,
            reminderChannelsOn = true,
            batteryOk = true,
            booxNotesUsed = false,
            booxNotesAccess = true,
            accountsToReconnect = 0,
            taskSyncNeeds = null,
            multiDeviceSyncNeeds = null
        )
        assertTrue(SettingsAttentionRules.items(base).isEmpty())

        val withIssue = base.copy(multiDeviceSyncNeeds = "BooxDay/Sync folder is missing in cloud storage")
        val items = SettingsAttentionRules.items(withIssue)
        assertEquals(1, items.size)
        assertEquals(SettingsPlace.MULTI_DEVICE_SYNC, items[0].place)
    }

    @Test
    fun booxFreezeTip_showsWhenOnlyMultiDeviceSyncIsEnabledOnBoox() {
        assertTrue(
            BooxFreezeTip.shouldShow(
                isBoox = true,
                alreadyShown = false,
                welcomePending = false,
                remindersOn = false,
                backgroundSyncOn = false,
                taskSyncOn = false,
                multiDeviceSyncOn = true
            )
        )
        assertFalse(
            BooxFreezeTip.shouldShow(
                isBoox = false,
                alreadyShown = false,
                welcomePending = false,
                remindersOn = false,
                backgroundSyncOn = false,
                taskSyncOn = false,
                multiDeviceSyncOn = true
            )
        )
    }

    @Test
    fun diagnosticsText_containsMetadataOnly_andZeroSecrets() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val diag = DeviceSyncRuntime.buildDiagnosticsText(context)
        assertTrue(diag.contains("BooxDay Multi-Device Sync Diagnostics"))
        assertTrue(diag.contains("Device ID prefix:"))
        assertFalse(diag.contains("password", ignoreCase = true))
        assertFalse(diag.contains("Bearer", ignoreCase = true))
    }

    @Test
    fun syncSummary_andRelativeTime_arePlainEnglish() {
        assertEquals(
            "Everything is up to date",
            DeviceSyncRuntime.formatSyncSummary(
                SyncRunResult.Success(pulledOps = 0, pushedOps = 0, pushedBatches = 0),
                "Google Drive"
            )
        )
        assertEquals(
            "Sent your latest edits to Google Drive",
            DeviceSyncRuntime.formatSyncSummary(
                SyncRunResult.Success(pulledOps = 0, pushedOps = 4, pushedBatches = 1),
                "Google Drive"
            )
        )
        assertEquals(
            "Updated memos from BOOX Note Mini C",
            DeviceSyncRuntime.formatSyncSummary(
                SyncRunResult.Success(
                    pulledOps = 7,
                    pushedOps = 0,
                    pushedBatches = 0,
                    updatedMemoPages = 1,
                    pulledFromPeerNames = listOf("BOOX Note Mini C")
                ),
                "Google Drive"
            )
        )
        assertEquals(
            "Sent your edits and updated from BOOX Palma 3",
            DeviceSyncRuntime.formatSyncSummary(
                SyncRunResult.Success(
                    pulledOps = 3,
                    pushedOps = 2,
                    pushedBatches = 1,
                    updatedMemoPages = 1,
                    pulledFromPeerNames = listOf("BOOX Palma 3")
                ),
                "Google Drive"
            )
        )

        val now = 1_765_000_000_000L
        assertEquals("just now", formatRelativeTime(now - 25_000L, now))
        assertEquals("4 min ago", formatRelativeTime(now - 4 * 60_000L, now))
        assertEquals("never", formatRelativeTime(0L, now))
    }
}
