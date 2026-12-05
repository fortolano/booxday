package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Image
import com.boox.day.data.db.Page
import com.boox.day.data.db.TaskSyncSchema
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Verifies content-addressed media blob upload deduplication, SHA-256 verification on download,
 * and path-traversal rejection in [BlobManager].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BlobDeduplicationTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<AppDatabase>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "booxdaydb").deleteRecursively()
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

    @Test
    fun identicalImageUsedAcrossMultiplePages_uploadsBlobExactlyOnce_andDownloadsVerifiedOnPeer() = runBlocking {
        val cloud = FakeSyncTransport()
        val dbA = newDb()
        val dbB = newDb()

        val idStoreA = DeviceIdentityStore(
            context.getSharedPreferences("blob_a_${UUID.randomUUID()}", Context.MODE_PRIVATE),
            DeviceIdentityStore.HmacSigner { "a:".toByteArray() + it },
            uuidGenerator = { "dev-a" }
        ).apply { ensureIdentity(); syncEnabled = true }
        val idStoreB = DeviceIdentityStore(
            context.getSharedPreferences("blob_b_${UUID.randomUUID()}", Context.MODE_PRIVATE),
            DeviceIdentityStore.HmacSigner { "b:".toByteArray() + it },
            uuidGenerator = { "dev-b" }
        ).apply { ensureIdentity(); syncEnabled = true }

        val blobMgrA = BlobManager(context, dbA)
        val blobMgrB = BlobManager(context, dbB)

        val engineA = DeviceSyncEngine(
            context = context, db = dbA, identityStore = idStoreA, transport = cloud,
            applier = DeviceSyncApplier(context, dbA, "dev-a", HybridLogicalClock("dev-a"), serializeWrites = false),
            reloader = LiveCanvasReloader(context, dbA, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {}),
            onUploadPendingBlobs = { blobMgrA.uploadPendingBlobs(it) },
            onDownloadMissingBlobs = { blobMgrA.downloadMissingBlobs(it) }
        )
        val engineB = DeviceSyncEngine(
            context = context, db = dbB, identityStore = idStoreB, transport = cloud,
            applier = DeviceSyncApplier(context, dbB, "dev-b", HybridLogicalClock("dev-b"), serializeWrites = false),
            reloader = LiveCanvasReloader(context, dbB, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {}),
            onUploadPendingBlobs = { blobMgrB.uploadPendingBlobs(it) },
            onDownloadMissingBlobs = { blobMgrB.downloadMissingBlobs(it) }
        )

        // Create TWO identical PNG files under filesDir/booxdaydb/images/ referenced by 2 different pages
        val imgDir = File(context.filesDir, "booxdaydb/images").apply { mkdirs() }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4, 5, 6, 7, 8)
        val file1 = File(imgDir, "sub/sticker1.png").apply { parentFile?.mkdirs(); writeBytes(pngBytes) }
        val file2 = File(imgDir, "sub/sticker2.png").apply { writeBytes(pngBytes) } // exact same SHA-256!

        dbA.pageDao().create(Page(id = "p1"))
        dbA.pageDao().create(Page(id = "p2"))
        dbA.ImageDao().create(Image(id = "img-1", width = 100, height = 100, uri = Uri.fromFile(file1).toString(), pageId = "p1"))
        dbA.ImageDao().create(Image(id = "img-2", width = 100, height = 100, uri = Uri.fromFile(file2).toString(), pageId = "p2"))

        // Sync Device A -> content-addressed blob MUST be uploaded ONCE despite 2 pages referencing it!
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertEquals("Identical content must deduplicate to 1 cloud blob upload", 1, cloud.uploadBlobCallCount.get())
        assertEquals(1, cloud.blobCount())

        // Delete local files to simulate clean second tablet (Device B)
        file1.delete()
        file2.delete()

        // Sync Device B -> downloads blob with SHA-256 verification to disk!
        assertTrue(engineB.syncNow() is SyncRunResult.Success)
        assertTrue("Blob file should be restored on peer", file1.isFile || file2.isFile)
        val restored = if (file1.isFile) file1 else file2
        assertArrayEquals(pngBytes, restored.readBytes())
        assertEquals(2, dbB.ImageDao().getAllImages().size)

        // Path traversal must always be rejected
        assertNull(blobMgrB.resolveSafeLocalFile("../secret.txt"))
        assertNull(blobMgrB.resolveSafeLocalFile("/etc/passwd"))
    }
}
