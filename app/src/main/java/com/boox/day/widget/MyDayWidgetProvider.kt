package com.boox.day.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.util.Log
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.boox.day.MainActivity
import com.boox.day.R
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.TaskRepository
import com.boox.day.tasksync.TaskSync
import com.boox.day.tasksync.TaskSyncTriggers
import com.boox.day.today.DayDataWatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * BooxDay "My Day" Interactive Daily Planner home-screen widget provider.
 *
 * Updates strictly on data changes, event transitions, midnight rollover, and screen unlock
 * (zero 30-minute battery polling). Also handles direct task checkbox completion taps.
 */
class MyDayWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == MyDayWidget.ACTION_COMPLETE_TASK) {
            val taskId = intent.getStringExtra(MyDayWidget.EXTRA_TASK_ID)
            if (!taskId.isNullOrBlank()) {
                val pending = goAsync()
                MyDayWidget.widgetScope.launch {
                    try {
                        withTimeoutOrNull(UPDATE_TIMEOUT_MS) {
                            MyDayWidget.completeTask(context, taskId)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
            return
        }
        super.onReceive(context, intent)
        when (intent.action) {
            Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> MyDayWidget.onSystemChanged(context)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        MyDayWidget.ensureScheduled(context)
        val pending = goAsync()
        MyDayWidget.widgetScope.launch {
            try {
                withTimeoutOrNull(UPDATE_TIMEOUT_MS) {
                    MyDayWidget.updateWidgetIds(context, appWidgetManager, appWidgetIds)
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val pending = goAsync()
        MyDayWidget.widgetScope.launch {
            try {
                withTimeoutOrNull(UPDATE_TIMEOUT_MS) {
                    MyDayWidget.updateWidgetIds(context, appWidgetManager, intArrayOf(appWidgetId))
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onEnabled(context: Context) {
        MyDayWidget.ensureScheduled(context)
        MyDayWidget.requestRefresh(context)
    }

    override fun onDisabled(context: Context) {
        MyDayWidget.stopFollowing(context)
    }

    companion object {
        private const val UPDATE_TIMEOUT_MS = 8_000L
    }
}

/** Coordinates BooxDay's Interactive Daily Planner widget lifecycle, task check-offs, and RemoteViews. */
object MyDayWidget {
    private const val TAG = "MyDayWidget"
    private const val PREFS = "my_day_widget"
    private const val KEY_SHOWN_DATE = "shown_date"
    private const val KEY_NEXT_TRANSITION_MS = "next_transition_ms"
    private const val WORK_REFRESH = "my_day_widget_refresh"
    private const val WORK_DAILY = "my_day_widget_daily"
    private const val WORK_TRANSITION = "my_day_widget_transition"

    private const val REQUEST_OPEN_TODAY = 5201
    private const val REQUEST_NEW_EVENT = 5202
    private const val REQUEST_OPEN_MEMOS = 5203
    private const val REQUEST_OPEN_TASKS = 5204
    private const val REQUEST_COMPLETE_TASK_BASE = 5210
    private const val REQUEST_FOCUS_TASK_BASE = 5220

    private const val TALL_MIN_HEIGHT_DP = 220
    private const val WIDE_MIN_WIDTH_DP = 500

    const val ACTION_OPEN_TODAY = "com.boox.day.action.OPEN_TODAY"
    const val ACTION_NEW_EVENT = "com.boox.day.action.WIDGET_NEW_EVENT"
    const val ACTION_OPEN_MEMOS = "com.boox.day.action.WIDGET_OPEN_MEMOS"
    const val ACTION_OPEN_TASKS = "com.boox.day.action.WIDGET_OPEN_TASKS"
    const val ACTION_COMPLETE_TASK = "com.boox.day.action.WIDGET_COMPLETE_TASK"
    const val EXTRA_OPEN_TODAY = "open_today"
    const val EXTRA_TASK_ID = "widget_task_id"

    internal val widgetScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "Widget update failed", error)
        },
    )

    private val watcher = DayDataWatcher {
        appContext?.let { requestRefresh(it) }
    }

    private val receiverLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var appScope: CoroutineScope? = null

    @Volatile
    private var unlockReceiver: BroadcastReceiver? = null

    fun activeWidgetIds(context: Context): IntArray = runCatching {
        val app = context.applicationContext ?: return IntArray(0)
        val manager = AppWidgetManager.getInstance(app) ?: return IntArray(0)
        manager.getAppWidgetIds(ComponentName(app, MyDayWidgetProvider::class.java))
    }.getOrDefault(IntArray(0))

    fun hasActiveWidgets(context: Context): Boolean = activeWidgetIds(context).isNotEmpty()

    fun isWidgetLaunchIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == ACTION_OPEN_TODAY ||
            action == ACTION_NEW_EVENT ||
            action == ACTION_OPEN_MEMOS ||
            action == ACTION_OPEN_TASKS ||
            intent.getBooleanExtra(EXTRA_OPEN_TODAY, false)
    }

    /** Called from [com.boox.day.BooxDayApp.onCreate]. Starts watchers only if widgets exist. */
    fun onAppStart(context: Context, scope: CoroutineScope) {
        val app = context.applicationContext ?: return
        appContext = app
        appScope = scope
        scope.launch(Dispatchers.IO) {
            if (hasActiveWidgets(app)) {
                withContext(Dispatchers.Main) { startFollowing(app) }
                if (isStale(app)) requestRefresh(app)
            }
        }
    }

    /** Called from [MainActivity.onStop] so returning home reflects edits and new handwriting. */
    fun onAppBackground(context: Context) {
        val app = context.applicationContext ?: return
        if (!hasActiveWidgets(app)) return
        widgetScope.launch { updateAllWidgets(app) }
    }

    /** Called from boot, date/time/timezone, and app-updated receivers. */
    fun onSystemChanged(context: Context) {
        val app = context.applicationContext ?: return
        if (!hasActiveWidgets(app)) return
        scheduleDaily(app)
        requestRefresh(app)
    }

    internal fun ensureScheduled(context: Context) {
        val app = context.applicationContext ?: return
        appContext = app
        if (appScope != null) {
            startFollowing(app)
        } else {
            scheduleDaily(app)
        }
    }

    /** Completes [taskId] from a widget checkbox tap, notifies MainScreen & TaskSync, and redraws immediately. */
    internal suspend fun completeTask(context: Context, taskId: String): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: return@withContext false
        val db = AppDatabase.getDatabase(app)
        val existing = db.taskDao().getById(taskId) ?: return@withContext false
        if (!existing.isCompleted) {
            TaskRepository(app).setCompleted(taskId, true)
            TaskRepository.notifyDayChangedBySync(existing.dayDate)
            if (TaskSync.isOn(app)) {
                runCatching { TaskSyncTriggers.afterEdit(app) }
            }
        }
        updateAllWidgets(app)
        true
    }

    /** Enqueues a deduplicated background refresh when at least one widget is placed. */
    fun requestRefresh(context: Context) {
        val app = context.applicationContext ?: return
        if (!hasActiveWidgets(app)) return
        runCatching {
            val request = OneTimeWorkRequestBuilder<MyDayWidgetWorker>().build()
            WorkManager.getInstance(app)
                .enqueueUniqueWork(WORK_REFRESH, ExistingWorkPolicy.REPLACE, request)
        }.onFailure { Log.w(TAG, "Could not enqueue widget refresh", it) }
    }

    internal fun stopFollowing(context: Context) {
        val app = context.applicationContext ?: return
        watcher.stop()
        runCatching {
            val wm = WorkManager.getInstance(app)
            wm.cancelUniqueWork(WORK_REFRESH)
            wm.cancelUniqueWork(WORK_DAILY)
            wm.cancelUniqueWork(WORK_TRANSITION)
        }
        synchronized(receiverLock) {
            unlockReceiver?.let { runCatching { app.unregisterReceiver(it) } }
            unlockReceiver = null
        }
    }

    private fun startFollowing(app: Context) {
        appScope?.let { watcher.start(app, it) }
        scheduleDaily(app)
        synchronized(receiverLock) {
            if (unlockReceiver != null) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (hasActiveWidgets(c) && isStale(c)) {
                        requestRefresh(c)
                    }
                }
            }
            runCatching {
                ContextCompat.registerReceiver(
                    app,
                    receiver,
                    IntentFilter(Intent.ACTION_USER_PRESENT),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }
                .onSuccess { unlockReceiver = receiver }
                .onFailure { Log.w(TAG, "Unlock receiver not registered", it) }
        }
    }

    private fun isStale(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val shownDate = prefs.getString(KEY_SHOWN_DATE, null)
        if (shownDate != LocalDate.now().toString()) return true
        val nextMs = prefs.getLong(KEY_NEXT_TRANSITION_MS, -1L)
        return nextMs in 1..nowMs
    }

    /** Daily WorkManager job at 00:01 (BOOX drops AlarmManager alarms). */
    internal fun scheduleDaily(context: Context) {
        val app = context.applicationContext ?: return
        runCatching {
            val now = LocalDateTime.now()
            val next = now.toLocalDate().plusDays(1).atTime(LocalTime.of(0, 1))
            val delayMs = Duration.between(now, next).toMillis().coerceAtLeast(1_000L)
            val request = PeriodicWorkRequestBuilder<MyDayWidgetWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            WorkManager.getInstance(app)
                .enqueueUniquePeriodicWork(WORK_DAILY, ExistingPeriodicWorkPolicy.UPDATE, request)
        }.onFailure { Log.w(TAG, "Could not schedule daily widget refresh", it) }
    }

    internal fun scheduleNextTransition(context: Context, transitionAtMs: Long?, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext ?: return
        runCatching {
            val wm = WorkManager.getInstance(app)
            if (transitionAtMs == null || transitionAtMs <= nowMs) {
                wm.cancelUniqueWork(WORK_TRANSITION)
                return
            }
            val delayMs = (transitionAtMs - nowMs + 5_000L).coerceAtLeast(10_000L)
            val request = OneTimeWorkRequestBuilder<MyDayWidgetWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            wm.enqueueUniqueWork(WORK_TRANSITION, ExistingWorkPolicy.REPLACE, request)
        }.onFailure { Log.w(TAG, "Could not schedule next-event widget transition", it) }
    }

    internal suspend fun updateAllWidgets(context: Context): Boolean {
        val app = context.applicationContext ?: return false
        val ids = activeWidgetIds(app)
        if (ids.isEmpty()) return true
        val manager = AppWidgetManager.getInstance(app) ?: return false
        return updateWidgetIds(app, manager, ids)
    }

    internal suspend fun updateWidgetIds(
        context: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray,
    ): Boolean {
        val app = context.applicationContext ?: return false
        val nowMs = System.currentTimeMillis()
        val snapshot = MyDayWidgetData.load(app, today = LocalDate.now(), nowMs = nowMs)
        for (widgetId in appWidgetIds) {
            val options = runCatching { manager.getAppWidgetOptions(widgetId) }.getOrNull()
            val views = buildViews(app, snapshot, options)
            runCatching { manager.updateAppWidget(widgetId, views) }
                .onFailure { Log.w(TAG, "Failed to update widget $widgetId", it) }
        }
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SHOWN_DATE, snapshot.date.toString())
            .putLong(KEY_NEXT_TRANSITION_MS, snapshot.nextTransitionAtMs ?: -1L)
            .apply()
        scheduleNextTransition(app, snapshot.nextTransitionAtMs, nowMs)
        return true
    }

    internal fun buildViews(
        context: Context,
        snapshot: MyDayWidgetSnapshot,
        options: Bundle?,
    ): RemoteViews {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val compact = bindCompact(context, snapshot)
            val tall = bindTall(context, snapshot)
            val wide = bindWide(context, snapshot)
            val mapping = mapOf(
                SizeF(180f, 110f) to compact,
                SizeF(240f, TALL_MIN_HEIGHT_DP.toFloat()) to tall,
                SizeF(WIDE_MIN_WIDTH_DP.toFloat(), 170f) to wide,
            )
            return RemoteViews(mapping)
        }
        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
        return when {
            minW >= WIDE_MIN_WIDTH_DP -> bindWide(context, snapshot)
            minH >= TALL_MIN_HEIGHT_DP || minH == 0 -> bindTall(context, snapshot)
            else -> bindCompact(context, snapshot)
        }
    }

    internal fun bindCompact(context: Context, snapshot: MyDayWidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_my_day_compact)
        views.setTextViewText(R.id.widget_day_num, snapshot.dayNumber)
        views.setTextViewText(R.id.widget_date_short, snapshot.shortDateLabel)
        views.setTextViewText(R.id.widget_task_count, snapshot.taskCountBadge)

        // Prioritize active/upcoming events in the 2-row compact strip, falling back to all-day pill text if none.
        val compactEvents = snapshot.events.filter { it.phase != WidgetEventPhase.PAST }.ifEmpty { snapshot.events }.take(2)
        if (compactEvents.isEmpty()) {
            views.setViewVisibility(R.id.widget_event_row_1, View.GONE)
            views.setViewVisibility(R.id.widget_event_row_2, View.GONE)
            views.setViewVisibility(R.id.widget_schedule_empty, View.VISIBLE)
            views.setTextViewText(
                R.id.widget_schedule_empty,
                snapshot.allDayPillLabel ?: snapshot.scheduleEmptyLabel ?: context.getString(R.string.widget_no_events_today),
            )
        } else {
            views.setViewVisibility(R.id.widget_schedule_empty, View.GONE)
            bindEventRows(
                views = views,
                rows = compactEvents,
                rowIds = intArrayOf(R.id.widget_event_row_1, R.id.widget_event_row_2),
                timeIds = intArrayOf(R.id.widget_event_time_1, R.id.widget_event_time_2),
                dotIds = intArrayOf(R.id.widget_event_dot_1, R.id.widget_event_dot_2),
                titleIds = intArrayOf(R.id.widget_event_title_1, R.id.widget_event_title_2),
                noteIds = intArrayOf(R.id.widget_event_note_1, R.id.widget_event_note_2),
            )
        }

        bindNavigationIntents(context, views)
        return views
    }

    internal fun bindTall(context: Context, snapshot: MyDayWidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_my_day_tall)
        views.setTextViewText(R.id.widget_day_num, snapshot.dayNumber)
        views.setTextViewText(R.id.widget_weekday, snapshot.weekdayLabel)
        views.setTextViewText(R.id.widget_month_year, snapshot.monthYearLabel)
        if (snapshot.eventsSummaryLabel.isNotBlank()) {
            views.setViewVisibility(R.id.widget_events_summary, View.VISIBLE)
            views.setTextViewText(R.id.widget_events_summary, snapshot.eventsSummaryLabel)
        } else {
            views.setViewVisibility(R.id.widget_events_summary, View.GONE)
        }
        views.setTextViewText(R.id.widget_task_count, snapshot.taskCountBadge)

        bindScheduleBlock(
            context = context,
            views = views,
            snapshot = snapshot,
            maxRows = 3,
            rowIds = intArrayOf(R.id.widget_event_row_1, R.id.widget_event_row_2, R.id.widget_event_row_3),
            timeIds = intArrayOf(R.id.widget_event_time_1, R.id.widget_event_time_2, R.id.widget_event_time_3),
            dotIds = intArrayOf(R.id.widget_event_dot_1, R.id.widget_event_dot_2, R.id.widget_event_dot_3),
            titleIds = intArrayOf(R.id.widget_event_title_1, R.id.widget_event_title_2, R.id.widget_event_title_3),
            noteIds = intArrayOf(R.id.widget_event_note_1, R.id.widget_event_note_2, R.id.widget_event_note_3),
        )
        bindTasksBlock(context, views, snapshot, showTapHint = true)
        bindNavigationIntents(context, views)
        return views
    }

    internal fun bindWide(context: Context, snapshot: MyDayWidgetSnapshot): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_my_day_wide)
        views.setTextViewText(R.id.widget_day_num, snapshot.dayNumber)
        views.setTextViewText(R.id.widget_weekday, snapshot.wideHeaderTitle)
        views.setTextViewText(R.id.widget_month_year, snapshot.wideHeaderSubtitle)
        views.setTextViewText(
            R.id.widget_events_summary,
            snapshot.eventsSummaryLabel.ifBlank { context.getString(R.string.widget_today_aside) },
        )
        views.setTextViewText(R.id.widget_task_count, snapshot.taskCountBadge)

        bindScheduleBlock(
            context = context,
            views = views,
            snapshot = snapshot,
            maxRows = 4,
            rowIds = intArrayOf(R.id.widget_event_row_1, R.id.widget_event_row_2, R.id.widget_event_row_3, R.id.widget_event_row_4),
            timeIds = intArrayOf(R.id.widget_event_time_1, R.id.widget_event_time_2, R.id.widget_event_time_3, R.id.widget_event_time_4),
            dotIds = intArrayOf(R.id.widget_event_dot_1, R.id.widget_event_dot_2, R.id.widget_event_dot_3, R.id.widget_event_dot_4),
            titleIds = intArrayOf(R.id.widget_event_title_1, R.id.widget_event_title_2, R.id.widget_event_title_3, R.id.widget_event_title_4),
            noteIds = intArrayOf(R.id.widget_event_note_1, R.id.widget_event_note_2, R.id.widget_event_note_3, R.id.widget_event_note_4),
        )
        bindTasksBlock(context, views, snapshot, showTapHint = false)
        bindNavigationIntents(context, views)
        return views
    }

    private fun bindScheduleBlock(
        context: Context,
        views: RemoteViews,
        snapshot: MyDayWidgetSnapshot,
        maxRows: Int,
        rowIds: IntArray,
        timeIds: IntArray,
        dotIds: IntArray,
        titleIds: IntArray,
        noteIds: IntArray,
    ) {
        if (!snapshot.allDayPillLabel.isNullOrBlank()) {
            views.setViewVisibility(R.id.widget_all_day_pill, View.VISIBLE)
            views.setTextViewText(R.id.widget_all_day_pill, snapshot.allDayPillLabel)
        } else {
            views.setViewVisibility(R.id.widget_all_day_pill, View.GONE)
        }

        val shown = snapshot.events.take(maxRows)
        if (shown.isEmpty() && snapshot.allDayPillLabel == null) {
            views.setViewVisibility(R.id.widget_schedule_empty, View.VISIBLE)
            views.setTextViewText(
                R.id.widget_schedule_empty,
                snapshot.scheduleEmptyLabel ?: context.getString(R.string.widget_no_events_today),
            )
        } else {
            views.setViewVisibility(R.id.widget_schedule_empty, View.GONE)
        }

        bindEventRows(views, shown, rowIds, timeIds, dotIds, titleIds, noteIds)

        val extraHidden = snapshot.remainingTimedEvents + (snapshot.events.size - shown.size).coerceAtLeast(0)
        if (extraHidden > 0) {
            views.setViewVisibility(R.id.widget_more_events, View.VISIBLE)
            views.setTextViewText(R.id.widget_more_events, context.getString(R.string.widget_more_events, extraHidden))
        } else {
            views.setViewVisibility(R.id.widget_more_events, View.GONE)
        }
    }

    private fun bindEventRows(
        views: RemoteViews,
        rows: List<WidgetEventRow>,
        rowIds: IntArray,
        timeIds: IntArray,
        dotIds: IntArray,
        titleIds: IntArray,
        noteIds: IntArray,
    ) {
        for (i in rowIds.indices) {
            val ev = rows.getOrNull(i)
            if (ev != null) {
                views.setViewVisibility(rowIds[i], View.VISIBLE)
                views.setTextViewText(timeIds[i], ev.timeLabel)
                val dotRes = when (ev.phase) {
                    WidgetEventPhase.PAST -> R.drawable.widget_dot_past
                    WidgetEventPhase.NOW -> R.drawable.widget_dot_now
                    WidgetEventPhase.UPCOMING -> R.drawable.widget_dot_upcoming
                }
                views.setImageViewResource(dotIds[i], dotRes)
                views.setTextViewText(titleIds[i], styledEventTitle(ev.title, ev.phase))
                views.setViewVisibility(noteIds[i], if (ev.hasLinkedNote) View.VISIBLE else View.GONE)
            } else {
                views.setViewVisibility(rowIds[i], View.GONE)
            }
        }
    }

    private fun styledEventTitle(title: String, phase: WidgetEventPhase): CharSequence {
        if (phase == WidgetEventPhase.UPCOMING) return title
        val span = SpannableString(title)
        when (phase) {
            WidgetEventPhase.NOW -> span.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            WidgetEventPhase.PAST -> span.setSpan(StrikethroughSpan(), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            WidgetEventPhase.UPCOMING -> Unit
        }
        return span
    }

    private fun bindTasksBlock(
        context: Context,
        views: RemoteViews,
        snapshot: MyDayWidgetSnapshot,
        showTapHint: Boolean,
    ) {
        if (showTapHint) {
            views.setTextViewText(
                R.id.widget_tasks_aside,
                if (snapshot.tasks.isNotEmpty()) context.getString(R.string.widget_tap_to_tick) else snapshot.taskCountBadge,
            )
        }

        val rowIds = intArrayOf(R.id.widget_task_row_1, R.id.widget_task_row_2, R.id.widget_task_row_3, R.id.widget_task_row_4)
        val checkIds = intArrayOf(R.id.widget_task_check_1, R.id.widget_task_check_2, R.id.widget_task_check_3, R.id.widget_task_check_4)
        val priorityIds = intArrayOf(R.id.widget_task_priority_1, R.id.widget_task_priority_2, R.id.widget_task_priority_3, R.id.widget_task_priority_4)
        val titleIds = intArrayOf(R.id.widget_task_title_1, R.id.widget_task_title_2, R.id.widget_task_title_3, R.id.widget_task_title_4)

        for (i in rowIds.indices) {
            val task = snapshot.tasks.getOrNull(i)
            if (task != null) {
                views.setViewVisibility(rowIds[i], View.VISIBLE)
                if (task.priority.isNotEmpty()) {
                    views.setViewVisibility(priorityIds[i], View.VISIBLE)
                    views.setTextViewText(priorityIds[i], task.priority)
                } else {
                    views.setViewVisibility(priorityIds[i], View.GONE)
                }
                val label: CharSequence = if (task.isHandwritten) {
                    SpannableString(task.title).apply {
                        setSpan(StyleSpan(Typeface.ITALIC), 0, task.title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                } else task.title
                views.setTextViewText(titleIds[i], label)
                views.setOnClickPendingIntent(checkIds[i], completeTaskPendingIntent(context, task.id, REQUEST_COMPLETE_TASK_BASE + i))
                views.setOnClickPendingIntent(titleIds[i], openTaskPendingIntent(context, task.id, REQUEST_FOCUS_TASK_BASE + i))
            } else {
                views.setViewVisibility(rowIds[i], View.GONE)
            }
        }

        val footer = snapshot.tasksFooterLabel
            ?: if (snapshot.tasks.isEmpty() && snapshot.totalTaskCount == 0) context.getString(R.string.widget_no_tasks) else null
        if (footer != null) {
            views.setViewVisibility(R.id.widget_tasks_footer, View.VISIBLE)
            views.setTextViewText(R.id.widget_tasks_footer, footer)
        } else {
            views.setViewVisibility(R.id.widget_tasks_footer, View.GONE)
        }
    }

    private fun bindNavigationIntents(context: Context, views: RemoteViews) {
        val openToday = openTodayPendingIntent(context)
        views.setOnClickPendingIntent(R.id.widget_root, openToday)
        views.setOnClickPendingIntent(R.id.widget_header, openToday)
        views.setOnClickPendingIntent(R.id.widget_add_event_button, newEventPendingIntent(context))
        views.setOnClickPendingIntent(R.id.widget_memos_button, openMemosPendingIntent(context))
        views.setOnClickPendingIntent(R.id.widget_tasks_button, openTasksPendingIntent(context))
    }

    @OptIn(ExperimentalAnimationApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    internal fun openTodayPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_TODAY
            putExtra(EXTRA_OPEN_TODAY, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN_TODAY,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @OptIn(ExperimentalAnimationApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    internal fun newEventPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_NEW_EVENT
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_NEW_EVENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @OptIn(ExperimentalAnimationApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    internal fun openMemosPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_MEMOS
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN_MEMOS,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @OptIn(ExperimentalAnimationApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    internal fun openTasksPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_TASKS
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            REQUEST_OPEN_TASKS,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @OptIn(ExperimentalAnimationApi::class, ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    internal fun openTaskPendingIntent(context: Context, taskId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_TASKS
            putExtra(EXTRA_TASK_ID, taskId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    internal fun completeTaskPendingIntent(context: Context, taskId: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MyDayWidgetProvider::class.java).apply {
            action = ACTION_COMPLETE_TASK
            putExtra(EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Background worker that keeps BooxDay's My Day widget current after changes, syncs, and midnight. */
class MyDayWidgetWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!MyDayWidget.hasActiveWidgets(applicationContext)) return Result.success()
        return try {
            val ok = MyDayWidget.updateAllWidgets(applicationContext)
            if (ok || runAttemptCount >= 3) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Widget refresh failed: ${e.javaClass.simpleName}")
            if (runAttemptCount >= 3) Result.success() else Result.retry()
        }
    }

    private companion object {
        const val TAG = "MyDayWidgetWorker"
    }
}
