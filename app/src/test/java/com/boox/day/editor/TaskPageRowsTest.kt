package com.boox.day.editor

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.AppRepository
import com.boox.day.editor.drawing.TasksRuledLinesSpec
import com.boox.day.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskPageRowsTest {
    @Test fun onlyTheLatestRowsReachTheDestinationBeforeItsFirstDraw() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Stop the asynchronous load so we can inspect the binding before it draws.
        val inactive = CoroutineScope(Job().also { it.cancel() } + Dispatchers.Default)
        val page = PageView(context, inactive, "rows-a", 160, 240, SnackState(), AppRepository(context))
        val lines = TasksRuledLinesSpec(10, 240f, 0f, 30f, 0, 1f)
        val a = PageView.TaskRows("rows-a", lines, setOf(2))
        val b = PageView.TaskRows("rows-b", lines.copy(rowCount = 12), emptySet())
        assertFalse(page.updateTaskRows(a))

        // The day changes while the old page still owns the pen. A second list arrives.
        assertFalse(page.updateTaskRows(b.copy(completed = setOf(1))))
        assertFalse(page.updateTaskRows(b))
        assertEquals(a.completed, page.completedRowIndices)
        assertEquals(a.lines, page.tasksRuledLines)

        page.changePage(b.pageId)
        assertEquals(b.completed, page.completedRowIndices)
        assertEquals(b.lines, page.tasksRuledLines)
        assertFalse(page.updateTaskRows(b.copy(completed = setOf(4))))
        assertEquals(setOf(4), page.completedRowIndices)
    }
}
