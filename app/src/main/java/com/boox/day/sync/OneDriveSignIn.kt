package com.boox.day.sync

import android.app.Activity
import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.NetworkState
import com.boox.day.api.NetworkStatus
import com.boox.day.api.ai.AiProblem
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.model.AccountType
import com.boox.day.data.model.ProviderId
import com.boox.day.sync.microsoft.MicrosoftScopes
import com.boox.day.sync.outlook.AccountNotFoundException
import com.boox.day.sync.outlook.OutlookAuthManager
import com.boox.day.sync.outlook.SignInCancelledException
import com.boox.day.sync.provider.OutlookCalendarProvider
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalDeclinedScopeException
import com.microsoft.identity.client.exception.MsalIntuneAppProtectionPolicyRequiredException
import com.microsoft.identity.client.exception.MsalUnsupportedBrokerException
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Microsoft account for OneDrive backup, picked on the backup screen (owner decision 86, Nov
 * 2026): an Outlook account already in Calendar Accounts (Microsoft shows only its consent page),
 * or any personal, work or school account. Only the backup permissions are asked for.
 */
internal object OneDriveSignIn {

    /** The Outlook accounts in Calendar Accounts this tablet is still signed in to, offered first. */
    suspend fun calendarAccounts(context: Context, outlook: OutlookAuthManager): List<OneDriveAccount> =
        withContext(Dispatchers.IO) {
            try {
                if (outlook.initialize().isFailure) return@withContext emptyList()
                AppDatabase.getDatabase(context).connectedAccountDao()
                    .getAccountsByProvider(ProviderId.OUTLOOK.key)
                    .mapNotNull { row ->
                        OutlookCalendarProvider.msalAccountIdOf(context, row.id)
                            ?.takeIf { outlook.hasAccount(it) }
                            ?.let { OneDriveAccount(it, row.email) }
                    }
                    .distinctBy { it.msalAccountId }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // MSAL's account list can throw; then only the new sign-ins are offered
                Log.w(TAG, "Calendar accounts not read: ${e.javaClass.simpleName}")
                emptyList()
            }
        }

    /** Asks Microsoft to let [account] (from Calendar Accounts) keep BooxDay's backups too. */
    suspend fun useCalendarAccount(activity: Activity, outlook: OutlookAuthManager, account: OneDriveAccount): Result<OneDriveAccount> {
        outlook.initialize().onFailure { return Result.failure(it) }
        val id = outlook.requestScopes(activity, account.msalAccountId, MicrosoftScopes.BACKUP).getOrElse { return Result.failure(it) }
        // The user may pick another account on Microsoft's page: keep the one that came back
        if (id == account.msalAccountId) return Result.success(account)
        return try {
            Result.success(OneDriveAccount(id, outlook.getMsalAccounts().firstOrNull { it.id == id }?.username.orEmpty()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** A new sign-in, personal or work/school, asking only for OneDrive backup. */
    suspend fun signIn(activity: Activity, outlook: OutlookAuthManager, type: AccountType): Result<OneDriveAccount> {
        outlook.initialize().onFailure { return Result.failure(it) }
        return outlook.signInInteractive(activity, type, MicrosoftScopes.BACKUP)
            .map { OneDriveAccount(it.msalAccountId, it.email) }
    }

    /** Why the sign-in didn't work, in the user's words. */
    fun errorText(e: Throwable, network: NetworkState = NetworkStatus.current()): String = when {
        e is SignInCancelledException -> uiText(R.string.message_sign_in_was_cancelled)
        e is AccountNotFoundException -> uiText(R.string.message_this_tablet_isn_t_signed_in_to_that)
        e is MsalDeclinedScopeException -> uiText(R.string.message_microsoft_didn_t_allow_booxday_to_use_onedrive)
        e is MsalUnsupportedBrokerException -> uiText(R.string.message_this_work_account_needs_microsoft_authenticator_or_company)
        e is MsalIntuneAppProtectionPolicyRequiredException -> uiText(R.string.message_your_organization_allows_only_company_approved_apps_to)
        network == NetworkState.NONE -> AiProblem.NO_NETWORK.message
        network == NetworkState.NO_INTERNET -> AiProblem.NO_INTERNET.message
        e is MsalClientException && e.errorCode in NETWORK_CODES ->
            uiText(R.string.message_couldn_t_reach_microsoft_check_the_internet_connection)
        else -> uiText(R.string.message_microsoft_sign_in_failed_2)
    }

    private val NETWORK_CODES = setOf("device_network_not_available", "io_error")
    private const val TAG = "OneDriveSignIn"
}
