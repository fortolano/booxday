package com.boox.day.notifications

import android.content.Context
import com.boox.day.diagnostics.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.KvProxy
import com.boox.day.today.ShownEvents
import kotlinx.coroutines.CancellationException

/**
 * Unique WorkManager worker that performs bulk reminder rescheduling off the broadcast main
 * thread after boot or timezone changes.
 */
class NotificationRescheduleWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "NotifRescheduleWorker"
        const val WORK_NAME = "notification_reschedule"
        const val KEY_REASON = "reason"
        const val REASON_BOOT = "boot"
        const val REASON_TIMEZONE = "timezone"
        /** Tasks, events or reminder settings arrived from another tablet (Multi-Device Sync). */
        const val REASON_SYNC = "sync"

        private const val TASK_IDS = "task_ids"
        private const val EVENT_IDS = "event_ids"
        private const val TASK_SETTINGS = "task_settings"
        private const val EVENT_SETTINGS = "event_settings"

        // Sync repairs are additive. Replacing previous work would drop its changed identities.
        fun enqueueSync(
            context: Context, taskIds: Set<String>, eventIds: Set<String>,
            taskSettingsChanged: Boolean, eventSettingsChanged: Boolean
        ) {
            val manager = WorkManager.getInstance(context.applicationContext)
            fun submit(data: Data.Builder) {
                val request = OneTimeWorkRequestBuilder<NotificationRescheduleWorker>()
                    .setInputData(data.putString(KEY_REASON, REASON_SYNC).build())
                    .build()
                manager.enqueueUniqueWork("$WORK_NAME-sync", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            }
            // Leave room under WorkManager's 10 KiB limit for UTF-8 and array overhead.
            fun submitIds(key: String, ids: Set<String>) {
                val chunk = mutableListOf<String>()
                var size = 0
                for (id in ids) {
                    if (size + id.length + 4 > 2000 && chunk.isNotEmpty()) {
                        submit(Data.Builder().putStringArray(key, chunk.toTypedArray()))
                        size = 0
                        chunk.clear()
                    }
                    chunk.add(id)
                    size += id.length + 4
                }
                if (chunk.isNotEmpty()) submit(Data.Builder().putStringArray(key, chunk.toTypedArray()))
            }
            submitIds(TASK_IDS, taskIds)
            submitIds(EVENT_IDS, eventIds)
            if (taskSettingsChanged || eventSettingsChanged) {
                submit(Data.Builder().putBoolean(TASK_SETTINGS, taskSettingsChanged)
                    .putBoolean(EVENT_SETTINGS, eventSettingsChanged))
            }
        }

        fun enqueue(context: Context, reason: String) {
            val request = OneTimeWorkRequestBuilder<NotificationRescheduleWorker>()
                .setInputData(Data.Builder().putString(KEY_REASON, reason).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }

    override suspend fun doWork(): Result {
        val reason = inputData.getString(KEY_REASON) ?: "unknown"
        return try {
            val tasks = inputData.getStringArray(TASK_IDS)
            val events = inputData.getStringArray(EVENT_IDS)
            val taskSettings = inputData.getBoolean(TASK_SETTINGS, false)
            val eventSettings = inputData.getBoolean(EVENT_SETTINGS, false)
            when {
                tasks != null || events != null -> repairChanged(applicationContext, tasks.orEmpty(), events.orEmpty())
                taskSettings || eventSettings -> reschedule(applicationContext, reason, taskSettings, eventSettings)
                else -> reschedule(applicationContext, reason)
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Reschedule failed ($reason): ${e.javaClass.simpleName}")
            Result.retry()
        }
    }

    internal suspend fun repairChanged(
        context: Context, taskIds: Array<out String>, eventIds: Array<out String>
    ) {
        val settings = KvProxy(context).get(APP_SETTINGS_KEY, AppSettings.serializer()) ?: AppSettings(version = 1)
        val db = AppDatabase.getDatabase(context)
        val tasks = TaskNotificationScheduler(context)
        for (id in taskIds) {
            tasks.cancelTaskAlarm(id)
            if (!settings.taskNotificationsEnabled) continue
            val task = db.taskDao().getById(id) ?: continue
            tasks.scheduleTaskAlarm(task, settings.defaultTaskReminderHour, settings.defaultTaskReminderMinute)
        }
        val events = EventNotificationScheduler(context)
        val now = System.currentTimeMillis()
        for (id in eventIds) {
            events.cancelEventAlarm(id)
            if (!settings.eventNotificationsEnabled) continue
            val event = db.localEventDao().getById(id) ?: continue
            if (event.syncStatus == com.boox.day.data.db.SyncStatus.PENDING_DELETE ||
                event.startTime <= now || event.startTime >= now + 30L * 24 * 60 * 60 * 1000
            ) continue
            if (db.calendarEventDao().getById(event.toCalendarEvent().id) == null) {
                events.scheduleEventAlarm(event, settings.defaultEventReminderMinutes)
            }
        }
    }

    internal suspend fun reschedule(
        context: Context,
        reason: String,
        repairTasks: Boolean = true,
        repairEvents: Boolean = true,
        loadSettings: suspend (Context) -> AppSettings? = {
            KvProxy(it).get(APP_SETTINGS_KEY, AppSettings.serializer())
        }
    ) {
        val app = context.applicationContext
        val settings = loadSettings(app) ?: AppSettings(version = 1)
        val taskScheduler = TaskNotificationScheduler(app)
        val eventScheduler = EventNotificationScheduler(app)
        val db = AppDatabase.getDatabase(app)

        if (repairTasks && settings.taskNotificationsEnabled) {
            taskScheduler.scheduleDailyScan()
            val tasks = db.taskDao().getIncompleteTasWithDueDates()
            var count = 0
            tasks.forEach { task ->
                // A job delayed by the OS may already be due. Let it validate its occurrence
                // against the current row at delivery, since a replacement cannot run in the past.
                if (reason == REASON_SYNC && (reminderAt(task, settings.defaultTaskReminderHour,
                        settings.defaultTaskReminderMinute) ?: 0L) <= System.currentTimeMillis()) return@forEach
                taskScheduler.cancelTaskAlarm(task.id)
                val result = taskScheduler.scheduleTaskAlarm(
                    task,
                    settings.defaultTaskReminderHour,
                    settings.defaultTaskReminderMinute
                )
                if (result is TaskNotificationScheduler.ScheduleResult.ExactAlarm ||
                    result is TaskNotificationScheduler.ScheduleResult.WorkManagerFallback
                ) {
                    count++
                }
            }
            Log.i(TAG, "Rescheduled $count task alarms ($reason)")
        } else if (repairTasks) {
            taskScheduler.cancelDailyScan()
        }

        if (repairEvents && settings.eventNotificationsEnabled) {
            val now = System.currentTimeMillis()
            val thirtyDaysFromNow = now + (30L * 24 * 60 * 60 * 1000L)
            val localEvents = db.localEventDao().getUpcomingEventsBetween(now, thirtyDaysFromNow)
            val calendarEvents = db.calendarEventDao().getUpcomingEventsBetween(now, thirtyDaysFromNow)
            val tabletOnly = ShownEvents.tabletOnly(calendarEvents, localEvents)
            val tabletOnlyIds = tabletOnly.mapTo(HashSet()) { it.id }

            if (eventScheduler.usesQueuedJob()) {
                EventReminderChain.resetWake(app)
            }
            localEvents.forEach { event ->
                if (event.id !in tabletOnlyIds) {
                    eventScheduler.cancelEventAlarm(event.id)
                }
            }

            var count = 0
            tabletOnly.forEach { event ->
                eventScheduler.cancelEventAlarm(event.id)
                val result = eventScheduler.scheduleEventAlarm(event, settings.defaultEventReminderMinutes)
                if (result is EventNotificationScheduler.ScheduleResult.ExactAlarm ||
                    result is EventNotificationScheduler.ScheduleResult.WorkManagerFallback
                ) {
                    count++
                }
            }
            calendarEvents.forEach { event ->
                eventScheduler.cancelEventAlarm(event.id)
                val result = eventScheduler.scheduleCalendarEventAlarm(event, settings.defaultEventReminderMinutes)
                if (result is EventNotificationScheduler.ScheduleResult.ExactAlarm ||
                    result is EventNotificationScheduler.ScheduleResult.WorkManagerFallback
                ) {
                    count++
                }
            }
            Log.i(TAG, "Rescheduled $count event alarms ($reason: ${tabletOnly.size} tablet-only + ${calendarEvents.size} synced)")
        } else if (repairEvents) {
            EventReminderChain.stop(app)
        }
    }
}
