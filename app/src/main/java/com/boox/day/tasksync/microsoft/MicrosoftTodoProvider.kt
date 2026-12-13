package com.boox.day.tasksync.microsoft

import android.content.Context
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.TaskSyncProvider
import com.boox.day.sync.microsoft.GraphException
import com.boox.day.sync.microsoft.MicrosoftGraph
import com.boox.day.sync.microsoft.MicrosoftScopes
import com.boox.day.sync.outlook.OutlookAuthManager
import com.boox.day.sync.provider.OutlookCalendarProvider
import com.boox.day.tasksync.OutgoingTask
import com.boox.day.tasksync.RemoteChanges
import com.boox.day.tasksync.RemoteList
import com.boox.day.tasksync.RemoteTask
import com.boox.day.tasksync.RemoteTaskState
import com.boox.day.tasksync.TaskExtras
import com.boox.day.tasksync.TaskSync
import com.boox.day.tasksync.TaskSyncService
import com.boox.day.tasksync.TaskSyncServiceException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * Microsoft To Do as a task service (Nov 2026, owner decisions 79-84), on Microsoft Graph with the
 * Outlook account already in Calendar Accounts and its own Tasks.ReadWrite permission, asked when
 * Task Sync is turned on. Plan: C:\Users\fort\.claude\plans\microsoft-todo-onedrive.md, part 1.
 *
 * - **Lists:** every To Do list but "Flagged email" (decision 84); the main one is To Do's "Tasks".
 * - **Reading:** Graph's delta per list with each task's steps; the cursor is the round's
 *   deltaLink, and one Microsoft forgot starts a new round. A step change changes its task, so it
 *   comes with it (measured 25 Nov 2026).
 * - **Steps are BooxDay's subtasks** (decision 79): words and tick only; a step's remote id is its
 *   task's id, [TodoFields.STEP] and its own. A step added on the phone comes as a normal task on
 *   its parent's day (decision 24); a subtask's due day, reminder and priority stay on the tablet.
 * - **Priority A is To Do's star** (decision 80); B and C stay on the tablet ([TodoFields]).
 *   **Reminder** like CalDAV (decision 81): a task's own reminder time on its due day.
 * - **Dates** always go as UTC, worked out on the tablet: Microsoft's time-zone rules and the
 *   tablet's can differ, and BooxDay follows the tablet's clock. A due day is midnight UTC of the
 *   day, as To Do itself keeps due days; a reminder is its real moment ([TodoFields], 25 Nov 2026).
 * - **Repeating tasks** (decisions 82, 100): the current one comes in. Ticked, To Do keeps the
 *   task's id for the next one and makes a done copy (measured 25 Nov 2026). The tablet's task then
 *   stays ticked on its day with its steps, kept on the tablet only, and the id comes in as a new
 *   task: ticked here ([RemoteTask.rolledOver]), or on the phone on clear evidence only
 *   ([RemoteTaskState.rolledOver]). A repeating task or a step of one is never deleted (decision 89).
 * - **Moving to another list** (decision 83): a copy in the new list and the old one deleted; a
 *   task with attachments or a repeat is refused.
 * - An update first reads the copy and stops with [TaskSyncServiceException.RemoteChanged] if it
 *   changed since the last sync, then changes only what changed on the tablet; notes are never touched.
 *
 * Never log a task's words or a request or answer body.
 */
internal class MicrosoftTodoProvider(
    private val graph: MicrosoftGraph,
    /** The links of a list: which steps are on the tablet (a step deleted with its task has no delta entry of its own). */
    private val linksIn: suspend (listId: String) -> List<TaskSyncLink> = { emptyList() },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    /** The done copies that already proved a phone tick (owner decision 100); null: within one round only. */
    private val usedDoneCopies: UsedDoneCopies? = null,
    /** Old copies a move left behind, to be deleted only as they were ([deleteLeftCopy]). */
    private val leftCopies: LeftCopies? = null
) : TaskSyncService {

    override val provider: String = TaskSyncProvider.MICROSOFT_TODO
    override val carriesExtras: Boolean = true

    /** A step is part of its task: ticked, it rolls over with it. */
    override fun isPartOf(subtaskRemoteId: String, remoteId: String): Boolean =
        TodoFields.isStep(subtaskRemoteId) && TodoFields.taskOf(subtaskRemoteId) == remoteId

    override fun keptPriority(priority: String): String = TodoFields.keptPriority(priority)

    /** The steps the last [moveToList] copied: old remote id to new one, for [takenAlong]. */
    private val movedSteps = HashMap<String, String>()

    // ── Lists ──

    override suspend fun lists(): List<RemoteList> = call { todoLists().map(::remoteListOf) }

    /** To Do's own list ("Tasks"). */
    override suspend fun mainList(): RemoteList? = call {
        val lists = todoLists()
        (lists.firstOrNull { it.str("wellknownListName") == DEFAULT_LIST } ?: lists.firstOrNull())?.let(::remoteListOf)
    }

    /** Every list but "Flagged email" (owner decision 84). */
    private suspend fun todoLists(): List<JsonObject> {
        val found = mutableListOf<JsonObject>()
        try {
            pages(LISTS) { found += it.items() }
        } catch (e: GraphException.Http) {
            if (e.status == 404) throw TaskSyncServiceException.NotAvailable(e)  // a mailbox without To Do
            throw e
        }
        return found.filter { it.str("id") != null && it.str("wellknownListName") != FLAGGED_EMAILS }
    }

    // ── Reading ──

    override suspend fun changes(listId: String, cursor: String?): RemoteChanges = call {
        val round = onList(listId) {
            try {
                delta(listId, cursor)
            } catch (e: StaleCursor) {
                delta(listId, null)  // Microsoft forgot where the last round ended: all again, which is harmless
            }
        }
        val links = linksIn(listId).filter { !it.keptOnTablet }
        val linked = links.mapTo(HashSet()) { it.remoteId }
        leftCopies?.done(listId, linked)  // a left copy linked to a tablet task of its own is that task now
        val linkOf = links.associateBy { it.remoteId }
        val stepLinks = links.filter { TodoFields.isStep(it.remoteId) }.groupBy { TodoFields.taskOf(it.remoteId) }
        val out = mutableListOf<RemoteTaskState>()
        val present = mutableListOf<JsonObject>()
        for (item in round.items) {
            val id = item.str("id") ?: continue
            if (item.containsKey(REMOVED)) {
                out += goneState(listId, id)
                // Its steps went with it
                stepLinks[id].orEmpty().forEach { out += goneState(listId, it.remoteId) }
            } else {
                present += item
            }
        }
        val rolled = rolledOverOnThePhone(listId, present, linkOf)
        for (item in present) {
            val id = item.str("id")!!
            val task = taskState(listId, item).copy(rolledOver = id in rolled)
            out += task
            val steps = stepItems(item) ?: continue  // steps not listed: none taken as deleted
            out += stepChanges(listId, id, task.completed, steps, linked, stepLinks[id].orEmpty())
        }
        RemoteChanges(out, round.deltaLink)
    }

    /**
     * Repeating tasks ticked on the phone (owner decision 100): To Do keeps the task's id for the
     * next one and makes a done copy. Taken as a tick only on clear evidence, both of: the tablet's
     * copy is now due on exactly the next date of its own repeat after the day the tablet last had,
     * and a ticked task with the same title and repeat is due, or was ticked, on that day (in this
     * round, else found by its title), made since the tablet last saw the copy. A done copy proves
     * one tick only: one that is the evidence for two tasks (two series alike) is the evidence for
     * neither, and one used is never used for another task again ([usedDoneCopies], also in a later
     * pull). Anything less is a date change: the task moves (decision 43).
     */
    private suspend fun rolledOverOnThePhone(listId: String, present: List<JsonObject>, linkOf: Map<String, TaskSyncLink>): Set<String> {
        val evidence = HashMap<String, Set<String>>()  // task id -> the done copies that show its tick
        for (open in present) {
            if (open.str("status") == COMPLETED) continue
            val recurrence = open.obj("recurrence") ?: continue
            val id = open.str("id") ?: continue
            val link = linkOf[id] ?: continue  // not on the tablet: nothing to keep
            if (link.remoteUndated) continue
            val lastDue = link.syncedDueDay ?: continue
            val lastSeen = instantOf(link.remoteVersion) ?: continue
            val next = TodoFields.nextDue(recurrence, LocalDate.parse(lastDue)) ?: continue  // can't tell: no evidence
            if (dueOf(open) != next.toString()) continue
            fun showsTheTick(copy: JsonObject): Boolean {
                val copyId = copy.str("id") ?: return false
                val made = instantOf(copy.str("createdDateTime")) ?: return false
                return copyId != id && copy.str("status") == COMPLETED && TodoFields.sameSeries(copy, open) &&
                    (dueOf(copy) == lastDue || TodoFields.dayOf(copy.obj("completedDateTime"), zone()) == lastDue) &&
                    !made.isBefore(lastSeen) && usedDoneCopies?.usedByAnother(listId, copyId, id) != true
            }
            val copies = present.filter(::showsTheTick).ifEmpty { titled(listId, open.str("title").orEmpty()).filter(::showsTheTick) }
            if (copies.isNotEmpty()) evidence[id] = copies.mapNotNullTo(HashSet()) { it.str("id") }
        }
        val rolled = HashSet<String>()
        for ((id, copies) in evidence) {
            val own = copies.firstOrNull { copy -> evidence.none { (other, theirs) -> other != id && copy in theirs } } ?: continue
            usedDoneCopies?.use(listId, own, id)
            rolled += id
        }
        return rolled
    }

    /** A task's steps as read now, and the ones on the tablet that are gone. */
    private fun stepChanges(
        listId: String,
        taskId: String,
        taskDone: Boolean,
        steps: List<JsonObject>,
        linked: Set<String>,
        onTablet: List<TaskSyncLink>
    ): List<RemoteTaskState> {
        val states = steps.mapNotNull { stepState(listId, taskId, it) }
        val there = states.mapTo(HashSet()) { it.remoteId }
        // A finished task's steps don't come to the tablet as new tasks (like decision 27's finished tasks)
        return states.filter { it.remoteId in linked || !taskDone } +
            onTablet.filter { it.remoteId !in there }.map { goneState(listId, it.remoteId) }
    }

    private class StaleCursor : Exception("Delta cursor expired")

    private class Round(val items: List<JsonObject>, val deltaLink: String)

    /** One delta round from [cursor] (null: everything), every page of it. */
    private suspend fun delta(listId: String, cursor: String?): Round {
        val items = mutableListOf<JsonObject>()
        var next = cursor ?: "${tasksPath(listId)}/delta?\$expand=checklistItems"
        while (true) {
            val page = try {
                get(next)
            } catch (e: GraphException.Http) {
                if (cursor != null && isStale(e)) throw StaleCursor()
                throw e
            }
            items += page.items()
            val more = page.str(NEXT_LINK)
            if (more != null) {
                next = more
                continue
            }
            return Round(items, page.str(DELTA_LINK) ?: throw IllegalStateException("A delta round without its end"))
        }
    }

    override suspend fun fetch(listId: String, remoteId: String): RemoteTaskState? = call {
        if (TodoFields.isStep(remoteId)) {
            val taskId = TodoFields.taskOf(remoteId)
            orNull(listId) { get(stepPath(listId, taskId, TodoFields.stepOf(remoteId))) }?.let { stepState(listId, taskId, it) }
        } else {
            orNull(listId) { get(taskPath(listId, remoteId)) }?.let { taskState(listId, it) }
        }
    }

    /** A moved task's steps have new ids in the new list. */
    override suspend fun takenAlong(toListId: String, remoteId: String): RemoteTaskState? =
        fetch(toListId, movedSteps[remoteId] ?: remoteId)

    override suspend fun allIds(listId: String): Set<String> = call {
        val stepsOnTablet = linksIn(listId).map { it.remoteId }.filter(TodoFields::isStep).groupBy(TodoFields::taskOf)
        val ids = HashSet<String>()
        onList(listId) {
            pages("${tasksPath(listId)}?\$expand=checklistItems&\$top=$PAGE_SIZE") { page ->
                for (item in page.items()) {
                    val id = item.str("id") ?: continue
                    ids += id
                    val steps = stepItems(item)
                    if (steps == null) {
                        ids += stepsOnTablet[id].orEmpty()  // steps not listed: none taken as deleted
                    } else {
                        steps.mapNotNullTo(ids) { step -> step.str("id")?.let { TodoFields.stepRemoteId(id, it) } }
                    }
                }
            }
        }
        ids
    }

    /** A copy moved on the phone gets a new id in To Do: found by its words and due day, or a step by its words (owner decision 49). */
    override suspend fun findInOtherLists(skip: Set<String>, remoteId: String, title: String?, dueDay: String?, since: Long): RemoteTaskState? {
        val step = TodoFields.isStep(remoteId)
        for (list in lists()) {
            if (list.listId in skip) continue
            val found = try {
                call { onList(list.listId) { lookIn(list.listId, remoteId, step, title, dueDay, since) } }
            } catch (e: TaskSyncServiceException.ListGone) {
                null  // deleted meanwhile: nothing there
            }
            if (found != null) return found
        }
        return null
    }

    private suspend fun lookIn(listId: String, remoteId: String, step: Boolean, title: String?, dueDay: String?, since: Long): RemoteTaskState? {
        var match: RemoteTaskState? = null
        pages("${tasksPath(listId)}?\$expand=checklistItems&\$top=$PAGE_SIZE") { page ->
            for (item in page.items()) {
                if (match != null) return@pages
                val task = taskState(listId, item)
                val recent = (task.modifiedAt ?: Long.MAX_VALUE) >= since
                match = if (!step) {
                    task.takeIf { it.remoteId == remoteId || (title != null && recent && it.title == title && it.dueDay == dueDay) }
                } else if (title != null && recent) {
                    stepItems(item)?.firstOrNull { it.str("displayName") == title }?.let { stepState(listId, task.remoteId, it) }
                } else null
            }
        }
        return match
    }

    // ── Writing ──

    override suspend fun upsert(task: OutgoingTask, link: TaskSyncLink?): RemoteTask = call {
        val parent = stepParent(task.parentRemoteId)
        when {
            link == null && parent != null -> createStep(task.listId, parent, task)
            link == null -> createTask(task.listId, task)
            TodoFields.isStep(link.remoteId) -> updateStep(task, link)
            // A task the tablet made a subtask stays a task in To Do: turning it into a step would delete
            // its notes there (see the report of 25 Nov 2026)
            else -> updateTask(task, link)
        }
    }

    /**
     * A copy cleared on the tablet. A repeating task, or a step of one, is never deleted in To Do (owner
     * decision 89): the series goes on there and only the tablet's row goes. Read first: the id may be
     * the next one by now (ticked on the phone, To Do keeps the id for it). One already gone is done.
     */
    override suspend fun delete(listId: String, remoteId: String) = call {
        if (leftCopies?.isLeft(listId, remoteId) == true) return@call deleteLeftCopy(listId, remoteId)
        val task = taskOfCopy(listId, remoteId) ?: return@call
        if (task.obj("recurrence") != null) return@call
        deleteCopy(listId, remoteId)
    }

    /**
     * An old copy a move left ([LeftCopies]): deleted only while it is as it was when copied, the
     * delete itself sent as read (If-Match; a step has no etag, so its words and tick are compared).
     * Changed since, or not known: it stays, so no edit made on it is lost, and comes in as a task of
     * its own ([TaskSyncServiceException.LeftCopyChanged]): doubled at worst.
     */
    private suspend fun deleteLeftCopy(listId: String, remoteId: String) {
        val left = leftCopies!!
        val step = TodoFields.isStep(remoteId)
        val path = copyPath(listId, remoteId)
        val now = try {
            readOrNull(listId, path)
        } catch (e: TaskSyncServiceException.ListGone) {
            null
        } ?: return left.done(listId, listOf(remoteId))  // gone already
        val was = left.wasOf(listId, remoteId)
        if (was != null && was == (if (step) TodoFields.stepVersion(now) else now.str(ETAG))) {
            try {
                graph.call("DELETE", path, ifMatch = if (step) null else was)
                return left.done(listId, listOf(remoteId))
            } catch (e: GraphException.Http) {
                if (isGone(e)) return left.done(listId, listOf(remoteId))
                if (e.status != PRECONDITION_FAILED) throw e
            }
        }
        left.kept(listId, remoteId)
        throw TaskSyncServiceException.LeftCopyChanged(listId)
    }

    override suspend fun keepsOnDelete(listId: String, remoteId: String): Boolean = call {
        taskOfCopy(listId, remoteId)?.obj("recurrence") != null
    }

    /** The task [remoteId] is (or, for a step, is part of) as it is now; null when it is gone, or its list. */
    private suspend fun taskOfCopy(listId: String, remoteId: String): JsonObject? = try {
        readOrNull(listId, taskPath(listId, TodoFields.taskOf(remoteId)))
    } catch (e: TaskSyncServiceException.ListGone) {
        null  // its list is gone, and the copy with it
    }

    /** What [path] holds, or null when it is gone (its list still there). */
    private suspend fun readOrNull(listId: String, path: String): JsonObject? = orNull(listId) { get(path) }

    private suspend fun createTask(listId: String, task: OutgoingTask): RemoteTask {
        // H15: a create whose reply was lost: the copy it made, if it is there
        if (task.createRetry) unlinkedCopy(listId, task)?.let { return it }
        val made = onList(listId) { graph.call("POST", tasksPath(listId), newTask(task)) }
            ?: throw IllegalStateException("No answer to a new task")
        return remoteTaskOf(listId, made)
    }

    // A failed lookup must defer the retry. Only a successful search can authorize a second POST.
    private suspend fun unlinkedCopy(listId: String, task: OutgoingTask): RemoteTask? =
        onList(listId) { titled(listId, task.title) }
            .firstOrNull { it.str("id") !in task.knownRemoteIds && dueOf(it) == task.dueDay }
            ?.let { remoteTaskOf(listId, it) }

    /** A new step of [taskId]; its task gone meanwhile, the send is tried again later (the pull brings the delete). */
    private suspend fun createStep(listId: String, taskId: String, task: OutgoingTask): RemoteTask {
        if (task.createRetry) unlinkedStep(listId, taskId, task)?.let { return it }
        val made = onList(listId) { graph.call("POST", stepsPath(listId, taskId), newStep(task.title, task.completed)) }
            ?: throw IllegalStateException("No answer to a new step")
        return stepTaskOf(listId, taskId, made)
    }

    private suspend fun unlinkedStep(listId: String, taskId: String, task: OutgoingTask): RemoteTask? =
        onList(listId) { readSteps(listId, taskId) }
            .firstOrNull { step ->
                step.str("displayName") == task.title &&
                    step.str("id")?.let { TodoFields.stepRemoteId(taskId, it) } !in task.knownRemoteIds
            }
            ?.let { stepTaskOf(listId, taskId, it) }

    /** A repeating task read without its etag: never changed without If-Match, so tried again later. */
    private class NoEtag : Exception("A repeating task read without its etag")

    private suspend fun updateTask(task: OutgoingTask, link: TaskSyncLink): RemoteTask {
        val listId = link.listId
        val path = taskPath(listId, link.remoteId)
        val before = onTask(listId) { get(path) }
        val repeats = before.obj("recurrence") != null
        // Ticking a repeating task (owner decision 100): To Do keeps its id for the next one, so the
        // tablet's task stays ticked on its day, kept there only, and the next one comes in as a new task
        if (task.completed && !link.syncedCompleted && repeats) {
            val lastDue = if (link.remoteUndated) null else link.syncedDueDay
            // Due on another day by now (an earlier tick went through, or the phone's): not ticked
            // again, which would tick the next one
            if (dueOf(before) == lastDue && before.str("status") != COMPLETED) {
                // Only as read: a tick on the phone in between would make this one tick the next one
                val etag = before.str(ETAG) ?: throw NoEtag()
                try {
                    onTask(listId) { graph.call("PATCH", path, buildJsonObject { put("status", COMPLETED) }, ifMatch = etag) }
                } catch (e: GraphException.Http) {
                    if (e.status != PRECONDITION_FAILED) throw e
                    val again = onTask(listId) { get(path) }
                    // Still open on that day: changed otherwise; merged first, then ticked again
                    if (dueOf(again) == lastDue && again.str("status") != COMPLETED) {
                        throw TaskSyncServiceException.RemoteChanged(taskState(listId, again))
                    }
                }
            }
            return remoteTaskOf(listId, before).copy(rolledOver = true)
        }
        if (before.str(MODIFIED) != link.remoteVersion) throw TaskSyncServiceException.RemoteChanged(taskState(listId, before))

        val patch = changesOf(task, link)
        if (patch.isEmpty()) return remoteTaskOf(listId, before)
        val etag = before.str(ETAG)
        if (etag == null && repeats) throw NoEtag()  // a change landing on its next one instead
        val after = try {
            onTask(listId) { graph.call("PATCH", path, patch, ifMatch = etag) } ?: onTask(listId) { get(path) }
        } catch (e: GraphException.Http) {
            if (e.status != PRECONDITION_FAILED) throw e
            // Changed in To Do since it was read: nothing was written; merged first, then sent again
            throw TaskSyncServiceException.RemoteChanged(taskState(listId, onTask(listId) { get(path) }))
        }
        return remoteTaskOf(listId, after)
    }

    /** Only what changed on the tablet since the last sync (the copy is as it was then). */
    private fun changesOf(task: OutgoingTask, link: TaskSyncLink): JsonObject = buildJsonObject {
        if (task.title != link.syncedTitle) put("title", task.title)
        if (task.completed != link.syncedCompleted) put("status", statusOf(task.completed))
        val lastDue = if (link.remoteUndated) null else link.syncedDueDay
        val dueChanged = task.dueDay != lastDue
        if (dueChanged) put("dueDateTime", task.dueDay?.let(::dueFor) ?: JsonNull)
        val extras = task.extras ?: return@buildJsonObject
        // A link without priority recorded: both go (nothing to compare with)
        val unknown = link.syncedPriority == null
        if (unknown || TodoFields.keptPriority(extras.priority) != link.syncedPriority) {
            put("importance", TodoFields.importanceOf(extras.priority))
        }
        val minute = extras.reminderMinute?.takeIf { task.dueDay != null }
        if (unknown || minute != link.syncedReminder || (dueChanged && minute != null)) {
            val at = reminderFor(task.dueDay, minute)
            if (at != null) {
                put("isReminderOn", true)
                put("reminderDateTime", at)
            } else if (link.syncedReminder != null) {
                put("isReminderOn", false)  // the usual time: the one BooxDay sent goes
            }
        }
    }

    private suspend fun updateStep(task: OutgoingTask, link: TaskSyncLink): RemoteTask {
        val listId = link.listId
        val taskId = TodoFields.taskOf(link.remoteId)
        val path = stepPath(listId, taskId, TodoFields.stepOf(link.remoteId))
        // The tablet's grouping changed: the step goes under the new parent, or becomes a task
        val wanted = if (task.parentRemoteId != link.syncedParentRemoteId) stepParent(task.parentRemoteId) else taskId
        val before = onTask(listId) { get(path) }
        if (TodoFields.stepVersion(before) != link.remoteVersion) {
            stepState(listId, taskId, before)?.let { throw TaskSyncServiceException.RemoteChanged(it) }
        }
        // A step of a repeating task stays where it is: moving it would delete it there (owner
        // decision 89), so its parent there stays the one it has
        val kept = wanted != taskId && readOrNull(listId, taskPath(listId, taskId))?.obj("recurrence") != null
        if (wanted != taskId && !kept) return regroupStep(listId, link.remoteId, task, wanted, was = TodoFields.stepVersion(before))

        val patch = buildJsonObject {
            if (task.title != link.syncedTitle) put("displayName", task.title)
            if (task.completed != link.syncedCompleted) put("isChecked", task.completed)
        }
        val after = if (patch.isEmpty()) before else try {
            onTask(listId) { graph.call("PATCH", path, patch, ifMatch = before.str(ETAG)) } ?: onTask(listId) { get(path) }
        } catch (e: GraphException.Http) {
            if (e.status != PRECONDITION_FAILED) throw e
            val again = onTask(listId) { get(path) }
            throw stepState(listId, taskId, again)?.let { TaskSyncServiceException.RemoteChanged(it) } ?: e
        }
        return stepTaskOf(listId, taskId, after).copy(parentKept = kept)
    }

    /**
     * A step to another task ([parent]) or to a task of its own (null): made there first, then deleted
     * here. [was]: the step as it was read ([TodoFields.stepVersion]).
     */
    private suspend fun regroupStep(listId: String, remoteId: String, task: OutgoingTask, parent: String?, was: String): RemoteTask {
        val fresh = task.copy(createRetry = false)
        val made = if (parent == null) createTask(listId, fresh.copy(parentRemoteId = null)) else createStep(listId, parent, fresh)
        return made.copy(oldCopyLeft = remoteId.takeUnless { replaced(listId, remoteId, listId, made.remoteId, was) })
    }

    /**
     * Deletes [oldId] in [oldList] now that [newId] in [newList] holds it, never losing the only copy
     * nor an edit made on the old one: [was] is the old one as it was copied (a task's etag, sent as
     * If-Match; a step's [TodoFields.stepVersion]). Refused for certain (a 4xx, 412 for an edit made
     * since; gone counts as deleted): the old one is whole, so the new one goes and the failure is
     * passed on. Any other failure (no answer, a server error, busy) may still delete the old one
     * later, so the new one is never deleted: the old one read gone, the move is done; else false:
     * the new one is the copy from now on and the old one is deleted later through the outbox, only
     * while it is still as it was ([RemoteTask.oldCopyLeft], [LeftCopies]).
     */
    private suspend fun replaced(oldList: String, oldId: String, newList: String, newId: String, was: String?): Boolean {
        val failure = try {
            deleteCopy(oldList, oldId, ifMatch = was.takeUnless { TodoFields.isStep(oldId) })
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        if (failure is GraphException.Http && failure.status in 400..499) {
            try {
                deleteCopy(newList, newId)
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // The next pull brings the second copy in as a new task: doubled, never lost
            }
            throw failure
        }
        val gone = try {
            !exists(oldList, oldId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false  // can't tell
        }
        if (!gone) leftCopies?.left(oldList, oldId, was)
        return gone
    }

    /** Whether the task or step is there; a failure to tell is thrown. */
    private suspend fun exists(listId: String, remoteId: String): Boolean = try {
        get(copyPath(listId, remoteId))
        true
    } catch (e: GraphException.Http) {
        if (!isGone(e)) throw e
        false
    }

    /** One already gone counts as deleted. [ifMatch]: only as it was read (412 otherwise). */
    private suspend fun deleteCopy(listId: String, remoteId: String, ifMatch: String? = null) {
        try {
            graph.call("DELETE", copyPath(listId, remoteId), ifMatch = ifMatch)
        } catch (e: GraphException.Http) {
            if (!isGone(e)) throw e
        }
    }

    private fun copyPath(listId: String, remoteId: String) =
        if (TodoFields.isStep(remoteId)) stepPath(listId, TodoFields.taskOf(remoteId), TodoFields.stepOf(remoteId)) else taskPath(listId, remoteId)

    /**
     * To another list (owner decision 83): a copy there with the words, notes, dates, reminder, star,
     * categories, links and steps, then the old one deleted. Repeating tasks and tasks with attachments
     * are refused. The steps get new ids ([takenAlong]).
     */
    override suspend fun moveToList(fromListId: String, remoteId: String, toListId: String, parentRemoteId: String?): RemoteTaskState = call {
        if (TodoFields.isStep(remoteId)) return@call moveStep(fromListId, remoteId, toListId, stepParent(parentRemoteId))
        val before = onTask(fromListId) { get("${taskPath(fromListId, remoteId)}?\$expand=checklistItems") }
        if (before.bool("hasAttachments") == true || before.obj("recurrence") != null) throw TaskSyncServiceException.Refused()
        val steps = stepItems(before) ?: readSteps(fromListId, remoteId)
        val links = (before["linkedResources"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?: get("${taskPath(fromListId, remoteId)}/linkedResources").items()
        val made = onList(toListId) { graph.call("POST", tasksPath(toListId), copyOf(before, links)) }
            ?: throw IllegalStateException("No answer to a moved task")
        val newId = made.str("id") ?: throw IllegalStateException("A moved task without an id")
        val newSteps = HashMap<String, String>()
        try {
            for (step in steps) {
                val oldStep = step.str("id") ?: continue
                val copy = graph.call("POST", stepsPath(toListId, newId), newStep(step.str("displayName").orEmpty(), step.bool("isChecked") == true))
                    ?: throw IllegalStateException("No answer to a moved step")
                newSteps[TodoFields.stepRemoteId(remoteId, oldStep)] = TodoFields.stepRemoteId(newId, copy.str("id")!!)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The new copy is the one that failed (a step didn't go) and the old one hasn't been touched:
            // the new one goes, the old one stays whole
            try {
                deleteCopy(toListId, newId)
            } catch (ignored: Exception) {
            }
            throw e
        }
        val oldGone = replaced(fromListId, remoteId, toListId, newId, was = before.str(ETAG))
        movedSteps.putAll(newSteps)
        // The new copy as made, with the step ids it got: nothing more to read, so a failed read
        // can't leave the move unrecorded; the next pull brings its state (its steps changed it since)
        taskState(toListId, made).copy(oldCopyLeft = remoteId.takeUnless { oldGone })
    }

    /**
     * One step to another list, under [parent] there or as a task of its own. A step of a repeating
     * task is refused: moving it would delete it from the series (owner decision 89).
     */
    private suspend fun moveStep(fromListId: String, remoteId: String, toListId: String, parent: String?): RemoteTaskState {
        if (taskOfCopy(fromListId, remoteId)?.obj("recurrence") != null) throw TaskSyncServiceException.Refused()
        val step = onTask(fromListId) { get(stepPath(fromListId, TodoFields.taskOf(remoteId), TodoFields.stepOf(remoteId))) }
        val words = step.str("displayName").orEmpty()
        val ticked = step.bool("isChecked") == true
        val moved = if (parent != null) {
            val made = onList(toListId) { graph.call("POST", stepsPath(toListId, parent), newStep(words, ticked)) }
                ?: throw IllegalStateException("No answer to a moved step")
            stepState(toListId, parent, made) ?: throw IllegalStateException("A moved step without an id")
        } else {
            val made = onList(toListId) {
                graph.call("POST", tasksPath(toListId), buildJsonObject { put("title", words); put("status", statusOf(ticked)) })
            } ?: throw IllegalStateException("No answer to a moved step")
            taskState(toListId, made)
        }
        return moved.copy(oldCopyLeft = remoteId.takeUnless { replaced(fromListId, remoteId, toListId, moved.remoteId, was = TodoFields.stepVersion(step)) })
    }

    // ── Graph's shapes ──

    private fun newTask(task: OutgoingTask): JsonObject = buildJsonObject {
        put("title", task.title)
        put("status", statusOf(task.completed))
        put("importance", TodoFields.importanceOf(task.extras?.priority.orEmpty()))
        task.dueDay?.let { put("dueDateTime", dueFor(it)) }
        reminderFor(task.dueDay, task.extras?.reminderMinute)?.let {
            put("isReminderOn", true)
            put("reminderDateTime", it)
        }
    }

    private fun newStep(words: String, ticked: Boolean) = buildJsonObject {
        put("displayName", words)
        put("isChecked", ticked)
    }

    /** What a moved task takes to its new list. */
    private fun copyOf(task: JsonObject, links: List<JsonObject>): JsonObject = buildJsonObject {
        for (key in COPIED) task[key]?.takeUnless { it is JsonNull }?.let { put(key, it) }
        if (task.str("status") == COMPLETED) task["completedDateTime"]?.takeUnless { it is JsonNull }?.let { put("completedDateTime", it) }
        if (links.isNotEmpty()) {
            put("linkedResources", JsonArray(links.map { link -> JsonObject(link.filterKeys { it in LINK_FIELDS }) }))
        }
    }

    private fun dueFor(day: String): JsonObject = TodoFields.dueFor(LocalDate.parse(day))

    /** The reminder minute on [day] in the tablet's zone, as its moment in UTC. */
    private fun reminderFor(day: String?, minute: Int?): JsonObject? {
        if (day == null || minute == null) return null
        return TodoFields.utc(LocalDate.parse(day).atTime(minute / 60, minute % 60).atZone(zone()))
    }

    private fun dueOf(task: JsonObject): String? = TodoFields.dayOf(task.obj("dueDateTime"), zone())

    private fun taskState(listId: String, task: JsonObject): RemoteTaskState {
        val due = dueOf(task)
        val modified = task.str(MODIFIED)
        return RemoteTaskState(
            listId = listId,
            remoteId = task.str("id").orEmpty(),
            title = task.str("title").orEmpty(),
            completed = task.str("status") == COMPLETED,
            dueDay = due,
            parentRemoteId = null,
            deleted = false,
            version = modified,
            modifiedAt = instantOf(modified)?.toEpochMilli(),
            extras = TaskExtras(TodoFields.priorityOf(task.str("importance")), TodoFields.reminderMinuteOf(task, due, zone())),
            rollsOver = task.obj("recurrence") != null
        )
    }

    /** A step as the engine sees it: a subtask of [taskId] with only words and a tick. */
    private fun stepState(listId: String, taskId: String, step: JsonObject): RemoteTaskState? {
        val id = step.str("id") ?: return null
        val ticked = step.bool("isChecked") == true
        return RemoteTaskState(
            listId = listId,
            remoteId = TodoFields.stepRemoteId(taskId, id),
            title = step.str("displayName").orEmpty(),
            completed = ticked,
            dueDay = null,
            parentRemoteId = taskId,
            deleted = false,
            version = TodoFields.stepVersion(step),
            modifiedAt = if (ticked) instantOf(step.str("checkedDateTime"))?.toEpochMilli() else null,
            carriesDue = false
        )
    }

    private fun goneState(listId: String, remoteId: String) = RemoteTaskState(
        listId = listId, remoteId = remoteId, title = "", completed = false, dueDay = null, parentRemoteId = null,
        deleted = true, version = null, carriesDue = !TodoFields.isStep(remoteId)
    )

    private fun remoteTaskOf(listId: String, task: JsonObject) =
        RemoteTask(listId, task.str("id") ?: throw IllegalStateException("A task without an id"), task.str(MODIFIED), task.str("title"))

    private fun stepTaskOf(listId: String, taskId: String, step: JsonObject) = RemoteTask(
        listId,
        TodoFields.stepRemoteId(taskId, step.str("id") ?: throw IllegalStateException("A step without an id")),
        TodoFields.stepVersion(step),
        step.str("displayName")
    )

    private fun remoteListOf(list: JsonObject) = RemoteList(list.str("id")!!, list.str("displayName").orEmpty())

    /** A parent To Do can hold steps under: a task, not a step (a step can't have steps). */
    private fun stepParent(remoteId: String?): String? = remoteId?.takeUnless(TodoFields::isStep)

    /** Steps listed with their task ($expand), or null when they weren't. */
    private fun stepItems(task: JsonObject): List<JsonObject>? = (task["checklistItems"] as? JsonArray)?.mapNotNull { it as? JsonObject }

    private suspend fun readSteps(listId: String, taskId: String): List<JsonObject> {
        val steps = mutableListOf<JsonObject>()
        pages(stepsPath(listId, taskId)) { steps += it.items() }
        return steps
    }

    /** The list's tasks with [title]: by Graph's filter, else read through (a filter it refuses). */
    private suspend fun titled(listId: String, title: String): List<JsonObject> {
        val found = mutableListOf<JsonObject>()
        try {
            pages("${tasksPath(listId)}?\$filter=${query("title eq '${title.replace("'", "''")}'")}") { found += it.items() }
        } catch (e: GraphException.Http) {
            if (e.status != 400) throw e
            found.clear()
            pages("${tasksPath(listId)}?\$top=$PAGE_SIZE") { page -> found += page.items().filter { it.str("title") == title } }
        }
        return found.filter { it.str("title") == title }
    }

    // ── Graph's answers ──

    private suspend fun get(path: String): JsonObject = graph.call("GET", local(path)) ?: JsonObject(emptyMap())

    /** Every page from [first], following nextLink. */
    private suspend fun pages(first: String, each: suspend (JsonObject) -> Unit) {
        var next: String? = first
        while (next != null) {
            val page = get(next)
            each(page)
            next = page.str(NEXT_LINK)
        }
    }

    /** A 404/410 for the list itself. */
    private suspend fun <T> onList(listId: String, block: suspend () -> T): T = try {
        block()
    } catch (e: GraphException.Http) {
        if (isGone(e) && !listExists(listId)) throw TaskSyncServiceException.ListGone(listId, e)
        throw e
    }

    /** A 404/410 for one task or step: it is gone, or its whole list. */
    private suspend fun <T> onTask(listId: String, block: suspend () -> T): T = try {
        block()
    } catch (e: GraphException.Http) {
        if (!isGone(e)) throw e
        if (listExists(listId)) throw TaskSyncServiceException.NotFound(e)
        throw TaskSyncServiceException.ListGone(listId, e)
    }

    /** A copy, or null when it is gone (its list still there). */
    private suspend fun <T> orNull(listId: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: GraphException.Http) {
        if (!isGone(e)) throw e
        if (!listExists(listId)) throw TaskSyncServiceException.ListGone(listId, e)
        null
    }

    private suspend fun listExists(listId: String): Boolean = try {
        get(listPath(listId))
        true
    } catch (e: GraphException.Http) {
        if (!isGone(e)) throw e
        false
    }

    private fun isGone(e: GraphException.Http) = e.status == 404 || e.status == 410

    private fun isStale(e: GraphException.Http) = e.status == 410 || e.code?.lowercase() in STALE_CODES

    /** Graph's failures as the engine knows them. */
    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: GraphException) {
        throw when (e) {
            is GraphException.SignInNeeded -> TaskSyncServiceException.SignInNeeded(e)
            is GraphException.Busy -> TaskSyncServiceException.Busy(e.retryAfterMs, e)
            is GraphException.Offline -> TaskSyncServiceException.Offline(e)
            // No To Do for this account (a work account without it, a mailbox not in Microsoft's cloud)
            is GraphException.Http ->
                if (e.status == 403 || e.code.equals(NO_MAILBOX, ignoreCase = true)) TaskSyncServiceException.NotAvailable(e) else e
        }
    }

    private fun listPath(listId: String) = "$LISTS/${segment(listId)}"
    private fun tasksPath(listId: String) = "${listPath(listId)}/tasks"
    private fun taskPath(listId: String, taskId: String) = "${tasksPath(listId)}/${segment(taskId)}"
    private fun stepsPath(listId: String, taskId: String) = "${taskPath(listId, taskId)}/checklistItems"
    private fun stepPath(listId: String, taskId: String, stepId: String) = "${stepsPath(listId, taskId)}/${segment(stepId)}"

    companion object {
        private const val LISTS = "/me/todo/lists"
        private const val DEFAULT_LIST = "defaultList"
        private const val FLAGGED_EMAILS = "flaggedEmails"
        private const val COMPLETED = "completed"
        private const val MODIFIED = "lastModifiedDateTime"
        /** A change sent with it as If-Match is made only if nobody changed the item since (else 412, measured 25 Nov 2026). */
        private const val ETAG = "@odata.etag"
        private const val PRECONDITION_FAILED = 412
        private const val REMOVED = "@removed"
        private const val NEXT_LINK = "@odata.nextLink"
        private const val DELTA_LINK = "@odata.deltaLink"
        private const val NO_MAILBOX = "MailboxNotEnabledForRESTAPI"
        /** For the plain task list only: delta refuses any $top (400, measured 25 Nov 2026). */
        private const val PAGE_SIZE = 100

        /** Graph's answers for a delta cursor it no longer knows (410 Gone, or these codes). */
        private val STALE_CODES = setOf("syncstatenotfound", "resyncrequired", "syncstateinvalid", "errorsyncstateinvalid", "errorinvalidsyncstatedata")

        /** What a moved task keeps (owner decision 83). */
        private val COPIED = listOf("title", "body", "importance", "status", "isReminderOn", "reminderDateTime", "dueDateTime", "startDateTime", "categories")
        private val LINK_FIELDS = setOf("webUrl", "applicationName", "displayName", "externalId")

        /**
         * The To Do of the Outlook account [accountId] in Calendar Accounts, as [accountEmail] (task_sync_link's
         * accountEmail); [TaskSyncServiceException.SignInNeeded] when its Microsoft sign-in isn't known.
         */
        fun create(context: Context, accountId: String, accountEmail: String): MicrosoftTodoProvider {
            val app = context.applicationContext
            val msalId = OutlookCalendarProvider.msalAccountIdOf(app, accountId) ?: throw TaskSyncServiceException.SignInNeeded()
            val sync = AppDatabase.getDatabase(app).taskSyncDao()
            return MicrosoftTodoProvider(
                MicrosoftGraph.forAccount(OutlookAuthManager(app), msalId, MicrosoftScopes.TASKS),
                linksIn = { listId ->
                    withContext(Dispatchers.IO) { sync.getLinksInList(TaskSyncProvider.MICROSOFT_TODO, accountEmail, "", listId) }
                },
                usedDoneCopies = UsedDoneCopies(TaskSync.prefs(app), accountEmail),
                leftCopies = LeftCopies(TaskSync.prefs(app), accountEmail)
            )
        }

        private fun statusOf(completed: Boolean) = if (completed) COMPLETED else "notStarted"

        /** A path segment: Graph's ids may hold characters a path can't. */
        private fun segment(id: String) = URLEncoder.encode(id, "UTF-8").replace("+", "%20")

        private fun query(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /** A link Graph handed out, as a path MicrosoftGraph puts on its own base (the same address in use). */
        private fun local(link: String) = if (link.startsWith(MicrosoftGraph.BASE_URL)) link.substring(MicrosoftGraph.BASE_URL.length) else link

        private fun instantOf(value: String?): Instant? = value?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }
    }
}

/**
 * How a BooxDay task's fields look in To Do, in one place (owner decisions 79-81, Nov 2026).
 * Pinned by MicrosoftTodoProviderTest.
 */
internal object TodoFields {
    /** Between a step's task id and its own id in its remote id. */
    const val STEP = "/step/"

    fun stepRemoteId(taskId: String, stepId: String) = "$taskId$STEP$stepId"
    fun isStep(remoteId: String) = remoteId.contains(STEP)
    fun taskOf(remoteId: String) = remoteId.substringBefore(STEP)
    fun stepOf(remoteId: String) = remoteId.substringAfter(STEP)

    // ── Priority (owner decision 80): A is To Do's star; B and C stay on the tablet ──

    private const val STARRED = "high"
    private const val NOT_STARRED = "normal"

    /** A copy's priority: A when starred, else none. */
    fun priorityOf(importance: String?): String = if (importance == STARRED) "A" else ""

    /** What goes to To Do: the star for A; B, C and none go unstarred. */
    fun importanceOf(priority: String): String = if (priority == "A") STARRED else NOT_STARRED

    /** The part of a tablet priority To Do keeps: B and C read back as none, so they never change. */
    fun keptPriority(priority: String): String = priorityOf(importanceOf(priority))

    // ── Dates (measured 25 Nov 2026): always sent as UTC worked out on the tablet, since Microsoft's
    // time-zone rules and the tablet's can differ; Graph keeps and returns them in UTC ──

    private val WIRE: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss")

    /** The moment a Graph dateTimeTimeZone stands for. */
    private fun momentOf(value: JsonObject?): ZonedDateTime? {
        val text = value?.str("dateTime") ?: return null
        val written = runCatching { LocalDateTime.parse(text.substring(0, minOf(19, text.length))) }.getOrNull() ?: return null
        return written.atZone(zoneOf(value.str("timeZone")))
    }

    /** A Graph dateTimeTimeZone as a time in [zone]. */
    fun localOf(value: JsonObject?, zone: ZoneId): LocalDateTime? = momentOf(value)?.withZoneSameInstant(zone)?.toLocalDateTime()

    /**
     * A due day, "yyyy-MM-dd": midnight UTC is a day as To Do keeps due days, taken as it is; any
     * other moment (another app, or an older send, wrote a local midnight) is the day in [zone].
     */
    fun dayOf(value: JsonObject?, zone: ZoneId): String? {
        val moment = momentOf(value) ?: return null
        val utc = moment.withZoneSameInstant(ZoneOffset.UTC)
        if (utc.toLocalTime() == LocalTime.MIDNIGHT) return utc.toLocalDate().toString()
        return moment.withZoneSameInstant(zone).toLocalDate().toString()
    }

    /** A due day as To Do keeps it: midnight UTC of the day, whatever the tablet's zone. */
    fun dueFor(day: LocalDate): JsonObject = utc(day.atStartOfDay(ZoneOffset.UTC))

    /** A moment as Graph gets it from BooxDay: always in UTC, never a zone's name. */
    fun utc(at: ZonedDateTime): JsonObject = buildJsonObject {
        put("dateTime", at.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime().format(WIRE))
        put("timeZone", "UTC")
    }

    /**
     * The task's own reminder time (owner decision 81, like CalDAV's 69): a reminder on its due day,
     * as minutes after midnight in [zone]; any other reminder is none (the usual time).
     */
    fun reminderMinuteOf(task: JsonObject, dueDay: String?, zone: ZoneId): Int? {
        if (dueDay == null || task.bool("isReminderOn") != true) return null
        val at = localOf(task.obj("reminderDateTime"), zone) ?: return null
        return if (at.toLocalDate().toString() == dueDay) at.hour * 60 + at.minute else null
    }

    /** A zone Graph names in what it returns: "UTC" (always so far), else an IANA id or a Windows name. */
    fun zoneOf(name: String?): ZoneId {
        if (name.isNullOrBlank() || name.equals("UTC", ignoreCase = true)) return ZoneOffset.UTC
        runCatching { return ZoneId.of(name) }
        val iana = runCatching { android.icu.util.TimeZone.getIDForWindowsID(name, null) }.getOrNull()
        return iana?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
    }

    /** A step has no version of its own: its words and tick stand in for one. */
    fun stepVersion(step: JsonObject): String {
        val text = step.str("displayName").orEmpty() + "\u0000" + (step.bool("isChecked") == true)
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return "step:" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Two copies of one repeating task: same title, same repeat (pattern and start; owner decisions 82, 100). */
    fun sameSeries(a: JsonObject, b: JsonObject): Boolean {
        val ra = a.obj("recurrence") ?: return false
        val rb = b.obj("recurrence") ?: return false
        return a.str("title") == b.str("title") && ra["pattern"] == rb["pattern"] &&
            ra.obj("range")?.str("startDate") == rb.obj("range")?.str("startDate")
    }

    // ── Repeats (owner decision 100): the next date of a To Do repeat, Graph's patternedRecurrence ──

    /**
     * The next date of [recurrence]'s pattern after [after]: the next one in [after]'s own week, month
     * or year, else the first in the one [interval] on (daily: [interval] days on). The patterns To Do
     * has: daily, weekly on its days, absoluteMonthly, relativeMonthly, absoluteYearly, relativeYearly.
     * Null when it can't be worked out (another pattern, a field missing): no evidence of a tick.
     */
    fun nextDue(recurrence: JsonObject, after: LocalDate): LocalDate? {
        val pattern = recurrence.obj("pattern") ?: return null
        val interval = pattern.int("interval")?.takeIf { it >= 1 }?.toLong() ?: return null
        return when (pattern.str("type")) {
            "daily" -> after.plusDays(interval)
            "weekly" -> {
                val days = daysOf(pattern) ?: return null
                val weekStart = after.with(TemporalAdjusters.previousOrSame(dayOfWeek(pattern.str("firstDayOfWeek") ?: "sunday") ?: return null))
                fun inWeek(start: LocalDate) = (0L until 7L).map(start::plusDays).filter { it.dayOfWeek in days }
                inWeek(weekStart).firstOrNull { it > after } ?: inWeek(weekStart.plusWeeks(interval)).first()
            }
            "absoluteMonthly" -> {
                val day = pattern.int("dayOfMonth")?.takeIf { it in 1..31 } ?: return null
                val month = YearMonth.from(after)
                dayIn(month, day).takeIf { it > after } ?: dayIn(month.plusMonths(interval), day)
            }
            "relativeMonthly" -> {
                val days = daysOf(pattern) ?: return null
                val index = pattern.str("index") ?: "first"
                val month = YearMonth.from(after)
                val here = relativeDayIn(month, days, index) ?: return null
                if (here > after) here else relativeDayIn(month.plusMonths(interval), days, index)
            }
            "absoluteYearly" -> {
                val month = pattern.int("month")?.takeIf { it in 1..12 } ?: return null
                val day = pattern.int("dayOfMonth")?.takeIf { it in 1..31 } ?: return null
                dayIn(YearMonth.of(after.year, month), day).takeIf { it > after } ?: dayIn(YearMonth.of(after.year + interval.toInt(), month), day)
            }
            "relativeYearly" -> {
                val month = pattern.int("month")?.takeIf { it in 1..12 } ?: return null
                val days = daysOf(pattern) ?: return null
                val index = pattern.str("index") ?: "first"
                val here = relativeDayIn(YearMonth.of(after.year, month), days, index) ?: return null
                if (here > after) here else relativeDayIn(YearMonth.of(after.year + interval.toInt(), month), days, index)
            }
            else -> null
        }
    }

    /** [day] of [month], or its last day when the month is shorter. */
    private fun dayIn(month: YearMonth, day: Int): LocalDate = month.atDay(minOf(day, month.lengthOfMonth()))

    /**
     * Graph's relative pattern's one date in [month]: with several [days], "the first day that
     * satisfies the pattern" (Graph's patternedRecurrence), so each day's own [index] ("first" to
     * "fourth", "last") one, and the earliest of those ("the second Monday or Wednesday" in Nov 2026
     * is the 9th, the second Monday; never the 11th as well). Null for an index Graph doesn't have.
     */
    private fun relativeDayIn(month: YearMonth, days: Set<DayOfWeek>, index: String): LocalDate? {
        val nth = when (index) {
            "first" -> 0
            "second" -> 1
            "third" -> 2
            "fourth" -> 3
            "last" -> -1
            else -> return null
        }
        return days.mapNotNull { day ->
            val all = (1..month.lengthOfMonth()).map(month::atDay).filter { it.dayOfWeek == day }
            if (nth < 0) all.lastOrNull() else all.getOrNull(nth)
        }.minOrNull()
    }

    private fun daysOf(pattern: JsonObject): Set<DayOfWeek>? =
        (pattern["daysOfWeek"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content?.let(::dayOfWeek) }?.toSet()?.takeIf { it.isNotEmpty() }

    private fun dayOfWeek(name: String): DayOfWeek? = runCatching { DayOfWeek.valueOf(name.uppercase()) }.getOrNull()
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.items(): List<JsonObject> = (this["value"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
