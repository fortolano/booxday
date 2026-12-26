package com.boox.day.sync

import android.content.Context
import androidx.room.withTransaction
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.LocalEventRepository
import com.boox.day.data.db.SyncStatus
import com.boox.day.data.model.ProviderId
import com.boox.day.data.model.timedEventLastDay
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * LocalEventService - Unified event operations for standalone and hybrid modes.
 *
 * This is an ORCHESTRATION LAYER that:
 * - STANDALONE mode: Direct CRUD on LocalEventRepository (no Google API)
 * - HYBRID mode: Delegates to CalendarSyncManager for Google API, updates LocalEventRepository
 *
 * Design principle: NO DUPLICATE FUNCTIONALITY
 * - Google API operations are delegated to CalendarSyncManager
 * - This service adds sync status tracking and mode-aware routing
 */
class LocalEventService(
    private val context: Context,
    private val localEventRepository: LocalEventRepository,
    private val calendarSyncManager: CalendarSyncManager,
    private val multiAccountSyncManager: MultiAccountSyncManager,
    private val authManager: GoogleAuthManager
) {
    companion object {
        private const val TAG = "LocalEventService"
    }

    private val createAttempts by lazy { QueuedCreateAttempts(context) }

    // ========== Mode Detection ==========

    /**
     * Get current sync mode from settings: the saved ones when no screen has loaded them. The
     * offline-change push runs from SyncWorker, often with BooxDay closed; with the in-memory
     * defaults (Private Mode) it skipped every change until BooxDay was opened (plan step 3.7).
     */
    private fun getSyncMode(): AppSettings.SyncMode {
        return workerAppSettings(context).syncMode
    }

    /**
     * Check if we're in hybrid mode AND signed in to Google.
     */
    private fun isHybridModeActive(): Boolean {
        return getSyncMode() == AppSettings.SyncMode.HYBRID && authManager.isSignedIn()
    }

    /**
     * Check if sync is enabled by default for new events.
     */
    private fun isDefaultSyncEnabled(): Boolean {
        return GlobalAppSettings.current.defaultSyncEnabled && isHybridModeActive()
    }

    // ========== CREATE ==========

    /**
     * Create a new event.
     *
     * STANDALONE mode: Create locally with LOCAL_ONLY status
     * HYBRID mode (sync enabled): Create on Google first, then store locally as SYNCED
     * HYBRID mode (sync disabled): Create locally with LOCAL_ONLY status
     *
     * @param title Event title
     * @param dayId Date in "yyyy-MM-dd" format
     * @param startTime Start time in epoch millis
     * @param endTime End time in epoch millis (null for open-ended)
     * @param isAllDay True if all-day event
     * @param location Optional location
     * @param description Optional description
     * @param syncEnabled Whether to sync this event to Google (only in HYBRID mode)
     * @return Created LocalEvent or null on failure
     */
    suspend fun createEvent(
        title: String,
        dayId: String,
        startTime: Long,
        endTime: Long? = null,
        isAllDay: Boolean = false,
        location: String? = null,
        description: String? = null,
        syncEnabled: Boolean = isDefaultSyncEnabled()
    ): LocalEventResult<LocalEvent> = withContext(Dispatchers.IO) {
        Log.d(TAG, "CREATE: title=$title, dayId=$dayId, syncEnabled=$syncEnabled, mode=${getSyncMode()}")

        // Build the local event
        val now = System.currentTimeMillis()
        // Calculate endDayId for multi-day event support
        val endDayId = if (endTime != null) {
            val endDate = java.time.Instant.ofEpochMilli(endTime).atZone(ZoneId.systemDefault()).toLocalDate()
            val startDate = LocalDate.parse(dayId)
            // Timed: the same rule as sync, so an event ending at midnight stays on one day (Oct 2026)
            val inclusiveEnd = if (isAllDay) endDate.minusDays(1) else timedEventLastDay(startTime, endTime)
            val finalEnd = if (inclusiveEnd.isBefore(startDate)) startDate else inclusiveEnd
            finalEnd.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE)
        } else {
            dayId
        }
        val localEvent = LocalEvent(
            title = title,
            dayId = dayId,
            endDayId = endDayId,
            startTime = startTime,
            endTime = endTime,
            isAllDay = isAllDay,
            location = location,
            description = description,
            syncEnabled = syncEnabled && isHybridModeActive(),
            syncStatus = if (syncEnabled && isHybridModeActive()) SyncStatus.PENDING_CREATE else SyncStatus.LOCAL_ONLY,
            createdAt = now,
            updatedAt = now
        )

        // STANDALONE mode or sync disabled: Just create locally
        if (!syncEnabled || !isHybridModeActive()) {
            val created = localEventRepository.createEvent(localEvent)
            Log.i(TAG, "CREATE: Local-only event created: ${created.id}")
            return@withContext LocalEventResult.Success(created)
        }

        // HYBRID mode with sync enabled: Try to create on Google first
        val defaultCalendarId = authManager.getDefaultCalendarId()
        if (defaultCalendarId == null) {
            // No default calendar set, create locally as pending
            val created = localEventRepository.createEvent(localEvent)
            Log.w(TAG, "CREATE: No default calendar, created as PENDING_CREATE: ${created.id}")
            return@withContext LocalEventResult.Success(created)
        }

        // Extract time components for NewEventData
        val startDateTime = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(startTime),
            ZoneId.systemDefault()
        )
        val endDateTime = endTime?.let {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val newEventData = NewEventData(
            calendarId = defaultCalendarId,
            title = title,
            date = dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = isAllDay,
            location = location,
            description = description
        )

        // Delegate to CalendarSyncManager for Google API call
        when (val result = calendarSyncManager.createEvent(newEventData)) {
            is EventOperationResult.Success -> {
                // Google creation succeeded - store locally as SYNCED
                val calendarEvent = result.data
                val syncedLocalEvent = localEvent.copy(
                    syncStatus = SyncStatus.SYNCED,
                    googleEventId = calendarEvent.id,
                    googleCalendarId = calendarEvent.calendarId,
                    googleCalendarName = calendarEvent.calendarName,
                    lastSyncedAt = now,
                    colorHex = calendarEvent.colorHex,
                    isReadOnly = calendarEvent.isReadOnly
                )
                val created = localEventRepository.createEvent(syncedLocalEvent)
                Log.i(TAG, "CREATE: Synced event created: ${created.id} -> Google: ${calendarEvent.id}")
                LocalEventResult.Success(created)
            }

            is EventOperationResult.NoNetwork -> {
                // Offline - create locally as pending
                val created = localEventRepository.createEvent(localEvent)
                Log.w(TAG, "CREATE: Offline, created as PENDING_CREATE: ${created.id}")
                LocalEventResult.Success(created)
            }

            is EventOperationResult.NotSignedIn -> {
                // Not signed in - create as local only
                val localOnlyEvent = localEvent.copy(
                    syncEnabled = false,
                    syncStatus = SyncStatus.LOCAL_ONLY
                )
                val created = localEventRepository.createEvent(localOnlyEvent)
                Log.w(TAG, "CREATE: Not signed in, created as LOCAL_ONLY: ${created.id}")
                LocalEventResult.Success(created)
            }

            is EventOperationResult.PermissionDenied -> {
                Log.e(TAG, "CREATE: Permission denied for calendar")
                LocalEventResult.Error(uiText(R.string.message_permission_denied_for_this_calendar))
            }

            is EventOperationResult.Error -> {
                // Other error - create locally as pending for retry
                val created = localEventRepository.createEvent(localEvent)
                Log.e(TAG, "CREATE: Google error, created as PENDING_CREATE: ${created.id}")
                LocalEventResult.Success(created)
            }
        }
    }

    // ========== READ ==========

    /**
     * Get events for a specific date.
     * Returns from LocalEventRepository (source of truth).
     */
    suspend fun getEventsForDay(dayId: String): List<LocalEvent> {
        return localEventRepository.getEventsForDay(dayId)
    }

    /**
     * Observe events for a specific date (reactive).
     */
    fun observeEventsForDay(dayId: String): Flow<List<LocalEvent>> {
        return localEventRepository.observeEventsForDay(dayId)
    }

    /**
     * Get a single event by ID.
     */
    suspend fun getEventById(id: String): LocalEvent? {
        return localEventRepository.getEventById(id)
    }

    /**
     * Get events for a date range.
     */
    suspend fun getEventsForRange(startDate: LocalDate, endDate: LocalDate): List<LocalEvent> {
        return localEventRepository.getEventsForRange(startDate, endDate)
    }

    /**
     * Get dates with events for a month (for calendar badges).
     */
    suspend fun getDatesWithEventsForMonth(yearMonth: String): Set<String> {
        return localEventRepository.getDatesWithEventsForMonth(yearMonth)
    }

    // ========== UPDATE ==========

    /**
     * Update an existing event.
     *
     * STANDALONE mode: Update locally only
     * HYBRID mode (synced event): Update on Google first, then update locally
     * HYBRID mode (local-only event): Update locally only
     *
     * @param event The event to update (with new values)
     * @return Updated LocalEvent or error
     */
    suspend fun updateEvent(event: LocalEvent): LocalEventResult<LocalEvent> = withContext(Dispatchers.IO) {
        Log.d(TAG, "UPDATE: id=${event.id}, syncEnabled=${event.syncEnabled}, status=${event.syncStatus}")

        // If not synced or not in hybrid mode, just update locally
        if (!event.syncEnabled || !isHybridModeActive() || event.googleEventId == null) {
            val updated = localEventRepository.updateEvent(event)
            Log.i(TAG, "UPDATE: Local-only update: ${updated.id}")
            return@withContext LocalEventResult.Success(updated)
        }

        // HYBRID mode with synced event: Update on Google first
        val calendarId = event.googleCalendarId ?: authManager.getDefaultCalendarId()
        if (calendarId == null) {
            // No calendar ID - update locally as pending
            val pendingEvent = event.copy(syncStatus = SyncStatus.PENDING_UPDATE)
            val updated = localEventRepository.updateEvent(pendingEvent)
            Log.w(TAG, "UPDATE: No calendar ID, marked as PENDING_UPDATE: ${updated.id}")
            return@withContext LocalEventResult.Success(updated)
        }

        // Extract time components
        val startDateTime = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(event.startTime),
            ZoneId.systemDefault()
        )
        val endDateTime = event.endTime?.let {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val updateData = UpdateEventData(
            eventId = event.googleEventId!!,
            calendarId = calendarId,
            title = event.title,
            date = event.dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = event.isAllDay,
            location = event.location,
            description = event.description
        )

        // Delegate to CalendarSyncManager
        when (val result = calendarSyncManager.updateEvent(updateData)) {
            is EventOperationResult.Success -> {
                val now = System.currentTimeMillis()
                val syncedEvent = event.copy(
                    syncStatus = SyncStatus.SYNCED,
                    lastSyncedAt = now,
                    updatedAt = now
                )
                val updated = localEventRepository.updateEvent(syncedEvent)
                Log.i(TAG, "UPDATE: Synced update: ${updated.id}")
                LocalEventResult.Success(updated)
            }

            is EventOperationResult.NoNetwork -> {
                // Offline - mark as pending update
                val pendingEvent = event.copy(syncStatus = SyncStatus.PENDING_UPDATE)
                val updated = localEventRepository.updateEvent(pendingEvent)
                Log.w(TAG, "UPDATE: Offline, marked as PENDING_UPDATE: ${updated.id}")
                LocalEventResult.Success(updated)
            }

            is EventOperationResult.NotSignedIn -> {
                // Convert to local-only
                val localOnlyEvent = event.copy(
                    syncEnabled = false,
                    syncStatus = SyncStatus.LOCAL_ONLY
                )
                val updated = localEventRepository.updateEvent(localOnlyEvent)
                Log.w(TAG, "UPDATE: Not signed in, converted to LOCAL_ONLY: ${updated.id}")
                LocalEventResult.Success(updated)
            }

            is EventOperationResult.PermissionDenied -> {
                Log.e(TAG, "UPDATE: Permission denied")
                LocalEventResult.Error(uiText(R.string.message_permission_denied_for_this_calendar))
            }

            is EventOperationResult.Error -> {
                // Error - mark as pending for retry
                val pendingEvent = event.copy(syncStatus = SyncStatus.PENDING_UPDATE)
                val updated = localEventRepository.updateEvent(pendingEvent)
                Log.e(TAG, "UPDATE: Google error, marked as PENDING_UPDATE: ${updated.id}")
                LocalEventResult.Success(updated)
            }
        }
    }

    // ========== DELETE ==========

    /**
     * Delete an event.
     *
     * STANDALONE mode: Delete locally only
     * HYBRID mode (synced event): Delete from Google first, then delete locally
     * HYBRID mode (local-only event): Delete locally only
     *
     * @param event The event to delete
     * @return Success or error
     */
    suspend fun deleteEvent(event: LocalEvent): LocalEventResult<Unit> = withContext(Dispatchers.IO) {
        Log.d(TAG, "DELETE: id=${event.id}, syncEnabled=${event.syncEnabled}, googleEventId=${event.googleEventId}")

        // If not synced or not in hybrid mode, just delete locally
        if (!event.syncEnabled || !isHybridModeActive() || event.googleEventId == null) {
            localEventRepository.deleteEvent(event)
            Log.i(TAG, "DELETE: Local-only delete: ${event.id}")
            return@withContext LocalEventResult.Success(Unit)
        }

        // HYBRID mode with synced event: Delete from Google first
        val calendarId = event.googleCalendarId ?: authManager.getDefaultCalendarId()
        if (calendarId == null) {
            // No calendar ID - mark as pending delete
            localEventRepository.deleteEvent(event) // This marks as PENDING_DELETE for synced events
            Log.w(TAG, "DELETE: No calendar ID, marked as PENDING_DELETE: ${event.id}")
            return@withContext LocalEventResult.Success(Unit)
        }

        // Delegate to CalendarSyncManager
        when (val result = calendarSyncManager.deleteEvent(event.googleEventId!!, calendarId)) {
            is EventOperationResult.Success -> {
                // Google deletion succeeded - delete locally permanently
                localEventRepository.permanentlyDelete(event.id)
                Log.i(TAG, "DELETE: Synced delete: ${event.id}")
                LocalEventResult.Success(Unit)
            }

            is EventOperationResult.NoNetwork -> {
                // Offline - mark as pending delete
                localEventRepository.deleteEvent(event)
                Log.w(TAG, "DELETE: Offline, marked as PENDING_DELETE: ${event.id}")
                LocalEventResult.Success(Unit)
            }

            is EventOperationResult.NotSignedIn -> {
                // Not signed in - delete locally only
                localEventRepository.permanentlyDelete(event.id)
                Log.w(TAG, "DELETE: Not signed in, deleted locally: ${event.id}")
                LocalEventResult.Success(Unit)
            }

            is EventOperationResult.PermissionDenied -> {
                Log.e(TAG, "DELETE: Permission denied")
                LocalEventResult.Error(uiText(R.string.message_permission_denied_for_this_calendar))
            }

            is EventOperationResult.Error -> {
                // Error - mark as pending for retry
                localEventRepository.deleteEvent(event)
                Log.e(TAG, "DELETE: Google error, marked as PENDING_DELETE: ${event.id}")
                LocalEventResult.Success(Unit)
            }
        }
    }

    // ========== SYNC OPERATIONS ==========

    /**
     * Sync pending changes to cloud providers.
     * Called periodically or on-demand when network is available.
     *
     * @return Sync result with counts
     */
    suspend fun syncPendingChanges(): SyncPendingResult = withContext(Dispatchers.IO) {
        if (getSyncMode() != AppSettings.SyncMode.HYBRID) {
            Log.d(TAG, "SYNC_PENDING: Not in hybrid mode, skipping")
            return@withContext SyncPendingResult(0, 0, 0, emptyList())
        }

        if (!multiAccountSyncManager.hasAnyAccounts()) {
            Log.d(TAG, "SYNC_PENDING: No connected accounts, skipping")
            return@withContext SyncPendingResult(0, 0, 0, emptyList())
        }

        val pendingEvents = localEventRepository.getPendingSyncEvents()
        Log.d(TAG, "SYNC_PENDING: Found ${pendingEvents.size} pending events")

        val legacyCutoff = LegacyPendingUpdates.cutoff(context)
        val waitingForConfirmation = pendingEvents.any { LegacyPendingUpdates.needsConfirmation(it, legacyCutoff) }

        var created = 0
        var updated = 0
        var deleted = 0
        val errors = mutableListOf<String>()

        for (pending in pendingEvents) {
            // An earlier request may have taken time. Send the current version, if still pending.
            val event = localEventRepository.getEventById(pending.id) ?: continue
            if (!event.syncEnabled || !event.hasPendingChanges()) continue
            val target = pendingPushTarget(event)
            val correctAccount = when (target) {
                is PendingPushTarget.Provider -> {
                    val account = multiAccountSyncManager.getAccountById(target.accountId)
                    account != null && account.providerId == target.providerId &&
                        (event.accountEmail.isNullOrBlank() || event.accountEmail.equals(account.email, ignoreCase = true))
                }
                PendingPushTarget.LegacyGoogle -> event.accountEmail.isNullOrBlank() ||
                    event.accountEmail.equals(authManager.getUserEmail(), ignoreCase = true)
                is PendingPushTarget.Nowhere -> true // Report the routing error below.
            }
            if (!correctAccount) {
                errors.add("Waiting for the original calendar account")
                continue
            }

            when (event.syncStatus) {
                SyncStatus.PENDING_CREATE -> {
                    if (!supportsQueuedCreate(target, event.id)) {
                        errors.add("This event is still waiting because it has no safe retry ID.")
                        continue
                    }
                    val result = localEventRepository.withQueuedCreate(event) {
                        if (target !is PendingPushTarget.Nowhere && !createAttempts.record(event)) {
                            return@withQueuedCreate LocalEventResult.Error(uiText(R.string.message_could_not_save_the_details_needed_to_retry))
                        }
                        when (target) {
                            is PendingPushTarget.Provider -> pushCreateToProvider(event, target.providerId, target.accountId)
                            PendingPushTarget.LegacyGoogle -> pushCreateToGoogle(event)
                            is PendingPushTarget.Nowhere -> LocalEventResult.Error(target.reason)
                        }
                    } ?: continue
                    if (result is LocalEventResult.Success) created++
                    else if (result is LocalEventResult.Error) errors.add("Create ${event.title}: ${result.message}")
                }

                SyncStatus.PENDING_UPDATE -> {
                    if (LegacyPendingUpdates.needsConfirmation(event, legacyCutoff)) {
                        // Do not overwrite a later remote edit or silently drop a real local edit.
                        // A matching pull resolves this. Saving the event again is a new edit.
                        errors.add("An older edit is still waiting. Sync calendars or reopen and save the event.")
                        continue
                    }
                    val result = when (target) {
                        is PendingPushTarget.Provider -> pushUpdateToProvider(event, target.providerId, target.accountId)
                        PendingPushTarget.LegacyGoogle -> pushUpdateToGoogle(event)
                        is PendingPushTarget.Nowhere -> LocalEventResult.Error(target.reason)
                    }
                    if (result is LocalEventResult.Success) updated++
                    else if (result is LocalEventResult.Error) errors.add("Update ${event.title}: ${result.message}")
                }

                SyncStatus.PENDING_DELETE -> {
                    val result = when (target) {
                        is PendingPushTarget.Provider -> pushDeleteToProvider(event, target.providerId, target.accountId)
                        PendingPushTarget.LegacyGoogle -> pushDeleteToGoogle(event)
                        is PendingPushTarget.Nowhere -> LocalEventResult.Error(target.reason)
                    }
                    if (result is LocalEventResult.Success) deleted++
                    else if (result is LocalEventResult.Error) errors.add("Delete ${event.title}: ${result.message}")
                }

                else -> { /* Not pending, skip */ }
            }
        }

        if (legacyCutoff > 0 && !waitingForConfirmation) LegacyPendingUpdates.finish(context)
        Log.i(TAG, "SYNC_PENDING: Complete - created=$created, updated=$updated, deleted=$deleted, errors=${errors.size}")
        SyncPendingResult(created, updated, deleted, errors)
    }

    private suspend fun confirmProviderWrite(
        event: LocalEvent,
        providerId: ProviderId,
        accountId: String,
        cloudEvent: CalendarEvent
    ): LocalEventResult<LocalEvent> {
        val now = System.currentTimeMillis()
        val isGoogle = providerId == ProviderId.GOOGLE
        val syncedEvent = event.copy(
            providerId = providerId.key,
            accountId = accountId,
            accountEmail = cloudEvent.accountEmail.takeIf { it.isNotBlank() } ?: event.accountEmail,
            providerEventId = cloudEvent.id,
            providerCalendarId = cloudEvent.calendarId,
            providerCalendarName = cloudEvent.calendarName,
            googleEventId = if (isGoogle) cloudEvent.id else null,
            googleCalendarId = if (isGoogle) cloudEvent.calendarId else null,
            googleCalendarName = if (isGoogle) cloudEvent.calendarName else null,
            syncEnabled = true,
            syncStatus = SyncStatus.SYNCED,
            lastSyncedAt = now,
            updatedAt = now
        )
        return confirmWrite(event, syncedEvent, cloudEvent)
    }

    private suspend fun confirmWrite(
        sent: LocalEvent,
        confirmed: LocalEvent,
        remote: CalendarEvent
    ): LocalEventResult<LocalEvent> {
        val creating = sent.syncStatus == SyncStatus.PENDING_CREATE
        val acknowledged = if (creating && createAttempts.returnedEarlierVersion(sent, remote)) {
            confirmed.copy(syncStatus = SyncStatus.PENDING_UPDATE)
        } else confirmed
        val saved = localEventRepository.confirmQueuedWrite(sent, acknowledged, remote)
            ?: return LocalEventResult.Error(uiText(R.string.message_event_changed_while_sending))
        if (creating) createAttempts.clear(sent)
        if (saved.syncStatus == SyncStatus.PENDING_UPDATE || saved.syncStatus == SyncStatus.PENDING_DELETE) {
            // An edit or delete during a create now has a server id.
            SyncScheduler(context).requestPendingPush()
        }
        return LocalEventResult.Success(saved)
    }

    private suspend fun confirmDelete(sent: LocalEvent): LocalEventResult<Unit> =
        if (localEventRepository.deleteIfUnchanged(sent)) LocalEventResult.Success(Unit)
        else LocalEventResult.Error(uiText(R.string.message_event_changed_while_sending))

    /**
     * Push a PENDING_CREATE event to its provider (Google or Outlook).
     */
    private suspend fun pushCreateToProvider(
        event: LocalEvent,
        providerId: ProviderId,
        accountId: String
    ): LocalEventResult<LocalEvent> {
        val calendarId = event.providerCalendarId ?: event.googleCalendarId
        val startDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(event.startTime), ZoneId.systemDefault())
        val endDateTime = event.endTime?.let {
            LocalDateTime.ofInstant(Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val newEventData = NewEventData(
            calendarId = calendarId ?: "",
            title = event.title,
            date = event.dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = event.isAllDay,
            location = event.location,
            description = event.description,
            attendees = event.attendees,
            syncEnabled = true,
            // The same for every try, so a try whose answer was lost isn't made twice (CalDAV)
            clientId = event.id
        )

        val result = multiAccountSyncManager.createEvent(
            accountId = accountId,
            calendarId = calendarId?.ifBlank { null },
            event = newEventData
        )

        if (result.isFailure) {
            return LocalEventResult.Error(result.exceptionOrNull()?.message ?: uiText(R.string.label_create_failed))
        }

        return confirmProviderWrite(event, providerId, accountId, result.getOrThrow())
    }

    /**
     * Push a PENDING_UPDATE event to its provider (Google or Outlook).
     */
    private suspend fun pushUpdateToProvider(
        event: LocalEvent,
        providerId: ProviderId,
        accountId: String
    ): LocalEventResult<LocalEvent> {
        val eventId = event.providerEventId ?: event.googleEventId
            ?: return LocalEventResult.Error(uiText(R.string.message_no_provider_event_id))
        val calendarId = event.providerCalendarId ?: event.googleCalendarId
            ?: return LocalEventResult.Error(uiText(R.string.message_no_calendar_id_for_sync))

        val startDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(event.startTime), ZoneId.systemDefault())
        val endDateTime = event.endTime?.let {
            LocalDateTime.ofInstant(Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val updateData = UpdateEventData(
            eventId = eventId,
            calendarId = calendarId,
            title = event.title,
            date = event.dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = event.isAllDay,
            location = event.location,
            description = event.description,
            attendees = event.attendees,
            syncEnabled = true,
            endDate = event.endDayId
        )

        val result = multiAccountSyncManager.updateEvent(
            accountId = accountId,
            calendarId = calendarId,
            eventId = eventId,
            event = updateData
        )

        if (result.isFailure) {
            // Deleted on its service meanwhile: the delete wins, the waiting edit goes (Nov 2026)
            if (isGoneOnService(result.exceptionOrNull())) {
                if (!localEventRepository.deleteIfUnchanged(event)) {
                    return LocalEventResult.Error(uiText(R.string.message_event_changed_while_sending))
                }
                Log.i(TAG, "SYNC_PENDING: ${event.id} was deleted on its service; the waiting edit is dropped")
                return LocalEventResult.Success(event)
            }
            return LocalEventResult.Error(result.exceptionOrNull()?.message ?: uiText(R.string.label_update_failed))
        }

        return confirmProviderWrite(event, providerId, accountId, result.getOrThrow())
    }

    /**
     * Push a PENDING_DELETE event to its provider (Google or Outlook).
     */
    private suspend fun pushDeleteToProvider(
        event: LocalEvent,
        providerId: ProviderId,
        accountId: String
    ): LocalEventResult<Unit> {
        val eventId = event.providerEventId ?: event.googleEventId ?: return confirmDelete(event)
        val calendarId = event.providerCalendarId ?: event.googleCalendarId
            ?: return LocalEventResult.Error(uiText(R.string.message_no_calendar_id_for_sync))

        val result = multiAccountSyncManager.deleteEvent(
            accountId = accountId,
            calendarId = calendarId,
            eventId = eventId
        )

        return if (result.isSuccess || isGoneOnService(result.exceptionOrNull())) {
            confirmDelete(event)
        } else {
            LocalEventResult.Error(uiText(R.string.label_delete_failed, providerId.displayName, result.exceptionOrNull()?.message ?: uiText(R.string.label_unknown_error)))
        }
    }

    /**
     * Push a PENDING_CREATE event to Google.
     */
    private suspend fun pushCreateToGoogle(event: LocalEvent): LocalEventResult<LocalEvent> {
        val calendarId = event.googleCalendarId ?: authManager.getDefaultCalendarId()
            ?: return LocalEventResult.Error(uiText(R.string.message_no_calendar_id_for_sync))

        val startDateTime = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(event.startTime),
            ZoneId.systemDefault()
        )
        val endDateTime = event.endTime?.let {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val newEventData = NewEventData(
            calendarId = calendarId,
            title = event.title,
            date = event.dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = event.isAllDay,
            location = event.location,
            description = event.description,
            // The same for every try, so a try whose answer was lost isn't made twice
            clientId = event.id
        )

        return when (val result = calendarSyncManager.createEvent(newEventData)) {
            is EventOperationResult.Success -> {
                val now = System.currentTimeMillis()
                val syncedEvent = event.copy(
                    syncStatus = SyncStatus.SYNCED,
                    googleEventId = result.data.id,
                    googleCalendarId = result.data.calendarId,
                    googleCalendarName = result.data.calendarName,
                    lastSyncedAt = now,
                    updatedAt = now
                )
                confirmWrite(event, syncedEvent, result.data)
            }
            is EventOperationResult.NoNetwork -> LocalEventResult.Error(uiText(R.string.label_no_network))
            is EventOperationResult.NotSignedIn -> LocalEventResult.Error(uiText(R.string.message_not_signed_in))
            is EventOperationResult.PermissionDenied -> LocalEventResult.Error(uiText(R.string.label_permission_denied_2))
            is EventOperationResult.Error -> LocalEventResult.Error(result.message)
        }
    }

    /**
     * Push a PENDING_UPDATE event to Google.
     */
    private suspend fun pushUpdateToGoogle(event: LocalEvent): LocalEventResult<LocalEvent> {
        val googleEventId = event.googleEventId ?: return LocalEventResult.Error(uiText(R.string.message_no_google_event_id))
        val calendarId = event.googleCalendarId ?: authManager.getDefaultCalendarId()
            ?: return LocalEventResult.Error(uiText(R.string.message_no_calendar_id_for_sync))

        val startDateTime = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(event.startTime),
            ZoneId.systemDefault()
        )
        val endDateTime = event.endTime?.let {
            LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), ZoneId.systemDefault())
        }

        val updateData = UpdateEventData(
            eventId = googleEventId,
            calendarId = calendarId,
            title = event.title,
            date = event.dayId,
            startTimeHour = startDateTime.hour,
            startTimeMinute = startDateTime.minute,
            endTimeHour = endDateTime?.hour,
            endTimeMinute = endDateTime?.minute,
            isAllDay = event.isAllDay,
            location = event.location,
            description = event.description
        )

        return when (val result = calendarSyncManager.updateEvent(updateData)) {
            is EventOperationResult.Success -> {
                val now = System.currentTimeMillis()
                val syncedEvent = event.copy(
                    syncStatus = SyncStatus.SYNCED,
                    lastSyncedAt = now,
                    updatedAt = now
                )
                confirmWrite(event, syncedEvent, result.data)
            }
            is EventOperationResult.NoNetwork -> LocalEventResult.Error(uiText(R.string.label_no_network))
            is EventOperationResult.NotSignedIn -> LocalEventResult.Error(uiText(R.string.message_not_signed_in))
            is EventOperationResult.PermissionDenied -> LocalEventResult.Error(uiText(R.string.label_permission_denied_2))
            is EventOperationResult.Error -> LocalEventResult.Error(result.message)
        }
    }

    /**
     * Push a PENDING_DELETE event to Google.
     */
    private suspend fun pushDeleteToGoogle(event: LocalEvent): LocalEventResult<Unit> {
        val googleEventId = event.googleEventId ?: return confirmDelete(event)

        val calendarId = event.googleCalendarId ?: authManager.getDefaultCalendarId()
            ?: return LocalEventResult.Error(uiText(R.string.message_no_calendar_id_for_sync))

        return when (val result = calendarSyncManager.deleteEvent(googleEventId, calendarId)) {
            is EventOperationResult.Success -> confirmDelete(event)
            is EventOperationResult.NoNetwork -> LocalEventResult.Error(uiText(R.string.label_no_network))
            is EventOperationResult.NotSignedIn -> LocalEventResult.Error(uiText(R.string.message_not_signed_in))
            is EventOperationResult.PermissionDenied -> LocalEventResult.Error(uiText(R.string.label_permission_denied_2))
            is EventOperationResult.Error -> LocalEventResult.Error(result.message)
        }
    }

    /**
     * Pull events from Google Calendar and merge with local events.
     * Delegates to CalendarSyncManager for the Google API call.
     *
     * @param startDate Start of sync range
     * @param endDate End of sync range
     * @return Sync result
     */
    suspend fun pullFromGoogle(startDate: LocalDate, endDate: LocalDate): SyncResult = withContext(Dispatchers.IO) {
        if (!isHybridModeActive()) {
            Log.d(TAG, "PULL: Not in hybrid mode, skipping")
            return@withContext SyncResult.NotSignedIn(uiText(R.string.message_not_in_hybrid_mode))
        }

        // Delegate to CalendarSyncManager for Google API call
        // Note: Currently CalendarSyncManager updates CalendarEventRepository
        // In future, we'll update this to use LocalEventRepository with converters
        val result = calendarSyncManager.syncEvents(startDate, endDate)

        // TODO: Phase 4 will add proper merging with conflict detection
        // For now, just return the sync result
        result
    }

    // ========== TOGGLE SYNC ==========

    /**
     * Toggle sync for a specific event.
     *
     * @param event The event to toggle
     * @param syncEnabled New sync state
     * @return Updated event
     */
    suspend fun toggleEventSync(event: LocalEvent, syncEnabled: Boolean): LocalEventResult<LocalEvent> = withContext(Dispatchers.IO) {
        if (!isHybridModeActive()) {
            Log.w(TAG, "TOGGLE_SYNC: Not in hybrid mode, cannot enable sync")
            return@withContext LocalEventResult.Error(uiText(R.string.message_sign_in_to_google_to_enable_sync))
        }

        val defaultCalendarId = authManager.getDefaultCalendarId()
        val defaultCalendarName = authManager.getSelectedCalendars().firstOrNull()

        val updated = localEventRepository.toggleEventSync(
            event = event,
            syncEnabled = syncEnabled,
            defaultCalendarId = defaultCalendarId,
            defaultCalendarName = defaultCalendarName
        )

        Log.i(TAG, "TOGGLE_SYNC: Event ${event.id} sync=${syncEnabled}, status=${updated.syncStatus}")
        LocalEventResult.Success(updated)
    }

    // ========== CONFLICT HANDLING ==========

    // Lazy-initialized conflict resolver
    private val conflictResolver by lazy { ConflictResolver(localEventRepository) }

    /**
     * Get all events with unresolved conflicts.
     */
    suspend fun getConflictEvents(): List<LocalEvent> {
        return localEventRepository.getConflictEvents()
    }

    /**
     * Check if there are any unresolved conflicts.
     */
    suspend fun hasConflicts(): Boolean {
        return conflictResolver.hasUnresolvedConflicts()
    }

    /**
     * Resolve a conflict using the specified strategy.
     *
     * @param conflict The conflict info from detectConflict()
     * @param strategy The resolution strategy chosen by user
     * @return Resolution result
     */
    suspend fun resolveConflict(
        conflict: ConflictInfo,
        strategy: ConflictResolutionStrategy
    ): ConflictResolutionResult = withContext(Dispatchers.IO) {
        // Get calendar info for the event
        val calendarId = conflict.localEvent.googleCalendarId ?: authManager.getDefaultCalendarId()
        if (calendarId == null) {
            return@withContext ConflictResolutionResult.Error(uiText(R.string.message_no_calendar_id_available))
        }

        // Get calendar info from sync manager
        val calendars = calendarSyncManager.getAvailableCalendars()
        val calendarInfo = calendars.find { it.id == calendarId }
            ?: GoogleCalendarInfo(
                id = calendarId,
                name = conflict.localEvent.googleCalendarName ?: uiText(R.string.label_unknown),
                isPrimary = false,
                accessRole = "writer",
                isWritable = true
            )

        val result = conflictResolver.resolveConflict(conflict, strategy, calendarInfo)

        // If we chose KEEP_LOCAL, trigger a sync to push changes
        if (result is ConflictResolutionResult.Resolved &&
            strategy == ConflictResolutionStrategy.KEEP_LOCAL) {
            // The event still has PENDING_UPDATE status, will be synced
            Log.d(TAG, "CONFLICT_RESOLVED: KEEP_LOCAL - will push on next sync")
        }

        result
    }

    /**
     * Mark an event as having a conflict for manual resolution.
     */
    suspend fun markEventAsConflict(event: LocalEvent): LocalEvent {
        return conflictResolver.markAsConflict(event)
    }

    // ========== STATISTICS ==========

    /**
     * Get count of events pending sync.
     */
    suspend fun getPendingSyncCount(): Int {
        return localEventRepository.getPendingSyncCount()
    }

    /**
     * Observe count of pending sync events (for UI indicator).
     */
    fun observePendingSyncCount(): Flow<Int> {
        return localEventRepository.observePendingSyncCount()
    }

    /**
     * Check if there are any events.
     */
    suspend fun hasAnyEvents(): Boolean {
        return localEventRepository.hasAnyEvents()
    }
}

// ========== Result Types ==========

/**
 * Result type for LocalEventService operations.
 */
sealed class LocalEventResult<out T> {
    data class Success<T>(val data: T) : LocalEventResult<T>()
    data class Error(val message: String) : LocalEventResult<Nothing>()
}

/**
 * Result of syncing pending changes.
 */
data class SyncPendingResult(
    val created: Int,
    val updated: Int,
    val deleted: Int,
    val errors: List<String>
) {
    val totalSynced: Int get() = created + updated + deleted
    val hasErrors: Boolean get() = errors.isNotEmpty()

    fun toDisplayMessage(): String {
        return when {
            totalSynced == 0 && !hasErrors -> uiText(R.string.message_no_pending_changes)
            hasErrors -> uiText(R.string.label_synced_errors, totalSynced, errors.size)
            else -> uiText(R.string.message_synced_created_updated_deleted, created, updated, deleted)
        }
    }
}

/**
 * A retry may recover the event made by an earlier request. Only send a follow-up edit
 * when that response matches a version we actually attempted, never just because the
 * provider formatted a field differently. Keep only digests, scoped to the local event
 * and its destination, across worker restarts. All access is on the push worker's IO thread.
 */
private class QueuedCreateAttempts(context: Context) {
    private val prefs = context.getSharedPreferences("local_event_service", Context.MODE_PRIVATE)

    fun record(event: LocalEvent): Boolean {
        val key = key(event)
        val sent = prefs.getStringSet(key, emptySet()).orEmpty()
        val version = fingerprint(event.toCalendarEvent())
        return version in sent || prefs.edit().putStringSet(key, sent + version).commit()
    }

    fun returnedEarlierVersion(event: LocalEvent, remote: CalendarEvent): Boolean {
        val versions = prefs.getStringSet(key(event), emptySet()).orEmpty()
        if (versions.size < 2) return false
        val received = fingerprint(remote)
        return received in versions && received != fingerprint(event.toCalendarEvent())
    }

    fun clear(event: LocalEvent) {
        prefs.edit().remove(key(event)).apply()
    }

    private fun key(event: LocalEvent) = "queued_create_" + digest(
        event.id, event.createdAt.toString(), event.providerId, event.accountId.orEmpty(),
        event.accountEmail.orEmpty(), (event.providerCalendarId ?: event.googleCalendarId).orEmpty()
    )

    private fun fingerprint(event: CalendarEvent) = digest(
        event.title, event.dayId, event.endDayId.ifEmpty { event.dayId }, event.isAllDay.toString(),
        if (event.isAllDay) "" else event.startTime.toString(),
        if (event.isAllDay) "" else event.endTime.toString(),
        event.location.orEmpty(), event.description.orEmpty(), event.attendees.orEmpty()
    )

    private fun digest(vararg fields: String): String {
        val text = fields.joinToString("") { "${it.length}:$it" }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return java.util.Base64.getEncoder().encodeToString(hash)
    }
}

/** Queued work must not fall back to a fresh provider-generated id on every attempt. */
internal fun supportsQueuedCreate(target: PendingPushTarget, id: String): Boolean = when (target) {
    PendingPushTarget.LegacyGoogle -> googleEventIdFor(id) != null
    is PendingPushTarget.Provider -> when (target.providerId) {
        ProviderId.GOOGLE -> googleEventIdFor(id) != null
        ProviderId.OUTLOOK -> id.isNotBlank()
        ProviderId.CALDAV -> true // CalDAV already handles its own retry key
    }
    is PendingPushTarget.Nowhere -> true // keep the more specific routing error
}

/**
 * Before the confirmation fix, a provider write could re-queue itself as an edit.
 * Timing only identifies candidates for review. It cannot prove what was sent.
 * Freeze the first upgrade boundary, so another app update cannot capture later edits.
 */
internal object LegacyPendingUpdates {
    private const val PREFS = "local_event_service"
    private const val CLEARED = "old_pending_update_flags_cleared"
    private const val CUTOFF = "old_pending_update_cutoff"

    // LocalEventRepository already kept confirmations SYNCED in the first public source
    // (15 Oct 2026). A newer real edit must not wait for a pull just because it predates
    // installation of a later build, even if its event falls outside the sync window.
    private val fixedBy = Instant.parse("2026-10-15T18:44:53Z").toEpochMilli()

    fun cutoff(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(CLEARED, false)) return 0L
        val saved = prefs.getLong(CUTOFF, 0L)
        if (saved > 0) return minOf(saved, fixedBy)
        val installed = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrNull()?.takeIf { it > 0 } ?: fixedBy
        val boundary = minOf(installed, fixedBy)
        prefs.edit().putLong(CUTOFF, boundary).apply()
        return boundary
    }

    fun finish(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(CLEARED, true).remove(CUTOFF).apply()
    }

    fun needsConfirmation(event: LocalEvent, cutoff: Long): Boolean {
        val syncedAt = event.lastSyncedAt ?: return false
        // CalDAV arrived after this bug was fixed. Its provider can also serve stored ICS.
        return event.providerId != ProviderId.CALDAV.key && cutoff > 0 &&
            event.syncStatus == SyncStatus.PENDING_UPDATE &&
            event.updatedAt < minOf(cutoff, fixedBy) && event.updatedAt - syncedAt in 0..2_000L
    }

    // Only pass real provider responses, before any cached fallback or offline overlay.
    suspend fun confirmFetched(
        context: Context,
        fetched: Collection<CalendarEvent>,
        legacyGoogleEmail: String? = null
    ) {
        if (fetched.isEmpty()) return
        val cutoff = cutoff(context)
        if (cutoff <= 0) return
        val db = AppDatabase.getDatabase(context)
        val dao = db.localEventDao()
        val candidates = dao.getPendingSyncEvents().filter { needsConfirmation(it, cutoff) }
        if (candidates.isEmpty()) return
        val received = fetched.groupBy { it.id }
        val matching = candidates.filter { edit ->
            val target = pendingPushTarget(edit)
            val id = when (target) {
                PendingPushTarget.LegacyGoogle -> edit.googleEventId
                is PendingPushTarget.Provider -> edit.providerEventId ?: edit.googleEventId
                is PendingPushTarget.Nowhere -> null
            }
            !id.isNullOrBlank() && received[id]?.any { matches(edit, target, it, legacyGoogleEmail) } == true
        }
        if (matching.isEmpty()) return
        val repo = LocalEventRepository(context)
        db.withTransaction {
            for (edit in matching) {
                // A user may have edited or deleted it during the fetch.
                if (dao.getById(edit.id) == edit) repo.updateSyncStatus(edit.id, SyncStatus.SYNCED)
            }
        }
    }

    private fun matches(
        edit: LocalEvent,
        target: PendingPushTarget,
        event: CalendarEvent,
        legacyGoogleEmail: String?
    ): Boolean {
        if (event.calendarId.isBlank()) return false
        when (target) {
            PendingPushTarget.LegacyGoogle -> {
                // Older single-account rows have provider LOCAL and only the Google IDs.
                // An alias such as "primary" cannot identify an account across sign-ins.
                if (event.providerId != ProviderId.GOOGLE.key || event.accountId.isNotEmpty() ||
                    !edit.accountId.isNullOrBlank() || edit.googleCalendarId != event.calendarId ||
                    event.calendarId == "primary" ||
                    (!edit.accountEmail.isNullOrBlank() && !edit.accountEmail.equals(legacyGoogleEmail, ignoreCase = true))
                ) return false
            }
            is PendingPushTarget.Provider -> {
                if (target.providerId.key != event.providerId || target.accountId != event.accountId ||
                    (edit.providerCalendarId ?: edit.googleCalendarId) != event.calendarId
                ) return false
                // Graph only returns bodyPreview here. Never treat a preview as proof that
                // a description sent in an Outlook update is the complete remote body.
                if (target.providerId == ProviderId.OUTLOOK && edit.description != null) return false
            }
            is PendingPushTarget.Nowhere -> return false
        }

        // UpdateEventData carries dates (including the last all-day date), times, title,
        // location, description and invitees. It doesn't change recurrence or calendar colour.
        if (edit.title != event.title || edit.dayId != event.dayId || edit.isAllDay != event.isAllDay ||
            edit.endDayId.ifEmpty { edit.dayId } != event.endDayId.ifEmpty { event.dayId } ||
            edit.location.orEmpty() != event.location.orEmpty() ||
            edit.description.orEmpty() != event.description.orEmpty()
        ) return false
        if (!edit.isAllDay && (edit.startTime != event.startTime || edit.endTime != event.endTime)) return false
        val remoteGuests = event.attendees.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return edit.getAttendeesList().sorted() == remoteGuests.sorted()
    }
}

/** Where a pending tablet change of a synced event goes (sync/LocalEventService.syncPendingChanges). */
internal sealed class PendingPushTarget {
    data class Provider(val providerId: ProviderId, val accountId: String) : PendingPushTarget()
    /** Made by the old Google-only path: no provider recorded ("LOCAL" or blank) but syncing. */
    object LegacyGoogle : PendingPushTarget()
    /** Not sent anywhere; it stays pending. */
    data class Nowhere(val reason: String) : PendingPushTarget()
}

/**
 * Oct 2026: an event of a provider this version doesn't know (CalDAV before it is built, or any
 * other key) used to be pushed to Google, the fallback meant only for events of the old Google-only
 * path. Now only those go to Google; an unknown provider's change waits.
 */
internal fun pendingPushTarget(event: LocalEvent): PendingPushTarget {
    val key = event.providerId
    val providerId = ProviderId.fromKeyOrNull(key)
    val accountId = event.accountId?.takeIf { it.isNotBlank() }
    return when {
        providerId != null && accountId != null -> PendingPushTarget.Provider(providerId, accountId)
        accountId != null && (key.isBlank() || key == "LOCAL") -> PendingPushTarget.Nowhere(uiText(R.string.message_missing_calendar_provider))
        providerId == ProviderId.GOOGLE || key.isBlank() || key == "LOCAL" -> PendingPushTarget.LegacyGoogle
        providerId != null -> PendingPushTarget.Nowhere(uiText(R.string.message_missing_account_for, providerId.displayName))
        else -> PendingPushTarget.Nowhere(uiText(R.string.message_its_calendar_s_provider_isn_t_known_to, key))
    }
}

/** A missing account also uses NotFoundException. Only accept evidence from the event service. */
internal fun isGoneOnService(error: Throwable?): Boolean {
    var cause = error
    while (cause != null) {
        if (cause is com.boox.day.sync.caldav.CalDavWriter.EventGone) return true
        if (cause is com.boox.day.sync.outlook.GraphApiException && cause.isNotFound) return true
        if (cause is com.google.api.client.http.HttpResponseException && (cause.statusCode == 404 || cause.statusCode == 410)) return true
        cause = cause.cause.takeIf { it !== cause }
    }
    return false
}
