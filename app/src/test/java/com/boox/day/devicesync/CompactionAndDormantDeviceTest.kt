package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.TaskSyncSchema
import com.boox.day.data.db.UnifiedOcrPage
import com.boox.day.data.db.UnifiedOcrText
import com.boox.day.editor.utils.Pen
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies AC-10 (Compaction & Dormant-Device Recovery):
 * - Compacts >150 (configurable in test) op files into `Sync/snapshots/epoch_*.json.gz`
 * - Safely prunes ONLY own acked ops (never another peer's ops)
 * - A dormant 3rd device offline > 90 days recovers via the snapshot AND preserves its own offline edits!
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CompactionAndDormantDeviceTest {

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

    private inner class Node(
        val id: String,
        val cloud: FakeSyncTransport,
        val wall: AtomicLong
    ) {
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(TaskSyncSchema.CALLBACK)
            .addCallback(DeviceSyncSchema.CALLBACK)
            .build()
            .also {
                openDbs += it
                DeviceSyncSchema.setCaptureEnabled(it, true)
            }

        val store = DeviceIdentityStore(
            context.getSharedPreferences("compact_${id}_${UUID.randomUUID()}", Context.MODE_PRIVATE),
            DeviceIdentityStore.HmacSigner { "$id:".toByteArray() + it },
            uuidGenerator = { id }
        ).apply { ensureIdentity(); deviceName = id; syncEnabled = true }

        val hlc = HybridLogicalClock(id, wallClock = { wall.get() })
        val scanner = DeviceSyncScanner(context, db, id, hlc, isDayReflowed = { false }, clock = { wall.get() })
        val applier = DeviceSyncApplier(context, db, id, hlc, serializeWrites = false, clock = { wall.get() })
        val reloader = LiveCanvasReloader(context, db, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {})
        val compaction = CompactionManager(
            context = context,
            db = db,
            identityStore = store,
            hlc = hlc,
            minOpFilesToCompact = 5,
            minIntervalBetweenCompactionsMs = 0L,
            clock = { wall.get() }
        )
        val engine = DeviceSyncEngine(
            context = context,
            db = db,
            identityStore = store,
            transport = cloud,
            hlc = hlc,
            scanner = scanner,
            applier = applier,
            reloader = reloader,
            onAfterSyncCompaction = { t, manifest, descriptors ->
                if (store.needsCoverageSnapshot) compaction.compactIfNeeded(t, manifest, descriptors)
            },
            clock = { wall.get() }
        )
    }

    private fun stroke(id: String, pageId: String) = Stroke(
        id = id, size = 4f, pen = Pen.BALLPEN,
        top = 10f, bottom = 50f, left = 10f, right = 100f,
        points = listOf(StrokePoint(10f, 10f), StrokePoint(100f, 50f)),
        pageId = pageId
    )

    private suspend fun Node.compactNow() = compaction.compactIfNeeded(
        cloud, cloud.readManifest()!!.content,
        cloud.listDeviceDescriptors().map { SyncBatchCodec.decodeDeviceDescriptor(it.jsonBytes) },
        force = true
    )

    @Test
    fun changeScanAndRecoverySnapshotCarryOnlyTheSameSuccessfulPlannerText() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = Node("sender", cloud, AtomicLong(1_765_000_000_000L))
        val dao = writer.db.unifiedOcrDao()
        val json = Json { encodeDefaults = true }
        val expected = mutableListOf<String>()
        for ((id, type) in listOf("m" to "MEMO", "b" to "BOOX_NOTE", "low" to "TASK",
            "missing" to "MEMO", "orphan" to "TASK", "t" to "TASK")) {
            if (id != "orphan") dao.upsertOcrPage(
                UnifiedOcrPage(
                    id = id, sourceType = type, sourceId = "source", pageId = "page-$id",
                    sourceCreatedAt = 11, sourceModifiedAt = 12, ocrVersion = 3, ocrAt = 13,
                    status = if (id == "low") "LOW_SIGNAL" else "SUCCESS", textHash = "hash-$id"
                )
            )
            if (id != "missing") dao.upsertOcrText(
                UnifiedOcrText(
                    id = id, sourceType = type, sourceId = "source", pageId = "page-$id",
                    text = "Note $id", textNormalized = "note $id", cleanText = "unused",
                    wordCount = 2, confidence = 0.75f, language = "en", updatedAt = 14
                )
            )
            if (id == "m" || id == "t") expected += json.encodeToString(
                OcrPagePayload.serializer(),
                OcrPagePayload(
                    id, type, "source", "page-$id", 11, 12, 3, 13, "hash-$id",
                    "Note $id", "note $id", null, 2, 0.75f, "en", 14
                )
            )
        }

        writer.scanner.scan()
        val queued = writer.db.deviceSyncDao().getAllOutboxOps().filter { it.opType == DeviceSyncOpType.OCR_UPSERT }
        assertEquals(expected, queued.map { it.payloadJson })
        assertEquals(0, writer.scanner.scan().enqueuedOps)
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertTrue(writer.compactNow() is CompactionResult.Compacted)
        val file = java.io.File.createTempFile("snapshot", ".gz", context.cacheDir)
        try {
            cloud.downloadFile(cloud.listSnapshots().single().remoteIdOrPath, file)
            val ops = SyncBatchCodec.decodeSnapshotFromFile(file).ops.filter { it.type == DeviceSyncOpType.OCR_UPSERT }
            assertEquals(expected.map { json.parseToJsonElement(it) }, ops.map { it.payload })
        } finally {
            file.delete()
        }
    }

    @Test
    fun damagedSnapshotCannotReplaceTheLastGoodCopyOrPruneChanges() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val writer = Node("sender", cloud, wall)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(stroke("first", "p"))
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertTrue(writer.compactNow() is CompactionResult.Compacted)
        val before = cloud.readManifest()!!
        wall.addAndGet(5_000L)
        writer.db.strokeDao().create(stroke("second", "p"))
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        cloud.corruptNextDownload = true
        assertTrue(writer.compactNow() is CompactionResult.Aborted)
        assertEquals(before, cloud.readManifest())
        assertEquals(listOf(2L), cloud.opFileSeqsForDevice("sender"))
        val reader = Node("joining", cloud, wall)
        assertTrue(reader.engine.syncNow() is SyncRunResult.Success)
        assertEquals(setOf("first", "second"), reader.db.strokeDao().getAllStrokes().map { it.id }.toSet())
    }

    @Test
    fun snapshotRecoversWritingWhenTheWritersDeviceListingIsMissing() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val writer = Node("sender", cloud, wall)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(stroke("original", "p"))
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertTrue(writer.compactNow() is CompactionResult.Compacted)
        cloud.deleteFile("devices/sender.json")
        val reader = Node("joining", cloud, wall)
        assertTrue(reader.engine.syncNow() is SyncRunResult.Success)
        assertNotNull(reader.db.strokeDao().getById("original"))
        assertEquals(1L, reader.db.deviceSyncDao().getPeerCursor("sender")!!.lastAppliedSeq)
        assertEquals(0L, reader.db.deviceSyncDao().getPeerCursor("sender")!!.lastSeenAt)
        assertEquals(null, (reader.engine.syncNow() as SyncRunResult.Success).appliedSnapshotEpoch)
    }

    @Test
    fun snapshotFromADifferentRestoreIsNotAcknowledged() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val writer = Node("sender", cloud, wall)
        writer.db.pageDao().create(Page(id = "p", background = "hexed"))
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertTrue(writer.compactNow() is CompactionResult.Compacted)
        val original = cloud.readManifest()!!.content
        cloud.updateManifest(original.copy(restoreEpoch = original.restoreEpoch + 1), null)
        val reader = Node("joining", cloud, wall)
        assertTrue(reader.engine.syncNow() is SyncRunResult.Failed)
        assertTrue(reader.db.deviceSyncDao().getAllPeerCursors().isEmpty())
        cloud.updateManifest(original, null)
        assertTrue(reader.engine.syncNow() is SyncRunResult.Success)
        assertEquals(1L, reader.db.deviceSyncDao().getPeerCursor("sender")!!.lastAppliedSeq)
    }

    @Test
    fun repeatedTruncatedUploadIsReissuedWithVerifiedCoverageAndLaterInk() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val writer = Node("damaged", cloud, wall)
        val reader = Node("joining", cloud, wall)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(stroke("first", "p"))
        cloud.loseReplyOfNextUploads.set(1)
        assertTrue(writer.engine.syncNow() is SyncRunResult.Failed)
        val original = cloud.listOpFiles("damaged", 0L).single()
        val file = java.io.File.createTempFile("partial", ".gz", context.cacheDir)
        try {
            cloud.downloadFile(original.remoteIdOrPath, file)
            file.writeBytes(file.readBytes().copyOf(12))
            cloud.deleteFile(original.remoteIdOrPath)
            cloud.uploadOpFile("damaged", original.fileName, file)
        } finally {
            file.delete()
        }
        assertTrue(writer.engine.syncNow() is SyncRunResult.Failed)
        assertTrue(writer.db.deviceSyncDao().countOutboxOps() > 0)
        wall.addAndGet(5_000L)
        writer.db.strokeDao().create(stroke("later", "p"))
        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertEquals(listOf(1L, 2L), cloud.opFileSeqsForDevice("damaged"))
        assertEquals(2L, cloud.readManifest()!!.content.vectorClock["damaged"])
        assertEquals(0, writer.db.deviceSyncDao().countOutboxOps())
        assertTrue(reader.engine.syncNow() is SyncRunResult.Success)
        assertEquals(listOf("first", "later"), reader.db.strokeDao().getAllStrokes().map { it.id }.sorted())
    }

    @Test
    fun failedCoverageReadBackIsPendingUntilTheNextSuccessfulPublication() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = Node("high", cloud, AtomicLong(1_765_000_000_000L))
        writer.store.lastUploadedSeq = 20L
        writer.db.pageDao().create(Page(id = "p", background = "hexed"))
        cloud.corruptNextDownload = true
        assertTrue((writer.engine.syncNow() as SyncRunResult.Success).updatesPending)
        assertTrue(writer.store.needsCoverageSnapshot)
        assertEquals(0L, writer.store.lastSyncAt)
        assertEquals(0L, cloud.readManifest()!!.content.latestSnapshotEpoch)
        assertTrue(!(writer.engine.syncNow() as SyncRunResult.Success).updatesPending)
        assertEquals(21L, cloud.readManifest()!!.content.vectorClock["high"])
    }

    @Test
    fun newSpaceWithHighUploadCounterPublishesCoverageWithoutPruning() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val writer = Node("returning", cloud, wall)
        val reader = Node("joining", cloud, wall)
        writer.store.lastUploadedSeq = 40L
        writer.store.lastJoinedSpaceId = "prior-space"
        writer.db.pageDao().create(Page(id = "written"))
        writer.db.strokeDao().create(stroke("original", "written"))

        assertTrue(writer.engine.syncNow() is SyncRunResult.Success)
        assertEquals(listOf(41L), cloud.opFileSeqsForDevice("returning"))
        assertEquals(41L, cloud.readManifest()!!.content.vectorClock["returning"])
        assertTrue(reader.engine.syncNow() is SyncRunResult.Success)
        assertEquals(41L, reader.db.deviceSyncDao().getPeerCursor("returning")!!.lastAppliedSeq)
        assertNotNull(reader.db.strokeDao().getById("original"))
    }

    @Test
    fun ac10_compactionPrunesOnlyOwnAckedOps_andDormantDeviceRecoversWithoutLosingOfflineEdits() = runBlocking {
        val cloud = FakeSyncTransport()
        val wall = AtomicLong(1_765_000_000_000L)
        val devA = Node("dev-a", cloud, wall)
        val devB = Node("dev-b", cloud, wall)
        val dormantC = Node("dev-c", cloud, wall)

        // All 3 devices initially sync page-0 (Hexed: a background no new page starts with, so the
        // page counts as touched without ink; plain patterns no longer do, see PageBackgrounds.isPlain)
        devA.db.pageDao().create(Page(id = "page-0", background = "hexed"))
        assertTrue(devA.engine.syncNow() is SyncRunResult.Success)
        assertTrue(devB.engine.syncNow() is SyncRunResult.Success)
        assertTrue(dormantC.engine.syncNow() is SyncRunResult.Success)

        // Device C goes OFFLINE for 100 days (> 90-day active window), making an offline edit on its own page!
        dormantC.db.pageDao().create(Page(id = "page-dormant-c"))
        dormantC.db.strokeDao().create(stroke("stroke-from-dormant-c", "page-dormant-c"))

        // Advance time by 100 days while A and B exchange 6 op batches
        val hundredDaysMs = 100L * 24 * 60 * 60 * 1000
        wall.addAndGet(hundredDaysMs)
        for (i in 1..6) {
            wall.addAndGet(1_000L)
            devA.db.pageDao().create(Page(id = "page-a-$i"))
            devA.db.strokeDao().create(stroke("stroke-a-$i", "page-a-$i"))
            assertTrue(devA.engine.syncNow() is SyncRunResult.Success)
            assertTrue(devB.engine.syncNow() is SyncRunResult.Success)
        }
        // Device B also writes 1 op batch of its own
        devB.db.pageDao().create(Page(id = "page-b-1", background = "hexed"))
        assertTrue(devB.engine.syncNow() is SyncRunResult.Success)
        assertTrue(devA.engine.syncNow() is SyncRunResult.Success)

        val opsBeforeCompactionA = cloud.opFileCountForDevice("dev-a")
        val opsBeforeCompactionB = cloud.opFileCountForDevice("dev-b")
        assertTrue("Expected >= 6 op files from A", opsBeforeCompactionA >= 6)
        assertEquals(1, opsBeforeCompactionB)

        // Trigger compaction on Device A:
        // - Active peer B has acked all of A's ops; dormant C (>90d) does not block pruning!
        // - MUST prune A's own acked ops AND MUST NOT delete B's op file!
        val manifest = cloud.readManifest()!!.content
        val descriptors = cloud.listDeviceDescriptors().map { SyncBatchCodec.decodeDeviceDescriptor(it.jsonBytes) }
        val res = devA.compaction.compactIfNeeded(cloud, manifest, descriptors)
        assertTrue("Expected Compacted, got $res", res is CompactionResult.Compacted)
        res as CompactionResult.Compacted
        assertEquals(1L, res.epoch)
        assertEquals(opsBeforeCompactionA, res.prunedOwnOpFiles)
        assertEquals("A's own compacted ops should be pruned", 0, cloud.opFileCountForDevice("dev-a"))
        assertEquals("Single-writer rule: A MUST NOT delete B's op files!", 1, cloud.opFileCountForDevice("dev-b"))
        assertEquals(1, cloud.snapshotCount())

        // Now Dormant Device C wakes up after 100 days offline and syncs!
        wall.addAndGet(5_000L)
        val wakeResult = dormantC.engine.syncNow() as SyncRunResult.Success
        assertEquals("Dormant C must recover via epoch 1 snapshot", 1L, wakeResult.appliedSnapshotEpoch)

        // Dormant C has ALL of A's 6 pages, B's page, AND its own offline page/stroke!
        for (i in 1..6) {
            assertNotNull("Dormant C missing page-a-$i from snapshot", dormantC.db.pageDao().getById("page-a-$i"))
        }
        assertNotNull("Dormant C missing page-b-1", dormantC.db.pageDao().getById("page-b-1"))
        assertNotNull("Dormant C lost its own offline page!", dormantC.db.pageDao().getById("page-dormant-c"))
        assertEquals(1, dormantC.db.strokeDao().getAllForPage("page-dormant-c").size)

        // Device A syncs and receives Dormant C's offline edit!
        assertTrue(devA.engine.syncNow() is SyncRunResult.Success)
        assertNotNull("Device A should receive Dormant C's offline page", devA.db.pageDao().getById("page-dormant-c"))
    }
}
