package com.boox.day.tasksync

import android.content.SharedPreferences
import com.boox.day.diagnostics.Log
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.TaskSyncOp
import com.boox.day.data.db.TaskSyncOutboxEntry

/**
 * Sends the outbox to one account of one service (Oct 2026). Plan steps 1.8 and 2.2-2.3.
 * - The outbox is in the database, so what waits survives restarts and lost connections.
 * - A failed entry waits longer each time (1 min, 2, 4 ... up to 6 h); a busy service's own wait is
 *   kept; offline and "sign in again" stop the run with everything kept.
 * - **Mass-delete guard:** with more than [MASS_DELETE_LIMIT] deletes waiting, nothing is sent until
 *   the user chooses ([approveWaitingDeletes] / [keepWaitingDeletesInService]), so a bug or a big
 *   clear on the tablet can't silently empty someone's lists.
 * - **Match before create:** a new task with the words of an orphaned link takes that link over
 *   (Undo of a move, a recognition hiccup) instead of making a second copy.
 * - Parents go before their subtasks, so a subtask can name its parent's copy.
 * - **Changed in the service since the last sync:** [merger] takes the change in, then the send
 *   is tried once more. Gone from the service, or its whole list: [merger] decides.
 * - A task kept on the tablet (deleted in the service while changed here) is never sent.
 */
internal class TaskSyncSender(
    private val db: AppDatabase,
    private val service: TaskSyncService,
    private val merger: TaskSyncMerger,
    private val accountEmail: String,
    private val serverUrl: String = "",
    private val prefs: SharedPreferences,
    private val clock: () -> Long = System::currentTimeMillis
) {
    sealed class Outcome {
        data class Sent(val count: Int) : Outcome()
        data class Deferred(val sent: Int) : Outcome()
        data class WaitingForAccount(val sent: Int) : Outcome()
        data class PausedForDeletes(val waiting: Int) : Outcome()
        object NeedsReconnect : Outcome()
        object Offline : Outcome()
        data class Busy(val retryAt: Long) : Outcome()
    }

    /** No list for new tasks yet ("New tasks go to" not chosen): the task waits. */
    private class NoListYet : Exception("No list for new tasks")

    private enum class Delivery { SENT, CHANGED_AGAIN, LOCAL, OTHER_ACCOUNT }

    private val sync = db.taskSyncDao()
    private val tasks = db.taskDao()
    private val marks = CreateMarks(prefs, service.provider, accountEmail, serverUrl)

    suspend fun sendDue(): Outcome {
        val waitingDeletes = sync.countDeletesAfter(prefs.getLong(KEY_DELETES_APPROVED_UP_TO, 0L))
        if (waitingDeletes > MASS_DELETE_LIMIT) {
            Log.w(TAG, "Paused: $waitingDeletes deletes waiting for the user's OK")
            return Outcome.PausedForDeletes(waitingDeletes)
        }
        val due = sync.getDueOutbox(clock())
            .sortedBy { entry -> entry.op == TaskSyncOp.UPSERT && tasks.getById(entry.taskId)?.parentTaskId != null }
        var sent = 0
        for (listed in due) {
            // Read again: sent with another (a subtask before its parent's delete), or moved with its
            // task to another row by a merge (the link and its waiting change go along)
            val entry = sync.getOutboxEntry(listed.id) ?: continue
            try {
                val delivery = when (entry.op) {
                    TaskSyncOp.DELETE -> sendDelete(entry)
                    else -> sendUpsert(entry.taskId)
                }
                when (delivery) {
                    Delivery.OTHER_ACCOUNT -> {
                        // Do not confirm or discard work owned by another account. A
                        // deliberate account change has its own reconciliation in turnOn.
                        sync.markOutboxFailed(entry.id, entry.attempts, clock() + MAX_WAIT_MS, "OtherAccount")
                    }
                    Delivery.LOCAL -> sync.deleteOutboxEntry(entry.id)
                    Delivery.SENT -> {
                        sync.deleteOutboxEntry(entry.id)
                        sent++
                    }
                    Delivery.CHANGED_AGAIN -> sent++
                }
            } catch (e: TaskSyncServiceException.SignInNeeded) {
                return Outcome.NeedsReconnect
            } catch (e: TaskSyncServiceException.Offline) {
                return Outcome.Offline
            } catch (e: TaskSyncServiceException.Busy) {
                val retryAt = clock() + (e.retryAfterMs ?: DEFAULT_BUSY_WAIT_MS)
                sync.markOutboxFailed(entry.id, entry.attempts, retryAt, "Busy")
                return Outcome.Busy(retryAt)
            } catch (e: Exception) {
                val attempts = entry.attempts + 1
                val wait = minOf(MAX_WAIT_MS, FIRST_WAIT_MS shl minOf(attempts - 1, 20))
                // The class only: messages can hold a task's words, which never go into logs
                sync.markOutboxFailed(entry.id, attempts, clock() + wait, e.javaClass.simpleName)
                Log.w(TAG, "Send failed (${e.javaClass.simpleName}), try $attempts, next in ${wait / 1000} s")
            }
        }
        return when {
            sync.nextOutboxAttemptAt() != null -> Outcome.Deferred(sent)
            sync.waitingForAccount() -> Outcome.WaitingForAccount(sent)
            else -> Outcome.Sent(sent)
        }
    }

    /** The user said yes to the waiting deletes: they go on the next run. */
    fun approveWaitingDeletes() {
        prefs.edit().putLong(KEY_DELETES_APPROVED_UP_TO, sync.lastDeleteId()).apply()
    }

    /** The user said keep them: the waiting deletes are dropped; the copies stay in the service. */
    fun keepWaitingDeletesInService() {
        sync.dropDeletesAfter(prefs.getLong(KEY_DELETES_APPROVED_UP_TO, 0L))
    }

    /** The lists the user ticked; tasks in other lists stay on the tablet, unsent (owner decision 31). */
    private fun tickedLists(): Set<String> =
        sync.getListsFor(service.provider, accountEmail, serverUrl).mapTo(HashSet()) { it.listId }

    /**
     * A link or a waiting delete that belongs to this service and account (Dec 2026). With
     * Multi-Device Sync a task can arrive carrying the link another tablet made, for another
     * service or account: its copy is that tablet's to change. Until now only the list id was
     * compared, and two CalDAV servers can use the same list path.
     */
    private fun isOurs(provider: String?, email: String?, server: String?): Boolean =
        provider == null || (provider == service.provider && email == accountEmail && (server ?: "") == serverUrl)

    private suspend fun sendDelete(entry: TaskSyncOutboxEntry): Delivery {
        val listId = entry.listId ?: return Delivery.LOCAL
        val remoteId = entry.remoteId ?: return Delivery.LOCAL
        if (!isOurs(entry.provider, entry.accountEmail, entry.serverUrl)) return Delivery.OTHER_ACCOUNT
        if (listId !in tickedLists()) return Delivery.LOCAL  // an unticked list: Google keeps its copy
        // Kept in the service (a To Do repeating task, owner decision 89): its subtasks stay under it there
        if (service.keepsOnDelete(listId, remoteId)) return Delivery.LOCAL
        // A cleared parent's subtasks stay on the tablet (TaskRepository.clearTaskSlot), but Google
        // may delete them with their parent (its docs don't say): they move out first, also the
        // ones made subtasks on the phone (owner decision 24). If one can't be sent, the delete waits.
        for (child in sync.getChildLinks(service.provider, accountEmail, serverUrl, listId, remoteId)) {
            when (sendUpsert(child.taskId, leavingParent = remoteId)) {
                Delivery.OTHER_ACCOUNT -> return Delivery.OTHER_ACCOUNT
                Delivery.CHANGED_AGAIN -> Unit
                else -> tasks.dropQueuedSyncUpsert(child.taskId)
            }
        }
        try {
            service.delete(listId, remoteId)
        } catch (e: TaskSyncServiceException.LeftCopyChanged) {
            // An old copy a move left, changed since: kept, so the edit isn't lost; read in full, its
            // list brings it in as a task of its own at the next pull (doubled at worst)
            sync.setPullCursor(service.provider, accountEmail, serverUrl, e.listId, null)
            Log.i(TAG, "An old copy a move left changed since; kept, it comes in as a task of its own")
        }
        return Delivery.SENT
    }

    /**
     * Sends the task's current state; CHANGED_AGAIN when it changed again while being sent (sent again).
     * [leavingParent]: the service's parent is about to be deleted, so the copy moves out of it
     * even where the tablet's grouping didn't change.
     */
    /**
     * The task card's List for a task not in the service yet (owner decision 57): it goes now, to
     * [listId]. False: it has no words yet (handwriting not read), so it can't go.
     */
    suspend fun sendNewTo(taskId: String, listId: String): Boolean {
        if (sync.getLink(taskId) == null) sendUpsert(taskId, toListId = listId)
        return sync.getLink(taskId)?.let { isOurs(it.provider, it.accountEmail, it.serverUrl) } == true
    }

    private suspend fun sendUpsert(taskId: String, leavingParent: String? = null, retried: Boolean = false, toListId: String? = null): Delivery {
        val task = tasks.getById(taskId) ?: return Delivery.LOCAL  // row gone: the trigger queued its delete
        val title = TaskSyncRules.textToSend(task) ?: return Delivery.LOCAL  // no words: the scanner decides
        var link: TaskSyncLink? = sync.getLink(task.id)
        if (link?.keptOnTablet == true) return Delivery.LOCAL  // deleted in the service while changed here: tablet only
        if (link == null) {
            sync.findOrphan(service.provider, accountEmail, serverUrl, title)?.let { orphan ->
                tasks.moveSyncLink(orphan.taskId, task.id)
                link = sync.getLink(task.id)
            }
        }
        val current = link
        if (current != null && !isOurs(current.provider, current.accountEmail, current.serverUrl)) return Delivery.OTHER_ACCOUNT
        val ticked = tickedLists()
        if (current != null && current.listId !in ticked) return Delivery.LOCAL  // an unticked list: stays here (decision 31)
        // (a parent's copy in another service or account is not this subtask's parent here)
        val parentLink = task.parentTaskId?.let { sync.getLink(it) }
            ?.takeIf { isOurs(it.provider, it.accountEmail, it.serverUrl) }
        // A new subtask goes to its parent's list: a service keeps a subtask in its parent's list
        val listId = current?.listId
            ?: toListId?.takeIf { it in ticked }
            ?: parentLink?.listId?.takeIf { it in ticked }
            ?: sync.getDefaultList(service.provider, accountEmail, serverUrl)?.listId
            ?: throw NoListYet()
        // The hash uses the parent's copy as the scanner does; one in another list isn't sent as parent
        val hashParentId = parentLink?.remoteId
        val parentRemoteId = parentLink?.takeIf { it.listId == listId }?.remoteId
        // Undated in the service until the user gives it a due day or moves it (owner decision 1)
        val staysUndated = current != null && current.remoteUndated && task.dueDay == null && task.dayDate == current.syncedDueDay
        val dueDay = if (staysUndated) null else TaskSyncRules.dueDay(task)
        // Priority and reminder only where the service carries them (a CalDAV list)
        val extras = if (service.carriesExtras) TaskSyncRules.extras(task, dueDay) else null

        // The service compares the parent with the tablet's last sent one (owner decision 24)
        val asLinked = if (leavingParent != null) current?.copy(syncedParentRemoteId = leavingParent) else current
        // H15: persist a deterministic creation op UID before sending a new task so an interrupted
        // response doesn't duplicate; with the parent and words of this send (TaskSyncMerger's proof)
        val existingOpId = if (asLinked == null) marks.opIdOf(task.id) else null
        val createOpId = if (asLinked == null) marks.mark(task.id, parentRemoteId, title) else null
        val createRetry = existingOpId != null
        val knownRemoteIds = if (createRetry) {
            sync.getLinksInList(service.provider, accountEmail, serverUrl, listId).mapTo(HashSet()) { it.remoteId }
        } else emptySet()

        val remote = try {
            service.upsert(
                OutgoingTask(
                    taskId = task.id,
                    listId = listId,
                    title = title,
                    completed = task.isCompleted,
                    dueDay = dueDay,
                    parentRemoteId = parentRemoteId,
                    extras = extras,
                    createOpId = createOpId,
                    createRetry = createRetry,
                    knownRemoteIds = knownRemoteIds
                ),
                asLinked
            )
        } catch (e: TaskSyncServiceException.RemoteChanged) {
            // Changed in the service since the last sync: merged in, then sent once more
            if (retried || merger.merge(e.remote) == TaskSyncMerger.Result.WAITS) throw e
            // The merge may have moved the task to its new due day: the link knows its row now
            val row = current?.let { sync.getLinkByRemote(it.provider, it.accountEmail, it.serverUrl, it.listId, it.remoteId) }
            return sendUpsert(row?.taskId ?: taskId, leavingParent, retried = true)
        } catch (e: TaskSyncServiceException.NotFound) {
            if (current == null || merger.gone(current) == TaskSyncMerger.Result.WAITS) throw e
            return Delivery.LOCAL
        } catch (e: TaskSyncServiceException.ListGone) {
            if (merger.listGone(e.listId) == TaskSyncMerger.Result.WAITS) throw e
            return Delivery.LOCAL
        }
        // Ticked, the copy is the next one of its repeat now (a To Do repeating task, owner decision
        // 100): the task stays ticked here, never sent again; the next one comes in as a new task
        if (remote.rolledOver && current != null) {
            merger.keepRolledOver(current)
            return Delivery.SENT
        }

        val sentHash = TaskSyncRules.contentHash(task, hashParentId, service.carriesExtras)
        val keptTitle = remote.title ?: title  // as the service keeps it, so the pull sees no change
        // A new copy, or a parent move: the service's parent is now the one sent, unless the service
        // kept the copy where it was (a step of a To Do repeating task)
        val moved = asLinked == null || parentRemoteId != asLinked.syncedParentRemoteId
        val serviceParent = if (moved && !remote.parentKept) parentRemoteId else current?.remoteParentId
        // The priority as the service keeps it (To Do: only A), so its copy's is compared with that
        val keptPriority = extras?.priority?.let(service::keptPriority)
        val now = clock()
        db.runInTransaction<Unit> {
            if (sync.getLink(task.id) == null) {
                sync.insertLink(
                    TaskSyncLink(
                        taskId = task.id, provider = service.provider, accountEmail = accountEmail, serverUrl = serverUrl,
                        listId = remote.listId, remoteId = remote.remoteId, remoteVersion = remote.version,
                        syncedTitle = keptTitle, syncedCompleted = task.isCompleted, syncedDueDay = dueDay ?: task.dayDate,
                        syncedParentRemoteId = parentRemoteId, remoteParentId = serviceParent, contentHash = sentHash,
                        remoteUndated = staysUndated, syncedPriority = keptPriority, syncedReminder = extras?.reminderMinute,
                        syncedAt = now
                    )
                )
            } else {
                // The copy may have a new id now (a To Do step that became a task)
                sync.updateSyncedLink(
                    task.id, remote.listId, remote.remoteId, remote.version, keptTitle, task.isCompleted,
                    dueDay ?: task.dayDate, parentRemoteId, serviceParent, sentHash, staysUndated,
                    keptPriority, extras?.reminderMinute, now
                )
                // The copy it replaces may still be there: deleted later, retried until certain
                if (current != null) remote.oldCopyLeft?.let { queueDelete(task.id, current.listId, it, now) }
            }
        }
        if (createOpId != null) marks.clear(task.id)
        // Changed while it was being sent: keep the entry, the newer state goes next
        val after = tasks.getById(task.id) ?: return Delivery.SENT
        return if (TaskSyncRules.contentHash(after, hashParentId, service.carriesExtras) != sentHash) {
            Delivery.CHANGED_AGAIN
        } else Delivery.SENT
    }

    private fun queueDelete(taskId: String, listId: String, remoteId: String, now: Long) {
        sync.insertOutboxEntry(
            TaskSyncOutboxEntry(
                op = TaskSyncOp.DELETE, taskId = taskId, provider = service.provider, accountEmail = accountEmail,
                serverUrl = serverUrl, listId = listId, remoteId = remoteId, createdAt = now
            )
        )
    }

    companion object {
        private const val TAG = "TaskSyncSender"
        const val MASS_DELETE_LIMIT = 20
        internal const val KEY_DELETES_APPROVED_UP_TO = "deletes_approved_up_to"
        private const val FIRST_WAIT_MS = 60_000L
        private const val MAX_WAIT_MS = 6 * 60 * 60_000L
        private const val DEFAULT_BUSY_WAIT_MS = 60_000L
    }
}
