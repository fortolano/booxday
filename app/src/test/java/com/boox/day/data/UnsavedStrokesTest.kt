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
import java.io.File
import java.io.IOException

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
    private val copies get() = File(context.noBackupFilesDir, "ink-recovery")

    private fun reopen(): AppDatabase {
        val path = AppDatabase.getDatabase(context).openHelper.writableDatabase.path
        UnsavedStrokes.resetForTest()
        AppDatabase.closeDatabase()
        val db = AppDatabase.getDatabase(context)
        assertEquals("same planner on disk", path, db.openHelper.writableDatabase.path)
        return db
    }

    @Before
    fun setUp() {
        // Each Robolectric application gets a new filesDir. Don't inherit the Room
        // singleton from a previous application with a different database path.
        AppDatabase.closeDatabase()
        UnsavedStrokes.resetForTest()
    }

    @After
    fun tearDown() {
        UnsavedStrokes.resetForTest()
        UnsavedStrokes.save = realSave
        UnsavedStrokes.tell = realTell
        AppDatabase.closeDatabase()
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
    fun restartAfterFailedInsertRecoversOnlyTheMovedStroke() {
        val db = AppDatabase.getDatabase(context)
        val id = AppRepository(context).dayPageRepository.getOrCreatePageForDate("2033-02-14")
        val original = stroke("unfinished", id)
        val moved = original.copy(left = 20f, right = 24f,
            points = listOf(StrokePoint(21f, 2f, 1536f, -2, 3, 0u), StrokePoint(23f, 4f, 1720f, -3, 3, 12u)))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER deny_insert BEFORE INSERT ON Stroke BEGIN SELECT RAISE(ABORT,'full'); END")
        try {
            UnsavedStrokes.write(context, id, emptyList(), listOf(original))
            UnsavedStrokes.write(context, id, listOf(original.id), listOf(moved))
            assertEquals(emptyList<Stroke>(), db.strokeDao().getAllForPage(id))
            assertEquals(listOf(moved), UnsavedStrokes.overlay(id, emptyList()))
            // Discard the retry queue while the fault is still present. Only disk survives.
            UnsavedStrokes.resetForTest()
        } finally {
            sql.execSQL("DROP TRIGGER deny_insert")
        }
        AppDatabase.closeDatabase()
        val reopened = AppDatabase.getDatabase(context)
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(moved), reopened.strokeDao().getAllForPage(id))
        assertEquals(0, UnsavedStrokes.pendingCount())
    }

    @Test
    fun failedEraseSurvivesASecondRestartAndOnlyTheLastFragmentReturns() {
        val id = AppRepository(context).dayPageRepository.getOrCreatePageForDate("2033-02-15")
        val original = stroke("original", id)
        val parts = listOf(stroke("left", id), stroke("right", id))
        UnsavedStrokes.write(context, id, emptyList(), listOf(original))
        assertEquals("ordinary save needs no file", false, copies.exists())
        val notices = mutableListOf<Boolean>()
        UnsavedStrokes.tell = { notices.add(it) }
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, id, listOf(original.id), parts)
        val db = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(original), db.strokeDao().getAllForPage(id))
        assertEquals(parts, UnsavedStrokes.overlay(id, listOf(original)))
        UnsavedStrokes.write(context, id, listOf("left"), emptyList())
        assertEquals(listOf(false), notices)
        UnsavedStrokes.save = realSave
        val next = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(parts[1]), next.strokeDao().getAllForPage(id))
        assertEquals(listOf(false, true), notices)
        assertEquals(0, copies.listFiles()!!.size)
    }

    @Test
    fun interruptionAfterClearOrCommitCannotReplayAStaleCopy() {
        val repo = AppRepository(context).dayPageRepository
        val id = repo.getOrCreatePageForDate("2033-02-16")
        val db = AppDatabase.getDatabase(context)
        // Make unlink fail so restart sees exactly the files present at transaction commit.
        fun leaveCopyBehind(block: () -> Unit) {
            val file = copies.listFiles()!!.single()
            val bytes = file.readBytes()
            check(file.delete() && file.mkdir())
            val busy = File(file, "busy")
            busy.writeBytes(bytes)
            block()
            check(busy.delete() && file.delete())
            file.writeBytes(bytes)
        }
        fun failSave() {
            UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
            UnsavedStrokes.write(context, id, emptyList(), listOf(stroke("old", id)))
            UnsavedStrokes.save = realSave
        }
        failSave()
        leaveCopyBehind { repo.clearPageContent(id) }
        assertEquals(0, UnsavedStrokes.pendingCount())
        assertEquals(1, db.kvDao().getAll().count { it.key.startsWith(InkRecovery.RECEIPT_PREFIX) })
        reopen()
        assertEquals(0, UnsavedStrokes.pendingCount())
        failSave()
        leaveCopyBehind { UnsavedStrokes.retryOnce(context) }
        val newer = stroke("old", id).copy(size = 7f)
        UnsavedStrokes.write(context, id, emptyList(), listOf(newer))
        val next = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(newer), next.strokeDao().getAllForPage(id))
        assertEquals(0, copies.listFiles()!!.size)
        assertEquals(0, next.kvDao().getAll().count { it.key.startsWith(InkRecovery.RECEIPT_PREFIX) })
    }

    @Test
    fun ifBothStoresFailTheQueueStaysLiveAndRetriesTheCopy() {
        val id = AppRepository(context).dayPageRepository.getOrCreatePageForDate("2033-02-17")
        val line = stroke("blocked", id)
        val notices = mutableListOf<Boolean>()
        UnsavedStrokes.tell = { notices.add(it) }
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        copies.writeText("recovery directory unavailable")
        UnsavedStrokes.write(context, id, emptyList(), listOf(line))
        assertEquals(listOf(line), UnsavedStrokes.overlay(id, emptyList()))
        check(copies.delete())
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(false), notices)
        UnsavedStrokes.save = realSave
        val db = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(line), db.strokeDao().getAllForPage(id))
        assertEquals(listOf(false, true), notices)
    }

    @Test
    fun aDamagedCopyCannotHideAnotherPageOrSignalEverythingSaved() {
        val repo = AppRepository(context).dayPageRepository
        val id = repo.getOrCreatePageForDate("2033-02-18")
        val other = repo.getOrCreatePageForDate("2033-02-19")
        val line = stroke("intact", other)
        val notices = mutableListOf<Boolean>()
        UnsavedStrokes.tell = { notices.add(it) }
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, id, emptyList(), listOf(stroke("broken", id)))
        val bad = copies.listFiles()!!.single()
        val intact = bad.readBytes()
        bad.writeBytes(intact.dropLast(6).toByteArray())
        UnsavedStrokes.write(context, other, emptyList(), listOf(line))
        UnsavedStrokes.save = realSave
        val db = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(true, UnsavedStrokes.recoveryIncomplete)
        assertEquals(listOf(line), db.strokeDao().getAllForPage(other))
        assertEquals(emptyList<Stroke>(), db.strokeDao().getAllForPage(id))
        val isolated = copies.listFiles()!!.single()
        assertEquals("held", isolated.extension)
        assertEquals(listOf(false), notices)
        // Even a transient read error cannot put old writing back after an explicit clear.
        AppRepository(context).dayPageRepository.clearPageContent(id)
        isolated.writeBytes(intact)
        val next = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(emptyList<Stroke>(), next.strokeDao().getAllForPage(id))
    }

    @Test
    fun twoIncompatibleCopiesForTheSamePageAreBothPreservedAndNeitherIsApplied() {
        val id = AppRepository(context).dayPageRepository.getOrCreatePageForDate("2033-02-22")
        for (name in listOf("earlier", "later")) {
            InkRecovery(context).write(id, InkRecovery.Batch(emptyList(), listOf(stroke(name, id)), mapOf(name to name)))
        }
        val next = reopen()
        assertEquals(true, UnsavedStrokes.recoveryIncomplete)
        assertEquals(0, UnsavedStrokes.pendingCount())
        assertEquals(2, copies.listFiles()!!.count { it.extension == "held" })
        assertEquals(emptyList<Stroke>(), next.strokeDao().getAllForPage(id))
    }

    @Test
    fun taskDeletionCommitsBeforeTheCacheCallbackAndOnlyConsumesItsOwnInk() {
        val repo = AppRepository(context)
        val id = repo.dayPageRepository.getOrCreatePageForDate("2033-02-23")
        val keep = stroke("keep", id)
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, id, emptyList(), listOf(stroke("discard", id), keep))
        val db = AppDatabase.getDatabase(context)
        try {
            db.runInTransaction<Unit> {
                repo.strokeRepository.deleteByIdsOnPage(id, listOf(keep.id))
                error("roll back the task change")
            }
        } catch (e: IllegalStateException) {
            assertEquals("roll back the task change", e.message)
        }
        repo.strokeRepository.deleteByIdsOnPage(id, listOf("discard"))
        // Kill before PageDataManager can drop anything or update the recovery file.
        UnsavedStrokes.save = realSave
        val next = reopen()
        assertEquals(listOf(keep), UnsavedStrokes.overlay(id, emptyList()))
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(keep), next.strokeDao().getAllForPage(id))
    }

    @Test
    fun undoBeforeTheTaskRemovalCallbackGetsANewReceipt() = runBlocking {
        val repo = AppRepository(context)
        val id = repo.dayPageRepository.getOrCreatePageForDate("2033-02-25")
        val old = stroke("undo", id)
        val restored = old.copy(size = 7f)
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, id, emptyList(), listOf(old))
        repo.strokeRepository.deleteByIdsOnPage(id, listOf(old.id))
        UnsavedStrokes.write(context, id, emptyList(), listOf(restored))
        UnsavedStrokes.drop(id, listOf(old.id))
        PagePersistenceWriter.submit("wait for late removal") {}.join()
        assertEquals(listOf(restored), UnsavedStrokes.overlay(id, emptyList()))
        UnsavedStrokes.save = realSave
        val next = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(restored), next.strokeDao().getAllForPage(id))
    }

    @Test
    fun recognitionReplacesOnlyAfterTextAndOriginalRemovalCanBothCommit() = runBlocking {
        val repo = AppRepository(context)
        val id = repo.dayPageRepository.getOrCreatePageForDate("2033-02-24")
        val line = stroke("convert", id)
        val db = AppDatabase.getDatabase(context)
        val sql = db.openHelper.writableDatabase
        db.strokeDao().create(line)
        val moved = line.copy(size = 8f)
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, id, listOf(line.id), listOf(moved))
        val box = com.boox.day.data.db.TextAnnotation(content = "sample", pageId = id,
            x = 0f, y = 0f, width = 40f, height = 20f)
        sql.execSQL("CREATE TRIGGER deny_removal BEFORE DELETE ON Stroke BEGIN SELECT RAISE(ABORT,'blocked'); END")
        try {
            val attempt = runCatching { repo.strokeRepository.replaceWithText(listOf(line.id), box) }
            assertEquals(true, attempt.isFailure)
            assertEquals(null, db.textAnnotationDao().getById(box.id))
            assertEquals(listOf(line), db.strokeDao().getAllForPage(id))
            assertEquals(listOf(moved), UnsavedStrokes.overlay(id, listOf(line)))
        } finally {
            sql.execSQL("DROP TRIGGER deny_removal")
        }
        repo.strokeRepository.replaceWithText(listOf(line.id), box)
        PagePersistenceWriter.submit("wait for receipt cleanup") {}.join()
        UnsavedStrokes.save = realSave
        val next = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(box, next.textAnnotationDao().getById(box.id))
        assertEquals(emptyList<Stroke>(), next.strokeDao().getAllForPage(id))
    }

    @Test
    fun aRetryCannotStealAStrokeFromAnotherPage() {
        val repo = AppRepository(context).dayPageRepository
        val from = repo.getOrCreatePageForDate("2033-02-20")
        val to = repo.getOrCreatePageForDate("2033-02-21")
        val line = stroke("transferred", from)
        UnsavedStrokes.save = { _, _, _, _ -> throw IOException() }
        UnsavedStrokes.write(context, from, emptyList(), listOf(line))
        UnsavedStrokes.save = realSave
        AppDatabase.getDatabase(context).strokeDao().create(line.copy(pageId = to))
        val db = reopen()
        UnsavedStrokes.retryOnce(context)
        assertEquals(listOf(line.copy(pageId = to)), db.strokeDao().getAllForPage(to))
        assertEquals(emptyList<Stroke>(), db.strokeDao().getAllForPage(from))
        assertEquals(1, UnsavedStrokes.pendingCount())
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
