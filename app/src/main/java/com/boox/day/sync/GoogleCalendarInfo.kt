package com.boox.day.sync

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpResponseException
import com.google.api.services.calendar.model.CalendarListEntry

/**
 * Represents a Google Calendar with its metadata.
 * Used for calendar selection and permission checking.
 */
data class GoogleCalendarInfo(
    val id: String,
    val name: String,
    val isPrimary: Boolean,
    val accessRole: String,      // "owner", "writer", "reader", "freeBusyReader"
    val isWritable: Boolean,     // Derived from accessRole
    val backgroundColor: String? = null,
    val description: String? = null
) {
    companion object {
        // Access roles that allow writing
        private val WRITABLE_ROLES = setOf("owner", "writer")

        /**
         * Create from Google Calendar API CalendarListEntry
         */
        fun fromCalendarListEntry(entry: CalendarListEntry): GoogleCalendarInfo {
            val accessRole = entry.accessRole ?: "reader"
            return GoogleCalendarInfo(
                id = entry.id,
                name = entry.summary ?: entry.id,
                isPrimary = entry.primary == true,
                accessRole = accessRole,
                isWritable = accessRole in WRITABLE_ROLES,
                backgroundColor = entry.backgroundColor,
                description = entry.description
            )
        }
    }

    /**
     * User-friendly access role description
     */
    fun getAccessRoleDisplay(): String {
        return when (accessRole) {
            "owner" -> uiText(R.string.label_owner)
            "writer" -> uiText(R.string.label_can_edit)
            "reader" -> uiText(R.string.label_view_only)
            "freeBusyReader" -> uiText(R.string.message_free_busy_only)
            else -> accessRole
        }
    }
}

/**
 * Result of a sync operation.
 * Extended for standalone/hybrid mode with more specific error types.
 */
sealed class SyncResult {
    /**
     * Sync completed successfully
     */
    data class Success(
        val eventCount: Int,
        val newEvents: Int,
        val updatedEvents: Int,
        val deletedEvents: Int = 0,
        val conflictCount: Int = 0,
        val deletedCalendarIds: List<String> = emptyList()
    ) : SyncResult() {
        fun toDisplayMessage(): String {
            return when {
                conflictCount > 0 -> uiText(R.string.message_synced_with_conflict_s_to_resolve, conflictCount)
                newEvents == 0 && updatedEvents == 0 -> uiText(R.string.message_events_up_to_date_total, eventCount)
                newEvents > 0 && updatedEvents > 0 -> uiText(R.string.message_synced_new_updated, newEvents, updatedEvents)
                newEvents > 0 -> uiText(R.string.message_synced_new_events, newEvents)
                updatedEvents > 0 -> uiText(R.string.label_updated_events, updatedEvents)
                else -> uiText(R.string.label_synced_events, eventCount)
            }
        }

        val hasConflicts: Boolean get() = conflictCount > 0
    }

    /**
     * Sync failed with an error
     */
    data class Error(
        val message: String,
        val exception: Exception? = null,
        val errorType: SyncErrorType = SyncErrorType.UNKNOWN,
        val isRecoverable: Boolean = true,
        val deletedCalendarIds: List<String> = emptyList()
    ) : SyncResult() {
        fun toDisplayMessage(): String = message
    }

    /**
     * No sync performed (e.g., not signed in)
     */
    data class NotSignedIn(
        val message: String = uiText(R.string.message_sign_in_to_sync_events)
    ) : SyncResult()

    /**
     * Sync in progress
     */
    object InProgress : SyncResult()

    /**
     * Partial success - some events synced, some failed
     */
    data class PartialSuccess(
        val successCount: Int,
        val failureCount: Int,
        val errors: List<String>,
        val deletedCalendarIds: List<String> = emptyList()
    ) : SyncResult() {
        fun toDisplayMessage(): String = uiText(R.string.label_synced_failed, successCount, failureCount)
    }

    /**
     * No network connection
     */
    data class NoNetwork(
        val pendingChanges: Int = 0,
        val deletedCalendarIds: List<String> = emptyList()
    ) : SyncResult() {
        fun toDisplayMessage(): String = if (pendingChanges > 0) {
            uiText(R.string.message_offline_change_s_pending, pendingChanges)
        } else {
            uiText(R.string.message_no_internet_connection)
        }
    }

    // Helper extension for all types
    fun getDisplayMessage(): String = when (this) {
        is Success -> toDisplayMessage()
        is Error -> toDisplayMessage()
        is NotSignedIn -> message
        is InProgress -> uiText(R.string.label_syncing)
        is PartialSuccess -> toDisplayMessage()
        is NoNetwork -> toDisplayMessage()
    }

    fun isError(): Boolean = this is Error || this is NoNetwork || this is PartialSuccess
    fun isSuccess(): Boolean = this is Success
}

fun SyncResult.deletedCalendarIds(): List<String> = when (this) {
    is SyncResult.Success -> deletedCalendarIds
    is SyncResult.Error -> deletedCalendarIds
    is SyncResult.PartialSuccess -> deletedCalendarIds
    is SyncResult.NoNetwork -> deletedCalendarIds
    else -> emptyList()
}

/**
 * Types of sync errors for categorization and handling.
 */
enum class SyncErrorType {
    NETWORK,            // Network connectivity issues
    AUTHENTICATION,     // Auth token expired or invalid
    PERMISSION,         // Calendar permission denied
    QUOTA,              // API quota exceeded
    CONFLICT,           // Sync conflict detected
    SERVER,             // Google server error (5xx)
    CLIENT,             // Client-side error (invalid data)
    NOT_FOUND,          // Calendar deleted or unsubscribed outside the app
    UNKNOWN             // Unknown error
}

/**
 * True when Google refused to give a token: access was withdrawn, or the user must allow new
 * scopes (UserRecoverableAuthIOException, e.g. after the Oct 2026 calendar scope change).
 * Signing in again fixes it, so the account should show Reconnect, not a generic error.
 */
fun Throwable.isGoogleTokenRefused(): Boolean =
    generateSequence(this) { it.cause }.take(5).any {
        it is com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAuthIOException
    }

/**
 * Get error type from exception for proper error handling.
 *
 * Google API errors are classified by HTTP status and Google's reason (Oct 2026), not by the
 * message text: before, every 403 counted as a sign-in problem although Google also answers 403
 * for "rate limit exceeded", and any message containing the digit 5 counted as a server error.
 */
fun Exception.toSyncErrorType(): SyncErrorType {
    return when {
        isGoogleTokenRefused() -> SyncErrorType.AUTHENTICATION
        this is java.net.UnknownHostException -> SyncErrorType.NETWORK
        this is java.net.SocketTimeoutException -> SyncErrorType.NETWORK
        this is GoogleJsonResponseException -> googleErrorType(statusCode, details?.errors?.firstOrNull()?.reason)
        this is HttpResponseException -> googleErrorType(statusCode, null)
        this is java.io.IOException && message?.let {
            it.contains("network", ignoreCase = true) ||
                (com.boox.day.i18n.isSimplifiedChinese() &&
                    (it.contains(uiText(R.string.label_no_network)) || it.contains(uiText(R.string.label_network_error))))
        } == true -> SyncErrorType.NETWORK
        else -> SyncErrorType.UNKNOWN
    }
}

/**
 * A Google API error by status and Google's reason
 * (developers.google.com/workspace/calendar/api/guides/errors; the Tasks API answers the same way).
 * 410 is not NOT_FOUND here: a calendar that is NOT_FOUND is taken off the account's selection.
 */
internal fun googleErrorType(statusCode: Int, reason: String?): SyncErrorType = when (statusCode) {
    401 -> SyncErrorType.AUTHENTICATION
    403 -> when (reason) {
        "rateLimitExceeded", "userRateLimitExceeded", "quotaExceeded", "dailyLimitExceeded" -> SyncErrorType.QUOTA
        // Missing permission or refused credentials: signing in again fixes it
        "insufficientPermissions", "authError" -> SyncErrorType.AUTHENTICATION
        // e.g. "forbidden": this account may not use that calendar
        else -> SyncErrorType.PERMISSION
    }
    404 -> SyncErrorType.NOT_FOUND
    429 -> SyncErrorType.QUOTA
    in 500..599 -> SyncErrorType.SERVER
    in 400..499 -> SyncErrorType.CLIENT
    else -> SyncErrorType.UNKNOWN
}

/**
 * Result of a CRUD operation on Google Calendar
 */
sealed class EventOperationResult<out T> {
    data class Success<T>(val data: T) : EventOperationResult<T>()
    data class Error(val message: String, val exception: Exception? = null) : EventOperationResult<Nothing>()
    object NotSignedIn : EventOperationResult<Nothing>()
    object NoNetwork : EventOperationResult<Nothing>()
    object PermissionDenied : EventOperationResult<Nothing>()
}

/**
 * Data class for creating a new event
 */
data class NewEventData(
    val calendarId: String,
    val title: String,
    val date: String,           // "yyyy-MM-dd"
    val startTimeHour: Int,
    val startTimeMinute: Int,
    val endTimeHour: Int? = null,
    val endTimeMinute: Int? = null,
    val isAllDay: Boolean = false,
    val location: String? = null,
    val description: String? = null,
    val attendees: String? = null,  // Comma-separated emails for Google Calendar invites
    val syncEnabled: Boolean = false,  // Whether to sync this event to Google Calendar (hybrid mode)
    /**
     * BooxDay's own id for the event, the same on every try of a create sent later (plan step 3.7).
     * CalDAV names the event's file with it, so a try whose answer was lost finds its file instead
     * of making a second one. Null: a new id.
     */
    val clientId: String? = null
)

/**
 * BooxDay's own id for an event ([NewEventData.clientId]) as an id Google accepts for a new event:
 * letters a to v and digits, 5 characters or more. A local event's id is a UUID, which fits once its
 * dashes are gone. Null when it doesn't fit: Google then gives the event an id itself.
 */
internal fun googleEventIdFor(clientId: String?): String? {
    val id = clientId?.replace("-", "")?.lowercase() ?: return null
    return id.takeIf { it.length in 5..1024 && it.all { c -> c in 'a'..'v' || c in '0'..'9' } }
}

/**
 * Data class for updating an existing event
 */
data class UpdateEventData(
    val eventId: String,
    val calendarId: String,
    val title: String,
    val date: String,           // "yyyy-MM-dd"
    val startTimeHour: Int,
    val startTimeMinute: Int,
    val endTimeHour: Int? = null,
    val endTimeMinute: Int? = null,
    val isAllDay: Boolean = false,
    val location: String? = null,
    val description: String? = null,
    val attendees: String? = null,  // Comma-separated emails for Google Calendar invites
    val syncEnabled: Boolean = false,  // Whether to sync this event to Google Calendar (hybrid mode)
    /** The last day of an all-day event that runs over several days ("yyyy-MM-dd"); null: [date]. Outlook only. */
    val endDate: String? = null
)
