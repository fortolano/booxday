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
 * A failed page write must survive a subsequent move, erase or undo. Keep the final
 * changes by ID until the whole edit commits. In particular, an erase can replace
 * one stored stroke with several fragments under different IDs.
 *
 * All writes and retries run on [PagePersistenceWriter]. Normal writing takes no
 * snapshot and adds no disk work. Only failed pages accumulate edits, in memory,
 * for the life of this process. Explicit deletion retires the affected work.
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

    private class Changes {
        val removed = linkedSetOf<String>()
        val ink = linkedMapOf<String, Stroke>()

        fun add(ids: List<String>, strokes: List<Stroke>) {
            for (id in ids) {
                ink.remove(id)
                removed.add(id)
            }
            for (stroke in strokes) ink[stroke.id] = stroke
        }
    }

    @Volatile
    var tell: (saved: Boolean) -> Unit = {}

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
        synchronized(pending) {
            // Do not commit a fragment or an inverse ahead of the edit that produced it.
            pending[pageId]?.let { previous ->
                // An unrelated new stroke can still save immediately after storage recovers.
                fun overlaps(id: String) = id in previous.ink || id in previous.removed
                if (removed.any(::overlaps) || ink.any { overlaps(it.id) }) {
                    previous.add(removed, ink)
                    return
                }
            }
        }
        try {
            save(app, pageId, removed, ink)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Ink save failed: ${e.javaClass.simpleName}")
            val warn = synchronized(pending) {
                val first = pending.isEmpty()
                pending.getOrPut(pageId) { Changes() }.add(removed, ink)
                if (retryJob == null) retryJob = scope.launch { retryUntilSaved(app) }
                first
            }
            if (warn) tell(false)
        }
    }

    /** Another transaction (for instance a task move) has already committed the removal. */
    fun drop(pageId: String, ids: Collection<String>) {
        synchronized(pending) {
            val page = pending[pageId] ?: return
            for (id in ids) {
                page.ink.remove(id)
                page.removed.remove(id)
            }
            if (page.ink.isEmpty() && page.removed.isEmpty()) pending.remove(pageId)
        }
    }

    fun dropPage(pageId: String) {
        cleared[pageId] = Any()
        synchronized(pending) { pending.remove(pageId) }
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
        val (changes, ids, ink) = synchronized(pending) {
            val page = pending[pageId] ?: return
            Triple(page, page.removed.toList(), page.ink.values.toList())
        }
        try {
            val committed = save(app, pageId, ids, ink)
            val recovered = synchronized(pending) {
                if (pending[pageId] !== changes) return
                pending.remove(pageId)
                committed && pending.isEmpty()
            }
            if (recovered) tell(true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Ink retry failed: ${e.javaClass.simpleName}")
        }
    }

    internal fun retryOnce(app: Context) {
        synchronized(pending) { pending.keys.toList() }.forEach { retryPage(app, it) }
    }

    internal fun resetForTest() {
        synchronized(pending) {
            pending.clear()
            cleared.clear()
            retryJob?.cancel()
            retryJob = null
        }
    }
}
