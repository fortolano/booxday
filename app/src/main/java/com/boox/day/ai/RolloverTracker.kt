package com.boox.day.ai

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.ai.ZombieInfo
import com.boox.day.data.ai.ZombieSuggestion
import com.boox.day.data.db.Task
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * Tracks task rollovers and detects "zombie" tasks.
 *
 * A zombie task is one that has been migrated (moved to a different day)
 * 3 or more times without being completed. These tasks need special attention
 * as they represent blocked or avoided work.
 */
object RolloverTracker {

    /** Minimum migrations to be considered a zombie */
    const val ZOMBIE_THRESHOLD = 3

    /** Age in days after which a low-priority zombie should be dropped */
    private const val DROP_AGE_DAYS = 14

    /** Task text length suggesting it might need breaking down */
    private const val LONG_TASK_THRESHOLD = 40

    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * Detect zombie tasks from a list of tasks.
     *
     * @param tasks List of tasks to analyze
     * @param today Current date for age calculation
     * @return List of tasks that qualify as zombies
     */
    fun detectZombies(tasks: List<Task>, today: LocalDate = LocalDate.now()): List<Task> {
        return tasks.filter { isZombie(it) }
    }

    /**
     * Check if a task is a zombie.
     */
    fun isZombie(task: Task): Boolean {
        return !task.isCompleted &&
               task.migrationCount >= ZOMBIE_THRESHOLD &&
               hasContent(task)
    }

    /**
     * Check if task has meaningful content.
     */
    private fun hasContent(task: Task): Boolean {
        return task.typedText?.isNotBlank() == true ||
               task.priority.isNotBlank()
    }

    /**
     * Generate zombie info with AI suggestion for a task.
     *
     * @param task The zombie task
     * @param taskText Display text (typed or OCR'd)
     * @param today Current date
     * @return ZombieInfo with analysis and suggestion
     */
    fun analyzeZombie(task: Task, taskText: String, today: LocalDate = LocalDate.now()): ZombieInfo {
        val daysSince = calculateDaysSinceCreation(task, today)
        val suggestion = suggestZombieAction(task, taskText, daysSince)
        val reason = buildSuggestionReason(task, taskText, daysSince, suggestion)

        return ZombieInfo(
            migrationCount = task.migrationCount,
            originalDate = task.originalDate,
            daysSinceCreation = daysSince,
            suggestion = suggestion,
            suggestionReason = reason
        )
    }

    /**
     * Calculate days since task was originally created.
     */
    private fun calculateDaysSinceCreation(task: Task, today: LocalDate): Int {
        val originalDate = task.originalDate?.let {
            try { LocalDate.parse(it, dateFormatter) } catch (e: Exception) { null }
        } ?: try {
            LocalDate.parse(task.dayDate, dateFormatter)
        } catch (e: Exception) {
            return 0
        }

        return ChronoUnit.DAYS.between(originalDate, today).toInt().coerceAtLeast(0)
    }

    /**
     * Suggest an action for a zombie task based on its characteristics.
     */
    private fun suggestZombieAction(task: Task, taskText: String, daysSince: Int): ZombieSuggestion {
        // Old + low priority = suggest dropping
        if (daysSince > DROP_AGE_DAYS && task.priority.isEmpty()) {
            return ZombieSuggestion.DROP
        }

        // High priority = schedule immediately
        if (task.priority == "A") {
            return ZombieSuggestion.SCHEDULE_TODAY
        }

        // Long text = might be too complex
        if (taskText.length > LONG_TASK_THRESHOLD) {
            return ZombieSuggestion.BREAK_DOWN
        }

        // Medium age + low priority = might delegate
        if (daysSince > 7 && task.priority.isEmpty()) {
            return ZombieSuggestion.DELEGATE
        }

        // Very high migration count = needs commitment
        if (task.migrationCount >= 5) {
            return ZombieSuggestion.COMMIT_DATE
        }

        // Default: break it down
        return ZombieSuggestion.BREAK_DOWN
    }

    /**
     * Build human-readable reason for the suggestion.
     */
    private fun buildSuggestionReason(
        task: Task,
        taskText: String,
        daysSince: Int,
        suggestion: ZombieSuggestion
    ): String {
        return when (suggestion) {
            ZombieSuggestion.DROP -> {
                uiText(R.string.message_this_task_is_days_old_with_no_priority, daysSince) +
                uiText(R.string.message_it_may_no_longer_be_relevant)
            }
            ZombieSuggestion.SCHEDULE_TODAY -> {
                uiText(R.string.message_this_is_a_priority_a_task_that_s, task.migrationCount) +
                uiText(R.string.message_blocking_time_today_will_help_you_tackle_it)
            }
            ZombieSuggestion.BREAK_DOWN -> {
                if (taskText.length > LONG_TASK_THRESHOLD) {
                    uiText(R.string.message_this_task_seems_complex_breaking_it_into_smaller) +
                    uiText(R.string.message_often_makes_it_easier_to_start)
                } else {
                    uiText(R.string.message_this_task_has_been_moved_times, task.migrationCount) +
                    uiText(R.string.message_breaking_it_down_might_reveal_what_s_blocking)
                }
            }
            ZombieSuggestion.DELEGATE -> {
                uiText(R.string.message_this_task_has_been_lingering_for_days, daysSince) +
                uiText(R.string.message_consider_if_someone_else_could_handle_it)
            }
            ZombieSuggestion.COMMIT_DATE -> {
                uiText(R.string.message_you_ve_moved_this_task_times, task.migrationCount) +
                uiText(R.string.message_pick_a_specific_date_and_commit_to_completing)
            }
        }
    }

    /**
     * Get urgency level based on migration count and age.
     */
    fun getZombieUrgency(task: Task, today: LocalDate): ZombieUrgency {
        val daysSince = calculateDaysSinceCreation(task, today)

        return when {
            task.priority == "A" || daysSince > 30 -> ZombieUrgency.CRITICAL
            task.migrationCount >= 5 || daysSince > 14 -> ZombieUrgency.HIGH
            task.migrationCount >= 4 || daysSince > 7 -> ZombieUrgency.MEDIUM
            else -> ZombieUrgency.LOW
        }
    }

    /**
     * Get summary of zombie situation for prompt building.
     */
    fun getZombieSummary(zombies: List<Task>, today: LocalDate): String {
        if (zombies.isEmpty()) return uiText(R.string.message_no_zombie_tasks_detected)

        val criticalCount = zombies.count { getZombieUrgency(it, today) == ZombieUrgency.CRITICAL }
        val highCount = zombies.count { getZombieUrgency(it, today) == ZombieUrgency.HIGH }

        return buildString {
            append(uiText(R.string.message_zombie_task_s_detected, zombies.size))
            if (criticalCount > 0) append(uiText(R.string.label_critical, criticalCount))
            else if (highCount > 0) append(uiText(R.string.label_high_priority, highCount))
            append(uiText(R.string.message_these_have_been_moved_3_times_and_need))
        }
    }

    /**
     * Urgency level for zombie tasks.
     */
    enum class ZombieUrgency {
        CRITICAL,  // Priority A or very old
        HIGH,      // Moved 5+ times or 2+ weeks old
        MEDIUM,    // Moved 4 times or 1+ week old
        LOW        // Minimum zombie threshold
    }
}
