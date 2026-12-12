package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.db.Page
import com.boox.day.data.db.SyncTombstone
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.editor.utils.Pen
import com.boox.day.tasks.TaskInkStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Task ink in the situations the independent review of phase 1 found unsafe
 * (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1): each test is one of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskInkHardCasesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cloud = FakeSyncTransport()
    private val devices = mutableListOf<SyncSimDevice>()

    private fun device(
        id: String,
        name: String,
        screen: LocalDeviceGeometry,
        startsLaterMs: Long = 0L,
        reflowedDays: () -> Set<String> = { emptySet() }
    ) = SyncSimDevice(context, id, name, screen, cloud, initialWallMs = 1_765_000_000_000L + startsLaterMs, reflowedDays = reflowedDays)
        .also { devices += it }

    @After
    fun tearDown() {
        devices.forEach { it.db.close() }
    }

    // ── What a test writes and reads ────────────────────────────────────────────────────────────

    private fun SyncSimDevice.writeTask(day: String, row: Int, syncTaskId: String, vararg strokes: List<Pair<Float, Float>>, text: String? = null): Task {
        val rows = db.taskDao().getTasksForPage(day, 0).ifEmpty { createTaskPage(day, 0) }
        db.taskDao().update(rows.first { it.rowIndex == row }.copy(syncTaskId = syncTaskId, typedText = text))
        val task = db.taskDao().getBySyncTaskId(syncTaskId)!!
        val frame = geometry.rowFrame(task.rowIndex)
        strokes.forEachIndexed { i, points ->
            db.strokeDao().create(
                simStroke("$syncTaskId-$id-s$i", task.pageId, *points.map { (x, y) -> frame.drawLeftPx + x to frame.rowTopPx + y }.toTypedArray())
            )
        }
        return task
    }

    /** The task's ink on this tablet, measured from the start of its row's writing area. */
    private fun SyncSimDevice.inkInRow(syncTaskId: String): List<List<Pair<Float, Float>>> {
        val task = db.taskDao().getBySyncTaskId(syncTaskId) ?: return emptyList()
        val frame = geometry.rowFrame(task.rowIndex)
        return taskInk(syncTaskId).map { stroke -> stroke.points.map { it.x - frame.drawLeftPx to it.y - frame.rowTopPx } }
    }

    private fun assertSameInk(message: String, expected: List<List<Pair<Float, Float>>>, actual: List<List<Pair<Float, Float>>>, within: Float) {
        assertEquals("$message: number of strokes", expected.size, actual.size)
        expected.zip(actual).forEachIndexed { s, (want, got) ->
            assertEquals("$message: points in stroke $s", want.size, got.size)
            want.zip(got).forEachIndexed { p, (w, g) ->
                assertTrue(
                    "$message: stroke $s point $p is (${g.first}, ${g.second}), written at (${w.first}, ${w.second})",
                    abs(w.first - g.first) <= within && abs(w.second - g.second) <= within
                )
            }
        }
    }

    private suspend fun syncAll(vararg order: SyncSimDevice) {
        for (dev in order) {
            val result = dev.sync()
            assertTrue("${dev.name} sync: $result", result is SyncRunResult.Success)
        }
    }

    private fun Stroke.piece(id: String, points: List<StrokePoint>) = copy(
        id = id, points = points,
        top = points.minOf { it.y }, bottom = points.maxOf { it.y }, left = points.minOf { it.x }, right = points.maxOf { it.x }
    )

    /** A stroke as another tablet sent it: [xy] in the task's ink space, written in a row box of [frameWidth] x [frameHeight]. */
    private fun SyncSimDevice.receiveStroke(
        strokeId: String,
        syncTaskId: String,
        frameWidth: Float,
        frameHeight: Float,
        createdAt: Long,
        vararg xy: Pair<Float, Float>,
        color: Int = Color.BLACK
    ) {
        val points = xy.mapIndexed { i, (x, y) -> StrokePoint(x = x, y = y, pressure = 1200f + 300f * i, tiltX = 12, tiltY = -8) }
        assertTrue(
            TaskInkStore.storeRemote(
                db, strokeId = strokeId, syncTaskId = syncTaskId, sb1 = encodeStrokePoints(points), points = points,
                size = 5f, pen = Pen.BALLPEN.name, color = color, maxPressure = 4096,
                top = xy.minOf { it.second }, bottom = xy.maxOf { it.second }, left = xy.minOf { it.first }, right = xy.maxOf { it.first },
                frameLeft = 0f, frameTop = 0f, frameWidth = frameWidth, frameHeight = frameHeight,
                createdAt = createdAt, originDeviceId = "dev-other", hlc = hlc.tick().format()
            )
        )
    }

    // ── Every stroke of a shrunken task replaced at once ────────────────────────────────────────

    /**
     * The eraser deletes a stroke and puts its pieces in its place. When that stroke was the task's
     * only one, nothing of the task's ink is left to say how small this tablet shows it: the pieces
     * must still go back to the size the task was written in, not be taken as written at this size.
     */
    @Test
    fun onlyStrokeOfAShrunkenTaskErasedInPieces_keepsItsSizeOnTheWriter() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-long", listOf(40f to 60f, 700f to 70f, 1400f to 80f))
        syncAll(go103, palma)
        val shown = palma.taskInk("t-long").single()
        assertTrue("the long task is shown smaller on the Palma 3 (line ${shown.size})", shown.size < 4f)

        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().deleteAll(listOf(shown.id))
        palma.db.strokeDao().create(shown.piece("piece-1", shown.points.take(2)))
        palma.db.strokeDao().create(shown.piece("piece-2", shown.points.drop(1)))
        syncAll(palma)
        go103.wallClock.addAndGet(10_000L)
        syncAll(go103)

        assertSameInk(
            "the pieces on the tablet that wrote the task",
            listOf(listOf(40f to 60f, 700f to 70f), listOf(700f to 70f, 1400f to 80f)),
            go103.inkInRow("t-long"), within = 0.1f
        )
        assertEquals("the line is as thick as it was written", 5f, go103.taskInk("t-long").first().size, 0.01f)
    }

    /** Undo puts an erased stroke back as it was: it gets the writer's original back, byte for byte. */
    @Test
    fun strokeErasedAndPutBackUnchanged_getsItsOriginalBackByteForByte() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-long", listOf(40f to 60f, 700f to 70f, 1400f to 80f))
        syncAll(go103, palma)
        val written = go103.originalInk("t-long")
        assertEquals(written, palma.originalInk("t-long"))
        val shown = palma.taskInk("t-long").single()

        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().deleteAll(listOf(shown.id))
        assertEquals("the original goes with its stroke", 0, palma.db.taskInkOriginDao().count())
        palma.db.strokeDao().create(shown)
        syncAll(palma)
        go103.wallClock.addAndGet(10_000L)
        syncAll(go103)

        assertEquals("the Palma 3 holds the writer's bytes again", written, palma.originalInk("t-long"))
        assertEquals("the writer's own ink is untouched", written, go103.originalInk("t-long"))
        assertSameInk("on the writer", listOf(listOf(40f to 60f, 700f to 70f, 1400f to 80f)), go103.inkInRow("t-long"), within = 0.02f)
    }

    /** Undo can come after sync has already looked at the erased stroke and sent its delete. */
    @Test
    fun strokeErasedThenPutBackAfterSyncHasRun_stillGetsItsOriginalBack() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-long", listOf(40f to 60f, 700f to 70f, 1400f to 80f))
        syncAll(go103, palma)
        val written = go103.originalInk("t-long")
        val shown = palma.taskInk("t-long").single()

        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().deleteAll(listOf(shown.id))
        syncAll(palma)
        palma.wallClock.addAndGet(5_000L)
        palma.db.strokeDao().create(shown)
        syncAll(palma)
        go103.wallClock.addAndGet(20_000L)
        syncAll(go103)

        assertEquals("the Palma 3 holds the writer's bytes again", written, palma.originalInk("t-long"))
        assertEquals("the writer has its ink as written", written, go103.originalInk("t-long"))
    }

    // ── Copies fitted by a build before originals ───────────────────────────────────────────────

    /**
     * A tablet that synced with an older build shows another tablet's task ink as that build fitted
     * it, and holds no original of it. That copy is never an original: it is not sent, and the
     * writer's own stroke, sent again by the writer's new build, takes its place.
     */
    @Test
    fun copyFittedByAnOlderBuild_isNeverSentAsAnOriginal_andTheWritersOwnTakesItsPlace() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-long", listOf(40f to 60f, 700f to 70f, 1400f to 80f))
        syncAll(go103, palma)
        val written = go103.originalInk("t-long")
        // As an older build left both tablets: the strokes and what sync knows of them, no originals
        go103.db.taskInkOriginDao().deleteAll()
        palma.db.taskInkOriginDao().deleteAll()

        palma.wallClock.addAndGet(5_000L)
        val palmaRun = palma.sync() as SyncRunResult.Success
        assertEquals("the Palma 3 sends nothing about ink it did not write", 0, palmaRun.pushedOps)
        assertEquals("its copy is not taken for an original", 0, palma.db.taskInkOriginDao().count())

        go103.wallClock.addAndGet(10_000L)
        val writerRun = go103.sync() as SyncRunResult.Success
        assertEquals("the writer sends its own stroke once more, as written", 1, writerRun.pushedOps)
        palma.wallClock.addAndGet(15_000L)
        syncAll(palma)

        assertEquals("the Palma 3 holds the writer's original", written, palma.originalInk("t-long"))
        val row = SimScreens.palma3.rowFrame(0)
        assertEquals("fitted to the Palma 3's row from it", row.drawLeftPx + row.drawWidthPx * com.boox.day.tasks.TaskInkFit.AIR, palma.taskInk("t-long").single().right, 0.5f)
    }

    /**
     * A tablet that read the writer's re-sent strokes while still on the older build holds copies
     * and is not sent them again. Its own Re-sync repairs it: what it sends first is stamped below
     * every real edit, so the writer keeps its ink, and reading the writer's files again brings
     * the originals.
     */
    @Test
    fun tabletLeftWithCopies_getsTheOriginalsByItsOwnReSync_andTheWriterKeepsItsInk() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-long", listOf(40f to 60f, 700f to 70f, 1400f to 80f))
        syncAll(go103, palma)
        val written = go103.originalInk("t-long")
        val shownOnWriter = go103.inkInRow("t-long")
        // The Palma 3 read the stroke with a build before originals: the copy and what sync knows of it, no original
        palma.db.taskInkOriginDao().deleteAll()

        palma.wallClock.addAndGet(60_000L)
        DeviceSyncEngine.resetLocalSyncTables(palma.db)
        palma.identityStore.preSyncBaselinePending = true
        syncAll(palma)
        go103.wallClock.addAndGet(120_000L)
        syncAll(go103)
        palma.wallClock.addAndGet(180_000L)
        syncAll(palma)

        assertEquals("the writer's originals", written, go103.originalInk("t-long"))
        assertSameInk("the writer's ink on its own screen", shownOnWriter, go103.inkInRow("t-long"), within = 0.001f)
        assertEquals("the Palma 3 holds the writer's originals", written, palma.originalInk("t-long"))
    }

    /**
     * The same tablet, having last changed that task itself: with no original for the ink in the
     * task's row, the task must still not look empty, or it would be deleted on every tablet.
     */
    @Test
    fun taskWhoseOnlyInkIsACopyFromAnOlderBuild_isNotDeletedEverywhere() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-ink-only", listOf(40f to 60f, 300f to 70f))
        syncAll(go103, palma)
        // The Palma 3 is the tablet that last wrote the task (it moved it once)
        palma.wallClock.addAndGet(5_000L)
        val task = palma.db.taskDao().getBySyncTaskId("t-ink-only")!!
        palma.db.taskDao().update(task.copy(migrationCount = 1))
        syncAll(palma)
        palma.db.taskInkOriginDao().deleteAll()

        palma.wallClock.addAndGet(5_000L)
        syncAll(palma)
        go103.wallClock.addAndGet(20_000L)
        syncAll(go103)

        assertNotNull("the task on the Palma 3", palma.db.taskDao().getBySyncTaskId("t-ink-only"))
        assertNotNull("the task on the tablet that wrote it", go103.db.taskDao().getBySyncTaskId("t-ink-only"))
        assertEquals("its handwriting there", 1, go103.taskInk("t-ink-only").size)
    }

    // ── Ink that arrives before its task ────────────────────────────────────────────────────────

    /**
     * One tablet makes a task, another writes on it. A third reads the second tablet's file first:
     * the stroke's task is not there yet. The stroke waits for it; it is not dropped (that file is
     * never read again).
     */
    @Test
    fun inkWrittenOnAnotherTabletsTask_readBeforeTheTaskItself_isKept() = runBlocking {
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC)
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103, startsLaterMs = 1_000L)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 2_000L)
        syncAll(miniC)   // the Mini C is the first tablet in the cloud's list: its files are read first
        go103.writeTask(DAY, 0, "t-shared", listOf(40f to 50f, 300f to 60f), text = "Call Ana")
        syncAll(go103, miniC)
        miniC.wallClock.addAndGet(5_000L)
        val task = miniC.db.taskDao().getBySyncTaskId("t-shared")!!
        val frame = miniC.geometry.rowFrame(task.rowIndex)
        miniC.db.strokeDao().create(
            simStroke("added-on-minic", task.pageId, frame.drawLeftPx + 400f to frame.rowTopPx + 50f, frame.drawLeftPx + 500f to frame.rowTopPx + 60f)
        )
        syncAll(miniC)

        palma.wallClock.addAndGet(10_000L)
        syncAll(palma)

        val onPalma = palma.taskInk("t-shared").map { it.id }
        assertEquals("strokes of the task on the Palma 3: $onPalma", 2, onPalma.size)
        assertTrue("the stroke the Mini C added", "added-on-minic" in onPalma)
    }

    /** A task deleted once and made again: ink for it that arrives before it is back is newer than that delete, and waits. */
    @Test
    fun inkWaitingForATaskThatWasDeletedOnceBefore_isKeptThroughTheNextLook() {
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3)
        palma.createTaskPage(DAY, 0)
        palma.db.deviceSyncDao().upsertTombstone(SyncTombstone(DeviceSyncEntityType.TASK, "t-back", palma.hlc.tick().format(), 1L))
        val box = SimScreens.go103.rowFrame(0)
        palma.receiveStroke("s-1", "t-back", box.drawWidthPx, box.rowHeightPx, 1_765_000_000_000L, 40f to 50f, 300f to 60f)

        TaskInkStore.adoptNewInk(palma.db, SimScreens.palma3.taskRows(), palma.id)

        assertNotNull("the ink that waits for its task", palma.db.taskInkOriginDao().get("s-1"))
    }

    // ── A snapshot while a day is on full screen pages ──────────────────────────────────────────

    @Test
    fun deferredInkIsPendingUntilTheTaskDayCloses() = runBlocking {
        var fullScreen = setOf(DAY)
        val receiver = device("waiting", "Mini C", SimScreens.go103, reflowedDays = { fullScreen })
        val writer = device("writer", "Palma 3", SimScreens.palma3)
        writer.writeTask(DAY, 0, "t-1", listOf(40f to 50f, 300f to 60f), text = "Call Ana")
        assertTrue(writer.sync() is SyncRunResult.Success)
        val result = receiver.sync() as SyncRunResult.Success
        assertTrue(result.updatesPending)
        assertTrue(receiver.identityStore.updatesPending)
        assertTrue(DeviceSyncRuntime.formatSyncSummary(result, "cloud").contains("waiting"))
        assertEquals(0L, receiver.identityStore.lastSyncAt)
        fullScreen = emptySet()
        assertFalse((receiver.sync() as SyncRunResult.Success).updatesPending)
        assertFalse(receiver.identityStore.updatesPending)
        assertEquals(1, receiver.taskInk("t-1").size)
    }

    @Test
    fun snapshotIsNotMadeWhileADayIsOnFullScreenPages() = runBlocking {
        var fullScreen = setOf(DAY)
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103, reflowedDays = { fullScreen })
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(NEXT_DAY, 0, "t-1", listOf(40f to 50f, 300f to 60f), text = "Call Ana")
        syncAll(go103, palma, go103)

        val during = go103.makeSnapshot()
        assertFalse("a snapshot made with a day on full screen pages: $during", during is CompactionResult.Compacted)
        fullScreen = emptySet()
        val after = go103.makeSnapshot()
        assertTrue("the snapshot once the day is back: $after", after is CompactionResult.Compacted)
    }

    // ── Sync starts over on a tablet that never showed Tasks ────────────────────────────────────

    @Test
    fun tabletThatNeverShowedTasks_sendsTheInkItHolds_whenSyncStartsOver() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val fresh = device("dev-fresh", "Palma 3", SimScreens.palma3.copy(tasksMeasured = false), startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-1", listOf(40f to 50f, 300f to 60f), text = "Call Ana")
        syncAll(go103, fresh)
        val origins = fresh.db.taskInkOriginDao()
        val strokeId = origins.getForTask("t-1").single().strokeId
        val received = origins.get(strokeId)!!.hlc
        assertEquals("no copy has been placed in a row on this tablet", 0, fresh.db.strokeDao().getAllStrokes().size)

        // It joins another sync space: what it holds has to be sent there, the handwriting too
        DeviceSyncEngine.resetLocalSyncTables(fresh.db)
        fresh.wallClock.addAndGet(5_000L)
        val run = fresh.sync()
        assertTrue("sync: $run", run is SyncRunResult.Success)

        val sent = origins.get(strokeId)!!.hlc
        assertTrue("the original was sent again (was $received, is $sent)", sent.isNotEmpty() && sent != received)
    }

    // ── The pen saving a stroke while ink is fitted ─────────────────────────────────────────────

    /**
     * The editor saves a pen stroke with the page's lock held and the database write inside it.
     * Fitting ink takes them in the same order: holding the database while waiting for the page
     * would leave the two waiting for each other, with handwriting unsaved.
     */
    @Test(timeout = 60_000)
    fun fittingInk_andThePenSavingAStroke_doNotWaitForEachOther() {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val fresh = device("dev-fresh", "Palma 3", SimScreens.palma3.copy(tasksMeasured = false), startsLaterMs = 1_000L)
        runBlocking {
            go103.writeTask(DAY, 0, "t-1", listOf(40f to 50f, 300f to 60f), text = "Call Ana")
            syncAll(go103, fresh)
        }
        val task = fresh.db.taskDao().getBySyncTaskId("t-1")!!
        val rows = SimScreens.palma3.taskRows()
        val pageHeld = CountDownLatch(1)
        val fitRunning = CountDownLatch(1)

        val pen = thread(isDaemon = true) {
            PagePersistenceGate.withWrite(task.pageId) {
                pageHeld.countDown()
                fitRunning.await(5, TimeUnit.SECONDS)
                Thread.sleep(500)   // the fit has reached the page by now
                fresh.db.strokeDao().create(simStroke("pen-1", task.pageId, 10f to 10f, 20f to 20f))
            }
        }
        assertTrue(pageHeld.await(5, TimeUnit.SECONDS))
        val fit = thread(isDaemon = true) {
            fitRunning.countDown()
            TaskInkStore.fitWaitingInk(fresh.db, rows)
        }
        pen.join(15_000L)
        fit.join(15_000L)
        if (pen.isAlive || fit.isAlive) {
            devices -= fresh   // its database is held for good: closing it would wait too
            throw AssertionError("the pen's save and the fit wait for each other")
        }
        assertNotNull("the pen stroke is saved", fresh.db.strokeDao().getAllStrokes().firstOrNull { it.id == "pen-1" })
        val waiting = fresh.db.taskInkOriginDao().getForTask("t-1").single()
        assertNotNull("the waiting ink is placed", waiting.fittedScale)
        assertNotNull(fresh.db.strokeDao().getAllStrokes().firstOrNull { it.id == waiting.strokeId })
    }

    /**
     * Sync applies a file while the start-up fit works on the same Tasks page. The fit holds the
     * page and then writes; sync must not wait for the page while it holds the database.
     */
    @Test(timeout = 90_000)
    fun inkArrivingWhileTheStartUpFitHoldsThePage_doesNotLockUp() {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        runBlocking {
            val task = go103.writeTask(DAY, 0, "t-1", text = "Call Ana")
            syncAll(go103, palma)
            go103.wallClock.addAndGet(5_000L)
            val frame = go103.geometry.rowFrame(task.rowIndex)
            go103.db.strokeDao().create(
                simStroke("ink-1", task.pageId, frame.drawLeftPx + 40f to frame.rowTopPx + 50f, frame.drawLeftPx + 300f to frame.rowTopPx + 60f)
            )
            syncAll(go103)
        }
        val page = palma.db.taskDao().getBySyncTaskId("t-1")!!.pageId
        val pageHeld = CountDownLatch(1)
        val syncRunning = CountDownLatch(1)

        val fit = thread(isDaemon = true) {
            PagePersistenceGate.withWrite(page) {
                pageHeld.countDown()
                syncRunning.await(5, TimeUnit.SECONDS)
                Thread.sleep(2_000)   // sync has the file in hand by now
                palma.db.runInTransaction { palma.db.strokeDao().create(simStroke("fit-1", page, 10f to 10f, 20f to 20f)) }
            }
        }
        assertTrue(pageHeld.await(5, TimeUnit.SECONDS))
        var result: SyncRunResult? = null
        palma.wallClock.addAndGet(10_000L)
        val sync = thread(isDaemon = true) {
            syncRunning.countDown()
            result = runBlocking { palma.sync() }
        }
        fit.join(25_000L)
        sync.join(25_000L)
        if (fit.isAlive || sync.isAlive) {
            devices -= palma   // its database is held for good: closing it would wait too
            throw AssertionError("sync and the fit wait for each other")
        }
        assertTrue("sync: $result", result is SyncRunResult.Success)
        assertNotNull("the ink that arrived is placed", palma.db.strokeDao().getAllStrokes().firstOrNull { it.id == "ink-1" })
    }

    // ── What the store itself must hold to ──────────────────────────────────────────────────────

    /** The box a task was written in is picked by when its strokes were written, not by when they were last sent. */
    @Test
    fun strokesSentAgain_doNotChangeTheBoxTheTaskWasWrittenIn() {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val rows = SimScreens.go103.taskRows()
        // Its own ink reaches below its row; on the tablet that wrote it, it stays exactly as written
        go103.writeTask(DAY, 0, "t-box", listOf(40f to 60f, 300f to 190f))
        TaskInkStore.adoptNewInk(go103.db, rows, go103.id)
        val own = go103.taskInk("t-box").single()
        // A later stroke from a Palma 3 (a smaller row box), whose id happens to sort first
        val palmaRow = SimScreens.palma3.rowFrame(0)
        go103.receiveStroke("a-from-palma", "t-box", palmaRow.drawWidthPx, palmaRow.rowHeightPx, 1_765_000_060_000L, 400f to 30f, 500f to 40f)
        TaskInkStore.fitTask(go103.db, rows, "t-box")
        assertEquals("its own ink after the other tablet's stroke arrived", own.points, go103.db.strokeDao().getById(own.id).points)

        // A move, a sort or a restore sends every stroke again: none has a send time for a while
        go103.db.taskInkOriginDao().clearAllHlc()
        TaskInkStore.refitAll(go103.db, rows)

        assertEquals("its own ink after everything was sent again", own.points, go103.db.strokeDao().getById(own.id).points)
    }

    /**
     * Real rows do not start on a hundredth of a pixel (the Go 10.3's: top 2.40625, 138.359375
     * high), and points are stored to a hundredth. Taking ink into its box and back can land a
     * point one hundredth off; that is still the ink as written, and nothing may be rewritten on
     * the tablet that wrote it. (Found on the Go 10.3's own handwriting: 37 of 406 strokes.)
     */
    @Test
    fun ownInkOnRealRows_isNotRewrittenWhenItGetsItsOriginal() {
        val realGo103 = LocalDeviceGeometry(
            canvasWidthPx = 1860, canvasHeightPx = 2480, physicalDpi = 300,
            tasksCanvasHeightPx = 1386f, tasksTopOffsetPx = 2.40625f, tasksControlColumnPx = 365.75f
        )
        val go103 = device("dev-go103", "Go 10.3", realGo103)
        val rows = realGo103.taskRows()
        // Every hundredth of a pixel across one pixel of height, in three rows
        for (row in listOf(1, 2, 6)) {
            go103.writeTask(DAY, row, "t-row-$row", (0..100).map { i -> 40f + i * 3.17f to 30f + i * 0.01f })
        }
        val written = go103.db.strokeDao().getAllStrokes().associate { it.id to it.points }

        assertEquals(3, TaskInkStore.adoptNewInk(go103.db, rows, go103.id))
        val rewritten = TaskInkStore.refitAll(go103.db, rows)

        assertEquals("strokes rewritten on the tablet that wrote them", 0, rewritten.size)
        assertEquals(written, go103.db.strokeDao().getAllStrokes().associate { it.id to it.points })
    }

    @Test
    fun strokeAddedAgainInAnotherColour_isShownInThatColour() {
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3)
        val rows = SimScreens.palma3.taskRows()
        palma.writeTask(DAY, 0, "t-colour", text = "Call Ana")
        val box = SimScreens.go103.rowFrame(0)
        palma.receiveStroke("s-1", "t-colour", box.drawWidthPx, box.rowHeightPx, 1_765_000_000_000L, 40f to 50f, 300f to 60f)
        TaskInkStore.fitTask(palma.db, rows, "t-colour")
        assertEquals(Color.BLACK, palma.db.strokeDao().getById("s-1").color)

        palma.receiveStroke("s-1", "t-colour", box.drawWidthPx, box.rowHeightPx, 1_765_000_000_000L, 40f to 50f, 300f to 60f, color = Color.RED)
        TaskInkStore.fitTask(palma.db, rows, "t-colour")

        assertEquals("the stroke on screen", Color.RED, palma.db.strokeDao().getById("s-1").color)
    }

    /** A damaged file could name a memo stroke as a task stroke: the memo stroke stays where it is. */
    @Test
    fun originalNamingAMemoStroke_doesNotMoveTheMemoStroke() {
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3)
        val rows = SimScreens.palma3.taskRows()
        palma.db.pageDao().create(Page(id = "memo-page"))
        palma.db.strokeDao().create(simStroke("memo-stroke", "memo-page", 100f to 900f, 300f to 950f))
        palma.writeTask(DAY, 0, "t-1", text = "Call Ana")
        val box = SimScreens.go103.rowFrame(0)
        palma.receiveStroke("memo-stroke", "t-1", box.drawWidthPx, box.rowHeightPx, 1_765_000_000_000L, 40f to 50f, 300f to 60f)

        TaskInkStore.fitTask(palma.db, rows, "t-1")

        val memo = palma.db.strokeDao().getById("memo-stroke")
        assertEquals("the memo stroke's page", "memo-page", memo.pageId)
        assertEquals(900f, memo.top, 0.001f)
    }

    /** A page of more than ten rows (a day left on full screen pages) is laid out differently: its ink waits. */
    @Test
    fun inkOnAPageOfMoreThanTenRows_isNotGivenToTheTenthRowsTask() {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val rows = SimScreens.go103.taskRows()
        val page = go103.createTaskPage(DAY, 0).first().pageId
        go103.db.taskDao().insertAll((10 until 17).map { Task(dayDate = DAY, taskPageIndex = 0, rowIndex = it, pageId = page) })
        val row13Top = rows.topOffset + 13 * rows.rowHeight
        go103.db.strokeDao().create(simStroke("in-row-13", page, rows.writingLeft + 40f to row13Top + 50f, rows.writingLeft + 300f to row13Top + 60f))

        val adopted = TaskInkStore.adoptNewInk(go103.db, rows, go103.id)

        assertEquals("strokes given an original", 0, adopted)
        assertTrue("no row was given a task id for it", go103.db.taskDao().getTasksForPageId(page).none { it.syncTaskId != null })
    }

    private companion object {
        const val DAY = "2026-12-08"
        const val NEXT_DAY = "2026-12-09"
    }
}
