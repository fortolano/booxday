package com.boox.day.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Stroke
import com.boox.day.editor.PageView
import com.boox.day.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.utils.Pen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit BD-04 (Dec 2026): a stroke whose save failed was only logged. It stayed on screen, looked
 * saved and was gone after a restart. Now it is kept and saved later, unless the user removed it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UnsavedStrokesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val realSave = UnsavedStrokes.save
    private val realTell = UnsavedStrokes.tell

    @Before
    fun setUp() = UnsavedStrokes.resetForTest()

    @After
    fun tearDown() {
        UnsavedStrokes.resetForTest()
        UnsavedStrokes.save = realSave
        UnsavedStrokes.tell = realTell
    }

    @Test
    fun aStrokeThatFailedToSaveIsSavedLater_unlessItWasRemoved() {
        val saved = mutableListOf<String>()
        val told = mutableListOf<Boolean>()
        var storageFull = true
        UnsavedStrokes.save = { _, _, _, strokes ->
            if (storageFull) throw java.io.IOException("No space left on device")
            saved += strokes.map { it.id }
            true
        }
        UnsavedStrokes.tell = { told += it }

        UnsavedStrokes.write(context, "page-1", emptyList(), listOf(stroke("a", "page-1"), stroke("b", "page-1")))
        UnsavedStrokes.write(context, "page-2", emptyList(), listOf(stroke("c", "page-2")))
        assertEquals("the user is told once", listOf(false), told)

        UnsavedStrokes.retryOnce(context)
        assertEquals("still kept while saving fails", 3, UnsavedStrokes.pendingCount())

        // The user erases one of them: it must not come back with a later save
        UnsavedStrokes.write(context, "page-1", listOf("b"), emptyList())
        storageFull = false
        UnsavedStrokes.retryOnce(context)

        assertEquals(listOf("a", "c"), saved.sorted())
        assertEquals(0, UnsavedStrokes.pendingCount())
    }

    @Test
    fun failedInsertThenMoveAndEraseCommitOnlyTheFinalInk() = runBlocking {
        val db = AppDatabase.getDatabase(context)
        val repo = AppRepository(context)
        val id = repo.dayPageRepository.getOrCreatePageForDate("2033-02-12")
        // The writer must work independently of preview jobs and of the editor's lifetime.
        val inactive = CoroutineScope(Job().also { it.cancel() } + Dispatchers.Default)
        val page = PageView(context, inactive, id, 160, 240, SnackState(), repo)
        val notices = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        UnsavedStrokes.tell = { notices.add(it) }
        val sql = db.openHelper.writableDatabase
        val original = stroke("line", id)
        val moved = original.copy(left = 20f, right = 24f,
            points = listOf(StrokePoint(21f, 2f), StrokePoint(23f, 4f)))
        suspend fun drain() = PagePersistenceWriter.submit("test barrier") {}.join()
        fun failInserts() = sql.execSQL(
            "CREATE TRIGGER reject_ink BEFORE INSERT ON Stroke BEGIN SELECT RAISE(ABORT,'full'); END"
        )
        suspend fun recover() {
            sql.execSQL("DROP TRIGGER reject_ink")
            PagePersistenceWriter.submit("test retry") { UnsavedStrokes.retryOnce(context) }.join()
        }

        try {
            failInserts()
            page.addStrokes(listOf(original))
            drain()
            page.replaceStrokes(listOf(original.id), listOf(moved))
            drain()
            assertEquals(1, UnsavedStrokes.pendingCount())
            assertEquals(listOf(false), notices)
            assertEquals(0, db.strokeDao().getAllForPage(id).size)
            recover()
            assertEquals(21f, db.strokeDao().getAllForPage(id).single().points.first().x)
            assertEquals(listOf(false, true), notices)

            // Failed partial erase of a stored stroke. Undo, redo, then erase one fragment.
            val parts = listOf(stroke("left", id), stroke("right", id))
            failInserts()
            page.replaceStrokes(listOf(moved.id), parts)
            page.replaceStrokes(parts.map { it.id }, listOf(moved))
            page.replaceStrokes(listOf(moved.id), parts)
            page.removeStrokes(listOf("left"))
            drain()
            assertEquals("line", db.strokeDao().getAllForPage(id).single().id)
            assertEquals(listOf(false, true, false), notices)
            recover()
            assertEquals("right", db.strokeDao().getAllForPage(id).single().id)
            assertEquals(listOf(false, true, false, true), notices)
            assertEquals(0, UnsavedStrokes.pendingCount())
        } finally {
            sql.execSQL("DROP TRIGGER IF EXISTS reject_ink")
        }
    }

    @Test
    fun clearingAPageSupersedesQueuedWritesButAllowsNewWriting() = runBlocking {
        val repo = AppRepository(context)
        val id = repo.dayPageRepository.getOrCreatePageForDate("2033-02-13")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        PagePersistenceWriter.submit("hold queued insert") { gate.await() }
        try {
            UnsavedStrokes.submit(context, id, emptyList(), listOf(stroke("before", id)))
            repo.dayPageRepository.clearPageContent(id)
        } finally {
            gate.complete(Unit)
        }
        UnsavedStrokes.submit(context, id, emptyList(), listOf(stroke("after", id))).join()
        val saved = AppDatabase.getDatabase(context).strokeDao().getAllForPage(id)
        assertEquals(listOf("after"), saved.map { it.id })
    }

    @Test
    fun aLoadedOrReplacedPageHasAnImmediateConsistentInkIndex() {
        val id = "editor-index"
        val first = stroke("first", id)
        val second = stroke("second", id)
        PageDataManager.setStrokes(id, listOf(first))
        PageDataManager.appendStrokes(id, listOf(first, second, second))
        assertEquals(listOf(first, second), PageDataManager.getStrokes(id))
        PageDataManager.replaceStrokes(id, listOf(first.id), listOf(first.copy(left = 5f)))
        val ids = listOf(first.id, second.id)
        assertEquals(5f, PageDataManager.getStrokes(ids, id).first()!!.left)
        PageDataManager.replaceLoadedPageContent(id, listOf(second), emptyList(), emptyList(), emptyList())
        assertEquals(listOf(null, second), PageDataManager.getStrokes(ids, id))
        PageDataManager.removePage(id)
    }

    private fun stroke(id: String, pageId: String) = Stroke(
        id = id, size = 3f, pen = Pen.BALLPEN, top = 0f, bottom = 4f, left = 0f, right = 4f,
        points = listOf(StrokePoint(x = 1f, y = 2f), StrokePoint(x = 3f, y = 4f)), pageId = pageId
    )
}
