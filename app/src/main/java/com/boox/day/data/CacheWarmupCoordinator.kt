package com.boox.day.data

import com.boox.day.data.db.BooxNoteRepository
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.DayPageRepository
import com.boox.day.data.db.LocalEventRepository
import com.boox.day.data.db.TaskRepository
import com.boox.day.data.db.shownEventDaysInMonths
import com.boox.day.ui.state.CalendarSourceFilter
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import java.time.YearMonth

/**
 * Result of parallel cache warmup containing badge data for all content types.
 */
data class CacheWarmupResult(
    val datesWithNotes: Set<String>,
    val datesWithTasks: Set<String>,
    val datesWithEvents: Set<String>,
    val datesWithBooxNotes: Set<String>
)

/** Read calendar marks first. Only task rows need a second pass after navigation settles. */
class CacheWarmupCoordinator(
    private val dayPageRepository: DayPageRepository,
    private val localEventRepository: LocalEventRepository,
    private val calendarEventRepository: CalendarEventRepository,  // Google/Outlook events
    private val taskRepository: TaskRepository,
    private val booxNoteRepository: BooxNoteRepository
) {
    /** Only visible marks belong on this path, including both overflow months. */
    suspend fun marksForMonth(yearMonth: String, sourceFilter: CalendarSourceFilter): CacheWarmupResult = coroutineScope {
        val month = YearMonth.parse(yearMonth)
        val months = adjacentMonths(month)
        val startDay = month.minusMonths(1).atDay(1).toString()
        val endExclusive = month.plusMonths(2).atDay(1).toString()
        val notes = async { dayPageRepository.memoDatesForCalendar(month) }
        val tasks = async { taskRepository.taskDatesBetween(startDay, endExclusive) }
        val events = async { eventDays(months, sourceFilter) }
        val boox = async { booxNoteRepository.datesBetween(startDay, endExclusive) }
        CacheWarmupResult(notes.await(), tasks.await(), events.await(), boox.await())
    }

    // Subscribe before the initial read so an edit during loading cannot be missed.
    // Further emissions refresh only event dots, never a task or memo the pen has just changed.
    val eventChanges get() = calendarEventRepository.eventChanges().conflate()

    internal suspend fun eventDaysForMonth(yearMonth: String, filter: CalendarSourceFilter): Set<String> =
        eventDays(adjacentMonths(YearMonth.parse(yearMonth)), filter)

    private suspend fun eventDays(months: List<String>, filter: CalendarSourceFilter): Set<String> =
        shownEventDaysInMonths(calendarEventRepository, localEventRepository, months, filter)

    private fun adjacentMonths(month: YearMonth) =
        listOf(month.minusMonths(1), month, month.plusMonths(1)).map { it.toString() }

    /** The agenda and its BOOX links use live queries. Only the task cache is shared with navigation. */
    suspend fun warmAfterNavigation(yearMonth: String, markedTaskDates: Set<String>) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        taskRepository.preWarmCacheForMonth(yearMonth, markedTaskDates)
    }
}
