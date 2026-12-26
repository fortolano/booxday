package com.boox.day.sync

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.collectCoveredDayIds
import com.boox.day.data.db.smartLinkFieldsChanged
import com.boox.day.booxnotes.SmartLinkRefreshCoordinator
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.util.DateTime
import com.google.api.services.calendar.Calendar
import com.google.api.services.calendar.model.Event
import com.google.api.services.calendar.model.EventAttendee
import com.google.api.services.calendar.model.EventDateTime
import com.google.api.services.calendar.model.Events
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Date

internal data class CalendarFetchFailure(
    val calendarId: String,
    val errorType: SyncErrorType,
    val message: String,
    /** Kept so a refused token (isGoogleTokenRefused) still reaches the account as "sign in again". */
    val cause: Exception? = null
)

internal fun buildCalendarFetchSyncResult(
    successfulCalendarCount: Int,
    fetchFailures: List<CalendarFetchFailure>,
    newEventsCount: Int,
    updatedEventsCount: Int
): SyncResult {
    val syncedEventCount = newEventsCount + updatedEventsCount
    val notFoundFailures = fetchFailures.filter { it.errorType == SyncErrorType.NOT_FOUND }
    val realFailures = fetchFailures.filter { it.errorType != SyncErrorType.NOT_FOUND }
    val deletedCalendarIds = notFoundFailures.map { it.calendarId }.distinct()

    if (realFailures.isEmpty()) {
        return SyncResult.Success(
            eventCount = syncedEventCount,
            newEvents = newEventsCount,
            updatedEvents = updatedEventsCount,
            deletedCalendarIds = deletedCalendarIds
        )
    }

    if (successfulCalendarCount > 0) {
        return SyncResult.PartialSuccess(
            successCount = syncedEventCount,
            failureCount = realFailures.size,
            errors = realFailures.map { "${it.calendarId}: ${it.message}" }.distinct(),
            deletedCalendarIds = deletedCalendarIds
        )
    }

    if (realFailures.all { it.errorType == SyncErrorType.NETWORK }) {
        return SyncResult.NoNetwork(deletedCalendarIds = deletedCalendarIds)
    }

    val dominantErrorType = realFailures.map { it.errorType }.distinct().singleOrNull() ?: SyncErrorType.UNKNOWN
    val message = when (dominantErrorType) {
        SyncErrorType.AUTHENTICATION -> uiText(R.string.message_authentication_failed_while_fetching_calendars)
        SyncErrorType.PERMISSION -> uiText(R.string.message_permission_denied_while_fetching_calendars)
        SyncErrorType.QUOTA -> uiText(R.string.message_calendar_sync_quota_exceeded)
        SyncErrorType.SERVER -> uiText(R.string.message_google_calendar_server_error)
        SyncErrorType.CLIENT -> uiText(R.string.message_failed_to_fetch_calendars)
        SyncErrorType.NOT_FOUND -> uiText(R.string.message_selected_calendar_no_longer_exists)
        else -> if (realFailures.size > 1) {
            uiText(R.string.message_failed_to_fetch_calendars_2, realFailures.size)
        } else {
            realFailures.firstOrNull()?.message ?: uiText(R.string.message_failed_to_fetch_calendars)
        }
    }

    // The failure's own exception goes with the result: until Oct 2026 it was dropped, so a token
    // Google refused on every calendar reached Calendar Accounts as a generic error, with no Reconnect.
    return SyncResult.Error(
        message = message,
        exception = (realFailures.firstOrNull { it.errorType == dominantErrorType } ?: realFailures.first()).cause,
        errorType = dominantErrorType,
        deletedCalendarIds = deletedCalendarIds
    )
}

/** The event was saved. A separate failure reading the calendar's name or colour cannot undo it. */
internal fun calendarInfoAfterSave(calendarId: String, read: () -> GoogleCalendarInfo): GoogleCalendarInfo =
    try {
        read()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("CalendarSyncManager", "Calendar details unavailable after save: ${e.javaClass.simpleName}")
        GoogleCalendarInfo(
            id = calendarId, name = calendarId, isPrimary = false,
            accessRole = "writer", isWritable = true
        )
    }

/**
 * Calendar Sync Manager for BooxDay
 * Handles Google Calendar API operations including full CRUD:
 * - Create: Add new events to Google Calendar
 * - Read: Sync events from Google Calendar to local cache
 * - Update: Edit existing events on Google Calendar
 * - Delete: Remove events from Google Calendar
 */
class CalendarSyncManager(
    private val context: Context,
    private val authManager: GoogleAuthManager,
    private val eventRepository: CalendarEventRepository
) {
    companion object {
        private const val TAG = "CalendarSyncManager"
        private const val APP_NAME = "BooxDay"
    }

    private val smartLinkRefreshCoordinator by lazy {
        SmartLinkRefreshCoordinator(context.applicationContext, eventRepository = eventRepository)
    }

    private suspend fun refreshSmartLinksForEvents(events: Collection<CalendarEvent>, reason: String) {
        val affectedDates = collectCoveredDayIds(events)
        if (affectedDates.isEmpty()) return
        smartLinkRefreshCoordinator.refreshDates(affectedDates, reason)
    }

    private fun logCalendarFetchSummary(fetchFailures: List<CalendarFetchFailure>, totalCalendars: Int) {
        val networkFailureCount = fetchFailures.count { it.errorType == SyncErrorType.NETWORK }
        if (networkFailureCount == 0) return

        val message = if (networkFailureCount == totalCalendars) {
            uiText(R.string.message_calendar_sync_skipped_no_internet_connection)
        } else {
            uiText(R.string.message_skipped_calendar_s_during_sync_no_internet_connection, networkFailureCount)
        }
        Log.w(TAG, message)
    }

    private suspend fun cleanupDeletedCalendars(
        deletedCalendarIds: List<String>,
        accountId: String,
        selectedCalendars: Set<String>,
        updateLegacySelection: Boolean
    ) {
        val normalizedIds = deletedCalendarIds.distinct()
        if (normalizedIds.isEmpty()) return

        if (updateLegacySelection) {
            val updatedSelection = selectedCalendars - normalizedIds.toSet()
            if (updatedSelection != selectedCalendars) {
                authManager.setSelectedCalendars(updatedSelection)
            }
        }

        normalizedIds.forEach { calendarId ->
            try {
                eventRepository.deleteEventsForCalendar(accountId, calendarId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove cached events for deleted calendar (${e.javaClass.simpleName})")
            }
        }

        Log.w(
            TAG,
            "Auto-removed ${normalizedIds.size} deleted calendar(s)"
        )
    }

    /**
     * Build Google Calendar service with authenticated credential.
     *
     * @param credential Optional per-account credential. If null, falls back to
     *   the legacy single-account credential from GoogleAuthManager.
     */
    private fun getCalendarService(credential: GoogleAccountCredential? = null): Calendar? {
        val cred = credential ?: authManager.getCredential() ?: return null
        return Calendar.Builder(
            NetHttpTransport(),
            GsonFactory.getDefaultInstance(),
            cred
        )
            .setApplicationName(APP_NAME)
            .build()
    }

    // ========== READ OPERATIONS (Sync) ==========

    /**
     * Sync calendar events for a date range
     * @param accountId Account ID for multi-account support (empty string for legacy/migration)
     * @param accountEmail Account email for display
     * @param providerId Provider identifier ("GOOGLE")
     * @param credential Optional per-account credential for multi-account support
     */
    suspend fun syncEvents(
        startDate: LocalDate,
        endDate: LocalDate,
        accountId: String = "",
        accountEmail: String = "",
        providerId: String = "GOOGLE",
        credential: GoogleAccountCredential? = null,
        selectedCalendarsOverride: Set<String>? = null,
        // The multi-account caller overlays pending changes before publishing the batch. Only
        // the old single-account caller writes directly to the cache here.
        onFetched: ((List<CalendarEvent>, Set<String>) -> Unit)? = null
    ): SyncResult = withContext(Dispatchers.IO) {
        try {
            val service = getCalendarService(credential)
                ?: return@withContext SyncResult.NotSignedIn()

            // Convert dates to RFC3339 format for API
            val timeMin = DateTime(
                Date.from(startDate.atStartOfDay(ZoneId.systemDefault()).toInstant())
            )
            val timeMax = DateTime(
                Date.from(endDate.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant())
            )

            Log.d(TAG, "Fetching events from $startDate to $endDate")

            // Prefer explicit per-account calendar selection so parallel Google syncs never clobber global prefs
            val selectedCalendars = selectedCalendarsOverride ?: authManager.getSelectedCalendars()

            // Get all user's calendars if no selection made yet
            val calendarList = if (selectedCalendars.isEmpty()) {
                service.calendarList().list().execute().items?.map { it.id } ?: listOf("primary")
            } else {
                selectedCalendars.toList()
            }

            val allEvents = mutableListOf<Pair<Event, GoogleCalendarInfo>>()
            val fetchFailures = mutableListOf<CalendarFetchFailure>()

            // Fetch events from each selected calendar
            for (calendarId in calendarList) {
                try {
                    // Get calendar info
                    val calendarEntry = service.calendarList().get(calendarId).execute()
                    val calendarInfo = GoogleCalendarInfo.fromCalendarListEntry(calendarEntry)

                    // Fetch events from this calendar with pagination
                    // Google Calendar API returns max 250 events per page by default
                    var pageToken: String? = null
                    do {
                        val request = service.events().list(calendarId)
                            .setTimeMin(timeMin)
                            .setTimeMax(timeMax)
                            .setOrderBy("startTime")
                            .setSingleEvents(true)

                        if (pageToken != null) {
                            request.setPageToken(pageToken)
                        }

                        val events: Events = request.execute()
                        events.items?.forEach { event ->
                            allEvents.add(Pair(event, calendarInfo))
                        }

                        pageToken = events.nextPageToken
                    } while (pageToken != null)
                } catch (e: Exception) {
                    val errorType = e.toSyncErrorType()
                    val errorMessage = e.message ?: e.javaClass.simpleName
                    if (errorType != SyncErrorType.NETWORK && errorType != SyncErrorType.NOT_FOUND) {
                        Log.e(TAG, "Error fetching calendar: $errorType (${e.javaClass.simpleName})")
                    }
                    fetchFailures.add(
                        CalendarFetchFailure(
                            calendarId = calendarId,
                            errorType = errorType,
                            message = errorMessage,
                            cause = e
                        )
                    )
                }
            }

            logCalendarFetchSummary(fetchFailures, calendarList.size)

            Log.d(TAG, "Fetched ${allEvents.size} events from Google Calendar")

            val existingEvents = eventRepository.getEventsInRange(
                startDate.toString(),
                endDate.toString()
            ).filter { it.providerId == providerId && it.accountId == accountId }
            val successfulCalendarIds = calendarList.toSet() - fetchFailures.map { it.calendarId }.toSet()

            val staged = if (onFetched != null) linkedMapOf<String, CalendarEvent>() else null
            val confirmations = if (LegacyPendingUpdates.cutoff(context) > 0) mutableListOf<CalendarEvent>() else null
            // Convert and store events
            var newEventsCount = 0
            var updatedEventsCount = 0
            val changedEvents = mutableListOf<CalendarEvent>()
            val fetchedEventIds = mutableSetOf<String>()

            allEvents.forEach { (event, calendarInfo) ->
                val remoteId = event.id
                if (!remoteId.isNullOrBlank()) {
                    // Record remote presence BEFORE local conversion/write so a conversion error or
                    // unsupported timing never triggers deletion of cached rows and manual BOOX note links.
                    fetchedEventIds.add(remoteId)
                }
                try {
                    val calendarEvent = event.toCalendarEvent(calendarInfo, accountId, accountEmail, providerId)
                    if (calendarEvent != null) {
                        // The legacy caller also receives fresh Google responses. Never take a
                        // placeholder title or an incomplete guest list as proof of a match.
                        if (confirmations != null && !remoteId.isNullOrBlank() && event.summary != null &&
                            event.status != "cancelled" && event.attendeesOmitted != true &&
                            event.attendees.orEmpty().none { it.email.isNullOrBlank() }
                        ) confirmations.add(calendarEvent)
                        if (staged != null) {
                            // Event.toCalendarEvent uses the unmodified remote ID.
                            staged[calendarEvent.id] = calendarEvent
                            return@forEach
                        }
                        val existingEvent = eventRepository.getEventById(calendarEvent.id)
                        eventRepository.cacheEvent(calendarEvent)
                        // Re-link only days whose events really changed (old and new days of a moved event)
                        if (smartLinkFieldsChanged(existingEvent, calendarEvent)) {
                            if (existingEvent != null) {
                                changedEvents.add(existingEvent)
                            }
                            changedEvents.add(calendarEvent)
                        }

                        if (existingEvent != null) {
                            updatedEventsCount++
                        } else {
                            newEventsCount++
                        }
                    } else {
                        Log.w(TAG, "Skipping Google event with unsupported timing")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error converting a Google event: ${e.javaClass.simpleName}")
                }
            }

            if (!confirmations.isNullOrEmpty()) {
                LegacyPendingUpdates.confirmFetched(
                    context, confirmations,
                    legacyGoogleEmail = if (accountId.isEmpty()) authManager.getUserEmail() else null
                )
            }
            if (onFetched != null && staged != null) {
                // A remote row we couldn't convert is still present. Its cached copy and any
                // manual note link must survive, even on a fully successful calendar listing.
                onFetched(staged.values.toList(), fetchedEventIds - staged.keys)
                updatedEventsCount = existingEvents.count { it.id in staged }
                newEventsCount = staged.size - updatedEventsCount
            } else {
                val missingEvents = selectMissingEvents(existingEvents, successfulCalendarIds, fetchedEventIds)
                if (missingEvents.isNotEmpty()) {
                    eventRepository.removeEvents(
                        eventIds = missingEvents.map { it.id },
                        reason = "legacy Google sync removed missing events"
                    )
                }
                refreshSmartLinksForEvents(changedEvents, "legacy Google sync refreshed events")
            }

            val result = buildCalendarFetchSyncResult(
                successfulCalendarCount = calendarList.size - fetchFailures.size,
                fetchFailures = fetchFailures,
                newEventsCount = newEventsCount,
                updatedEventsCount = updatedEventsCount
            )
            cleanupDeletedCalendars(
                deletedCalendarIds = result.deletedCalendarIds(),
                accountId = accountId,
                selectedCalendars = selectedCalendars,
                updateLegacySelection = accountId.isEmpty()
            )
            if (result is SyncResult.Success) {
                authManager.setLastSyncTime(System.currentTimeMillis())
            }
            result

        } catch (e: Exception) {
            val errorType = e.toSyncErrorType()
            when (errorType) {
                SyncErrorType.NETWORK -> {
                    Log.w(TAG, "Sync blocked by no internet connection")
                    SyncResult.NoNetwork()
                }
                else -> SyncResult.Error(
                    message = e.message ?: uiText(R.string.label_unknown_error),
                    exception = e,
                    errorType = errorType
                ).also {
                    Log.e(TAG, "Sync failed (${e.javaClass.simpleName})")
                }
            }
        }
    }

    /**
     * Sync events for current month
     */
    suspend fun syncCurrentMonth(): SyncResult {
        val now = LocalDate.now()
        val startOfMonth = now.withDayOfMonth(1)
        val endOfMonth = now.withDayOfMonth(now.lengthOfMonth())
        return syncEvents(startOfMonth, endOfMonth)
    }

    /**
     * Sync events for a specific month
     */
    suspend fun syncMonth(year: Int, month: Int): SyncResult {
        val startOfMonth = LocalDate.of(year, month, 1)
        val endOfMonth = startOfMonth.withDayOfMonth(startOfMonth.lengthOfMonth())
        return syncEvents(startOfMonth, endOfMonth)
    }

    /**
     * Sync events for a range of months centered around the current month.
     * @param monthsBefore Number of months to sync before current month (default 3)
     * @param monthsAfter Number of months to sync after current month (default 3)
     * @return Map of month keys ("yyyy-MM") to their SyncResult
     */
    suspend fun syncMonthRange(
        monthsBefore: Int = 3,
        monthsAfter: Int = 3
    ): Map<String, SyncResult> = withContext(Dispatchers.IO) {
        val results = mutableMapOf<String, SyncResult>()
        val now = LocalDate.now()

        for (offset in -monthsBefore..monthsAfter) {
            val targetMonth = now.plusMonths(offset.toLong())
            val key = String.format("%04d-%02d", targetMonth.year, targetMonth.monthValue)

            Log.d(TAG, "Syncing month: $key (offset: $offset)")

            val result = syncMonth(targetMonth.year, targetMonth.monthValue)
            results[key] = result

            // Stop syncing if auth or other fatal issues occur
            if (result is SyncResult.NotSignedIn || result is SyncResult.Error || result is SyncResult.NoNetwork) {
                Log.w(TAG, "Error during range sync for $key, stopping early")
                break
            }
        }

        Log.d(TAG, "Range sync complete: ${results.size} months synced")
        results
    }

    /**
     * Get all available calendars from Google
     * @param credential Optional per-account credential for multi-account support
     */
    suspend fun getAvailableCalendarsResult(
        credential: GoogleAccountCredential? = null
    ): Result<List<GoogleCalendarInfo>> = withContext(Dispatchers.IO) {
        try {
            val service = getCalendarService(credential)
                ?: return@withContext Result.failure(IllegalStateException(uiText(R.string.message_not_signed_in)))

            val allItems = mutableListOf<GoogleCalendarInfo>()
            var pageToken: String? = null
            do {
                val request = service.calendarList().list()
                if (pageToken != null) request.pageToken = pageToken
                val calendarList = request.execute()
                calendarList.items?.forEach { allItems.add(GoogleCalendarInfo.fromCalendarListEntry(it)) }
                pageToken = calendarList.nextPageToken
            } while (!pageToken.isNullOrBlank())
            Result.success(allItems)
        } catch (e: Exception) {
            when (e.toSyncErrorType()) {
                SyncErrorType.NETWORK -> Log.w(TAG, "Calendar list fetch skipped: no internet connection")
                else -> Log.e(TAG, "Error fetching calendars (${e.javaClass.simpleName})")
            }
            Result.failure(e)
        }
    }

    suspend fun getAvailableCalendars(
        credential: GoogleAccountCredential? = null
    ): List<GoogleCalendarInfo> {
        return getAvailableCalendarsResult(credential).getOrElse { emptyList() }
    }

    /**
     * Get only writable calendars (for event creation)
     */
    suspend fun getWritableCalendars(): List<GoogleCalendarInfo> {
        return getAvailableCalendars().filter { it.isWritable }
    }

    // ========== CREATE OPERATION ==========

    /**
     * Create a new event on Google Calendar.
     * [credential]: the account's own (GoogleAuthManager.getCredentialForAccount); without it, the
     * last Google sign-in, which is empty once another account was added or signed out.
     */
    suspend fun createEvent(
        data: NewEventData,
        credential: GoogleAccountCredential? = null
    ): EventOperationResult<CalendarEvent> = withContext(Dispatchers.IO) {
        try {
            val service = getCalendarService(credential)
                ?: return@withContext EventOperationResult.NotSignedIn

            // Build the event
            val event = Event().apply {
                summary = data.title
                location = data.location
                description = data.description

                // Set attendees if present (comma-separated emails)
                data.attendees?.let { attendeesStr ->
                    if (attendeesStr.isNotBlank()) {
                        attendees = attendeesStr.split(",")
                            .filter { it.isNotBlank() }
                            .map { email -> EventAttendee().setEmail(email.trim()) }
                    }
                }

                if (data.isAllDay) {
                    // All-day event uses date only
                    val startDate = LocalDate.parse(data.date)
                    start = EventDateTime().setDate(DateTime(startDate.toString()))
                    end = EventDateTime().setDate(DateTime(startDate.plusDays(1).toString()))
                } else {
                    // Timed event
                    val startDateTime = LocalDateTime.of(
                        LocalDate.parse(data.date),
                        LocalTime.of(data.startTimeHour, data.startTimeMinute)
                    )
                    val startMillis = startDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    start = EventDateTime().setDateTime(DateTime(startMillis))

                    // End time (default to 1 hour after start if not specified)
                    val endDateTime = if (data.endTimeHour != null && data.endTimeMinute != null) {
                        LocalDateTime.of(
                            LocalDate.parse(data.date),
                            LocalTime.of(data.endTimeHour, data.endTimeMinute)
                        )
                    } else {
                        startDateTime.plusHours(1)
                    }
                    val endMillis = endDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    end = EventDateTime().setDateTime(DateTime(endMillis))
                }
            }

            Log.d(TAG, "Creating event: ${data.title} on ${data.calendarId}")

            // A create sent later carries BooxDay's own id for the event (Dec 2026): a try whose
            // answer was lost has already made it, Google then answers 409 and the event made
            // then is used, instead of a second one.
            val ownId = googleEventIdFor(data.clientId)
            if (ownId != null) event.id = ownId

            // Insert event to Google Calendar
            fun insertOrFind(id: String?): Event? = try {
                service.events().insert(data.calendarId, event.setId(id)).execute()
            } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
                if (e.statusCode != 409 || id == null) throw e
                // Made by an earlier try. Null: deleted in Google since
                service.events().get(data.calendarId, id).execute().takeIf { it.status != "cancelled" }
            }
            // Deleted in Google since, while the tablet still has it waiting: made anew, under a
            // second id that is again the same on every try
            val createdEvent = insertOrFind(ownId)
                ?: ownId?.let { insertOrFind(it + "1") }
                ?: return@withContext EventOperationResult.Error(uiText(R.string.message_this_event_was_deleted_in_google_calendar))

            val calendarInfo = calendarInfoAfterSave(data.calendarId) {
                GoogleCalendarInfo.fromCalendarListEntry(service.calendarList().get(data.calendarId).execute())
            }

            // Convert to local entity and cache
            val calendarEvent = createdEvent.toCalendarEvent(calendarInfo)
                ?: return@withContext EventOperationResult.Error(uiText(R.string.message_failed_to_parse_created_event))

            eventRepository.cacheEvent(calendarEvent)
            refreshSmartLinksForEvents(listOf(calendarEvent), "legacy Google event created")

            Log.i(TAG, "Event created successfully: ${createdEvent.id}")
            EventOperationResult.Success(calendarEvent)

        } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
            Log.e(TAG, "Google API error creating event (${e.javaClass.simpleName})")
            if (e.statusCode == 403) {
                EventOperationResult.PermissionDenied
            } else {
                EventOperationResult.Error(e.details?.message ?: e.message ?: "API error", e)
            }
        } catch (e: java.net.UnknownHostException) {
            Log.w(TAG, "Create event skipped: no internet connection")
            EventOperationResult.NoNetwork
        } catch (e: Exception) {
            Log.e(TAG, "Error creating event (${e.javaClass.simpleName})")
            EventOperationResult.Error(e.message ?: uiText(R.string.label_unknown_error), e)
        }
    }

    // ========== UPDATE OPERATION ==========

    /**
     * Update an existing event on Google Calendar ([credential] as in [createEvent])
     */
    suspend fun updateEvent(
        data: UpdateEventData,
        credential: GoogleAccountCredential? = null
    ): EventOperationResult<CalendarEvent> = withContext(Dispatchers.IO) {
        try {
            val service = getCalendarService(credential)
                ?: return@withContext EventOperationResult.NotSignedIn

            // Fetch the existing event first
            val existingEvent = service.events().get(data.calendarId, data.eventId).execute()
            val previousCachedEvent = eventRepository.getEventById(data.eventId)

            // Update fields
            existingEvent.apply {
                summary = data.title
                location = data.location
                description = data.description

                // Update attendees if present (comma-separated emails)
                data.attendees?.let { attendeesStr ->
                    if (attendeesStr.isNotBlank()) {
                        attendees = attendeesStr.split(",")
                            .filter { it.isNotBlank() }
                            .map { email -> EventAttendee().setEmail(email.trim()) }
                    } else {
                        attendees = null  // Clear attendees if empty string
                    }
                }

                if (data.isAllDay) {
                    val startDate = LocalDate.parse(data.date)
                    start = EventDateTime().setDate(DateTime(startDate.toString()))
                    end = EventDateTime().setDate(DateTime(startDate.plusDays(1).toString()))
                } else {
                    val startDateTime = LocalDateTime.of(
                        LocalDate.parse(data.date),
                        LocalTime.of(data.startTimeHour, data.startTimeMinute)
                    )
                    val startMillis = startDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    start = EventDateTime().setDateTime(DateTime(startMillis))

                    val endDateTime = if (data.endTimeHour != null && data.endTimeMinute != null) {
                        LocalDateTime.of(
                            LocalDate.parse(data.date),
                            LocalTime.of(data.endTimeHour, data.endTimeMinute)
                        )
                    } else {
                        startDateTime.plusHours(1)
                    }
                    val endMillis = endDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    end = EventDateTime().setDateTime(DateTime(endMillis))
                }
            }

            Log.d(TAG, "Updating event: ${data.eventId}")

            // Update on Google Calendar
            val updatedEvent = service.events().update(data.calendarId, data.eventId, existingEvent).execute()

            val calendarInfo = calendarInfoAfterSave(data.calendarId) {
                GoogleCalendarInfo.fromCalendarListEntry(service.calendarList().get(data.calendarId).execute())
            }

            // Update local cache
            val calendarEvent = updatedEvent.toCalendarEvent(calendarInfo)
                ?: return@withContext EventOperationResult.Error(uiText(R.string.message_failed_to_parse_updated_event))

            eventRepository.cacheEvent(calendarEvent)
            refreshSmartLinksForEvents(
                listOfNotNull(previousCachedEvent, calendarEvent),
                "legacy Google event updated"
            )

            Log.i(TAG, "Event updated successfully: ${data.eventId}")
            EventOperationResult.Success(calendarEvent)

        } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
            Log.e(TAG, "Google API error updating event (${e.javaClass.simpleName})")
            if (e.statusCode == 403) {
                EventOperationResult.PermissionDenied
            } else {
                EventOperationResult.Error(e.details?.message ?: e.message ?: "API error", e)
            }
        } catch (e: java.net.UnknownHostException) {
            Log.w(TAG, "Update event skipped: no internet connection")
            EventOperationResult.NoNetwork
        } catch (e: Exception) {
            Log.e(TAG, "Error updating event (${e.javaClass.simpleName})")
            EventOperationResult.Error(e.message ?: uiText(R.string.label_unknown_error), e)
        }
    }

    // ========== DELETE OPERATION ==========

    /**
     * Delete an event from Google Calendar ([credential] as in [createEvent])
     */
    suspend fun deleteEvent(
        eventId: String,
        calendarId: String,
        credential: GoogleAccountCredential? = null
    ): EventOperationResult<Unit> = withContext(Dispatchers.IO) {
        try {
            val service = getCalendarService(credential)
                ?: return@withContext EventOperationResult.NotSignedIn

            Log.d(TAG, "Deleting event: $eventId from calendar: $calendarId")

            // Delete from Google Calendar
            service.events().delete(calendarId, eventId).execute()

            // Remove from local cache
            eventRepository.removeEvent(eventId)

            Log.i(TAG, "Event deleted successfully: $eventId")
            EventOperationResult.Success(Unit)

        } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
            Log.e(TAG, "Google API error deleting event (${e.javaClass.simpleName})")
            if (e.statusCode == 403) {
                EventOperationResult.PermissionDenied
            } else if (e.statusCode == 404 || e.statusCode == 410) {
                // Event already deleted, remove from cache anyway
                eventRepository.removeEvent(eventId)
                EventOperationResult.Success(Unit)
            } else {
                EventOperationResult.Error(e.details?.message ?: e.message ?: "API error", e)
            }
        } catch (e: java.net.UnknownHostException) {
            Log.w(TAG, "Delete event skipped: no internet connection")
            EventOperationResult.NoNetwork
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting event (${e.javaClass.simpleName})")
            EventOperationResult.Error(e.message ?: uiText(R.string.label_unknown_error), e)
        }
    }

    // ========== CACHE MANAGEMENT ==========

    /**
     * Clear all synced events from local cache
     */
    suspend fun clearSyncedEvents() = withContext(Dispatchers.IO) {
        eventRepository.clearCache()
        Log.d(TAG, "Cleared all synced events from cache")
    }

    /**
     * Remove events from a specific calendar in local cache
     */
    suspend fun removeCalendarEventsFromCache(calendarId: String) = withContext(Dispatchers.IO) {
        eventRepository.removeCalendarEvents(calendarId)
        Log.d(TAG, "Removed events from cache for calendar: $calendarId")
    }

    // ========== UTILITY ==========

    /**
     * Convert Google Calendar Event to local CalendarEvent entity
     * @param accountId Account ID for multi-account support
     * @param accountEmail Account email for display
     * @param providerId Provider identifier ("GOOGLE")
     */
    private fun Event.toCalendarEvent(
        calendarInfo: GoogleCalendarInfo,
        accountId: String = "",
        accountEmail: String = "",
        providerId: String = "GOOGLE"
    ): CalendarEvent? {
        val timing = extractGoogleEventTiming() ?: return null

        val attendeesList = this.attendees?.mapNotNull { it.email }?.joinToString(",")

        return CalendarEvent(
            id = this.id,
            providerId = providerId,
            accountId = accountId,
            accountEmail = accountEmail,
            calendarId = calendarInfo.id,
            calendarName = calendarInfo.name,
            title = this.summary ?: uiText(R.string.label_untitled_event),
            dayId = timing.dayId,
            endDayId = timing.endDayId,
            startTime = timing.startTimeMillis,
            endTime = timing.endTimeMillis,
            isAllDay = timing.isAllDay,
            location = this.location,
            description = this.description,
            attendees = attendeesList,
            isReadOnly = !calendarInfo.isWritable,
            colorHex = calendarInfo.backgroundColor,
            syncedAt = System.currentTimeMillis()
        )
    }

    internal fun selectMissingEvents(
        existingEvents: List<CalendarEvent>,
        successfulCalendarIds: Set<String>,
        presentRemoteIds: Set<String>
    ): List<CalendarEvent> = existingEvents.filter { existing ->
        existing.calendarId in successfulCalendarIds && existing.id !in presentRemoteIds
    }
}
