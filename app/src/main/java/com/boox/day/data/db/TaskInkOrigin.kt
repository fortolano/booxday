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

    @Query("DELETE FROM task_ink_origin WHERE strokeId IN (:strokeIds)")
    fun delete(strokeIds: List<String>)

    @Query("DELETE FROM task_ink_origin WHERE syncTaskId = :syncTaskId")
    fun deleteForTask(syncTaskId: String)

    /** Originals whose task is on no row any more (the task was cleared or deleted here). */
    @Query("DELETE FROM task_ink_origin WHERE syncTaskId NOT IN (SELECT syncTaskId FROM task WHERE syncTaskId IS NOT NULL)")
    fun deleteWithoutTask(): Int

    @Query("DELETE FROM task_ink_origin")
    fun deleteAll()
}

/**
 * The original goes with its stroke: deleting a `Stroke` row (the eraser, the lasso, a cleared
 * task, a removed page, a restore) removes its `task_ink_origin` row. A stroke that comes back
 * under the same id (lasso move, undo) is then new ink and gets a new original from where it is.
 *
 * Created by the migration to v37, at every open ([CALLBACK]) and again by `TaskInkStore` before it
 * writes an original, so a database never holds originals without it.
 */
object TaskInkSchema {
    fun createTriggers(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS `task_ink_origin_stroke_deleted`
            AFTER DELETE ON `Stroke`
            BEGIN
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
