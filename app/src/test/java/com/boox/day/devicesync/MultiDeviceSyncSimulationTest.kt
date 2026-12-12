package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.ConnectedAccountEntity
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Kv
import com.boox.day.data.db.LocalCalendar
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskSyncSchema
import com.boox.day.data.db.TextAnnotation
import com.boox.day.editor.utils.Pen
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * 4-Device Multi-Device Sync Simulation Suite covering AC-1, AC-2, AC-3, AC-4, AC-5, AC-6, AC-7,
 * AC-8, and AC-12 across Go 10.3, Note Mini C (Kaleido 3), Go 6, and Palma 3 screen profiles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MultiDeviceSyncSimulationTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<AppDatabase>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val geomGo103 = LocalDeviceGeometry(
        canvasWidthPx = 1860, canvasHeightPx = 2480, physicalDpi = 300,
        tasksCanvasHeightPx = 1520f, tasksTopOffsetPx = 120f, tasksControlColumnPx = 365.75f
    )
    private val geomNoteMiniC = LocalDeviceGeometry(
        canvasWidthPx = 1536, canvasHeightPx = 2048, physicalDpi = 300,
        tasksCanvasHeightPx = 1250f, tasksTopOffsetPx = 100f, tasksControlColumnPx = 285f
    )
    private val geomGo6 = LocalDeviceGeometry(
        canvasWidthPx = 1072, canvasHeightPx = 1448, physicalDpi = 300,
        tasksCanvasHeightPx = 920f, tasksTopOffsetPx = 80f, tasksControlColumnPx = 217.5f
    )
    private val geomPalma3 = LocalDeviceGeometry(
        canvasWidthPx = 824, canvasHeightPx = 1648, physicalDpi = 300,
        tasksCanvasHeightPx = 1020f, tasksTopOffsetPx = 80f, tasksControlColumnPx = 165f
    )

    private inner class SimDevice(
        val id: String,
        val name: String,
        val geometry: LocalDeviceGeometry,
        val transport: FakeSyncTransport,
        initialWallMs: Long = 1_765_000_000_000L
    ) {
        val wallClock = AtomicLong(initialWallMs)
        @Volatile var stylusActive: Boolean = false
        @Volatile var activeMemoPageId: String? = null
        val forceUpdateCount = AtomicInteger(0)

        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(TaskSyncSchema.CALLBACK)
            .addCallback(DeviceSyncSchema.CALLBACK)
            .build()
            .also {
                openDbs += it
                DeviceSyncSchema.setCaptureEnabled(it, true)
            }

        val identityStore: DeviceIdentityStore = DeviceIdentityStore(
            prefs = context.getSharedPreferences("sim_device_${id}_${UUID.randomUUID()}", Context.MODE_PRIVATE),
            hmacSigner = DeviceIdentityStore.HmacSigner { data -> "sig-$id:".toByteArray() + data },
            defaultModelName = { name },
            uuidGenerator = { id }
        ).apply {
            ensureIdentity()
            deviceName = name
            syncEnabled = true
        }

        val hlc = HybridLogicalClock(deviceId = id, wallClock = { wallClock.get() })

        val scanner = DeviceSyncScanner(
            context = context,
            db = db,
            deviceId = id,
            hlc = hlc,
            geometryProvider = { geometry },
            isDayReflowed = { false },
            clock = { wallClock.get() },
            preSyncBaselinePending = { identityStore.preSyncBaselinePending },
            onPreSyncBaselineDone = { identityStore.preSyncBaselinePending = false }
        )

        val applier = DeviceSyncApplier(
            context = context,
            db = db,
            localDeviceId = id,
            hlc = hlc,
            geometryProvider = { geometry },
            activeMemoPageIdProvider = { activeMemoPageId },
            serializeWrites = false,
            clock = { wallClock.get() },
            isStylusActive = { stylusActive }
        )

        val reloader = LiveCanvasReloader(
            context = context,
            db = db,
            isStylusActive = { stylusActive },
            isDayReflowed = { false },
            emitForceUpdate = { forceUpdateCount.incrementAndGet() },
            notifyTaskDayChanged = {},
            onAfterUiRefresh = {}
        )

        val engine = newEngine()

        fun newEngine() = DeviceSyncEngine(
            context = context,
            db = db,
            identityStore = identityStore,
            transport = transport,
            hlc = hlc,
            geometryProvider = { geometry },
            scanner = scanner,
            applier = applier,
            reloader = reloader,
            appVersionName = "2.9.0-test",
            deviceModelName = name,
            clock = { wallClock.get() }
        )

        suspend fun sync(allowMassDeletes: Boolean = false): SyncRunResult =
            engine.syncNow(allowMassDeletes = allowMassDeletes)

        fun createTaskPage(dayDate: String, pageIndex: Int = 0): List<Task> {
            val pageId = UUID.randomUUID().toString()
            db.pageDao().create(Page(id = pageId))
            val tasks = (0 until 10).map { row ->
                Task(dayDate = dayDate, taskPageIndex = pageIndex, rowIndex = row, pageId = pageId)
            }
            db.taskDao().insertAll(tasks)
            return db.taskDao().getTasksForPage(dayDate, pageIndex)
        }
    }

    @Test
    fun firstFileAndAdvertisedTailAreRequired_andRepeatedWriteFailuresNeverSkipAnOp() = runBlocking {
        val cloud = FakeSyncTransport()
        val sender = SimDevice("missing-first", "Go 10.3", geomGo103, cloud)
        val receiver = SimDevice("receiver", "Note Mini C", geomNoteMiniC, cloud)
        val rows = sender.createTaskPage("2026-12-05")
        sender.db.taskDao().update(rows[0].copy(typedText = "First", syncTaskId = "first"))
        assertTrue(sender.sync() is SyncRunResult.Success)
        sender.wallClock.addAndGet(10_000L)
        sender.db.taskDao().update(rows[1].copy(typedText = "Second", syncTaskId = "second"))
        assertTrue(sender.sync() is SyncRunResult.Success)

        val dao = receiver.db.deviceSyncDao()
        cloud.unlistedOpSeqs["missing-first"] = setOf(1L)
        assertTrue(receiver.sync() is SyncRunResult.Failed)
        assertNull(dao.getPeerCursor("missing-first"))
        assertNull(receiver.db.taskDao().getBySyncTaskId("second"))
        cloud.unlistedOpSeqs["missing-first"] = setOf(2L)
        assertTrue(receiver.sync() is SyncRunResult.Failed)
        assertEquals(1L, dao.getPeerCursor("missing-first")!!.lastAppliedSeq)

        cloud.unlistedOpSeqs.clear()
        sender.wallClock.addAndGet(10_000L)
        sender.db.taskDao().update(rows[2].copy(typedText = "Third", syncTaskId = "third"))
        assertTrue(sender.sync() is SyncRunResult.Success)
        val sql = receiver.db.openHelper.writableDatabase
        sql.execSQL("""CREATE TEMP TRIGGER reject_second BEFORE UPDATE ON task
            WHEN NEW.syncTaskId = 'second' BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END""")
        repeat(4) {
            assertTrue(receiver.sync() is SyncRunResult.Failed)
            assertEquals(1L, dao.getPeerCursor("missing-first")!!.lastAppliedSeq)
            assertNull(receiver.db.taskDao().getBySyncTaskId("second"))
        }
        assertEquals("Third", receiver.db.taskDao().getBySyncTaskId("third")!!.typedText)
        sql.execSQL("DROP TRIGGER reject_second")
        receiver.wallClock.addAndGet(11 * 60_000L)
        assertTrue(receiver.sync() is SyncRunResult.Success)
        assertEquals("Second", receiver.db.taskDao().getBySyncTaskId("second")!!.typedText)
        assertEquals(3L, dao.getPeerCursor("missing-first")!!.lastAppliedSeq)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun makeStroke(
        id: String,
        pageId: String,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        color: Int = Color.BLACK,
        pen: Pen = Pen.BALLPEN,
        size: Float = 4f
    ): Stroke {
        val pts = listOf(
            StrokePoint(x = x0, y = y0, pressure = 1200f, tiltX = 12, tiltY = -8),
            StrokePoint(x = (x0 + x1) / 2f, y = (y0 + y1) / 2f, pressure = 2400f, tiltX = 15, tiltY = -5),
            StrokePoint(x = x1, y = y1, pressure = 1800f, tiltX = 10, tiltY = -4)
        )
        return Stroke(
            id = id,
            size = size,
            pen = pen,
            color = color,
            maxPressure = 4096,
            top = minOf(y0, y1),
            bottom = maxOf(y0, y1),
            left = minOf(x0, x1),
            right = maxOf(x0, x1),
            points = pts,
            pageId = pageId,
            createdAt = Date(1_765_000_000_000L),
            updatedAt = Date(1_765_000_000_000L)
        )
    }

    // ── AC-1: Simultaneous Memo Ink + Kaleido 3 Colour + 1:1 Physical Pixels + Zero Echo ────

    @Test
    fun ac1_simultaneousMemoHandwriting_preservesArgbColorAndRawPixels_withZeroEcho() = runBlocking {
        val cloud = FakeSyncTransport()
        val go103 = SimDevice("dev-go103", "Go 10.3", geomGo103, cloud)
        val miniC = SimDevice("dev-minic", "Note Mini C", geomNoteMiniC, cloud)

        // Initial shared day + page (with a custom background: Hexed, which no new page starts with,
        // so the page is sent without ink; see PageBackgrounds.isPlain) synced across both devices
        val pageId = "memo-page-1"
        go103.db.pageDao().create(Page(id = pageId, background = "hexed"))
        go103.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf(pageId), openPageId = pageId))
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)

        // Both devices go offline and draw simultaneously on the SAME memo page
        val sA = makeStroke("stroke-go103", pageId, 200f, 300f, 1600f, 900f, color = Color.BLACK, pen = Pen.BALLPEN)
        val kaleidoRed = Color.argb(255, 220, 45, 55)
        val sB = makeStroke("stroke-minic", pageId, 120f, 450f, 1100f, 700f, color = kaleidoRed, pen = Pen.MARKER, size = 12f)
        go103.db.strokeDao().create(sA)
        miniC.db.strokeDao().create(sB)

        // Sync both ways
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)

        // Verify both devices have BOTH strokes with exact 1:1 coordinates + exact Kaleido ARGB + SB1 pressure/tilt
        for (dev in listOf(go103, miniC)) {
            val strokes = dev.db.strokeDao().getAllForPage(pageId).associateBy { it.id }
            assertEquals("Both strokes must exist on ${dev.name}", 2, strokes.size)
            val gotA = strokes.getValue("stroke-go103")
            val gotB = strokes.getValue("stroke-minic")
            assertEquals(1600f, gotA.right, 0.05f) // Natural 1:1 physical pixel preserved on narrower Mini C!
            assertEquals(kaleidoRed, gotB.color)    // 32-bit ARGB preserved on monochrome Go 10.3!
            assertEquals(Pen.MARKER, gotB.pen)
            assertEquals(2400f, gotB.points[1].pressure!!, 1f)
            assertEquals(15, gotB.points[1].tiltX)
            val page = dev.db.pageDao().getById(pageId)!!
            assertEquals(1860, page.authorCanvasWidth)
        }

        // Verify zero echo loop: another sync cycle pushes 0 ops on both devices
        val echoGo = go103.sync() as SyncRunResult.Success
        val echoMini = miniC.sync() as SyncRunResult.Success
        assertEquals(0, echoGo.pushedOps)
        assertEquals(0, echoMini.pushedOps)
    }

    // ── AC-2: Blank-Day Collapse & Both-Write Ordered Union ─────────────────────────────────

    @Test
    fun ac2_blankDayCollapse_and_bothWriteUnion() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        // Case 1: Both open 2026-12-06 offline; A leaves it blank, B writes ink -> collapses to B's page only!
        // A's page started Lined, the pattern picked for new pages (9 Dec 2026): still an untouched page.
        devA.db.pageDao().create(Page(id = "blank-a", background = "lined"))
        devA.db.dayPageDao().insert(DayPage(date = "2026-12-06", pageIds = listOf("blank-a"), openPageId = "blank-a"))

        devB.db.pageDao().create(Page(id = "real-b"))
        devB.db.dayPageDao().insert(DayPage(date = "2026-12-06", pageIds = listOf("real-b"), openPageId = "real-b"))
        devB.db.strokeDao().create(makeStroke("s-b", "real-b", 100f, 100f, 300f, 300f))

        // Case 2: Both open 2026-12-07 offline and BOTH write ink -> ordered union preserves BOTH pages!
        devA.db.pageDao().create(Page(id = "written-a"))
        devA.db.dayPageDao().insert(DayPage(date = "2026-12-07", pageIds = listOf("written-a"), openPageId = "written-a"))
        devA.db.strokeDao().create(makeStroke("s-wa", "written-a", 100f, 100f, 200f, 200f))

        devB.db.pageDao().create(Page(id = "written-b"))
        devB.db.dayPageDao().insert(DayPage(date = "2026-12-07", pageIds = listOf("written-b"), openPageId = "written-b"))
        devB.db.strokeDao().create(makeStroke("s-wb", "written-b", 150f, 150f, 250f, 250f))

        // Sync round trip
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)
        assertTrue(devA.sync() is SyncRunResult.Success)

        // Case 1 collapsed to single canonical page "real-b" on BOTH devices (zero stray blank pages!)
        assertEquals(listOf("real-b"), devA.db.dayPageDao().getByDate("2026-12-06")!!.pageIds)
        assertEquals(listOf("real-b"), devB.db.dayPageDao().getByDate("2026-12-06")!!.pageIds)
        assertNull("Stray blank page should be cleaned up", devA.db.pageDao().getById("blank-a"))

        // Case 2 kept BOTH non-empty pages in identical order on BOTH devices!
        val mergedA = devA.db.dayPageDao().getByDate("2026-12-07")!!.pageIds
        val mergedB = devB.db.dayPageDao().getByDate("2026-12-07")!!.pageIds
        assertEquals(setOf("written-a", "written-b"), mergedA.toSet())
        assertEquals(mergedA, mergedB)
    }

    // ── AC-3: Task Slot Collision Auto-Displacement & 4-Screen Task Stroke Geometry ─────────

    @Test
    fun ac3_taskSlotCollisionDisplacement_and_fourScreenTaskGeometryProjection() = runBlocking {
        val cloud = FakeSyncTransport()
        val go103 = SimDevice("dev-go103", "Go 10.3", geomGo103, cloud, initialWallMs = 1_765_000_000_000L)
        val miniC = SimDevice("dev-minic", "Note Mini C", geomNoteMiniC, cloud, initialWallMs = 1_765_000_005_000L)
        val go6 = SimDevice("dev-go6", "Go 6", geomGo6, cloud, initialWallMs = 1_765_000_010_000L)
        val palma3 = SimDevice("dev-palma3", "Palma 3", geomPalma3, cloud, initialWallMs = 1_765_000_015_000L)
        // The two other supported screens (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1)
        val go7 = SimDevice("dev-go7", "Go 7", SimScreens.go7, cloud, initialWallMs = 1_765_000_020_000L)
        val air6c = SimDevice("dev-air6c", "Note Air6 C", SimScreens.noteAir6C, cloud, initialWallMs = 1_765_000_025_000L)

        // Go 10.3 creates Task 1 at (2026-12-05, page 0, row 0) at T1 with a handwritten square (100x80) inside row 0
        val goRows = go103.createTaskPage("2026-12-05", 0)
        val goRow0 = goRows[0]
        val goFrame0 = geomGo103.rowFrame(0)
        go103.db.taskDao().update(
            goRow0.copy(
                typedText = "Buy milk",
                syncTaskId = "task-earlier",
                createdAt = Date(1_765_000_001_000L)
            )
        )
        // Draw stroke spanning near left to near right of Go 10.3's draw area (width = 1494.25px)
        go103.db.strokeDao().create(
            makeStroke(
                id = "tstroke-go",
                pageId = goRow0.pageId,
                x0 = goFrame0.drawLeftPx + 40f,
                y0 = goFrame0.rowTopPx + 20f,
                x1 = goFrame0.drawLeftPx + 1400f,
                y1 = goFrame0.rowTopPx + 100f
            )
        )

        // Note Mini C OFFLINE also creates a DIFFERENT task in the EXACT SAME slot (2026-12-05, page 0, row 0) later (T2)
        val miniRows = miniC.createTaskPage("2026-12-05", 0)
        val miniRow0 = miniRows[0]
        val miniFrame0 = geomNoteMiniC.rowFrame(0)
        miniC.db.taskDao().update(
            miniRow0.copy(
                typedText = "Call dentist",
                syncTaskId = "task-later",
                createdAt = Date(1_765_000_002_000L)
            )
        )
        miniC.db.strokeDao().create(
            makeStroke(
                id = "tstroke-mini",
                pageId = miniRow0.pageId,
                x0 = miniFrame0.drawLeftPx + 20f,
                y0 = miniFrame0.rowTopPx + 15f,
                x1 = miniFrame0.drawLeftPx + 900f,
                y1 = miniFrame0.rowTopPx + 95f
            )
        )

        // Sync all 4 devices (Go 10.3 -> Mini C -> Go 10.3 -> Go 6 -> Palma 3)
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(go6.sync() is SyncRunResult.Success)
        assertTrue(palma3.sync() is SyncRunResult.Success)
        assertTrue(go7.sync() is SyncRunResult.Success)
        assertTrue(air6c.sync() is SyncRunResult.Success)

        // On ALL 6 devices: earlier task sits in row 0, later task was cleanly displaced to row 1 (zero overwrite!)
        for (dev in listOf(go103, miniC, go6, palma3, go7, air6c)) {
            val tEarlier = dev.db.taskDao().getBySyncTaskId("task-earlier")
            val tLater = dev.db.taskDao().getBySyncTaskId("task-later")
            assertNotNull("task-earlier missing on ${dev.name}", tEarlier)
            assertNotNull("task-later missing on ${dev.name}", tLater)
            assertEquals("task-earlier should win row 0 on ${dev.name}", 0, tEarlier!!.rowIndex)
            assertEquals("task-later should displace to row 1 on ${dev.name}", 1, tLater!!.rowIndex)

            // Verify strokes on EVERY screen stay strictly inside local control column & right edge & row bounds!
            val strokes = dev.db.strokeDao().getAllForPage(tEarlier.pageId).associateBy { it.id }
            assertEquals("Both task strokes must be present on ${dev.name}", 2, strokes.size)

            val sGo = strokes.getValue("tstroke-go")
            val f0 = dev.geometry.rowFrame(0)
            assertTrue("Stroke left clipped under control column on ${dev.name}", sGo.left >= f0.drawLeftPx - 0.05f)
            assertTrue("Stroke right clipped off screen on ${dev.name}", sGo.right <= dev.geometry.canvasWidthPx + 0.05f)
            assertTrue("Stroke top escaped row 0 on ${dev.name}", sGo.top >= f0.rowTopPx - 0.05f)
            assertTrue("Stroke bottom escaped row 0 on ${dev.name}", sGo.bottom <= f0.rowTopPx + f0.rowHeightPx + 0.05f)

            val sMini = strokes.getValue("tstroke-mini")
            val f1 = dev.geometry.rowFrame(1)
            assertTrue("Displaced stroke left clipped under control column on ${dev.name}", sMini.left >= f1.drawLeftPx - 0.05f)
            assertTrue("Displaced stroke right clipped off screen on ${dev.name}", sMini.right <= dev.geometry.canvasWidthPx + 0.05f)
            assertTrue("Displaced stroke top escaped row 1 on ${dev.name}", sMini.top >= f1.rowTopPx - 0.05f)
            assertTrue("Displaced stroke bottom escaped row 1 on ${dev.name}", sMini.bottom <= f1.rowTopPx + f1.rowHeightPx + 0.05f)

            // Verify uniform aspect ratio preserved on Palma 3 (src ratio = 1360/80 = 17.0)
            if (dev === palma3) {
                val origAspect = (1400f - 40f) / (100f - 20f)
                val projAspect = (sGo.right - sGo.left) / (sGo.bottom - sGo.top)
                assertEquals("Uniform aspect ratio distorted on Palma 3", origAspect, projAspect, 0.25f)
            }
        }

        // Verify the receiving tablets do NOT upload the ink they fitted (zero generational shrink!)
        for (dev in listOf(palma3, go6, go7, air6c)) {
            assertEquals("ops sent by the ${dev.name}", 0, (dev.sync() as SyncRunResult.Success).pushedOps)
        }
        // On a screen with the writer's own rows the ink is exactly where it was written
        val onAir = air6c.db.strokeDao().getAllForPage(air6c.db.taskDao().getBySyncTaskId("task-earlier")!!.pageId).first { it.id == "tstroke-go" }
        assertEquals(goFrame0.drawLeftPx + 40f, onAir.left, 0.02f)
        assertEquals(goFrame0.drawLeftPx + 1400f, onAir.right, 0.02f)
        assertEquals(4f, onAir.size, 0.001f)
    }

    // ── AC-4: Concurrent Task Field Merge & Cross-Day Task Move ─────────────────────────────

    @Test
    fun ac4_concurrentTaskFieldMerge_and_crossDayMovePreservesStrokes() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        val rowsA = devA.createTaskPage("2026-12-05", 0)
        devA.db.taskDao().update(rowsA[0].copy(typedText = "Prepare slides", syncTaskId = "task-slides"))
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)

        // Advance clocks & make concurrent edits to DISTINCT fields on A and B offline
        devA.wallClock.addAndGet(10_000L)
        devB.wallClock.addAndGet(20_000L)
        val taskA = devA.db.taskDao().getBySyncTaskId("task-slides")!!
        val taskB = devB.db.taskDao().getBySyncTaskId("task-slides")!!
        devA.db.taskDao().setCompleted(taskA.id, true)
        devB.db.taskDao().setPriority(taskB.id, "A")
        devB.db.taskDao().setDueDay(taskB.id, "2026-12-10")

        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)
        assertTrue(devA.sync() is SyncRunResult.Success)

        // Both devices converge with ALL edits preserved (isCompleted=true AND priority="A" AND dueDay="2026-12-10")!
        for (dev in listOf(devA, devB)) {
            val merged = dev.db.taskDao().getBySyncTaskId("task-slides")!!
            assertTrue("isCompleted lost on ${dev.name}", merged.isCompleted)
            assertEquals("priority lost on ${dev.name}", "A", merged.priority)
            assertEquals("dueDay lost on ${dev.name}", "2026-12-10", merged.dueDay)
        }
    }

    // Audit BD-07 (Dec 2026): a listing that left one file out moved the cursor past it for good
    @Test
    fun aPeersFileTheCloudDoesNotListYet_isWaitedFor_notSkipped() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        val rowsA = devA.createTaskPage("2026-12-05", 0)
        devA.db.taskDao().update(rowsA[0].copy(typedText = "Prepare slides", syncTaskId = "task-slides"))
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)
        val read = cloud.opFileSeqsForDevice("dev-a").max()

        // Two more files from A: a priority, then a new task
        devA.wallClock.addAndGet(10_000L)
        devA.db.taskDao().setPriority(devA.db.taskDao().getBySyncTaskId("task-slides")!!.id, "A")
        assertTrue(devA.sync() is SyncRunResult.Success)
        devA.wallClock.addAndGet(10_000L)
        devA.db.taskDao().update(devA.db.taskDao().getById(rowsA[1].id)!!.copy(typedText = "Book room", syncTaskId = "task-room"))
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertEquals(listOf(read + 1, read + 2), cloud.opFileSeqsForDevice("dev-a").filter { it > read })

        // The cloud's listing leaves the first of them out for a moment
        cloud.unlistedOpSeqs["dev-a"] = setOf(read + 1)
        assertTrue(devB.sync() is SyncRunResult.Failed)
        assertNull("nothing behind the missing file is read yet", devB.db.taskDao().getBySyncTaskId("task-room"))

        cloud.unlistedOpSeqs.clear()
        assertTrue(devB.sync() is SyncRunResult.Success)
        assertEquals("the change in the file that was missing", "A", devB.db.taskDao().getBySyncTaskId("task-slides")!!.priority)
        assertNotNull(devB.db.taskDao().getBySyncTaskId("task-room"))

        // A file that is really gone holds the others back only for a while
        devA.wallClock.addAndGet(10_000L)
        devA.db.taskDao().setPriority(devA.db.taskDao().getBySyncTaskId("task-room")!!.id, "B")
        assertTrue(devA.sync() is SyncRunResult.Success)
        devA.wallClock.addAndGet(10_000L)
        devA.db.taskDao().update(devA.db.taskDao().getById(rowsA[2].id)!!.copy(typedText = "Send notes", syncTaskId = "task-notes"))
        assertTrue(devA.sync() is SyncRunResult.Success)
        cloud.unlistedOpSeqs["dev-a"] = setOf(read + 3)
        repeat(2) {
            assertTrue(devB.sync() is SyncRunResult.Failed)
            devB.wallClock.addAndGet(6 * 60_000L)
        }
        assertNull("still waiting for the missing file", devB.db.taskDao().getBySyncTaskId("task-notes"))
        assertTrue(devB.sync() is SyncRunResult.Failed)
        assertNotNull("read on after three pulls and ten minutes", devB.db.taskDao().getBySyncTaskId("task-notes"))
        assertEquals(read + 2, devB.db.deviceSyncDao().getPeerCursor("dev-a")!!.lastAppliedSeq)
        assertTrue(devB.identityStore.stagedFiles("dev-a").isNotEmpty())

        cloud.unlistedOpSeqs.clear()
        assertTrue(devB.newEngine().syncNow() is SyncRunResult.Success)
        assertEquals("B", devB.db.taskDao().getBySyncTaskId("task-room")!!.priority)
        assertEquals(read + 4, devB.db.deviceSyncDao().getPeerCursor("dev-a")!!.lastAppliedSeq)
        assertTrue(devB.identityStore.stagedFiles("dev-a").isEmpty())
    }

    // ── AC-5: Tombstone Consistency & Mass-Delete Circuit Breaker ───────────────────────────

    @Test
    fun ac5_deletionTombstones_noResurrection_and_massDeleteCircuitBreaker() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        // Seed 22 non-empty pages on A -> sync to B
        val pageIds = (1..22).map { "page-$it" }
        for (pid in pageIds) {
            devA.db.pageDao().create(Page(id = pid))
            devA.db.strokeDao().create(makeStroke("s-$pid", pid, 10f, 10f, 100f, 100f))
        }
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)
        assertEquals(22, devB.db.pageDao().getAllPages().size)

        // Test single stroke deletion tombstone propagation first
        devA.wallClock.addAndGet(5_000L)
        devA.db.strokeDao().deleteAll(listOf("s-page-1"))
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)
        assertTrue("Deleted stroke must be removed on B", devB.db.strokeDao().getAllForPage("page-1").isEmpty())

        // Now recreate stroke on page-1 so all 22 pages are non-empty, then delete ALL 22 on A!
        devA.db.strokeDao().create(makeStroke("s-page-1-v2", "page-1", 10f, 10f, 100f, 100f))
        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)

        devA.wallClock.addAndGet(5_000L)
        for (pid in pageIds) {
            devA.db.pageDao().delete(pid)
        }
        assertTrue(devA.sync() is SyncRunResult.Success)

        // Device B pulls -> Mass-delete circuit breaker MUST pause (> 20 non-empty pages) with ZERO local deletes!
        val paused = devB.sync()
        assertTrue("Expected MassDeletePaused, got $paused", paused is SyncRunResult.Paused)
        paused as SyncRunResult.Paused
        assertEquals(SyncPausedReason.MASS_DELETE_GUARD, paused.reason)
        assertEquals(22, paused.detailCount)
        assertEquals("Local pages must remain untouched while paused", 22, devB.db.pageDao().getAllPages().size)

        // Once user explicitly confirms ("Apply Remote Deletions"), allowMassDeletes=true applies them cleanly
        val resumed = devB.sync(allowMassDeletes = true)
        assertTrue("Expected Success after user confirmation, got $resumed", resumed is SyncRunResult.Success)
        assertEquals(0, devB.db.pageDao().getAllPages().size)
    }

    // ── AC-6: Zero Duplicate External Events + CalDAV Portable linkedEventRef Rebind ────────

    @Test
    fun ac6_strictlyLocalEventsOnly_and_calDavLinkedEventRefRebindsAcrossAccountIds() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        // Set up default local calendars with DIFFERENT UUIDs on A and B -> must unify to __DEFAULT__
        val defCalA = LocalCalendar.createDefault(id = "default-cal-a")
        val defCalB = LocalCalendar.createDefault(id = "default-cal-b")
        devA.db.localCalendarDao().insert(defCalA)
        devB.db.localCalendarDao().insert(defCalB)

        // Insert 1 strictly local event AND 1 Google-synced event on A
        devA.db.localEventDao().insert(
            LocalEvent(
                id = "evt-local-1",
                title = "Dentist (Local)",
                dayId = "2026-12-05",
                endDayId = "2026-12-05",
                startTime = 1_765_000_000_000L,
                providerId = "LOCAL",
                syncEnabled = false,
                syncStatus = SyncStatus.LOCAL_ONLY,
                localCalendarId = defCalA.id
            )
        )
        devA.db.localEventDao().insert(
            LocalEvent(
                id = "evt-google-1",
                title = "Standup (Google)",
                dayId = "2026-12-05",
                endDayId = "2026-12-05",
                startTime = 1_765_000_000_000L,
                providerId = "GOOGLE",
                syncEnabled = true,
                syncStatus = SyncStatus.SYNCED,
                googleEventId = "gcal-evt-999",
                providerEventId = "gcal-evt-999"
            )
        )

        // Set up CalDAV connected accounts with DIFFERENT local accountIds on A vs B, same serverUrl + email + hrefHash
        val calDavAcctA = ConnectedAccountEntity(
            id = "acct-a-111", providerId = "CALDAV", accountType = "CALDAV_NEXTCLOUD",
            email = "user@nextcloud.local", displayName = "NC", createdAt = 1_765_000_000_000L,
            serverUrl = "https://nc.example.com/dav/"
        )
        val calDavAcctB = ConnectedAccountEntity(
            id = "acct-b-999", providerId = "CALDAV", accountType = "CALDAV_NEXTCLOUD",
            email = "user@nextcloud.local", displayName = "NC", createdAt = 1_765_000_000_000L,
            serverUrl = "https://nc.example.com/dav/"
        )
        devA.db.connectedAccountDao().upsert(calDavAcctA)
        devB.db.connectedAccountDao().upsert(calDavAcctB)

        val calDavEvtIdA = "caldav:acct-a-111:deadbeef1234:2026-12-05"
        val calDavEvtIdB = "caldav:acct-b-999:deadbeef1234:2026-12-05"
        devA.db.calendarEventDao().upsert(
            CalendarEvent(
                id = calDavEvtIdA, calendarId = "cal-a", calendarName = "Work", title = "Board Meeting",
                startTime = 1_765_000_000_000L, endTime = 1_765_003_600_000L,
                dayId = "2026-12-05", endDayId = "2026-12-05",
                providerId = "CALDAV", accountId = calDavAcctA.id, accountEmail = calDavAcctA.email
            )
        )
        devB.db.calendarEventDao().upsert(
            CalendarEvent(
                id = calDavEvtIdB, calendarId = "cal-b", calendarName = "Work", title = "Board Meeting",
                startTime = 1_765_000_000_000L, endTime = 1_765_003_600_000L,
                dayId = "2026-12-05", endDayId = "2026-12-05",
                providerId = "CALDAV", accountId = calDavAcctB.id, accountEmail = calDavAcctB.email
            )
        )

        // Create meeting memo linked to CalDAV event on A
        devA.db.pageDao().create(Page(id = "meeting-memo-1", linkedEventId = calDavEvtIdA))
        devA.db.pageDao().create(Page(id = "local-memo", linkedEventId = "evt-local-1"))

        assertTrue(devA.sync() is SyncRunResult.Success)
        assertTrue(devB.sync() is SyncRunResult.Success)

        // Verify strictly local event synced and bound to B's Default calendar; Google event was NOT synced!
        val eventsOnB = devB.db.localEventDao().getAllEvents()
        assertEquals(1, eventsOnB.size)
        assertEquals("evt-local-1", eventsOnB[0].id)
        assertEquals(defCalB.id, eventsOnB[0].localCalendarId)
        assertNull("Google synced event must NEVER sync via Multi-Device Sync", devB.db.localEventDao().getById("evt-google-1"))

        // Verify CalDAV meeting memo rebound to B's local CalDAV event ID!
        val memoOnB = devB.db.pageDao().getById("meeting-memo-1")!!
        assertEquals(calDavEvtIdB, memoOnB.linkedEventId)
        assertEquals("evt-local-1", devB.db.pageDao().getById("local-memo")?.linkedEventId)
        val linkMeta = devB.db.deviceSyncDao().getMeta(DeviceSyncEntityType.PAGE, "local-memo")!!
        assertEquals("The same-batch local event must not cause a page echo", "dev-a", linkMeta.originDeviceId)
        assertEquals(devA.db.deviceSyncDao().getMeta(DeviceSyncEntityType.PAGE, "local-memo")?.contentHash,
            linkMeta.contentHash)
    }

    // ── AC-7: 50 Offline Edits + Interrupted Uploads/Downloads Idempotency ──────────────────

    @Test
    fun ac7_fiftyOfflineEdits_withInterruptedTransfers_convergeWithoutLossOrDuplicates() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        // Generate 50 offline edits on Device A (25 strokes across 5 pages + 15 tasks + 10 local events)
        val pageIds = (1..5).map { "offline-page-$it" }
        for (pid in pageIds) {
            devA.db.pageDao().create(Page(id = pid))
            repeat(5) { idx ->
                devA.db.strokeDao().create(makeStroke("s-$pid-$idx", pid, 10f * idx, 20f, 100f, 80f))
            }
        }
        val rowsPage0 = devA.createTaskPage("2026-12-08", 0)
        val rowsPage1 = devA.createTaskPage("2026-12-08", 1)
        for (i in 0 until 15) {
            val slot = if (i < 10) rowsPage0[i] else rowsPage1[i - 10]
            devA.db.taskDao().update(slot.copy(typedText = "Offline task $i", syncTaskId = "off-task-$i"))
        }
        for (i in 0 until 10) {
            devA.db.localEventDao().insert(
                LocalEvent(
                    id = "off-evt-$i", title = "Event $i", dayId = "2026-12-08", endDayId = "2026-12-08",
                    startTime = 1_765_000_000_000L + i * 3_600_000L
                )
            )
        }

        // Inject upload failure on first attempt -> outbox must survive!
        cloud.failNextUploads.set(1)
        val failedUpload = devA.sync()
        assertTrue("First upload should fail via injected drop", failedUpload is SyncRunResult.Failed)
        assertTrue("Outbox must retain unuploaded ops after failure", devA.db.deviceSyncDao().countOutboxOps() > 0)

        // Retry upload succeeds
        val okUpload = devA.sync() as SyncRunResult.Success
        assertTrue(okUpload.pushedOps >= 50)
        assertEquals(0, devA.db.deviceSyncDao().countOutboxOps())

        // Inject download failure + corrupt download on Device B before succeeding
        cloud.failNextDownloads.set(1)
        assertTrue(devB.sync() is SyncRunResult.Failed)

        // A corrupt file must leave the cycle visibly incomplete, with the cursor unchanged.
        cloud.corruptNextDownload = true
        val corrupt = devB.sync()
        assertTrue(corrupt is SyncRunResult.Failed)
        assertNull(devB.db.deviceSyncDao().getPeerCursor("dev-a"))
        assertEquals(0, devB.db.strokeDao().getAllStrokes().size)

        // Clean retry converges 100% of all 50 items with zero duplicates!
        val okPull = devB.sync() as SyncRunResult.Success
        assertTrue(okPull.pulledOps >= 50)
        assertEquals(25, devB.db.strokeDao().getAllStrokes().size)
        assertEquals(15, devB.db.taskDao().getAllTasks().count { it.syncTaskId != null })
        assertEquals(10, devB.db.localEventDao().getAllEvents().size)
    }

    // ── AC-8: 2-Hour Clock Skew Convergence ─────────────────────────────────────────────────

    @Test
    fun ac8_twoHourClockSkew_convergesDeterministicallyViaHlc() = runBlocking {
        val cloud = FakeSyncTransport()
        val now = 1_765_000_000_000L
        val twoHoursMs = 2L * 60 * 60 * 1000
        val devFast = SimDevice("dev-fast", "Fast Tablet", geomGo103, cloud, initialWallMs = now + twoHoursMs)
        val devSlow = SimDevice("dev-slow", "Slow Tablet", geomNoteMiniC, cloud, initialWallMs = now)

        // Fast tablet creates a task at wall = now + 2h
        val rowsFast = devFast.createTaskPage("2026-12-09", 0)
        devFast.db.taskDao().update(rowsFast[0].copy(typedText = "Initial draft", syncTaskId = "skew-task"))
        assertTrue(devFast.sync() is SyncRunResult.Success)

        // Slow tablet (2 hours behind) pulls it -> HLC observes fast timestamp and advances causally ahead!
        assertTrue(devSlow.sync() is SyncRunResult.Success)
        val slowTask = devSlow.db.taskDao().getBySyncTaskId("skew-task")!!
        devSlow.db.taskDao().setTypedText(slowTask.id, "Edited later on slow tablet")
        assertTrue(devSlow.sync() is SyncRunResult.Success)

        // Fast tablet pulls slow tablet's causally-later edit -> slow tablet's edit MUST win despite 2h behind wall clock!
        assertTrue(devFast.sync() is SyncRunResult.Success)
        assertEquals(
            "Edited later on slow tablet",
            devFast.db.taskDao().getBySyncTaskId("skew-task")!!.typedText
        )
    }

    // ── AC-12: Safe Live Reload Deferred While Stylus Active + Text Conflict Copy + Settings ─

    @Test
    fun ac12_liveReloadDeferredWhileStylusActive_and_textConflictCopy_and_portableSettings() = runBlocking {
        val cloud = FakeSyncTransport()
        val devA = SimDevice("dev-a", "Go 10.3", geomGo103, cloud)
        val devB = SimDevice("dev-b", "Note Mini C", geomNoteMiniC, cloud)

        // Seed shared page + text annotation + device-local AppSettings on both devices
        devA.db.pageDao().create(Page(id = "ta-page"))
        devA.db.textAnnotationDao().insert(
            TextAnnotation(id = "ta-1", content = "Original notes", x = 10f, y = 20f, width = 300f, height = 80f, pageId = "ta-page")
        )
        devA.db.kvDao().set(
            Kv(
                APP_SETTINGS_KEY,
                json.encodeToString(
                    AppSettings.serializer(),
                    AppSettings(version = 1, firstDayOfWeek = AppSettings.FirstDayOfWeek.Monday, tasksInkCanvasHeight = 1520f)
                )
            )
        )
        assertTrue(devA.sync() is SyncRunResult.Success)

        // Device B has its OWN local geometry (tasksInkCanvasHeight = 1250f) before pulling
        devB.db.kvDao().set(
            Kv(
                APP_SETTINGS_KEY,
                json.encodeToString(
                    AppSettings.serializer(),
                    AppSettings(version = 1, firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday, tasksInkCanvasHeight = 1250f)
                )
            )
        )
        // Device B joins a minute after A: what a tablet brings when it joins never replaces the
        // settings of the tablets already in sync.
        devB.wallClock.addAndGet(60_000L)
        assertTrue(devB.sync() is SyncRunResult.Success)

        // Verify Device B received portable firstDayOfWeek=Monday while preserving its own local tasksInkCanvasHeight=1250f!
        val settingsB = json.decodeFromString(AppSettings.serializer(), devB.db.kvDao().get(APP_SETTINGS_KEY)!!.value)
        assertEquals(AppSettings.FirstDayOfWeek.Monday, settingsB.firstDayOfWeek)
        assertEquals(1250f, settingsB.tasksInkCanvasHeight, 0.01f)

        // Concurrent edits to same TextAnnotation on A and B offline -> must preserve BOTH via [Conflict copy]!
        devA.wallClock.addAndGet(10_000L)
        devB.wallClock.addAndGet(15_000L)
        val taA = devA.db.textAnnotationDao().getById("ta-1")!!
        val taB = devB.db.textAnnotationDao().getById("ta-1")!!
        devA.db.textAnnotationDao().update(taA.copy(content = "Version from Go 10.3"))
        devB.db.textAnnotationDao().update(taB.copy(content = "Version from Note Mini C"))
        devB.scanner.scan() // Local edit captured before pull

        // Simulate user actively writing with stylus on Device B during sync (AC-12)
        devB.stylusActive = true
        devB.forceUpdateCount.set(0)

        assertTrue(devA.sync() is SyncRunResult.Success)
        val pullWhileDrawing = devB.sync() as SyncRunResult.Success
        assertFalse("UI reload must defer while stylus is active", pullWhileDrawing.uiReloadedImmediately)
        assertEquals("Zero DrawCanvas.forceUpdate allowed while stylus is active!", 0, devB.forceUpdateCount.get())

        // Verify TextAnnotation preserved both edits via [Conflict copy]
        val allTasB = devB.db.textAnnotationDao().getByPageId("ta-page")
        assertEquals(2, allTasB.size)
        assertTrue(allTasB.any { it.content == "Version from Note Mini C" })
        assertTrue(allTasB.any { it.content.startsWith("[Conflict copy]") && it.content.contains("Version from Go 10.3") })

        // Stylus lifts -> flushDeferredUiIfIdle() triggers redraw cleanly!
        devB.stylusActive = false
        assertTrue(devB.engine.flushDeferredUiIfIdle())
        assertTrue("Deferred flush must emit DrawCanvas.forceUpdate once idle", devB.forceUpdateCount.get() >= 1)
    }

    // ── Real-World Tablet Reliability Regressions (Blank-Day Skip, Active Page Protection, Duplicate-Seq) ──

    @Test
    fun blankDayNotUploaded_activeOpenPageNeverDeletedUnderStylus_and_duplicateSeqFilesAllApplied() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        // 1. Both devices tap blank Dec 5 and Dec 12 without writing -> ZERO blank day ops uploaded!
        palma.db.pageDao().create(Page(id = "palma-blank-dec5"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("palma-blank-dec5"), openPageId = "palma-blank-dec5"))
        miniC.db.pageDao().create(Page(id = "minic-blank-dec5"))
        miniC.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("minic-blank-dec5"), openPageId = "minic-blank-dec5"))
        miniC.db.pageDao().create(Page(id = "minic-blank-dec12"))
        miniC.db.dayPageDao().insert(DayPage(date = "2026-12-12", pageIds = listOf("minic-blank-dec12"), openPageId = "minic-blank-dec12"))
        miniC.activeMemoPageId = "minic-blank-dec5"

        val initPalma = palma.sync() as SyncRunResult.Success
        val initMini = miniC.sync() as SyncRunResult.Success
        assertEquals("Untouched blank pages must not upload", 0, initPalma.pushedOps)
        assertEquals("Untouched blank pages must not upload", 0, initMini.pushedOps)

        // 2. User writes "hello world" on Palma 3's Dec 5 -> syncs to Note Mini C!
        palma.db.strokeDao().create(makeStroke("hello-1", "palma-blank-dec5", 50f, 100f, 400f, 160f))
        val pushPalma = palma.sync() as SyncRunResult.Success
        assertTrue("Palma must push Page + DayPage + Stroke once written", pushPalma.pushedOps >= 3)

        val pullMini = miniC.sync() as SyncRunResult.Success
        assertTrue(pullMini.pulledOps >= 3)
        // Note Mini C's Dec 5 DayPage now points to Palma's page with "hello world"
        assertEquals(listOf("palma-blank-dec5"), miniC.db.dayPageDao().getByDate("2026-12-05")!!.pageIds)
        assertEquals(1, miniC.db.strokeDao().getAllForPage("palma-blank-dec5").size)
        // CRITICAL: Because minic-blank-dec5 was currently open on screen, Page row is NOT hard-deleted under the stylus!
        assertNotNull("Active open blank page must not be deleted while still mounted", miniC.db.pageDao().getById("minic-blank-dec5"))

        // 3. Duplicate-seq self-healing: upload TWO different op files both sharing seq=1 from a 3rd peer
        val peer3 = SimDevice("dev-peer3", "BOOX Go 10.3", geomGo103, cloud)
        val tmpDir = java.io.File(context.cacheDir, "dup_seq_test_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            // Manually craft two sibling seq=1 batches with distinct pages/strokes
            val pageA = PagePayload(id = "dup-page-a", background = "lined", createdAt = 1_765_000_000_000L)
            val pageB = PagePayload(id = "dup-page-b", background = "lined", createdAt = 1_765_000_000_000L)
            val opA = listOf(
                SyncWireOp(
                    opId = "op-a",
                    type = com.boox.day.data.db.DeviceSyncOpType.PAGE_UPSERT,
                    entityType = com.boox.day.data.db.DeviceSyncEntityType.PAGE,
                    entityId = "dup-page-a",
                    hlc = "1765000010000-0001-dev-peer3",
                    payload = json.encodeToJsonElement(PagePayload.serializer(), pageA)
                )
            )
            val envA = SyncBatchEnvelope(
                syncSpaceId = peer3.identityStore.syncSpaceId ?: palma.identityStore.syncSpaceId!!,
                deviceId = peer3.id,
                seq = 1L,
                batchId = "0000-aaa",
                createdAtWallMs = 1_765_000_010_000L,
                minHlc = opA.first().hlc,
                maxHlc = opA.first().hlc,
                authorDevice = AuthorDeviceInfo("Go 10.3", 1860, 2480, 300),
                ops = opA,
                opsSha256 = SyncBatchCodec.computeOpsSha256(opA)
            )
            val opB = listOf(
                SyncWireOp(
                    opId = "op-b",
                    type = com.boox.day.data.db.DeviceSyncOpType.PAGE_UPSERT,
                    entityType = com.boox.day.data.db.DeviceSyncEntityType.PAGE,
                    entityId = "dup-page-b",
                    hlc = "1765000011000-0001-dev-peer3",
                    payload = json.encodeToJsonElement(PagePayload.serializer(), pageB)
                )
            )
            val envB = SyncBatchEnvelope(
                syncSpaceId = envA.syncSpaceId,
                deviceId = peer3.id,
                seq = 1L,
                batchId = "ffff-bbb",
                createdAtWallMs = 1_765_000_011_000L,
                minHlc = opB.first().hlc,
                maxHlc = opB.first().hlc,
                authorDevice = AuthorDeviceInfo("Go 10.3", 1860, 2480, 300),
                ops = opB,
                opsSha256 = SyncBatchCodec.computeOpsSha256(opB)
            )
            val fA = java.io.File(tmpDir, "a.json.gz").also { SyncBatchCodec.encodeBatchToFile(envA, it) }
            val fB = java.io.File(tmpDir, "b.json.gz").also { SyncBatchCodec.encodeBatchToFile(envB, it) }
            cloud.uploadOpFile(peer3.id, SyncBatchCodec.opFileName(1L, envA.batchId), fA)
            cloud.uploadOpFile(peer3.id, SyncBatchCodec.opFileName(1L, envB.batchId), fB)
            cloud.writeDeviceDescriptor(
                peer3.id,
                SyncBatchCodec.encodeDeviceDescriptor(
                    DeviceDescriptor(
                        deviceId = peer3.id, displayName = peer3.name, model = peer3.name,
                        screenWidthPx = 1860, screenHeightPx = 2480, physicalDpi = 300,
                        appVersion = "1.0.67", lastSeq = 1L, lastSeenAt = 1_765_000_011_000L, active = true
                    )
                )
            )

            // Note Mini C pulls -> MUST apply BOTH sibling seq=1 batches (never skip fB!)
            assertTrue(miniC.sync() is SyncRunResult.Success)
            assertNotNull("First seq=1 sibling must be applied", miniC.db.pageDao().getById("dup-page-a"))
            assertNotNull("Second seq=1 sibling must NOT be skipped!", miniC.db.pageDao().getById("dup-page-b"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // ── Live-test failures of Dec 2026 (Palma 3 + Note Mini C): each test is one way edits got lost ──

    /** Turning sync off and on again must not restart the op-file numbers: peers skip numbers they have read. */
    @Test
    fun syncOffAndOn_keepsUploadNumbers_soThePeerStillReceives() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        palma.db.pageDao().create(Page(id = "p1"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        val seqBefore = palma.identityStore.lastUploadedSeq
        assertTrue(seqBefore >= 1L)

        // Sync is turned off and on again on the Palma (what the Sync dialog's Turn Off does to the prefs)
        palma.identityStore.clearSyncConnection(keepDeviceIdentity = true)
        palma.identityStore.syncEnabled = true
        assertEquals("The upload counter belongs to the device id, not to the connection", seqBefore, palma.identityStore.lastUploadedSeq)

        // A counter lost altogether (a turn-off under the older build) comes back from the cloud, also
        // in a cycle with nothing to send: the descriptor must not be rewritten with a lower number
        palma.identityStore.lastUploadedSeq = 0L
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertEquals(seqBefore, palma.identityStore.lastUploadedSeq)
        palma.identityStore.lastUploadedSeq = 0L
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().create(makeStroke("s2", "p1", 20f, 20f, 120f, 120f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        val seqs = cloud.opFileSeqsForDevice("dev-palma")
        assertEquals("No op-file number may be used twice", seqs.distinct(), seqs)
        assertTrue(seqs.last() > seqBefore)

        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue("The edit made after sync was turned on again must arrive", hasStroke(miniC, "s2"))
    }

    @Test
    fun reSyncRepairsALegacySkippedFileWithoutLosingOfflineWriting() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = SimDevice("legacy", "Palma 3", geomPalma3, cloud)
        val reader = SimDevice("upgraded", "Mini C", geomNoteMiniC, cloud)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(makeStroke("first", "p", 10f, 10f, 90f, 90f))
        assertTrue(writer.sync() is SyncRunResult.Success)
        assertTrue(reader.sync() is SyncRunResult.Success)
        writer.wallClock.addAndGet(5_000L)
        writer.db.strokeDao().create(makeStroke("skipped", "p", 10f, 120f, 90f, 180f))
        assertTrue(writer.sync() is SyncRunResult.Success)
        // Old builds could advance past an unread file. Reproduce that persisted state.
        val dao = reader.db.deviceSyncDao()
        dao.upsertPeerCursor(dao.getPeerCursor("legacy")!!.copy(lastAppliedSeq = 2L))
        reader.wallClock.addAndGet(10_000L)
        reader.db.strokeDao().create(makeStroke("offline", "p", 10f, 260f, 90f, 360f))
        reader.scanner.scan()
        val pending = dao.getAllOutboxOps()
        assertTrue(pending.isNotEmpty())
        DeviceSyncEngine.preparePeerReplay(reader.db, reader.identityStore)
        assertEquals(pending, dao.getAllOutboxOps())
        assertTrue(reader.newEngine().syncNow() is SyncRunResult.Success)
        assertTrue(writer.sync() is SyncRunResult.Success)
        for (device in listOf(writer, reader)) {
            assertEquals(listOf("first", "offline", "skipped"), device.db.strokeDao().getAllStrokes().map { it.id }.sorted())
        }
    }

    @Test
    fun lostReplyRequiresMatchingContentsBeforeClearingEdits() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = SimDevice("lost", "Palma 3", geomPalma3, cloud)
        val reader = SimDevice("reader", "Mini C", geomNoteMiniC, cloud)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(makeStroke("original", "p", 10f, 10f, 90f, 90f))
        cloud.loseReplyOfNextUploads.set(1)
        assertTrue(writer.sync() is SyncRunResult.Failed)
        val pending = writer.db.deviceSyncDao().getAllOutboxOps()
        assertTrue(pending.isNotEmpty())
        val remote = cloud.listOpFiles("lost", 0L).single()
        val file = java.io.File.createTempFile("retry", ".gz", context.cacheDir)
        try {
            cloud.downloadFile(remote.remoteIdOrPath, file)
            val original = file.readBytes()
            val batch = SyncBatchCodec.decodeBatchFromFile(file)
            cloud.corruptNextDownload = true
            assertTrue("Damaged bytes", writer.sync() is SyncRunResult.Failed)
            assertEquals(pending, writer.db.deviceSyncDao().getAllOutboxOps())
            assertEquals(0L, writer.identityStore.lastUploadedSeq)

            // Even a readable file with the same name and a valid checksum can be the wrong edit.
            val wrong = batch.ops.map { it.copy(entityId = "unrelated") }
            SyncBatchCodec.encodeBatchToFile(batch.copy(ops = wrong, opsSha256 = SyncBatchCodec.computeOpsSha256(wrong)), file)
            cloud.deleteFile(remote.remoteIdOrPath)
            cloud.uploadOpFile("lost", remote.fileName, file)
            // A stale listing hides the file, so only the provider's write conflict reveals it.
            cloud.unlistedOpSeqs["lost"] = setOf(1L)
            assertTrue(writer.sync() is SyncRunResult.Failed)
            assertEquals(pending, writer.db.deviceSyncDao().getAllOutboxOps())
            cloud.unlistedOpSeqs.clear()
            file.writeBytes(original)
            cloud.deleteFile(remote.remoteIdOrPath)
            cloud.uploadOpFile("lost", remote.fileName, file)
        } finally {
            file.delete()
        }
        assertTrue(writer.sync() is SyncRunResult.Success)
        assertEquals(0, writer.db.deviceSyncDao().countOutboxOps())
        assertEquals(listOf(1L), cloud.opFileSeqsForDevice("lost"))
        assertTrue(reader.sync() is SyncRunResult.Success)
        assertTrue(hasStroke(reader, "original"))
    }

    @Test
    fun unknownChangeRollsBackTheWholeBatchAndDoesNotAcknowledgeIt() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = SimDevice("newer", "Palma 3", geomPalma3, cloud)
        val reader = SimDevice("reader", "Mini C", geomNoteMiniC, cloud)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(makeStroke("known", "p", 10f, 10f, 90f, 90f))
        assertTrue(writer.sync() is SyncRunResult.Success)
        val remote = cloud.listOpFiles("newer", 0L).single()
        val file = java.io.File.createTempFile("mixed", ".gz", context.cacheDir)
        try {
            cloud.downloadFile(remote.remoteIdOrPath, file)
            val batch = SyncBatchCodec.decodeBatchFromFile(file)
            val ops = batch.ops + batch.ops.last().copy(opId = "future", type = "FUTURE_CHANGE")
            SyncBatchCodec.encodeBatchToFile(batch.copy(ops = ops, opsSha256 = SyncBatchCodec.computeOpsSha256(ops)), file)
            cloud.deleteFile(remote.remoteIdOrPath)
            cloud.uploadOpFile("newer", remote.fileName, file)
            assertTrue(reader.sync() is SyncRunResult.Failed)
            assertFalse(hasStroke(reader, "known"))
            assertNull(reader.db.deviceSyncDao().getPeerCursor("newer"))
            SyncBatchCodec.encodeBatchToFile(batch, file)
            cloud.deleteFile(remote.remoteIdOrPath)
            cloud.uploadOpFile("newer", remote.fileName, file)
        } finally {
            file.delete()
        }
        assertTrue(reader.sync() is SyncRunResult.Success)
        assertTrue(hasStroke(reader, "known"))
    }

    @Test
    fun unsupportedSpaceDoesNotReplaceLocalSyncStateOrReceiveUploads() = runBlocking {
        val cloud = FakeSyncTransport()
        val device = SimDevice("owner", "Palma 3", geomPalma3, cloud)
        assertTrue(device.sync() is SyncRunResult.Success)
        val original = cloud.readManifest()!!.content
        device.db.pageDao().create(Page(id = "mine", background = "hexed"))
        for (unsupported in listOf(original.copy(protocolVersion = SyncProtocol.VERSION + 1), original.copy(encryption = "future"))) {
            cloud.updateManifest(unsupported.copy(syncSpaceId = "other"), null)
            assertTrue(device.sync() is SyncRunResult.Failed)
            assertEquals(original.syncSpaceId, device.identityStore.syncSpaceId)
            assertEquals(0, cloud.totalOpFileCount())
            assertTrue(device.db.deviceSyncDao().countOutboxOps() > 0)
        }
        cloud.updateManifest(original, null)
        assertTrue(device.sync() is SyncRunResult.Success)
        assertEquals(1, cloud.totalOpFileCount())
    }

    @Test
    fun ownBrokenListingIsRebuiltFromHistoryButANewerProtocolIsNeverOverwritten() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = SimDevice("own", "Mini C", geomNoteMiniC, cloud)
        writer.db.pageDao().create(Page(id = "p", background = "hexed"))
        assertTrue(writer.sync() is SyncRunResult.Success)
        val descriptor = SyncBatchCodec.decodeDeviceDescriptor(cloud.listDeviceDescriptors().single().jsonBytes)
        val incompatible = descriptor.copy(protocolVersion = SyncProtocol.VERSION + 1)
        cloud.writeDeviceDescriptor("own", SyncBatchCodec.encodeDeviceDescriptor(incompatible))
        assertTrue(writer.sync() is SyncRunResult.Failed)
        assertEquals(incompatible, SyncBatchCodec.decodeDeviceDescriptor(cloud.listDeviceDescriptors().single().jsonBytes))

        cloud.writeDeviceDescriptor("own", "{".toByteArray())
        writer.identityStore.lastUploadedSeq = 0L
        assertTrue(writer.sync() is SyncRunResult.Success)
        assertEquals(1L, SyncBatchCodec.decodeDeviceDescriptor(cloud.listDeviceDescriptors().single().jsonBytes).lastSeq)
        writer.db.pageDao().create(Page(id = "q", background = "hexed"))
        assertTrue(writer.sync() is SyncRunResult.Success)
        assertEquals(listOf(1L, 2L), cloud.opFileSeqsForDevice("own"))
    }

    @Test
    fun unreadablePeerIsNotMarkedSeenAndDoesNotBlockOtherPeers() = runBlocking {
        val cloud = FakeSyncTransport()
        val writer = SimDevice("other", "Go", geomGo103, cloud)
        val reader = SimDevice("reader", "Mini C", geomNoteMiniC, cloud)
        writer.db.pageDao().create(Page(id = "p"))
        writer.db.strokeDao().create(makeStroke("known", "p", 10f, 10f, 90f, 90f))
        assertTrue(writer.sync() is SyncRunResult.Success)
        val descriptor = SyncBatchCodec.decodeDeviceDescriptor(cloud.listDeviceDescriptors().single().jsonBytes)
        val future = descriptor.copy(deviceId = "future", protocolVersion = SyncProtocol.VERSION + 1, lastSeq = 0L)
        for (bytes in listOf("{".toByteArray(), SyncBatchCodec.encodeDeviceDescriptor(future))) {
            cloud.writeDeviceDescriptor("future", bytes)
            assertTrue(reader.sync() is SyncRunResult.Failed)
            assertTrue(hasStroke(reader, "known"))
            assertNull(reader.identityStore.lastRemotePeekFingerprint)
            assertNull(reader.db.deviceSyncDao().getPeerCursor("future"))
        }
        cloud.writeDeviceDescriptor("future", SyncBatchCodec.encodeDeviceDescriptor(
            future.copy(appVersion = "1.1.7", protocolVersion = SyncProtocol.VERSION)
        ))
        assertTrue(reader.sync() is SyncRunResult.Success)
    }

    /** An upload that arrived while its reply was lost must be recognised on retry, not sent again under the same number with more ops in it. */
    @Test
    fun lostUploadReply_thenMoreEdits_peerThatReadTheFirstFileStillGetsTheRest() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        palma.db.pageDao().create(Page(id = "p1"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        cloud.loseReplyOfNextUploads.set(1)
        assertTrue("The Palma sees a network error", palma.sync() is SyncRunResult.Failed)
        assertEquals("The file did arrive", listOf(1L), cloud.opFileSeqsForDevice("dev-palma"))

        // More writing on the Palma before its retry
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().create(makeStroke("s2", "p1", 20f, 20f, 120f, 120f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        val seqs = cloud.opFileSeqsForDevice("dev-palma")
        assertEquals("The retry must not put a second file under a used number", seqs.distinct(), seqs)
        assertEquals(0, palma.db.deviceSyncDao().countOutboxOps())

        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(hasStroke(miniC, "s1"))
        assertTrue("The stroke written before the retry must reach the peer", hasStroke(miniC, "s2"))
        assertEquals("Each stroke exactly once", 2, miniC.db.strokeDao().getAllStrokes().size)
    }

    /** A peer that uploads while this tablet's cycle is under way must still look "changed" at the next peek. */
    @Test
    fun peerUploadDuringOurCycle_isNotRecordedAsSeen() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        palma.db.pageDao().create(Page(id = "p1"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)

        // While the Mini C's next cycle runs (after it read the descriptors), the Palma uploads again
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().create(makeStroke("s2", "p1", 20f, 20f, 120f, 120f))
        cloud.afterNextDescriptorListing = { assertTrue(palma.sync() is SyncRunResult.Success) }
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertFalse("This cycle listed before the upload, so it can't have it yet", hasStroke(miniC, "s2"))

        assertNotEquals(
            "The peek must still see a change, or the upload stays unread until the Palma's next edit",
            cloud.peekPeerActivityFingerprint("dev-minic"),
            miniC.identityStore.lastRemotePeekFingerprint
        )
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(hasStroke(miniC, "s2"))
        assertEquals(cloud.peekPeerActivityFingerprint("dev-minic"), miniC.identityStore.lastRemotePeekFingerprint)
    }

    /** A blank page the user added stays, is not sent while blank, and a pull causes no upload of its own. */
    @Test
    fun addedBlankPage_survivesAPull_staysLocal_andPullsDoNotEcho() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        miniC.db.pageDao().create(Page(id = "p1"))
        miniC.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        miniC.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        assertTrue(miniC.sync() is SyncRunResult.Success)

        // The Palma looked at the day before the first pull: BooxDay made it a blank page of its own
        palma.db.pageDao().create(Page(id = "palma-blank"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("palma-blank"), openPageId = "palma-blank"))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertEquals("The untouched blank page gives way to the page with ink", listOf("p1"), palma.db.dayPageDao().getByDate("2026-12-05")!!.pageIds)
        assertEquals("What was pulled must not be sent back", 0, (palma.sync() as SyncRunResult.Success).pushedOps)
        assertEquals("No extra blank page may reach the other tablet", listOf("p1"), run {
            assertTrue(miniC.sync() is SyncRunResult.Success)
            miniC.db.dayPageDao().getByDate("2026-12-05")!!.pageIds
        })

        // The user adds page 2 on the Palma and has not written on it yet
        palma.db.pageDao().create(Page(id = "p2-added"))
        palma.db.dayPageDao().update(palma.db.dayPageDao().getByDate("2026-12-05")!!.copy(pageIds = listOf("p1", "p2-added")))
        palma.wallClock.addAndGet(5_000L)
        assertTrue(palma.sync() is SyncRunResult.Success)

        // The Mini C writes more on page 1; the Palma pulls a day op that does not know page 2
        miniC.wallClock.addAndGet(10_000L)
        miniC.db.strokeDao().create(makeStroke("s2", "p1", 20f, 20f, 120f, 120f))
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertEquals("A blank page is not sent to other tablets", listOf("p1"), miniC.db.dayPageDao().getByDate("2026-12-05")!!.pageIds)
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertEquals(listOf("p1", "p2-added"), palma.db.dayPageDao().getByDate("2026-12-05")!!.pageIds)
        assertNotNull("The page the user added must still exist", palma.db.pageDao().getById("p2-added"))

        // Once written on, page 2 goes to the other tablet
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().create(makeStroke("s3", "p2-added", 10f, 10f, 100f, 100f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertEquals(listOf("p1", "p2-added"), miniC.db.dayPageDao().getByDate("2026-12-05")!!.pageIds)
        assertTrue(hasStroke(miniC, "s3"))

        // Settled: neither tablet has anything left to send
        assertEquals(0, (palma.sync() as SyncRunResult.Success).pushedOps)
        assertEquals(0, (miniC.sync() as SyncRunResult.Success).pushedOps)
        assertEquals(0, (palma.sync() as SyncRunResult.Success).pushedOps)
    }

    /** Ink moved with the lasso keeps its stroke ids (removed, added again): the new position must reach the peer. */
    @Test
    fun lassoMovedStroke_sameId_arrivesAtItsNewPlace() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        palma.db.pageDao().create(Page(id = "p1"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertEquals(10f, miniC.db.strokeDao().getById("s1").left, 0.5f)

        // SelectionState's move: remove the strokes, add them again displaced, same ids
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().deleteAll(listOf("s1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 310f, 410f, 400f, 500f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        // The incoming move waits, with its cursor, until the pending local edit is resolved.
        val pending = com.boox.day.data.UnsavedStrokes
        val save = pending.save
        try {
            pending.save = { _, _, _, _ -> throw java.io.IOException() }
            pending.write(context, "p1", listOf("s1"), emptyList())
            miniC.sync()
            assertEquals(10f, miniC.db.strokeDao().getById("s1").left, 0.5f)
        } finally {
            pending.resetForTest()
            pending.save = save
        }
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue("The moved stroke must not be deleted on the peer", hasStroke(miniC, "s1"))
        assertEquals("The peer must show the stroke at its new place", 310f, miniC.db.strokeDao().getById("s1").left, 0.5f)
    }

    /** A handwritten task whose ink has not arrived yet looks empty; that must not delete it everywhere. */
    @Test
    fun remoteInkOnlyTask_withoutItsInkYet_isNotDeletedByTheNextScan() = runBlocking {
        val cloud = FakeSyncTransport()
        val go103 = SimDevice("dev-go103", "Go 10.3", geomGo103, cloud)
        val miniC = SimDevice("dev-minic", "Note Mini C", geomNoteMiniC, cloud)
        miniC.createTaskPage("2026-12-05", 0)

        // The task op arrives in one file; the file with its ink is still on its way
        val taskOnly = SyncBatchCodec.buildEnvelope(
            syncSpaceId = "space",
            deviceId = "dev-go103",
            seq = 1L,
            authorDevice = AuthorDeviceInfo("Go 10.3", geomGo103.canvasWidthPx, geomGo103.canvasHeightPx, 300),
            ops = listOf(
                SyncWireOp(
                    opId = "op-task",
                    type = DeviceSyncOpType.TASK_UPSERT,
                    entityType = DeviceSyncEntityType.TASK,
                    entityId = "ink-only-task",
                    hlc = "1765000000000-0000-dev-go103",
                    payload = json.encodeToJsonElement(
                        TaskPayload.serializer(),
                        TaskPayload(
                            syncTaskId = "ink-only-task",
                            dayDate = "2026-12-05",
                            preferredPageIndex = 0,
                            preferredRowIndex = 2,
                            createdAt = 1_765_000_000_000L
                        )
                    )
                )
            ),
            nowMs = 1_765_000_000_000L
        )
        assertTrue(miniC.applier.applyBatch(taskOnly) is ApplyOutcome.Applied)
        assertNotNull(miniC.db.taskDao().getBySyncTaskId("ink-only-task"))

        miniC.wallClock.addAndGet(5_000L)
        miniC.scanner.scan()
        assertNotNull("The task must keep its sync id while its ink is on the way", miniC.db.taskDao().getBySyncTaskId("ink-only-task"))
        assertTrue(
            "No delete may be queued for a task another tablet wrote",
            miniC.db.deviceSyncDao().getAllOutboxOps().none { it.opType == DeviceSyncOpType.TASK_DELETE }
        )
        assertNotNull(go103)
    }

    /** Ink written offline on a page that the other tablet deleted meanwhile must not be thrown away. */
    @Test
    fun offlineInkOnAPageDeletedElsewhere_isKept_andThePageComesBack() = runBlocking {
        val cloud = FakeSyncTransport()
        val palma = SimDevice("dev-palma", "BOOX Palma 3", geomPalma3, cloud)
        val miniC = SimDevice("dev-minic", "BOOX Note Mini C", geomNoteMiniC, cloud)

        palma.db.pageDao().create(Page(id = "p1"))
        palma.db.dayPageDao().insert(DayPage(date = "2026-12-05", pageIds = listOf("p1"), openPageId = "p1"))
        palma.db.strokeDao().create(makeStroke("s1", "p1", 10f, 10f, 100f, 100f))
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)

        // The Mini C deletes the page; the Palma, offline, keeps writing on it
        miniC.wallClock.addAndGet(5_000L)
        miniC.db.dayPageDao().delete("2026-12-05")
        miniC.db.pageDao().delete("p1")
        assertTrue(miniC.sync() is SyncRunResult.Success)
        palma.wallClock.addAndGet(10_000L)
        palma.db.strokeDao().create(makeStroke("s-offline", "p1", 20f, 200f, 120f, 300f))

        assertTrue(palma.sync(allowMassDeletes = true) is SyncRunResult.Success)
        assertNotNull("The page with unsent ink must survive the delete", palma.db.pageDao().getById("p1"))
        assertTrue(hasStroke(palma, "s-offline"))
        assertEquals(listOf("p1"), palma.db.dayPageDao().getByDate("2026-12-05")?.pageIds)

        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertEquals("Writing wins over the delete on the other tablet too", listOf("p1"), miniC.db.dayPageDao().getByDate("2026-12-05")?.pageIds)
        assertTrue(hasStroke(miniC, "s-offline"))
        assertTrue(hasStroke(miniC, "s1"))
    }

    private fun hasStroke(dev: SimDevice, strokeId: String): Boolean =
        dev.db.strokeDao().getAllStrokes().any { it.id == strokeId }
}
