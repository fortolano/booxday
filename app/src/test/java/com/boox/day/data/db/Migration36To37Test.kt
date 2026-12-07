package com.boox.day.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.boox.day.editor.utils.Pen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date

/** v37: `task_ink_origin`, the original of each task stroke (docs/CROSS_DEVICE_CONTENT_PLAN.md, phase 1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Migration36To37Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dbFile: File
    private var room: AppDatabase? = null

    @Before
    fun setUp() {
        dbFile = File(context.filesDir, "migration-36-37.db")
        deleteDbFiles()
    }

    @After
    fun tearDown() {
        room?.close()
        room = null
        deleteDbFiles()
    }

    private fun deleteDbFiles() {
        listOf("", "-wal", "-shm", "-journal").forEach { File(dbFile.path + it).delete() }
    }

    @Test
    fun migrate36To37KeepsEverythingAndAddsTheEmptyOriginTable() {
        val points = listOf(StrokePoint(x = 400f, y = 150f, pressure = 1200f), StrokePoint(x = 640.25f, y = 171.5f, pressure = 2400f))
        createAtVersion(36) { db ->
            db.execSQL(
                "INSERT INTO Page (id, scroll, notebookId, background, backgroundType, parentFolderId, linkedEventId, createdAt, updatedAt) " +
                    "VALUES ('task-page', 0, NULL, 'blank', 'native', NULL, NULL, 1000, 2000)"
            )
            db.execSQL(
                "INSERT INTO task (id, dayDate, taskPageIndex, rowIndex, pageId, isCompleted, priority, typedText, " +
                    "recognizedText, convertedText, parentTaskId, migrationCount, originalDate, lastMigratedAt, " +
                    "estimatedMinutes, dueDate, templateId, dueDay, reminderMinuteOfDay, syncTaskId, createdAt, updatedAt) " +
                    "VALUES ('task-1', '2026-12-08', 0, 1, 'task-page', 0, '', NULL, 'Call Ana', NULL, NULL, 0, " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, NULL, 'sync-task-1', 1000, 2000)"
            )
            db.execSQL(
                "INSERT INTO Stroke (id, size, pen, color, maxPressure, top, bottom, left, right, points, pageId, createdAt, updatedAt) " +
                    "VALUES ('stroke-1', 5.0, 'BALLPEN', -16777216, 4096, 150.0, 171.5, 400.0, 640.25, ?, 'task-page', 1000, 2000)",
                arrayOf(encodeStrokePoints(points))
            )
        }

        val migrated = openMigrated(MIGRATION_36_37)

        // What was there is untouched
        assertEquals("sync-task-1", migrated.taskDao().getById("task-1")?.syncTaskId)
        val stroke = migrated.strokeDao().getById("stroke-1")
        assertEquals(5f, stroke.size, 0f)
        assertEquals(640.25f, stroke.points.last().x, 0.001f)
        assertEquals("ok", migrated.openHelper.writableDatabase.query("PRAGMA integrity_check").use { it.moveToFirst(); it.getString(0) })

        // The new table starts empty; an original can be stored and read back byte for byte
        val origins = migrated.taskInkOriginDao()
        assertEquals(0, origins.count())
        val blob = encodeStrokePoints(listOf(StrokePoint(x = 34.25f, y = 9.69f, pressure = 1200f)))
        origins.upsert(
            TaskInkOrigin(
                strokeId = "stroke-1", syncTaskId = "sync-task-1", points = blob, size = 5f,
                frameWidth = 1494.25f, frameHeight = 138.4f, originDeviceId = "dev-a", hlc = "",
                pen = Pen.BALLPEN.name, color = -16777216, maxPressure = 4096,
                top = 9.69f, bottom = 31.19f, left = 34.25f, right = 274.5f, createdAt = 1000L
            )
        )
        assertArrayEquals(blob, origins.get("stroke-1")!!.points)
        assertNull("no fitted copy is recorded until one is built", origins.get("stroke-1")!!.fittedScale)
        assertEquals(listOf("sync-task-1"), origins.getTasksWithInk())

        // The original goes with its stroke, also while a remote change is being applied
        migrated.strokeDao().deleteAll(listOf("stroke-1"))
        assertNull(origins.get("stroke-1"))
        assertEquals("an original that was never placed in a row leaves nothing behind", 0, origins.countRemoved())

        // One this tablet had placed in a row is kept for the strokes that replace it (eraser pieces, undo)
        migrated.strokeDao().create(stroke.copy(id = "stroke-1b", updatedAt = Date()))
        origins.upsert(TaskInkOrigin("stroke-1b", "sync-task-1", blob, 5f, 1494.25f, 138.4f, "dev-a", "", "BALLPEN", -16777216, 4096, 9.69f, 31.19f, 34.25f, 274.5f, 1000L, fittedScale = 0.5f))
        migrated.strokeDao().deleteAll(listOf("stroke-1b"))
        assertNull(origins.get("stroke-1b"))
        val removed = origins.getRemovedForTask("sync-task-1").single()
        assertArrayEquals(blob, removed.points)
        assertEquals(0.5f, removed.fittedScale!!, 0f)
        assertTrue("when it was removed", removed.removedAt > 0L)
        origins.clearRemoved()

        migrated.strokeDao().create(stroke.copy(id = "stroke-2", updatedAt = Date()))
        origins.upsert(origins.run { TaskInkOrigin("stroke-2", "sync-task-1", blob, 5f, 1494.25f, 138.4f, "dev-a", "", "BALLPEN", -16777216, 4096, 9.69f, 31.19f, 34.25f, 274.5f, 1000L) })
        DeviceSyncSchema.runWithRemoteApplyGuard(migrated) { migrated.strokeDao().deleteAll(listOf("stroke-2")) }
        assertNull(origins.get("stroke-2"))

        // A stroke on a task page with no original is found for the reconcile step
        migrated.strokeDao().create(stroke.copy(id = "stroke-3", updatedAt = Date()))
        assertEquals(listOf("stroke-3"), origins.getTaskStrokeIdsWithoutOrigin())
    }

    @Test
    fun migrate29Through37EndToEndMatchesTheEntities() {
        createAtVersion(29) { db ->
            db.execSQL(
                "INSERT INTO Page (id, scroll, notebookId, background, backgroundType, parentFolderId, linkedEventId, createdAt, updatedAt) " +
                    "VALUES ('legacy-page', 0, NULL, 'blank', 'native', NULL, NULL, 100, 200)"
            )
        }

        // Room checks every table against its entity when it opens the migrated file
        val migrated = openMigrated(
            MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32, MIGRATION_32_33,
            MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37
        )

        assertNotNull(migrated.pageDao().getById("legacy-page"))
        assertEquals(0, migrated.taskInkOriginDao().count())
    }

    private fun createAtVersion(version: Int, seed: (SupportSQLiteDatabase) -> Unit) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbFile.absolutePath)
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    schemaStatements(version).forEach(db::execSQL)
                    if (version >= 30) TaskSyncSchema.createTriggers(db)
                    if (version >= 36) DeviceSyncSchema.createTriggers(db)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            seed(helper.writableDatabase)
        }
    }

    private fun openMigrated(vararg migrations: androidx.room.migration.Migration): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(*migrations)
            .addCallback(TaskSyncSchema.CALLBACK)
            .addCallback(BooxNoteLinkSchema.CALLBACK)
            .addCallback(DeviceSyncSchema.CALLBACK)
            .addCallback(TaskInkSchema.CALLBACK)
            .allowMainThreadQueries()
            .build()
            .also {
                room = it
                it.openHelper.writableDatabase
            }

    private fun schemaStatements(version: Int): List<String> {
        val path = "schemas/com.boox.day.data.db.AppDatabase/$version.json"
        val file = listOf(File(path), File("app/$path")).first { it.exists() }
        val database = Json.parseToJsonElement(file.readText()).jsonObject.getValue("database").jsonObject
        val statements = mutableListOf<String>()
        for (entity in database.getValue("entities").jsonArray) {
            val e = entity as JsonObject
            val table = e.getValue("tableName").jsonPrimitive.content
            statements += e.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)
            e["indices"]?.jsonArray?.forEach { index ->
                statements += index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table)
            }
        }
        database["views"]?.jsonArray?.forEach { view ->
            val v = view.jsonObject
            statements += v.getValue("createSql").jsonPrimitive.content.replace("\${VIEW_NAME}", v.getValue("viewName").jsonPrimitive.content)
        }
        database.getValue("setupQueries").jsonArray.forEach { statements += it.jsonPrimitive.content }
        return statements
    }
}
