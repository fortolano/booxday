package com.boox.day.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.AiJob
import com.boox.day.api.AiPickStatus
import com.boox.day.api.ModelConfigProvider
import com.boox.day.api.ai.LastAiProblem
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.api.OpenRouterAccount
import com.boox.day.ui.dialogs.ModelPickerPopup
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/** The job's name in AI Settings (Oct 2026). */
val AiJob.label: String
    get() = when (this) {
        AiJob.HANDWRITING -> uiText(R.string.label_reading_handwriting_2)
        AiJob.VOICE -> uiText(R.string.label_voice)
        AiJob.WRITING -> uiText(R.string.planner_writing_and_summaries)
        AiJob.PLANNING -> uiText(R.string.planner_planning_and_suggestions)
        AiJob.SEARCH_INDEXING -> uiText(R.string.label_search_indexing)
    }

/** What the job covers, at the top of its model list. */
val AiJob.description: String
    get() = when (this) {
        AiJob.HANDWRITING -> uiText(R.string.planner_reads_your_ink_for_recognize_handwriting_summarize_translate)
        AiJob.VOICE -> uiText(R.string.planner_turns_your_speech_into_text_for_voice_notes)
        AiJob.WRITING -> uiText(R.string.planner_formats_summarizes_and_translates_text_and_turns_memos)
        AiJob.PLANNING -> uiText(R.string.planner_task_suggestions_and_breakdowns_planning_voice_events_and)
        AiJob.SEARCH_INDEXING -> uiText(R.string.planner_reads_pages_in_the_background_so_search_can)
    }

/**
 * AI Models (Oct 2026, plan steps c and d): which OpenRouter model each AI job uses right now, the
 * user's pick or BooxDay's choice (ModelConfigProvider). Each row opens the job's model list
 * ([ModelPickerPopup]). Greyed out, and not tappable, while AI Features is off.
 *
 * Reads Compose state (the settings, OpenRouterAccount and the model list), so a new pick, the
 * account running out of credit or a pick OpenRouter dropped shows at once.
 */
@Composable
fun AiModelsCard(aiEnabled: Boolean, modifier: Modifier = Modifier) {
    val textColor = if (aiEnabled) EInkTheme.Colors.primary else EInkTheme.Colors.gray
    val modelColor = if (aiEnabled) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray
    var openJob by remember { mutableStateOf<AiJob?>(null) }

    openJob?.let { job -> ModelPickerPopup(job = job, onDismiss = { openJob = null }) }

    SettingCard(
        title = uiText(R.string.label_ai_models),
        description = uiText(R.string.planner_choose_the_model_for_each_job_if_it),
        modifier = modifier
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
            // Oct 2026 (owner): picking is allowed, results are not promised
            Text(
                text = uiText(R.string.planner_you_can_pick_any_model_in_the_list) +
                    uiText(R.string.planner_another_model_may_give_different_or_weaker_results),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray
            )
            if (OpenRouterAccount.isFreeOnly()) {
                Text(
                    text = uiText(R.string.planner_no_credit_booxday_s_choice_uses_free_models),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = textColor
                )
            }
            for (job in AiJob.entries) {
                val inUse = ModelConfigProvider.modelInUse(job)
                val source = when {
                    inUse.waitsForCredit -> uiText(R.string.planner_waits_for_credit)
                    inUse.isUserChoice -> uiText(R.string.label_your_choice)
                    else -> uiText(R.string.planner_booxday_s_choice)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = EInkTheme.Global.touchTarget)
                        .noRippleClickable(enabled = aiEnabled) { openJob = job },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = job.label,
                            fontSize = EInkTheme.Typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = textColor
                        )
                        Text(
                            text = "${inUse.name} · $source",
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = modelColor
                        )
                        inUse.unavailablePick?.let { pick ->
                            Text(
                                // Why, in the user's terms (Oct 2026: a pick the account's privacy
                                // settings block said "no longer available")
                                text = when (inUse.unavailableReason) {
                                    ModelConfigProvider.PickProblem.BLOCKED ->
                                        uiText(R.string.planner_your_openrouter_privacy_settings_block_so_booxday_s, pick)
                                    ModelConfigProvider.PickProblem.CANT_DO_JOB ->
                                        uiText(R.string.planner_can_t_do_this_job_so_booxday_s, pick)
                                    else -> uiText(R.string.planner_is_no_longer_on_openrouter_so_booxday_s, pick)
                                },
                                fontSize = EInkTheme.Typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                        }
                        // Plan step f: the pick failed last time and BooxDay's models answered
                        val failure = if (inUse.isUserChoice) {
                            AiPickStatus.failureFor(job, GlobalAppSettings.current.aiModels.forJob(job)?.id)
                        } else null
                        failure?.let {
                            Text(
                                text = uiText(R.string.planner_didn_t_answer_last_time_so_booxday_s, it.reason),
                                fontSize = EInkTheme.Typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = textColor
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = uiText(R.string.planner_choose_the_model_for, job.label),
                        tint = modelColor,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            // 2 Nov 2026 (owner's choice): the last failure an AI dialog showed, to copy into a report
            LastAiProblem.last?.let { problem -> LastAiProblemRow(problem) }
        }
    }
}

@Composable
private fun LastAiProblemRow(problem: LastAiProblem.Problem) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
        Text(
            text = uiText(R.string.planner_last_ai_problem),
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )
        Text(
            text = LastAiProblem.summary(problem),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.darkGray
        )
        EinkSecondaryButton(
            text = uiText(R.string.label_copy_details),
            onClick = { LastAiProblem.copy(context, problem) },
            modifier = Modifier.fillMaxWidth(0.5f)
        )
    }
}
