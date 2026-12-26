package com.boox.day.ai

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import androidx.annotation.VisibleForTesting
import com.boox.day.api.AiPickStatus
import com.boox.day.api.OpenRouterAccount
import com.boox.day.api.ai.AiModel
import com.boox.day.api.ai.AiProblem
import com.boox.day.api.ai.AiRequest
import com.boox.day.api.ai.AiResponse
import com.boox.day.api.ai.AiClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Implements the **Rule of 3+3** for AI service calls:
 * - The job's models from ModelConfigProvider (the user's pick, then BooxDay's choice)
 * - 3 cycles through those models with 500ms delay between cycles
 * - User-friendly error when all attempts fail
 *
 * The user's own OpenRouter key (Oct 2026): a missing or rejected key stops at once. When
 * OpenRouter refuses a paid model for credit, only free models are tried after it, and accounts
 * without credit get one pass (free models allow 50 requests a day).
 */
object AiRetryExecutor {
    private const val TAG = "AiRetryExecutor"

    /** Number of complete cycles through all models */
    private const val MAX_CYCLES = 3

    /** Delay between cycles in milliseconds */
    private const val INTER_CYCLE_DELAY_MS = 500L

    /** User-friendly error message when all attempts fail */
    val SERVICE_UNAVAILABLE_MESSAGE: String get() = uiText(R.string.message_ai_service_temporarily_unavailable_please_try_again_later)

    /** Why a try failed when the model answered in a shape the feature can't read (LastAiProblem). */
    const val UNUSABLE_ANSWER = "answer not in the expected format"

    /** Sends one request (request, promptForKey); unit tests replace it. */
    @VisibleForTesting
    internal var send: suspend (AiRequest, Boolean) -> AiResponse<String> =
        { request, promptForKey -> AiClient.execute(request, promptForKey) }

    /**
     * Result of an AI execution with retry logic.
     */
    sealed class RetryResult<out T> {
        data class Success<T>(val data: T, val model: AiModel, val cycle: Int, val attempt: Int) : RetryResult<T>()
        data class Failure(val message: String, val lastError: String?) : RetryResult<Nothing>()
    }

    /**
     * Execute an AI request with 3×3 retry logic.
     *
     * @param models List of models to try (typically 3 from ModelConfigProvider)
     * @param buildRequest Lambda that builds the AiRequest for a given model
     * @param processResponse Lambda that processes a successful response, returns null if response is invalid
     * @return RetryResult with success data or failure message
     */
    suspend fun <T> execute(
        models: List<AiModel>,
        buildRequest: (AiModel) -> AiRequest,
        processResponse: (AiResponse.Success<String>, AiModel) -> T?
    ): RetryResult<T> {
        if (models.isEmpty()) {
            Log.e(TAG, "No models provided for retry execution")
            return RetryResult.Failure(SERVICE_UNAVAILABLE_MESSAGE, uiText(R.string.message_no_models_configured))
        }

        var lastError: String? = null
        // What the user is told if every attempt fails (Oct 2026: no Wi-Fi, OpenRouter down or a
        // model's bad answer all said "temporarily unavailable" before)
        var lastProblem: AiProblem? = null
        var totalAttempts = 0
        var creditRefusal: AiResponse.Error.OutOfCredit? = null
        // No credit: one pass, to save the free models' daily allowance
        var cycles = if (OpenRouterAccount.isFreeOnly()) 1 else MAX_CYCLES

        for (cycle in 1..MAX_CYCLES) {
            if (cycle > cycles) break
            coroutineContext.ensureActive()
            Log.d(TAG, "Starting cycle $cycle/$cycles")
            var cycleRetryAfterMs = 0L

            for ((index, model) in models.withIndex()) {
                coroutineContext.ensureActive()
                // After a credit refusal only free models can answer
                if (creditRefusal != null && !OpenRouterAccount.isFreeModel(model.id)) continue
                totalAttempts++
                val attemptInCycle = index + 1
                Log.d(TAG, "Cycle $cycle, attempt $attemptInCycle/${models.size}: ${model.displayName}")

                val request = buildRequest(model)

                when (val response = send(request, true)) {
                    is AiResponse.Success -> {
                        val result = processResponse(response, model)
                        if (result != null) {
                            Log.i(TAG, "Success on cycle $cycle, attempt $attemptInCycle (${model.displayName})")
                            return RetryResult.Success(result, model, cycle, attemptInCycle)
                        } else {
                            Log.w(TAG, "${model.displayName} returned invalid response, trying next...")
                            lastError = uiText(R.string.message_invalid_response_from, model.displayName)
                            lastProblem = AiProblem.MODEL_FAILED
                            AiPickStatus.noteUnusableAnswer(model)
                            com.boox.day.api.ai.LastAiProblem.noteTry(request, UNUSABLE_ANSWER)
                        }
                    }
                    is AiResponse.Error.RateLimitError -> {
                        Log.w(TAG, "${model.displayName} rate limited (retryAfter=${response.retryAfterSeconds}s)")
                        response.retryAfterSeconds?.let { sec ->
                            cycleRetryAfterMs = maxOf(cycleRetryAfterMs, (sec * 1000L).coerceAtMost(15_000L))
                        }
                        lastError = uiText(R.string.label_rate_limited)
                        lastProblem = AiProblem.of(response)
                    }
                    is AiResponse.Error.NetworkError -> {
                        Log.w(TAG, "${model.displayName} network error (${response.cause?.javaClass?.simpleName ?: "unknown"})")
                        lastError = uiText(R.string.label_network_error)
                        lastProblem = AiProblem.of(response)
                    }
                    is AiResponse.Error.ServiceUnavailable -> {
                        Log.w(TAG, "${model.displayName} service unavailable")
                        return RetryResult.Failure(response.message, uiText(R.string.label_service_unavailable))
                    }
                    // The user's own key: missing or rejected. No other model can help.
                    is AiResponse.Error.NoApiKey,
                    is AiResponse.Error.KeyRejected -> {
                        Log.w(TAG, "OpenRouter key problem (${response.javaClass.simpleName})")
                        return RetryResult.Failure(response.message, response.javaClass.simpleName)
                    }
                    // Refused for credit: free models still work (before Oct 2026 this ended here,
                    // so an account without credit never reached the free models)
                    is AiResponse.Error.OutOfCredit -> {
                        Log.w(TAG, "${model.displayName} refused for credit (source=${response.limitSource})")
                        creditRefusal = response
                        lastError = "OutOfCredit"
                        if (models.none { OpenRouterAccount.isFreeModel(it.id) }) {
                            return RetryResult.Failure(response.message, "OutOfCredit")
                        }
                        cycles = minOf(cycles, cycle + 1)
                    }
                    is AiResponse.Error -> {
                        val code = (response as? AiResponse.Error.ApiError)?.code
                        Log.w(TAG, "${model.displayName} error (${response.javaClass.simpleName}${code?.let { ", HTTP $it" } ?: ""})")
                        lastError = "${response.javaClass.simpleName}${code?.let { "($it)" } ?: ""}"
                        lastProblem = AiProblem.of(response)
                    }
                }
            }

            // Wait between cycles (but not after the last cycle); honor Retry-After when longer
            if (cycle < cycles) {
                val waitMs = maxOf(INTER_CYCLE_DELAY_MS, cycleRetryAfterMs)
                Log.d(TAG, "Cycle $cycle complete, waiting ${waitMs}ms before next cycle...")
                delay(waitMs)
            }
        }

        Log.e(TAG, "All $totalAttempts attempts failed (last=${lastError ?: "none"})")
        // A credit refusal says what to do (add credit); the free models' errors usually don't
        return RetryResult.Failure(creditRefusal?.message ?: lastProblem?.message ?: SERVICE_UNAVAILABLE_MESSAGE, lastError)
    }

    /**
     * Simplified execute for cases where response validation is straightforward.
     * Returns the raw response data string on success.
     */
    suspend fun executeSimple(
        models: List<AiModel>,
        buildRequest: (AiModel) -> AiRequest
    ): RetryResult<String> {
        return execute(models, buildRequest) { response, _ ->
            val data = response.data.trim()
            if (data.isNotBlank()) data else null
        }
    }

    /**
     * One pass through [models] for features that handle the answer themselves (Oct 2026: voice,
     * memo context, search indexing used a single model before): the first answer wins. A missing
     * or rejected key stops at once; after a credit refusal only free models are tried.
     *
     * @return the first answer, else the credit refusal if there was one, else the last error
     */
    suspend fun executeWithBackup(
        models: List<AiModel>,
        promptForKey: Boolean = true,
        buildRequest: (AiModel) -> AiRequest
    ): AiResponse<String> {
        var creditRefusal: AiResponse.Error.OutOfCredit? = null
        var lastError: AiResponse.Error = AiResponse.Error.ApiError(null, SERVICE_UNAVAILABLE_MESSAGE)
        for (model in models) {
            coroutineContext.ensureActive()
            if (creditRefusal != null && !OpenRouterAccount.isFreeModel(model.id)) continue
            when (val response = send(buildRequest(model), promptForKey)) {
                is AiResponse.Success -> return response
                is AiResponse.Error.NoApiKey,
                is AiResponse.Error.KeyRejected -> return response
                is AiResponse.Error.OutOfCredit -> {
                    Log.w(TAG, "${model.displayName} refused for credit (source=${response.limitSource})")
                    creditRefusal = response
                    lastError = response
                }
                is AiResponse.Error -> {
                    val code = (response as? AiResponse.Error.ApiError)?.code
                    Log.w(TAG, "${model.displayName} failed, trying next (${response.javaClass.simpleName}${code?.let { ", HTTP $it" } ?: ""})")
                    lastError = response
                }
            }
        }
        return creditRefusal ?: lastError
    }
}
