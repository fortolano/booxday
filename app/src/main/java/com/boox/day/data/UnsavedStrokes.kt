package com.boox.day.data

import android.content.Context
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Stroke
import com.boox.day.utils.TaggedLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Ink whose save failed (storage full, a database error), kept and tried again until it is saved
 * (Dec 2026). Before, a failed insert was only logged: the stroke stayed on screen, looked saved,
 * and was gone after a restart.
 *
 * - [keep] takes the strokes of a failed insert, tells the user once, and starts the retries.
 * - [drop] forgets strokes the user removed since (erase, move, undo), so a retry can't bring them back.
 * - Retries run on [PagePersistenceWriter], in order with every other page write, with a growing
 *   wait. They last as long as the process: ink still unsaved when the app is closed is lost, which
 *   is what the message says.
 */
object UnsavedStrokes {
    private const val FIRST_WAIT_MS = 3_000L
    private const val MAX_WAIT_MS = 60_000L

    private val log = TaggedLog("UnsavedStrokes")
    private val pending = LinkedHashMap<String, Stroke>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var retryJob: Job? = null

    /** Tells the user: false = some writing isn't saved yet, true = it is saved now. Set by the app. */
    @Volatile
    var tell: (saved: Boolean) -> Unit = {}

    /** Writes one page's strokes; throws when the write fails. Replaced in tests. */
    @Volatile
    internal var save: (Context, String, List<Stroke>) -> Unit = { app, pageId, strokes ->
        PagePersistenceGate.withWrite(pageId) {
            val db = AppDatabase.getDatabase(app)
            // A page deleted since takes its ink along
            if (db.pageDao().getById(pageId) != null) db.strokeDao().create(strokes)
        }
    }

    fun pendingCount(): Int = synchronized(pending) { pending.size }

    /** [strokes] could not be saved: they are kept, the user is told, and saving is tried again. */
    fun keep(context: Context, strokes: List<Stroke>) {
        if (strokes.isEmpty()) return
        val app = context.applicationContext
        val start = synchronized(pending) {
            strokes.forEach { pending[it.id] = it }
            if (retryJob != null) false else {
                retryJob = scope.launch { retryUntilSaved(app) }
                true
            }
        }
        if (start) tell(false)
    }

    /** The user removed these strokes: they are not saved later. */
    fun drop(ids: Collection<String>) {
        if (ids.isEmpty()) return
        synchronized(pending) {
            if (pending.isNotEmpty()) ids.forEach { pending.remove(it) }
        }
    }

    /** The page was emptied: none of its ink is saved later. */
    fun dropPage(pageId: String) {
        synchronized(pending) {
            if (pending.isNotEmpty()) pending.values.removeAll { it.pageId == pageId }
        }
    }

    private suspend fun retryUntilSaved(app: Context) {
        var wait = FIRST_WAIT_MS
        while (true) {
            delay(wait)
            PagePersistenceWriter.submit("retry unsaved strokes") { retryOnce(app) }.join()
            val done = synchronized(pending) {
                if (pending.isEmpty()) {
                    retryJob = null
                    true
                } else false
            }
            if (done) break
            wait = minOf(MAX_WAIT_MS, wait * 2)
        }
        tell(true)
    }

    /** One try for every page with unsaved ink; what is saved (or whose page is gone) leaves the list. */
    internal fun retryOnce(app: Context) {
        val byPage = synchronized(pending) { pending.values.groupBy { it.pageId } }
        for ((pageId, strokes) in byPage) {
            // Only what is still waiting: a stroke removed since must not come back
            val waiting = synchronized(pending) { strokes.filter { pending[it.id] === it } }
            if (waiting.isEmpty()) continue
            try {
                save(app, pageId, waiting)
                synchronized(pending) { waiting.forEach { if (pending[it.id] === it) pending.remove(it.id) } }
                log.i("Saved ${waiting.size} strokes that had failed to save")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e("Still can't save ${waiting.size} strokes: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Tests only. */
    internal fun resetForTest() {
        synchronized(pending) {
            pending.clear()
            retryJob?.cancel()
            retryJob = null
        }
    }
}
