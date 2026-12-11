package com.boox.day.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * One stroke of a task's handwriting as it was written (docs/CROSS_DEVICE_CONTENT_PLAN.md, 3.3).
 *
 * The `Stroke` row with the same id is this tablet's fitted copy: the ink placed in the task's row
 * here. This row is the original, in "task ink space": [points] and the bounds are measured from
 * the start of the row's writing area and the top of the row box the ink was written in
 * ([frameWidth] x [frameHeight]). Multi-Device Sync and backups carry only this row; a tablet never
 * sends its fitted copy.
 *
 * Only `tasks/TaskInkStore` writes this table. A row goes when its `Stroke` row is deleted
 * ([TaskInkSchema]); a row with no `Stroke` row yet has [fittedScale] null (ink that arrived before
 * this tablet's Tasks rows were ever laid out).
 */
@Entity(tableName = "task_ink_origin", indices = [Index("syncTaskId")])
data class TaskInkOrigin(
    @PrimaryKey val strokeId: String,
    /** The task the ink belongs to (`Task.syncTaskId`): it follows the task from row to row. */
    val syncTaskId: String,
    /** The points exactly as stored and sent (SB1, [encodeStrokePoints]); never decoded and encoded again. */
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val points: ByteArray,
    val size: Float,
    val frameWidth: Float,
    val frameHeight: Float,
    /** The tablet that wrote the stroke. */
    val originDeviceId: String,
    /** The sync time of the stroke's last add; empty while it has not been sent. */
    val hlc: String,
    val pen: String,
    val color: Int,
    val maxPressure: Int,
    val top: Float,
    val bottom: Float,
    val left: Float,
    val right: Float,
    val createdAt: Long,
    /**
     * This tablet only, never sent or backed up: the scale the fitted copy was last built with.
     * Null = no fitted copy has been built here yet.
     */
    val fittedScale: Float? = null
) {
    // points is compared by content: two rows with the same bytes are the same ink
    override fun equals(other: Any?): Boolean =
        other is TaskInkOrigin && strokeId == other.strokeId && syncTaskId == other.syncTaskId &&
            points.contentEquals(other.points) && size == other.size &&
            frameWidth == other.frameWidth && frameHeight == other.frameHeight &&
            originDeviceId == other.originDeviceId && hlc == other.hlc && pen == other.pen &&
            color == other.color && maxPressure == other.maxPressure && top == other.top &&
            bottom == other.bottom && left == other.left && right == other.right &&
            createdAt == other.createdAt && fittedScale == other.fittedScale

    override fun hashCode(): Int = 31 * strokeId.hashCode() + points.contentHashCode()
}

/**
 * The original of a task stroke whose `Stroke` row was deleted since `TaskInkStore` last looked
 * ([TaskInkSchema] moves it here). The eraser, the lasso and undo delete strokes and put others in
 * their place; when every stroke of a task goes at once, this is what still says which box the
 * task's ink was written in and at what scale this tablet showed it, so the strokes that replace
 * them get their originals at the right size. A stroke that comes back unchanged under its own id
 * (undo) gets its original back byte for byte.
 *
 * Kept for a while, not just until the next look: undo can put a stroke back after sync has
 * already looked. It goes by age, with its task when the task is deleted on another tablet, and
 * with a restore.
 */
@Entity(tableName = "task_ink_removed", indices = [Index("syncTaskId")])
class TaskInkRemoved(
    @PrimaryKey val strokeId: String,
    val syncTaskId: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val points: ByteArray,
    val size: Float,
    val frameWidth: Float,
    val frameHeight: Float,
    val originDeviceId: String,
    val pen: String,
    val color: Int,
    val maxPressure: Int,
    val top: Float,
    val bottom: Float,
    val left: Float,
    val right: Float,
    val createdAt: Long,
    val fittedScale: Float?,
    val removedAt: Long
) {
    /** The original as it was, not sent yet (its stroke is new to sync again). */
    fun toOrigin(syncTaskId: String = this.syncTaskId): TaskInkOrigin = TaskInkOrigin(
        strokeId = strokeId, syncTaskId = syncTaskId, points = points, size = size,
        frameWidth = frameWidth, frameHeight = frameHeight, originDeviceId = originDeviceId, hlc = "",
        pen = pen, color = color, maxPressure = maxPressure, top = top, bottom = bottom, left = left,
        right = right, createdAt = createdAt, fittedScale = fittedScale
    )
}

@Dao
interface TaskInkOriginDao {
    @Upsert
    fun upsert(origin: TaskInkOrigin)

    @Upsert
    fun upsertAll(origins: List<TaskInkOrigin>)

    @Query("SELECT * FROM task_ink_origin WHERE strokeId = :strokeId")
    fun get(strokeId: String): TaskInkOrigin?

    /** At most 500 ids per call (SQLite's variable limit on older Android). */
    @Query("SELECT * FROM task_ink_origin WHERE strokeId IN (:strokeIds)")
    fun getByIds(strokeIds: List<String>): List<TaskInkOrigin>

    @Query("SELECT * FROM task_ink_origin WHERE syncTaskId = :syncTaskId")
    fun getForTask(syncTaskId: String): List<TaskInkOrigin>

    @Query("SELECT * FROM task_ink_origin ORDER BY strokeId")
    fun getAllOrigins(): List<TaskInkOrigin>

    @Query("SELECT COUNT(*) FROM task_ink_origin")
    fun count(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM task_ink_origin WHERE syncTaskId = :syncTaskId LIMIT 1)")
    fun taskHasInk(syncTaskId: String): Boolean

    /** Every task that has handwriting, whether or not this tablet has placed it in a row yet. */
    @Query("SELECT DISTINCT syncTaskId FROM task_ink_origin")
    fun getTasksWithInk(): List<String>

    /** Tasks with ink that has no fitted copy here yet. */
    @Query("SELECT DISTINCT syncTaskId FROM task_ink_origin WHERE fittedScale IS NULL")
    fun getTasksWithUnfittedInk(): List<String>

    /** Strokes on task pages that have no original yet: written here since the last look, or older than this table. */
    @Query(
        "SELECT s.id FROM Stroke s WHERE s.pageId IN (SELECT DISTINCT pageId FROM task) " +
            "AND NOT EXISTS (SELECT 1 FROM task_ink_origin o WHERE o.strokeId = s.id)"
    )
    fun getTaskStrokeIdsWithoutOrigin(): List<String>

    @Query("UPDATE task_ink_origin SET fittedScale = :scale WHERE strokeId IN (:strokeIds)")
    fun setFittedScale(strokeIds: List<String>, scale: Float?)

    @Query("UPDATE task_ink_origin SET hlc = :hlc WHERE strokeId = :strokeId")
    fun setHlc(strokeId: String, hlc: String)

    /** Originals not sent yet: written, moved, copied or restored here since the last sync. */
    @Query("SELECT * FROM task_ink_origin WHERE hlc = '' ORDER BY createdAt, strokeId")
    fun getUnsent(): List<TaskInkOrigin>

    /** Sync starts over (another sync space, a restore): every original is to be sent again. */
    @Query("UPDATE task_ink_origin SET hlc = ''")
    fun clearAllHlc()

    /** One task's originals count as not sent: they are sent again (a task kept against its delete). */
    @Query("UPDATE task_ink_origin SET hlc = '' WHERE syncTaskId = :syncTaskId")
    fun clearHlcForTask(syncTaskId: String)

    @Query("DELETE FROM task_ink_origin WHERE strokeId IN (:strokeIds)")
    fun delete(strokeIds: List<String>)

    @Query("DELETE FROM task_ink_origin WHERE syncTaskId = :syncTaskId")
    fun deleteForTask(syncTaskId: String)

    /**
     * The task goes on under another id (it turned out to be a task another tablet already knows).
     * Its originals are to be sent again: what was noted or queued for them named the old id.
     */
    @Query("UPDATE task_ink_origin SET syncTaskId = :toSyncTaskId, hlc = '' WHERE syncTaskId = :fromSyncTaskId")
    fun moveToTask(fromSyncTaskId: String, toSyncTaskId: String)

    @Query("UPDATE task_ink_removed SET syncTaskId = :toSyncTaskId WHERE syncTaskId = :fromSyncTaskId")
    fun moveRemovedToTask(fromSyncTaskId: String, toSyncTaskId: String)

    /**
     * Originals this tablet had placed in a row, whose task is on no row any more (it was cleared
     * here and its ink left in the row): that ink is new ink of the row now. An original never
     * placed here is kept: it arrived before its task (the task is in another tablet's file) and
     * waits for it. `TaskDao.clearTaskMetadata` and sync's task delete remove the waiting ones of a
     * task that really goes.
     */
    @Query(
        "DELETE FROM task_ink_origin WHERE fittedScale IS NOT NULL " +
            "AND syncTaskId NOT IN (SELECT syncTaskId FROM task WHERE syncTaskId IS NOT NULL)"
    )
    fun deleteWithoutTask(): Int

    @Query("DELETE FROM task_ink_origin")
    fun deleteAll()

    // ── Originals of strokes deleted since the last look ([TaskInkRemoved]) ─────────────────────

    @Query("SELECT * FROM task_ink_removed WHERE syncTaskId = :syncTaskId")
    fun getRemovedForTask(syncTaskId: String): List<TaskInkRemoved>

    /** At most 500 ids per call. */
    @Query("SELECT * FROM task_ink_removed WHERE strokeId IN (:strokeIds)")
    fun getRemovedByIds(strokeIds: List<String>): List<TaskInkRemoved>

    @Query("SELECT COUNT(*) FROM task_ink_removed")
    fun countRemoved(): Int

    @Query("DELETE FROM task_ink_removed WHERE strokeId IN (:strokeIds)")
    fun deleteRemoved(strokeIds: List<String>)

    @Query("DELETE FROM task_ink_removed WHERE syncTaskId = :syncTaskId")
    fun deleteRemovedForTask(syncTaskId: String)

    @Query("DELETE FROM task_ink_removed WHERE removedAt < :before")
    fun pruneRemoved(before: Long)

    @Query("DELETE FROM task_ink_removed")
    fun clearRemoved()
}

/**
 * The original goes with its stroke: deleting a `Stroke` row (the eraser, the lasso, a cleared
 * task, a removed page, a restore) removes its `task_ink_origin` row. A stroke that comes back
 * under the same id (lasso move, undo) or in pieces (the eraser) is then new ink and gets a new
 * original. So that it gets the right one, the removed original is kept in `task_ink_removed`
 * until `TaskInkStore` has looked at the new ink ([TaskInkRemoved]); only an original this tablet
 * had placed in a row is kept that way.
 *
 * Created by the migration to v37, at every open ([CALLBACK]) and again by `TaskInkStore` before it
 * writes an original, so a database never holds originals without it.
 */
object TaskInkSchema {
    private const val COLUMNS = "`strokeId`, `syncTaskId`, `points`, `size`, `frameWidth`, `frameHeight`, " +
        "`originDeviceId`, `pen`, `color`, `maxPressure`, `top`, `bottom`, `left`, `right`, `createdAt`, `fittedScale`"

    const val CREATE_ORIGIN_TABLE = "CREATE TABLE IF NOT EXISTS `task_ink_origin` (" +
        "`strokeId` TEXT NOT NULL, `syncTaskId` TEXT NOT NULL, `points` BLOB NOT NULL, " +
        "`size` REAL NOT NULL, `frameWidth` REAL NOT NULL, `frameHeight` REAL NOT NULL, " +
        "`originDeviceId` TEXT NOT NULL, `hlc` TEXT NOT NULL, `pen` TEXT NOT NULL, " +
        "`color` INTEGER NOT NULL, `maxPressure` INTEGER NOT NULL, `top` REAL NOT NULL, " +
        "`bottom` REAL NOT NULL, `left` REAL NOT NULL, `right` REAL NOT NULL, " +
        "`createdAt` INTEGER NOT NULL, `fittedScale` REAL, PRIMARY KEY(`strokeId`))"

    const val CREATE_REMOVED_TABLE = "CREATE TABLE IF NOT EXISTS `task_ink_removed` (" +
        "`strokeId` TEXT NOT NULL, `syncTaskId` TEXT NOT NULL, `points` BLOB NOT NULL, " +
        "`size` REAL NOT NULL, `frameWidth` REAL NOT NULL, `frameHeight` REAL NOT NULL, " +
        "`originDeviceId` TEXT NOT NULL, `pen` TEXT NOT NULL, " +
        "`color` INTEGER NOT NULL, `maxPressure` INTEGER NOT NULL, `top` REAL NOT NULL, " +
        "`bottom` REAL NOT NULL, `left` REAL NOT NULL, `right` REAL NOT NULL, " +
        "`createdAt` INTEGER NOT NULL, `fittedScale` REAL, `removedAt` INTEGER NOT NULL, PRIMARY KEY(`strokeId`))"

    fun createTriggers(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS `task_ink_origin_stroke_deleted`
            AFTER DELETE ON `Stroke`
            BEGIN
                INSERT OR REPLACE INTO `task_ink_removed` ($COLUMNS, `removedAt`)
                    SELECT $COLUMNS, CAST(strftime('%s', 'now') AS INTEGER) * 1000
                    FROM `task_ink_origin` WHERE `strokeId` = old.`id` AND `fittedScale` IS NOT NULL;
                DELETE FROM `task_ink_origin` WHERE `strokeId` = old.`id`;
            END
            """.trimIndent()
        )
    }

    val CALLBACK = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            createTriggers(db)
        }
    }
}
