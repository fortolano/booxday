package com.boox.day.ui.messages

import com.boox.day.R
import com.boox.day.i18n.uiText

/**
 * Taglines under the BooxDay logo on the start screen, one per launch (Router: shuffled deck,
 * every one seen once before any repeats).
 *
 * Rewritten 29 Oct 2026: the start screen shows for about 3 s at 22 sp, so each line is at most
 * 50 characters (one line, even on the Go 6's 572 dp) and true to the app:
 * a daily planner (not just a calendar), black and white, no ads, no tracking.
 * Checked by AiFeedbackMessagesTest.
 */
internal val splashTaglines = listOf(
    // --- Boox love ---
    uiText(R.string.planner_because_your_boox_was_almost_perfect_almost),
    uiText(R.string.planner_the_planner_your_boox_deserved_all_along),
    uiText(R.string.planner_we_turned_your_e_reader_into_an_e),
    uiText(R.string.planner_your_boox_finally_has_its_act_together),
    uiText(R.string.planner_brought_to_you_by_the_letter_b_for),
    uiText(R.string.planner_your_boox_s_new_best_friend_don_t),
    uiText(R.string.planner_built_for_boox_obsessed_over_by_us),
    // --- Paper and pen ---
    uiText(R.string.planner_paper_vibes_digital_powers),
    uiText(R.string.planner_like_paper_but_it_remembers_things),
    uiText(R.string.planner_analog_soul_digital_memory),
    uiText(R.string.planner_paper_planner_energy_zero_paper_cuts),
    uiText(R.string.planner_pen_in_hand_day_in_order),
    uiText(R.string.planner_write_it_down_get_it_done),
    uiText(R.string.planner_your_handwriting_deserves_a_nice_home),
    uiText(R.string.planner_no_ink_refills_required),
    uiText(R.string.planner_today_is_a_blank_page_literally),
    // --- E-ink life ---
    uiText(R.string.planner_refresh_rate_low_standards_high),
    uiText(R.string.planner_black_white_and_organized_all_over),
    uiText(R.string.planner_ghosting_is_for_exes_not_screens),
    uiText(R.string.planner_no_blue_light_no_excuses),
    uiText(R.string.planner_we_speak_fluent_e_ink),
    uiText(R.string.planner_low_refresh_high_achiever),
    uiText(R.string.planner_certified_free_of_unnecessary_animations),
    // --- Self-aware ---
    uiText(R.string.planner_you_re_reading_this_instead_of_planning_classic),
    uiText(R.string.planner_this_screen_disappears_in_3_seconds_make_a),
    uiText(R.string.planner_we_spent_way_too_long_on_this_screen),
    uiText(R.string.planner_this_screen_contains_0_ai),
    uiText(R.string.planner_loading_your_potential),
    // --- Gentle roasts ---
    uiText(R.string.planner_your_to_do_list_isn_t_going_to),
    uiText(R.string.planner_plans_loading_excuses_not_found),
    uiText(R.string.planner_step_one_open_app_step_two_world_domination),
    uiText(R.string.planner_your_future_self_says_thanks_in_advance),
    uiText(R.string.planner_your_to_dos_missed_you),
    uiText(R.string.planner_may_cause_sudden_urges_to_be_productive),
    // --- Absurd ---
    uiText(R.string.planner_powered_by_coffee_and_pixel_dust),
    uiText(R.string.planner_no_ads_no_tracking_just_vibes),
    uiText(R.string.label_checkboxes_assemble),
    // --- Warm ---
    uiText(R.string.planner_one_day_at_a_time_that_s_literally),
    uiText(R.string.planner_small_steps_big_plans),
    uiText(R.string.planner_here_s_to_the_planners_and_the_list),
    uiText(R.string.planner_today_s_page_turner_your_day)
)
