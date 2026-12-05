package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Page
import com.boox.day.data.db.TaskSyncSchema
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Verifies AC-11 (Post-Backup-Restore Safety Gate):
 * - Restoring a backup when Multi-Device Sync is active pauses sync with `POST_RESTORE` so
 *   automatic sync never silently clobbers or deletes peer tablets' data.
 * - Tests all 3 user recovery choices:
 *   1. Keep Sync Paused
 *   2. Merge With Current Synced Data
 *   3. Update Other Devices From This Backup (`restoreEpoch` snapshot)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PostRestoreSyncPauseTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<AppDatabase>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .addCallback(TaskSyncSchema.CALLBACK)
        .addCallback(DeviceSyncSchema.CALLBACK)
        .build()
        .also {
            openDbs += it
            DeviceSyncSchema.setCaptureEnabled(it, true)
        }

    private fun newStore(id: String) = DeviceIdentityStore(
        context.getSharedPreferences("restore_gate_${id}_${UUID.randomUUID()}", Context.MODE_PRIVATE),
        DeviceIdentityStore.HmacSigner { "$id:".toByteArray() + it },
        uuidGenerator = { id }
    ).apply { ensureIdentity(); deviceName = id; syncEnabled = true }

    @Test
    fun ac11_postRestorePausesAutomaticSync_untilUserExplicitlyChoosesMergeOrPromote() = runBlocking {
        val cloud = FakeSyncTransport()
        val dbA = newDb()
        val dbB = newDb()
        val storeA = newStore("dev-a")
        val storeB = newStore("dev-b")
        val hlcA = HybridLogicalClock("dev-a")
        val hlcB = HybridLogicalClock("dev-b")

        val engineA = DeviceSyncEngine(
            context, dbA, storeA, cloud, hlcA,
            applier = DeviceSyncApplier(context, dbA, "dev-a", hlcA, serializeWrites = false),
            reloader = LiveCanvasReloader(context, dbA, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {})
        )
        val engineB = DeviceSyncEngine(
            context, dbB, storeB, cloud, hlcB,
            applier = DeviceSyncApplier(context, dbB, "dev-b", hlcB, serializeWrites = false),
            reloader = LiveCanvasReloader(context, dbB, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {})
        )

        // Device B already has cloud data ("cloud-page-1")
        dbB.pageDao().create(Page(id = "cloud-page-1", background = "lined"))
        assertTrue(engineB.syncNow() is SyncRunResult.Success)

        // Device A restores an older manual backup ("backup-page-old") -> PostRestoreSyncGate pauses sync!
        dbA.pageDao().create(Page(id = "backup-page-old", background = "lined"))
        PostRestoreSyncGate.markRestoreCompleted(context, storeA)
        assertTrue(storeA.postRestorePending)
        assertEquals(SyncPausedReason.POST_RESTORE, storeA.pausedReason)

        // Automatic sync MUST refuse to run while paused!
        val blocked = engineA.syncNow()
        assertTrue("Sync must stay paused after restore, got $blocked", blocked is SyncRunResult.Paused)
        assertEquals(SyncPausedReason.POST_RESTORE, (blocked as SyncRunResult.Paused).reason)

        // Choice 1: Keep Sync Paused -> leaves pausedReason = POST_RESTORE, still refuses automatic sync
        PostRestoreSyncGate.keepSyncPaused(storeA, disableSync = false)
        assertFalse(storeA.postRestorePending)
        assertEquals(SyncPausedReason.POST_RESTORE, storeA.pausedReason)
        assertTrue(engineA.syncNow() is SyncRunResult.Paused)

        // Choice 2: Merge With Current Synced Data -> unpauses and merges cloud + restored backup cleanly!
        PostRestoreSyncGate.mergeWithCurrentSyncedData(dbA, storeA)
        assertEquals(SyncPausedReason.NONE, storeA.pausedReason)
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertNotNull("Backup page preserved after merge", dbA.pageDao().getById("backup-page-old"))
        assertNotNull("Cloud page merged in cleanly", dbA.pageDao().getById("cloud-page-1"))

        // Choice 3: Update Other Devices From This Backup -> publishes restoreEpoch snapshot picked up by B!
        dbA.pageDao().create(Page(id = "restored-authoritative-page", background = "lined"))
        PostRestoreSyncGate.markRestoreCompleted(context, storeA)
        val promoted = PostRestoreSyncGate.updateOtherDevicesFromThisBackup(
            context = context,
            db = dbA,
            identityStore = storeA,
            transport = cloud,
            hlc = hlcA
        )
        assertTrue("Expected Compacted restore snapshot, got $promoted", promoted is CompactionResult.Compacted)
        assertEquals(SyncPausedReason.NONE, storeA.pausedReason)
        assertEquals(1L, cloud.readManifest()!!.content.restoreEpoch)

        // Peer Device B pulls the restore snapshot cleanly!
        val pullB = engineB.syncNow() as SyncRunResult.Success
        assertEquals(1L, pullB.appliedSnapshotEpoch)
        assertNotNull(dbB.pageDao().getById("restored-authoritative-page"))
    }
}
