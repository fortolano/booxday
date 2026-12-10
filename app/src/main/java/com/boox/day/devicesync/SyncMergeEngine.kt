package com.boox.day.devicesync

import java.security.MessageDigest

/**
 * Pure, deterministic conflict-resolution rules for BooxDay Multi-Device Sync (§7).
 */
object SyncMergeEngine {

    /**
     * Merges a local and remote `DayPage.pageIds` list with smart blank-page collapse (AC-2, §7.1):
     * - Case 1: Only one side has content and the other only auto-created a single empty page ->
     *   collapse to the page(s) with content, returning the dropped empty page ID.
     * - Case 2: Both sides only auto-created a single empty page with different UUIDs ->
     *   deterministically keep the lexicographically smaller `pageId` so all devices converge identically.
     * - Case 3: Both sides have content -> ordered union preserving every non-empty page from both devices.
     */
    data class DayPageMergeResult(
        val mergedPageIds: List<String>,
        val droppedEmptyLocalPageIds: Set<String>
    )

    fun mergeDayPages(
        localPageIds: List<String>,
        remotePageIds: List<String>,
        pageHasContent: (String) -> Boolean,
        remoteIsAutoCreatedEmpty: Boolean,
        tombstonedPageIds: Set<String> = emptySet(),
        pageOrderHlc: Map<String, String> = emptyMap()
    ): DayPageMergeResult {
        val liveLocal = localPageIds.filterNot { it in tombstonedPageIds }.distinct()
        val liveRemote = remotePageIds.filterNot { it in tombstonedPageIds }.distinct()

        val localEmptySingle = liveLocal.size == 1 && !pageHasContent(liveLocal[0])
        val remoteEmptySingle = liveRemote.size == 1 && remoteIsAutoCreatedEmpty && !pageHasContent(liveRemote[0])

        if (liveLocal == liveRemote) {
            return DayPageMergeResult(liveLocal, emptySet())
        }

        // Case 2: Both sides auto-created a single blank page with different UUIDs -> smallest ID wins
        if (localEmptySingle && remoteEmptySingle) {
            val winner = minOf(liveLocal[0], liveRemote[0])
            val dropped = if (liveLocal[0] != winner) setOf(liveLocal[0]) else emptySet()
            return DayPageMergeResult(listOf(winner), dropped)
        }

        // Case 1a: Local only has an untouched blank auto-page, remote has real content -> drop local blank.
        // Never when the remote day lists that page too (9 Dec 2026): it is shared, not a stray blank of
        // ours, and dropping it deleted a page the merged day still listed (a shared page whose ink was
        // erased, or one shared with a pattern before plain patterns counted as untouched).
        if (localEmptySingle && liveRemote.isNotEmpty() && !remoteEmptySingle && liveLocal[0] !in liveRemote) {
            return DayPageMergeResult(liveRemote, setOf(liveLocal[0]))
        }

        // Case 1b: Remote only has an untouched blank auto-page, local has real content -> keep local
        if (remoteEmptySingle && liveLocal.isNotEmpty() && !localEmptySingle) {
            return DayPageMergeResult(liveLocal, emptySet())
        }

        // Case 3: Both have content (or several pages) -> deterministic ordered union. Nothing is
        // dropped here: a blank page in a day with other pages is one the user added (possibly a
        // moment ago, about to write on it), and a remote list may simply be older than the local one.
        // Deleted pages are already out through their tombstones.
        val union = (liveLocal + liveRemote).distinct()
        val sorted = union.sortedWith(compareBy<String>({ pageOrderHlc[it].orEmpty() }, { it }))
        return DayPageMergeResult(sorted, emptySet())
    }

    /**
     * Field-level HLC merge for the same logical task (`syncTaskId`) (AC-4, §7.1).
     * Concurrent edits to distinct fields (e.g. Device A ticks `isCompleted`, Device B sets `priority` + `dueDay`)
     * both survive deterministically.
     */
    data class MergedTaskResult(
        val merged: TaskPayload,
        val mergedFieldHlcs: Map<String, String>,
        val slotChanged: Boolean
    )

    fun mergeTaskFields(
        local: TaskPayload,
        localFieldHlcs: Map<String, String>,
        localFallbackHlc: String,
        remote: TaskPayload,
        remoteFieldHlcs: Map<String, String>,
        remoteFallbackHlc: String
    ): MergedTaskResult {
        val mergedHlcs = localFieldHlcs.toMutableMap()

        fun <T> pick(field: String, localVal: T, remoteVal: T): T {
            val lHlc = localFieldHlcs[field] ?: localFallbackHlc
            val rHlc = remoteFieldHlcs[field] ?: remoteFallbackHlc
            return if (HlcTimestamp.compareRaw(rHlc, lHlc) > 0) {
                mergedHlcs[field] = rHlc
                remoteVal
            } else {
                mergedHlcs[field] = lHlc
                localVal
            }
        }

        val slotWinsRemote = HlcTimestamp.compareRaw(
            remoteFieldHlcs["slot"] ?: remoteFallbackHlc,
            localFieldHlcs["slot"] ?: localFallbackHlc
        ) > 0
        if (slotWinsRemote) {
            mergedHlcs["slot"] = remoteFieldHlcs["slot"] ?: remoteFallbackHlc
        } else {
            mergedHlcs["slot"] = localFieldHlcs["slot"] ?: localFallbackHlc
        }

        val rolloverWinsRemote = HlcTimestamp.compareRaw(
            remoteFieldHlcs["rollover"] ?: remoteFallbackHlc,
            localFieldHlcs["rollover"] ?: localFallbackHlc
        ) > 0
        if (rolloverWinsRemote) {
            mergedHlcs["rollover"] = remoteFieldHlcs["rollover"] ?: remoteFallbackHlc
        } else {
            mergedHlcs["rollover"] = localFieldHlcs["rollover"] ?: localFallbackHlc
        }

        val merged = TaskPayload(
            syncTaskId = local.syncTaskId,
            dayDate = if (slotWinsRemote) remote.dayDate else local.dayDate,
            preferredPageIndex = if (slotWinsRemote) remote.preferredPageIndex else local.preferredPageIndex,
            preferredRowIndex = if (slotWinsRemote) remote.preferredRowIndex else local.preferredRowIndex,
            isCompleted = pick("isCompleted", local.isCompleted, remote.isCompleted),
            priority = pick("priority", local.priority, remote.priority),
            typedText = pick("typedText", local.typedText, remote.typedText),
            recognizedText = pick("recognizedText", local.recognizedText, remote.recognizedText),
            convertedText = pick("convertedText", local.convertedText, remote.convertedText),
            parentSyncTaskId = pick("parentSyncTaskId", local.parentSyncTaskId, remote.parentSyncTaskId),
            dueDay = pick("dueDay", local.dueDay, remote.dueDay),
            reminderMinuteOfDay = pick("reminderMinuteOfDay", local.reminderMinuteOfDay, remote.reminderMinuteOfDay),
            estimatedMinutes = pick("estimatedMinutes", local.estimatedMinutes, remote.estimatedMinutes),
            migrationCount = if (rolloverWinsRemote) remote.migrationCount else local.migrationCount,
            originalDate = if (rolloverWinsRemote) remote.originalDate else local.originalDate,
            lastMigratedAt = if (rolloverWinsRemote) remote.lastMigratedAt else local.lastMigratedAt,
            templateId = pick("templateId", local.templateId, remote.templateId),
            externalSyncLink = pick("externalSyncLink", local.externalSyncLink, remote.externalSyncLink),
            createdAt = minOf(local.createdAt, remote.createdAt)
        )

        val slotChanged = merged.dayDate != local.dayDate ||
            merged.preferredPageIndex != local.preferredPageIndex ||
            merged.preferredRowIndex != local.preferredRowIndex

        return MergedTaskResult(merged, mergedHlcs, slotChanged)
    }

    /**
     * Deterministic tie-breaker when two distinct logical tasks claim the same visual slot (AC-3):
     * returns `true` if `incoming` wins the slot (meaning `existing` should be displaced to the next free slot).
     */
    fun incomingWinsSlotCollision(
        existingCreatedAt: Long,
        existingSyncTaskId: String,
        incomingCreatedAt: Long,
        incomingSyncTaskId: String
    ): Boolean {
        val c = incomingCreatedAt.compareTo(existingCreatedAt)
        return if (c != 0) c < 0 else incomingSyncTaskId < existingSyncTaskId
    }

    /** Field-level HLC merge for strictly local `LocalEvent`s (§7.1). */
    fun mergeLocalEventFields(
        local: LocalEventPayload,
        localFieldHlcs: Map<String, String>,
        localFallbackHlc: String,
        remote: LocalEventPayload,
        remoteFieldHlcs: Map<String, String>,
        remoteFallbackHlc: String
    ): Pair<LocalEventPayload, Map<String, String>> {
        val mergedHlcs = localFieldHlcs.toMutableMap()
        fun <T> pick(field: String, localVal: T, remoteVal: T): T {
            val lHlc = localFieldHlcs[field] ?: localFallbackHlc
            val rHlc = remoteFieldHlcs[field] ?: remoteFallbackHlc
            return if (HlcTimestamp.compareRaw(rHlc, lHlc) > 0) {
                mergedHlcs[field] = rHlc
                remoteVal
            } else {
                mergedHlcs[field] = lHlc
                localVal
            }
        }
        val scheduleWinsRemote = HlcTimestamp.compareRaw(
            remoteFieldHlcs["schedule"] ?: remoteFallbackHlc,
            localFieldHlcs["schedule"] ?: localFallbackHlc
        ) > 0
        mergedHlcs["schedule"] = if (scheduleWinsRemote) {
            remoteFieldHlcs["schedule"] ?: remoteFallbackHlc
        } else {
            localFieldHlcs["schedule"] ?: localFallbackHlc
        }
        val merged = LocalEventPayload(
            id = local.id,
            title = pick("title", local.title, remote.title),
            dayId = if (scheduleWinsRemote) remote.dayId else local.dayId,
            endDayId = if (scheduleWinsRemote) remote.endDayId else local.endDayId,
            startTime = if (scheduleWinsRemote) remote.startTime else local.startTime,
            endTime = if (scheduleWinsRemote) remote.endTime else local.endTime,
            isAllDay = if (scheduleWinsRemote) remote.isAllDay else local.isAllDay,
            location = pick("location", local.location, remote.location),
            description = pick("description", local.description, remote.description),
            colorHex = pick("colorHex", local.colorHex, remote.colorHex),
            attendees = pick("attendees", local.attendees, remote.attendees),
            localCalendarId = pick("localCalendarId", local.localCalendarId, remote.localCalendarId),
            linkedMemoPageId = pick("linkedMemoPageId", local.linkedMemoPageId, remote.linkedMemoPageId),
            createdAt = minOf(local.createdAt, remote.createdAt)
        )
        return merged to mergedHlcs
    }

    /**
     * Concurrent `TextAnnotation` conflict preservation (§7.1):
     * When both devices edited the same text box offline with divergent text, keep the HLC winner
     * in the original box and emit a deterministic adjacent conflict copy so zero prose is lost.
     */
    data class TextAnnotationMergeResult(
        val winner: TextAnnotationPayload,
        val winnerHlc: String,
        val conflictCopy: TextAnnotationPayload? = null
    )

    fun mergeTextAnnotation(
        local: TextAnnotationPayload,
        localHlc: String,
        localWasModifiedSinceSync: Boolean,
        remote: TextAnnotationPayload,
        remoteHlc: String
    ): TextAnnotationMergeResult {
        val remoteWins = HlcTimestamp.compareRaw(remoteHlc, localHlc) > 0
        if (local.content == remote.content || !localWasModifiedSinceSync) {
            return if (remoteWins) {
                TextAnnotationMergeResult(remote, remoteHlc, null)
            } else {
                TextAnnotationMergeResult(local, localHlc, null)
            }
        }
        val winner = if (remoteWins) remote else local
        val loser = if (remoteWins) local else remote
        val winnerHlc = if (remoteWins) remoteHlc else localHlc
        val loserHash = MessageDigest.getInstance("SHA-256")
            .digest(loser.content.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(it) }
        val conflictCopy = loser.copy(
            id = "${local.id}_conflict_$loserHash",
            content = "[Conflict copy] ${loser.content}",
            y = winner.y + winner.height + 16f
        )
        return TextAnnotationMergeResult(winner, winnerHlc, conflictCopy)
    }

    /** Deterministic non-colliding calendar name on custom `LocalCalendar` name collision (§7.1). */
    fun resolveCalendarNameCollision(desiredName: String, existingNames: Set<String>): String {
        if (existingNames.none { it.equals(desiredName, ignoreCase = true) }) return desiredName
        var suffix = 2
        while (true) {
            val candidate = "$desiredName ($suffix)"
            if (existingNames.none { it.equals(candidate, ignoreCase = true) }) return candidate
            suffix++
        }
    }
}
