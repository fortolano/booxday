package com.boox.day.i18n

import java.text.SimpleDateFormat
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Only for human-readable labels. Never use these patterns when parsing, naming files,
 * indexing notes, sending data to a provider or storing a date.
 */
internal object DisplayDates {
    val chinese: Boolean get() = isSimplifiedChinese()

    fun locale(fallback: Locale): Locale =
        if (chinese) Locale.SIMPLIFIED_CHINESE else fallback

    fun pattern(original: String): String {
        if (!chinese) return original
        return when (original) {
            "MMMM yyyy", "MMM yyyy" -> "yyyy年M月"
            "MMM d", "MMMM d", "d MMM" -> "M月d日"
            "MMM d, yyyy", "MMMM d, yyyy", "d MMM yyyy" -> "yyyy年M月d日"
            "EEE d" -> "d日 EEE"
            "EEE, MMM d", "EEE, d MMM", "EEE d MMM" -> "M月d日 EEE"
            "EEE, MMM d, yyyy", "EEE d MMM yyyy" -> "yyyy年M月d日 EEE"
            "EEEE, MMM d", "EEEE, d MMM", "EEEE, MMMM d", "EEEE, d MMMM" -> "M月d日 EEEE"
            "EEEE, MMM d, yyyy", "EEEE, MMMM d, yyyy", "EEEE, d MMMM yyyy" -> "yyyy年M月d日 EEEE"
            "h:mm a" -> "ah:mm"
            "h a" -> "ah点"
            "MMM d, h:mm a", "d MMM, h:mm a" -> "M月d日 ah:mm"
            "MMM d 'at' HH:mm" -> "M月d日 HH:mm"
            "dd MMM yyyy HH:mm" -> "yyyy年M月d日 HH:mm"
            "MMM d, yyyy h:mm a", "MMM d, yyyy 'at' h:mm a", "MMMM d, yyyy 'at' h:mm a" ->
                "yyyy年M月d日 ah:mm"
            else -> original
        }
    }

    fun dateTime(original: String, locale: Locale? = null): DateTimeFormatter = when {
        chinese -> DateTimeFormatter.ofPattern(pattern(original), Locale.SIMPLIFIED_CHINESE)
        locale != null -> DateTimeFormatter.ofPattern(original, locale)
        else -> DateTimeFormatter.ofPattern(original)
    }

    fun simple(original: String, fallback: Locale): SimpleDateFormat =
        SimpleDateFormat(pattern(original), locale(fallback))

    // Chinese short names share the prefix 周 or 星期. The last character identifies the day.
    fun dayInitial(shortName: String): String =
        if (chinese) shortName.takeLast(1) else shortName.first().uppercaseChar().toString()
}
