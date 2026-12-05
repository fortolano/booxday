package com.boox.day.sync

import android.app.Application
import android.content.Context
import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Page
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.ensureImagesFolder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EventMemoRelinkTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun relinkEventMovesMeetingMemoPagesFromLocalIdToCloudIdAndBack() = runBlocking {
        db.pageDao().create(Page(id = "memo-1", linkedEventId = "local-uuid-1"))
        db.pageDao().create(Page(id = "memo-2", linkedEventId = "local-uuid-1"))
        db.pageDao().create(Page(id = "memo-other", linkedEventId = "other-evt"))

        // Offline local event uploaded to cloud -> relinked to cloud ID
        db.pageDao().relinkEvent("local-uuid-1", "google-evt-99")
        assertEquals("google-evt-99", db.pageDao().getById("memo-1")?.linkedEventId)
        assertEquals("google-evt-99", db.pageDao().getById("memo-2")?.linkedEventId)
        assertEquals("other-evt", db.pageDao().getById("memo-other")?.linkedEventId)

        // Cloud event moved back to local-only -> relinked to new local ID
        db.pageDao().relinkEvent("google-evt-99", "local-uuid-2")
        assertEquals("local-uuid-2", db.pageDao().getById("memo-1")?.linkedEventId)
        assertEquals("local-uuid-2", db.pageDao().getById("memo-2")?.linkedEventId)
    }

    @Test
    fun backupArchivePreservesSubfolderedImagePathsAndRejectsTraversal() {
        val imagesDir = ensureImagesFolder(context)
        val subDir = File(imagesDir, "2026-12").apply { mkdirs() }
        val imgFile = File(subDir, "diagram.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        try {
            val rel = BackupArchive.relativeOwnedImagePath(context, imgFile)
            assertEquals("2026-12/diagram.png", rel)
            assertEquals("2026-12/diagram.png", BackupArchive.extractOwnedImageFileName(imgFile.toUri().toString()))
            assertNull(BackupArchive.extractOwnedImageFileName("file:///data/user/0/com.boox.day/files/booxdaydb/images/../secret.txt"))

            val jsonTemp = File.createTempFile("bk-json", ".json", context.cacheDir).apply { writeText("{}") }
            val zipOut = File.createTempFile("bk-zip", ".zip", context.cacheDir)
            try {
                BackupArchive.writeZipArchive(jsonTemp, zipOut, mapOf(rel!! to imgFile), emptyList())
                val extracted = BackupArchive.extractBundledImagesToStaging(context, zipOut)!!
                assertTrue("2026-12/diagram.png" in extracted.fileNames)
                imgFile.delete()
                extracted.commit(context)
                assertTrue("Restored subfoldered image must exist at exact relative path", imgFile.isFile)
            } finally {
                jsonTemp.delete()
                zipOut.delete()
            }
        } finally {
            imgFile.delete()
            subDir.delete()
        }
    }
}
