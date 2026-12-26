package com.boox.day.data.ai

import com.boox.day.R
import com.boox.day.i18n.uiText
import kotlinx.serialization.Serializable

/**
 * The AI options (AI Settings → AI options), stored via KvProxy in the Kv table. Since 29 Oct 2026
 * only suggestionCount, vacationMode, includeHealthReminders and includeSocialReminders are used
 * ([keptOptions][AiPreferences.Companion.keptOptions]); the other fields are from the removed AI
 * Preferences questions and are kept only so older saved data loads.
 */
@Serializable
data class AiPreferences(
    // ========== Life Priorities (1-5 scale) ==========
    // Higher values mean more suggestions related to that area
    val workPriority: Int = 3,
    val educationPriority: Int = 3,
    val familyPriority: Int = 3,
    val healthPriority: Int = 3,
    val socialPriority: Int = 3,
    val hobbyPriority: Int = 3,
    val financePriority: Int = 3,
    val homePriority: Int = 3,
    val growthPriority: Int = 3,

    // ========== About Me ==========
    val lifeSituations: Set<LifeSituation> = setOf(LifeSituation.WORKING_PROFESSIONAL),
    val energyPattern: EnergyPattern = EnergyPattern.STEADY,
    val livingEnvironment: LivingEnvironment = LivingEnvironment.SUBURBAN,
    val industry: Industry = Industry.NOT_SET,
    val profession: Profession = Profession.NOT_SET,

    // ========== Lifestyle Vibes (multi-select) ==========
    val isActiveLifestyle: Boolean = false,
    val isWeekendWarrior: Boolean = false,
    val isHomebody: Boolean = false,
    val isSocialButterfly: Boolean = false,
    val isQuietIntrovert: Boolean = false,
    val isOutdoorsLover: Boolean = false,
    val isFoodie: Boolean = false,
    val isDigitalNative: Boolean = false,

    // ========== Situation Flags ==========
    val hasKids: Boolean = false,
    val hasPets: Boolean = false,
    val isCareGiver: Boolean = false,
    val livesAlone: Boolean = false,

    // ========== Interests ==========
    val interests: Set<Interest> = emptySet(),

    // ========== AI Behavior Settings ==========
    val suggestionCount: SuggestionCount = SuggestionCount.MODERATE,
    val suggestionStyle: SuggestionStyle = SuggestionStyle.BALANCED,
    val includeHealthReminders: Boolean = true,
    val includeSocialReminders: Boolean = true,
    val includeDeadlineWarnings: Boolean = true,

    // ========== Special Modes ==========
    val vacationMode: Boolean = false,
    /** Last day of Vacation mode, yyyy-MM-dd; null = until turned off (Oct 2026). */
    val vacationUntil: String? = null,
    val crunchMode: Boolean = false,
    val holidayMode: Boolean = false,

    // ========== Daily Rhythm (NEW) ==========
    val planningHorizon: PlanningHorizon = PlanningHorizon.DAY_BY_DAY,
    val focusStyle: FocusStyle = FocusStyle.MIXED,
    val sleepSchedule: SleepSchedule = SleepSchedule.FLEXIBLE,
    val commuteStyle: CommuteStyle = CommuteStyle.HYBRID,
    val routinePreference: RoutinePreference = RoutinePreference.BALANCED,
    val stressResponse: StressResponse = StressResponse.ORGANIZE,

    // ========== Meta ==========
    val setupComplete: Boolean = false,
    val lastUpdated: Long = 0L
) {
    companion object {
        /**
         * The AI options BooxDay still uses (29 Oct 2026). A measured test of every AI Preferences
         * answer (252 AI answers) found only these change what the AI says: how many suggestions,
         * Vacation, and the Health and Social suggestion switches. The owner chose to keep these
         * three and remove the rest, so every other stored answer is dropped here and never reaches
         * a prompt or a score. The other fields stay in the class only so older saved data still loads.
         */
        fun AiPreferences?.keptOptions(today: java.time.LocalDate = java.time.LocalDate.now()): AiPreferences {
            // Vacation turns itself off after its last day, so it can't stay on unnoticed
            val onVacation = (this?.vacationMode ?: false) && vacationLasts(this?.vacationUntil, today)
            return AiPreferences(
                suggestionCount = this?.suggestionCount ?: SuggestionCount.MODERATE,
                includeHealthReminders = this?.includeHealthReminders ?: true,
                includeSocialReminders = this?.includeSocialReminders ?: true,
                vacationMode = onVacation,
                vacationUntil = if (onVacation) this?.vacationUntil else null,
                setupComplete = true,
                lastUpdated = this?.lastUpdated ?: 0L
            )
        }

        /** True while [today] is on or before the last day [until]; no date (or an unreadable one) = no end. */
        private fun vacationLasts(until: String?, today: java.time.LocalDate): Boolean =
            until == null || runCatching { !today.isAfter(java.time.LocalDate.parse(until)) }.getOrDefault(true)

        /** The preferences to put in AI requests: only the kept options ([keptOptions]). */
        fun AiPreferences?.forPrompt(): AiPreferences = keptOptions()

        /** The one special mode in force: Vacation, the only mode kept (29 Oct 2026). */
        fun AiPreferences.activeMode(): SpecialMode? = if (vacationMode) SpecialMode.VACATION else null
    }
}

/**
 * User's current life situation/role.
 */
@Serializable
enum class LifeSituation(private val displayNameRes: Int, private val descriptionRes: Int) {
    STUDENT(R.string.label_student, R.string.message_focused_on_education_and_learning),
    WORKING_PROFESSIONAL(R.string.label_working_professional, R.string.message_career_focused_with_regular_work_schedule),
    FREELANCER(R.string.message_freelancer_self_employed, R.string.message_flexible_schedule_self_managed_work),
    STAY_AT_HOME_PARENT(R.string.message_stay_at_home_parent, R.string.message_primary_focus_on_family_and_home),
    RETIRED(R.string.label_retired, R.string.message_free_from_work_obligations),
    BETWEEN_JOBS(R.string.label_between_jobs, R.string.message_currently_seeking_new_opportunities),
    PART_TIME(R.string.message_part_time_worker, R.string.message_working_reduced_hours),
    ENTREPRENEUR(R.string.label_entrepreneur, R.string.message_building_or_running_own_business);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's energy pattern throughout the day.
 */
@Serializable
enum class EnergyPattern(private val displayNameRes: Int, private val descriptionRes: Int) {
    MORNING_PERSON(R.string.label_morning_person, R.string.message_most_productive_in_early_hours),
    NIGHT_OWL(R.string.label_night_owl, R.string.message_most_productive_in_evening_night),
    STEADY(R.string.label_steady_throughout, R.string.message_consistent_energy_all_day),
    AFTERNOON_PEAK(R.string.label_afternoon_peak, R.string.message_most_productive_mid_day);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's living environment.
 */
@Serializable
enum class LivingEnvironment(private val displayNameRes: Int, private val descriptionRes: Int) {
    URBAN(R.string.label_urban_city, R.string.message_fast_paced_city_life),
    SUBURBAN(R.string.label_suburban, R.string.message_balance_of_access_and_space),
    RURAL(R.string.label_rural_countryside, R.string.message_quiet_nature_focused_living),
    REMOTE(R.string.message_remote_off_grid, R.string.message_minimal_access_to_urban_amenities);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's industry for personalization.
 */
@Serializable
enum class Industry(private val displayNameRes: Int) {
    NOT_SET(R.string.label_not_set),
    TECHNOLOGY(R.string.message_technology_and_software),
    HEALTHCARE(R.string.message_healthcare_and_medical),
    EDUCATION(R.string.message_education_and_training),
    FINANCE(R.string.message_finance_and_insurance),
    GOVERNMENT(R.string.message_government_and_public_sector),
    RETAIL(R.string.message_retail_and_consumer_services),
    MANUFACTURING(R.string.message_manufacturing_and_industrial),
    CONSTRUCTION_REAL_ESTATE(R.string.message_construction_and_real_estate),
    MEDIA(R.string.message_media_and_entertainment),
    PROFESSIONAL_SERVICES(R.string.label_professional_services),
    HOSPITALITY(R.string.message_hospitality_and_travel),
    NONPROFIT(R.string.message_nonprofit_and_community),
    OTHER(R.string.message_other_or_not_listed);

    val displayName: String get() = uiText(displayNameRes)
}

/**
 * User's profession for personalization.
 */
@Serializable
enum class Profession(private val displayNameRes: Int) {
    NOT_SET(R.string.label_not_set),
    ENGINEERING_IT(R.string.message_engineering_and_it),
    PRODUCT_PROJECT(R.string.message_product_or_project_management),
    DESIGN_CREATIVE(R.string.message_design_and_creative),
    MARKETING_COMMUNICATIONS(R.string.message_marketing_and_communications),
    SALES_BUSINESS_DEV(R.string.message_sales_and_business_development),
    OPERATIONS_ADMIN(R.string.message_operations_and_administration),
    FINANCE_ACCOUNTING(R.string.message_finance_and_accounting),
    HR_PEOPLE_OPS(R.string.message_hr_and_people_ops),
    HEALTHCARE_CLINICAL(R.string.message_healthcare_and_clinical),
    EDUCATION_RESEARCH(R.string.message_education_research_and_teaching),
    LEGAL_COMPLIANCE(R.string.message_legal_and_compliance),
    ENTREPRENEUR(R.string.message_entrepreneur_or_founder),
    STUDENT(R.string.label_student),
    OTHER(R.string.message_other_or_not_listed);

    val displayName: String get() = uiText(displayNameRes)
}

/**
 * User interests for personalized suggestions.
 */
@Serializable
enum class Interest(private val displayNameRes: Int, val category: InterestCategory) {
    // Creative
    READING(R.string.label_reading, InterestCategory.CREATIVE),
    WRITING(R.string.label_writing, InterestCategory.CREATIVE),
    ART(R.string.label_art_drawing, InterestCategory.CREATIVE),
    MUSIC(R.string.label_music, InterestCategory.CREATIVE),
    PHOTOGRAPHY(R.string.label_photography, InterestCategory.CREATIVE),
    CRAFTS(R.string.label_crafts_diy, InterestCategory.CREATIVE),

    // Physical
    FITNESS(R.string.label_fitness_exercise, InterestCategory.PHYSICAL),
    YOGA(R.string.label_yoga_meditation, InterestCategory.PHYSICAL),
    SPORTS(R.string.label_sports, InterestCategory.PHYSICAL),
    HIKING(R.string.label_hiking_nature, InterestCategory.PHYSICAL),
    CYCLING(R.string.label_cycling, InterestCategory.PHYSICAL),

    // Intellectual
    TECHNOLOGY(R.string.label_technology_gadgets, InterestCategory.INTELLECTUAL),
    SCIENCE(R.string.label_science, InterestCategory.INTELLECTUAL),
    LANGUAGES(R.string.label_language_learning, InterestCategory.INTELLECTUAL),
    HISTORY(R.string.label_history, InterestCategory.INTELLECTUAL),
    PODCASTS(R.string.label_podcasts, InterestCategory.INTELLECTUAL),

    // Social
    COOKING(R.string.label_cooking_baking, InterestCategory.SOCIAL),
    GARDENING(R.string.label_gardening, InterestCategory.SOCIAL),
    TRAVEL(R.string.label_travel, InterestCategory.SOCIAL),
    VOLUNTEERING(R.string.label_volunteering, InterestCategory.SOCIAL),
    GAMING(R.string.label_gaming, InterestCategory.SOCIAL),

    // Professional
    INVESTING(R.string.label_investing_finance, InterestCategory.PROFESSIONAL),
    CAREER_GROWTH(R.string.label_career_development, InterestCategory.PROFESSIONAL),
    NETWORKING(R.string.label_networking, InterestCategory.PROFESSIONAL),
    SIDE_PROJECTS(R.string.label_side_projects, InterestCategory.PROFESSIONAL);

    val displayName: String get() = uiText(displayNameRes)
}

/**
 * Categories for grouping interests in UI.
 */
@Serializable
enum class InterestCategory(private val displayNameRes: Int) {
    CREATIVE(R.string.label_creative),
    PHYSICAL(R.string.label_physical_active),
    INTELLECTUAL(R.string.label_intellectual),
    SOCIAL(R.string.label_social_lifestyle),
    PROFESSIONAL(R.string.label_professional);

    val displayName: String get() = uiText(displayNameRes)
}

/**
 * How many suggestions the user wants to receive.
 */
@Serializable
enum class SuggestionCount(private val displayNameRes: Int, val count: Int) {
    MINIMAL(R.string.message_minimal_3_4, 4),
    MODERATE(R.string.message_moderate_5_7, 6),
    COMPREHENSIVE(R.string.message_comprehensive_8_10, 9);

    val displayName: String get() = uiText(displayNameRes)
}

/**
 * The tone/style of AI suggestions.
 */
@Serializable
enum class SuggestionStyle(private val displayNameRes: Int, private val descriptionRes: Int) {
    PRACTICAL(R.string.label_practical, R.string.message_focus_on_concrete_actionable_tasks),
    BALANCED(R.string.label_balanced, R.string.message_mix_of_practical_tasks_and_wellness_reminders),
    HOLISTIC(R.string.label_holistic, R.string.message_include_self_care_reflection_and_work_life_balance);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

// ═══════════════════════════════════════════════════════════════════════════
// DAILY RHYTHM ENUMS (NEW)
// ═══════════════════════════════════════════════════════════════════════════

/**
 * How far ahead the user typically plans.
 */
@Serializable
enum class PlanningHorizon(private val displayNameRes: Int, private val descriptionRes: Int) {
    DAY_BY_DAY(R.string.message_day_by_day, R.string.message_focus_on_today_plan_tomorrow_when_it_comes),
    WEEKLY(R.string.label_weekly_view, R.string.message_plan_the_week_ahead_on_sunday_monday),
    MONTHLY(R.string.label_monthly_goals, R.string.message_set_monthly_objectives_break_into_weeks);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * How the user prefers to work on tasks.
 */
@Serializable
enum class FocusStyle(private val displayNameRes: Int, private val descriptionRes: Int) {
    DEEP_FOCUS(R.string.label_deep_focus, R.string.message_long_uninterrupted_blocks_for_complex_work),
    TASK_SWITCHING(R.string.label_task_switching, R.string.message_jump_between_tasks_frequently),
    MIXED(R.string.label_mixed, R.string.message_deep_focus_for_some_tasks_switching_for_others);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's typical sleep pattern.
 */
@Serializable
enum class SleepSchedule(private val displayNameRes: Int, private val descriptionRes: Int) {
    EARLY_BIRD(R.string.label_early_bird, R.string.message_early_to_bed_early_to_rise),
    NIGHT_OWL(R.string.label_night_owl, R.string.message_late_nights_later_mornings),
    FLEXIBLE(R.string.label_flexible, R.string.message_varies_based_on_circumstances);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's typical commute/work location situation.
 */
@Serializable
enum class CommuteStyle(private val displayNameRes: Int, private val descriptionRes: Int) {
    REMOTE(R.string.label_fully_remote, R.string.message_work_from_home_every_day),
    COMMUTE(R.string.label_daily_commute, R.string.message_go_to_office_workplace_daily),
    HYBRID(R.string.label_hybrid, R.string.message_mix_of_remote_and_in_person),
    VARIES(R.string.label_varies, R.string.message_different_every_week);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * User's preference for routine vs spontaneity.
 */
@Serializable
enum class RoutinePreference(private val displayNameRes: Int, private val descriptionRes: Int) {
    STRUCTURED(R.string.label_structured, R.string.message_i_thrive_on_consistent_routines),
    SPONTANEOUS(R.string.label_spontaneous, R.string.message_i_prefer_flexibility_and_variety),
    BALANCED(R.string.label_balanced, R.string.message_routine_for_some_things_flexible_for_others);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}

/**
 * How the user responds to stress/pressure.
 */
@Serializable
enum class StressResponse(private val displayNameRes: Int, private val descriptionRes: Int) {
    ORGANIZE(R.string.label_get_organized, R.string.message_make_lists_break_things_down_tackle_it),
    DECOMPRESS(R.string.label_take_breaks, R.string.message_step_back_breathe_then_return_refreshed),
    PUSH_THROUGH(R.string.label_push_through, R.string.message_power_through_until_it_s_done);

    val displayName: String get() = uiText(displayNameRes)
    val description: String get() = uiText(descriptionRes)
}
