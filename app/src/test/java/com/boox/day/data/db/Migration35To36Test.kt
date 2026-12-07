package com.boox.day.data.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class Migration35To36Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var dbFile: File
    private var room: AppDatabase? = null

    @Before
    fun setUp() {
        dbFile = File(context.filesDir, "migration-35-36.db")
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
    fun migrate35To36PreservesDataAddsSyncTablesAndGuardsDeleteTriggers() = runBlocking {
        createAtVersion(35) { db ->
            db.execSQL(
                "INSERT INTO Page (id, scroll, notebookId, background, backgroundType, parentFolderId, linkedEventId, createdAt, updatedAt) " +
                    "VALUES ('page-1', 0, NULL, 'lined', 'native', NULL, 'evt-1', 1000, 2000)"
            )
            db.execSQL(
                "INSERT INTO task (id, dayDate, taskPageIndex, rowIndex, pageId, isCompleted, priority, typedText, " +
                    "recognizedText, convertedText, parentTaskId, migrationCount, originalDate, lastMigratedAt, " +
                    "estimatedMinutes, dueDate, templateId, dueDay, reminderMinuteOfDay, createdAt, updatedAt) " +
                    "VALUES ('task-1', '2026-12-05', 0, 0, 'page-1', 0, 'A', 'Ship sync', NULL, NULL, NULL, 0, " +
                    "NULL, NULL, NULL, NULL, NULL, '2026-12-05', NULL, 1000, 2000)"
            )
        }

        val migrated = openMigrated(MIGRATION_35_36, MIGRATION_36_37)

        val page = migrated.pageDao().getById("page-1")!!
        assertEquals("lined", page.background)
        assertNull(page.authorCanvasWidth)
        assertNull(page.authorCanvasHeight)
        assertNull(page.authorDpi)

        val task = migrated.taskDao().getById("task-1")!!
        assertEquals("Ship sync", task.typedText)
        assertNull(task.syncTaskId)

        // With capture OFF (default), deletes do not write tombstones
        migrated.pageDao().create(Page(id = "page-temp"))
        migrated.pageDao().delete("page-temp")
        assertTrue(migrated.deviceSyncDao().getAllTombstones().isEmpty())

        // With capture ON, local delete records unstamped tombstone
        DeviceSyncSchema.setCaptureEnabled(migrated, true)
        migrated.pageDao().create(Page(id = "page-del-local"))
        migrated.pageDao().delete("page-del-local")
        val localTombstone = migrated.deviceSyncDao().getTombstone(DeviceSyncEntityType.PAGE, "page-del-local")
        assertNotNull(localTombstone)
        assertEquals("", localTombstone!!.deletedHlc)

        // Under remote apply guard, deletes stay silent (zero echo loops)
        migrated.pageDao().create(Page(id = "page-del-remote"))
        DeviceSyncSchema.runWithRemoteApplyGuard(migrated) {
            migrated.pageDao().delete("page-del-remote")
        }
        assertNull(migrated.deviceSyncDao().getTombstone(DeviceSyncEntityType.PAGE, "page-del-remote"))
    }

    @Test
    fun migrate29Through36EndToEndMatchesExportedSchema() = runBlocking {
        createAtVersion(29) { db ->
            db.execSQL(
                "INSERT INTO Page (id, scroll, notebookId, background, backgroundType, parentFolderId, linkedEventId, createdAt, updatedAt) " +
                    "VALUES ('legacy-page', 0, NULL, 'blank', 'native', NULL, NULL, 100, 200)"
            )
        }

        val migrated = openMigrated(
            MIGRATION_29_30, MIGRATION_30_31, MIGRATION_31_32,
            MIGRATION_32_33, MIGRATION_33_34, MIGRATION_34_35, MIGRATION_35_36, MIGRATION_36_37
        )

        val page = migrated.pageDao().getById("legacy-page")
        assertNotNull(page)
        migrated.deviceSyncDao().upsertPeerCursor(
            SyncPeerCursor(peerDeviceId = "peer-1", displayName = "Palma 3", model = "BOOX Palma 3")
        )
        assertEquals("Palma 3", migrated.deviceSyncDao().getPeerCursor("peer-1")?.displayName)
    }

    private fun createAtVersion(version: Int, seed: (SupportSQLiteDatabase) -> Unit) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbFile.absolutePath)
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    schemaStatements(version).forEach(db::execSQL)
                    if (version >= 30) TaskSyncSchema.createTriggers(db)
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
