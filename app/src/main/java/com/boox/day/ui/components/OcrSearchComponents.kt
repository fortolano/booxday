package com.boox.day.ui.components

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ocr.model.Domain
import com.boox.day.ocr.model.Intent

// Readable labels for the handwriting categories and purposes (Boox Notes filters). The search-tab
// components that lived here were removed with the Boox Notes redesign (Oct 2026).

/**
 * Format domain enum to readable label.
 */
internal fun formatDomainLabel(domain: Domain): String {
    return when (domain) {
        // Merged domains
        Domain.EDUCATION -> uiText(R.string.label_education)
        Domain.PROFESSIONAL -> uiText(R.string.label_professional)
        Domain.LIFE -> uiText(R.string.label_life)
        // Distinct domains
        Domain.TEACHING -> uiText(R.string.label_teaching)
        Domain.TECH -> uiText(R.string.label_tech)
        Domain.FINANCE -> uiText(R.string.label_finance)
        Domain.HEALTH -> uiText(R.string.label_health)
        Domain.SPIRITUAL -> uiText(R.string.label_spiritual)
        Domain.CREATIVE -> uiText(R.string.label_creative)
        Domain.TRAVEL -> uiText(R.string.label_travel)
        Domain.LEGAL -> uiText(R.string.label_legal)
        Domain.HOME -> uiText(R.string.label_home)
        Domain.SHOPPING -> uiText(R.string.label_shopping)
        Domain.BUSINESS -> uiText(R.string.label_business)
        Domain.STRATEGY -> uiText(R.string.label_strategy)
        Domain.SOCIAL_MEDIA -> uiText(R.string.label_social_media)
        Domain.ENTREPRENEURSHIP -> uiText(R.string.label_startup)
        Domain.LDS_LEADERSHIP -> uiText(R.string.label_church)
        Domain.FOOD -> uiText(R.string.label_food)
        Domain.COMMUNITY -> uiText(R.string.label_community)
        Domain.PET -> uiText(R.string.label_pets)
        Domain.MISC -> uiText(R.string.label_other)
    }
}

/**
 * Format intent enum to readable label.
 */
internal fun formatIntentLabel(intent: Intent): String {
    return when (intent) {
        Intent.TODO_LIST -> uiText(R.string.label_to_do)
        Intent.PLANNING -> uiText(R.string.label_planning)
        Intent.GOAL_SETTING -> uiText(R.string.label_goals)
        Intent.DAILY_REVIEW -> uiText(R.string.label_review)
        Intent.FOCUS_SESSION -> uiText(R.string.label_focus)
        Intent.MEETING_NOTES -> uiText(R.string.label_meeting)
        Intent.CALL_LOG -> uiText(R.string.label_call)
        Intent.BRAINSTORM -> uiText(R.string.label_ideas)
        Intent.JOURNAL -> uiText(R.string.label_journal)
        Intent.LECTURE_NOTES -> uiText(R.string.label_lecture)
        Intent.LESSON_PLAN -> uiText(R.string.label_lesson)
        Intent.GRADING -> uiText(R.string.label_grading)
        Intent.CLASSROOM_MGMT -> uiText(R.string.label_class_mgmt)
        Intent.CURRICULUM_DEV -> uiText(R.string.label_curriculum)
        Intent.PARENT_COMM -> uiText(R.string.label_parent)
        Intent.IEP_504 -> uiText(R.string.label_iep_504)
        Intent.FACULTY_MEETING -> uiText(R.string.label_faculty)
        Intent.STUDENT_RECORD -> uiText(R.string.label_student_2)
        Intent.ADVISING -> uiText(R.string.label_advising)
        Intent.STUDY_PLAN -> uiText(R.string.label_study)
        Intent.ASSIGNMENT_WORK -> uiText(R.string.label_assignment)
        Intent.READING_NOTES -> uiText(R.string.label_reading)
        Intent.LAB_NOTES -> uiText(R.string.label_lab)
        Intent.THESIS_WORK -> uiText(R.string.label_thesis)
        Intent.COURSE_PLANNING -> uiText(R.string.label_course)
        Intent.REFERENCE -> uiText(R.string.label_reference)
        Intent.INSTRUCTIONS -> uiText(R.string.label_instructions)
        Intent.CONTACT_INFO -> uiText(R.string.label_contacts)
        Intent.EXPENSE_LOG -> uiText(R.string.label_expenses)
        Intent.BUDGET -> uiText(R.string.label_budget)
        Intent.DRAFT_MESSAGE -> uiText(R.string.label_draft)
        Intent.TALKING_POINTS -> uiText(R.string.label_talking_pts)
        Intent.PROS_CONS -> uiText(R.string.label_pros_cons)
        Intent.COMPARISON -> uiText(R.string.label_compare)
        Intent.ACTION_REVIEW -> uiText(R.string.label_review)
        Intent.TROUBLESHOOTING -> uiText(R.string.label_troubleshoot)
        Intent.RESEARCH -> uiText(R.string.label_research)
        Intent.LEADERSHIP_NOTES -> uiText(R.string.label_leadership)
        Intent.PEOPLE_MANAGEMENT -> uiText(R.string.label_people_mgmt)
        Intent.STRATEGY_PLANNING -> uiText(R.string.label_strategy)
        Intent.BUSINESS_MODEL -> uiText(R.string.label_biz_model)
        Intent.METRICS_TRACKING -> uiText(R.string.label_metrics)
        Intent.STAKEHOLDER_UPDATE -> uiText(R.string.label_stakeholder)
        Intent.STARTUP_IDEAS -> uiText(R.string.label_startup)
        Intent.FUNDRAISING -> uiText(R.string.label_fundraising)
        Intent.PRODUCT_DEV -> uiText(R.string.label_product)
        Intent.CONTENT_PLAN -> uiText(R.string.label_content)
        Intent.SOCIAL_ANALYTICS -> uiText(R.string.label_analytics)
        Intent.CAMPAIGN_NOTES -> uiText(R.string.label_campaign)
        Intent.LDS_COUNCIL -> uiText(R.string.label_council)
        Intent.LDS_MINISTERING -> uiText(R.string.label_ministering)
        Intent.CREATIVE_WRITING -> uiText(R.string.label_writing)
        Intent.RECIPE -> uiText(R.string.label_recipe)
        Intent.PACKING_LIST -> uiText(R.string.label_packing)
        Intent.DEVOTIONAL -> uiText(R.string.label_devotional)
        Intent.TRANSCRIPT -> uiText(R.string.label_transcript)
        Intent.CHEAT_SHEET -> uiText(R.string.label_cheat_sheet)
        Intent.QUOTE_SNIPPET -> uiText(R.string.label_quote)
        Intent.WISHLIST -> uiText(R.string.label_wishlist)
        Intent.FREEFORM -> uiText(R.string.label_notes_2)
    }
}
