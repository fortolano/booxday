package com.boox.day.data.db

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.getDbDir
import com.boox.day.data.PageDataManager
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.editor.utils.MoveTaskError
import com.boox.day.editor.utils.Pen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Moving tasks never loses one (Oct 2026, task sync Groundwork 1.5). TaskRepository uses the app's
 * database singleton and a process-wide page cache, so each test starts from an empty file and cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskMoveSafetyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var repo: TaskRepository
    private lateinit var tasks: TaskDao

    @Before
    fun setUp() {
        deleteDatabaseFiles()
        repo = TaskRepository(context)
        repo.invalidateTaskCache()
        tasks = AppDatabase.getDatabase(context).taskDao()
    }

    @After
    fun tearDown() {
        repo.invalidateTaskCache()
        AppDatabase.closeDatabase()
        deleteDatabaseFiles()
    }

    @Test
    fun moveAllNeverClearsATaskItCouldNotPlace() {
        // A target day whose page has only rows 0-4 (ensureTenTasks exists because pages like this happen)
        val pages = AppDatabase.getDatabase(context).pageDao()
        val targetPage = Page()
        pages.create(targetPage)
        tasks.insertAll((0 until 5).map { row ->
            Task(dayDate = TARGET, taskPageIndex = 0, rowIndex = row, pageId = targetPage.id, typedText = "Target $row")
        })
        val (source, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        repo.setTypedText(source[0].id, "Call mom")
        repo.invalidateTaskCache()
        // Changing month pre-warms page 0 of each day with tasks
        repo.preWarmCacheForMonth("2026-11", repo.getDatesWithTasksForMonth("2026-11"))

        val result = repo.moveAllTasksFromPage(SOURCE, 0, TARGET, CANVAS_HEIGHT)

        assertTrue(result.toString(), result.isSuccess)
        val everywhere = tasks.getTasksForDay(SOURCE) + tasks.getTasksForDay(TARGET)
        assertTrue("'Call mom' must still exist somewhere: ${everywhere.mapNotNull { it.typedText }}",
            everywhere.any { it.typedText == "Call mom" })
        // The short page is no longer pre-warmed as it is, so it was filled and the task landed there
        assertEquals(1, result.getOrNull())
        assertEquals(5, tasks.getTasksForDay(TARGET).single { it.typedText == "Call mom" }.rowIndex)
    }

    @Test
    fun moveToAnotherDayMovesTheTaskAndFreesItsRow() {
        val (source, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        repo.setTypedText(source[2].id, "Send mockups")
        repo.setDueDay(source[2].id, SOURCE, CANVAS_HEIGHT)
        repo.setTypedText(source[3].id, "Tax return")
        repo.setDueDay(source[3].id, "2026-11-10", CANVAS_HEIGHT)

        val result = repo.moveTaskWithStrokes(tasks.getById(source[2].id)!!, TARGET, 0, CANVAS_HEIGHT, context)
        val other = repo.moveTaskWithStrokes(tasks.getById(source[3].id)!!, TARGET, 0, CANVAS_HEIGHT, context)

        assertTrue(result.success)
        val moved = tasks.getById(assertNotNull(result.movedTaskId).let { result.movedTaskId!! })
        assertEquals("Send mockups", moved?.typedText)
        assertEquals(TARGET, moved?.dayDate)
        assertEquals("due on its own day: the due date moves too (owner, 31 Oct 2026)", TARGET, moved?.dueDay)
        assertEquals("a due date of its own stays", "2026-11-10", tasks.getById(other.movedTaskId!!)?.dueDay)
        assertEquals(null, tasks.getById(source[2].id)?.typedText)
    }

    @Test
    fun aParentAndItsSubtaskMoveTogether() {
        val (source, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        repo.setTypedText(source[0].id, "Plan trip")
        repo.setTypedText(source[1].id, "Book hotel")
        repo.setParentTask(source[1].id, source[0].id)

        val result = repo.moveTaskWithStrokes(tasks.getById(source[0].id)!!, TARGET, 0, CANVAS_HEIGHT, context)

        assertTrue(result.success)
        val target = tasks.getTasksForDay(TARGET)
        val parent = target.single { it.typedText == "Plan trip" }
        val child = target.single { it.typedText == "Book hotel" }
        assertEquals(parent.id, child.parentTaskId)
        assertEquals(parent.rowIndex + 1, child.rowIndex)
        assertTrue(tasks.getTasksForDay(SOURCE).none { it.typedText != null })
    }

    /**
     * Owner decision 75 (Nov 2026): Undo of a same-day Move puts the whole task back. It used to undo
     * only the ink, on the page on screen, so the words stayed on the new row and the ink on both.
     */
    @Test
    fun undoOfASameDayMovePutsTheWholeTaskBack() {
        repo.getOrCreateTasksForPage(SOURCE, 0)
        val (page1, _) = repo.getOrCreateTasksForPage(SOURCE, 1)
        val task = page1[3]
        repo.setTypedText(task.id, "Pay rent")
        repo.setPriority(task.id, "A")
        repo.setDueDay(task.id, "2026-11-10", CANVAS_HEIGHT)
        val strokes = StrokeRepository(context)
        strokes.create(Stroke(size = 6f, pen = Pen.BALLPEN, top = 470f, bottom = 490f, left = 100f, right = 300f,
            points = (0..10).map { StrokePoint(100f + it * 20f, 480f) }, pageId = task.pageId))

        val result = repo.moveTaskWithStrokes(tasks.getById(task.id)!!, SOURCE, 0, CANVAS_HEIGHT, context)
        val undo = result.undoOperations?.single() as com.boox.day.editor.state.Operation.MoveTasks
        val movedTo = tasks.getById(result.movedTaskId!!)!!
        assertEquals(0, movedTo.taskPageIndex)

        assertTrue(repo.moveTaskRows(undo.move))

        val back = tasks.getById(task.id)!!
        assertEquals("Pay rent", back.typedText)
        assertEquals("A", back.priority)
        assertEquals("2026-11-10", back.dueDay)
        assertEquals(null, tasks.getById(movedTo.id)?.typedText)
        assertEquals("the ink is on the old row only", 1, strokes.getAllForPage(task.pageId).size)
        assertTrue(strokes.getAllForPage(movedTo.pageId).isEmpty())

        // Redo refuses a row that was used since, and changes nothing
        repo.setTypedText(movedTo.id, "Buy milk")
        assertEquals(false, repo.moveTaskRows(undo.move.reversed()))
        assertEquals("Pay rent", tasks.getById(task.id)?.typedText)
        assertEquals("Buy milk", tasks.getById(movedTo.id)?.typedText)
    }

    /**
     * Move all to today (start-the-day review) runs one move per task side by side. A move that began
     * before the last one's caches were refreshed took the same row, and the tasks lay on each other.
     */
    @Test
    fun movesRunSideBySideNeverShareARow() {
        val (source, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        val names = (0 until 8).map { "Task $it" }
        names.forEachIndexed { row, name -> repo.setTypedText(source[row].id, name) }
        repo.getOrCreateTasksForPage(TARGET, 0)  // today's page is on screen, so it is cached
        val toMove = names.indices.map { tasks.getById(source[it].id)!! }

        val start = java.util.concurrent.CountDownLatch(1)
        val threads = toMove.map { task ->
            Thread {
                start.await()
                repo.moveTaskWithStrokes(task, TARGET, 0, CANVAS_HEIGHT, context)
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join() }

        assertEquals(names, tasks.getTasksForDay(TARGET).mapNotNull { it.typedText }.sorted())
    }

    /** A day with two pages moved to a day: the second page's tasks went onto the first page's. */
    @Test
    fun aDayWithTwoPagesMovesWithoutSharingARow() {
        val (page0, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        val (page1, _) = repo.getOrCreateTasksForPage(SOURCE, 1)
        (0 until 3).forEach { repo.setTypedText(page0[it].id, "First $it") }
        (0 until 3).forEach { repo.setTypedText(page1[it].id, "Second $it") }
        repo.invalidateTaskCache()

        val result = repo.moveAllTasksForDate(SOURCE, TARGET, CANVAS_HEIGHT)

        assertEquals(6, result.getOrNull())
        assertEquals(
            (0 until 3).map { "First $it" } + (0 until 3).map { "Second $it" },
            tasks.getTasksForDay(TARGET).mapNotNull { it.typedText }.sorted()
        )
    }

    @Test
    fun clearTaskSlotAtomicallyClearsStrokesMetadataAndOrphansChildren() {
        val (rows, _) = repo.getOrCreateTasksForPage(SOURCE, 0)
        val pageId = rows[0].pageId
        val parent = rows[0]
        val child = rows[1]
        repo.setTypedText(parent.id, "Parent task")
        repo.setTypedText(child.id, "Child task")
        tasks.setParentTask(child.id, parent.id)
        val stroke = Stroke(
            size = 4f,
            pen = Pen.BALLPEN,
            top = 20f,
            bottom = 40f,
            left = 20f,
            right = 200f,
            points = listOf(StrokePoint(20f, 30f), StrokePoint(200f, 30f)),
            pageId = pageId,
        )
        AppDatabase.getDatabase(context).strokeDao().create(stroke)

        repo.clearTaskSlot(tasks.getById(parent.id)!!, CANVAS_HEIGHT)

        assertEquals(null, tasks.getById(parent.id)?.typedText)
        assertEquals(null, tasks.getById(child.id)?.parentTaskId)
        assertTrue(AppDatabase.getDatabase(context).strokeDao().getAllForPage(pageId).isEmpty())
    }

    @Test
    fun aDayOpenedByTwoLoadersAtOnceGetsItsRowsOnce() {
        // What two loaders do on a new day: both saw no rows, so both create page 0.
        // The second insert of the same rows closed the app (Note Mini C, 11 Dec 2026).
        val first = repo.createTaskPage(SOURCE, 0)
        val second = repo.createTaskPage(SOURCE, 0)

        assertEquals(first.map { it.id }, second.map { it.id })
        assertEquals(1, (first + second).map { it.pageId }.toSet().size)
        assertEquals(first.size, tasks.getTasksForPage(SOURCE, 0).size)
    }

    @Test
    fun todayUsesTheNewOpenPageAfterStartupOrDeletion() {
        val days = DayPageRepository(context)
        val first = days.getOrCreatePageForDate(SOURCE)
        GlobalAppSettings.setStartupMemo(SOURCE, first)
        assertEquals(first, GlobalAppSettings.takeStartupMemo(SOURCE))
        val second = DayPageRepository(context).createNewPageForDate(SOURCE)
        assertEquals(second, days.getOrCreatePageForDate(SOURCE))
        assertEquals(null, GlobalAppSettings.takeStartupMemo(SOURCE))
        assertEquals(second, days.getPageInfoForDate(SOURCE)?.openPageId)
        GlobalAppSettings.setStartupMemo(SOURCE, first)
        days.removePage(SOURCE, first)
        assertEquals(null, GlobalAppSettings.takeStartupMemo(SOURCE))
        assertEquals(second, days.getPageInfoForDate(SOURCE)?.openPageId)
    }

    @Test
    fun aMoveCannotCopyAnInkInsertThatIsStillWaiting() {
        val row = repo.getOrCreateTasksForPage(SOURCE, 0).first.first()
        val ink = testInk(row)
        val dao = AppDatabase.getDatabase(context).strokeDao()
        // Same boundary as PageView.addStrokes: visible in memory before writer commit.
        PageDataManager.appendStrokes(row.pageId, listOf(ink))
        try {
            val waiting = repo.moveTaskWithStrokes(row, TARGET, 0, CANVAS_HEIGHT, context)
            assertEquals(MoveTaskError.INK_NOT_READY, waiting.errorReason)
            assertTrue(tasks.getTasksForDay(TARGET).isEmpty())
            dao.create(ink)
            val moved = repo.moveTaskWithStrokes(row, TARGET, 0, CANVAS_HEIGHT, context)
            assertTrue(moved.success)
            assertEquals(1, dao.getAllForPage(tasks.getTasksForDay(TARGET).first().pageId).size)
            assertTrue(dao.getAllForPage(row.pageId).isEmpty())
        } finally {
            PageDataManager.clearPageData(row.pageId)
        }
    }

    @Test
    fun movingATaskWaitsForSameIdInkToReachStorage() = kotlinx.coroutines.runBlocking {
        val row = repo.getOrCreateTasksForPage(SOURCE, 0).first.first()
        val ink = testInk(row)
        val dao = AppDatabase.getDatabase(context).strokeDao()
        dao.create(ink)
        PageDataManager.setStrokes(row.pageId, listOf(ink))
        val moved = ink.copy(left = 40f, points = listOf(StrokePoint(40f, 30f), StrokePoint(200f, 30f)))
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        com.boox.day.data.PagePersistenceWriter.submit("hold same-id move") { hold.await() }
        try {
            val save = com.boox.day.data.UnsavedStrokes.replaceVisible(context, row.pageId, listOf(ink.id), listOf(moved))
            try {
                assertEquals(MoveTaskError.INK_NOT_READY,
                    repo.moveTaskWithStrokes(row, TARGET, 0, CANVAS_HEIGHT, context).errorReason)
                assertTrue(tasks.getTasksForDay(TARGET).isEmpty())
            } finally {
                hold.complete(Unit)
                save.join()
            }
            assertEquals(40f, dao.getAllForPage(row.pageId).single().left, 0.001f)
            assertTrue(repo.moveTaskWithStrokes(row, TARGET, 0, CANVAS_HEIGHT, context).success)
            assertTrue(dao.getAllForPage(row.pageId).isEmpty())
            assertEquals(1, dao.getAllForPage(tasks.getTasksForDay(TARGET).first().pageId).size)
        } finally {
            hold.complete(Unit)
            PageDataManager.clearPageData(row.pageId)
        }
    }

    @Test
    fun aLateReplacementRollsBackTheEntireSyncMove() = kotlinx.coroutines.runBlocking {
        val row = repo.getOrCreateTasksForPage(SOURCE, 0).first.first()
        val ink = testInk(row)
        val dao = AppDatabase.getDatabase(context).strokeDao()
        dao.create(ink)
        PageDataManager.setStrokes(row.pageId, listOf(ink))
        val moved = ink.copy(left = 50f, points = listOf(StrokePoint(50f, 30f), StrokePoint(200f, 30f)))
        try {
            val failure = runCatching {
                repo.inSyncTransaction {
                    check(repo.moveTaskWithStrokes(row, TARGET, 0, CANVAS_HEIGHT, context).success)
                    com.boox.day.data.UnsavedStrokes.replaceVisible(context, row.pageId, listOf(ink.id), listOf(moved))
                }
            }.exceptionOrNull()
            com.boox.day.data.PagePersistenceWriter.submit("wait for replacement") {}.join()
            assertTrue(failure is TaskRepository.InkChanged)
            assertTrue(tasks.getTasksForDay(TARGET).isEmpty())
            assertEquals(50f, dao.getAllForPage(row.pageId).single().left, 0.001f)
            assertEquals(50f, PageDataManager.getStrokes(row.pageId).single().left, 0.001f)
        } finally {
            PageDataManager.clearPageData(row.pageId)
        }
    }

    @Test
    fun coldInkIsOccupiedAndASaveCannotEraseLaterWriting() {
        val row = repo.getOrCreateTasksForPage(SOURCE, 0).first.first()
        val dao = AppDatabase.getDatabase(context).strokeDao()
        val before = repo.readForEdit(row, CANVAS_HEIGHT)!!
        val ink = testInk(row)
        dao.create(ink)
        val current = repo.readForEdit(row, CANVAS_HEIGHT)!!
        assertTrue(current.occupied)
        assertEquals(false, repo.saveTypedEdit(before, "Unrelated", CANVAS_HEIGHT))
        assertEquals(setOf(ink.id), tasks.strokeIdsForPage(row.pageId).toSet())
        assertEquals(null, tasks.getById(row.id)?.typedText)
        assertTrue(repo.saveTypedEdit(current, "Transcribed", CANVAS_HEIGHT))
        assertTrue(tasks.strokeIdsForPage(row.pageId).isEmpty())
        assertEquals("Transcribed", tasks.getById(row.id)?.typedText)
    }

    @Test
    fun breakdownRefusesAReplacedParentOrATakenSubtaskSlot() {
        val rows = repo.getOrCreateTasksForPage(SOURCE, 0).first
        val parent = rows.first()
        val dao = AppDatabase.getDatabase(context).strokeDao()
        val ink = testInk(parent)
        dao.create(ink)
        val original = repo.readForEdit(parent, CANVAS_HEIGHT)!!
        val slots = rows.slice(2..3)
        fun apply() = repo.applyBreakdown(SOURCE, original, slots, "Plan trip",
            listOf("Book hotel"), false, emptyList(), CANVAS_HEIGHT)
        repo.setTypedText(slots.last().id, "Added meanwhile")
        assertEquals(false, apply())
        assertEquals("Added meanwhile", tasks.getById(slots.last().id)?.typedText)
        repo.setTypedText(slots.last().id, null)
        tasks.setSyncTaskId(parent.id, "a-different-task")
        assertEquals(false, apply())
        assertEquals(listOf(ink.id), tasks.strokeIdsForPage(parent.pageId))
        assertEquals(null, tasks.getById(slots.first().id)?.typedText)
    }

    @Test
    fun breakdownPublishesInkRemovalOnlyAfterTheLastWriteCommits() {
        val rows = repo.getOrCreateTasksForPage(SOURCE, 0).first
        val parent = rows.first()
        val db = AppDatabase.getDatabase(context)
        tasks.setReminderMinuteOfDay(parent.id, 615)
        tasks.setDueDay(parent.id, TARGET)
        val ink = testInk(parent)
        db.strokeDao().create(ink)
        PageDataManager.setStrokes(parent.pageId, listOf(ink))
        try {
            val original = repo.readForEdit(parent, CANVAS_HEIGHT)!!
            val slots = rows.slice(2..3)
            fun apply() = repo.applyBreakdown(SOURCE, original, slots, "Plan trip",
                listOf("Book hotel"), false, emptyList(), CANVAS_HEIGHT)
            val sql = db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER fail_last BEFORE UPDATE OF parentTaskId ON task " +
                "WHEN NEW.parentTaskId IS NOT NULL BEGIN SELECT RAISE(ABORT, 'test failure'); END")
            try {
                assertTrue(runCatching { apply() }.isFailure)
            } finally {
                sql.execSQL("DROP TRIGGER fail_last")
            }
            assertEquals(listOf(ink.id), tasks.strokeIdsForPage(parent.pageId))
            assertEquals(listOf(ink.id), PageDataManager.getStrokes(parent.pageId).map { it.id })
            assertEquals(615, tasks.getById(parent.id)?.reminderMinuteOfDay)
            assertEquals(null, tasks.getById(slots.first().id)?.typedText)
            assertTrue(apply())
            assertTrue(tasks.strokeIdsForPage(parent.pageId).isEmpty())
            assertTrue(PageDataManager.getStrokes(parent.pageId).isEmpty())
            assertEquals(615, tasks.getById(slots.first().id)?.reminderMinuteOfDay)
            assertEquals(slots.first().id, tasks.getById(slots.last().id)?.parentTaskId)
        } finally {
            PageDataManager.clearPageData(parent.pageId)
        }
    }

    @Test
    fun taskMarksUseExactDaysAndExcludeTheNextMonth() {
        for (day in listOf("2024-02-29", "2024-03-01", "2026-12-31", "2027-01-01")) {
            val row = repo.getOrCreateTasksForPage(day, 0).first.first()
            repo.setTypedText(row.id, "Appointment")
            assertTrue(repo.dateHasTaskContent(day, CANVAS_HEIGHT))
        }
        assertEquals(listOf("2024-02-29"), repo.getDatesWithTasksForMonth("2024-02"))
        assertEquals(listOf("2026-12-31"), repo.getDatesWithTasksForMonth("2026-12", CANVAS_HEIGHT))
        assertEquals(false, repo.dateHasTaskContent("2026-12-30", CANVAS_HEIGHT))
    }

    @Test
    fun monthWarmupKeepsPageCountsAndDoesNotLoadTaskRowsForOverflowDays() {
        val overflow = "2026-12-01"
        val first = repo.getOrCreateTasksForPage(SOURCE, 0).first
        repo.getOrCreateTasksForPage(SOURCE, 1)
        repo.getOrCreateTasksForPage(overflow, 0)
        repo.invalidateTaskCache()

        repo.preWarmCacheForMonth("2026-11", setOf(SOURCE, overflow))
        val cached = requireNotNull(repo.getCachedTasksForPage(SOURCE, 0))
        assertEquals(first.map { it.id }, cached.first.map { it.id })
        assertEquals(TaskPageInfo(SOURCE, 0, 2), cached.second)
        assertEquals(null, repo.getCachedTasksForPage(overflow, 0))
    }

    @Test
    fun editingMustNotEraseChangedInkWithReusedId() {
        val db = AppDatabase.getDatabase(context)
        val row = repo.getOrCreateTasksForPage(SOURCE, 0).first.first()
        val original = testInk(row)
        db.strokeDao().create(original)
        val preview = repo.readForEdit(row, CANVAS_HEIGHT)!!
        assertTrue(original.id in preview.ink)
        // A moved stroke can keep its id. Shift it to the right within the same task.
        val revised = original.copy(left = 150f, right = 330f,
            points = listOf(StrokePoint(150f,30f), StrokePoint(330f,30f)),
            updatedAt = java.util.Date(original.updatedAt.time + 2000))
        db.strokeDao().create(revised)
        val stored = db.strokeDao().getAllForPage(row.pageId).single()
        assertEquals(original.id, stored.id)
        assertEquals(150f, stored.points.first().x, 0.01f)
        // Storage changed before the deferred screen refresh.
        PageDataManager.setStrokes(row.pageId, listOf(original))
        try {
            assertEquals(false, repo.saveTypedEdit(preview, "Earlier transcription", CANVAS_HEIGHT))
        } finally {
            PageDataManager.clearPageData(row.pageId)
        }
        // The same stale preview must also fail when reading the updated page directly.
        assertEquals(false, repo.saveTypedEdit(preview, "Earlier transcription", CANVAS_HEIGHT))
        assertEquals(null, tasks.getById(row.id)?.typedText)
        assertEquals(stored, db.strokeDao().getAllForPage(row.pageId).single())
    }

    @Test
    fun sortRejectsNewOccupantsWithoutChangingAnyRow() {
        val rows = repo.getOrCreateTasksForPage(SOURCE, 0).first
        val dao = AppDatabase.getDatabase(context).strokeDao()
        repo.setTypedText(rows[2].id, "Planned A")
        repo.setTypedText(rows[3].id, "Planned B")
        val plan = listOf(2, 3).mapIndexed { i, from ->
            val edit = repo.readForEdit(tasks.getById(rows[from].id)!!, CANVAS_HEIGHT)!!
            TaskRepository.TaskReorderItem(edit, 0, i, rows[i].id)
        }
        val ink = testInk(rows.first())
        dao.create(ink)
        tasks.setTypedText(rows[1].id, "New arrival")
        val before = tasks.getTasksForDay(SOURCE)
        assertEquals(false, repo.reorderTasksWithStrokes(SOURCE, plan, CANVAS_HEIGHT))
        assertEquals(before, tasks.getTasksForDay(SOURCE))
        assertEquals(ink.id, dao.getAllForPage(ink.pageId).single().id)

        dao.deleteAll(listOf(ink.id))
        assertEquals(false, repo.reorderTasksWithStrokes(SOURCE, plan, CANVAS_HEIGHT))
        assertEquals(before, tasks.getTasksForDay(SOURCE))
        tasks.setTypedText(rows[1].id, null)
        tasks.setTypedText(rows[3].id, "Changed source")
        assertEquals(false, repo.reorderTasksWithStrokes(SOURCE, plan, CANVAS_HEIGHT))
        assertEquals("Changed source", tasks.getById(rows[3].id)?.typedText)
    }

    private fun testInk(row: Task) = Stroke(
        size = 4f, pen = Pen.BALLPEN, top = 20f, bottom = 40f, left = 20f, right = 200f,
        points = listOf(StrokePoint(20f, 30f), StrokePoint(200f, 30f)), pageId = row.pageId
    )

    private fun deleteDatabaseFiles() {
        val file = File(getDbDir(context), APP_DATABASE_FILE_NAME)
        listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }

    private companion object {
        const val SOURCE = "2026-11-02"
        const val TARGET = "2026-11-03"
        const val CANVAS_HEIGHT = 1386f
    }
}
