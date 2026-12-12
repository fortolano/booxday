package com.boox.day.data

import com.boox.day.data.db.BooxNoteRepository
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.DayPageRepository
import com.boox.day.data.db.LocalEventRepository
import com.boox.day.data.db.TaskRepository
import com.boox.day.data.db.shownEventDaysInMonth
import com.boox.day.ui.state.CalendarSourceFilter
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive


/**
 * Result of parallel cache warmup containing badge data for all content types.
 */
data class CacheWarmupResult(
    val datesWithNotes: Set<String>,
    val datesWithTasks: Set<String>,
    val datesWithEvents: Set<String>,
    val datesWithBooxNotes: Set<String>
)

/**
 * Coordinates parallel cache warming for all repositories when the viewing month changes.
 *
 * This replaces individual sequential preWarm calls with a single parallel operation,
 * reducing total warmup time from sequential sum to max of individual operations.
 */
class CacheWarmupCoordinator(
    private val dayPageRepository: DayPageRepository,
    private val localEventRepository: LocalEventRepository,
    private val calendarEventRepository: CalendarEventRepository,  // Google/Outlook events
    private val taskRepository: TaskRepository,
    private val booxNoteRepository: BooxNoteRepository
) {
    /** Only visible marks belong on this path, including both overflow months. */
    suspend fun marksForMonth(yearMonth: String, sourceFilter: CalendarSourceFilter): CacheWarmupResult = coroutineScope {
        val (previous, next) = calculateAdjacentMonths(yearMonth)
        val months = listOf(previous, yearMonth, next)
        val notes = async { months.flatMap { dayPageRepository.getDatesWithNotesForMonthSync(it) }.toSet() }
        val tasks = async { months.flatMap { taskRepository.getDatesWithTasksForMonth(it) }.toSet() }
        val events = async {
            months.flatMap { shownEventDaysInMonth(calendarEventRepository, localEventRepository, it, sourceFilter) }.toSet()
        }
        val boox = async { months.flatMap { booxNoteRepository.getDatesWithNotesForMonth(it) }.toSet() }
        CacheWarmupResult(notes.await(), tasks.await(), events.await(), boox.await())
    }

    /** Speculative work. No per-day reads until marks are on screen, and none for other months. */
    suspend fun warmAfterNavigation(yearMonth: String) {
        val (previous, next) = calculateAdjacentMonths(yearMonth)
        for (month in listOf(yearMonth, previous, next)) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            dayPageRepository.preWarmCacheForMonth(month)
            booxNoteRepository.preWarmLinksCacheForMonth(month)
        }
        localEventRepository.preWarmCacheForMonth(yearMonth)
        calendarEventRepository.preWarmCacheForMonth(yearMonth)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        taskRepository.preWarmCacheForMonth(yearMonth)
    }

    /**
     * Calculate previous and next month strings from a yearMonth.
     * @return Pair of (prevMonth, nextMonth) in "yyyy-MM" format
     */
    private fun calculateAdjacentMonths(yearMonth: String): Pair<String, String> {
        val parts = yearMonth.split("-")
        val year = parts[0].toInt()
        val month = parts[1].toInt()

        val prevMonth = if (month == 1) "${year - 1}-12"
                        else "$year-${(month - 1).toString().padStart(2, '0')}"
        val nextMonth = if (month == 12) "${year + 1}-01"
                        else "$year-${(month + 1).toString().padStart(2, '0')}"

        return Pair(prevMonth, nextMonth)
    }
}
