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

    fun addOffer(pageId: String, moveIds: List<String>, otherIds: List<String>) { synchronized(LOCK) {
        if (moveIds.isEmpty() || otherIds.isEmpty()) return
        val known = offer(pageId)
        val merged = Offer(
            moveIds = ((known?.moveIds ?: emptyList()) + moveIds).distinct(),
            otherIds = ((known?.otherIds ?: emptyList()) + otherIds).distinct(),
        )
        prefs.edit().putString(OFFER_PREFIX + pageId, json.encodeToString(merged)).apply()
    }}

    fun offer(pageId: String): Offer? = synchronized(LOCK) {
        prefs.getString(OFFER_PREFIX + pageId, null)?.let { runCatching { json.decodeFromString<Offer>(it) }.getOrNull() }
    }

    fun clearOffer(pageId: String) { synchronized(LOCK) {
        prefs.edit().remove(OFFER_PREFIX + pageId).apply()
    }}

    fun addNoteToSend(note: MemoOverlapNote) { synchronized(LOCK) {
        prefs.edit().putString(KEY_TO_SEND, json.encodeToString(notesToSend() + note)).apply()
    }}

    fun notesToSend(): List<MemoOverlapNote> = synchronized(LOCK) {
        prefs.getString(KEY_TO_SEND, null)
            ?.let { runCatching { json.decodeFromString<List<MemoOverlapNote>>(it) }.getOrNull() }
            ?: emptyList()
    }

    /** [sent] went out with an upload that arrived. */
    fun clearSent(sent: List<MemoOverlapNote>) { synchronized(LOCK) {
        if (sent.isEmpty()) return
        val left = notesToSend() - sent.toSet()
        prefs.edit().apply { if (left.isEmpty()) remove(KEY_TO_SEND) else putString(KEY_TO_SEND, json.encodeToString(left)) }.apply()
    }}

    /**
     * [notes] were put on the upload with [seq]. If only the reply to that upload is lost, the
     * engine learns later that the file did arrive: [arrived] then takes them off the list, so
     * they are not sent a second time (which would bring back an offer someone already answered).
     */
    fun markRiding(seq: Long, notes: List<MemoOverlapNote>) = synchronized(LOCK) {
        if (notes.isEmpty()) return@synchronized
        prefs.edit().putString(KEY_RIDING, json.encodeToString(Riding(seq, notes))).apply()
    }

    fun arrived(seq: Long) = synchronized(LOCK) {
        val riding = prefs.getString(KEY_RIDING, null)
            ?.let { runCatching { json.decodeFromString<Riding>(it) }.getOrNull() }
        if (riding != null && riding.seq == seq) {
            clearSent(riding.notes)
            prefs.edit().remove(KEY_RIDING).apply()
        }
    }

    /**
     * Stroke adds that went up with upload [seq]. A tablet that had not yet read that upload when
     * it sent its own ink wrote without seeing these strokes: they count as "not seen" for it
     * (two tablets that sync at the same moment both have an empty queue when the other's ink comes).
     */
    fun recordUploaded(seq: Long, strokeIds: List<String>) = synchronized(LOCK) {
        if (strokeIds.isEmpty()) return@synchronized
        val kept = (uploads().filter { it.seq != seq } + Upload(seq, strokeIds)).sortedBy { it.seq }.takeLast(KEPT_UPLOADS)
        prefs.edit().putString(KEY_UPLOADS, json.encodeToString(kept)).apply()
    }

    /** Stroke ids of this tablet's recent uploads after [seq]. */
    fun uploadedAfter(seq: Long): Set<String> = synchronized(LOCK) {
        uploads().filter { it.seq > seq }.flatMap { it.strokeIds }.toSet()
    }

    private fun uploads(): List<Upload> =
        prefs.getString(KEY_UPLOADS, null)?.let { runCatching { json.decodeFromString<List<Upload>>(it) }.getOrNull() } ?: emptyList()

    /** Another sync space, or sync starting over: nothing kept here belongs to it. */
    fun clearAll() = synchronized(LOCK) {
        prefs.edit().clear().apply()
    }

    @Serializable
    private data class Riding(val seq: Long, val notes: List<MemoOverlapNote>)

    @Serializable
    private data class Upload(val seq: Long, val strokeIds: List<String>)

    companion object {
        const val PREFS = "memo_overlaps"
        private const val OFFER_PREFIX = "offer_"
        private const val KEY_TO_SEND = "to_send"
        private const val KEY_RIDING = "riding"
        private const val KEY_UPLOADS = "uploads"
        private const val KEPT_UPLOADS = 20

        /** One lock for every instance: they all write the same file. */
        private val LOCK = Any()

        fun get(context: Context) =
            MemoOverlapStore(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
