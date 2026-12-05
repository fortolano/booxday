package com.boox.day.tasks

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.editor.utils.Pen
import com.boox.day.editor.utils.getDominantRowIndex
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Palma 3 multi-page day acceptance & data-protection check:
 * - Distinct handwritten ink on rows 10 (slot 9, page 1) and 11 (slot 10, page 2)
 * - Typed task with an ink annotation + child subtask + Google Tasks sync identity (task_sync_link)
 * - Expand to Palma full-screen row geometry (different row height from split view)
 * - Edit in full screen (including a stroke drawn near the extreme edge of a taller full-screen row)
 * - Return to 10-row rest layout AND recover after simulated kill ([TaskPagination.restoreAtStartup])
 * - Verify exact task IDs, stroke IDs/positions, parent links, metadata, sync links, and 0 queued deletes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PalmaTaskPaginationTest {

    private lateinit var context: Application
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TaskPagination.init(context)
        db = AppDatabase.getDatabase(context)
    }

    @After
    fun tearDown() {
        runBlocking { TaskPagination.collapse() }
        AppDatabase.closeDatabase()
    }

    @Test
    fun palmaMultiPageExpandEditCollapseAndRestartPreservesAllInkMetadataAndSyncLinks() = runBlocking {
        // Palma 3 @ 300 dpi (density = 1.875 px/dp):
        // Simulate 3-button nav split view (58.7 dp/row -> ~110.06 px) vs full screen (~63.8 dp/row -> ~119.63 px)
        // so row height genuinely changes across expand/collapse!
        val topOffset = 1.88f
        val normalRowHeight = 110.0f
        val normalHeight = topOffset + 10 * normalRowHeight
        val fullScreenHeight = topOffset + 1316f // ~702 dp usable full-screen height
        val preferredRowHeightPx = 110.625f // 59 dp * 1.875

        val fsLayout = TaskPagination.fullScreenLayout(
            fullScreenHeight = fullScreenHeight,
            normalHeight = normalHeight,
            topOffset = topOffset,
            preferredRowHeightPx = preferredRowHeightPx
        )
        assertTrue("Palma full screen must fit >10 rows, got ${fsLayout.rows}", fsLayout.rows > 10)
        assertTrue(
            "Palma full screen row height should stay comfortable (>= 58 dp)",
            fsLayout.rowHeight >= 108f
        )

        // Seed a 2-page day (20 task slots)
        val page1 = Page(id = "palma-p1").also { db.pageDao().create(it) }.id
        val page2 = Page(id = "palma-p2").also { db.pageDao().create(it) }.id
        val tasksPage1 = (0 until 10).map { r ->
            Task(dayDate = DATE, taskPageIndex = 0, rowIndex = r, pageId = page1)
        }
        val tasksPage2 = (0 until 10).map { r ->
            Task(dayDate = DATE, taskPageIndex = 1, rowIndex = r, pageId = page2)
        }
        db.taskDao().insertAll(tasksPage1 + tasksPage2)

        // Row 3 (slot 2): typed task WITH handwritten ink annotation + priority A + due date
        val typedRow = tasksPage1[2].copy(
            typedText = "Send Palma design notes",
            priority = "A",
            dueDay = DATE
        )
        db.taskDao().update(typedRow)
        val typedInk = makeStroke(
            id = "stroke-typed-annot",
            pageId = page1,
            yTop = topOffset + 2 * normalRowHeight + 28f,
            yBottom = topOffset + 2 * normalRowHeight + 76f
        )
        db.strokeDao().create(typedInk)

        // Row 4 (slot 3): subtask of Row 3
        val subtaskRow = tasksPage1[3].copy(
            parentTaskId = typedRow.id,
            typedText = "Check touch target sizes"
        )
        db.taskDao().update(subtaskRow)

        // Row 10 (slot 9, bottom of page 1): distinct handwritten ink + sync identity
        val row10 = tasksPage1[9].copy(priority = "B", recognizedText = "Call dentist")
        db.taskDao().update(row10)
        val strokeRow10 = makeStroke(
            id = "stroke-row-10",
            pageId = page1,
            yTop = topOffset + 9 * normalRowHeight + 24f,
            yBottom = topOffset + 9 * normalRowHeight + 82f
        )
        db.strokeDao().create(strokeRow10)

        // Row 11 (slot 10, top of page 2): distinct handwritten ink + sync identity
        val row11 = tasksPage2[0].copy(priority = "C", recognizedText = "Buy oat milk")
        db.taskDao().update(row11)
        val strokeRow11 = makeStroke(
            id = "stroke-row-11",
            pageId = page2,
            yTop = topOffset + 0 * normalRowHeight + 20f,
            yBottom = topOffset + 0 * normalRowHeight + 78f
        )
        db.strokeDao().create(strokeRow11)

        // Attach real Google Tasks sync identities to rows 3, 10, and 11
        val linkIds = listOf(typedRow.id to "remote-3", row10.id to "remote-10", row11.id to "remote-11")
        for ((taskId, remoteId) in linkIds) {
            db.taskSyncDao().insertLink(
                TaskSyncLink(
                    taskId = taskId,
                    provider = "google",
                    accountEmail = "owner@example.com",
                    listId = "list-work",
                    remoteId = remoteId,
                    syncedTitle = "Title $remoteId",
                    syncedAt = 1_700_000_000_000L
                )
            )
        }

        val deletesBefore = db.taskSyncDao().countDeletesAfter(0)
        val preExpandStrokes = (db.strokeDao().getAllForPage(page1) + db.strokeDao().getAllForPage(page2))
            .associateBy { it.id }

        // 1. Expand to Palma full-screen layout
        assertTrue(
            TaskPagination.expand(
                date = DATE,
                rows = fsLayout.rows,
                normalHeight = normalHeight,
                topOffset = topOffset,
                targetRowHeight = fsLayout.rowHeight
            )
        )
        assertTrue(TaskPagination.isReflowed(DATE))
        assertEquals(fsLayout.rows, TaskPagination.rowsPerPage(DATE))
        assertEquals(fsLayout.rowHeight, TaskPagination.current!!.fullScreenRowHeight, 0.01f)

        // Verify rows 10 & 11 now sit together on full-screen page 0 (rows 9 and 10)
        val expandedTasks = db.taskDao().getTasksForPage(DATE, 0).sortedBy { it.rowIndex }
        assertEquals(typedRow.id, expandedTasks[2].id)
        assertEquals(subtaskRow.id, expandedTasks[3].id)
        assertEquals(typedRow.id, expandedTasks[3].parentTaskId)
        assertEquals(row10.id, expandedTasks[9].id)
        assertEquals(row11.id, expandedTasks[10].id)

        // Verify each stroke's dominant row in full-screen coordinates matches its task row
        val fsStrokes = db.strokeDao().getAllForPage(page1).associateBy { it.id }
        assertEquals(2, getDominantRowIndex(fsStrokes.getValue("stroke-typed-annot"), fsLayout.rowsHeight, fsLayout.rows, topOffset))
        assertEquals(9, getDominantRowIndex(fsStrokes.getValue("stroke-row-10"), fsLayout.rowsHeight, fsLayout.rows, topOffset))
        assertEquals(10, getDominantRowIndex(fsStrokes.getValue("stroke-row-11"), fsLayout.rowsHeight, fsLayout.rows, topOffset))
        // Zero scaling: stroke vertical span is unchanged
        assertEquals(
            preExpandStrokes.getValue("stroke-row-11").let { it.bottom - it.top },
            fsStrokes.getValue("stroke-row-11").let { it.bottom - it.top },
            0.02f
        )

        // 2. Edit in full screen: tick row 10 AND add a brand-new stroke near the extreme top margin of row 11
        db.taskDao().update(expandedTasks[9].copy(isCompleted = true))
        val fsRow11Top = topOffset + 10 * fsLayout.rowHeight
        val newEdgeStroke = makeStroke(
            id = "stroke-row-11-fs-edge",
            pageId = page1,
            yTop = fsRow11Top + 3f,
            yBottom = fsRow11Top + 9f
        )
        db.strokeDao().create(newEdgeStroke)

        // 3. Collapse back to 10-row rest storage
        assertTrue(TaskPagination.collapse())
        assertFalse(TaskPagination.isReflowed(DATE))
        assertNull(TaskPagination.current)

        val collapsedP1 = db.taskDao().getTasksForPage(DATE, 0).sortedBy { it.rowIndex }
        val collapsedP2 = db.taskDao().getTasksForPage(DATE, 1).sortedBy { it.rowIndex }
        assertEquals(10, collapsedP1.size)
        assertEquals(10, collapsedP2.size)

        // Exact task IDs, metadata, completion edit, and parent link preserved
        assertEquals(typedRow.id, collapsedP1[2].id)
        assertEquals("Send Palma design notes", collapsedP1[2].typedText)
        assertEquals("A", collapsedP1[2].priority)
        assertEquals(DATE, collapsedP1[2].dueDay)
        assertEquals(subtaskRow.id, collapsedP1[3].id)
        assertEquals(typedRow.id, collapsedP1[3].parentTaskId)
        assertEquals(row10.id, collapsedP1[9].id)
        assertTrue("Edit in full screen must persist after collapse", collapsedP1[9].isCompleted)
        assertEquals(row11.id, collapsedP2[0].id)
        assertEquals("C", collapsedP2[0].priority)

        // Exact round-trip Y coordinates (0.001 px tolerance) for all pre-existing strokes
        val postCollapseP1 = db.strokeDao().getAllForPage(page1).associateBy { it.id }
        val postCollapseP2 = db.strokeDao().getAllForPage(page2).associateBy { it.id }
        assertEquals(setOf("stroke-typed-annot", "stroke-row-10"), postCollapseP1.keys)
        assertEquals(setOf("stroke-row-11", "stroke-row-11-fs-edge"), postCollapseP2.keys)

        for ((id, before) in preExpandStrokes) {
            val after = postCollapseP1[id] ?: postCollapseP2.getValue(id)
            assertEquals("Page ID for $id", before.pageId, after.pageId)
            assertEquals("Top Y for $id", before.top, after.top, 0.01f)
            assertEquals("Bottom Y for $id", before.bottom, after.bottom, 0.01f)
            before.points.zip(after.points).forEach { (p, q) ->
                assertEquals("Point Y for $id", p.y, q.y, 0.001f)
            }
        }
        // Extreme edge stroke drawn in full screen stays strictly in row 11 (page 2, row 0)
        assertEquals(
            0,
            getDominantRowIndex(postCollapseP2.getValue("stroke-row-11-fs-edge"), normalHeight, 10, topOffset)
        )

        // Sync identities intact and zero remote deletes queued
        for ((taskId, remoteId) in linkIds) {
            val link = db.taskSyncDao().getLink(taskId)
            assertNotNull("Sync link missing for $taskId", link)
            assertEquals(remoteId, link!!.remoteId)
        }
        assertEquals("Reflow must never queue remote deletions", deletesBefore, db.taskSyncDao().countDeletesAfter(0))

        // 4. Re-expand and simulate app kill -> startup recovery via restoreAtStartup()
        assertTrue(
            TaskPagination.expand(
                date = DATE,
                rows = fsLayout.rows,
                normalHeight = normalHeight,
                topOffset = topOffset,
                targetRowHeight = fsLayout.rowHeight
            )
        )
        TaskPagination.restoreAtStartup()

        assertNull(TaskPagination.current)
        assertFalse(TaskPagination.isReflowed(DATE))
        val recoveredP1 = db.taskDao().getTasksForPage(DATE, 0).sortedBy { it.rowIndex }
        val recoveredP2 = db.taskDao().getTasksForPage(DATE, 1).sortedBy { it.rowIndex }
        assertEquals(row10.id, recoveredP1[9].id)
        assertEquals(row11.id, recoveredP2[0].id)
        assertEquals(setOf("stroke-row-11", "stroke-row-11-fs-edge"), db.strokeDao().getAllForPage(page2).map { it.id }.toSet())
        for ((taskId, remoteId) in linkIds) {
            assertEquals(remoteId, db.taskSyncDao().getLink(taskId)?.remoteId)
        }
    }

    private fun makeStroke(id: String, pageId: String, yTop: Float, yBottom: Float): Stroke = Stroke(
        id = id,
        size = 3f,
        pen = Pen.BALLPEN,
        pageId = pageId,
        top = yTop,
        bottom = yBottom,
        left = 180f,
        right = 460f,
        points = listOf(
            StrokePoint(180f, yTop),
            StrokePoint(320f, (yTop + yBottom) / 2f),
            StrokePoint(460f, yBottom)
        )
    )

    companion object {
        private const val DATE = "2026-10-15"
    }
}
