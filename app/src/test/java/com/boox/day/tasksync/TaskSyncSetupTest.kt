package com.boox.day.tasksync

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.APP_SETTINGS_KEY
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.APP_DATABASE_FILE_NAME
import com.boox.day.data.db.KvProxy
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.TaskRepository
import com.boox.day.data.db.TaskSyncDao
import com.boox.day.data.db.TaskSyncKept
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.TaskSyncOp
import com.boox.day.data.db.TaskSyncOutboxEntry
import com.boox.day.data.db.TaskSyncProvider
import com.boox.day.data.getDbDir
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** What the Task Sync card does (plan step 2.6; owner decisions 30-32). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskSyncSetupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var repo: TaskRepository
    private lateinit var db: AppDatabase
    private lateinit var sync: TaskSyncDao
    private val service = FakeService()
    private val provider = TaskSyncProvider.GOOGLE_TASKS

    @Before
    fun setUp() {
        deleteDatabaseFiles()
        TaskSync.prefs(context).edit().clear().commit()
        repo = TaskRepository(context)
        repo.invalidateTaskCache()
        db = AppDatabase.getDatabase(context)
        sync = db.taskSyncDao()
    }

    @After
    fun tearDown() {
        TaskSync.turnOff(context)
        TaskSync.prefs(context).edit().clear().commit()
        repo.invalidateTaskCache()
        AppDatabase.closeDatabase()
        deleteDatabaseFiles()
    }

    @Test
    fun turningOnTicksGooglesMainListForNewTasks() = runBlocking {
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)

        val lists = sync.getListsFor(provider, EMAIL, "")
        assertEquals(listOf("main"), lists.map { it.listId })
        assertTrue("new tasks go to it (owner decision 30)", lists.single().isDefaultForNew)
        assertTrue(TaskSync.isOn(context))
        assertEquals(EMAIL, TaskSync.account(context))
    }

    @Test
    fun aDebugBuildStartsWithTheTestListOnly() = runBlocking {
        // Owner decision 42: the owner's own tablet test never fills their real lists
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = "Work")

        val lists = sync.getListsFor(provider, EMAIL, "")
        assertEquals(listOf("work"), lists.map { it.listId })
        assertTrue(lists.single().isDefaultForNew)
    }

    @Test
    fun aDebugBuildWithoutTheTestListTicksNothing() = runBlocking {
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY)  // debug build: "BooxDay test", not in Google here

        assertTrue("never falls back to the main list", sync.getListsFor(provider, EMAIL, "").isEmpty())
        assertTrue(TaskSync.isOn(context))
    }

    @Test
    fun turningOnAgainKeepsTheListsYouChose() = runBlocking {
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)
        TaskSync.tickList(context, provider, EMAIL, "work", "Work", ticked = true)
        TaskSync.newTasksTo(context, provider, EMAIL, "work")
        TaskSync.tickList(context, provider, EMAIL, "main", "My Tasks", ticked = false)
        TaskSync.turnOff(context)

        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)

        assertEquals(listOf("work"), sync.getListsFor(provider, EMAIL, "").map { it.listId })
        assertEquals("work", sync.getDefaultList(provider, EMAIL, "")?.listId)
    }

    @Test
    fun untickingTheNewTasksListPassesItOn() {
        TaskSync.tickList(context, provider, EMAIL, "main", "My Tasks", ticked = true)
        TaskSync.tickList(context, provider, EMAIL, "work", "Work", ticked = true)
        assertEquals("the first ticked list gets new tasks", "main", sync.getDefaultList(provider, EMAIL, "")?.listId)

        TaskSync.tickList(context, provider, EMAIL, "main", "My Tasks", ticked = false)

        assertEquals("work", sync.getDefaultList(provider, EMAIL, "")?.listId)
    }

    @Test
    fun switchingAccountTreatsTheOldAccountsTasksAsNeverSynced() = runBlocking {
        // Owner decision 32
        val id = repo.getOrCreateTasksForPage(TODAY, 0).first[0].id
        repo.setTypedText(id, "Call mom")
        sync.insertLink(TaskSyncLink(taskId = id, provider = provider, accountEmail = "old@gmail.com", listId = "l", remoteId = "r", syncedAt = 1))
        TaskSync.tickList(context, provider, "old@gmail.com", "l", "Old list", ticked = true)
        sync.insertOutboxEntry(
            TaskSyncOutboxEntry(op = TaskSyncOp.DELETE, taskId = "x", provider = provider, accountEmail = "old@gmail.com",
                serverUrl = "", listId = "l", remoteId = "r-x", createdAt = 1)
        )

        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)

        assertNull(sync.getLink(id))
        assertTrue(sync.getListsFor(provider, "old@gmail.com", "").isEmpty())
        assertTrue(sync.getOutbox().none { it.op == TaskSyncOp.DELETE })
        TaskSync.scanner(context).scan(System.currentTimeMillis(), TODAY)
        assertEquals("it goes to the new account as new", listOf(id), sync.getOutbox().map { it.taskId })
    }

    @Test
    fun turningOnKeepsTodaysTickedTasksOnTheTablet() = runBlocking {
        val id = repo.getOrCreateTasksForPage(TODAY, 0).first[1].id
        repo.setTypedText(id, "Pay rent")
        repo.setCompleted(id, true)

        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)

        assertEquals(TaskSyncKept.TICKED_AT_TURN_ON, sync.getLink(id)?.keptReason)
    }

    @Test
    fun theSettingsDotIsReadAfterTheScreenIsDrawn() = runBlocking {
        // Its Task Sync part asks the database. Read while the screen was being drawn, a sync that
        // was writing made the whole screen wait (Note Mini C, 11 Dec 2026: over 5 s).
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)
        TaskSync.recordRun(context, TaskSyncRun.Result.NEEDS_RECONNECT)
        // Boox Notes off: the test runner can't answer Android's file access question
        val settingsBefore = com.boox.day.data.datastore.GlobalAppSettings.current
        com.boox.day.data.datastore.GlobalAppSettings.update(settingsBefore.copy(booxNotesEnabled = false))
        var drawnFirst: com.boox.day.ui.attention.SettingsAttention? = null
        var shown: com.boox.day.ui.attention.SettingsAttention? = null
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            val now = com.boox.day.ui.attention.rememberSettingsAttention(accountsToReconnect = 0)
            if (drawnFirst == null) drawnFirst = now
            shown = now
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("drawn before the read", drawnFirst?.reasonFor(com.boox.day.ui.attention.SettingsPlace.TASK_SYNC))
        val until = System.currentTimeMillis() + 5_000
        while (shown?.reasonFor(com.boox.day.ui.attention.SettingsPlace.TASK_SYNC) == null && System.currentTimeMillis() < until) {
            Thread.sleep(20)
            // the read comes back on the main thread, and the next frame draws it
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        }
        assertEquals("Task Sync needs you to sign in again", shown?.reasonFor(com.boox.day.ui.attention.SettingsPlace.TASK_SYNC))
        activity.finish()
        com.boox.day.data.datastore.GlobalAppSettings.update(settingsBefore)
    }

    @Test
    fun theSettingsDotSaysWhenTaskSyncNeedsYou() = runBlocking {
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)
        assertNull(TaskSync.attentionReason(context))

        TaskSync.recordRun(context, TaskSyncRun.Result.NEEDS_RECONNECT)
        assertEquals("Task Sync needs you to sign in again", TaskSync.attentionReason(context))

        TaskSync.recordRun(context, TaskSyncRun.Result.DONE)
        assertNull(TaskSync.attentionReason(context))
        assertTrue(TaskSync.status(context).lastSyncedAt != null)

        TaskSync.turnOff(context)
        TaskSync.recordRun(context, TaskSyncRun.Result.NEEDS_RECONNECT)
        assertNull("off: nothing needs you", TaskSync.attentionReason(context))
    }

    @Test
    fun privateModeRunsNothing() = runBlocking {
        // Cloud Sync only: the saved settings here are the defaults (Private Mode)
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)

        assertEquals(TaskSyncRun.Result.OFF, TaskSyncRun.run(context))
        assertEquals("not counted as a run", 0L, TaskSync.lastRunAt(context))
    }

    @Test
    fun anAccountRemovedInCalendarAccountsStopsSync() = runBlocking {
        // Plan 2.1: Android may still hold the account, so Google would answer; sync stops instead
        KvProxy(context).setKv(APP_SETTINGS_KEY, AppSettings(version = 1, syncMode = AppSettings.SyncMode.HYBRID), AppSettings.serializer())
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)  // no connected_accounts row for EMAIL

        assertEquals(TaskSyncRun.Result.NEEDS_RECONNECT, TaskSyncRun.run(context))
        assertEquals("Task Sync's Google account isn't connected", TaskSync.attentionReason(context))
        // The Settings menu hears of it at once, and again when a run clears it (owner decision 72)
        val before = TaskSync.statusChanges.value
        TaskSync.recordRun(context, TaskSyncRun.Result.DONE)
        assertTrue(TaskSync.statusChanges.value > before)
    }

    @Test
    fun theChosenServiceReadsBackForGoogleCalDavAndMicrosoft() {
        val prefs = TaskSync.prefs(context)
        // Saved before CalDAV tasks (no service): Google, as before
        prefs.edit().putString("account", EMAIL).commit()
        assertEquals(TaskSyncTarget.google(EMAIL), TaskSync.target(context))
        // A CalDAV user of 1.0.53 to 1.0.66 reads back unchanged
        prefs.edit().putString("service", "caldav").putString("account", "flavio").putString("server_url", "https://dav.example.com/")
            .putString("account_id", "acc-n").putString("service_name", "Nextcloud").commit()
        val nextcloud = TaskSyncTarget(TaskSyncProvider.CALDAV, "flavio", "https://dav.example.com/", "acc-n", "Nextcloud")
        assertEquals(nextcloud, TaskSync.target(context))

        val outlook = TaskSyncTarget(TaskSyncProvider.MICROSOFT_TODO, "me@outlook.com", "", "acc-o", TaskSyncTarget.MICROSOFT_TODO_NAME)
        for (target in listOf(outlook, TaskSyncTarget.google(EMAIL), nextcloud, outlook)) {
            TaskSync.choose(context, target)
            assertEquals(target, TaskSync.target(context))
        }
        assertEquals("microsoft:acc-o", outlook.key)
        assertTrue("priority and reminder count as changes", outlook.carriesExtras)
    }

    @Test
    fun anOutlookAccountRemovedInCalendarAccountsStopsSync() = runBlocking {
        // Owner decision 41 for Microsoft To Do: told apart by the account's id, as the card does
        KvProxy(context).setKv(APP_SETTINGS_KEY, AppSettings(version = 1, syncMode = AppSettings.SyncMode.HYBRID), AppSettings.serializer())
        val outlook = TaskSyncTarget(TaskSyncProvider.MICROSOFT_TODO, "me@outlook.com", "", "acc-o", TaskSyncTarget.MICROSOFT_TODO_NAME)
        val todo = object : TaskSyncService {
            override val provider = TaskSyncProvider.MICROSOFT_TODO
            override suspend fun mainList() = RemoteList("tasks", "Tasks")
            override suspend fun upsert(task: OutgoingTask, link: TaskSyncLink?): RemoteTask = error("not sent here")
            override suspend fun delete(listId: String, remoteId: String) = error("not sent here")
        }
        TaskSync.turnOn(context, outlook, todo, today = TODAY, testList = null)  // no connected_accounts row for acc-o

        assertEquals(TaskSyncRun.Result.NEEDS_RECONNECT, TaskSyncRun.run(context))
        assertEquals("Task Sync's Microsoft To Do account isn't connected", TaskSync.attentionReason(context))
    }

    @Test
    fun theCardsListLineShowsWithTwoListsAndASubtaskGoesWithItsMainTask() = runBlocking {
        // Owner decisions 53 and 56
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)
        val (page, _) = repo.getOrCreateTasksForPage(TODAY, 0)
        repo.setTypedText(page[0].id, "Plan trip")
        repo.setTypedText(page[1].id, "Book hotel")
        repo.setParentTask(page[1].id, page[0].id)
        val trip = db.taskDao().getById(page[0].id)!!
        val hotel = db.taskDao().getById(page[1].id)!!
        assertNull("one synced list: nothing to choose", TaskSync.cardList(context, trip))

        TaskSync.tickList(context, provider, EMAIL, "work", "Work", ticked = true)

        val list = TaskSync.cardList(context, trip)!!
        assertEquals("not in Google yet: where it will go", "main", list.currentId)
        assertNull(list.fixedReason)
        assertEquals("with its main task", TaskSync.cardList(context, hotel)?.fixedReason)
    }

    @Test
    fun theMenusNewTasksItemShowsWithTwoListsAndSetsTheList() = runBlocking {
        // Owner decisions 46 and 52
        TaskSync.turnOn(context, TaskSyncTarget.google(EMAIL), service, today = TODAY, testList = null)
        assertNull(com.boox.day.ui.components.newTasksMenuTool(context))

        TaskSync.tickList(context, provider, EMAIL, "work", "Work", ticked = true)

        assertEquals("New tasks go to: My Tasks", com.boox.day.ui.components.newTasksMenuTool(context)?.label)
    }

    private class FakeService : TaskSyncService {
        override val provider = TaskSyncProvider.GOOGLE_TASKS
        override suspend fun lists() = listOf(RemoteList("main", "My Tasks"), RemoteList("work", "Work"))
        override suspend fun mainList() = RemoteList("main", "My Tasks")
        override suspend fun upsert(task: OutgoingTask, link: TaskSyncLink?): RemoteTask = error("not sent here")
        override suspend fun delete(listId: String, remoteId: String) = error("not sent here")
    }

    private fun deleteDatabaseFiles() {
        val file = File(getDbDir(context), APP_DATABASE_FILE_NAME)
        listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }

    private companion object {
        const val EMAIL = "me@gmail.com"
        const val TODAY = "2026-11-02"
    }
}
