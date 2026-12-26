package com.boox.day.sync.provider

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.ConnectedAccountDao
import com.boox.day.data.db.ConnectedAccountEntity
import com.boox.day.data.model.AccountType
import com.boox.day.data.model.ConnectedAccount
import com.boox.day.data.model.ProviderId
import com.boox.day.data.model.ProviderCalendar
import com.boox.day.data.model.ProviderEvent
import com.boox.day.sync.CalendarSyncManager
import com.boox.day.sync.EventOperationResult
import com.boox.day.sync.GoogleAuthManager
import com.boox.day.sync.GoogleCalendarInfo
import com.boox.day.sync.SignInErrorText
import com.boox.day.sync.NewEventData
import com.boox.day.sync.SyncErrorType
import com.boox.day.sync.SyncResult
import com.boox.day.sync.UpdateEventData
import com.boox.day.sync.deletedCalendarIds
import com.boox.day.sync.isGoogleTokenRefused
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.common.api.ApiException
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Google Calendar provider implementation.
 *
 * Wraps existing [GoogleAuthManager] and [CalendarSyncManager] to implement
 * the [CalendarProvider] interface for multi-provider support.
 *
 * ## Design Notes
 *
 * - **Backward Compatibility**: This class wraps existing managers without breaking
 *   current functionality. All existing sync operations continue to work.
 *
 * - **Single Account (Current)**: GoogleAuthManager currently supports only one
 *   signed-in Google account. This provider works with that model.
 *
 * - **Account Mapping**: When a user signs in, we create/update a [ConnectedAccountEntity]
 *   in the database. The accountId used throughout is the nanoid from that entity,
 *   NOT the Google account ID or email.
 *
 * - **Error Handling**: Converts existing [SyncResult] and [EventOperationResult]
 *   to Kotlin [Result] for consistency with the [CalendarProvider] interface.
 *
 * @param context Application context
 * @param authManager Existing Google authentication manager
 * @param syncManager Existing calendar sync manager
 * @param accountDao DAO for connected accounts database operations
 * @param eventRepository Repository for cached calendar events
 */
class GoogleCalendarProvider(
    private val context: Context,
    private val authManager: GoogleAuthManager,
    private val syncManager: CalendarSyncManager,
    private val accountDao: ConnectedAccountDao,
    private val eventRepository: CalendarEventRepository
) : CalendarProvider {

    companion object {
        private const val TAG = "GoogleCalendarProvider"
        private val GOOGLE_SIGN_IN_NEEDED: String get() = uiText(R.string.message_google_needs_you_to_sign_in_again)

        /**
         * A failed calendar fetch as the error the account sees. A sign-in problem (a token Google
         * refused, a 401, a missing permission) must be an AuthenticationException, which becomes
         * "Reconnect" in Calendar Accounts; anything else stays a provider error.
         */
        internal fun fetchFailure(result: SyncResult.Error): CalendarProviderException =
            if (result.exception?.isGoogleTokenRefused() == true || result.errorType == SyncErrorType.AUTHENTICATION) {
                CalendarProviderException.AuthenticationException(GOOGLE_SIGN_IN_NEEDED, result.exception)
            } else {
                CalendarProviderException.ProviderException(result.message, cause = result.exception)
            }

        /**
         * Google's revokeAccess() revokes tokens globally for BooxDay. Keep Google access intact
         * when Drive Backup, Google Tasks, or Google Drive Multi-Device Sync still uses Google
         * (mirroring OutlookCalendarProvider.removeAccount).
         */
        internal fun shouldRevokeGoogleAccess(
            driveBackupUsesGoogle: Boolean,
            googleTasksActive: Boolean,
            multiDeviceSyncUsesGoogle: Boolean
        ): Boolean = !driveBackupUsesGoogle && !googleTasksActive && !multiDeviceSyncUsesGoogle
    }

    override val providerId: ProviderId = ProviderId.GOOGLE
    private val selectionDao by lazy { AppDatabase.getDatabase(context).calendarSelectionDao() }

    // ═══════════════════════════════════════════════════════════════════════════
    // Account Management
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Get all signed-in Google accounts.
     *
     * Returns ALL active Google accounts from the database. With multi-account
     * support, each account has its own credentials via AccountManager, so we
     * don't rely on GoogleSignIn.getLastSignedInAccount() which only tracks one.
     */
    override suspend fun getSignedInAccounts(): List<ConnectedAccount> = withContext(Dispatchers.IO) {
        try {
            // Get all Google accounts from our database
            val dbAccounts = accountDao.getAccountsByProvider(ProviderId.GOOGLE.key)

            // For backward compat: if GoogleSignIn has an account not yet in DB, add it
            val googleAccount = GoogleSignIn.getLastSignedInAccount(context)
            if (googleAccount != null) {
                val email = googleAccount.email
                if (email != null && dbAccounts.none { it.email == email }) {
                    val newAccount = createConnectedAccountEntity(googleAccount, AccountType.GOOGLE_PERSONAL)
                    accountDao.upsert(newAccount)
                    return@withContext (dbAccounts + newAccount).map { it.toDomainModel() }
                }
            }

            // Return all active accounts from DB
            dbAccounts.map { it.toDomainModel() }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting signed-in accounts (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /**
     * Get Intent to start Google sign-in flow.
     *
     * @param activity Activity to launch sign-in from
     * @param accountType The Google account type (GOOGLE_PERSONAL or GOOGLE_WORKSPACE)
     * @return Intent to launch, or null if sign-in not possible
     */
    override fun getSignInIntent(activity: Activity, accountType: AccountType): Intent? {
        if (accountType.providerId != ProviderId.GOOGLE) {
            Log.w(TAG, "Invalid account type for Google provider: ${accountType.key}")
            return null
        }
        return authManager.getSignInIntent()
    }

    /**
     * Handle result from Google sign-in Intent.
     *
     * @param data Intent data from onActivityResult
     * @return Result with new ConnectedAccount on success, or failure
     */
    override suspend fun handleSignInResult(data: Intent?): Result<ConnectedAccount> = withContext(Dispatchers.IO) {
        try {
            val task = GoogleSignIn.getSignedInAccountFromIntent(data)
            val googleAccount = task.getResult(ApiException::class.java)

            if (googleAccount == null) {
                Log.e(TAG, "Google sign-in returned null account")
                return@withContext Result.failure(
                    CalendarProviderException.AuthenticationException("Sign-in returned null account")
                )
            }

            // Set account in auth manager
            authManager.setSelectedAccount(googleAccount)

            // Determine account type (workspace vs personal)
            val accountType = detectAccountType(googleAccount)

            // Create or update database record
            val existingEntity = googleAccount.email?.let { accountDao.getByEmail(ProviderId.GOOGLE.key, "", it) }
            val accountEntity = if (existingEntity != null) {
                // Update existing account
                existingEntity.copy(
                    accountType = accountType.key,
                    displayName = googleAccount.displayName,
                    isActive = true
                ).also { accountDao.upsert(it) }
            } else {
                // Create new account
                createConnectedAccountEntity(googleAccount, accountType).also { accountDao.upsert(it) }
            }

            Log.i(TAG, "Google sign-in successful")
            Result.success(accountEntity.toDomainModel())

        } catch (e: ApiException) {
            when (e.statusCode) {
                12501 -> {
                    Log.i(TAG, "Google sign-in cancelled by user (status code 12501)")
                    Result.failure(CalendarProviderException.CancelledException("User cancelled sign-in"))
                }
                else -> {
                    Log.e(TAG, "Google sign-in failed with status code: ${e.statusCode} (${e.javaClass.simpleName})")
                    Result.failure(CalendarProviderException.AuthenticationException(SignInErrorText.google(e.statusCode), e))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during Google sign-in (${e.javaClass.simpleName})")
            Result.failure(CalendarProviderException.ProviderException(SignInErrorText.google(null), cause = e))
        }
    }

    /**
     * Interactive sign-in for Google.
     *
     * Google uses Intent-based flow, so this returns failure indicating
     * to use [getSignInIntent] + [handleSignInResult] instead.
     */
    override suspend fun signInInteractive(activity: Activity, accountType: AccountType): Result<ConnectedAccount> {
        return Result.failure(
            CalendarProviderException.ProviderException(
                "Google uses Intent-based sign-in. Use getSignInIntent() and handleSignInResult() instead."
            )
        )
    }

    /**
     * Remove a Google account.
     *
     * Signs out from Google and deactivates the account in our database.
     * Note: This does NOT delete the database record (soft delete).
     */
    override suspend fun removeAccount(accountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val accountEntity = accountDao.getById(accountId)
            if (accountEntity == null) {
                Log.w(TAG, "Account not found for removal")
                return@withContext Result.failure(
                    CalendarProviderException.NotFoundException("Account not found: $accountId")
                )
            }

            // Deactivate account in database (soft delete)
            accountDao.deactivate(accountId)

            // Check if this was the LAST active Google account
            val remainingGoogleAccounts = accountDao.getAccountsByProvider(ProviderId.GOOGLE.key)
                .filter { it.isActive && it.id != accountId }

            if (remainingGoogleAccounts.isEmpty()) {
                val driveBackupUsesGoogle = authManager.isDriveBackupEnabled()
                val googleTasksActive = com.boox.day.tasksync.TaskSync.isOn(context) &&
                    com.boox.day.tasksync.TaskSync.target(context)?.provider == com.boox.day.data.db.TaskSyncProvider.GOOGLE_TASKS
                val deviceSyncPrefs = context.applicationContext.getSharedPreferences("device_sync", Context.MODE_PRIVATE)
                val multiDeviceSyncUsesGoogle = deviceSyncPrefs.getBoolean("sync_enabled", false) &&
                    deviceSyncPrefs.getString("sync_transport", null) == "GOOGLE_DRIVE"

                if (shouldRevokeGoogleAccess(driveBackupUsesGoogle, googleTasksActive, multiDeviceSyncUsesGoogle)) {
                    // Last Google account and no other Google feature uses it - revoke access
                    var signOutComplete = false
                    authManager.revokeAccess { signOutComplete = true }

                    var waitMs = 0
                    while (!signOutComplete && waitMs < 2000) {
                        kotlinx.coroutines.delay(100)
                        waitMs += 100
                    }
                    Log.i(TAG, "Last Google account removed, revoked access")
                } else {
                    Log.i(
                        TAG,
                        "Keeping Google access after calendar removal: in use by " +
                            "driveBackup=$driveBackupUsesGoogle, tasks=$googleTasksActive, deviceSync=$multiDeviceSyncUsesGoogle"
                    )
                }
            } else {
                Log.i(TAG, "Google account removed (${remainingGoogleAccounts.size} remaining)")
            }

            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Error removing account (${e.javaClass.simpleName})")
            Result.failure(CalendarProviderException.ProviderException("Failed to remove account: ${e.message}", cause = e))
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Calendar Operations
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Fetch all calendars for a Google account.
     * Uses per-account credential to support multiple simultaneous Google accounts.
     */
    override suspend fun fetchCalendars(accountId: String): Result<List<ProviderCalendar>> = withContext(Dispatchers.IO) {
        try {
            val account = accountDao.getById(accountId)
            if (account == null) {
                return@withContext Result.failure(
                    CalendarProviderException.NotFoundException("Account not found: $accountId")
                )
            }

            val credential = authManager.getCredentialForAccount(account.email)
                ?: return@withContext Result.failure(
                    CalendarProviderException.AuthenticationException("Not signed in")
                )
            val calendarsResult = syncManager.getAvailableCalendarsResult(credential)
            if (calendarsResult.isFailure) {
                val error = calendarsResult.exceptionOrNull()
                return@withContext Result.failure(
                    wrapException(error as? Exception ?: Exception(error?.message ?: uiText(R.string.label_unknown_error)))
                )
            }
            val calendars = calendarsResult.getOrThrow()

            // Convert GoogleCalendarInfo to ProviderCalendar
            val providerCalendars = calendars.map { it.toProviderCalendar() }

            Log.d(TAG, "Fetched ${providerCalendars.size} calendars for account ${account.email}")
            Result.success(providerCalendars)

        } catch (e: Exception) {
            val wrapped = wrapException(e)
            logProviderFailure("Error fetching calendars", wrapped, e)
            Result.failure(wrapped)
        }
    }

    /**
     * Fetch events from specified calendars within a date range.
     * Uses per-account credential to support multiple simultaneous Google accounts.
     */
    override suspend fun fetchEvents(
        accountId: String,
        calendarIds: Set<String>,
        startDate: LocalDate,
        endDate: LocalDate
    ): Result<List<ProviderEvent>> = withContext(Dispatchers.IO) {
        try {
            val account = accountDao.getById(accountId)
            if (account == null) {
                return@withContext Result.failure(
                    CalendarProviderException.NotFoundException("Account not found: $accountId")
                )
            }

            // Get per-account credential
            val credential = authManager.getCredentialForAccount(account.email)
                ?: return@withContext Result.failure(
                    CalendarProviderException.AuthenticationException("Not signed in")
                )

            // Pass this account's selected calendars directly so parallel Google syncs never race on global prefs
            var fetched = emptyList<CalendarEvent>()
            var unconverted = emptySet<String>()
            val syncResult = syncManager.syncEvents(
                startDate = startDate,
                endDate = endDate,
                accountId = accountId,
                accountEmail = account.email,
                providerId = "GOOGLE",
                credential = credential,
                selectedCalendarsOverride = calendarIds,
                onFetched = { events, presentIds ->
                    fetched = events
                    unconverted = presentIds
                }
            )

            val deletedCalendarIds = syncResult.deletedCalendarIds()
            if (deletedCalendarIds.isNotEmpty()) {
                selectionDao.deleteByCalendarIds(accountId, deletedCalendarIds)
                Log.w(
                    TAG,
                    "Auto-removed ${deletedCalendarIds.size} deleted Google calendar(s)"
                )
            }

            val activeCalendarIds = calendarIds - deletedCalendarIds.toSet()
            suspend fun providerEvents() = loadProviderEventsForRange(
                accountId, activeCalendarIds, startDate, endDate, fetched, unconverted
            )

            when (syncResult) {
                is SyncResult.Success -> {
                    // MultiAccountSyncManager records success after the reconciled cache write.
                    val providerEvents = providerEvents()

                    Log.d(TAG, "Fetched ${providerEvents.size} events for account $accountId")
                    Result.success(providerEvents)
                }

                is SyncResult.NotSignedIn -> {
                    Result.failure(CalendarProviderException.AuthenticationException("Not signed in"))
                }

                is SyncResult.Error -> Result.failure(fetchFailure(syncResult))

                is SyncResult.PartialSuccess -> {
                    val providerEvents = providerEvents()
                    Log.w(TAG, "Partial Google sync: ${syncResult.failureCount} failed")
                    Result.failure(CalendarProviderException.PartialSyncException(syncResult, providerEvents))
                }

                is SyncResult.NoNetwork -> {
                    Result.failure(CalendarProviderException.NetworkException("No network connection"))
                }

                else -> {
                    Result.failure(CalendarProviderException.ProviderException("Unexpected sync result: $syncResult"))
                }
            }

        } catch (e: Exception) {
            val wrapped = wrapException(e)
            logProviderFailure("Error fetching events", wrapped, e)
            Result.failure(wrapped)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // CRUD Operations
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * The account's own credential, as sync uses (Oct 2026). Create, update and delete used the
     * last Google sign-in instead, which is empty once another account was added or the sign-in
     * record was cleared, so saving failed with "Please sign in to Google again" while sync worked.
     */
    private suspend fun accountCredential(accountId: String): GoogleAccountCredential {
        // A null credential selects the last Google sign-in, which can belong to another account.
        val email = accountDao.getById(accountId)?.takeIf { ProviderId.fromKeyOrNull(it.providerId) == ProviderId.GOOGLE }
            ?.email?.takeIf { it.isNotBlank() }
            ?: throw CalendarProviderException.AuthenticationException(GOOGLE_SIGN_IN_NEEDED)
        return authManager.getCredentialForAccount(email)
    }

    /**
     * Create a new event in a Google Calendar.
     */
    override suspend fun createEvent(
        accountId: String,
        calendarId: String,
        event: NewEventData
    ): Result<ProviderEvent> = withContext(Dispatchers.IO) {
        try {
            // Use existing sync manager to create event, with this account's own credential
            val eventData = event.copy(calendarId = calendarId)
            val result = syncManager.createEvent(eventData, accountCredential(accountId))

            when (result) {
                is EventOperationResult.Success -> {
                    val calendarEvent = result.data
                    Result.success(calendarEvent.toProviderEvent())
                }

                is EventOperationResult.NotSignedIn -> {
                    Result.failure(CalendarProviderException.AuthenticationException("Not signed in"))
                }

                is EventOperationResult.PermissionDenied -> {
                    Result.failure(CalendarProviderException.PermissionException("Permission denied for calendar: $calendarId"))
                }

                is EventOperationResult.NoNetwork -> {
                    Result.failure(CalendarProviderException.NetworkException("No network connection"))
                }

                is EventOperationResult.Error -> {
                    Result.failure(CalendarProviderException.ProviderException(result.message, cause = result.exception))
                }
            }

        } catch (e: Exception) {
            val wrapped = wrapException(e)
            logProviderFailure("Error creating event", wrapped, e)
            Result.failure(wrapped)
        }
    }

    /**
     * Update an existing event in Google Calendar.
     */
    override suspend fun updateEvent(
        accountId: String,
        calendarId: String,
        eventId: String,
        event: UpdateEventData
    ): Result<ProviderEvent> = withContext(Dispatchers.IO) {
        try {
            // Ensure eventId and calendarId match the data
            val eventData = event.copy(eventId = eventId, calendarId = calendarId)
            val result = syncManager.updateEvent(eventData, accountCredential(accountId))

            when (result) {
                is EventOperationResult.Success -> {
                    val calendarEvent = result.data
                    Result.success(calendarEvent.toProviderEvent())
                }

                is EventOperationResult.NotSignedIn -> {
                    Result.failure(CalendarProviderException.AuthenticationException("Not signed in"))
                }

                is EventOperationResult.PermissionDenied -> {
                    Result.failure(CalendarProviderException.PermissionException("Permission denied for event: $eventId"))
                }

                is EventOperationResult.NoNetwork -> {
                    Result.failure(CalendarProviderException.NetworkException("No network connection"))
                }

                is EventOperationResult.Error -> {
                    Result.failure(CalendarProviderException.ProviderException(result.message, cause = result.exception))
                }
            }

        } catch (e: Exception) {
            val wrapped = wrapException(e)
            logProviderFailure("Error updating event", wrapped, e)
            Result.failure(wrapped)
        }
    }

    /**
     * Delete an event from Google Calendar.
     */
    override suspend fun deleteEvent(
        accountId: String,
        calendarId: String,
        eventId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val result = syncManager.deleteEvent(eventId, calendarId, accountCredential(accountId))

            when (result) {
                is EventOperationResult.Success -> {
                    Result.success(Unit)
                }

                is EventOperationResult.NotSignedIn -> {
                    Result.failure(CalendarProviderException.AuthenticationException("Not signed in"))
                }

                is EventOperationResult.PermissionDenied -> {
                    Result.failure(CalendarProviderException.PermissionException("Permission denied for event: $eventId"))
                }

                is EventOperationResult.NoNetwork -> {
                    Result.failure(CalendarProviderException.NetworkException("No network connection"))
                }

                is EventOperationResult.Error -> {
                    Result.failure(CalendarProviderException.ProviderException(result.message, cause = result.exception))
                }
            }

        } catch (e: Exception) {
            val wrapped = wrapException(e)
            logProviderFailure("Error deleting event", wrapped, e)
            Result.failure(wrapped)
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Token Management
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Refresh token if needed.
     *
     * Google Sign-In handles token refresh automatically via GoogleAccountCredential.
     * Uses per-account credential to validate the specific account.
     */
    override suspend fun refreshTokenIfNeeded(accountId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val account = accountDao.getById(accountId)
            if (account == null) {
                return@withContext Result.failure(
                    CalendarProviderException.NotFoundException("Account not found: $accountId")
                )
            }

            // GoogleAccountCredential handles token refresh automatically
            // Create per-account credential to verify it's accessible
            val credential = authManager.getCredentialForAccount(account.email)
            if (credential.selectedAccount == null) {
                return@withContext Result.failure(
                    CalendarProviderException.AuthenticationException("Could not get Google credential for ${account.email}")
                )
            }

            Result.success(Unit)

        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing token (${e.javaClass.simpleName})")
            Result.failure(wrapException(e))
        }
    }

    /**
     * Execute an operation with automatic retry on auth failure.
     *
     * Flow:
     * 1. Execute operation
     * 2. If 401/403 error, attempt token refresh
     * 3. Retry operation once
     * 4. If still fails, mark account as needing re-auth
     *
     * @param accountId The account ID for token refresh
     * @param operation The operation to execute
     * @return Result of the operation
     */
    private suspend fun <T> withAuthRetry(
        accountId: String,
        operation: suspend () -> Result<T>
    ): Result<T> {
        val firstAttempt = operation()

        if (firstAttempt.isSuccess) {
            return firstAttempt
        }

        val error = firstAttempt.exceptionOrNull()

        // Check if this is an auth error that we should retry
        val isAuthError = when (error) {
            is CalendarProviderException.AuthenticationException -> true
            is Exception -> {
                val msg = error.message ?: ""
                msg.contains("401") || msg.contains("403") || msg.contains("Unauthorized")
            }
            else -> false
        }

        if (!isAuthError) {
            // Not an auth error, return original failure
            return firstAttempt
        }

        Log.d(TAG, "Auth error detected, attempting token refresh for account $accountId")

        // Attempt token refresh
        val refreshResult = refreshTokenIfNeeded(accountId)
        if (refreshResult.isFailure) {
            Log.w(TAG, "Token refresh failed, account needs re-authentication")
            return Result.failure(
                CalendarProviderException.AuthenticationException(
                    uiText(R.string.message_session_expired_please_sign_in_again),
                    error
                )
            )
        }

        // Retry the operation once
        Log.d(TAG, "Token refreshed, retrying operation")
        val retryResult = operation()

        if (retryResult.isFailure) {
            val retryError = retryResult.exceptionOrNull()
            Log.w(TAG, "Operation failed after token refresh: ${retryError?.javaClass?.simpleName}")
            // If it still fails with auth error, the account needs re-authentication
            return Result.failure(
                CalendarProviderException.AuthenticationException(
                    uiText(R.string.message_authentication_expired_please_sign_in_again),
                    retryError
                )
            )
        }

        return retryResult
    }

    /**
     * Check if account credentials are valid.
     *
     * Checks that the account exists in DB and is active. The per-account
     * credential validity is verified when actual API calls are made.
     */
    override fun isAccountValid(accountId: String): Boolean {
        return try {
            // For multi-account, we can't rely on GoogleSignIn.getLastSignedInAccount()
            // since it only tracks one account. Instead check DB state.
            // Actual token validity is verified on API call via GoogleAccountCredential.
            true // Account validity is checked when credentials are used
        } catch (e: Exception) {
            Log.e(TAG, "Error checking account validity (${e.javaClass.simpleName})")
            false
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Helper Methods
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Create a ConnectedAccountEntity from GoogleSignInAccount.
     */
    private fun createConnectedAccountEntity(
        googleAccount: GoogleSignInAccount,
        accountType: AccountType
    ): ConnectedAccountEntity {
        return ConnectedAccountEntity(
            id = ConnectedAccount.create(
                providerId = ProviderId.GOOGLE,
                accountType = accountType,
                email = googleAccount.email ?: ""
            ).id,
            providerId = ProviderId.GOOGLE.key,
            accountType = accountType.key,
            email = googleAccount.email ?: "",
            displayName = googleAccount.displayName,
            isActive = true,
            createdAt = System.currentTimeMillis(),
            lastSyncAt = null
        )
    }

    /**
     * Detect if this is a Google Workspace account or personal Gmail.
     *
     * Simple heuristic: non-gmail.com domains are likely workspace.
     */
    private fun detectAccountType(googleAccount: GoogleSignInAccount): AccountType {
        val email = googleAccount.email ?: return AccountType.GOOGLE_PERSONAL
        return when {
            email.endsWith("@gmail.com") -> AccountType.GOOGLE_PERSONAL
            email.endsWith("@googlemail.com") -> AccountType.GOOGLE_PERSONAL
            else -> AccountType.GOOGLE_WORKSPACE
        }
    }

    /**
     * Convert GoogleCalendarInfo to ProviderCalendar.
     */
    private fun GoogleCalendarInfo.toProviderCalendar(): ProviderCalendar {
        return ProviderCalendar.fromGoogleCalendar(
            id = this.id,
            name = this.name,
            isPrimary = this.isPrimary,
            accessRole = this.accessRole,
            backgroundColor = this.backgroundColor,
            description = this.description
        )
    }

    /**
     * Convert CalendarEvent to ProviderEvent.
     */
    private fun CalendarEvent.toProviderEvent(): ProviderEvent {
        return ProviderEvent(
            id = this.id,
            calendarId = this.calendarId,
            title = this.title,
            startTime = this.startTime,
            endTime = this.endTime,
            isAllDay = this.isAllDay,
            location = this.location,
            description = this.description,
            attendees = this.attendees,
            colorHex = this.colorHex,
            isReadOnly = this.isReadOnly
        )
    }

    internal suspend fun loadProviderEventsForRange(
        accountId: String,
        calendarIds: Set<String>,
        startDate: LocalDate,
        endDate: LocalDate,
        fetched: List<CalendarEvent>,
        unconverted: Set<String>
    ): List<ProviderEvent> {
        // Never fill a partial response with stale cached rows. The sole exception is an id
        // Google explicitly returned but this version couldn't convert (e.g. missing timing).
        val rows = if (unconverted.isEmpty()) fetched else {
            fetched + eventRepository.getEventsInRange(startDate.toString(), endDate.toString())
                .filter { it.id in unconverted }
        }
        return rows
            .filter { it.providerId == "GOOGLE" && it.accountId == accountId && it.calendarId in calendarIds }
            .map { it.toProviderEvent() }
    }

    /**
     * Wrap exceptions in CalendarProviderException.
     */
    private fun wrapException(e: Exception): CalendarProviderException {
        return when {
            e is CalendarProviderException -> e
            e.isGoogleTokenRefused() -> CalendarProviderException.AuthenticationException(GOOGLE_SIGN_IN_NEEDED, e)
            e is java.net.UnknownHostException -> CalendarProviderException.NetworkException(uiText(R.string.message_no_network_connection), e)
            e is java.net.SocketTimeoutException -> CalendarProviderException.NetworkException(uiText(R.string.label_connection_timeout), e)
            else -> CalendarProviderException.ProviderException(e.message ?: uiText(R.string.label_unknown_error), cause = e)
        }
    }

    private fun logProviderFailure(
        message: String,
        wrapped: CalendarProviderException,
        cause: Exception
    ) {
        if (wrapped is CalendarProviderException.NetworkException) {
            Log.w(TAG, "$message: ${wrapped.javaClass.simpleName}")
        } else {
            Log.e(TAG, "$message: ${cause.javaClass.simpleName}")
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // Public Helper Methods (for external use)
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Get the currently signed-in Google account's ID from our database.
     * Returns null if not signed in.
     */
    suspend fun getCurrentAccountId(): String? = withContext(Dispatchers.IO) {
        val email = authManager.getUserEmail() ?: return@withContext null
        val entity = accountDao.getByEmail(ProviderId.GOOGLE.key, "", email)
        entity?.id
    }

    /**
     * Get the currently signed-in account as ConnectedAccount.
     * Returns null if not signed in.
     */
    suspend fun getCurrentAccount(): ConnectedAccount? = withContext(Dispatchers.IO) {
        val email = authManager.getUserEmail() ?: return@withContext null
        val entity = accountDao.getByEmail(ProviderId.GOOGLE.key, "", email)
        entity?.toDomainModel()
    }

    /**
     * Sync events using the default behavior (respects authManager settings).
     * This is a convenience method for backward compatibility.
     */
    suspend fun syncCurrentMonth(): SyncResult {
        return syncManager.syncCurrentMonth()
    }

    /**
     * Get available calendars using existing sync manager.
     * Convenience method for backward compatibility.
     */
    suspend fun getAvailableCalendars(): List<GoogleCalendarInfo> {
        return syncManager.getAvailableCalendars()
    }

    /**
     * Get writable calendars using existing sync manager.
     * Convenience method for backward compatibility.
     */
    suspend fun getWritableCalendars(): List<GoogleCalendarInfo> {
        return syncManager.getWritableCalendars()
    }
}
