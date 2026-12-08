package com.boox.day.sync

import android.app.Application
import com.boox.day.data.db.Kv
import com.boox.day.data.datastore.AppSettings
import com.boox.day.APP_SETTINGS_KEY
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.TaskInkOrigin
import com.boox.day.devicesync.CompactionResult
import com.boox.day.devicesync.FakeSyncTransport
import com.boox.day.devicesync.LocalDeviceGeometry
import com.boox.day.devicesync.PostRestoreSyncGate
import com.boox.day.devicesync.SimScreens
import com.boox.day.devicesync.SyncRunResult
import com.boox.day.devicesync.SyncSimDevice
import com.boox.day.devicesync.simStroke
import com.boox.day.devicesync.taskRows
import com.boox.day.tasks.TaskInkStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Task handwriting in backups (docs/CROSS_DEVICE_CONTENT_PLAN.md, decision L): a backup carries each
 * task stroke as it was written, in an added section; the format number stays, older files restore
 * as before and older versions skip the section.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskInkBackupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cloud = FakeSyncTransport()
    private val devices = mutableListOf<SyncSimDevice>()

    private fun device(id: String, name: String, screen: LocalDeviceGeometry, startsLaterMs: Long = 0L, transport: FakeSyncTransport = cloud) =
        SyncSimDevice(context, id, name, screen, transport, initialWallMs = 1_765_000_000_000L + startsLaterMs).also { devices += it }

    @After
    fun tearDown() {
        devices.forEach { it.db.close() }
    }

    /** A handwritten task in [row] of [DAY], written on this tablet. */
    private fun SyncSimDevice.writeTask(row: Int, syncTaskId: String, vararg strokes: List<Pair<Float, Float>>) {
        val rows = db.taskDao().getTasksForPage(DAY, 0).ifEmpty { createTaskPage(DAY, 0) }
        val slot = rows.first { it.rowIndex == row }
        db.taskDao().update(slot.copy(syncTaskId = syncTaskId))
        val frame = geometry.rowFrame(row)
        strokes.forEachIndexed { i, points ->
            db.strokeDao().create(
                simStroke("$syncTaskId-s$i", slot.pageId, *points.map { (x, y) -> frame.drawLeftPx + x to frame.rowTopPx + y }.toTypedArray())
            )
        }
    }

    private suspend fun export(device: SyncSimDevice): JsonObject {
        val result = ExportService(context, taskRows = { device.geometry.taskRows() }) { device.db }.createBackup()
        check(result is ExportService.ExportResult.Success) { "export failed: $result" }
        return Json.parseToJsonElement(BackupArchive.readBackupJsonText(result.backupFile)).jsonObject
    }

    private suspend fun restore(device: SyncSimDevice, backup: JsonObject) {
        val result = ImportService(context, taskRows = { device.geometry.taskRows() }) { device.db }.restoreBackup(backup.toString())
        assertTrue("restore: $result", result is ImportService.ImportResult.Success)
    }

    /** Everything of an original that a backup has to bring back (the task id is new after a restore). */
    private fun TaskInkOrigin.written() = listOf(
        strokeId, points.toList(), size, frameWidth, frameHeight, pen, color, maxPressure, top, bottom, left, right, createdAt
    )

    private fun SyncSimDevice.originals() = db.taskInkOriginDao().getAllOrigins().map { it.written() }
    private fun SyncSimDevice.strokePoints() = db.strokeDao().getAllStrokes().sortedBy { it.id }.map { it.id to it.points }
    private fun SyncSimDevice.inkOf(taskRowId: String): List<Stroke> {
        val task = db.taskDao().getById(taskRowId)!!
        val own = db.taskInkOriginDao().getForTask(task.syncTaskId!!).map { it.strokeId }
        return db.strokeDao().getByIds(own).sortedBy { it.left }
    }

    @Test
    fun backupAndRestoreOnTheSameTablet_bringsEveryOriginalBackByteForByte() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        // Its own handwriting (one stroke drops below the row line) and a task that came from the Palma 3
        go103.writeTask(0, "t-own", listOf(40f to 30f, 320f to 70f, 600f to 110f), listOf(150f to 60f, 160f to 170f))
        palma.writeTask(1, "t-palma", listOf(20f to 20f, 300f to 60f, 600f to 80f))
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        val originals = go103.originals()
        val shown = go103.strokePoints()
        assertEquals("strokes kept as written before the backup", 3, originals.size)

        val backup = export(go103)
        assertEquals("the backup format number stays", 5, backup.getValue("metadata").jsonObject.getValue("version").toString().toInt())
        assertEquals("originals in the backup", 3, backup.getValue("taskInkOrigins").jsonArray.size)
        restore(go103, backup)

        assertEquals("every original is back as it was written", originals, go103.originals())
        // The restore fits the ink to this tablet's rows: on the tablet the backup came from nothing moves
        assertEquals("the handwriting on screen is as it was", shown, go103.strokePoints())
        assertEquals("ink still waiting to be fitted", emptyList<String>(), go103.db.taskInkOriginDao().getTasksWithUnfittedInk())
        assertTrue("each restored handwritten task has its ink again", go103.db.taskDao().getAllTasks().filter { it.syncTaskId != null }.size == 2)
    }

    /** The tasks with words on this tablet: identity, words, priority, page and row. */
    private fun SyncSimDevice.tasksWithWords() = db.taskDao().getAllTasks()
        .filter { !it.typedText.isNullOrBlank() || !it.recognizedText.isNullOrBlank() }
        .map { listOf(it.syncTaskId, it.typedText ?: it.recognizedText, it.priority, it.taskPageIndex, it.rowIndex) }
        .sortedBy { it.toString() }

    /**
     * 7 Dec 2026, on the owner's three tablets: a backup made and restored on a synced tablet came
     * back with every typed task as a new task (a backup did not say which task is which across
     * tablets), so after the next sync each of them was there twice on every tablet.
     */
    @Test
    fun backupRestoredOnASyncedTablet_thenMerged_leavesEachTaskOnce() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        val rows = go103.createTaskPage(DAY, 0)
        go103.db.taskDao().update(rows[0].copy(typedText = "Call the bank", priority = "A"))
        go103.db.taskDao().update(rows[1].copy(typedText = "Book the dentist", priority = "B"))
        go103.writeTask(2, "t-hand", listOf(40f to 30f, 320f to 70f, 600f to 100f))
        go103.db.taskDao().update(go103.db.taskDao().getBySyncTaskId("t-hand")!!.copy(recognizedText = "Short task"))
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        val tasks = go103.tasksWithWords()
        assertEquals("tasks with words on the Go 10.3", 3, tasks.size)
        assertEquals("the Mini C holds the same tasks", tasks, miniC.tasksWithWords())

        val backup = export(miniC)
        assertEquals("the backup format number stays", 5, backup.getValue("metadata").jsonObject.getValue("version").toString().toInt())
        restore(miniC, backup)
        assertEquals("each task is the same task after the restore", tasks, miniC.tasksWithWords())

        // "Merge With Current Synced Data"
        PostRestoreSyncGate.mergeWithCurrentSyncedData(miniC.db, miniC.identityStore)
        miniC.wallClock.addAndGet(60_000L)
        go103.wallClock.addAndGet(60_000L)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)

        assertEquals("tasks on the Mini C after the merge", tasks, miniC.tasksWithWords())
        assertEquals("tasks on the Go 10.3 after the merge", tasks, go103.tasksWithWords())
        assertEquals("task pages on the Go 10.3 for the day", 10, go103.db.taskDao().getTasksForDay(DAY).size)
    }

    /**
     * The same with a backup from before tasks carried their identity (every backup made up to
     * 1.0.67, and every tablet that was filled from a backup before sync was turned on): the task
     * that arrives from the cloud is the restored one when the day, the time it was made and the
     * words are the same, so it takes that identity instead of standing beside it.
     */
    @Test
    fun backupFromBeforeTaskIdentities_restoredAndMerged_leavesEachTaskOnce() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        val miniC = device("dev-minic", "Note Mini C", SimScreens.noteMiniC, startsLaterMs = 1_000L)
        val rows = go103.createTaskPage(DAY, 0)
        go103.db.taskDao().update(rows[0].copy(typedText = "Call the bank", priority = "A"))
        go103.db.taskDao().update(rows[1].copy(typedText = "Book the dentist", priority = "B"))
        go103.writeTask(2, "t-hand", listOf(40f to 30f, 320f to 70f, 600f to 100f))
        go103.db.taskDao().update(go103.db.taskDao().getBySyncTaskId("t-hand")!!.copy(recognizedText = "Short task"))
        // Two tasks with the same words in rows made in the same moment (the rows of a page are)
        val sameMoment = java.util.Date(1_765_000_000_000L)
        go103.db.taskDao().update(rows[6].copy(typedText = "Call back", priority = "A", createdAt = sameMoment))
        go103.db.taskDao().update(rows[4].copy(typedText = "Call back", priority = "C", createdAt = sameMoment))
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        val tasks = go103.tasksWithWords()
        assertEquals("tasks with words", 5, tasks.size)
        assertEquals("the Mini C holds the same tasks", tasks, miniC.tasksWithWords())
        // A stroke added to the handwritten task on the Mini C that it has not sent yet
        val handRow = miniC.db.taskDao().getBySyncTaskId("t-hand")!!
        val frame = miniC.geometry.rowFrame(handRow.rowIndex)
        miniC.db.strokeDao().create(
            simStroke("t-hand-added", handRow.pageId, frame.drawLeftPx + 300f to frame.rowTopPx + 20f, frame.drawLeftPx + 420f to frame.rowTopPx + 60f)
        )

        val backup = export(miniC)
        val old = JsonObject(
            backup.filterKeys { it != "taskInkOrigins" } + mapOf(
                "tasks" to JsonArray(backup.getValue("tasks").jsonArray.map { task -> JsonObject(task.jsonObject.filterKeys { it != "syncTaskId" }) })
            )
        )
        restore(miniC, old)
        assertEquals("tasks with an identity right after the restore", 0, miniC.db.taskDao().getAllTasks().count { it.syncTaskId != null })

        PostRestoreSyncGate.mergeWithCurrentSyncedData(miniC.db, miniC.identityStore)
        miniC.wallClock.addAndGet(60_000L)
        go103.wallClock.addAndGet(60_000L)
        assertTrue(miniC.sync() is SyncRunResult.Success)
        assertTrue(go103.sync() is SyncRunResult.Success)
        assertTrue(miniC.sync() is SyncRunResult.Success)

        assertEquals("tasks on the Mini C after the merge", tasks, miniC.tasksWithWords())
        assertEquals("tasks on the Go 10.3 after the merge", tasks, go103.tasksWithWords())
        assertEquals("handwriting of the task on the Mini C", 2, miniC.db.taskInkOriginDao().getForTask("t-hand").size)
        assertEquals("handwriting of the task on the Go 10.3", 2, go103.db.taskInkOriginDao().getForTask("t-hand").size)
        assertEquals("task strokes on the Go 10.3", 2, go103.db.strokeDao().getAllStrokes().size)
        // Nothing was sent, or is kept, under the identity the restored task gave up
        assertEquals("handwriting kept on the Go 10.3", listOf("t-hand", "t-hand"), go103.db.taskInkOriginDao().getAllOrigins().map { it.syncTaskId })
        assertEquals("handwriting kept on the Mini C", listOf("t-hand", "t-hand"), miniC.db.taskInkOriginDao().getAllOrigins().map { it.syncTaskId })
        assertEquals("handwriting still to be sent from the Mini C", 0, miniC.db.taskInkOriginDao().getUnsent().size)
    }

    /** A file in which two rows claim one identity (damaged or made by hand): the second is a task of its own. */
    @Test
    fun twoRowsInAFileWithOneIdentity_comeInAsTwoTasks() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103, transport = FakeSyncTransport())
        val rows = go103.createTaskPage(DAY, 0)
        go103.db.taskDao().update(rows[0].copy(typedText = "Call the bank", syncTaskId = "t-one"))
        go103.db.taskDao().update(rows[1].copy(typedText = "Book the dentist", syncTaskId = "t-two"))
        val backup = export(go103)
        val damaged = JsonObject(
            backup + mapOf(
                "tasks" to JsonArray(backup.getValue("tasks").jsonArray.map { task ->
                    if (task.jsonObject["syncTaskId"] == JsonPrimitive("t-two")) JsonObject(task.jsonObject + mapOf("syncTaskId" to JsonPrimitive("t-one"))) else task
                })
            )
        )

        restore(go103, damaged)

        val restored = go103.db.taskDao().getAllTasks().filter { !it.typedText.isNullOrBlank() }.sortedBy { it.rowIndex }
        assertEquals("both tasks are restored", listOf("Call the bank", "Book the dentist"), restored.map { it.typedText })
        assertEquals("one task per identity", listOf("t-one", null), restored.map { it.syncTaskId })
    }

    @Test
    fun go103BackupRestoredOnAPalma3_fitsTheTasksToItsRows_andSendsTheOriginals() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103, transport = FakeSyncTransport())
        go103.writeTask(0, "t-short", listOf(40f to 50f, 170f to 90f, 300f to 60f))
        go103.writeTask(1, "t-long", listOf(40f to 40f, 700f to 70f, 1400f to 100f))
        // This Go 10.3 has never synced: its ink has no stored originals, the backup works them out
        assertEquals(0, go103.db.taskInkOriginDao().count())
        // Its settings say which rows its ink is laid out for; they travel in the backup
        go103.db.kvDao().set(
            Kv(APP_SETTINGS_KEY, Json.encodeToString(AppSettings.serializer(), AppSettings(version = 1).copy(tasksInkCanvasHeight = 1520f, tasksInkTopOffset = 120f)))
        )
        val shortRow = go103.db.taskDao().getBySyncTaskId("t-short")!!.id
        val longRow = go103.db.taskDao().getBySyncTaskId("t-long")!!.id
        val backup = export(go103)
        assertEquals("a backup changes nothing on the tablet", 0, go103.db.taskInkOriginDao().count())
        assertEquals("originals in the backup", 2, backup.getValue("taskInkOrigins").jsonArray.size)
        // What the ink is when the Go 10.3 itself keeps it: the backup must carry exactly that
        TaskInkStore.adoptNewInk(go103.db, go103.geometry.taskRows(), go103.id)
        val originals = go103.originals()

        // A Palma 3 that syncs with a Go 7 restores the Go 10.3's backup
        val palma = device("dev-palma", "Palma 3", SimScreens.palma3, startsLaterMs = 1_000L)
        val go7 = device("dev-go7", "Go 7", SimScreens.go7, startsLaterMs = 2_000L)
        assertTrue(palma.sync() is SyncRunResult.Success)
        assertTrue(go7.sync() is SyncRunResult.Success)
        restore(palma, backup)
        assertEquals("the originals arrive on the Palma 3 as they were written", originals, palma.originals())

        // Its rows are known, so the restore fitted the handwriting to them
        val short = palma.inkOf(shortRow).single()
        val long = palma.inkOf(longRow).single()
        val row0 = SimScreens.palma3.rowFrame(0)
        val row1 = SimScreens.palma3.rowFrame(1)
        assertEquals("the short task is at its real size", 5f, short.size, 0.001f)
        assertEquals(260f, short.right - short.left, 0.5f)
        assertTrue("inside the Palma 3's first row", short.left >= row0.drawLeftPx && short.top >= row0.rowTopPx && short.bottom <= row0.rowTopPx + row0.rowHeightPx)
        assertEquals("the long task ends with air before the end of the Palma 3's row", row1.drawLeftPx + row1.drawWidthPx * com.boox.day.tasks.TaskInkFit.AIR, long.right, 0.5f)
        assertTrue("inside the Palma 3's second row", long.top >= row1.rowTopPx && long.bottom <= row1.rowTopPx + row1.rowHeightPx)
        // The restored settings must not say the Go 10.3's rows on a Palma 3: sync reads them with the app closed
        val restored = Json.parseToJsonElement(palma.db.kvDao().get(APP_SETTINGS_KEY)!!.value).jsonObject
        assertEquals(
            "the rows the restored ink is laid out for", SimScreens.palma3.tasksCanvasHeightPx,
            restored.getValue("tasksInkCanvasHeight").toString().toFloat(), 0.01f
        )
        assertEquals(SimScreens.palma3.tasksTopOffsetPx, restored.getValue("tasksInkTopOffset").toString().toFloat(), 0.01f)

        // "Update other devices from this backup": the Go 7 gets the Go 10.3's ink as written, not the Palma's copy
        palma.wallClock.addAndGet(5_000L)
        val promoted = PostRestoreSyncGate.updateOtherDevicesFromThisBackup(
            context = context, db = palma.db, identityStore = palma.identityStore, transport = cloud, hlc = palma.hlc,
            geometryProvider = { palma.geometry }, clock = { palma.wallClock.get() }
        )
        assertTrue("the Palma 3's snapshot: $promoted", promoted is CompactionResult.Compacted)
        go7.wallClock.addAndGet(10_000L)
        assertTrue(go7.sync() is SyncRunResult.Success)
        assertEquals("the Go 7 holds the handwriting as the Go 10.3 wrote it", originals.toSet(), go7.originals().toSet())
        val longOnGo7 = go7.db.strokeDao().getAllStrokes().maxByOrNull { it.right - it.left }
        assertNotNull(longOnGo7)
        assertTrue("on the Go 7 the long task is wider than the Palma 3 could show it", longOnGo7!!.right - longOnGo7.left > 800f)
    }

    @Test
    fun backupMadeBeforeOriginals_restoresAsItDidBefore() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        go103.writeTask(0, "t-own", listOf(40f to 30f, 320f to 70f, 600f to 110f))
        val shown = go103.strokePoints()
        val older = JsonObject(export(go103).filterKeys { it != "taskInkOrigins" })

        restore(go103, older)

        assertEquals("the handwriting on screen is as it was", shown, go103.strokePoints())
        assertEquals("no originals come from a file that has none", 0, go103.db.taskInkOriginDao().count())
        // The next look at the ink gives it an original from where it is, as for ink written before this change
        assertEquals(1, TaskInkStore.adoptNewInk(go103.db, go103.geometry.taskRows(), go103.id))
        assertEquals("nothing moves on the tablet that wrote it", 0, TaskInkStore.refitAll(go103.db, go103.geometry.taskRows()).size)
    }

    /**
     * Older app versions read a backup with the same reader: a section whose name they do not know
     * is skipped and everything else is restored (ImportService: `key !in SECTION_TABLES ->
     * reader.skipValue()`, the same in the 1.0.67 release). This is that rule, shown with a section
     * this version does not know.
     */
    @Test
    fun sectionTheReaderDoesNotKnow_isSkipped_andNothingElseIsLost() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        go103.writeTask(0, "t-own", listOf(40f to 30f, 320f to 70f, 600f to 110f))
        TaskInkStore.adoptNewInk(go103.db, go103.geometry.taskRows(), go103.id)
        val originals = go103.originals()
        val shown = go103.strokePoints()
        val fromTheFuture = JsonObject(
            export(go103) + ("sectionFromALaterVersion" to JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("x"), "blob" to JsonPrimitive("AAAA"))))))
        )

        restore(go103, fromTheFuture)

        assertEquals(shown, go103.strokePoints())
        assertEquals(originals, go103.originals())
    }

    /** A damaged file whose task ink names a memo stroke: that original is left out, the memo stroke stays a memo stroke. */
    @Test
    fun originalInAFileThatNamesAMemoStroke_isNotRestored() = runBlocking {
        val go103 = device("dev-go103", "Go 10.3", SimScreens.go103)
        go103.writeTask(0, "t-own", listOf(40f to 30f, 320f to 70f, 600f to 110f))
        go103.db.pageDao().create(Page(id = "memo-page"))
        go103.db.strokeDao().create(simStroke("memo-stroke", "memo-page", 100f to 900f, 300f to 950f))
        val backup = export(go103)
        val damaged = JsonObject(
            backup + ("taskInkOrigins" to JsonArray(
                backup.getValue("taskInkOrigins").jsonArray.map { JsonObject(it.jsonObject + ("strokeId" to JsonPrimitive("memo-stroke"))) }
            ))
        )

        restore(go103, damaged)

        assertEquals("originals restored for the memo stroke", null, go103.db.taskInkOriginDao().get("memo-stroke"))
        assertEquals("memo-page", go103.db.strokeDao().getById("memo-stroke").pageId)
    }

    private companion object {
        const val DAY = "2026-12-08"
    }
}
