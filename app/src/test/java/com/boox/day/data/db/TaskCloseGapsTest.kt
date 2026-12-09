package com.boox.day.data.db

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.getDbDir
import com.boox.day.editor.utils.Pen
import com.boox.day.editor.utils.calculateRowBounds
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Close gaps (Dec 2026): a page's or a day's tasks move up into the empty rows between them, in the
 * order they are in, each with everything it has. TaskRepository uses the app's database singleton
 * and a process-wide page cache, so each test starts from an empty file and cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskCloseGapsTest {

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
    fun tasksMoveUpInTheirOrderWithTheirInk() {
        val (page, _) = repo.getOrCreateTasksForPage(DAY, 0)
        repo.setTypedText(page[1].id, "Call mom")
        repo.setTypedText(page[7].id, "Tax return")
        repo.setPriority(page[7].id, "A")
        repo.setDueDay(page[7].id, "2026-11-10", CANVAS_HEIGHT)
        // Handwritten only, on row 4: two strokes that reach 6 px over both of the row's lines
        val strokes = StrokeRepository(context)
        val rowHeight = CANVAS_HEIGHT / 10
        strokes.create(listOf(100f, 200f).map { x ->
            Stroke(size = 6f, pen = Pen.BALLPEN, top = 4 * rowHeight - 6f, bottom = 5 * rowHeight + 6f, left = x, right = x + 40f,
                points = listOf(StrokePoint(x, 4 * rowHeight - 6f), StrokePoint(x + 40f, 5 * rowHeight + 6f)), pageId = page[4].pageId)
        })

        val result = repo.closeTaskGaps(DAY, 0, CANVAS_HEIGHT)

        assertEquals(result.toString(), 3, result.getOrNull())
        val rows = tasks.getTasksForDay(DAY).sortedBy { it.rowIndex }
        assertEquals(listOf("Call mom", null, "Tax return"), rows.take(3).map { it.typedText })
        assertTrue("rows 3 to 9 are empty", rows.drop(3).all { it.typedText == null && it.priority.isEmpty() && it.dueDay == null })
        assertEquals("A", rows[2].priority)
        assertEquals("2026-11-10", rows[2].dueDay)
        val ink = strokes.getAllForPage(page[0].pageId)
        assertEquals(2, ink.size)
        val up = calculateRowBounds(4, CANVAS_HEIGHT).topY - calculateRowBounds(1, CANVAS_HEIGHT).topY
        assertTrue("the ink went up three rows: $ink", ink.all { abs(it.top - (4 * rowHeight - 6f - up)) < 0.01f })
    }

    @Test
    fun aParentKeepsItsSubtasksUnderIt() {
        val (page, _) = repo.getOrCreateTasksForPage(DAY, 0)
        repo.setTypedText(page[2].id, "Buy milk")
        repo.setTypedText(page[5].id, "Plan trip")
        repo.setTypedText(page[6].id, "Book hotel")
        repo.setParentTask(page[6].id, page[5].id)

        val result = repo.closeTaskGaps(DAY, 0, CANVAS_HEIGHT)

        assertTrue(result.toString(), result.isSuccess)
        val rows = tasks.getTasksForDay(DAY).sortedBy { it.rowIndex }
        assertEquals(listOf("Buy milk", "Plan trip", "Book hotel"), rows.take(3).map { it.typedText })
        assertEquals(rows[1].id, rows[2].parentTaskId)
        assertEquals(null, rows[1].parentTaskId)
    }

    @Test
    fun theWholeDayMovesOntoItsFirstPagesAndEmptyLastPagesGo() {
        val (page0, _) = repo.getOrCreateTasksForPage(DAY, 0)
        val (page1, _) = repo.getOrCreateTasksForPage(DAY, 1)
        repo.setTypedText(page0[8].id, "First")
        repo.setTypedText(page1[2].id, "Second")
        repo.setTypedText(page1[5].id, "Third")

        val result = repo.closeTaskGaps(DAY, null, CANVAS_HEIGHT)

        assertEquals(result.toString(), 3, result.getOrNull())
        val rows = tasks.getTasksForDay(DAY).sortedWith(compareBy({ it.taskPageIndex }, { it.rowIndex }))
        assertEquals(listOf("First", "Second", "Third"), rows.take(3).map { it.typedText })
        assertEquals("the second page had nothing left on it", 10, rows.size)
        assertEquals(0, repo.getMaxTaskPageIndex(DAY))
    }

    @Test
    fun onePageLeavesTheOtherPagesAlone() {
        repo.getOrCreateTasksForPage(DAY, 0)
        val (page1, _) = repo.getOrCreateTasksForPage(DAY, 1)
        repo.setTypedText(page1[3].id, "Stays on its page")

        val result = repo.closeTaskGaps(DAY, 1, CANVAS_HEIGHT)

        assertEquals(result.toString(), 1, result.getOrNull())
        val moved = tasks.getTasksForDay(DAY).single { it.typedText != null }
        assertEquals(1, moved.taskPageIndex)
        assertEquals(0, moved.rowIndex)
    }

    @Test
    fun tasksAlreadyTogetherStayAsTheyAre() {
        val (page, _) = repo.getOrCreateTasksForPage(DAY, 0)
        repo.setTypedText(page[0].id, "One")
        repo.setTypedText(page[1].id, "Two")

        val result = repo.closeTaskGaps(DAY, null, CANVAS_HEIGHT)

        assertEquals(result.toString(), 0, result.getOrNull())
        assertEquals("One", tasks.getById(page[0].id)?.typedText)
        assertEquals("Two", tasks.getById(page[1].id)?.typedText)
    }

    private fun deleteDatabaseFiles() {
        val file = File(getDbDir(context), APP_DATABASE_FILE_NAME)
        listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }

    private companion object {
        const val DAY = "2026-11-02"
        const val CANVAS_HEIGHT = 1386f
    }
}
