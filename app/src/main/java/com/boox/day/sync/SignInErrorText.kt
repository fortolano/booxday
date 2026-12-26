package com.boox.day.sync

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.NetworkState
import com.boox.day.api.NetworkStatus
import com.boox.day.api.ai.AiProblem

/**
 * Google sign-in failures in the user's words (Oct 2026). Before this the calendar accounts showed
 * "Sign-in failed: Sign-in failed: 10: " (reported 21 Jan), a cancelled sign-in showed nothing (a
 * sign-in "loop", reported 14 Dec), and a failed Google Drive sign-in for backups showed nothing.
 * Codes are GoogleSignInStatusCodes / CommonStatusCodes.
 */
object SignInErrorText {
    const val NETWORK_ERROR = 7
    const val DEVELOPER_ERROR = 10
    const val SIGN_IN_FAILED = 12500
    const val CANCELLED = 12501
    const val IN_PROGRESS = 12502

    /** The text for a Google sign-in that ended with [statusCode] (null: no code, an unexpected error). */
    fun google(statusCode: Int?, network: NetworkState = NetworkStatus.current()): String = when {
        statusCode == CANCELLED -> uiText(R.string.message_sign_in_was_cancelled)
        statusCode == IN_PROGRESS -> uiText(R.string.message_sign_in_is_already_in_progress)
        // Offline, any other failure is about the connection: the same words as the AI features
        network == NetworkState.NONE -> AiProblem.NO_NETWORK.message
        network == NetworkState.NO_INTERNET -> AiProblem.NO_INTERNET.message
        statusCode == NETWORK_ERROR -> uiText(R.string.message_couldn_t_reach_google_check_the_internet_connection)
        statusCode == DEVELOPER_ERROR ->
            uiText(R.string.message_google_didn_t_accept_booxday_s_sign_in) +
                uiText(R.string.message_not_your_account_please_report_it_on_github)
        statusCode == SIGN_IN_FAILED ->
            uiText(R.string.message_google_sign_in_failed_turn_on_google_play) +
                uiText(R.string.message_services_is_up_to_date_then_try_again)
        statusCode == null -> uiText(R.string.message_google_sign_in_failed)
        else -> uiText(R.string.message_google_sign_in_failed_code, statusCode)
    }
}
