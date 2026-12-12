package com.boox.day.data

import android.content.Context
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.isUndecodable
import com.boox.day.utils.TaggedLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * A failed page write must survive a subsequent move, erase or undo. Keep the final
 * changes by ID until the whole edit commits. In particular, an erase can replace
 * one stored stroke with several fragments under different IDs.
 *
 * All writes and retries run on [PagePersistenceWriter]. Normal writing takes no
 * snapshot and adds no disk work. Only failed pages accumulate edits. Keep a private
 * recovery copy until the corresponding save or explicit removal commits.
 */
object UnsavedStrokes {
    private const val FIRST_WAIT_MS = 3_000L
    private const val MAX_WAIT_MS = 60_000L

    private val log = TaggedLog("UnsavedStrokes")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pending = linkedMapOf<String, Changes>()
    private val replacements = mutableMapOf<String, Int>()
    private var retryJob: Job? = null
    // Clear may run while a stroke is still queued. Only cleared pages need a token.
    private val cleared = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private class Changes(val copy: InkRecovery, restored: InkRecovery.Batch? = null) {
        val removed = restored?.removed.orEmpty().toMutableSet()
        val ink = restored?.ink.orEmpty().associateByTo(linkedMapOf()) { it.id }
        var onDisk = restored?.tickets.orEmpty()
        val tickets = onDisk.toMutableMap()
        var needsCopy = false

        fun add(ids: List<String>, strokes: List<Stroke>) {
            for (id in ids) {
                tickets[id] = java.util.UUID.randomUUID().toString()
                ink.remove(id)
                removed.add(id)
            }
            for (stroke in strokes) {
                tickets[stroke.id] = java.util.UUID.randomUUID().toString()
                ink[stroke.id] = stroke
            }
        }
        fun batch() = InkRecovery.Batch(removed.toList(), ink.values.toList(), tickets.toMap())
    }

    @Volatile
    var tell: (saved: Boolean) -> Unit = {}

    @Volatile
    internal var recoveryIncomplete = false
        private set

    internal fun hasOutstandingEdits() = synchronized(pending) {
        pending.isNotEmpty() || replacements.isNotEmpty()
    }

    internal fun hasFailedSaves() = synchronized(pending) { pending.isNotEmpty() }

    /** Rebuild the overlay before the first page load or task edit can see stale rows. */
    internal fun restore(app: Context, db: AppDatabase) {
        recoveryIncomplete = !InkRecovery.load(app, db) { copy, pageId, batch ->
            synchronized(pending) {
                if (pageId !in pending) {
                    pending[pageId] = Changes(copy, batch)
                    if (retryJob == null) retryJob = scope.launch { retryUntilSaved(app) }
                }
            }
        }
    }

    /** False means the page was removed. Tests substitute a failing store. */
    @Volatile
    internal var save: (Context, String, List<String>, List<Stroke>) -> Boolean = { app, pageId, ids, ink ->
        val db = AppDatabase.getDatabase(app)
        if (db.pageDao().getById(pageId) == null) false else {
            val dao = db.strokeDao()
            when {
                ids.isEmpty() -> dao.create(ink)
                ink.isEmpty() -> dao.deleteByIdsOnPage(pageId, ids)
                else -> dao.replaceOnPage(pageId, ids, ink)
            }
            true
        }
    }

    fun hasPending(pageId: String): Boolean = synchronized(pending) {
        pageId in pending || pageId in replacements
    }

    // Moving ink keeps its IDs. A task move cannot detect this kind of queued
    // change by comparing IDs in the cache and database. Reserve before display.
    internal fun replaceVisible(context: Context, pageId: String, ids: List<String>, ink: List<Stroke>): Job {
        synchronized(pending) { replacements[pageId] = (replacements[pageId] ?: 0) + 1 }
        fun release() {
            synchronized(pending) {
                val left = replacements.getValue(pageId) - 1
                if (left == 0) replacements.remove(pageId) else replacements[pageId] = left
            }
        }
        val job = try {
            PageDataManager.replaceStrokes(pageId, ids, ink)
            submit(context, pageId, ids, ink)
        } catch (e: Throwable) {
            release()
            throw e
        }
        job.invokeOnCompletion { release() }
        return job
    }

    internal fun pendingCount(): Int = synchronized(pending) {
        pending.values.sumOf { it.ink.size + it.removed.count { id -> id !in it.ink } }
    }

    fun submit(context: Context, pageId: String, removed: List<String>, ink: List<Stroke>): Job {
        val app = context.applicationContext
        val generation = cleared[pageId]
        return PagePersistenceWriter.submit("save page ink") {
            write(app, pageId, removed, ink, generation)
        }
    }

    internal fun write(
        context: Context, pageId: String, removed: List<String>, ink: List<Stroke>,
        generation: Any? = cleared[pageId]
    ) {
        if (ink.isEmpty() && removed.isEmpty()) return
        require(ink.all { it.pageId == pageId })
        PagePersistenceGate.withWrite(pageId) {
            if (generation === cleared[pageId]) writeLocked(context.applicationContext, pageId, removed, ink)
        }
    }

    private fun writeLocked(app: Context, pageId: String, removed: List<String>, ink: List<Stroke>) {
        val merged = synchronized(pending) {
            // Do not commit a fragment or an inverse ahead of the edit that produced it.
            pending[pageId]?.takeIf { previous ->
                // An unrelated new stroke can still save immediately after storage recovers.
                fun overlaps(id: String) = id in previous.ink || id in previous.removed
                removed.any(::overlaps) || ink.any { overlaps(it.id) }
            }?.apply { add(removed, ink) }
        }
        if (merged != null) return checkpoint(pageId, merged)
        try {
            save(app, pageId, removed, ink)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Ink save failed: ${e.javaClass.simpleName}")
            val first: Boolean
            val page = synchronized(pending) {
                first = pending.isEmpty()
                val changes = pending.getOrPut(pageId) { Changes(InkRecovery(app)) }
                changes.add(removed, ink)
                if (retryJob == null) retryJob = scope.launch { retryUntilSaved(app) }
                changes
            }
            if (first) tell(false)
            checkpoint(pageId, page)
        }
    }

    // Hold only the page gate during I/O, never the lock used by the editor and task checks.
    private fun checkpoint(pageId: String, page: Changes) {
        val batch = synchronized(pending) {
            if (pending[pageId] !== page) return
            page.batch()
        }
        try {
            page.copy.write(pageId, batch)
            synchronized(pending) { page.onDisk = batch.tickets }
            page.needsCopy = false
        } catch (e: Exception) {
            // A completely full device can prevent both writes. Retain the in-memory
            // overlay and try the copy again if SQLite is still unavailable on retry.
            page.needsCopy = true
            log.e("Ink recovery copy failed: ${e.javaClass.simpleName}")
        }
    }

    /** A partial deletion and its receipt commit or roll back together. A task may
     * finish moving before the cache callback runs, or the process may die there. */
    internal fun retireRemoved(db: AppDatabase, pageId: String?, ids: List<String>) {
        val affected = synchronized(pending) {
            pending.mapNotNull { (id, page) ->
                if (pageId != null && id != pageId) return@mapNotNull null
                // A failed rewrite can leave an older version in the file. Consume
                // both versions, but never a later Undo which reuses the stroke ID.
                val tickets = ids.mapNotNull(page.tickets::get) + ids.mapNotNull(page.onDisk::get)
                if (tickets.isEmpty()) null else page.copy to tickets
            }
        }
        for ((copy, tickets) in affected) copy.retire(db, tickets)
    }

    /** Another transaction (for instance a task move) has already committed the removal. */
    fun drop(pageId: String, ids: Collection<String>) {
        val changed = synchronized(pending) {
            val page = pending[pageId] ?: return
            if (ids.none { it in page.tickets }) return
            page
        }
        PagePersistenceWriter.submit("update ink recovery after removal") {
            PagePersistenceGate.withWrite(pageId) {
                val db = AppDatabase.openOrNull() ?: return@withWrite
                val retired = changed.copy.retired(db)
                val empty = synchronized(pending) {
                    if (pending[pageId] !== changed) return@withWrite
                    val consumed = changed.tickets.filterValues { it in retired }.keys
                    if (consumed.isEmpty()) return@withWrite
                    for (id in consumed) {
                        changed.tickets.remove(id)
                        changed.ink.remove(id)
                        changed.removed.remove(id)
                    }
                    if (changed.tickets.isEmpty()) pending.remove(pageId)
                    changed.tickets.isEmpty()
                }
                if (empty) changed.copy.discard(db) else checkpoint(pageId, changed)
            }
        }
    }

    /** Called inside the transaction that clears a page, before dropPage updates memory. */
    internal fun retire(db: AppDatabase, pageId: String) {
        synchronized(pending) { pending[pageId]?.copy }?.retire(db)
    }

    fun dropPage(pageId: String) {
        cleared[pageId] = Any()
        val page = synchronized(pending) { pending.remove(pageId) } ?: return
        page.copy.discard(AppDatabase.openOrNull())
    }

    /** Preserve an uncommitted edit when a sync or an explicit reload reads older storage. */
    fun overlay(pageId: String, stored: List<Stroke>): List<Stroke> = synchronized(pending) {
        val changes = pending[pageId] ?: return stored
        stored.filterNot { it.id in changes.removed || it.id in changes.ink } + changes.ink.values
    }

    private suspend fun retryUntilSaved(app: Context) {
        var wait = FIRST_WAIT_MS
        while (true) {
            delay(wait)
            val pages = synchronized(pending) { pending.keys.toList() }
            // Yield the writer to interactive saves between pages.
            for (pageId in pages) {
                PagePersistenceWriter.submit("retry unsaved ink") { retryPage(app, pageId) }.join()
            }
            synchronized(pending) {
                if (pending.isEmpty()) {
                    retryJob = null
                    return
                }
            }
            wait = minOf(MAX_WAIT_MS, wait * 2)
        }
    }

    private fun retryPage(app: Context, pageId: String) {
        PagePersistenceGate.withWrite(pageId) { retryLocked(app, pageId) }
    }

    private fun retryLocked(app: Context, pageId: String) {
        val (changes, batch) = synchronized(pending) {
            val page = pending[pageId] ?: return
            page to page.batch()
        }
        try {
            val db = AppDatabase.getDatabase(app)
            val committed = db.runInTransaction<Boolean> {
                val live = batch.excluding(changes.copy.retired(db))
                val ids = live.removed
                val ink = live.ink
                // REPLACE can otherwise take a moved stroke away from another page or
                // overwrite a damaged row that the normal reader deliberately preserves.
                val existing = db.strokeDao().getByIds((ids + ink.map { it.id }).distinct())
                check(existing.none { it.pageId != pageId || it.isUndecodable })
                val saved = live.tickets.isNotEmpty() && save(app, pageId, ids, ink)
                changes.copy.retire(db)
                saved
            }
            changes.copy.discard(db)
            val recovered = synchronized(pending) {
                if (pending[pageId] !== changes) return
                pending.remove(pageId)
                committed && pending.isEmpty() && !recoveryIncomplete
            }
            if (recovered) tell(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Ink retry failed: ${e.javaClass.simpleName}")
            if (changes.needsCopy) checkpoint(pageId, changes)
        }
    }

    internal fun retryOnce(app: Context) {
        synchronized(pending) { pending.keys.toList() }.forEach { retryPage(app, it) }
    }

    internal fun resetForTest() {
        synchronized(pending) {
            pending.clear()
            cleared.clear()
            recoveryIncomplete = false
            retryJob?.cancel()
            retryJob = null
        }
    }
}
