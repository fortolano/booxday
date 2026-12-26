package com.boox.day.data.model

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy

/**
 * The memo page backgrounds offered in Page background (Insert → Background), and the one a new memo
 * page starts with (9 Dec 2026). Before, every new page started blank whatever was picked, so a
 * pattern chosen for today was gone on tomorrow's page; [AppSettings.defaultNativeTemplate] was kept
 * but never read.
 */
object PageBackgrounds {
    data class Choice(val key: String, val name: String)

    val choices = listOf(
        Choice("blank", uiText(R.string.label_blank)),
        Choice("dotted", uiText(R.string.label_dotted)),
        Choice("lined", uiText(R.string.label_lined)),
        Choice("squared", uiText(R.string.label_squared)),
    )

    private const val BLANK = "blank"
    private const val PREFS = "page_background"
    private const val KEY_APPLY_TO_NEW = "apply_to_new_pages"

    fun nameOf(key: String): String = choices.firstOrNull { it.key == key }?.name ?: uiText(R.string.label_blank)

    /**
     * A background that is no content of its own: Blank or one of the patterns above. A new page may
     * start with a pattern now, so Multi-Device Sync's "untouched page" (left alone until it holds
     * ink, text, a picture, a file or an event) takes any of these, not only Blank: otherwise every
     * day merely looked at would send an empty page to the other tablets.
     */
    fun isPlain(background: String, backgroundType: String): Boolean =
        backgroundType == "native" && choices.any { it.key == background }

    /** What a new memo page starts with: the background picked for new pages, else Blank. */
    fun forNewPage(settings: AppSettings = GlobalAppSettings.current): String =
        settings.defaultNativeTemplate.takeIf { key -> choices.any { it.key == key } } ?: BLANK

    /**
     * Same, read from the saved settings while they aren't loaded yet: at a cold start today's page
     * can be made before MainActivity loads them, and the in-memory defaults would make it Blank.
     */
    fun forNewPage(context: Context): String {
        if (GlobalAppSettings.loaded) return forNewPage(GlobalAppSettings.current)
        val saved = runCatching {
            KvProxy(context.applicationContext).get(APP_SETTINGS_KEY, AppSettings.serializer())
        }.getOrNull()
        return forNewPage(saved ?: GlobalAppSettings.current)
    }

    /** "Also use for new pages" in Page background, on until the user turns it off (this tablet only). */
    fun appliesToNewPages(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_APPLY_TO_NEW, true)

    fun setAppliesToNewPages(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_APPLY_TO_NEW, on).apply()
    }
}
