package com.boox.day.widget

import android.content.Context
import com.boox.day.i18n.DisplayDates
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.R
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy
import com.boox.day.today.DayDigestLoader
import com.boox.day.today.DigestEvent
import com.boox.day.today.DigestTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.IsoFields
import java.util.Locale

/** Strings resolved from resources so formatting logic stays JVM-testable without inflating views. */
data class MyDayWidgetStrings(
    val nothingScheduled: String,
    val noEventsToday: String,
    val noMoreEvents: String,
    val allDay: String,
    val allDayPill: (String) -> String,
    val allDayPillMore: (String, Int) -> String,
    val eventNow: String,
    val eventsCount: (Int) -> String,
    val moreEvents: (Int) -> String,
    val handwrittenTask: String,
    val handwrittenTaskNumbered: (Int) -> String,
    val noTasks: String,
    val allTasksDone: String,
    val allTasksDoneDetail: String,
    val tasksLeft: (Int) -> String,
    val moreTasks: (Int) -> String,
    val weekProgress: (Int, Int, Int) -> String,
    val weekOnly: (Int) -> String,
) {
    companion object {
        fun from(context: Context): MyDayWidgetStrings {
            val res = context.resources
            return MyDayWidgetStrings(
                nothingScheduled = context.getString(R.string.widget_nothing_scheduled),
                noEventsToday = context.getString(R.string.widget_no_events_today),
                noMoreEvents = context.getString(R.string.widget_no_more_events),
                allDay = context.getString(R.string.widget_all_day),
                allDayPill = { title -> context.getString(R.string.widget_all_day_pill, title) },
                allDayPillMore = { title, extra -> context.getString(R.string.widget_all_day_pill_more, title, extra) },
                eventNow = context.getString(R.string.widget_event_now),
                eventsCount = { count -> res.getQuantityString(R.plurals.widget_events_count, count, count) },
                moreEvents = { count -> context.getString(R.string.widget_more_events, count) },
                handwrittenTask = context.getString(R.string.widget_handwritten_task),
                handwrittenTaskNumbered = { num -> context.getString(R.string.widget_handwritten_task_numbered, num) },
                noTasks = context.getString(R.string.widget_no_tasks),
                allTasksDone = context.getString(R.string.widget_all_tasks_done),
                allTasksDoneDetail = context.getString(R.string.widget_all_tasks_done_detail),
                tasksLeft = { count -> res.getQuantityString(R.plurals.widget_tasks_left, count, count) },
                moreTasks = { count -> res.getQuantityString(R.plurals.widget_more_tasks, count, count) },
                weekProgress = { week, done, total -> context.getString(R.string.widget_week_progress, week, done, total) },
                weekOnly = { week -> context.getString(R.string.widget_week_only, week) },
            )
        }
    }
}

enum class WidgetEventPhase { PAST, NOW, UPCOMING }

/** One timed event row on the widget's editorial schedule timeline. */
data class WidgetEventRow(
    val id: String,
    val timeLabel: String,
    val title: String,
    val phase: WidgetEventPhase,
    val hasLinkedNote: Boolean,
)

/**
 * One top-level task row with an interactive checkbox and optional inverted priority badge. Open tasks
 * come first; ticked ones fill the rows left over, struck through with a filled box, so a tick on the
 * widget shows where it landed and can be taken back with a second tap (9 Dec 2026).
 */
data class WidgetTaskRow(
    val id: String,
    val title: String,
    val priority: String,
    val isHandwritten: Boolean,
    val done: Boolean = false,
    val revision: String? = null,
)

/** Immutable snapshot rendered into BooxDay's Interactive Daily Planner home-screen widget. */
data class MyDayWidgetSnapshot(
    val date: LocalDate,
    val dayNumber: String,
    val weekdayLabel: String,
    val monthYearLabel: String,
    val shortDateLabel: String,
    val wideHeaderTitle: String,
    val wideHeaderSubtitle: String,
    val eventsSummaryLabel: String,
    val taskCountBadge: String,
    val allDayPillLabel: String?,
    val events: List<WidgetEventRow>,
    val remainingTimedEvents: Int,
    val moreEventsLabel: String?,
    val scheduleEmptyLabel: String?,
    val unfinishedTaskCount: Int,
    val totalTaskCount: Int,
    val tasks: List<WidgetTaskRow>,
    val tasksFooterLabel: String?,
    val isEmptyDay: Boolean,
    val nextTransitionAtMs: Long?,
)

/**
 * Cold-process safe reader and formatter for BooxDay's Interactive Daily Planner widget.
 *
 * Strictly read-only: loads today's events (including linked BOOX Note flags) and tasks through
 * [DayDigestLoader] without creating placeholder rows or DayPages.
 */
object MyDayWidgetData {
    const val MAX_EVENT_ROWS = 4
    const val MAX_TASK_ROWS = 4

    suspend fun load(
        context: Context,
        today: LocalDate = LocalDate.now(),
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
    ): MyDayWidgetSnapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val settings = loadSettings(app)
        val digest = DayDigestLoader(app).load(date = today, withWidgetRevision = true)
        buildSnapshot(
            date = today,
            events = digest.events,
            tasks = digest.tasks,
            nowMs = nowMs,
            timeFormat = settings.timeFormat,
            dateFormat = settings.dateFormat,
            zone = zone,
            locale = locale,
            strings = MyDayWidgetStrings.from(app),
        )
    }

    private fun loadSettings(app: Context): AppSettings =
        runCatching { KvProxy(app).get(APP_SETTINGS_KEY, AppSettings.serializer()) }.getOrNull()
            ?: GlobalAppSettings.current

    internal fun buildSnapshot(
        date: LocalDate,
        events: List<DigestEvent>,
        tasks: List<DigestTask>,
        nowMs: Long,
        timeFormat: AppSettings.TimeFormat,
        dateFormat: AppSettings.DateFormat,
        zone: ZoneId,
        locale: Locale,
        strings: MyDayWidgetStrings,
    ): MyDayWidgetSnapshot {
        val dayNumber = date.dayOfMonth.toString()
        val weekdayLabel = date.dayOfWeek.getDisplayName(TextStyle.FULL, DisplayDates.locale(locale))
        val monthYearLabel = date.format(DisplayDates.dateTime("MMMM yyyy", locale))
        val shortPattern = when (dateFormat) {
            AppSettings.DateFormat.MDY -> "EEE, MMM d"
            AppSettings.DateFormat.DMY -> "EEE, d MMM"
        }
        val shortDateLabel = date.format(DisplayDates.dateTime(shortPattern, locale))
        val wideTitlePattern = when (dateFormat) {
            AppSettings.DateFormat.MDY -> "EEEE, MMMM d, yyyy"
            AppSettings.DateFormat.DMY -> "EEEE, d MMMM yyyy"
        }
        val wideHeaderTitle = date.format(DisplayDates.dateTime(wideTitlePattern, locale))

        val timePattern = when (timeFormat) {
            AppSettings.TimeFormat.TwelveHour -> "h:mm"
            AppSettings.TimeFormat.TwentyFourHour -> "HH:mm"
        }
        val compactTimePattern = when (timeFormat) {
            AppSettings.TimeFormat.TwelveHour -> "h:mm a"
            AppSettings.TimeFormat.TwentyFourHour -> "HH:mm"
        }
        val timeFormatter = DateTimeFormatter.ofPattern(timePattern, locale)
        val fullTimeFormatter = DisplayDates.dateTime(compactTimePattern, locale)

        val topLevelTasks = tasks.filterNot { it.isSubtask }
        val openTasks = topLevelTasks.filterNot { it.completed }
        val totalTasks = topLevelTasks.size
        val doneTasks = totalTasks - openTasks.size
        val unfinishedCount = openTasks.size
        val isEmptyDay = events.isEmpty() && totalTasks == 0

        val weekNumber = date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        val wideHeaderSubtitle = if (totalTasks > 0) {
            strings.weekProgress(weekNumber, doneTasks, totalTasks)
        } else {
            strings.weekOnly(weekNumber)
        }

        val eventsSummaryLabel = if (events.isNotEmpty()) strings.eventsCount(events.size) else ""
        val taskCountBadge = when {
            unfinishedCount > 0 -> strings.tasksLeft(unfinishedCount)
            totalTasks > 0 -> strings.allTasksDone
            else -> strings.noTasks
        }

        // Number handwritten tasks cleanly when multiple unread handwritten tasks appear on today's page.
        val unreadHandwrittenCount = openTasks.count { it.title.isNullOrBlank() }
        var handwrittenIndex = 0
        val openRows = openTasks.take(MAX_TASK_ROWS).map { task ->
            val raw = task.title?.trim().orEmpty()
            val isHandwritten = raw.isEmpty()
            val displayTitle = if (isHandwritten) {
                handwrittenIndex++
                if (unreadHandwrittenCount > 1) strings.handwrittenTaskNumbered(handwrittenIndex)
                else strings.handwrittenTask
            } else raw
            WidgetTaskRow(
                id = task.id,
                title = displayTitle,
                revision = task.widgetRevision,
                priority = task.priority.trim(),
                isHandwritten = isHandwritten,
            )
        }
        val doneRows = topLevelTasks.filter { it.completed }.take(MAX_TASK_ROWS - openRows.size).map { task ->
            val raw = task.title?.trim().orEmpty()
            WidgetTaskRow(
                id = task.id,
                title = raw.ifEmpty { strings.handwrittenTask },
                priority = task.priority.trim(),
                isHandwritten = raw.isEmpty(),
                done = true,
                revision = task.widgetRevision,
            )
        }
        val taskRows = openRows + doneRows

        val tasksFooterLabel = when {
            unfinishedCount > MAX_TASK_ROWS -> strings.moreTasks(unfinishedCount - MAX_TASK_ROWS)
            totalTasks > 0 && unfinishedCount == 0 -> strings.allTasksDoneDetail
            else -> null
        }

        // Separate all-day events (rendered as an outlined pill so they are never hidden!) from timed events.
        val allDay = events.filter { it.allDay }
        val allDayPillLabel = when (allDay.size) {
            0 -> null
            1 -> strings.allDayPill(allDay.first().title.trim().ifEmpty { strings.allDay })
            else -> strings.allDayPillMore(allDay.first().title.trim().ifEmpty { strings.allDay }, allDay.size - 1)
        }

        val timed = events.filterNot { it.allDay }
        val past = timed.filter { (it.endMs ?: it.startMs) <= nowMs }
        val activeOrUpcoming = timed.filter { (it.endMs ?: it.startMs) > nowMs }

        // Prefer active & upcoming events; include the most recent past event at the top when room allows
        // (up to MAX_EVENT_ROWS total) so the timeline gives instant day context.
        val selectedTimed = buildList {
            if (activeOrUpcoming.size < MAX_EVENT_ROWS && past.isNotEmpty()) {
                add(past.last())
            }
            for (ev in activeOrUpcoming) {
                if (size >= MAX_EVENT_ROWS) break
                add(ev)
            }
        }
        val remainingUpcoming = (activeOrUpcoming.size - selectedTimed.count { it in activeOrUpcoming }).coerceAtLeast(0)

        val dayStartMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val nextDayStartMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

        val eventRows = selectedTimed.map { ev ->
            val end = ev.endMs ?: ev.startMs
            val phase = when {
                end <= nowMs -> WidgetEventPhase.PAST
                ev.startMs <= nowMs -> WidgetEventPhase.NOW
                else -> WidgetEventPhase.UPCOMING
            }
            val timeStr = if (phase == WidgetEventPhase.NOW && ev.startMs < dayStartMs) {
                strings.eventNow
            } else {
                val zdt = Instant.ofEpochMilli(ev.startMs).atZone(zone)
                // Use compact 24h or 12h AM/PM time; drop AM/PM only if very tight? Keep clean fullTimeFormatter.
                if (timeFormat == AppSettings.TimeFormat.TwelveHour) zdt.format(fullTimeFormatter)
                else zdt.format(timeFormatter)
            }
            WidgetEventRow(
                id = ev.id,
                timeLabel = timeStr,
                title = ev.title.trim().ifEmpty { strings.eventNow },
                phase = phase,
                hasLinkedNote = ev.booxNoteTitles.isNotEmpty(),
            )
        }

        val scheduleEmptyLabel = when {
            isEmptyDay -> strings.nothingScheduled
            events.isEmpty() -> strings.noEventsToday
            eventRows.isEmpty() && allDay.isEmpty() -> strings.noMoreEvents
            else -> null
        }

        val transitionCandidates = mutableListOf<Long>()
        for (event in timed) {
            if (event.startMs in (nowMs + 1) until nextDayStartMs) {
                transitionCandidates.add(event.startMs)
            }
            val end = event.endMs
            if (end != null && end in (nowMs + 1) until nextDayStartMs) {
                transitionCandidates.add(end)
            }
        }
        val nextTransitionAtMs = transitionCandidates.minOrNull()

        return MyDayWidgetSnapshot(
            date = date,
            dayNumber = dayNumber,
            weekdayLabel = weekdayLabel,
            monthYearLabel = monthYearLabel,
            shortDateLabel = shortDateLabel,
            wideHeaderTitle = wideHeaderTitle,
            wideHeaderSubtitle = wideHeaderSubtitle,
            eventsSummaryLabel = eventsSummaryLabel,
            taskCountBadge = taskCountBadge,
            allDayPillLabel = allDayPillLabel,
            events = eventRows,
            remainingTimedEvents = remainingUpcoming,
            moreEventsLabel = if (remainingUpcoming > 0) strings.moreEvents(remainingUpcoming) else null,
            scheduleEmptyLabel = scheduleEmptyLabel,
            unfinishedTaskCount = unfinishedCount,
            totalTaskCount = totalTasks,
            tasks = taskRows,
            tasksFooterLabel = tasksFooterLabel,
            isEmptyDay = isEmptyDay,
            nextTransitionAtMs = nextTransitionAtMs,
        )
    }
}
