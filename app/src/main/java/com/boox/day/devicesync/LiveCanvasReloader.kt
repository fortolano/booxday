package com.boox.day.devicesync

import android.content.Context
import com.boox.day.diagnostics.Log
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.PageDataManager
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.TaskRepository
import com.boox.day.editor.DrawCanvas
import com.boox.day.sleepscreen.SleepAgenda
import com.boox.day.tasks.TaskPagination
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Summary of entities mutated by a committed remote sync apply transaction. */
data class RemoteApplySummary(
    val appliedOps: Int = 0,
    val modifiedPageIds: Set<String> = emptySet(),
    val modifiedMemoDays: Set<String> = emptySet(),
    val modifiedTaskDays: Set<String> = emptySet(),
    val modifiedEventDays: Set<String> = emptySet(),
    val settingsChanged: Boolean = false
) {
    val hasChanges: Boolean
        get() = appliedOps > 0 ||
            modifiedPageIds.isNotEmpty() ||
            modifiedMemoDays.isNotEmpty() ||
            modifiedTaskDays.isNotEmpty() ||
            modifiedEventDays.isNotEmpty() ||
            settingsChanged
}

/**
 * Safe live-UI & cache reloader after remote sync commits (§5.5, AC-12).
 *
 * Guarantees:
 * - NEVER calls `PostRestore.invalidateCachesAndRestart()` (`Runtime.getRuntime().exit(0)`).
 * - NEVER disrupts active handwriting: if `isStylusActive()` (`DrawCanvas.isStylusActiveWithin(5_000L)`)
 *   is true or a task day is reflowed (`TaskPagination.isReflowed(day)`), canvas/page reloads are
 *   deferred into an in-memory queue and flushed automatically via [flushDeferredIfIdle] once idle.
 * - Cleans stale disk previews (`filesDir/pages/previews/{full,thumbs}/{pageId}*`) and refreshes
 *   in-memory `PageDataManager` caches for affected pages.
 */
class LiveCanvasReloader(
    private val context: Context,
    private val db: AppDatabase,
    private val isStylusActive: () -> Boolean = { DrawCanvas.isStylusActiveWithin(STYLUS_IDLE_GUARD_MS) },
    private val isDayReflowed: (String) -> Boolean = { TaskPagination.isReflowed(it) },
    private val emitForceUpdate: () -> Unit = { DrawCanvas.forceUpdate.tryEmit(null) },
    private val notifyTaskDayChanged: (String) -> Unit = { TaskRepository.notifyDayChangedBySync(it) },
    private val activeDateProvider: () -> String? = { null },
    private val activeMemoPageIdProvider: () -> String? = { null },
    private val onAfterUiRefresh: (RemoteApplySummary) -> Unit = { summary ->
        if (summary.modifiedTaskDays.isNotEmpty() || summary.modifiedEventDays.isNotEmpty()) {
            runCatching { SleepAgenda.requestRefresh(context) }
        }
    },
    private val forgetCachedTaskDay: (String) -> Unit = {
        TaskRepository.forgetCachedDay(it)
        // Scores worked out from the old rows (a priority changed on another tablet)
        runCatching { com.boox.day.ai.intelligence.IntelligenceCache.invalidateAll() }
    },
    /**
     * Reminders are set again from the rows as they are now (Dec 2026). A due day or time changed
     * or added on another tablet kept its old reminder, or got none, until the app was started again.
     */
    private val rescheduleReminders: () -> Unit = {
        com.boox.day.notifications.NotificationRescheduleWorker.enqueue(
            context, com.boox.day.notifications.NotificationRescheduleWorker.REASON_SYNC
        )
    }
) {
    private val deferredPageIds = ConcurrentHashMap.newKeySet<String>()
    private val deferredMemoDays = ConcurrentHashMap.newKeySet<String>()
    private val deferredTaskDays = ConcurrentHashMap.newKeySet<String>()
    private val deferredEventDays = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    private var deferredSettingsRefresh: Boolean = false

    private val json = Json { ignoreUnknownKeys = true }
    private val refreshLock = Any()

    fun hasDeferredReloads(): Boolean =
        deferredPageIds.isNotEmpty() ||
            deferredMemoDays.isNotEmpty() ||
            deferredTaskDays.isNotEmpty() ||
            deferredEventDays.isNotEmpty() ||
            deferredSettingsRefresh

    /**
     * Processes post-commit invalidation & live reload for [summary].
     * Returns `true` if live redraws ran immediately, or `false` if deferred because the stylus is active.
     */
    fun onRemoteApplyCommitted(summary: RemoteApplySummary): Boolean = synchronized(refreshLock) {
        if (!summary.hasChanges) return true

        // Always delete stale disk previews for modified pages safely in background
        for (pageId in summary.modifiedPageIds) {
            deleteDiskPreviewsForPage(pageId)
        }

        // The rows are already changed in the database: nothing may go on reading the pages the app
        // remembered before, whether the screen is redrawn now or later
        for (day in summary.modifiedTaskDays) {
            runCatching { forgetCachedTaskDay(day) }
        }

        // Not held back with the redraw: reminders belong to the rows, not to the screen
        if (summary.modifiedTaskDays.isNotEmpty() || summary.modifiedEventDays.isNotEmpty() || summary.settingsChanged) {
            runCatching { rescheduleReminders() }
        }

        // Queue reflowed task days unconditionally until full-screen reflow exits
        val readyTaskDays = mutableSetOf<String>()
        for (day in summary.modifiedTaskDays) {
            if (isDayReflowed(day)) {
                deferredTaskDays.add(day)
            } else {
                readyTaskDays.add(day)
            }
        }

        // If stylus was active within 5 s, defer live canvas/PageDataManager/UI refreshes (AC-12)
        if (isStylusActive()) {
            deferredPageIds.addAll(summary.modifiedPageIds)
            deferredMemoDays.addAll(summary.modifiedMemoDays)
            deferredTaskDays.addAll(readyTaskDays)
            deferredEventDays.addAll(summary.modifiedEventDays)
            if (summary.settingsChanged) deferredSettingsRefresh = true
            return@synchronized false
        }

        applyRefreshNow(
            pageIds = summary.modifiedPageIds,
            memoDays = summary.modifiedMemoDays,
            taskDays = readyTaskDays,
            eventDays = summary.modifiedEventDays,
            settingsChanged = summary.settingsChanged
        )
        true
    }

    /**
     * Flushes any deferred reloads once the stylus is idle (and days are no longer reflowed).
     * Returns `true` if anything was flushed.
     */
    fun flushDeferredIfIdle(): Boolean = synchronized(refreshLock) {
        if (!hasDeferredReloads() || isStylusActive()) return false

        val pages = HashSet<String>()
        val iterPages = deferredPageIds.iterator()
        while (iterPages.hasNext()) {
            val id = iterPages.next()
            iterPages.remove()
            pages.add(id)
        }

        val memos = HashSet<String>()
        val iterMemos = deferredMemoDays.iterator()
        while (iterMemos.hasNext()) {
            val day = iterMemos.next()
            iterMemos.remove()
            memos.add(day)
        }

        val readyTasks = HashSet<String>()
        val iterTasks = deferredTaskDays.iterator()
        while (iterTasks.hasNext()) {
            val day = iterTasks.next()
            if (!isDayReflowed(day)) {
                iterTasks.remove()
                readyTasks.add(day)
            }
        }

        val events = HashSet<String>()
        val iterEvents = deferredEventDays.iterator()
        while (iterEvents.hasNext()) {
            val day = iterEvents.next()
            iterEvents.remove()
            events.add(day)
        }

        val settings = deferredSettingsRefresh
        deferredSettingsRefresh = false

        if (pages.isEmpty() && memos.isEmpty() && readyTasks.isEmpty() && events.isEmpty() && !settings) {
            return false
        }

        applyRefreshNow(pages, memos, readyTasks, events, settings)
        true
    }

    private fun applyRefreshNow(
        pageIds: Set<String>,
        memoDays: Set<String>,
        taskDays: Set<String>,
        eventDays: Set<String>,
        settingsChanged: Boolean
    ) {
        var loadedPageTouched = false
        for (pageId in pageIds) {
            runCatching {
                PageDataManager.cancelPendingPersist(pageId)
                PageDataManager.invalidatePreviewCache(pageId)
                // CRITICAL: Check isPageLoaded BEFORE invalidating (invalidatePageCache removes pageId from strokes!)
                if (PageDataManager.isPageLoaded(pageId)) {
                    val strokes = db.strokeDao().getAllForPage(pageId)
                    val images = runCatching { db.pageDao().getPageWithImagesById(pageId).images }.getOrDefault(emptyList())
                    val texts = db.textAnnotationDao().getForPageNow(pageId)
                    val attachments = db.attachmentDao().getByPageId(pageId)
                    if (PageDataManager.replaceLoadedPageContent(pageId, strokes, images, texts, attachments)) {
                        loadedPageTouched = true
                    }
                } else {
                    PageDataManager.invalidatePageCache(pageId)
                }
            }.onFailure {
                Log.w(TAG, "Cache refresh skipped for page: ${it.javaClass.simpleName}")
            }
        }

        if (memoDays.isNotEmpty()) {
            val preloadedDate = GlobalAppSettings.preloadedDate
            if (preloadedDate != null && preloadedDate in memoDays) {
                GlobalAppSettings.clearPreloadedPageIds()
            }
            _memoDaysReloaded.tryEmit(memoDays)
        }

        if (eventDays.isNotEmpty()) {
            _eventDaysReloaded.tryEmit(eventDays)
        }

        for (day in taskDays) {
            runCatching { notifyTaskDayChanged(day) }
        }

        if (settingsChanged) {
            runCatching {
                val raw = db.kvDao().get(APP_SETTINGS_KEY)?.value
                if (raw != null) {
                    val updated = json.decodeFromString(AppSettings.serializer(), raw)
                    GlobalAppSettings.update(updated)
                }
            }
        }

        val activeDate = activeDateProvider()
        val activePage = activeMemoPageIdProvider()
        val visibleScreenAffected = when {
            loadedPageTouched -> true
            activeDate == null && activePage == null ->
                pageIds.isNotEmpty() || memoDays.isNotEmpty() || taskDays.isNotEmpty()
            else ->
                (activePage != null && activePage in pageIds) ||
                    (activeDate != null && (activeDate in memoDays || activeDate in taskDays))
        }
        if (visibleScreenAffected) {
            runCatching { emitForceUpdate() }
        }

        onAfterUiRefresh(
            RemoteApplySummary(
                appliedOps = pageIds.size + memoDays.size + taskDays.size + eventDays.size,
                modifiedPageIds = pageIds,
                modifiedMemoDays = memoDays,
                modifiedTaskDays = taskDays,
                modifiedEventDays = eventDays,
                settingsChanged = settingsChanged
            )
        )
    }

    private fun deleteDiskPreviewsForPage(pageId: String) {
        if (pageId.isBlank() || pageId.contains('/') || pageId.contains('\\')) return
        val previewsRoot = File(context.filesDir, "pages/previews")
        for (sub in arrayOf("full", "thumbs")) {
            val dir = File(previewsRoot, sub)
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { file ->
                if (file.name == pageId ||
                    file.name.startsWith("${pageId}-") ||
                    file.name.startsWith("${pageId}_") ||
                    file.name.startsWith("$pageId.")
                ) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    companion object {
        private const val TAG = "LiveCanvasReloader"
        const val STYLUS_IDLE_GUARD_MS = 5_000L

        private val _memoDaysReloaded = MutableSharedFlow<Set<String>>(replay = 0, extraBufferCapacity = 16)
        val memoDaysReloaded = _memoDaysReloaded.asSharedFlow()

        private val _eventDaysReloaded = MutableSharedFlow<Set<String>>(replay = 0, extraBufferCapacity = 16)
        val eventDaysReloaded = _eventDaysReloaded.asSharedFlow()
    }
}
