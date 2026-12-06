package com.boox.day.devicesync

/**
 * How a day's memo pages look to the other tablets. Used by the scanner (what to send) and by the
 * applier (what counts as "already shared"), so both always agree.
 *
 * A blank page this tablet made and never sent is nobody else's business: BooxDay opens a blank
 * page for every day you look at, and a user adds a page before writing on it. Such a page is left
 * out of what is sent until it has content. It is never taken out of the local day, so nothing
 * is ever removed under the pen.
 */
internal object DayPageSyncView {
    /** Meta marker for a page row created only because a remote day or stroke named it (no PAGE op seen yet). */
    const val BARE_PAGE_HASH = "bare-remote-page"

    /** The day's pages as peers should see them; a day that would be left empty keeps all its pages. */
    fun sharedPageIds(pageIds: List<String>, isLocalOnlyBlank: (String) -> Boolean): List<String> {
        val kept = pageIds.filterNot(isLocalOnlyBlank)
        return if (kept.isEmpty()) pageIds else kept
    }

    fun hash(date: String, sharedPageIds: List<String>): String =
        DeviceSyncScanner.sha256Hex("$date|${sharedPageIds.joinToString(",")}")
}
