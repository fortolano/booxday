package com.boox.day.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.theme.EInkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth

/**
 * Splash dialog shown while Google Calendar is syncing on startup.
 * E-ink friendly: black/white theme, no ripple effects, simple borders.
 */
@Composable
fun SyncSplashDialog() {
    val jokes = remember {
        listOf(
            uiText(R.string.dialog_why_did_the_calendar_get_promoted_it_had),
            uiText(R.string.dialog_i_tried_to_make_a_calendar_joke_but),
            uiText(R.string.dialog_why_did_the_scarecrow_become_a_calendar_model),
            uiText(R.string.dialog_my_calendar_is_full_of_holes_i_guess),
            uiText(R.string.dialog_i_m_reading_a_book_about_anti_gravity),
            uiText(R.string.dialog_why_did_the_computer_look_at_the_calendar),
            uiText(R.string.dialog_i_only_tell_jokes_on_days_that_end),
            uiText(R.string.dialog_the_calendar_and_the_clock_broke_up_they),
            uiText(R.string.dialog_i_tried_to_organize_a_hide_and_seek),
            uiText(R.string.dialog_my_planner_asked_for_a_break_i_guess),
            uiText(R.string.dialog_why_don_t_calendars_ever_get_lost_they),
            uiText(R.string.dialog_i_penciled_in_a_nap_today_best_appointment),
            uiText(R.string.dialog_why_was_the_calendar_always_calm_it_took),
            uiText(R.string.dialog_my_calendar_and_i_had_a_talk_we),
            uiText(R.string.dialog_i_bought_a_calendar_for_my_dog_now),
            uiText(R.string.dialog_the_calendar_started_a_band_they_called_it),
            uiText(R.string.dialog_why_did_the_calendar_bring_a_ladder_it),
            uiText(R.string.dialog_i_told_my_calendar_a_secret_now_it),
            uiText(R.string.dialog_the_calendar_went_to_therapy_it_had_too),
            uiText(R.string.dialog_why_did_the_calendar_join_the_gym_it),
            uiText(R.string.dialog_my_calendar_and_coffee_mug_are_best_friends),
            uiText(R.string.dialog_the_calendar_tried_stand_up_comedy_it_really),
            uiText(R.string.dialog_i_asked_my_calendar_for_advice_it_said),
            uiText(R.string.dialog_why_did_the_calendar_fail_the_test_it),
            uiText(R.string.dialog_my_calendar_loves_road_trips_it_s_always),
            uiText(R.string.dialog_the_calendar_opened_a_restaurant_it_serves_lunch),
            uiText(R.string.dialog_i_tried_to_argue_with_my_calendar_but),
            uiText(R.string.dialog_the_calendar_became_a_teacher_it_really_knows),
            uiText(R.string.dialog_why_did_the_calendar_get_invited_to_all),
            uiText(R.string.dialog_my_calendar_doesn_t_like_surprises_it_prefers),
            uiText(R.string.dialog_the_calendar_wrote_a_book_it_s_a),
            uiText(R.string.dialog_why_did_the_calendar_smile_at_midnight_it)
        )
    }

    val joke = remember { jokes.random() }

    // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
    // Non-dismissable popup for sync progress
    Popup(
        alignment = Alignment.Center,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.ModernDialog.padding)
                    .padding(bottom = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = uiText(R.string.label_syncing_calendar),
                    fontWeight = FontWeight.Bold,
                    fontSize = EInkTheme.ModernDialog.titleFontSize,
                    color = EInkTheme.ModernDialog.titleColor
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = uiText(R.string.dialog_here_s_a_light_calendar_joke_while_we),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = joke,
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

