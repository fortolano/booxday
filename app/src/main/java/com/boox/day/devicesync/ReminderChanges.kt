package com.boox.day.devicesync

import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Task

/** First and last schedules in a pull. No intermediate edits, titles or ink go to WorkManager. */
class ReminderChanges {
    private data class Schedule(val logicalId: String?, val day: String, val time: Long?)
    private data class Change(val before: Schedule?, val after: Schedule?)

    private val tasks = mutableMapOf<String, Change>()
    private val events = mutableMapOf<String, Change>()
    var taskSettingsChanged = false
        private set
    var eventSettingsChanged = false
        private set
    val taskIds: Set<String> get() = tasks.keys
    val eventIds: Set<String> get() = events.keys
    val hasChanges: Boolean get() = taskSettingsChanged || eventSettingsChanged || tasks.isNotEmpty() || events.isNotEmpty()

    private fun MutableMap<String, Change>.record(id: String, before: Schedule?, after: Schedule?) {
        if (before == after) return
        val first = if (containsKey(id)) getValue(id).before else before
        if (first == after) remove(id) else put(id, Change(first, after))
    }

    private fun Task.schedule(): Schedule? {
        val day = dueDay ?: return null
        return if (isCompleted) null else Schedule(syncTaskId, day, reminderMinuteOfDay?.toLong())
    }

    internal fun task(before: Task, after: Task?) {
        tasks.record(before.id, before.schedule(), after?.schedule())
    }

    internal fun event(id: String, before: LocalEvent?, after: LocalEvent?) {
        fun LocalEvent.schedule() = Schedule(id, dayId, startTime)
        events.record(id, before?.schedule(), after?.schedule())
    }

    internal fun settings(before: AppSettings, after: AppSettings) {
        if (before.taskNotificationsEnabled != after.taskNotificationsEnabled ||
            before.defaultTaskReminderHour != after.defaultTaskReminderHour ||
            before.defaultTaskReminderMinute != after.defaultTaskReminderMinute
        ) taskSettingsChanged = true
        if (before.eventNotificationsEnabled != after.eventNotificationsEnabled ||
            before.defaultEventReminderMinutes != after.defaultEventReminderMinutes
        ) eventSettingsChanged = true
    }

    internal fun add(other: ReminderChanges) {
        other.tasks.forEach { (id, change) -> tasks.record(id, change.before, change.after) }
        other.events.forEach { (id, change) -> events.record(id, change.before, change.after) }
        if (other.taskSettingsChanged) taskSettingsChanged = true
        if (other.eventSettingsChanged) eventSettingsChanged = true
    }
}
