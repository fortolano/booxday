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

    /**
     * Preferences as they are when the process ends right after a write: what was written with
     * `apply()` (to disk later, in the background) is lost, what was written with `commit()` is kept.
     */
    private fun prefsOfAProcessAboutToEnd(real: android.content.SharedPreferences): android.content.SharedPreferences {
        fun editor(realEditor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor {
            lateinit var proxy: android.content.SharedPreferences.Editor
            proxy = java.lang.reflect.Proxy.newProxyInstance(
                javaClass.classLoader, arrayOf(android.content.SharedPreferences.Editor::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "apply" -> null
                    "commit" -> realEditor.commit()
                    else -> { method.invoke(realEditor, *(args ?: emptyArray())); proxy }
                }
            } as android.content.SharedPreferences.Editor
            return proxy
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(android.content.SharedPreferences::class.java)
        ) { _, method, args ->
            if (method.name == "edit") editor(real.edit()) else method.invoke(real, *(args ?: emptyArray()))
        } as android.content.SharedPreferences
    }

    /**
     * The app restarts (the process exits) a few milliseconds after a restore. 7 Dec 2026: the pause
     * was written in the background, was not on disk yet when the process ended, and sync ran
     * unasked after the restart. It has to be saved by the time the call returns.
     */
    @Test
    fun restorePause_isSavedBeforeTheAppRestarts() {
        val signer = DeviceIdentityStore.HmacSigner { "disk:".toByteArray() + it }
        val real = context.getSharedPreferences("restore_gate_disk_${UUID.randomUUID()}", Context.MODE_PRIVATE)
        DeviceIdentityStore(real, signer, uuidGenerator = { "dev-disk" }).apply { ensureIdentity(); syncEnabled = true }
        val endingProcess = DeviceIdentityStore(prefsOfAProcessAboutToEnd(real), signer, uuidGenerator = { "dev-disk" })

        PostRestoreSyncGate.markRestoreCompleted(context, endingProcess)

        // The app after the restart
        val restarted = DeviceIdentityStore(real, signer, uuidGenerator = { "dev-disk" })
        assertEquals("sync after the restart", SyncPausedReason.POST_RESTORE, restarted.pausedReason)
        assertTrue("the choice is still to be made after the restart", restarted.postRestorePending)
    }

    /**
     * Sync stands still before a restore changes a row: the pause is saved first, then a round that
     * was already running is left to end. A restore that changes nothing puts sync back as it was.
     */
    @Test
    fun restoreBegins_withSyncPausedAndNoRoundRunning_andACancelPutsItBack() = runBlocking {
        val store = newStore("dev-begin")
        store.pausedReason = SyncPausedReason.NONE
        var pausedWhenWaitingForTheRound: SyncPausedReason? = null

        val begun = PostRestoreSyncGate.beginRestore(context, store, awaitSyncIdle = { pausedWhenWaitingForTheRound = store.pausedReason })

        assertNotNull("a restore on a synced tablet", begun)
        assertEquals("the pause was saved before waiting for the running round", SyncPausedReason.POST_RESTORE, pausedWhenWaitingForTheRound)
        assertEquals(SyncPausedReason.POST_RESTORE, store.pausedReason)
        assertTrue(store.postRestorePending)

        begun!!.cancel()
        assertEquals("sync after a restore that changed nothing", SyncPausedReason.NONE, store.pausedReason)
        assertFalse(store.postRestorePending)

        store.syncEnabled = false
        assertEquals("sync is off: nothing to pause", null, PostRestoreSyncGate.beginRestore(context, store, awaitSyncIdle = {}))
    }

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

        // Device B already has cloud data ("cloud-page-1"). Hexed: a background no new page starts
        // with, so these pages count as touched without ink (see PageBackgrounds.isPlain)
        dbB.pageDao().create(Page(id = "cloud-page-1", background = "hexed"))
        assertTrue(engineB.syncNow() is SyncRunResult.Success)

        // Device A restores an older manual backup ("backup-page-old") -> PostRestoreSyncGate pauses sync!
        dbA.pageDao().create(Page(id = "backup-page-old", background = "hexed"))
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
        dbA.pageDao().create(Page(id = "restored-authoritative-page", background = "hexed"))
        PostRestoreSyncGate.markRestoreCompleted(context, storeA)
        val before = cloud.readManifest()!!.content
        val known = dbA.deviceSyncDao().maxMetaHlc()
        assertNotNull(known)
        cloud.updateManifest(before.copy(protocolVersion = SyncProtocol.VERSION + 1), null)
        val incompatible = PostRestoreSyncGate.updateOtherDevicesFromThisBackup(context, dbA, storeA, cloud, hlcA)
        assertTrue(incompatible is CompactionResult.Aborted)
        assertEquals(known, dbA.deviceSyncDao().maxMetaHlc())
        assertEquals(SyncPausedReason.POST_RESTORE, storeA.pausedReason)
        cloud.updateManifest(before, null)
        storeA.preSyncBaselinePending = true
        cloud.corruptNextDownload = true
        val damaged = PostRestoreSyncGate.updateOtherDevicesFromThisBackup(context, dbA, storeA, cloud, hlcA)
        assertTrue(damaged is CompactionResult.Aborted)
        assertEquals(before, cloud.readManifest()!!.content)
        assertEquals(SyncPausedReason.POST_RESTORE, storeA.pausedReason)
        assertEquals("Keep the old merge state until the transfer is verified", known, dbA.deviceSyncDao().maxMetaHlc())
        assertEquals(true, storeA.preSyncBaselinePending)
        // The app restarts after a restore. A clock without a previous tick must still stamp the
        // owner's explicit publication as a current change.
        val publishedAt = System.currentTimeMillis() + 5_000L
        val freshClock = HybridLogicalClock("dev-a", wallClock = { publishedAt })
        val editingDuringUpload = object : com.boox.day.devicesync.transport.SyncTransport by cloud {
            override suspend fun uploadSnapshot(fileName: String, localFile: java.io.File): String {
                val path = cloud.uploadSnapshot(fileName, localFile)
                dbA.pageDao().create(Page(id = "during-upload", background = "hexed"))
                DeviceSyncScanner(
                    context, dbA, "dev-a", freshClock, isDayReflowed = { false },
                    preSyncBaselinePending = { storeA.preSyncBaselinePending }
                ).scan()
                return path
            }
        }
        val promoted = PostRestoreSyncGate.updateOtherDevicesFromThisBackup(
            context = context,
            db = dbA,
            identityStore = storeA,
            transport = editingDuringUpload,
            hlc = freshClock
        )
        assertTrue("Expected Compacted restore snapshot, got $promoted", promoted is CompactionResult.Compacted)
        assertEquals(SyncPausedReason.NONE, storeA.pausedReason)
        assertEquals(1L, cloud.readManifest()!!.content.restoreEpoch)
        val during = dbA.deviceSyncDao().getAllOutboxOps().single { it.entityId == "during-upload" }
        assertEquals(publishedAt, HlcTimestamp.parse(during.hlc)!!.wallMs)
        assertEquals(false, storeA.preSyncBaselinePending)

        // Peer Device B pulls the restore snapshot cleanly!
        val pullB = engineB.syncNow() as SyncRunResult.Success
        assertEquals(1L, pullB.appliedSnapshotEpoch)
        assertNotNull(dbB.pageDao().getById("restored-authoritative-page"))
        val restored = dbB.deviceSyncDao().getMeta(
            com.boox.day.data.db.DeviceSyncEntityType.PAGE, "restored-authoritative-page"
        )!!
        assertEquals(publishedAt, HlcTimestamp.parse(restored.lastHlc)!!.wallMs)
    }
}
