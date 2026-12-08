package com.boox.day.editor

import android.content.Context
import android.content.SharedPreferences
import com.boox.day.devicesync.MemoOverlapNote
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * What this tablet knows about notes that landed on top of each other (Dec 2026, cross-device plan
 * phase 4). Kept on the device only: never in a backup, never in the database. Two lists:
 * - offers: per memo page, the other tablet's note that the page offers to move below;
 * - notes to send: what this tablet found, told to the other tablets with its next upload
 *   (the tablet that uploaded first cannot find the overlap by itself).
 * Nothing here changes a stroke: a lost entry only loses the offer.
 */
class MemoOverlapStore(private val prefs: SharedPreferences) {

    /** [moveIds]: the other tablet's note, the ink "Move It Below" moves. [otherIds]: the ink it lies on. */
    @Serializable
    data class Offer(val moveIds: List<String>, val otherIds: List<String>)

    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun addOffer(pageId: String, moveIds: List<String>, otherIds: List<String>) {
        if (moveIds.isEmpty() || otherIds.isEmpty()) return
        val known = offer(pageId)
        val merged = Offer(
            moveIds = ((known?.moveIds ?: emptyList()) + moveIds).distinct(),
            otherIds = ((known?.otherIds ?: emptyList()) + otherIds).distinct(),
        )
        prefs.edit().putString(OFFER_PREFIX + pageId, json.encodeToString(merged)).apply()
    }

    @Synchronized
    fun offer(pageId: String): Offer? =
        prefs.getString(OFFER_PREFIX + pageId, null)?.let { runCatching { json.decodeFromString<Offer>(it) }.getOrNull() }

    @Synchronized
    fun clearOffer(pageId: String) {
        prefs.edit().remove(OFFER_PREFIX + pageId).apply()
    }

    @Synchronized
    fun addNoteToSend(note: MemoOverlapNote) {
        prefs.edit().putString(KEY_TO_SEND, json.encodeToString(notesToSend() + note)).apply()
    }

    @Synchronized
    fun notesToSend(): List<MemoOverlapNote> =
        prefs.getString(KEY_TO_SEND, null)
            ?.let { runCatching { json.decodeFromString<List<MemoOverlapNote>>(it) }.getOrNull() }
            ?: emptyList()

    /** [sent] went out with an upload that arrived. */
    @Synchronized
    fun clearSent(sent: List<MemoOverlapNote>) {
        if (sent.isEmpty()) return
        val left = notesToSend() - sent.toSet()
        prefs.edit().apply { if (left.isEmpty()) remove(KEY_TO_SEND) else putString(KEY_TO_SEND, json.encodeToString(left)) }.apply()
    }

    companion object {
        const val PREFS = "memo_overlaps"
        private const val OFFER_PREFIX = "offer_"
        private const val KEY_TO_SEND = "to_send"

        fun get(context: Context) =
            MemoOverlapStore(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
