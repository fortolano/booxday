package com.boox.day.devicesync

import android.app.Application
import com.boox.day.data.db.Kv
import com.boox.day.APP_SETTINGS_KEY
import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.APP_DATABASE_FILE_NAME
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncOpType
import com.boox.day.data.db.KvProxy
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskRepository
import com.boox.day.data.db.encodeStrokePoints
import com.boox.day.data.getDbDir
import com.boox.day.editor.utils.TasksInkLayout
import com.boox.day.tasks.TaskInkStore
import com.boox.day.tasks.TaskPagination
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
            reflowedDays = { TaskPagination.reflowedDays() }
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

    /** Another tablet moving the task to another day and sorting that day must not change a byte of its handwriting. */
    @Test
    fun taskMovedAndSortedOnAnotherTablet_comesBackWithItsInkUnchanged() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        val repo = TaskRepository(context)
        val canvasHeight = SimScreens.noteMiniC.tasksCanvasHeightPx
        go103.writeTask(DAY, 0, "t-move", listOf(40f to 30f, 320f to 70f, 600f to 110f), listOf(620f to 40f, 640f to 100f))
        val written = go103.inkInRow("t-move")
        syncAll(go103, miniC)
        val original = go103.originalInk("t-move")
        assertEquals("strokes kept as written on the Go 10.3", 2, original.size)
        assertEquals("the Mini C holds the same bytes", original, miniC.originalInk("t-move"))

        // The Mini C's user moves the task to the next day (the app's own move)
        miniC.wallClock.addAndGet(5_000L)
        val move = repo.moveTaskWithStrokes(miniC.db.taskDao().getBySyncTaskId("t-move")!!, NEXT_DAY, 0, canvasHeight, context)
        assertTrue("the move on the Mini C", move.success)
        assertEquals("strokes left without their original by the move", emptyList<String>(), miniC.db.taskInkOriginDao().getTaskStrokeIdsWithoutOrigin())
        assertEquals("originals on the Mini C after the move", original, miniC.originalInk("t-move"))
        syncAll(miniC, go103)
        assertEquals("the task's day on the Go 10.3", NEXT_DAY, go103.db.taskDao().getBySyncTaskId("t-move")?.dayDate)
        assertEquals("originals back on the Go 10.3 after the move", original, go103.originalInk("t-move"))
        assertSameInk("handwriting on the Go 10.3 after the move", written, go103.inkInRow("t-move"))

        // Then sorts the day: the task goes to the fifth row
        miniC.wallClock.addAndGet(5_000L)
        val moved = miniC.db.taskDao().getBySyncTaskId("t-move")!!
        val fifthRow = miniC.db.taskDao().getTasksForPage(NEXT_DAY, moved.taskPageIndex).first { it.rowIndex == 4 }
        assertTrue(
            "the sort on the Mini C",
            repo.reorderTasksWithStrokes(NEXT_DAY, listOf(TaskRepository.TaskReorderItem(repo.readForEdit(moved, canvasHeight)!!, moved.taskPageIndex, 4, fifthRow.id)), canvasHeight)
        )
        assertEquals("strokes left without their original by the sort", emptyList<String>(), miniC.db.taskInkOriginDao().getTaskStrokeIdsWithoutOrigin())
        syncAll(miniC, go103)

        val back = go103.db.taskDao().getBySyncTaskId("t-move")
        assertEquals("the task's row on the Go 10.3", 4, back?.rowIndex)
        assertEquals("originals back on the Go 10.3 after the sort", original, go103.originalInk("t-move"))
        assertEquals("pen line thickness back on the Go 10.3", listOf(5f, 5f), go103.taskInk("t-move").map { it.size })
        assertSameInk("handwriting back on the Go 10.3", written, go103.inkInRow("t-move"))
        assertEquals("the round trip leaves the Go 10.3 nothing to send", 0, (go103.sync() as SyncRunResult.Success).pushedOps)
    }

    /**
     * A row detail set on another tablet (here the priority) shows on a day this tablet already had open.
     * The app remembers each tasks page it has read, and sync writes the rows without the code that forgets them.
     */
    @Test
    fun priorityChangedOnAnotherTablet_showsOnADayAlreadyOpenHere() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        val repo = TaskRepository(context)
        fun shownOnTheMiniC() = repo.getOrCreateTasksForPage(DAY, 0).first.first { it.syncTaskId == "t-prio" }.priority
        go103.writeTask(DAY, 0, "t-prio", listOf(40f to 40f, 300f to 80f))
        syncAll(go103, miniC)
        assertEquals("priority on the Mini C's Tasks screen at first", "", shownOnTheMiniC())

        go103.wallClock.addAndGet(5_000L)
        val task = go103.db.taskDao().getBySyncTaskId("t-prio")!!
        go103.db.taskDao().update(task.copy(priority = "A", updatedAt = java.util.Date(go103.wallClock.get())))
        syncAll(go103, miniC)

        assertEquals("priority saved on the Mini C", "A", miniC.db.taskDao().getBySyncTaskId("t-prio")?.priority)
        assertEquals("priority on the Mini C's Tasks screen after the sync", "A", shownOnTheMiniC())
    }

    /** A copy of a task is a task of its own with the same handwriting, at its real size on the tablet that wrote it. */
    @Test
    fun taskCopiedOnAnotherTablet_keepsTheOriginalInk() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        // 1,360 px of writing: wider than the Mini C's row, so it is shown shrunk there
        go103.writeTask(DAY, 0, "t-copy", listOf(40f to 40f, 700f to 70f, 1400f to 100f))
        syncAll(go103, miniC)
        val original = go103.originalInk("t-copy")
        assertTrue("shown shrunk on the Mini C", miniC.taskInk("t-copy").single().size < 5f)

        miniC.wallClock.addAndGet(5_000L)
        val copied = TaskRepository(context).copySingleTask(
            miniC.db.taskDao().getBySyncTaskId("t-copy")!!, NEXT_DAY, 0, SimScreens.noteMiniC.tasksCanvasHeightPx
        )
        assertTrue("the copy on the Mini C: $copied", copied.isSuccess)
        val copyId = miniC.db.taskDao().getTasksForDay(NEXT_DAY).single { it.syncTaskId != null }.syncTaskId!!
        assertEquals("the copy's originals on the Mini C", original, miniC.originalInk(copyId))
        syncAll(miniC, go103)

        assertEquals("the copy's originals on the Go 10.3", original, go103.originalInk(copyId))
        val onGo = go103.taskInk(copyId).single()
        assertEquals("the copy's pen line on the Go 10.3", 5f, onGo.size, 0.001f)
        assertEquals("the copy's length on the Go 10.3", 1360f, onGo.right - onGo.left, 0.5f)
        assertEquals("the task it was copied from is still there", DAY, go103.db.taskDao().getBySyncTaskId("t-copy")?.dayDate)
    }

    /** A tablet that joins later gets the writer's ink, whichever tablet made the snapshot it joins from. */
    @Test
    fun tabletJoiningFromAnotherTabletsSnapshot_getsTheWritersOriginal() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-snap", listOf(40f to 40f, 700f to 70f, 1400f to 100f))
        syncAll(go103, palma, go103)
        val original = go103.originalInk("t-snap")
        assertTrue("shown shrunk on the Palma 3", palma.taskInk("t-snap").single().size < 3f)

        palma.wallClock.addAndGet(5_000L)
        val snapshot = palma.makeSnapshot()
        assertTrue("the Palma 3's snapshot: $snapshot", snapshot is CompactionResult.Compacted)
        val go7 = device("dev-go7", "Go 7", SimScreens.go7, startsLaterMs = 10_000L)
        val joined = go7.sync()
        assertNotNull("the Go 7 joined from the snapshot: $joined", (joined as? SyncRunResult.Success)?.appliedSnapshotEpoch)

        assertEquals("the Go 7 holds the Go 10.3's ink as written", original, go7.originalInk("t-snap"))
        val shown = go7.taskInk("t-snap").single()
        val row = SimScreens.go7.rowFrame(0)
        assertEquals("fitted to the Go 7's own row: it ends with air before the row's end", row.drawLeftPx + row.drawWidthPx * com.boox.day.tasks.TaskInkFit.AIR, shown.right, 0.5f)
    }

    /** When a tablet's Tasks rows change height it re-fits the ink it shows. That is its own business. */
    @Test
    fun rowsChangingHeightOnATablet_sendsNothing() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = appDevice("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-rows", listOf(40f to 30f, 320f to 70f, 600f to 110f))
        syncAll(go103, miniC, go103)
        // The rows the Mini C's ink was last fitted to, as the app keeps them
        KvProxy(context).setAppSettings(
            GlobalAppSettings.current.copy(
                tasksInkCanvasHeight = SimScreens.noteMiniC.tasksCanvasHeightPx,
                tasksInkTopOffset = SimScreens.noteMiniC.tasksTopOffsetPx
            )
        )
        syncAll(miniC)
        assertEquals("nothing left to send before the change", 0, (miniC.sync() as SyncRunResult.Success).pushedOps)

        // The Mini C's Tasks area becomes 100 px shorter (a taller header, another BOOX DPI setting)
        miniC.wallClock.addAndGet(5_000L)
        val shorter = SimScreens.noteMiniC.copy(tasksCanvasHeightPx = 1150f)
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

    /**
     * For a moment after its rows change, a tablet's stored ink is still on the rows it was last
     * fitted to. Sync reads the ink with those rows, or it would take a stroke for another row's.
     */
    @Test
    fun rowsJustMeasuredAnew_doNotChangeHowSyncReadsTheStoredInk() {
        val previous = GlobalAppSettings.current
        val previousHeight = GlobalAppSettings.tasksCanvasHeight
        try {
            GlobalAppSettings.loaded = true
            GlobalAppSettings.update(previous.copy(tasksInkCanvasHeight = 1250f, tasksInkTopOffset = 100f))
            GlobalAppSettings.setTasksCanvasHeight(1150f)
            val rows = LocalDeviceGeometry.fromDevice(context).taskRowsOrNull()
            assertEquals("the rows the stored ink is on", 1250f, rows?.canvasHeight)
            assertEquals(100f, rows?.topOffset)

            // Nothing saved yet (the first start): the rows as measured
            GlobalAppSettings.update(previous.copy(tasksInkCanvasHeight = 0f, tasksInkTopOffset = 0f))
            assertEquals(1150f, LocalDeviceGeometry.fromDevice(context).taskRowsOrNull()?.canvasHeight)

            // Neither known (Tasks never laid out here): no rows, the ink waits
            GlobalAppSettings.setTasksCanvasHeight(0f)
            assertEquals(null, LocalDeviceGeometry.fromDevice(context).taskRowsOrNull())

            // A background sync with BooxDay closed: the screen never loaded the settings, the saved rows are read
            GlobalAppSettings.loaded = false
            val closedApp = appDevice("dev-closed", "Note Mini C", SimScreens.noteMiniC)
            closedApp.db.kvDao().set(
                Kv(APP_SETTINGS_KEY, Json.encodeToString(AppSettings.serializer(), previous.copy(tasksInkCanvasHeight = 1250f, tasksInkTopOffset = 100f)))
            )
            GlobalAppSettings.setTasksCanvasHeight(0f)
            assertEquals("the saved rows, with the app closed", 1250f, LocalDeviceGeometry.fromDevice(context).taskRowsOrNull()?.canvasHeight)
        } finally {
            GlobalAppSettings.loaded = false
            GlobalAppSettings.update(previous)
            GlobalAppSettings.setTasksCanvasHeight(previousHeight)
        }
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
        val task = fresh.db.taskDao().getBySyncTaskId("t-hand")
        assertEquals("the task is on the fresh tablet", "Call Ana", task?.typedText)
        assertEquals("its handwriting is kept as written", go103.originalInk("t-hand"), fresh.originalInk("t-hand"))
        assertTrue("no ink is placed while the rows are unknown", fresh.db.strokeDao().getAllForPage(task!!.pageId).isEmpty())

        // Still without ever showing Tasks, it makes a snapshot: a tablet joining from it gets the handwriting
        fresh.wallClock.addAndGet(5_000L)
        assertTrue(fresh.makeSnapshot() is CompactionResult.Compacted)
        val third = device("dev-third", "Go 7", SimScreens.go7, startsLaterMs = 10_000L)
        assertNotNull((third.sync() as? SyncRunResult.Success)?.appliedSnapshotEpoch)
        assertEquals("the third tablet holds the handwriting as written", go103.originalInk("t-hand"), third.originalInk("t-hand"))

        // The rows are laid out for the first time: the handwriting is there, fitted, and nothing is fetched or sent for it
        fresh.geometry = SimScreens.palma3
        assertEquals("fitted copies built when the rows became known", 1, TaskInkStore.fitWaitingInk(fresh.db, fresh.geometry.taskRows()).size)
        val shown = fresh.taskInk("t-hand").single()
        val row = SimScreens.palma3.rowFrame(0)
        assertTrue("inside the Palma 3's row", shown.top >= row.rowTopPx && shown.bottom <= row.rowTopPx + row.rowHeightPx && shown.left >= row.drawLeftPx)
        assertEquals("pen line thickness", 5f, shown.size, 0.001f)
        assertEquals("ops sent by the fresh tablet", 0, (fresh.sync() as SyncRunResult.Success).pushedOps)
    }

    /** While a task's handwriting waits to be placed, its row looks empty. It must not be given to another task. */
    @Test
    fun rowWhoseHandwritingIsNotPlacedYet_isNotTakenForAnotherTask() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val fresh = appDevice("dev-fresh", "Note Mini C", SimScreens.noteMiniC.copy(tasksMeasured = false), startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-wait", listOf(40f to 50f, 300f to 90f))   // handwriting only, no words
        syncAll(go103, fresh)

        val repo = TaskRepository(context)
        val (rows, _) = repo.getOrCreateTasksForPage(DAY, 0)
        val waiting = rows.single { it.syncTaskId == "t-wait" }
        assertTrue("the row is known to hold handwriting", TaskInkStore.rowHoldsInk(waiting))
        val free = repo.findFirstEmptyRow(rows, SimScreens.noteMiniC.tasksCanvasHeightPx)
        assertTrue("row ${waiting.rowIndex} holds the waiting task; the first free row is $free", free != waiting.rowIndex)
        assertTrue("it counts as a task with content", repo.taskHasRealContent(waiting, SimScreens.noteMiniC.tasksCanvasHeightPx))
    }

    /** A stroke sent by a build from before originals (page pixels plus the sender's row) is accepted and shown. */
    @Test
    fun strokeSentByAnOlderBuild_isAcceptedAndShown() = runBlocking {
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC)
        miniC.createTaskPage(DAY, 0)
        val senderRow = SimScreens.go103.rowFrame(2)
        val senderPoints = listOf(
            StrokePoint(x = senderRow.drawLeftPx + 40f, y = senderRow.rowTopPx + 50f, pressure = 1200f),
            StrokePoint(x = senderRow.drawLeftPx + 300f, y = senderRow.rowTopPx + 90f, pressure = 1500f)
        )
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val stamp = "1765000000000-0000-dev-old"
        val batch = SyncBatchCodec.buildEnvelope(
            syncSpaceId = "space", deviceId = "dev-old", seq = 1L,
            authorDevice = AuthorDeviceInfo("Go 10.3", 1860, 2480, 300),
            ops = listOf(
                SyncWireOp(
                    opId = "op-task", type = DeviceSyncOpType.TASK_UPSERT, entityType = DeviceSyncEntityType.TASK,
                    entityId = "t-old", hlc = stamp,
                    payload = json.encodeToJsonElement(
                        TaskPayload.serializer(),
                        TaskPayload(syncTaskId = "t-old", dayDate = DAY, preferredPageIndex = 0, preferredRowIndex = 2, createdAt = 1_765_000_000_000L)
                    )
                ),
                SyncWireOp(
                    opId = "op-ink", type = DeviceSyncOpType.STROKE_ADD, entityType = DeviceSyncEntityType.STROKE,
                    entityId = "s-old", hlc = "1765000000000-0001-dev-old",
                    payload = json.encodeToJsonElement(
                        StrokePayload.serializer(),
                        StrokePayload(
                            id = "s-old", pageId = "senders-task-page", pageKind = "TASK", syncTaskId = "t-old",
                            pen = "BALLPEN", color = -16777216, size = 5f,
                            top = senderRow.rowTopPx + 50f, bottom = senderRow.rowTopPx + 90f,
                            left = senderRow.drawLeftPx + 40f, right = senderRow.drawLeftPx + 300f,
                            sb1Base64 = Base64.encodeToString(encodeStrokePoints(senderPoints), Base64.NO_WRAP),
                            taskRowFrame = senderRow, createdAt = 1_765_000_000_000L
                        )
                    )
                )
            ),
            nowMs = 1_765_000_000_000L
        )
        assertTrue(miniC.applier.applyBatch(batch) is ApplyOutcome.Applied)

        val kept = miniC.db.taskInkOriginDao().get("s-old")
        assertNotNull("the stroke is kept as an original", kept)
        assertEquals("measured from the start of the writing area", 40f, kept!!.left, 0.01f)
        assertEquals("and from the top of the row", 50f, kept.top, 0.01f)
        assertEquals("with the sender's row box", senderRow.rowHeightPx, kept.frameHeight, 0.01f)
        val shown = miniC.taskInk("t-old").single()
        val row = SimScreens.noteMiniC.rowFrame(2)
        assertEquals("shown at the start of the Mini C's writing area, at real size", row.drawLeftPx + 40f, shown.left, 0.05f)
        assertEquals(260f, shown.right - shown.left, 0.05f)
        assertTrue("inside the Mini C's row", shown.top >= row.rowTopPx && shown.bottom <= row.rowTopPx + row.rowHeightPx)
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

    // Audit BD-06 (Dec 2026): the task stayed on the tablet that edited it only, and lost its ink there
    @Test
    fun taskEditedOnOneTabletAndDeletedLaterOnTheOther_isKeptOnBoth_withItsHandwriting() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-kept", listOf(40f to 50f, 170f to 90f, 300f to 60f))
        syncAll(go103, miniC, go103)
        val written = go103.originalInk("t-kept")
        assertEquals("the handwriting reached the Mini C", written, miniC.originalInk("t-kept"))

        // The Mini C changes the task while it can't reach the cloud; the change is noted for sending
        miniC.wallClock.addAndGet(10_000L)
        miniC.db.taskDao().setPriority(miniC.db.taskDao().getBySyncTaskId("t-kept")!!.id, "A")
        miniC.scanner.scan()
        // Later the Go 10.3 clears the task, handwriting and all, and syncs first
        go103.wallClock.addAndGet(20_000L)
        go103.db.strokeDao().deleteAll(go103.taskInk("t-kept").map { it.id })
        go103.db.taskDao().clearTaskMetadata(go103.db.taskDao().getBySyncTaskId("t-kept")!!.id)
        syncAll(go103, miniC, go103, miniC, go103)

        for (dev in listOf(go103, miniC)) {
            val task = dev.db.taskDao().getBySyncTaskId("t-kept")
            assertNotNull("the task on the ${dev.name}", task)
            assertEquals("priority on the ${dev.name}", "A", task!!.priority)
            assertEquals("its handwriting on the ${dev.name}", written, dev.originalInk("t-kept"))
            assertEquals("strokes shown on the ${dev.name}", 1, dev.taskInk("t-kept").size)
            assertEquals("nothing left to send on the ${dev.name}", 0, dev.db.deviceSyncDao().countOutboxOps())
        }
        assertEquals("Priority and ink leave reminders alone", 0, go103.reminderReschedules.get())

        val kept = miniC.db.taskDao().getBySyncTaskId("t-kept")!!
        miniC.wallClock.addAndGet(60_000L)
        miniC.db.taskDao().update(kept.copy(dueDay = "2030-01-01", reminderMinuteOfDay = 540))
        syncAll(miniC, go103)
        assertEquals(1, go103.reminderReschedules.get())
        miniC.wallClock.addAndGet(60_000L)
        miniC.db.taskDao().update(miniC.db.taskDao().getById(kept.id)!!.copy(isCompleted = true))
        syncAll(miniC, go103)
        assertEquals("Completing the task removes its reminder", 2, go103.reminderReschedules.get())
    }

    // Review (Dec 2026): writing more on a task changes no task field, so the delete took the task
    // and the new handwriting with it
    @Test
    fun handwritingAddedToATaskTheOtherTabletDeletes_keepsTheTaskOnBoth() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        go103.writeTask(DAY, 0, "t-more", listOf(40f to 50f, 170f to 90f, 300f to 60f))
        syncAll(go103, miniC, go103)

        // The Mini C writes one more word on the task, offline
        miniC.wallClock.addAndGet(10_000L)
        miniC.addInk("t-more", listOf(20f to 20f, 60f to 30f))
        // Later the Go 10.3 clears the task and syncs first
        go103.wallClock.addAndGet(20_000L)
        go103.db.strokeDao().deleteAll(go103.taskInk("t-more").map { it.id })
        go103.db.taskDao().clearTaskMetadata(go103.db.taskDao().getBySyncTaskId("t-more")!!.id)
        syncAll(go103, miniC, go103, miniC, go103)

        for (dev in listOf(go103, miniC)) {
            assertNotNull("the task on the ${dev.name}", dev.db.taskDao().getBySyncTaskId("t-more"))
            assertEquals("strokes of the task on the ${dev.name}", 2, dev.originalInk("t-more").size)
        }
        assertEquals("the same handwriting on both", go103.originalInk("t-more"), miniC.originalInk("t-more"))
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
