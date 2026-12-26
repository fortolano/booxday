package com.boox.day.i18n

import android.content.res.Resources
import androidx.annotation.StringRes
import java.util.Locale
import java.util.ServiceLoader

// Labels also appear on the e-ink canvas, in the sleep screen renderer and in
// notifications. None of these needs an Activity or a running composition.
@Volatile private var uiResources: Resources? = null

internal fun installUiResources(resources: Resources) {
    uiResources = resources
}

// Plain JVM callers (including the presentation tests) can supply a catalog
// without initializing the Android application or any of its background jobs.
internal fun interface UiTextSource {
    fun template(@StringRes id: Int): String
}

private val hostSource by lazy { ServiceLoader.load(UiTextSource::class.java).first() }

internal fun uiText(@StringRes id: Int): String =
    uiResources?.getString(id) ?: hostSource.template(id)

internal fun uiText(@StringRes id: Int, vararg args: Any?): String {
    val res = uiResources
    if (res != null) return res.getString(id, *args)
    val pattern = hostSource.template(id)
    return String.format(Locale.ROOT, pattern, *args)
}

internal fun isSimplifiedChinese(
    // Without Android resources the JVM source above supplies the default English catalog.
    locale: Locale = uiResources?.configuration?.locales?.get(0) ?: Locale.ENGLISH
): Boolean {
    if (locale.language != "zh") return false
    return when (locale.script) {
        "Hans" -> true
        "Hant" -> false
        else -> locale.country != "HK" && locale.country != "MO" && locale.country != "TW"
    }
}
