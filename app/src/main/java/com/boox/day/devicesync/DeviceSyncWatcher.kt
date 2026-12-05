package com.boox.day.devicesync

import android.util.Log
import androidx.room.InvalidationTracker
import com.boox.day.data.db.AppDatabase
import com.boox.day.editor.DrawCanvas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext

/**
 * Watches all 14 Tier 1 synced Room tables and runs [DeviceSyncScanner] off the main thread after
 * a 10 s debounce AND 10 s ink quiet AND `!DrawCanvas.isStylusActiveWithin(5_000L)` (§5.5).
 *
 * Mirrors [com.boox.day.tasksync.TaskSyncWatcher]'s proven architecture with zero code added to
 * stylus hot paths (`onRawDrawingTouchPointMoveReceived` or `handleDraw`).
 */
class DeviceSyncWatcher(
    private val db: AppDatabase,
    private val scope: CoroutineScope,
    private val scanner: DeviceSyncScanner,
    private val clock: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val inkQuietMs: Long = DEFAULT_INK_QUIET_MS,
    private val penActive: () -> Boolean = { DrawCanvas.isStylusActiveWithin(STYLUS_IDLE_MS) },
    private val onQueued: () -> Unit = {}
) {
    @Volatile
    private var lastInkAt = 0L
    @Volatile
    private var isRemoteApplying = false
    @Volatile
    private var remoteApplyEndedAt = 0L

    private val lock = Any()
    private var pending: Job? = null
    private val pendingDirtyTables = HashSet<String>()
    private val scanning = Mutex()

    private val observer = object : InvalidationTracker.Observer(WATCHED_TABLES) {
        override fun onInvalidated(tables: Set<String>) {
            if (isRemoteApplying) return
            if (remoteApplyEndedAt > 0L && (clock() - remoteApplyEndedAt) < REMOTE_APPLY_SETTLE_MS) return
            if (tables.any { it.equals("Stroke", ignoreCase = true) }) {
                lastInkAt = clock()
            }
            synchronized(lock) {
                pendingDirtyTables.addAll(tables)
            }
            scheduleScan(debounceMs)
        }
    }

    fun start(initialScan: Boolean = false) {
        db.invalidationTracker.addObserver(observer)
        if (initialScan) {
            scheduleScan(0L, fullScan = true)
        }
    }

    fun stop() {
        db.invalidationTracker.removeObserver(observer)
        synchronized(lock) {
            pending?.cancel()
            pending = null
            pendingDirtyTables.clear()
        }
    }

    /** Suppresses watcher re-scheduling while a remote batch is being applied locally. */
    fun setRemoteApplying(applying: Boolean) {
        isRemoteApplying = applying
        if (applying) {
            synchronized(lock) {
                pendingDirtyTables.clear()
            }
        } else {
            remoteApplyEndedAt = clock()
        }
    }

    /** Run an immediate scan (used before manual Sync Now or `onStop` flush). */
    suspend fun scanNow(fullScan: Boolean = false): DeviceSyncScanner.ScanResult {
        val tables = synchronized(lock) {
            pending?.cancel()
            pending = null
            if (fullScan || pendingDirtyTables.isEmpty()) {
                pendingDirtyTables.clear()
                null
            } else {
                HashSet(pendingDirtyTables).also { pendingDirtyTables.clear() }
            }
        }
        return scanning.withLock { scanner.scan(dirtyTables = tables) }
    }

    private fun scheduleScan(afterMs: Long, fullScan: Boolean = false) {
        synchronized(lock) {
            pending?.cancel()
            pending = scope.launch(Dispatchers.IO) {
                if (afterMs > 0L) delay(afterMs)
                waitUntilPenQuiet()
                val self = coroutineContext[Job]
                val dirtySnapshot: Set<String>? = synchronized(lock) {
                    if (pending === self) pending = null
                    if (fullScan || pendingDirtyTables.isEmpty()) {
                        pendingDirtyTables.clear()
                        null
                    } else {
                        HashSet(pendingDirtyTables).also { pendingDirtyTables.clear() }
                    }
                }
                if (isRemoteApplying) return@launch
                val result = try {
                    scanning.withLock { scanner.scan(dirtyTables = dirtySnapshot) }
                } catch (e: Exception) {
                    Log.w(TAG, "Device sync scan failed: ${e.javaClass.simpleName}")
                    return@launch
                }
                if (result.enqueuedOps > 0 || result.stampedTombstones > 0) {
                    onQueued()
                }
            }
        }
    }

    private suspend fun waitUntilPenQuiet() {
        while (true) {
            val quietFor = clock() - lastInkAt
            if (quietFor >= inkQuietMs && !penActive()) return
            delay(maxOf(500L, inkQuietMs - quietFor))
        }
    }

    companion object {
        private const val TAG = "DeviceSyncWatcher"
        const val DEFAULT_DEBOUNCE_MS = 4_000L
        const val DEFAULT_INK_QUIET_MS = 5_000L
        const val STYLUS_IDLE_MS = 5_000L
        const val REMOTE_APPLY_SETTLE_MS = 300L

        val WATCHED_TABLES = arrayOf(
            "DayPage",
            "Page",
            "Stroke",
            "text_annotations",
            "Image",
            "Attachment",
            "Folder",
            "Notebook",
            "task",
            "recurring_task_template",
            "recurring_task_exception",
            "local_calendars",
            "local_events",
            "Kv",
            "unified_ocr_page",
            "unified_ocr_text"
        )
    }
}
