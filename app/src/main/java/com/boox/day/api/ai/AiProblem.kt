package com.boox.day.api.ai

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.NetworkState
import com.boox.day.api.NetworkStatus
import com.boox.day.ocr.OcrQuotaManager
import java.net.SocketTimeoutException
import kotlin.coroutines.cancellation.CancellationException

private const val MONTHLY_READS = OcrQuotaManager.MONTHLY_AI_READ_LIMIT

/**
 * Why an AI request failed, in the user's words (Oct 2026). Before this, no Wi-Fi, OpenRouter being
 * down and a model's bad answer all showed "AI service temporarily unavailable", and search indexing
 * counted being offline as a fault of the page (3 of them and the page was never read again).
 *
 * [message] is for dialogs, [shortText] for a status line ("Handwriting not read yet: no internet").
 * [indexingWaits]: search indexing waits and tries again later instead of counting a page failure,
 * because the problem is not the page's.
 */
enum class AiProblem(private val full: () -> String, private val short: () -> String, val indexingWaits: Boolean) {
    NO_NETWORK(
        { uiText(R.string.message_no_internet_turn_on_wi_fi_then_try) },
        { uiText(R.string.message_no_internet_wi_fi_is_off) },
        indexingWaits = true
    ),
    NO_INTERNET(
        { uiText(R.string.message_wi_fi_is_connected_but_there_is_no) },
        { uiText(R.string.message_no_internet_wi_fi_has_no_connection) },
        indexingWaits = true
    ),
    OPENROUTER_UNREACHABLE(
        { uiText(R.string.message_can_t_reach_openrouter_check_the_internet_connection) },
        { uiText(R.string.message_can_t_reach_openrouter) },
        indexingWaits = true
    ),
    OPENROUTER_DOWN(
        { uiText(R.string.message_openrouter_isn_t_answering_right_now_try_again) },
        { uiText(R.string.message_openrouter_isn_t_answering) },
        indexingWaits = true
    ),
    OPENROUTER_BUSY(
        { uiText(R.string.message_openrouter_is_busy_try_again_in_a_minute) },
        { uiText(R.string.message_openrouter_is_busy) },
        indexingWaits = true
    ),
    NO_KEY({ AiResponse.Error.NoApiKey().message }, { uiText(R.string.message_no_openrouter_key) }, indexingWaits = true),
    KEY_REJECTED({ AiResponse.Error.KeyRejected().message }, { uiText(R.string.message_openrouter_key_not_accepted) }, indexingWaits = true),
    NO_CREDIT({ AiResponse.Error.OutOfCredit.NO_CREDIT_MESSAGE }, { uiText(R.string.message_no_openrouter_credit) }, indexingWaits = true),

    /** The AI Features switch is off (Oct 2026): nothing goes to OpenRouter, page reading included */
    AI_OFF(
        { uiText(R.string.message_ai_features_is_off_turn_it_on_in) },
        { uiText(R.string.message_ai_features_is_off) },
        indexingWaits = true
    ),

    /** BooxDay's own cap on AI page reads for search (OcrQuotaManager): the rest wait for next month */
    MONTHLY_LIMIT(
        { uiText(R.string.message_booxday_reads_up_to_pages_a_month_with, MONTHLY_READS) },
        { uiText(R.string.message_monthly_limit_of_ai_page_reads_reached, MONTHLY_READS) },
        indexingWaits = true
    ),

    /** The request reached a model, which refused it or gave no usable answer */
    MODEL_FAILED(
        { uiText(R.string.message_the_ai_model_couldn_t_answer_this_try) },
        { uiText(R.string.message_the_ai_model_couldn_t_read_it) },
        indexingWaits = false
    );

    val message: String get() = full()
    val shortText: String get() = short()

    companion object {

        fun of(error: AiResponse.Error, network: NetworkState = NetworkStatus.current()): AiProblem = when (error) {
            is AiResponse.Error.NetworkError -> connectionProblem(network, error.cause)
            is AiResponse.Error.RateLimitError -> OPENROUTER_BUSY
            is AiResponse.Error.ServiceUnavailable -> OPENROUTER_DOWN
            is AiResponse.Error.ApiError ->
                if (error.code != null && (error.code >= 500 || error.code == 408)) OPENROUTER_DOWN else MODEL_FAILED
            is AiResponse.Error.NoApiKey -> NO_KEY
            is AiResponse.Error.KeyRejected -> KEY_REJECTED
            is AiResponse.Error.OutOfCredit -> NO_CREDIT
            is AiResponse.Error.InvalidRequest,
            is AiResponse.Error.NoContent -> MODEL_FAILED
        }

        /** No answer within the time allowed (a request timeout, or a feature's own time limit). */
        fun timedOut(network: NetworkState = NetworkStatus.current()): AiProblem =
            connectionProblem(network, SocketTimeoutException())

        /** The text to show for [error]: key and credit errors keep their own, more specific words. */
        fun messageFor(error: AiResponse.Error, network: NetworkState = NetworkStatus.current()): String = when (error) {
            is AiResponse.Error.NoApiKey,
            is AiResponse.Error.KeyRejected,
            is AiResponse.Error.OutOfCredit -> error.message
            else -> of(error, network).message
        }

        private fun connectionProblem(network: NetworkState, cause: Throwable?): AiProblem = when (network) {
            NetworkState.NONE -> NO_NETWORK
            NetworkState.NO_INTERNET -> NO_INTERNET
            // Online: a timeout means OpenRouter or the model is slow; anything else (DNS, refused
            // connection) means OpenRouter can't be reached from here
            NetworkState.ONLINE, NetworkState.UNKNOWN ->
                if (cause is SocketTimeoutException || cause is CancellationException) OPENROUTER_DOWN
                else OPENROUTER_UNREACHABLE
        }
    }
}
