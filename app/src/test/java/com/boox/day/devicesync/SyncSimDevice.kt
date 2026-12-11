package com.boox.day.devicesync

import android.content.Context
import android.graphics.Color
import androidx.room.Room
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskSyncSchema
import com.boox.day.editor.utils.Pen
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The screens the simulation runs: canvas in pixels, Tasks rows as the tablet lays them out. */
internal object SimScreens {
    val go103 = LocalDeviceGeometry(
        canvasWidthPx = 1860, canvasHeightPx = 2480, physicalDpi = 300,
        tasksCanvasHeightPx = 1520f, tasksTopOffsetPx = 120f, tasksControlColumnPx = 365.75f
    )
    val noteAir6C = go103
    val noteMiniC = LocalDeviceGeometry(
        canvasWidthPx = 1536, canvasHeightPx = 2048, physicalDpi = 300,
        tasksCanvasHeightPx = 1250f, tasksTopOffsetPx = 100f, tasksControlColumnPx = 285f
    )
    val go7 = LocalDeviceGeometry(
        canvasWidthPx = 1264, canvasHeightPx = 1680, physicalDpi = 300,
        tasksCanvasHeightPx = 1060f, tasksTopOffsetPx = 90f, tasksControlColumnPx = 290f
    )
    val go6 = LocalDeviceGeometry(
        canvasWidthPx = 1072, canvasHeightPx = 1448, physicalDpi = 300,
        tasksCanvasHeightPx = 920f, tasksTopOffsetPx = 80f, tasksControlColumnPx = 217.5f
    )
    val palma3 = LocalDeviceGeometry(
        canvasWidthPx = 824, canvasHeightPx = 1648, physicalDpi = 300,
        tasksCanvasHeightPx = 1020f, tasksTopOffsetPx = 80f, tasksControlColumnPx = 165f
    )
}

/**
 * One tablet in a sync simulation: its own database, clock, scanner, applier and engine, joined to
 * the others only through [transport].
 *
 * [database] null: an in-memory database of its own. Pass the app's database
 * (`AppDatabase.getDatabase(context)`) to run the real `TaskRepository`, `TasksInkLayout` or
 * `TaskPagination` on this tablet; they only know that one. One tablet per test can be that one.
 */
internal open class SyncSimDevice(
    val context: Context,
    val id: String,
    val name: String,
    geometry: LocalDeviceGeometry,
    val transport: FakeSyncTransport,
    initialWallMs: Long = 1_765_000_000_000L,
    database: AppDatabase? = null,
    /** Days on full screen pages on this tablet (the app's tablet passes `TaskPagination.reflowedDays()`). */
    private val reflowedDays: () -> Set<String> = { emptySet() }
) {
    private val isDayReflowed: (String) -> Boolean = { it in reflowedDays() }

    /** The tablet's screen and Tasks rows now; a test changes it to model a layout change. */
    @Volatile var geometry: LocalDeviceGeometry = geometry
    val wallClock = AtomicLong(initialWallMs)
    @Volatile var stylusActive: Boolean = false
    @Volatile var activeMemoPageId: String? = null
    val forceUpdateCount = AtomicInteger(0)
    /** How often a pull asked for reminders to be set again. */
    val reminderReschedules = AtomicInteger(0)

    val ownsDatabase = database == null
    val db: AppDatabase = (database ?: Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .addCallback(TaskSyncSchema.CALLBACK)
        .addCallback(DeviceSyncSchema.CALLBACK)
        .build())
        .also { DeviceSyncSchema.setCaptureEnabled(it, true) }

    val identityStore: DeviceIdentityStore = DeviceIdentityStore(
        prefs = context.getSharedPreferences("sim_device_${id}_${UUID.randomUUID()}", Context.MODE_PRIVATE),
        hmacSigner = DeviceIdentityStore.HmacSigner { data -> "sig-$id:".toByteArray() + data },
        defaultModelName = { name },
        uuidGenerator = { id }
    ).apply {
        ensureIdentity()
        deviceName = name
        syncEnabled = true
    }

    val hlc = HybridLogicalClock(deviceId = id, wallClock = { wallClock.get() })

    val scanner = DeviceSyncScanner(
        context = context,
        db = db,
        deviceId = id,
        hlc = hlc,
        geometryProvider = { this.geometry },
        isDayReflowed = isDayReflowed,
        clock = { wallClock.get() },
        preSyncBaselinePending = { identityStore.preSyncBaselinePending },
        onPreSyncBaselineDone = { identityStore.preSyncBaselinePending = false }
    )

    /** This tablet's own list of overlapping notes: the tablets in a test share one app context. */
    val overlapStore = com.boox.day.editor.MemoOverlapStore(
        context.getSharedPreferences("memo_overlaps_$id", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
    )

    val applier = DeviceSyncApplier(
        context = context,
        db = db,
        localDeviceId = id,
        hlc = hlc,
        geometryProvider = { this.geometry },
        activeMemoPageIdProvider = { activeMemoPageId },
        serializeWrites = false,
        clock = { wallClock.get() },
        isStylusActive = { stylusActive },
        reflowedDays = reflowedDays,
        overlapStore = overlapStore
    )

    val reloader = LiveCanvasReloader(
        context = context,
        db = db,
        isStylusActive = { stylusActive },
        isDayReflowed = isDayReflowed,
        emitForceUpdate = { forceUpdateCount.incrementAndGet() },
        notifyTaskDayChanged = {},
        onAfterUiRefresh = {},
        rescheduleReminders = { reminderReschedules.incrementAndGet() }
    )

    val engine = DeviceSyncEngine(
        context = context,
        db = db,
        identityStore = identityStore,
        transport = transport,
        hlc = hlc,
        geometryProvider = { this.geometry },
        scanner = scanner,
        applier = applier,
        reloader = reloader,
        appVersionName = "2.9.0-test",
        deviceModelName = name,
        clock = { wallClock.get() },
        overlapStore = overlapStore
    )

    suspend fun sync(allowMassDeletes: Boolean = false): SyncRunResult =
        engine.syncNow(allowMassDeletes = allowMassDeletes)

    private val compaction by lazy {
        CompactionManager(
            context = context,
            db = db,
            identityStore = identityStore,
            hlc = hlc,
            geometryProvider = { this.geometry },
            minOpFilesToCompact = 1,
            minIntervalBetweenCompactionsMs = 0L,
            clock = { wallClock.get() },
            reflowedDays = reflowedDays
        )
    }

    /** This tablet writes a snapshot of everything it holds, for tablets that join later. */
    suspend fun makeSnapshot(): CompactionResult {
        val manifest = transport.readManifest()!!.content
        val descriptors = transport.listDeviceDescriptors().map { SyncBatchCodec.decodeDeviceDescriptor(it.jsonBytes) }
        return compaction.compactIfNeeded(transport, manifest, descriptors, force = true)
    }

    fun createTaskPage(dayDate: String, pageIndex: Int = 0): List<Task> {
        val pageId = UUID.randomUUID().toString()
        db.pageDao().create(Page(id = pageId))
        val tasks = (0 until 10).map { row ->
            Task(dayDate = dayDate, taskPageIndex = pageIndex, rowIndex = row, pageId = pageId)
        }
        db.taskDao().insertAll(tasks)
        return db.taskDao().getTasksForPage(dayDate, pageIndex)
    }

    /**
     * The task's ink as this tablet shows it: the fitted copies of its originals, and ink in its
     * row that has no original yet (written here since the last sync).
     */
    fun taskInk(syncTaskId: String): List<Stroke> {
        val task = db.taskDao().getBySyncTaskId(syncTaskId) ?: return emptyList()
        val origins = db.taskInkOriginDao()
        val own = origins.getForTask(syncTaskId).mapTo(HashSet()) { it.strokeId }
        val rows = geometry.taskRows()
        return db.strokeDao().getAllForPage(task.pageId)
            .filter { it.id in own || (rows.rowOf(it) == task.rowIndex && origins.get(it.id) == null) }
            .sortedBy { it.left }
    }

    /** The task's originals: each stroke's points as stored and sent, byte for byte. */
    fun originalInk(syncTaskId: String): List<List<Byte>> =
        db.taskInkOriginDao().getForTask(syncTaskId).map { it.points.toList() }.sortedBy { it.hashCode() }
}

/** A pen stroke through the given points (x, y), in page pixels. */
internal fun simStroke(
    id: String,
    pageId: String,
    vararg xy: Pair<Float, Float>,
    size: Float = 5f,
    color: Int = Color.BLACK,
    pen: Pen = Pen.BALLPEN
): Stroke {
    val points = xy.mapIndexed { i, (x, y) ->
        StrokePoint(x = x, y = y, pressure = 1200f + 300f * i, tiltX = 12, tiltY = -8)
    }
    return Stroke(
        id = id,
        size = size,
        pen = pen,
        color = color,
        maxPressure = 4096,
        top = xy.minOf { it.second },
        bottom = xy.maxOf { it.second },
        left = xy.minOf { it.first },
        right = xy.maxOf { it.first },
        points = points,
        pageId = pageId,
        createdAt = Date(1_765_000_000_000L),
        updatedAt = Date(1_765_000_000_000L)
    )
}
