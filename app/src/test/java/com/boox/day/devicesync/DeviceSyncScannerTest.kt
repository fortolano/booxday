package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Image
import com.boox.day.data.db.Kv
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.SyncEntityMeta
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.db.Task
import com.boox.day.data.db.TextAnnotation
import com.boox.day.editor.utils.Pen
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceSyncScannerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val go103Geometry = LocalDeviceGeometry(
        canvasWidthPx = 1860,
        canvasHeightPx = 2480,
        physicalDpi = 300,
        tasksCanvasHeightPx = 1400f,
        tasksTopOffsetPx = 2f,
        tasksControlColumnPx = 365.75f
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addCallback(DeviceSyncSchema.CALLBACK)
            .allowMainThreadQueries()
            .build()
        DeviceSyncSchema.setCaptureEnabled(db, true)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun leavingBeforeAChangeNoticeFindsFirstContentOnPreviouslyBlankPages() = runBlocking {
        val scanner = DeviceSyncScanner(
            context, db, "devA", HybridLogicalClock("devA"),
            geometryProvider = { go103Geometry }, isDayReflowed = { false }
        )
        // No observer notification yet, as when leaving immediately after the last edit.
        val watcher = DeviceSyncWatcher(db, this, scanner)
        val sync = db.deviceSyncDao()
        val pages = listOf("ink", "photo", "text", "attachment", "untouched")
        for ((index, id) in pages.withIndex()) {
            db.pageDao().create(Page(id = id, background = "lined"))
            db.dayPageDao().insert(DayPage(date = "2026-12-0${index + 1}", pageIds = listOf(id)))
        }
        assertEquals(0, watcher.scanNow().enqueuedOps)

        db.ImageDao().create(Image(id = "i", pageId = "photo", width = 20, height = 30, uri = "content://test/photo"))
        db.textAnnotationDao().insert(
            TextAnnotation(id = "t", pageId = "text", content = "Note", x = 1f, y = 2f, width = 30f, height = 10f)
        )
        db.attachmentDao().create(
            Attachment(id = "a", pageId = "attachment", filePath = "/test/a.pdf", displayName = "a", fileType = "pdf")
        )
        db.strokeDao().create(
            Stroke(
                id = "s", pageId = "ink", size = 4f, pen = Pen.BALLPEN,
                top = 1f, bottom = 3f, left = 1f, right = 4f,
                points = listOf(StrokePoint(1f, 1f), StrokePoint(4f, 3f))
            )
        )
        watcher.scanNow()
        val queued = sync.getAllOutboxOps()
        assertEquals(
            setOf("ink", "photo", "text", "attachment"),
            queued.filter { it.entityType == DeviceSyncEntityType.PAGE }.map { it.entityId }.toSet()
        )
        assertTrue(queued.any { it.opType == DeviceSyncOpType.STROKE_ADD && it.entityId == "s" })
        val days = queued.filter { it.entityType == DeviceSyncEntityType.DAY_PAGE }
            .map { json.decodeFromString(DayPagePayload.serializer(), it.payloadJson) }
        assertEquals(4, days.size)
        // The attachment alone makes a page shareable, but the wire flag still describes the canvas.
        assertEquals(listOf("attachment"), days.filter { it.isAutoCreatedEmpty }.flatMap { it.pageIds })
        assertEquals(0, watcher.scanNow().enqueuedOps)
        assertEquals(queued, sync.getAllOutboxOps())
    }

    @Test
    fun portableSettingsMergerPreservesDeviceLocalFieldsAndMergesConcurrentPortableEdits() {
        val deviceALocal = AppSettings(
            version = 1,
            firstDayOfWeek = AppSettings.FirstDayOfWeek.Monday,
            timeFormat = AppSettings.TimeFormat.TwelveHour,
            tasksInkCanvasHeight = 1400f,
            tasksInkTopOffset = 2f,
            syncMode = AppSettings.SyncMode.HYBRID,
            showWelcome = false
        )
        val deviceBRemote = AppSettings(
            version = 1,
            firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
            timeFormat = AppSettings.TimeFormat.TwentyFourHour,
            tasksInkCanvasHeight = 900f, // Palma 3 geometry — MUST NEVER leak to Device A!
            tasksInkTopOffset = 4f,
            syncMode = AppSettings.SyncMode.STANDALONE,
            showWelcome = true
        )

        val localHlcs = mapOf(
            "firstDayOfWeek" to "1764950400020-0000-devA",
            "timeFormat" to "1764950400005-0000-devA"
        )
        val remoteHlcs = mapOf(
            "firstDayOfWeek" to "1764950400010-0000-devB",
            "timeFormat" to "1764950400030-0000-devB"
        )

        val (merged, mergedHlcs) = PortableSettingsCodec.mergeAppSettings(
            localSettings = deviceALocal,
            localFieldHlcs = localHlcs,
            remoteFields = PortableSettingsCodec.toFieldMap(deviceBRemote),
            remoteFieldHlcs = remoteHlcs,
            fallbackRemoteHlc = "1764950400001-0000-devB"
        )

        // Portable changes from BOTH devices survive
        assertEquals(AppSettings.FirstDayOfWeek.Monday, merged.firstDayOfWeek)
        assertEquals(AppSettings.TimeFormat.TwentyFourHour, merged.timeFormat)
        assertEquals("1764950400020-0000-devA", mergedHlcs["firstDayOfWeek"])
        assertEquals("1764950400030-0000-devB", mergedHlcs["timeFormat"])

        // Strictly device-local fields remain untouched on Device A
        assertEquals(1400f, merged.tasksInkCanvasHeight, 0.001f)
        assertEquals(2f, merged.tasksInkTopOffset, 0.001f)
        assertEquals(AppSettings.SyncMode.HYBRID, merged.syncMode)
        assertEquals(false, merged.showWelcome)
    }

    @Test
    fun scannerCapturesOnlyTier1DataAssignsSyncTaskIdExcludesSyncedEventsAndPreventsEchoes() = runBlocking {
        val hlc = HybridLogicalClock("devA", wallClock = { 1_764_950_400_000L })
        val scanner = DeviceSyncScanner(
            context = context,
            db = db,
            deviceId = "devA",
            hlc = hlc,
            geometryProvider = { go103Geometry },
            isDayReflowed = { false },
            clock = { 1_764_950_400_000L }
        )

        // Seed Tier 1 Memo page + stroke
        db.pageDao().create(Page(id = "memo-p1"))
        db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("memo-p1"), openPageId = "memo-p1"))
        db.strokeDao().create(
            Stroke(
                id = "s-local",
                size = 4f,
                pen = Pen.BALLPEN,
                top = 10f, bottom = 30f, left = 10f, right = 40f,
                points = listOf(StrokePoint(10f, 10f), StrokePoint(40f, 30f)),
                pageId = "memo-p1"
            )
        )
        // Seed a remote-origin stroke already tracked in sync_entity_meta (must NOT be re-uploaded!)
        db.strokeDao().create(
            Stroke(
                id = "s-remote",
                size = 4f,
                pen = Pen.BALLPEN,
                top = 50f, bottom = 70f, left = 50f, right = 80f,
                points = listOf(StrokePoint(50f, 50f), StrokePoint(80f, 70f)),
                pageId = "memo-p1"
            )
        )
        db.deviceSyncDao().upsertMeta(
            SyncEntityMeta(
                entityType = DeviceSyncEntityType.STROKE,
                entityId = "s-remote",
                lastHlc = "1764950399000-0000-devB",
                contentHash = "remote-hash",
                originDeviceId = "devB"
            )
        )

        // Seed Task page + non-empty task + empty task slot
        db.pageDao().create(Page(id = "task-p1"))
        db.taskDao().insertAll(
            listOf(
                Task(id = "slot-0", dayDate = "2026-12-05", taskPageIndex = 0, rowIndex = 0, pageId = "task-p1", typedText = "Buy milk"),
                Task(id = "slot-1", dayDate = "2026-12-05", taskPageIndex = 0, rowIndex = 1, pageId = "task-p1")
            )
        )

        // Seed 1 strictly local event + 1 Google-synced event (must be excluded!)
        db.localEventDao().insert(
            LocalEvent(id = "local-evt-1", title = "Dentist", dayId = "2026-12-05", startTime = 1_764_950_400_000L, providerId = "LOCAL", syncEnabled = false)
        )
        db.localEventDao().insert(
            LocalEvent(id = "google-evt-1", title = "Standup", dayId = "2026-12-05", startTime = 1_764_950_400_000L, providerId = "GOOGLE", syncEnabled = true, providerEventId = "g1", googleEventId = "g1", syncStatus = SyncStatus.SYNCED)
        )

        // Seed portable APP_SETTINGS
        db.kvDao().set(Kv(APP_SETTINGS_KEY, json.encodeToString(AppSettings(version = 1, firstDayOfWeek = AppSettings.FirstDayOfWeek.Monday))))

        val firstScan = scanner.scan()
        assertTrue("Expected outbox ops on initial scan", firstScan.enqueuedOps > 0)

        val outbox = db.deviceSyncDao().getAllOutboxOps()
        assertTrue(outbox.any { it.entityType == DeviceSyncEntityType.STROKE && it.entityId == "s-local" })
        assertTrue("Remote stroke must never be re-uploaded", outbox.none { it.entityId == "s-remote" })
        assertTrue(outbox.any { it.entityType == DeviceSyncEntityType.LOCAL_EVENT && it.entityId == "local-evt-1" })
        assertTrue("Google-synced event must never enter BooxDay Sync outbox", outbox.none { it.entityId == "google-evt-1" })

        val assignedSyncTaskId = db.taskDao().getById("slot-0")?.syncTaskId
        assertNotNull("Non-empty task slot must receive lazy syncTaskId", assignedSyncTaskId)
        assertNull("Empty task slot must stay null syncTaskId", db.taskDao().getById("slot-1")?.syncTaskId)
        assertTrue(outbox.any { it.entityType == DeviceSyncEntityType.TASK && it.entityId == assignedSyncTaskId })

        // Backfilled authoring dimensions on memo page
        assertEquals(1860, db.pageDao().getById("memo-p1")?.authorCanvasWidth)

        // Second scan with no changes must emit ZERO echo ops
        val secondScan = scanner.scan()
        assertEquals(0, secondScan.enqueuedOps)

        // Deleting local stroke triggers tombstone -> scanner stamps & emits STROKE_DELETE
        db.strokeDao().deleteAll(listOf("s-local"))
        val deleteScan = scanner.scan()
        assertEquals(1, deleteScan.stampedTombstones)
        assertTrue(
            db.deviceSyncDao().getAllOutboxOps().any {
                it.opType == DeviceSyncOpType.STROKE_DELETE && it.entityId == "s-local"
            }
        )
    }
}
