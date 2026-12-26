package com.boox.day.ui.messages

import com.boox.day.R
import com.boox.day.i18n.uiText
import kotlin.random.Random

/**
 * The light-hearted lines shown while BooxDay waits (AI features, voice, calendar sync).
 *
 * Rewritten 29 Oct 2026: RotatingFunMessage shows a new line every 4 s and most waits are 3-14 s,
 * so each line is about what is happening and readable at a glance (AiFeedbackMessagesTest:
 * 60 characters at most, no repeats). No song lyrics, no "my servers" (BooxDay has none: the AI
 * runs on the user's own OpenRouter account), nothing that sounds like the app got it wrong.
 */
object AiFeedbackMessages {

    // Shuffle queues for ALL message types - ensures no repeats until all messages shown once
    // Uses "shuffle bag" pattern: shuffle deck, draw until empty, reshuffle
    private val audioMessageQueue = mutableListOf<String>()
    private val ocrMessageQueue = mutableListOf<String>()
    private val breakdownMessageQueue = mutableListOf<String>()
    private val prioritizationMessageQueue = mutableListOf<String>()
    private val memoToTasksMessageQueue = mutableListOf<String>()
    private val suggestionsMessageQueue = mutableListOf<String>()
    private val planningMessageQueue = mutableListOf<String>()
    private val reviewMessageQueue = mutableListOf<String>()
    private val generalMessageQueue = mutableListOf<String>()
    private val syncingMessageQueue = mutableListOf<String>()
    private val syncCompleteMessageQueue = mutableListOf<String>()
    private val notesMatchingMessageQueue = mutableListOf<String>()
    private val summarizationMessageQueue = mutableListOf<String>()
    private val translationMessageQueue = mutableListOf<String>()

    // Voice: events, Voice to Text, voice tasks
    private val audioMessages = listOf(
        uiText(R.string.planner_turning_your_words_into_ink),
        uiText(R.string.planner_taking_dictation_no_shorthand_class_needed),
        uiText(R.string.planner_writing_it_down_so_you_don_t_have),
        uiText(R.string.planner_catching_every_word_politely_skipping_the_umms),
        uiText(R.string.planner_converting_sound_waves_into_something_useful),
        uiText(R.string.planner_translating_you_know_that_thing_into_actual_words),
        uiText(R.string.planner_decoding_mumbles_professionally),
        uiText(R.string.planner_ears_on_pen_ready),
        uiText(R.string.planner_spelling_wednesday_right_so_you_don_t_have),
        uiText(R.string.planner_getting_it_in_writing),
        uiText(R.string.planner_your_words_are_on_their_way_to_the),
        uiText(R.string.planner_listening_like_a_cat_to_a_can_opener),
        uiText(R.string.planner_houston_we_have_audio),
        uiText(R.string.planner_adding_commas_where_you_took_a_breath),
        uiText(R.string.planner_your_personal_stenographer_is_typing)
    )

    // Reading handwriting: Recognize Handwriting, task recognition, Break Down's first step
    private val ocrMessages = listOf(
        uiText(R.string.planner_reading_your_handwriting_squinting_slightly),
        uiText(R.string.planner_is_that_an_a_or_an_o_taking),
        uiText(R.string.planner_deciphering_your_doctor_would_be_proud),
        uiText(R.string.planner_turning_ink_into_letters_one_loop_at_a),
        uiText(R.string.planner_reading_between_the_lines_and_on_them),
        uiText(R.string.planner_uncurling_the_cursive),
        uiText(R.string.planner_promoting_your_ink_to_text),
        uiText(R.string.planner_finding_the_words_hiding_in_your_strokes),
        uiText(R.string.planner_dotting_your_i_s_crossing_your_t_s),
        uiText(R.string.planner_reading_your_notes_faster_than_you_wrote_them),
        uiText(R.string.planner_one_does_not_simply_read_cursive),
        uiText(R.string.planner_these_are_the_letters_you_re_looking_for),
        uiText(R.string.planner_elementary_my_dear_is_that_a_7_or),
        uiText(R.string.planner_somewhere_a_calligraphy_teacher_is_smiling),
        uiText(R.string.planner_a_rosetta_stone_for_your_scribbles),
        uiText(R.string.planner_treating_every_squiggle_with_respect)
    )

    // Break Down Task
    private val breakdownMessages = listOf(
        uiText(R.string.planner_cutting_this_elephant_into_bite_sized_pieces),
        uiText(R.string.planner_big_task_meet_small_steps),
        uiText(R.string.planner_turning_someday_into_step_one),
        uiText(R.string.planner_slicing_it_like_a_pizza_fair_slices_only),
        uiText(R.string.planner_finding_the_first_domino),
        uiText(R.string.planner_turning_a_mountain_into_a_few_gentle_hills),
        uiText(R.string.planner_every_journey_starts_with_a_subtask),
        uiText(R.string.planner_you_re_gonna_need_a_smaller_task),
        uiText(R.string.planner_hasta_la_vista_big_task),
        uiText(R.string.planner_dividing_and_conquering_mostly_dividing),
        uiText(R.string.planner_taking_the_over_out_of_overwhelming),
        uiText(R.string.planner_from_ugh_to_okay_i_can_do_that),
        uiText(R.string.planner_unpacking_this_task_like_a_suitcase),
        uiText(R.string.planner_writing_the_instructions_your_task_never_came_with),
        uiText(R.string.planner_turning_one_big_brick_into_lego)
    )

    // Sort by Priority (runs on the tablet)
    private val prioritizationMessages = listOf(
        uiText(R.string.planner_sorting_hat_says_this_one_first),
        uiText(R.string.planner_deciding_what_matters_no_pressure),
        uiText(R.string.planner_first_things_first_literally),
        uiText(R.string.planner_putting_the_important_stuff_on_top),
        uiText(R.string.planner_ranking_your_tasks_no_hurt_feelings),
        uiText(R.string.planner_moving_urgent_ahead_of_whenever),
        uiText(R.string.planner_there_can_be_only_one_at_the_top),
        uiText(R.string.planner_giving_your_a_tasks_the_window_seat),
        uiText(R.string.planner_someone_has_to_go_first_picking_who),
        uiText(R.string.planner_tidying_your_list_like_a_bookshelf),
        uiText(R.string.planner_the_c_tasks_are_being_very_patient_about),
        uiText(R.string.planner_vip_tasks_to_the_front_please),
        uiText(R.string.planner_lining_up_your_tasks_most_important_first)
    )

    // Convert Memo to Tasks
    private val memoToTasksMessages = listOf(
        uiText(R.string.planner_panning_your_notes_for_to_do_gold),
        uiText(R.string.planner_separating_the_musings_from_the_must_dos),
        uiText(R.string.planner_giving_your_good_intentions_a_checkbox),
        uiText(R.string.planner_fishing_to_dos_out_of_your_notes),
        uiText(R.string.planner_looking_for_tasks_hiding_in_your_memo),
        uiText(R.string.planner_every_remember_to_is_getting_a_checkbox),
        uiText(R.string.planner_from_i_should_really_to_a_checkbox),
        uiText(R.string.planner_spotting_the_verbs_they_re_usually_tasks),
        uiText(R.string.planner_running_your_notes_through_a_to_do_detector),
        uiText(R.string.planner_turning_thoughts_into_things_to_do),
        uiText(R.string.label_accio_tasks),
        uiText(R.string.planner_there_is_no_memo_only_tasks),
        uiText(R.string.planner_houston_we_have_tasks)
    )

    // Smart Suggestions
    private val suggestionsMessages = listOf(
        uiText(R.string.planner_brainstorming_with_your_calendar),
        uiText(R.string.planner_cooking_up_ideas_chef_s_choice),
        uiText(R.string.planner_reading_your_week_for_clues),
        uiText(R.string.planner_ideas_incoming_some_may_even_be_brilliant),
        uiText(R.string.planner_what_if_i_told_you_i_have_ideas),
        uiText(R.string.planner_finding_things_you_forgot_you_wanted_to_do),
        uiText(R.string.planner_looking_for_gaps_worth_filling),
        uiText(R.string.planner_checking_it_s_not_already_on_your_list),
        uiText(R.string.planner_fresh_ideas_only_no_reruns),
        uiText(R.string.planner_rummaging_through_your_week_for_inspiration),
        uiText(R.string.planner_asking_your_calendar_what_it_would_do),
        uiText(R.string.planner_thinking_of_things_you_ll_thank_me_for),
        uiText(R.string.planner_use_the_ideas_luke)
    )

    // Optimize My Day (nothing changes until the user taps a proposal)
    private val planningMessages = listOf(
        uiText(R.string.planner_playing_tetris_with_your_schedule),
        uiText(R.string.planner_looking_for_the_25th_hour_still_looking),
        uiText(R.string.planner_making_your_day_fit_in_your_day),
        uiText(R.string.planner_moving_tasks_around_like_chess_pieces),
        uiText(R.string.planner_come_with_me_if_you_want_to_be),
        uiText(R.string.planner_plan_a_loading_plan_b_on_standby),
        uiText(R.string.planner_squeezing_in_a_lunch_break_somewhere),
        uiText(R.string.planner_untangling_your_day),
        uiText(R.string.planner_clearing_a_runway_for_your_big_task),
        uiText(R.string.planner_looking_for_focus_time_between_meetings),
        uiText(R.string.planner_drawing_the_map_you_pick_the_route),
        uiText(R.string.planner_just_ideas_for_now_nothing_moves_until_you),
        uiText(R.string.planner_air_traffic_control_for_your_to_dos),
        uiText(R.string.planner_i_love_it_when_a_plan_comes_together),
        uiText(R.string.planner_you_shall_not_overbook),
        uiText(R.string.planner_great_scott_your_day_might_actually_work)
    )

    // Daily Summary and Weekly Summary
    private val reviewMessages = listOf(
        uiText(R.string.label_counting_checkmarks),
        uiText(R.string.planner_rewinding_the_tape),
        uiText(R.string.planner_looking_back_so_you_can_look_ahead),
        uiText(R.string.planner_writing_your_highlight_reel),
        uiText(R.string.planner_giving_credit_where_it_s_due_to_you),
        uiText(R.string.planner_gathering_the_receipts_on_your_productivity),
        uiText(R.string.planner_seeing_which_tasks_made_it_and_which_ran),
        uiText(R.string.planner_previously_on_your_life),
        uiText(R.string.planner_adding_up_the_small_wins_they_add_up),
        uiText(R.string.planner_polishing_your_gold_stars),
        uiText(R.string.planner_spotting_your_patterns_some_are_pretty_good),
        uiText(R.string.planner_reviewing_the_tape_no_referees_involved),
        uiText(R.string.planner_finding_a_good_home_for_unfinished_tasks)
    )

    // Calendar sync messages - hamster + calendar/time themed
    private val syncingMessages = listOf(
        // Hamster + calendar context
        uiText(R.string.planner_hamsters_are_fetching_your_meetings),
        uiText(R.string.planner_hamsters_are_rounding_up_your_events),
        uiText(R.string.planner_the_hamsters_found_your_calendar_now_they_re),
        uiText(R.string.planner_hamsters_are_double_checking_your_time_zones),
        uiText(R.string.planner_hamsters_are_arguing_about_which_event_comes_first),
        uiText(R.string.planner_the_hamsters_counted_your_meetings_they_need_a),
        uiText(R.string.planner_hamsters_are_untangling_your_schedule),
        uiText(R.string.planner_one_hamster_on_google_one_on_outlook_teamwork),
        // Calendar/time puns
        uiText(R.string.planner_syncing_your_future_please_hold),
        uiText(R.string.planner_teaching_your_calendars_to_get_along),
        uiText(R.string.planner_your_events_are_en_route_traffic_was_light),
        uiText(R.string.planner_downloading_your_commitments_no_take_backs),
        uiText(R.string.planner_gathering_your_appointments_from_the_cloud),
        uiText(R.string.planner_time_is_an_illusion_your_calendar_is_not),
        uiText(R.string.planner_making_sure_3_pm_means_3_pm_everywhere)
    )

    private val syncCompleteMessages = listOf(
        // Hamster + calendar
        uiText(R.string.planner_hamsters_delivered_your_calendar_tips_appreciated),
        uiText(R.string.planner_synced_the_hamsters_say_it_wasn_t_easy),
        uiText(R.string.planner_all_events_accounted_for_hamsters_are_napping),
        uiText(R.string.planner_hamsters_have_aligned_your_calendars_they_re_proud),
        uiText(R.string.planner_all_caught_up_hamsters_are_on_a_coffee),
        // Calendar/time puns
        uiText(R.string.planner_your_calendars_are_now_in_perfect_harmony),
        uiText(R.string.planner_past_present_and_future_all_synced),
        uiText(R.string.planner_your_schedule_has_landed),
        uiText(R.string.planner_all_your_events_are_exactly_where_they_should),
        uiText(R.string.planner_calendars_synced_the_timeline_is_intact),
        uiText(R.string.planner_events_synchronized_chaos_averted)
    )

    // Notes-to-events matching messages (Smart Link feature; no screen uses them yet)
    private val notesMatchingMessages = listOf(
        uiText(R.string.planner_matchmaking_your_notes_and_your_events),
        uiText(R.string.planner_finding_where_each_note_belongs),
        uiText(R.string.planner_connecting_the_dots_between_notes_and_meetings),
        uiText(R.string.planner_reuniting_notes_with_their_meetings),
        uiText(R.string.planner_reading_titles_for_clues),
        uiText(R.string.planner_one_note_to_match_them_all),
        uiText(R.string.planner_elementary_my_dear_this_note_goes_with_that)
    )

    // Summarize (memo pages)
    private val summarizationMessages = listOf(
        uiText(R.string.planner_finding_the_point_every_page_has_one),
        uiText(R.string.planner_boiling_it_down_keeping_the_flavor),
        uiText(R.string.planner_tl_dr_incoming),
        uiText(R.string.planner_turning_pages_into_a_paragraph),
        uiText(R.string.planner_keeping_the_gist_losing_the_fluff),
        uiText(R.string.planner_cliffsnotes_but_for_your_notes),
        uiText(R.string.planner_reading_everything_so_you_don_t_have_to),
        uiText(R.string.planner_fewer_words_same_wisdom),
        uiText(R.string.planner_squeezing_the_juice_out_of_your_notes),
        uiText(R.string.planner_highlighting_the_highlights),
        uiText(R.string.planner_shrinking_it_to_fit_in_your_head),
        uiText(R.string.planner_one_summary_to_rule_them_all),
        uiText(R.string.planner_hasta_la_vista_verbosity)
    )

    // Translate (memo pages)
    private val translationMessages = listOf(
        uiText(R.string.planner_finding_the_right_words_in_another_language),
        uiText(R.string.planner_packing_your_words_for_a_trip_abroad),
        uiText(R.string.planner_babel_fish_deployed),
        uiText(R.string.planner_crossing_the_language_border_passport_ready),
        uiText(R.string.planner_keeping_the_meaning_changing_the_words),
        uiText(R.string.planner_lost_in_translation_not_today),
        uiText(R.string.planner_hasta_la_vista_wait_that_is_spanish),
        uiText(R.string.planner_your_notes_are_getting_a_new_accent),
        uiText(R.string.planner_un_momento_por_favor),
        uiText(R.string.planner_translating_idioms_without_breaking_a_leg),
        uiText(R.string.planner_saying_it_again_in_other_words_literally),
        uiText(R.string.planner_toto_i_don_t_think_we_re_in)
    )

    // Any other AI wait (AiProcessingDialog)
    private val generalMessages = listOf(
        uiText(R.string.planner_asking_a_very_smart_model_very_nicely),
        uiText(R.string.planner_thinking_faster_than_e_ink_refreshes_promise),
        uiText(R.string.planner_somewhere_a_gpu_is_working_hard_for_you),
        uiText(R.string.planner_brewing_something_useful),
        uiText(R.string.planner_thinking_very_hard_look_at_it_go),
        uiText(R.string.planner_do_not_disturb_genius_at_work_allegedly),
        uiText(R.string.planner_almost_there_probably_definitely_maybe),
        uiText(R.string.planner_making_it_look_easy),
        uiText(R.string.planner_the_model_is_thinking_try_to_look_impressed),
        uiText(R.string.planner_turning_electricity_into_answers),
        uiText(R.string.planner_rome_wasn_t_built_in_a_day_this),
        uiText(R.string.planner_don_t_panic_bring_a_towel),
        uiText(R.string.planner_make_it_so),
        uiText(R.string.planner_the_answer_is_out_there),
        uiText(R.string.planner_hang_tight_good_stuff_takes_a_moment),
        uiText(R.string.planner_consulting_the_digital_oracle),
        uiText(R.string.planner_your_request_is_in_very_capable_circuits)
    )

    /** Every list, by name (AiFeedbackMessagesTest). */
    internal fun allMessageSets(): Map<String, List<String>> = mapOf(
        "audio" to audioMessages, "ocr" to ocrMessages, "breakdown" to breakdownMessages,
        "prioritization" to prioritizationMessages, "memoToTasks" to memoToTasksMessages,
        "suggestions" to suggestionsMessages, "planning" to planningMessages, "review" to reviewMessages,
        "syncing" to syncingMessages, "syncComplete" to syncCompleteMessages,
        "notesMatching" to notesMatchingMessages, "summarization" to summarizationMessages,
        "translation" to translationMessages, "general" to generalMessages
    )

    // ========================================================================
    // Shuffle Bag Getters - No repeats until all messages in category shown
    // ========================================================================

    fun getRandomAudioMessage(): String {
        if (audioMessageQueue.isEmpty()) {
            audioMessageQueue.addAll(audioMessages.shuffled())
        }
        return audioMessageQueue.removeAt(0)
    }

    fun getRandomGeneralMessage(): String {
        if (generalMessageQueue.isEmpty()) {
            generalMessageQueue.addAll(generalMessages.shuffled())
        }
        return generalMessageQueue.removeAt(0)
    }

    fun getRandomOcrMessage(): String {
        if (ocrMessageQueue.isEmpty()) {
            ocrMessageQueue.addAll(ocrMessages.shuffled())
        }
        return ocrMessageQueue.removeAt(0)
    }

    fun getRandomBreakdownMessage(): String {
        if (breakdownMessageQueue.isEmpty()) {
            breakdownMessageQueue.addAll(breakdownMessages.shuffled())
        }
        return breakdownMessageQueue.removeAt(0)
    }

    fun getRandomPrioritizationMessage(): String {
        if (prioritizationMessageQueue.isEmpty()) {
            prioritizationMessageQueue.addAll(prioritizationMessages.shuffled())
        }
        return prioritizationMessageQueue.removeAt(0)
    }

    fun getRandomSuggestionsMessage(): String {
        if (suggestionsMessageQueue.isEmpty()) {
            suggestionsMessageQueue.addAll(suggestionsMessages.shuffled())
        }
        return suggestionsMessageQueue.removeAt(0)
    }

    fun getRandomMemoToTasksMessage(): String {
        if (memoToTasksMessageQueue.isEmpty()) {
            memoToTasksMessageQueue.addAll(memoToTasksMessages.shuffled())
        }
        return memoToTasksMessageQueue.removeAt(0)
    }

    fun getRandomPlanningMessage(): String {
        if (planningMessageQueue.isEmpty()) {
            planningMessageQueue.addAll(planningMessages.shuffled())
        }
        return planningMessageQueue.removeAt(0)
    }

    fun getRandomReviewMessage(): String {
        if (reviewMessageQueue.isEmpty()) {
            reviewMessageQueue.addAll(reviewMessages.shuffled())
        }
        return reviewMessageQueue.removeAt(0)
    }

    fun getRandomSyncingMessage(): String {
        if (syncingMessageQueue.isEmpty()) {
            syncingMessageQueue.addAll(syncingMessages.shuffled())
        }
        return syncingMessageQueue.removeAt(0)
    }

    fun getRandomSyncCompleteMessage(): String {
        if (syncCompleteMessageQueue.isEmpty()) {
            syncCompleteMessageQueue.addAll(syncCompleteMessages.shuffled())
        }
        return syncCompleteMessageQueue.removeAt(0)
    }

    fun getRandomNotesMatchingMessage(): String {
        if (notesMatchingMessageQueue.isEmpty()) {
            notesMatchingMessageQueue.addAll(notesMatchingMessages.shuffled())
        }
        return notesMatchingMessageQueue.removeAt(0)
    }

    fun getRandomSummarizationMessage(): String {
        if (summarizationMessageQueue.isEmpty()) {
            summarizationMessageQueue.addAll(summarizationMessages.shuffled())
        }
        return summarizationMessageQueue.removeAt(0)
    }

    fun getRandomTranslationMessage(): String {
        if (translationMessageQueue.isEmpty()) {
            translationMessageQueue.addAll(translationMessages.shuffled())
        }
        return translationMessageQueue.removeAt(0)
    }
}
