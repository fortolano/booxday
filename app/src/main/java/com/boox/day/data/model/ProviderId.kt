package com.boox.day.data.model

import com.boox.day.R
import com.boox.day.i18n.uiText

/**
 * Identifies a calendar provider (Google, Outlook, etc.)
 * Used throughout the app to distinguish events and accounts by their source.
 *
 * @property displayName Human-readable name for UI display
 * @property key Stable string key used for database storage and serialization
 */
enum class ProviderId(
    private val displayNameRes: Int,
    val key: String
) {
    /**
     * Google Calendar provider (Gmail, Google Workspace)
     */
    GOOGLE(R.string.label_google_calendar, "GOOGLE"),

    /**
     * Microsoft Outlook provider (Outlook.com, Office365)
     */
    OUTLOOK(R.string.label_outlook_calendar, "OUTLOOK"),

    /**
     * A CalDAV server: iCloud, Fastmail, Nextcloud or any other (plan stage 3, Oct 2026). Signs in
     * with a name and an (app) password; the account row's serverUrl says which server.
     */
    CALDAV(R.string.label_caldav_calendar, "CALDAV");

    val displayName: String get() = uiText(displayNameRes)

    companion object {
        /**
         * Parse provider from database key string.
         * Returns GOOGLE as default for backward compatibility with existing events.
         */
        fun fromKey(key: String): ProviderId = fromKeyOrNull(key) ?: GOOGLE // Default for migration compatibility

        /**
         * The provider for a stored key, or null for one this version doesn't know. Accounts use
         * this (Oct 2026): an account of an unknown provider must never be synced as Google.
         * Events keep [fromKey]'s fallback for display ("LOCAL" and older rows).
         */
        fun fromKeyOrNull(key: String): ProviderId? = when (key.uppercase()) {
            GOOGLE.key -> GOOGLE
            OUTLOOK.key -> OUTLOOK
            CALDAV.key -> CALDAV
            else -> null
        }
    }
}
