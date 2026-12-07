package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.APP_DATABASE_FILE_NAME
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.KvProxy
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskRepository
import com.boox.day.data.getDbDir
import com.boox.day.editor.utils.TasksInkLayout
import com.boox.day.tasks.TaskPagination
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs

/**
 * One true copy of task ink (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1). Each test is one promise:
 * a task's handwriting stays as it was written, whatever the other tablets do to show it.
 *
 * Coordinates in these tests are measured from the start of a row's writing area unless a comment
 * says page pixels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CrossDeviceTaskInkTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cloud = FakeSyncTransport()
    private val devices = mutableListOf<SyncSimDevice>()
    private var appDatabaseInUse = false

    private fun device(id: String, name: String, screen: LocalDeviceGeometry, startsLaterMs: Long = 0L) =
        SyncSimDevice(context, id, name, screen, cloud, initialWallMs = 1_765_000_000_000L + startsLaterMs)
            .also { devices += it }

    /** The one tablet per test that runs the app's real task code: move, re-fit to new rows, full screen. */
    private fun appDevice(id: String, name: String, screen: LocalDeviceGeometry, startsLaterMs: Long = 0L): SyncSimDevice {
        check(!appDatabaseInUse) { "Only one tablet per test can use the app's own database" }
        deleteAppDatabaseFiles()
        appDatabaseInUse = true
        GlobalAppSettings.setTasksCanvasHeight(screen.tasksCanvasHeightPx)
        GlobalAppSettings.setTasksTopOffsetPx(screen.tasksTopOffsetPx)
        TaskRepository(context).invalidateTaskCache()
        TaskPagination.init(context)
        return SyncSimDevice(
            context, id, name, screen, cloud,
            initialWallMs = 1_765_000_000_000L + startsLaterMs,
            database = AppDatabase.getDatabase(context),
            isDayReflowed = { TaskPagination.isReflowed(it) }
        ).also { devices += it }
    }

    @After
    fun tearDown() {
        if (appDatabaseInUse) runBlocking { TaskPagination.collapse() }
        devices.filter { it.ownsDatabase }.forEach { it.db.close() }
        if (appDatabaseInUse) {
            TaskRepository(context).invalidateTaskCache()
            AppDatabase.closeDatabase()
            deleteAppDatabaseFiles()
            GlobalAppSettings.setTasksCanvasHeight(0f)
            GlobalAppSettings.setTasksTopOffsetPx(0f)
            GlobalAppSettings.update(AppSettings(version = 1))
        }
    }

    private fun deleteAppDatabaseFiles() {
        val file = File(getDbDir(context), APP_DATABASE_FILE_NAME)
        listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }

    // ── What a test writes and reads ────────────────────────────────────────────────────────────

    /** Writes a task by hand in [row] of [day]: each of [strokes] is one pen stroke. */
    private fun SyncSimDevice.writeTask(
        day: String,
        row: Int,
        syncTaskId: String,
        vararg strokes: List<Pair<Float, Float>>,
        text: String? = null,
        pageIndex: Int = 0
    ): Task {
        val rows = db.taskDao().getTasksForPage(day, pageIndex).ifEmpty { createTaskPage(day, pageIndex) }
        val slot = rows.first { it.rowIndex == row }
        db.taskDao().update(slot.copy(syncTaskId = syncTaskId, typedText = text))
        addInk(syncTaskId, *strokes)
        return db.taskDao().getBySyncTaskId(syncTaskId)!!
    }

    /** More pen strokes in the task's row, as this tablet's user sees the row. Returns their ids. */
    private fun SyncSimDevice.addInk(syncTaskId: String, vararg strokes: List<Pair<Float, Float>>): List<String> {
        val task = db.taskDao().getBySyncTaskId(syncTaskId)!!
        val frame = geometry.rowFrame(task.rowIndex)
        val already = db.strokeDao().getAllForPage(task.pageId).size
        return strokes.mapIndexed { i, points ->
            val strokeId = "$syncTaskId-$id-s${already + i}"
            db.strokeDao().create(
                simStroke(strokeId, task.pageId, *points.map { (x, y) -> frame.drawLeftPx + x to frame.rowTopPx + y }.toTypedArray())
            )
            strokeId
        }
    }

    /** The task's ink on this tablet, measured from the start of its row's writing area. */
    private fun SyncSimDevice.inkInRow(syncTaskId: String): List<List<Pair<Float, Float>>> {
        val task = db.taskDao().getBySyncTaskId(syncTaskId) ?: return emptyList()
        val frame = geometry.rowFrame(task.rowIndex)
        return taskInk(syncTaskId).map { stroke -> stroke.points.map { it.x - frame.drawLeftPx to it.y - frame.rowTopPx } }
    }

    private fun assertSameInk(message: String, expected: List<List<Pair<Float, Float>>>, actual: List<List<Pair<Float, Float>>>, within: Float = 0.02f) {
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

    // ── W3: what arrives is what was written ────────────────────────────────────────────────────

    /** A short task from the biggest tablet fits the smallest one's row as it is: it must not be shrunk. */
    @Test
    fun shortTaskFromGo103_showsAtRealSizeOnPalma3() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3)
        // Two words, 260 px long and 40 px tall, around the middle line of the Go 10.3's 140 px row
        go103.writeTask(DAY, 0, "t-short", listOf(40f to 50f, 170f to 90f, 300f to 60f))
        syncAll(go103, palma)

        val onPalma = palma.taskInk("t-short").single()
        assertEquals("pen line thickness on the Palma 3", 5f, onPalma.size, 0.001f)
        assertEquals("length of the writing on the Palma 3", 260f, onPalma.right - onPalma.left, 0.5f)
    }

    /** A tail that drops below the row line is part of the writing: it is never flattened onto the line. */
    @Test
    fun inkThatPokesOutOfItsRow_keepsItsShapeOnEveryScreen() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val others = listOf(
            device("dev-minic", "Note Mini C", SimScreens.noteMiniC),
            device("dev-go7", "Go 7", SimScreens.go7),
            device("dev-go6", "Go 6", SimScreens.go6),
            device("dev-palma", "Palma 3", SimScreens.palma3)
        )
        // A "g": its tail ends 30 px below the bottom of the 140 px row. 20 px wide, 110 px tall.
        go103.writeTask(DAY, 0, "t-tail", listOf(150f to 60f, 170f to 115f, 160f to 170f))
        syncAll(go103, *others.toTypedArray())

        for (dev in others) {
            val stroke = dev.taskInk("t-tail").single()
            val shape = (stroke.bottom - stroke.top) / (stroke.right - stroke.left)
            assertEquals("height ÷ width of the tail on the ${dev.name}", 110f / 20f, shape, 0.1f)
        }
    }

    // ── W4: a tablet never sends its fitted copy back out ───────────────────────────────────────

    /** Another tablet moving the task to another day must not change a single point of its handwriting. */
    @Test
    fun taskMovedOnAnotherTablet_comesBackWithItsInkUnchanged() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-move", listOf(40f to 30f, 320f to 70f, 600f to 110f), listOf(620f to 40f, 640f to 100f))
        val written = go103.inkInRow("t-move")
        syncAll(go103, miniC)

        // The Mini C's user moves the task to the next day (the app's own move)
        miniC.wallClock.addAndGet(5_000L)
        val onMini = miniC.db.taskDao().getBySyncTaskId("t-move")!!
        val move = TaskRepository(context).moveTaskWithStrokes(onMini, NEXT_DAY, 0, SimScreens.noteMiniC.tasksCanvasHeightPx, context)
        assertTrue("the move on the Mini C", move.success)
        syncAll(miniC, go103)

        val back = go103.db.taskDao().getBySyncTaskId("t-move")
        assertEquals("the task's day on the Go 10.3", NEXT_DAY, back?.dayDate)
        assertEquals("pen line thickness back on the Go 10.3", listOf(5f, 5f), go103.taskInk("t-move").map { it.size })
        assertSameInk("handwriting back on the Go 10.3", written, go103.inkInRow("t-move"))
    }

    /** When a tablet's Tasks rows change height it re-fits the ink it shows. That is its own business. */
    @Test
    fun rowsChangingHeightOnATablet_sendsNothing() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-rows", listOf(40f to 30f, 320f to 70f, 600f to 110f))
        syncAll(go103, miniC, go103, miniC)
        assertEquals("nothing left to send before the change", 0, (miniC.sync() as SyncRunResult.Success).pushedOps)

        // The Mini C's Tasks area becomes 100 px shorter (a taller header, another BOOX DPI setting)
        miniC.wallClock.addAndGet(5_000L)
        val shorter = SimScreens.noteMiniC.copy(tasksCanvasHeightPx = 1150f)
        // The rows its ink was last fitted to, as the app keeps them
        KvProxy(context).setAppSettings(
            GlobalAppSettings.current.copy(
                tasksInkCanvasHeight = SimScreens.noteMiniC.tasksCanvasHeightPx,
                tasksInkTopOffset = SimScreens.noteMiniC.tasksTopOffsetPx
            )
        )
        allowTasksInkLayoutToRunAgain()
        val before = miniC.taskInk("t-rows").single()
        val refitted = TasksInkLayout.ensureInkMatchesRows(context, shorter.tasksCanvasHeightPx, shorter.tasksTopOffsetPx, realignOnFirstRun = false)
        assertTrue("the Mini C re-fitted its ink to the new rows", refitted)
        val after = miniC.db.strokeDao().getById(before.id)
        assertTrue("the ink moved with its row (bottom ${before.bottom} -> ${after.bottom})", after.bottom < before.bottom - 1f)
        GlobalAppSettings.setTasksCanvasHeight(shorter.tasksCanvasHeightPx)
        miniC.geometry = shorter

        assertEquals("ops sent by the Mini C after its rows changed", 0, (miniC.sync() as SyncRunResult.Success).pushedOps)
    }

    // ── W7: ink from two tablets in one task stays lined up ─────────────────────────────────────

    @Test
    fun strokesFromTwoTabletsInOneTask_stayLinedUpOnBoth() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        // A long line of writing on the Go 10.3, ending at (1400, 100)
        go103.writeTask(DAY, 0, "t-two", listOf(40f to 40f, 700f to 70f, 1400f to 100f))
        syncAll(go103, palma)

        // On the Palma the user adds a tick that starts exactly where the writing ends there
        palma.wallClock.addAndGet(5_000L)
        val endOnPalma = palma.inkInRow("t-two").single().last()
        val tickId = palma.addInk(
            "t-two",
            listOf(endOnPalma, endOnPalma.first - 12f to endOnPalma.second - 10f, endOnPalma.first - 20f to endOnPalma.second - 4f)
        ).single()
        syncAll(palma, go103)

        val onGo = go103.taskInk("t-two")
        val writing = onGo.first { it.id != tickId }
        val tick = onGo.first { it.id == tickId }
        val gap = distance(writing.points.last().x to writing.points.last().y, tick.points.first().x to tick.points.first().y)
        assertTrue("on the Go 10.3 the tick starts $gap px from the end of the writing it was joined to", gap <= 1f)
    }

    // ── W8, decision K: sync never waits for a screen to be opened ──────────────────────────────

    @Test
    fun tabletThatNeverShowedTasks_stillReceivesMemosAndTasksAtOnce() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        // A fresh install that has only ever shown Memos: its Tasks rows were never laid out
        val fresh = device("dev-fresh", "Palma 3", SimScreens.palma3.copy(tasksMeasured = false), startsLaterMs = 1_000L)
        go103.db.pageDao().create(Page(id = "memo-1"))
        go103.db.dayPageDao().insert(DayPage(date = DAY, pageIds = listOf("memo-1"), openPageId = "memo-1"))
        go103.db.strokeDao().create(simStroke("memo-ink", "memo-1", 100f to 200f, 400f to 260f))
        go103.writeTask(DAY, 0, "t-hand", listOf(40f to 50f, 300f to 90f), text = "Call Ana")
        syncAll(go103, fresh)

        assertTrue("the memo's ink is on the fresh tablet", fresh.db.strokeDao().getAllForPage("memo-1").any { it.id == "memo-ink" })
        assertEquals("the task is on the fresh tablet", "Call Ana", fresh.db.taskDao().getBySyncTaskId("t-hand")?.typedText)
    }

    // ── W6: a day open on full screen pages ─────────────────────────────────────────────────────

    @Test
    fun taskArrivingWhileItsDayIsInFullScreen_endsInItsOwnRow() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        val repo = TaskRepository(context)
        val (rows, _) = repo.getOrCreateTasksForPage(DAY, 0)
        repo.setTypedText(rows[0].id, "Already here")
        syncAll(miniC, go103)

        // The Mini C shows the day in full screen: pages of 17 rows
        val mini = SimScreens.noteMiniC
        assertTrue(TaskPagination.expand(DAY, rows = 17, normalHeight = mini.tasksCanvasHeightPx, topOffset = mini.tasksTopOffsetPx))

        // Meanwhile the Go 10.3 adds a task on the day's second page, third row
        go103.wallClock.addAndGet(5_000L)
        go103.writeTask(DAY, 2, "t-far", text = "Second page, third row", pageIndex = 1)
        syncAll(go103, miniC)

        assertTrue(TaskPagination.collapse())
        miniC.wallClock.addAndGet(5_000L)
        syncAll(miniC)
        val arrived = miniC.db.taskDao().getBySyncTaskId("t-far")
        assertNotNull("the task is on the Mini C once full screen is closed", arrived)
        assertEquals("page and row on the Mini C", 1 to 2, arrived!!.taskPageIndex to arrived.rowIndex)
    }

    private fun distance(a: Pair<Float, Float>, b: Pair<Float, Float>): Float =
        kotlin.math.hypot(a.first - b.first, a.second - b.second)

    /** [TasksInkLayout] runs once per app start; a test is its own app start. */
    private fun allowTasksInkLayoutToRunAgain() {
        TasksInkLayout::class.java.getDeclaredField("doneThisRun").apply { isAccessible = true }.setBoolean(null, false)
    }

    @Suppress("unused")
    private fun strokeIds(strokes: List<Stroke>) = strokes.map { it.id }

    private companion object {
        const val DAY = "2026-12-08"
        const val NEXT_DAY = "2026-12-09"
    }
}
