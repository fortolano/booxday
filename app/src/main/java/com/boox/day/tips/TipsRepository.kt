package com.boox.day.tips

import com.boox.day.R
import com.boox.day.i18n.uiText

/**
 * Repository of all tips in the app.
 *
 * Tips are organized by category:
 * - Contextual tips: Shown when user is in the relevant context (75% weight)
 * - Discovery tips: Promote features in other areas of the app (25% weight); their
 *   contexts say where they are shown (e.g. a Tasks tip shown on Memos)
 *
 * Checked against the app on 29 Oct 2026 (1.0.47): every menu path and label exists, one tip
 * per feature, and the newer features (full screen, two-finger move, Cross out = done,
 * Start-the-day review, Search, sleep screen, daily notes for Obsidian, Connect OpenRouter,
 * AI Models, Check for Updates) have theirs. TipsRepositoryTest checks ids, length and
 * Settings paths. Wording follows Help (ui/dialogs/HelpDialog.kt).
 */
object TipsRepository {

    /** Get all tips from all categories */
    fun getAllTips(): List<Tip> =
        memosTips + tasksTips + calendarTips + eventsTips + booxNotesTips + generalTips + aiTips + discoveryTips

    // ═══════════════════════════════════════════════════════════════
    // MEMOS TAB - Contextual Tips (shown when Memos tab is active)
    // ═══════════════════════════════════════════════════════════════
    private val memosTips = listOf(
        Tip(
            id = "memos_pens",
            message = uiText(R.string.planner_tap_the_pen_again_to_choose_pen_fountain),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_eraser",
            message = uiText(R.string.planner_tap_the_eraser_again_for_standard_eraser_stroke),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_eraser_end",
            message = uiText(R.string.planner_turn_the_pen_around_its_eraser_end_erases),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_undo",
            message = uiText(R.string.planner_made_a_mistake_tap_undo_in_the_toolbar),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_selection",
            message = uiText(R.string.planner_long_press_an_empty_spot_to_select_an),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_select_objects",
            message = uiText(R.string.planner_long_press_an_image_or_a_text_box),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_insert",
            message = uiText(R.string.planner_insert_adds_an_image_a_background_a_table),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_pages",
            message = uiText(R.string.planner_need_another_page_the_forward_arrow_on_the),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_full_screen",
            message = uiText(R.string.planner_need_more_room_the_full_screen_switch_just),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_more_below",
            message = uiText(R.string.planner_a_small_arrow_on_the_full_screen_switch),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_two_finger_move",
            message = uiText(R.string.planner_slide_two_fingers_on_a_memo_page_to),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_paste",
            message = uiText(R.string.planner_two_finger_tap_pastes_ink_or_an_image),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_export",
            message = uiText(R.string.planner_export_pages_saves_a_page_a_day_or),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_boox_notes_button",
            message = uiText(R.string.planner_the_b_on_the_memos_toolbar_opens_your),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_ocr",
            message = uiText(R.string.planner_recognize_handwriting_the_ai_button_reads_a_page),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_voice_to_text",
            message = uiText(R.string.planner_voice_to_text_the_ai_button_turns_what),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "memos_summarize_translate",
            message = uiText(R.string.planner_summarize_and_translate_the_ai_button_work_on),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "ai_memo_to_tasks",
            message = uiText(R.string.planner_convert_memo_to_tasks_finds_tasks_in_your),
            contexts = setOf(TipContext.MEMOS)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // TASKS TAB - Contextual Tips (shown when Tasks tab is active)
    // ═══════════════════════════════════════════════════════════════
    private val tasksTips = listOf(
        Tip(
            id = "tasks_handwriting",
            message = uiText(R.string.planner_write_a_task_by_hand_on_a_row),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_cross_out",
            message = uiText(R.string.planner_draw_a_line_through_a_task_to_tick),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_checkbox",
            message = uiText(R.string.planner_tick_a_checkbox_to_mark_a_task_done),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_priority",
            message = uiText(R.string.planner_tap_a_task_s_priority_button_to_pick),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_card",
            message = uiText(R.string.planner_tap_on_a_task_for_its_card_move),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_edit_text",
            message = uiText(R.string.planner_long_press_to_edit_a_task_s_text),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_clear",
            message = uiText(R.string.planner_long_press_a_task_row_to_clear_it),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_pages",
            message = uiText(R.string.planner_a_task_page_has_10_rows_the_forward),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_full_screen",
            message = uiText(R.string.planner_in_full_screen_a_task_page_shows_about),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_bulk_actions",
            message = uiText(R.string.planner_the_task_actions_menu_moves_copies_or_deletes),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_convert_handwriting",
            message = uiText(R.string.planner_convert_handwriting_in_the_task_actions_menu_turns),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_start_day",
            message = uiText(R.string.planner_unfinished_tasks_from_earlier_days_start_the_day),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_per_day",
            message = uiText(R.string.planner_each_day_has_its_own_task_list_tap),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_streak",
            message = uiText(R.string.planner_the_flame_counts_the_days_in_a_row),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_handwriting_language",
            message = uiText(R.string.planner_task_handwriting_in_settings_preferences_sets_the_language),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_smart_suggestions",
            message = uiText(R.string.planner_smart_suggestions_offers_task_ideas_from_your_calendar),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_plan_my_day",
            message = uiText(R.string.planner_optimize_my_day_proposes_changes_to_your_day),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_sort_by_priority",
            message = uiText(R.string.planner_sort_by_priority_orders_this_page_or_the),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_breakdown",
            message = uiText(R.string.planner_big_task_break_down_task_splits_it_into),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_daily_summary",
            message = uiText(R.string.planner_end_your_day_with_daily_summary_see_what),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "tasks_weekly_summary",
            message = uiText(R.string.planner_weekly_summary_shows_the_week_s_totals_your),
            contexts = setOf(TipContext.TASKS)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // CALENDAR - Contextual Tips (always visible in top section)
    // ═══════════════════════════════════════════════════════════════
    private val calendarTips = listOf(
        Tip(
            id = "calendar_select_date",
            message = uiText(R.string.planner_tap_a_date_to_open_that_day_s),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "events_recap",
            message = uiText(R.string.planner_after_a_meeting_open_the_event_and_tap),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "general_share_in",
            message = uiText(R.string.planner_in_another_app_tap_share_then_add_to),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "memos_schedule",
            message = uiText(R.string.planner_lasso_a_note_like_lunch_tue_1pm_and),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "calendar_week",
            message = uiText(R.string.planner_tap_week_beside_the_date_to_plan_the),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_preview",
            message = uiText(R.string.planner_long_press_a_date_for_a_short_preview),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_nav",
            message = uiText(R.string.planner_the_arrows_next_to_the_month_name_go),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_today",
            message = uiText(R.string.planner_today_has_a_black_ring_the_today_button),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_marks",
            message = uiText(R.string.planner_a_small_mark_under_a_date_means_events),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_search",
            message = uiText(R.string.planner_tap_the_magnifier_in_the_calendar_header_to),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_first_day",
            message = uiText(R.string.planner_start_the_week_on_sunday_monday_or_saturday),
            contexts = setOf(TipContext.CALENDAR)
        ),
        Tip(
            id = "calendar_week_numbers",
            message = uiText(R.string.planner_on_larger_tablets_show_week_numbers_is_in),
            contexts = setOf(TipContext.CALENDAR)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // EVENTS - Contextual Tips (always visible in top section)
    // ═══════════════════════════════════════════════════════════════
    private val eventsTips = listOf(
        Tip(
            id = "events_add",
            message = uiText(R.string.planner_tap_to_add_an_event),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_voice",
            message = uiText(R.string.planner_tap_the_mic_in_the_calendar_header_and),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_details",
            message = uiText(R.string.planner_tap_an_event_to_see_its_details_edit),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_sync",
            message = uiText(R.string.planner_add_your_google_outlook_or_icloud_account_in),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_sync_now",
            message = uiText(R.string.planner_tap_the_cloud_icon_in_the_calendar_header),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_local",
            message = uiText(R.string.planner_keep_an_event_out_of_google_or_outlook),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "events_reminders",
            message = uiText(R.string.planner_set_how_early_event_reminders_come_in_settings),
            contexts = setOf(TipContext.EVENTS)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // BOOX NOTES AND SMART LINK
    // ═══════════════════════════════════════════════════════════════
    private val booxNotesTips = listOf(
        Tip(
            id = "boox_notes_day_header",
            message = uiText(R.string.planner_tap_the_b_in_the_day_header_to),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_badge",
            message = uiText(R.string.planner_a_b_on_an_event_means_linked_boox),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_suggestions",
            message = uiText(R.string.planner_review_suggestions_in_boox_notes_shows_the_events),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_unlinked",
            message = uiText(R.string.planner_tap_not_linked_in_boox_notes_all_notes),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_date_title",
            message = uiText(R.string.planner_put_a_date_in_a_boox_note_s),
            contexts = setOf(TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_titles",
            message = uiText(R.string.planner_names_and_topics_in_a_note_s_title),
            contexts = setOf(TipContext.MEMOS)
        ),
        Tip(
            id = "boox_notes_indexing",
            message = uiText(R.string.planner_settings_boox_notes_search_handwriting_search_makes_your),
            contexts = setOf(TipContext.MEMOS, TipContext.EVENTS)
        ),
        Tip(
            id = "boox_notes_action_items",
            message = uiText(R.string.planner_in_an_event_s_meeting_notes_action_items),
            contexts = setOf(TipContext.MEMOS)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // GENERAL - Tips applicable anywhere
    // ═══════════════════════════════════════════════════════════════
    private val generalTips = listOf(
        Tip(
            id = "general_settings",
            message = uiText(R.string.planner_find_more_options_in_the_settings_menu_the),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_help",
            message = uiText(R.string.planner_settings_help_explains_every_feature_key_legends_shows),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_screen_refresh",
            message = uiText(R.string.planner_traces_of_earlier_screens_screen_refresh_cleans_up),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_sleep_screen",
            message = uiText(R.string.planner_your_day_on_the_sleep_screen_settings_preferences),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_home_widget",
            message = uiText(R.string.planner_add_my_day_to_your_boox_home_screen),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_daily_notes",
            message = uiText(R.string.planner_use_obsidian_daily_notes_markdown_in_settings_preferences),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_daily_notes_folder",
            message = uiText(R.string.planner_daily_notes_choose_folder_can_point_at_your),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_daily_notes_kept",
            message = uiText(R.string.planner_daily_notes_keep_what_you_write_around_booxday),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_backup",
            message = uiText(R.string.planner_settings_data_backup_saves_a_backup_to_google),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_updates",
            message = uiText(R.string.planner_booxday_checks_for_new_versions_itself_settings_about),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_date_format",
            message = uiText(R.string.planner_change_the_date_and_time_format_in_settings),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_tips_toggle",
            message = uiText(R.string.planner_show_tips_in_settings_preferences_turns_these_tips),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "general_voice",
            message = uiText(R.string.planner_voice_uses_google_s_free_speech_recognition_when),
            contexts = setOf(TipContext.GENERAL)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // AI - Setup, models and privacy
    // ═══════════════════════════════════════════════════════════════
    private val aiTips = listOf(
        Tip(
            id = "ai_connect_openrouter",
            message = uiText(R.string.planner_ai_runs_on_your_own_openrouter_account_settings),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "ai_models",
            message = uiText(R.string.planner_pick_the_model_for_each_ai_job_in),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "ai_off",
            message = uiText(R.string.planner_turn_ai_features_off_in_settings_ai_settings),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "ai_privacy",
            message = uiText(R.string.planner_more_privacy_with_ai_use_paid_models_and),
            contexts = setOf(TipContext.GENERAL)
        ),
        Tip(
            id = "ai_options_vacation",
            message = uiText(R.string.planner_going_away_turn_on_vacation_mode_settings_ai),
            contexts = setOf(TipContext.TASKS)
        ),
        Tip(
            id = "ai_options_count",
            message = uiText(R.string.planner_too_many_or_too_few_smart_suggestions_pick),
            contexts = setOf(TipContext.TASKS)
        ),
    )

    // ═══════════════════════════════════════════════════════════════
    // DISCOVERY - Cross-feature tips, shown in the contexts listed
    // ═══════════════════════════════════════════════════════════════
    private val discoveryTips = listOf(
        Tip(
            id = "discover_tasks_from_memos",
            message = uiText(R.string.planner_try_the_tasks_tab_rows_for_your_to),
            contexts = setOf(TipContext.MEMOS),  // Show when on Memos to promote Tasks
            isDiscovery = true
        ),
        Tip(
            id = "discover_memos_from_tasks",
            message = uiText(R.string.planner_need_free_form_notes_the_memos_tab_gives),
            contexts = setOf(TipContext.TASKS),  // Show when on Tasks to promote Memos
            isDiscovery = true
        ),
        Tip(
            id = "discover_smart_suggestions",
            message = uiText(R.string.planner_need_ideas_smart_suggestions_in_the_tasks_tab),
            contexts = setOf(TipContext.MEMOS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_plan_my_day",
            message = uiText(R.string.planner_busy_day_optimize_my_day_in_the_tasks),
            contexts = setOf(TipContext.MEMOS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_daily_summary",
            message = uiText(R.string.planner_daily_summary_in_the_tasks_tab_shows_what),
            contexts = setOf(TipContext.MEMOS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_ai_ocr",
            message = uiText(R.string.planner_recognize_handwriting_in_the_memos_tab_turns_your),
            contexts = setOf(TipContext.TASKS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_memo_to_tasks",
            message = uiText(R.string.planner_wrote_a_to_do_in_your_memos_convert),
            contexts = setOf(TipContext.TASKS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_ai_options",
            message = uiText(R.string.planner_no_health_or_social_ideas_wanted_turn_them),
            contexts = setOf(TipContext.MEMOS, TipContext.TASKS),
            isDiscovery = true
        ),
        Tip(
            id = "discover_boox_notes",
            message = uiText(R.string.planner_your_boox_notes_can_be_linked_to_calendar),
            contexts = setOf(TipContext.TASKS),
            isDiscovery = true
        ),
    )
}
