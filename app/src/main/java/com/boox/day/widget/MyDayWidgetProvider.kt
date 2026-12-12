package com.boox.day.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import com.boox.day.diagnostics.Log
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

/** The three My Day widgets in the picker. Each keeps its own look whatever its size. */
enum class WidgetLook { COMPACT, TALL, WIDE }

/**
 * BooxDay "My Day" home-screen widget provider: the Tall widget (4 x 4). [MyDayCompactWidgetProvider]
 * and [MyDayWideWidgetProvider] are the other two; each tablet offers only those that fit its screen
 * ([MyDayWidget.offeredLooks]).
 *
 * Updates strictly on data changes, event transitions, midnight rollover, and screen unlock
 * (zero 30-minute battery polling). Task box taps go to [MyDayWidgetActionReceiver].
 */
open class MyDayWidgetProvider : AppWidgetProvider() {

    protected open val look: WidgetLook = WidgetLook.TALL

    override fun onReceive(context: Context, intent: Intent) {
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
                    MyDayWidget.updateWidgetIds(context, appWidgetManager, appWidgetIds, look)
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
                    MyDayWidget.updateWidgetIds(context, appWidgetManager, intArrayOf(appWidgetId), look)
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
        // Called when the last widget of THIS kind goes; keep following while another kind is placed
        if (!MyDayWidget.hasActiveWidgets(context)) MyDayWidget.stopFollowing(context)
    }

    internal companion object {
        const val UPDATE_TIMEOUT_MS = 8_000L
    }
}

/** My Day, compact (4 x 2): the next two events and the task count. Offered on every tablet. */
class MyDayCompactWidgetProvider : MyDayWidgetProvider() {
    override val look: WidgetLook = WidgetLook.COMPACT
}

/** My Day, wide: schedule and tasks side by side. Offered on 10-inch and larger screens. */
class MyDayWideWidgetProvider : MyDayWidgetProvider() {
    override val look: WidgetLook = WidgetLook.WIDE
}

/**
 * Task box taps from any My Day widget. Its own receiver, never disabled, so a tap still lands on a
 * tablet where one of the widget kinds is switched off.
 */
class MyDayWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MyDayWidget.ACTION_COMPLETE_TASK) return
        val taskId = intent.getStringExtra(MyDayWidget.EXTRA_TASK_ID)
        if (taskId.isNullOrBlank()) return
        val revision = intent.getStringExtra(MyDayWidget.EXTRA_TASK_REVISION)
        val done = intent.getBooleanExtra(MyDayWidget.EXTRA_SET_DONE, true)
        val pending = goAsync()
        MyDayWidget.widgetScope.launch {
            try {
                withTimeoutOrNull(MyDayWidgetProvider.UPDATE_TIMEOUT_MS) {
                    // A pre-upgrade widget knows only the slot. Refresh it before
                    // allowing it to edit a possibly different task.
                    if (revision == null) MyDayWidget.updateAllWidgets(context)
                    else MyDayWidget.setTaskDone(context, taskId, done, revision)
                }
            } finally {
                pending.finish()
            }
        }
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

    /** Screens smaller than this (Palma, Go 6, Go 7) offer only the compact widget. */
    internal const val TALL_MIN_DIAGONAL_INCHES = 7.5
    /** Screens this big or bigger (Go 10.3, Note Air) offer all three. */
    internal const val WIDE_MIN_DIAGONAL_INCHES = 9.5

    /**
     * Below these sizes a look would be cut off (the tall look loses its buttons under about 300 dp),
     * so a Tall or Wide widget squeezed smaller (placed before the split, or a home screen that ignores
     * the size limits) shows the next smaller look instead.
     */
    private const val TALL_FITS_HEIGHT_DP = 300f
    private const val WIDE_FITS_WIDTH_DP = 500f
    private const val WIDE_FITS_HEIGHT_DP = 220f

    const val ACTION_OPEN_TODAY = "com.boox.day.action.OPEN_TODAY"
    const val ACTION_NEW_EVENT = "com.boox.day.action.WIDGET_NEW_EVENT"
    const val ACTION_OPEN_MEMOS = "com.boox.day.action.WIDGET_OPEN_MEMOS"
    const val ACTION_OPEN_TASKS = "com.boox.day.action.WIDGET_OPEN_TASKS"
    const val ACTION_COMPLETE_TASK = "com.boox.day.action.WIDGET_COMPLETE_TASK"
    const val EXTRA_OPEN_TODAY = "open_today"
    const val EXTRA_TASK_ID = "widget_task_id"
    const val EXTRA_TASK_REVISION = "widget_task_revision"
    /** What a box tap makes the task: true ticks it, false unticks it. */
    const val EXTRA_SET_DONE = "widget_task_done"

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

    private fun providerClass(look: WidgetLook): Class<out MyDayWidgetProvider> = when (look) {
        WidgetLook.COMPACT -> MyDayCompactWidgetProvider::class.java
        WidgetLook.TALL -> MyDayWidgetProvider::class.java
        WidgetLook.WIDE -> MyDayWideWidgetProvider::class.java
    }

    /** Placed widgets of one kind. */
    fun widgetIds(context: Context, look: WidgetLook): IntArray = runCatching {
        val app = context.applicationContext ?: return IntArray(0)
        val manager = AppWidgetManager.getInstance(app) ?: return IntArray(0)
        manager.getAppWidgetIds(ComponentName(app, providerClass(look)))
    }.getOrDefault(IntArray(0))

    /** Placed widgets of every kind. */
    fun activeWidgetIds(context: Context): IntArray =
        WidgetLook.entries.flatMap { widgetIds(context, it).asList() }.toIntArray()

    /** Which widgets a screen of [diagonalInches] offers in the widget picker. */
    internal fun offeredLooks(diagonalInches: Double): Set<WidgetLook> = when {
        diagonalInches < TALL_MIN_DIAGONAL_INCHES -> setOf(WidgetLook.COMPACT)
        diagonalInches < WIDE_MIN_DIAGONAL_INCHES -> setOf(WidgetLook.COMPACT, WidgetLook.TALL)
        else -> WidgetLook.entries.toSet()
    }

    /** The panel's real size (BooxDay rewrites its own density, not the system's). */
    private fun screenDiagonalInches(): Double? = runCatching {
        val m = Resources.getSystem().displayMetrics
        val xdpi = m.xdpi.takeIf { it in 100f..600f } ?: m.densityDpi.toFloat()
        val ydpi = m.ydpi.takeIf { it in 100f..600f } ?: m.densityDpi.toFloat()
        val w = m.widthPixels / xdpi
        val h = m.heightPixels / ydpi
        Math.sqrt((w * w + h * h).toDouble())
    }.getOrNull()?.takeIf { it in 3.0..40.0 }

    /**
     * Shows in the widget picker only the widgets that fit this screen. A kind that is already
     * placed stays on (switching it off would take it off the home screen).
     */
    internal fun syncOfferedWidgets(context: Context) {
        val app = context.applicationContext ?: return
        val diagonal = screenDiagonalInches() ?: return
        val offered = offeredLooks(diagonal)
        val pm = app.packageManager
        for (look in WidgetLook.entries) {
            val wanted = look in offered || widgetIds(app, look).isNotEmpty()
            val state = if (wanted) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            val component = ComponentName(app, providerClass(look))
            runCatching {
                if (pm.getComponentEnabledSetting(component) != state) {
                    pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
                }
            }.onFailure { Log.w(TAG, "Could not set widget $look offered=$wanted", it) }
        }
    }

    fun hasActiveWidgets(context: Context): Boolean = activeWidgetIds(context).isNotEmpty()

    /** The look the Settings card shows and offers to add on this tablet: Tall where it fits, else Small. */
    fun bestLook(): WidgetLook {
        val offered = screenDiagonalInches()?.let { offeredLooks(it) } ?: setOf(WidgetLook.COMPACT)
        return if (WidgetLook.TALL in offered) WidgetLook.TALL else WidgetLook.COMPACT
    }

    /**
     * True when the home screen lets an app ask to add its widget. BOOX's own home screen doesn't
     * (no pin screen in com.onyx; the other BOOX launcher, onyxquickstep, has one): there the card
     * gives the steps instead (Note Mini C, 9 Dec 2026).
     */
    fun canAskToAdd(context: Context): Boolean = runCatching {
        AppWidgetManager.getInstance(context.applicationContext)?.isRequestPinAppWidgetSupported == true
    }.getOrDefault(false)

    /** Asks the home screen to add [look]; it shows its own confirmation. False when it can't. */
    fun askToAdd(context: Context, look: WidgetLook): Boolean = runCatching {
        val app = context.applicationContext
        AppWidgetManager.getInstance(app)?.requestPinAppWidget(ComponentName(app, providerClass(look)), null, null) == true
    }.getOrDefault(false)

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
            syncOfferedWidgets(app)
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
    internal suspend fun completeTask(context: Context, taskId: String): Boolean = setTaskDone(context, taskId, true)

    /** Ticks or unticks [taskId] from a widget box tap, tells MainScreen and Task Sync, and redraws at once. */
    internal suspend fun setTaskDone(
        context: Context, taskId: String, done: Boolean, revision: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: return@withContext false
        val db = AppDatabase.getDatabase(app)
        val repo = TaskRepository(app)
        // IDs belong to reusable slots. Compare and update in the same transaction.
        val existing = repo.inSyncTransaction {
            val task = db.taskDao().getById(taskId) ?: return@inSyncTransaction null
            if (revision != null && revision != "${task.updatedAt.time}/${task.syncTaskId.orEmpty()}") {
                return@inSyncTransaction null
            }
            if (task.isCompleted != done) repo.setCompleted(taskId, done)
            task
        }
        if (existing != null && existing.isCompleted != done) {
            TaskRepository.notifyDayChangedBySync(existing.dayDate)
            if (TaskSync.isOn(app)) runCatching { TaskSyncTriggers.afterEdit(app) }
        }
        updateAllWidgets(app)
        existing != null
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
        val byLook = WidgetLook.entries.associateWith { widgetIds(app, it) }.filterValues { it.isNotEmpty() }
        if (byLook.isEmpty()) return true
        val manager = AppWidgetManager.getInstance(app) ?: return false
        val nowMs = System.currentTimeMillis()
        val snapshot = MyDayWidgetData.load(app, today = LocalDate.now(), nowMs = nowMs)
        for ((look, ids) in byLook) drawWidgets(app, manager, ids, look, snapshot)
        recordShown(app, snapshot, nowMs)
        return true
    }

    internal suspend fun updateWidgetIds(
        context: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray,
        look: WidgetLook,
    ): Boolean {
        val app = context.applicationContext ?: return false
        val nowMs = System.currentTimeMillis()
        val snapshot = MyDayWidgetData.load(app, today = LocalDate.now(), nowMs = nowMs)
        drawWidgets(app, manager, appWidgetIds, look, snapshot)
        recordShown(app, snapshot, nowMs)
        return true
    }

    private fun drawWidgets(
        app: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray,
        look: WidgetLook,
        snapshot: MyDayWidgetSnapshot,
    ) {
        for (widgetId in appWidgetIds) {
            val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) null
            else runCatching { manager.getAppWidgetOptions(widgetId) }.getOrNull()
            val views = buildViews(app, snapshot, look, options)
            runCatching { manager.updateAppWidget(widgetId, views) }
                .onFailure { Log.w(TAG, "Failed to update widget $widgetId", it) }
        }
    }

    private fun recordShown(app: Context, snapshot: MyDayWidgetSnapshot, nowMs: Long) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SHOWN_DATE, snapshot.date.toString())
            .putLong(KEY_NEXT_TRANSITION_MS, snapshot.nextTransitionAtMs ?: -1L)
            .apply()
        scheduleNextTransition(app, snapshot.nextTransitionAtMs, nowMs)
    }

    /**
     * The widget's own look, or a smaller one when it is placed too small for it (never cut off).
     * Android 12+ picks per size itself; older versions go by the size the home screen reports.
     */
    internal fun buildViews(
        context: Context,
        snapshot: MyDayWidgetSnapshot,
        look: WidgetLook,
        options: Bundle? = null,
    ): RemoteViews {
        if (look == WidgetLook.COMPACT) return bindCompact(context, snapshot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes = buildMap {
                put(SizeF(0f, 0f), bindCompact(context, snapshot))
                put(SizeF(0f, TALL_FITS_HEIGHT_DP), bindTall(context, snapshot))
                if (look == WidgetLook.WIDE) put(SizeF(WIDE_FITS_WIDTH_DP, WIDE_FITS_HEIGHT_DP), bindWide(context, snapshot))
            }
            return RemoteViews(sizes)
        }
        val w = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) ?: 0
        val h = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0) ?: 0
        if (w == 0 || h == 0) return if (look == WidgetLook.WIDE) bindWide(context, snapshot) else bindTall(context, snapshot)
        return when {
            look == WidgetLook.WIDE && w >= WIDE_FITS_WIDTH_DP && h >= WIDE_FITS_HEIGHT_DP -> bindWide(context, snapshot)
            h >= TALL_FITS_HEIGHT_DP -> bindTall(context, snapshot)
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
        val boxIds = intArrayOf(R.id.widget_task_box_1, R.id.widget_task_box_2, R.id.widget_task_box_3, R.id.widget_task_box_4)
        val priorityIds = intArrayOf(R.id.widget_task_priority_1, R.id.widget_task_priority_2, R.id.widget_task_priority_3, R.id.widget_task_priority_4)
        val titleIds = intArrayOf(R.id.widget_task_title_1, R.id.widget_task_title_2, R.id.widget_task_title_3, R.id.widget_task_title_4)

        for (i in rowIds.indices) {
            val task = snapshot.tasks.getOrNull(i)
            if (task != null) {
                views.setViewVisibility(rowIds[i], View.VISIBLE)
                // A ticked task keeps no priority badge: nothing left to rank
                if (task.priority.isNotEmpty() && !task.done) {
                    views.setViewVisibility(priorityIds[i], View.VISIBLE)
                    views.setTextViewText(priorityIds[i], task.priority)
                } else {
                    views.setViewVisibility(priorityIds[i], View.GONE)
                }
                val label = SpannableString(task.title).apply {
                    if (task.isHandwritten) setSpan(StyleSpan(Typeface.ITALIC), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (task.done) setSpan(StrikethroughSpan(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                views.setTextViewText(titleIds[i], label)
                views.setImageViewResource(boxIds[i], if (task.done) R.drawable.widget_ic_checkbox_checked else R.drawable.widget_ic_checkbox_black)
                views.setContentDescription(
                    checkIds[i],
                    context.getString(if (task.done) R.string.widget_uncomplete_task_cd else R.string.widget_complete_task_cd)
                )
                views.setOnClickPendingIntent(
                    checkIds[i],
                    completeTaskPendingIntent(context, task.id, REQUEST_COMPLETE_TASK_BASE + i, !task.done, task.revision)
                )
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
            data = android.net.Uri.parse("booxday-widget://open-task/${android.net.Uri.encode(taskId)}")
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

    internal fun completeTaskPendingIntent(
        context: Context, taskId: String, requestCode: Int, done: Boolean = true, revision: String? = null
    ): PendingIntent {
        val intent = Intent(context, MyDayWidgetActionReceiver::class.java).apply {
            action = ACTION_COMPLETE_TASK
            // Its own identity per task and state (9 Dec 2026): request codes are per row, and with
            // FLAG_UPDATE_CURRENT a widget redrawn with another task in that row rewrote the extras of
            // the action another widget still showed, so a tap there could tick a different task
            data = android.net.Uri.parse("booxday-widget://task/${android.net.Uri.encode(taskId)}?done=$done")
                .buildUpon().appendQueryParameter("revision", revision.orEmpty()).build()
            putExtra(EXTRA_TASK_REVISION, revision)
            putExtra(EXTRA_TASK_ID, taskId)
            putExtra(EXTRA_SET_DONE, done)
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
