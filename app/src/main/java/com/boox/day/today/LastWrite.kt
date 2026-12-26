package com.boox.day.today

import com.boox.day.i18n.DisplayDates
import com.boox.day.R
import com.boox.day.i18n.uiText
import android.content.Context
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * When a background writer last did its job, or why its last try failed (Oct 2026, plan B2): daily
 * notes and the sleep screen work unseen, so their Preferences cards say "Last written today at 18:05"
 * or what went wrong. Kept in the writer's own device-only prefs.
 */
class LastWrite(private val prefsName: String) {

    data class Record(val okMs: Long, val failMs: Long, val failReason: String?)

    fun succeeded(context: Context, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_OK, nowMs).apply()
    }

    fun failed(context: Context, reason: String, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_FAIL, nowMs).putString(KEY_REASON, reason).apply()
    }

    fun read(context: Context): Record = prefs(context).let {
        Record(it.getLong(KEY_OK, 0L), it.getLong(KEY_FAIL, 0L), it.getString(KEY_REASON, null))
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    companion object {
        private const val KEY_OK = "last_ok_ms"
        private const val KEY_FAIL = "last_fail_ms"
        private const val KEY_REASON = "last_fail_reason"

        private fun failureLabel(reason: String): String = when (reason) {
            "the folder can't be written to" -> uiText(R.string.message_the_folder_can_t_be_written_to)
            "the note couldn't be saved" -> uiText(R.string.message_the_note_couldn_t_be_saved)
            else -> reason
        }

        /** The card's line: the newer of the last success and the last failure. */
        fun statusText(
            record: Record,
            done: String,
            use24Hour: Boolean,
            nowMs: Long = System.currentTimeMillis(),
            zone: ZoneId = ZoneId.systemDefault()
        ): String = when {
            record.okMs == 0L && record.failMs == 0L -> uiText(R.string.label_not_yet, done)
            record.failMs > record.okMs ->
                uiText(R.string.planner_last_try_failed, whenText(record.failMs, nowMs, zone, use24Hour)) + (record.failReason?.let { uiText(R.string.label_failure_reason_suffix, failureLabel(it)) } ?: "")
            else -> uiText(R.string.label_last, done, whenText(record.okMs, nowMs, zone, use24Hour))
        }

        /** "today at 18:05", "yesterday at 00:05", "on Mon 26 Oct at 09:00". */
        internal fun whenText(ms: Long, nowMs: Long, zone: ZoneId, use24Hour: Boolean): String {
            val time = Instant.ofEpochMilli(ms).atZone(zone)
            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val clock = time.format(DisplayDates.dateTime(if (use24Hour) "HH:mm" else "h:mm a", Locale.ENGLISH))
            val day: LocalDate = time.toLocalDate()
            return when (day) {
                today -> uiText(R.string.label_today_at, clock)
                today.minusDays(1) -> uiText(R.string.label_yesterday_at, clock)
                else -> uiText(R.string.label_on_at, time.format(DisplayDates.dateTime("EEE d MMM", Locale.ENGLISH)), clock)
            }
        }
    }
}
