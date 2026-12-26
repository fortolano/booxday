package com.boox.day.io

import com.boox.day.R
import com.boox.day.i18n.uiText
import android.net.Uri

/** How an export ended (Nov 2026). [message] is what the user reads. */
sealed interface ExportOutcome {
    val message: String

    /** The files that were written; some pages may have failed, which [message] says. */
    data class Saved(val uris: List<Uri>, val mimeType: String, override val message: String) : ExportOutcome

    /** Nothing on the chosen pages, so nothing was written. */
    data class Empty(override val message: String) : ExportOutcome

    data class Failed(override val message: String) : ExportOutcome

    companion object {
        val FAILED_MESSAGE: String get() = uiText(R.string.message_couldn_t_save_the_file_your_earlier_exports)
        val TOO_BIG_MESSAGE: String get() = uiText(R.string.message_this_day_is_too_big_for_one_file)
        val EMPTY_PAGE_MESSAGE: String get() = uiText(R.string.message_this_page_is_empty_so_nothing_was_exported)
        val EMPTY_PAGES_MESSAGE: String get() = uiText(R.string.message_these_pages_are_empty_so_nothing_was_exported)
        val NO_MEMOS_MESSAGE: String get() = uiText(R.string.message_no_memos_in_these_dates)
        val TOO_BIG_DATES_MESSAGE: String get() = uiText(R.string.message_these_dates_are_too_big_for_one_file)
        private val NOT_READ_NOTE: String get() = uiText(R.string.message_handwriting_wasn_t_typed_its_language_pack_isn)
        private val MOVED_NOTE: String get() = uiText(R.string.message_couldn_t_reach_the_chosen_folder)

        /** What to say when [target] held nothing to export. */
        fun emptyMessage(target: ExportTarget): String = when {
            target is ExportTarget.Days -> NO_MEMOS_MESSAGE
            target is ExportTarget.Page || (target is ExportTarget.DayPages && target.pageIds.size == 1) -> EMPTY_PAGE_MESSAGE
            else -> EMPTY_PAGES_MESSAGE
        }

        /** [saved] with what else the user should know. */
        fun withNotes(saved: String, handwritingNotRead: Boolean, movedToDefault: Boolean): String =
            (if (movedToDefault) MOVED_NOTE else "") + saved + if (handwritingNotRead) NOT_READ_NOTE else ""
    }
}
