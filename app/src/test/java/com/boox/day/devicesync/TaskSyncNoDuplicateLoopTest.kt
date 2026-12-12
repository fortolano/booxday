package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Page
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskSyncLink
import com.boox.day.data.db.TaskSyncProvider
import com.boox.day.data.db.TaskSyncSchema
import com.boox.day.data.db.UnifiedOcrPage
import com.boox.day.data.db.UnifiedOcrText
import com.boox.day.ocr.model.UnifiedOcrStatus
import com.boox.day.tasksync.TaskSyncRules
import com.boox.day.tasksync.TaskSyncScanner
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Verifies AC-6 (External TaskSync Interop — Zero Duplicate Loops) & Phase 5 Optional OCR Reuse:
 * - Syncing a task linked to Google Tasks / Microsoft To Do / CalDAV transfers `task_sync_link`
 *   atomically with matching `contentHash` so Device B's `TaskSyncScanner` queues ZERO duplicate creates.
 * - Deleting that task on Device A and syncing to Device B suppresses `task_sync_row_deleted` so
 *   Device B queues ZERO duplicate external DELETEs into `task_sync_outbox`.
 * - Optional OCR reuse syncs `MEMO` and `TASK` OCR (auto-indexing FTS4) while strictly excluding `BOOX_NOTE`!
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskSyncNoDuplicateLoopTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<AppDatabase>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openDbs.forEach { it.close() }
        openDbs.clear()
    }

    private fun newDb(): AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .addCallback(TaskSyncSchema.CALLBACK)
        .addCallback(DeviceSyncSchema.CALLBACK)
        .build()
        .also {
            openDbs += it
            DeviceSyncSchema.setCaptureEnabled(it, true)
        }

    private fun makeEngine(id: String, db: AppDatabase, cloud: FakeSyncTransport): DeviceSyncEngine {
        val store = DeviceIdentityStore(
            context.getSharedPreferences("ts_interop_${id}_${UUID.randomUUID()}", Context.MODE_PRIVATE),
            DeviceIdentityStore.HmacSigner { "$id:".toByteArray() + it },
            uuidGenerator = { id }
        ).apply { ensureIdentity(); deviceName = id; syncEnabled = true }
        val hlc = HybridLogicalClock(id)
        return DeviceSyncEngine(
            context = context,
            db = db,
            identityStore = store,
            transport = cloud,
            hlc = hlc,
            scanner = DeviceSyncScanner(context, db, id, hlc, isDayReflowed = { false }),
            applier = DeviceSyncApplier(context, db, id, hlc, serializeWrites = false),
            reloader = LiveCanvasReloader(context, db, emitForceUpdate = {}, notifyTaskDayChanged = {}, onAfterUiRefresh = {})
        )
    }

    @Test
    fun ac6_externalTaskSyncLink_transfersAtomicallyWithZeroDuplicateCreatesOrDeletes() = runBlocking {
        val cloud = FakeSyncTransport()
        val dbA = newDb()
        val dbB = newDb()
        val engineA = makeEngine("dev-a", dbA, cloud)
        val engineB = makeEngine("dev-b", dbB, cloud)

        // Device A has a task synced with Google Tasks (with exact TaskSyncRules.contentHash)
        val taskPageId = UUID.randomUUID().toString()
        dbA.pageDao().create(Page(id = taskPageId))
        val rowsA = (0 until 10).map { r -> Task(dayDate = "2026-12-10", taskPageIndex = 0, rowIndex = r, pageId = taskPageId) }
        dbA.taskDao().insertAll(rowsA)
        val taskA = dbA.taskDao().getTasksForPage("2026-12-10", 0)[0].copy(
            typedText = "Send Q4 report",
            dueDay = "2026-12-10",
            syncTaskId = "sync-task-gtasks-1"
        )
        dbA.taskDao().update(taskA)
        val exactHash = TaskSyncRules.contentHash(taskA, parentRemoteId = null, extras = false)
        dbA.taskSyncDao().insertLink(
            TaskSyncLink(
                taskId = taskA.id,
                provider = TaskSyncProvider.GOOGLE_TASKS,
                accountEmail = "user@gmail.com",
                serverUrl = "",
                listId = "@default",
                remoteId = "gtask-remote-42",
                remoteVersion = "etag-1",
                syncedTitle = "Send Q4 report",
                syncedCompleted = false,
                syncedDueDay = "2026-12-10",
                contentHash = exactHash,
                syncedAt = 1_765_000_000_000L
            )
        )

        // Sync A -> B
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertTrue(engineB.syncNow() is SyncRunResult.Success)

        val taskOnB = dbB.taskDao().getBySyncTaskId("sync-task-gtasks-1")
        assertNotNull(taskOnB)
        val linkOnB = dbB.taskSyncDao().getLink(taskOnB!!.id)
        assertNotNull("task_sync_link must travel atomically with task", linkOnB)
        assertEquals("gtask-remote-42", linkOnB!!.remoteId)

        // Run Device B's external TaskSyncScanner -> MUST queue ZERO duplicate upserts!
        val scannerB = TaskSyncScanner(dbB, extras = { false }, inkReader = { { false } })
        val scanResult = scannerB.scan(now = 1_765_000_100_000L, today = "2026-12-10", wordsSettled = true)
        assertEquals("Device B must queue 0 duplicate creates to Google Tasks", 0, scanResult.queued)
        assertEquals(0, dbB.taskSyncDao().getOutbox().size)

        // Switching the destination on one tablet must not let the other retarget it.
        val local = linkOnB.copy(accountEmail = "other@example.test", remoteId = "other-remote")
        dbB.taskDao().dropSyncLink(taskOnB.id)
        dbB.taskSyncDao().insertLink(local)
        assertTrue(engineB.syncNow() is SyncRunResult.Success)
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertEquals("gtask-remote-42", dbA.taskSyncDao().getLink(taskA.id)?.remoteId)
        dbA.taskDao().setPriority(taskA.id, "A")
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertTrue(engineB.syncNow() is SyncRunResult.Success)
        assertEquals("A", dbB.taskDao().getById(taskOnB.id)?.priority)
        assertEquals(local, dbB.taskSyncDao().getLink(taskOnB.id))

        // Now Device A clears the task (local clear emits TASK_DELETE to Multi-Device Sync)
        dbA.taskDao().clearTaskMetadata(taskA.id)
        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertTrue(engineB.syncNow() is SyncRunResult.Success)

        // Device B cleared the slot WITHOUT firing task_sync_row_deleted (0 duplicate external DELETEs!)
        assertNull(dbB.taskDao().getBySyncTaskId("sync-task-gtasks-1"))
        assertNull(dbB.taskSyncDao().getLink(taskOnB.id))
        assertEquals(
            "Remote task delete MUST NOT trigger duplicate external TaskSync DELETE outbox rows!",
            0,
            dbB.taskSyncDao().getOutbox().size
        )
    }

    @Test
    fun ocrReuse_syncsMemoAndTaskOcrOnly_strictlyExcludingBooxNote() = runBlocking {
        val cloud = FakeSyncTransport()
        val dbA = newDb()
        val dbB = newDb()
        val engineA = makeEngine("dev-a", dbA, cloud)
        val engineB = makeEngine("dev-b", dbB, cloud)

        val now = 1_765_000_000_000L
        // Seed 1 MEMO OCR (must sync) and 1 BOOX_NOTE OCR (must NEVER sync!)
        dbA.unifiedOcrDao().upsertOcrPage(
            UnifiedOcrPage(
                id = "MEMO_2026-12-05_p1", sourceType = "MEMO", sourceId = "2026-12-05", pageId = "p1",
                sourceCreatedAt = now, sourceModifiedAt = now, ocrAt = now, status = UnifiedOcrStatus.SUCCESS.name
            )
        )
        dbA.unifiedOcrDao().upsertOcrText(
            UnifiedOcrText(
                id = "MEMO_2026-12-05_p1", sourceType = "MEMO", sourceId = "2026-12-05", pageId = "p1",
                text = "Architecture blueprint review", textNormalized = "architecture blueprint review",
                cleanText = "Architecture blueprint review", wordCount = 3, confidence = 0.96f, updatedAt = now
            )
        )
        dbA.unifiedOcrDao().upsertOcrPage(
            UnifiedOcrPage(
                id = "BOOX_NOTE_bn1_p1", sourceType = "BOOX_NOTE", sourceId = "bn1", pageId = "p1",
                sourceCreatedAt = now, sourceModifiedAt = now, ocrAt = now, status = UnifiedOcrStatus.SUCCESS.name
            )
        )
        dbA.unifiedOcrDao().upsertOcrText(
            UnifiedOcrText(
                id = "BOOX_NOTE_bn1_p1", sourceType = "BOOX_NOTE", sourceId = "bn1", pageId = "p1",
                text = "Private device-local Boox Note", textNormalized = "private device-local boox note",
                cleanText = "Private device-local Boox Note", wordCount = 4, confidence = 0.95f, updatedAt = now
            )
        )

        assertTrue(engineA.syncNow() is SyncRunResult.Success)
        assertTrue(engineB.syncNow() is SyncRunResult.Success)

        assertNotNull("MEMO OCR must sync to avoid duplicate API charges", dbB.unifiedOcrDao().getOcrText("MEMO_2026-12-05_p1"))
        assertNull("BOOX_NOTE OCR must NEVER sync across devices", dbB.unifiedOcrDao().getOcrPage("BOOX_NOTE_bn1_p1"))
    }
}
