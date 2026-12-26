package com.boox.day.api.ai

import com.boox.day.R
import com.boox.day.i18n.uiText

/**
 * Token usage statistics from the API response.
 */
data class TokenUsage(
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int
)

/**
 * Sealed class representing AI API responses.
 * Provides type-safe handling of success and various error conditions.
 */
sealed class AiResponse<out T> {

    /**
     * Successful response containing the AI-generated content.
     */
    data class Success<T>(
        val data: T,
        val model: String,
        val usage: TokenUsage?
    ) : AiResponse<T>()

    /**
     * Error responses with granular error types for proper handling.
     */
    sealed class Error : AiResponse<Nothing>() {
        abstract val message: String

        /** API returned an error (non-2xx response or error in body) */
        data class ApiError(
            val code: Int?,
            override val message: String
        ) : Error()

        /** Network failure (timeout, no connection, etc.) */
        data class NetworkError(
            override val message: String,
            val cause: Throwable?
        ) : Error()

        /** Rate limit exceeded (HTTP 429) */
        data class RateLimitError(
            override val message: String,
            val retryAfterSeconds: Int?
        ) : Error()

        /** Invalid request format or parameters (HTTP 400) */
        data class InvalidRequest(
            override val message: String
        ) : Error()

        /** API returned success but no content in response */
        data class NoContent(
            override val message: String = uiText(R.string.message_no_content_in_response)
        ) : Error()

        /** AI services temporarily unavailable (no API key, server unreachable) */
        data class ServiceUnavailable(
            override val message: String = uiText(R.string.message_our_ai_hamsters_are_taking_a_power_nap)
        ) : Error() {
            companion object {
                /** Friendly messages for different scenarios */
                fun noApiKey() = ServiceUnavailable(
                    uiText(R.string.message_our_ai_hamsters_are_taking_a_power_nap_2) +
                    uiText(R.string.message_we_couldn_t_connect_to_our_ai_services) +
                    uiText(R.string.message_please_check_your_internet_connection_or_try_again)
                )

                fun serverUnreachable() = ServiceUnavailable(
                    uiText(R.string.message_the_ai_hamsters_can_t_find_their_way) +
                    uiText(R.string.message_our_servers_seem_to_be_having_a_moment) +
                    uiText(R.string.message_please_try_again_shortly_they_usually_wake_up)
                )
            }
        }

        // The user's own OpenRouter key (Oct 2026): problems no other model or retry can fix

        /** No OpenRouter key saved: AI features need the user's own key */
        data class NoApiKey(
            override val message: String = uiText(R.string.message_add_your_openrouter_key_in_ai_settings_to)
        ) : Error()

        /** OpenRouter did not accept the saved key (HTTP 401) */
        data class KeyRejected(
            override val message: String = uiText(R.string.message_openrouter_did_not_accept_your_key_check_it)
        ) : Error()

        /**
         * OpenRouter refused a paid request for credit (HTTP 402). [limitSource] and [reason] are
         * OpenRouter's (Oct 2026): no credit left, the key's spending limit, or a request too big
         * for the credit OpenRouter holds while requests run. Free models are not refused this way.
         */
        data class OutOfCredit(
            override val message: String = NO_CREDIT_MESSAGE,
            val limitSource: String? = null,
            val reason: String? = null
        ) : Error() {
            /** True when the account or key can't pay for paid models now, not just this request */
            val isAccountOutOfCredit: Boolean
                get() = limitSource != IN_FLIGHT_BUDGET && reason != WEIGHT_EXCEEDS_BUDGET

            companion object {
                val NO_CREDIT_MESSAGE: String get() = uiText(R.string.message_your_openrouter_account_is_out_of_credit_add)
                private const val IN_FLIGHT_BUDGET = "openrouter_in_flight_budget"
                private const val KEY_LIMIT = "openrouter_key_limit"
                private const val WEIGHT_EXCEEDS_BUDGET = "weight_exceeds_budget"

                fun from(limitSource: String?, reason: String?) = OutOfCredit(
                    message = when {
                        limitSource == IN_FLIGHT_BUDGET ->
                            uiText(R.string.message_too_many_paid_ai_requests_are_running_for)
                        reason == WEIGHT_EXCEEDS_BUDGET ->
                            uiText(R.string.message_this_request_is_too_big_for_your_openrouter)
                        limitSource == KEY_LIMIT ->
                            uiText(R.string.message_this_openrouter_key_has_reached_its_spending_limit)
                        else -> NO_CREDIT_MESSAGE
                    },
                    limitSource = limitSource,
                    reason = reason
                )
            }
        }
    }

    // Convenience properties
    val isSuccess: Boolean get() = this is Success
    val isError: Boolean get() = this is Error

    /** Returns the data if successful, null otherwise */
    fun getOrNull(): T? = (this as? Success)?.data

    /** Returns the error if failed, null otherwise */
    fun errorOrNull(): Error? = this as? Error

    /**
     * Transforms the response using the appropriate handler.
     */
    inline fun <R> fold(
        onSuccess: (T) -> R,
        onError: (Error) -> R
    ): R = when (this) {
        is Success -> onSuccess(data)
        is Error -> onError(this)
    }

    /**
     * Executes action if successful, returns self for chaining.
     */
    inline fun onSuccess(action: (T) -> Unit): AiResponse<T> {
        if (this is Success) action(data)
        return this
    }

    /**
     * Executes action if error, returns self for chaining.
     */
    inline fun onError(action: (Error) -> Unit): AiResponse<T> {
        if (this is Error) action(this)
        return this
    }
}
