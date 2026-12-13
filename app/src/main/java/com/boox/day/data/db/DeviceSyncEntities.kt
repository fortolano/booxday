package com.boox.day.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.sqlite.db.SupportSQLiteDatabase
import com.boox.day.devicesync.OcrPagePayload

/** Logical entity types tracked by Multi-Device Sync (Room v36). */
object DeviceSyncEntityType {
    const val DAY_PAGE = "DAY_PAGE"
    const val PAGE = "PAGE"
    const val STROKE = "STROKE"
    const val TEXT_ANNOTATION = "TEXT_ANNOTATION"
    const val IMAGE = "IMAGE"
    const val ATTACHMENT = "ATTACHMENT"
    const val FOLDER = "FOLDER"
    const val NOTEBOOK = "NOTEBOOK"
    const val TASK = "TASK"
    const val RECURRING_TEMPLATE = "RECURRING_TEMPLATE"
    const val RECURRING_EXCEPTION = "RECURRING_EXCEPTION"
    const val LOCAL_CALENDAR = "LOCAL_CALENDAR"
    const val LOCAL_EVENT = "LOCAL_EVENT"
    const val SETTINGS = "SETTINGS"
    const val OCR = "OCR"
}

/** Wire operation types emitted into [SyncOutboxOp]. */
object DeviceSyncOpType {
    const val DAY_PAGE_UPSERT = "DAY_PAGE_UPSERT"
    const val DAY_PAGE_DELETE = "DAY_PAGE_DELETE"
    const val PAGE_UPSERT = "PAGE_UPSERT"
    const val PAGE_DELETE = "PAGE_DELETE"
    const val STROKE_ADD = "STROKE_ADD"
    const val STROKE_DELETE = "STROKE_DELETE"
    const val TEXT_UPSERT = "TEXT_UPSERT"
    const val TEXT_DELETE = "TEXT_DELETE"
    const val IMAGE_UPSERT = "IMAGE_UPSERT"
    const val IMAGE_DELETE = "IMAGE_DELETE"
    const val ATTACHMENT_UPSERT = "ATTACHMENT_UPSERT"
    const val ATTACHMENT_DELETE = "ATTACHMENT_DELETE"
    const val FOLDER_UPSERT = "FOLDER_UPSERT"
    const val FOLDER_DELETE = "FOLDER_DELETE"
    const val NOTEBOOK_UPSERT = "NOTEBOOK_UPSERT"
    const val NOTEBOOK_DELETE = "NOTEBOOK_DELETE"
    const val TASK_UPSERT = "TASK_UPSERT"
    const val TASK_MOVE = "TASK_MOVE"
    const val TASK_DELETE = "TASK_DELETE"
    const val RECURRING_TEMPLATE_UPSERT = "RECURRING_TEMPLATE_UPSERT"
    const val RECURRING_TEMPLATE_DELETE = "RECURRING_TEMPLATE_DELETE"
    const val RECURRING_EXCEPTION_UPSERT = "RECURRING_EXCEPTION_UPSERT"
    const val RECURRING_EXCEPTION_DELETE = "RECURRING_EXCEPTION_DELETE"
    const val LOCAL_CALENDAR_UPSERT = "LOCAL_CALENDAR_UPSERT"
    const val LOCAL_CALENDAR_DELETE = "LOCAL_CALENDAR_DELETE"
    const val LOCAL_EVENT_UPSERT = "LOCAL_EVENT_UPSERT"
    const val LOCAL_EVENT_DELETE = "LOCAL_EVENT_DELETE"
    const val SETTINGS_PATCH = "SETTINGS_PATCH"
    const val OCR_UPSERT = "OCR_UPSERT"

    fun deleteOpFor(entityType: String): String? = when (entityType) {
        DeviceSyncEntityType.DAY_PAGE -> DAY_PAGE_DELETE
        DeviceSyncEntityType.PAGE -> PAGE_DELETE
        DeviceSyncEntityType.STROKE -> STROKE_DELETE
        DeviceSyncEntityType.TEXT_ANNOTATION -> TEXT_DELETE
        DeviceSyncEntityType.IMAGE -> IMAGE_DELETE
        DeviceSyncEntityType.ATTACHMENT -> ATTACHMENT_DELETE
        DeviceSyncEntityType.FOLDER -> FOLDER_DELETE
        DeviceSyncEntityType.NOTEBOOK -> NOTEBOOK_DELETE
        DeviceSyncEntityType.TASK -> TASK_DELETE
        DeviceSyncEntityType.RECURRING_TEMPLATE -> RECURRING_TEMPLATE_DELETE
        DeviceSyncEntityType.RECURRING_EXCEPTION -> RECURRING_EXCEPTION_DELETE
        DeviceSyncEntityType.LOCAL_CALENDAR -> LOCAL_CALENDAR_DELETE
        DeviceSyncEntityType.LOCAL_EVENT -> LOCAL_EVENT_DELETE
        else -> null
    }
}

/** 1. Durable local change queue (never lost on crash/kill/offline). Excluded from backups. */
@Entity(
    tableName = "sync_outbox_op",
    indices = [
        Index(value = ["entityType", "entityId"]),
        Index(value = ["createdAt"])
    ]
)
data class SyncOutboxOp(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val opId: String,
    val opType: String,
    val entityType: String,
    val entityId: String,
    val hlc: String,
    val payloadJson: String,
    val blobSha256: String? = null,
    val createdAt: Long,
    val batchSeq: Long? = null
)

/** 2. Per-entity last-known HLC & content hash (echo prevention + conflict merge + portable refs). */
@Entity(
    tableName = "sync_entity_meta",
    primaryKeys = ["entityType", "entityId"]
)
data class SyncEntityMeta(
    val entityType: String,
    val entityId: String,
    val lastHlc: String,
    val fieldHlcsJson: String? = null,
    val contentHash: String,
    val originDeviceId: String,
    val extraMetaJson: String? = null
)

/** 3. Explicit deletion tombstones (prevents resurrection of deleted items). */
@Entity(
    tableName = "sync_tombstone",
    primaryKeys = ["entityType", "entityId"],
    indices = [Index(value = ["deletedAt"])]
)
data class SyncTombstone(
    val entityType: String,
    val entityId: String,
    val deletedHlc: String,
    val deletedAt: Long
)

/** 4. Per-peer incremental pull watermarks. */
@Entity(tableName = "sync_peer_cursor")
data class SyncPeerCursor(
    @PrimaryKey val peerDeviceId: String,
    val displayName: String,
    val model: String,
    val lastAppliedSeq: Long = 0,
    val appliedSnapshotEpoch: Long = 0,
    val lastSeenAt: Long = 0,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0
)

/** 5. Local media blob tracking (dedup + resumable blob upload/download). */
@Entity(
    tableName = "sync_blob_state",
    indices = [Index(value = ["localPath"])]
)
data class SyncBlobState(
    @PrimaryKey val sha256: String,
    val kind: String,
    val localPath: String,
    val sizeBytes: Long,
    val mimeType: String,
    val uploaded: Boolean = false,
    val verifiedAt: Long = 0
)

/** 6. Single-row per-DB trigger guard (controls delete capture & suppresses remote-apply echoes). */
@Entity(tableName = "sync_apply_guard")
data class SyncApplyGuard(
    @PrimaryKey val id: Int = 1,
    val active: Int = 0,
    val captureEnabled: Int = 0
)

@Dao
interface DeviceSyncDao {
    // Both the change scan and recovery snapshots share only successful memo/task text.
    // Match by page id as before. Keep the page scan order even if SQLite uses a status index.
    @Query("""
        SELECT p.id, p.sourceType, p.sourceId, p.pageId, p.sourceCreatedAt, p.sourceModifiedAt,
               p.ocrVersion, p.ocrAt, p.textHash, t.text, t.textNormalized, t.synopsis,
               t.wordCount, t.confidence, t.language, t.updatedAt
        FROM unified_ocr_page AS p
        JOIN unified_ocr_text AS t ON t.id = p.id
        WHERE p.sourceType IN ('MEMO', 'TASK') AND p.status = 'SUCCESS'
        ORDER BY p.rowid
    """)
    fun getSyncableOcrPages(): List<OcrPagePayload>

    // ── Outbox ──────────────────────────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertOutboxOp(op: SyncOutboxOp): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertOutboxOps(ops: List<SyncOutboxOp>)

    @Query("SELECT * FROM sync_outbox_op ORDER BY id ASC")
    fun getAllOutboxOps(): List<SyncOutboxOp>

    @Query("SELECT * FROM sync_outbox_op ORDER BY id ASC LIMIT :limit")
    fun getOutboxBatch(limit: Int): List<SyncOutboxOp>

    @Query("SELECT COUNT(*) FROM sync_outbox_op")
    fun countOutboxOps(): Int

    @Query("UPDATE sync_outbox_op SET batchSeq = :batchSeq WHERE id IN (:ids)")
    fun assignBatchSeqChunk(ids: List<Long>, batchSeq: Long?)

    @Transaction
    fun assignBatchSeq(ids: List<Long>, batchSeq: Long?) {
        ids.chunked(SQLITE_ID_CHUNK_SIZE).forEach { assignBatchSeqChunk(it, batchSeq) }
    }

    @Query("DELETE FROM sync_outbox_op WHERE id IN (:ids)")
    fun deleteOutboxChunk(ids: List<Long>)

    @Transaction
    fun deleteOutboxByIds(ids: List<Long>) {
        ids.chunked(SQLITE_ID_CHUNK_SIZE).forEach { deleteOutboxChunk(it) }
    }

    @Query("DELETE FROM sync_outbox_op WHERE entityType = :entityType AND entityId = :entityId AND batchSeq IS NULL")
    fun deleteUnbatchedOutboxForEntity(entityType: String, entityId: String)

    /** Changes of this entity that have not been put in a file to upload yet. */
    @Query("SELECT COUNT(*) FROM sync_outbox_op WHERE entityType = :entityType AND entityId = :entityId AND batchSeq IS NULL")
    fun countUnbatchedOutboxForEntity(entityType: String, entityId: String): Int

    /** Changes of this entity stamped [hlc] that have not been put in a file to upload yet. */
    @Query("SELECT COUNT(*) FROM sync_outbox_op WHERE entityType = :entityType AND entityId = :entityId AND hlc = :hlc AND batchSeq IS NULL")
    fun countUnbatchedOutbox(entityType: String, entityId: String, hlc: String): Int

    @Query("UPDATE sync_outbox_op SET payloadJson = :payloadJson WHERE entityType = :entityType AND entityId = :entityId AND batchSeq IS NULL")
    fun updateUnbatchedOutboxPayload(entityType: String, entityId: String, payloadJson: String)

    @Query("DELETE FROM sync_outbox_op")
    fun clearOutbox()

    // The watcher can queue new work during a backup upload. Capture only a number, never
    // a second copy of all the queued handwriting.
    @Query("SELECT COALESCE(MAX(id), 0) FROM sync_outbox_op")
    fun lastOutboxId(): Long

    @Query("DELETE FROM sync_outbox_op WHERE id <= :lastId")
    fun clearOutboxThrough(lastId: Long)

    @Query("SELECT COUNT(*) FROM sync_outbox_op WHERE entityType = :entityType AND entityId = :entityId")
    fun countOutboxForEntity(entityType: String, entityId: String): Int

    @Query("SELECT MAX(hlc) FROM sync_outbox_op")
    fun maxOutboxHlc(): String?

    // ── Entity Metadata ─────────────────────────────────────────────────────────────────────

    @Upsert
    fun upsertMeta(meta: SyncEntityMeta)

    @Upsert
    fun upsertMetas(metas: List<SyncEntityMeta>)

    @Query("SELECT * FROM sync_entity_meta WHERE entityType = :entityType AND entityId = :entityId")
    fun getMeta(entityType: String, entityId: String): SyncEntityMeta?

    @Query("SELECT * FROM sync_entity_meta WHERE entityType = :entityType")
    fun getMetaByType(entityType: String): List<SyncEntityMeta>

    @Query("SELECT * FROM sync_entity_meta")
    fun getAllMeta(): List<SyncEntityMeta>

    /** Everything but one type: strokes have one row each and are by far the most (see [getUntrackedStrokeIds]). */
    @Query("SELECT * FROM sync_entity_meta WHERE entityType != :excludedType")
    fun getAllMetaExcept(excludedType: String): List<SyncEntityMeta>

    /** Strokes sync has never seen (no meta row), found in SQL instead of loading every stroke's meta. */
    @Query(
        "SELECT s.id FROM stroke s WHERE NOT EXISTS (" +
            "SELECT 1 FROM sync_entity_meta m WHERE m.entityType = 'STROKE' AND m.entityId = s.id)"
    )
    fun getUntrackedStrokeIds(): List<String>

    /** Strokes written or moved here whose add has not reached the cloud yet (queued, or in a batch being sent). */
    @Query("SELECT entityId FROM sync_outbox_op WHERE entityType = 'STROKE' AND opType = 'STROKE_ADD'")
    fun getPendingStrokeAddIds(): List<String>

    @Query("SELECT * FROM sync_entity_meta WHERE entityType = :entityType AND extraMetaJson IS NOT NULL")
    fun getMetaWithExtra(entityType: String): List<SyncEntityMeta>

    @Query("DELETE FROM sync_entity_meta WHERE entityType = :entityType AND entityId = :entityId")
    fun deleteMeta(entityType: String, entityId: String)

    @Query("DELETE FROM sync_entity_meta")
    fun clearAllMeta()

    @Query("DELETE FROM sync_entity_meta WHERE lastHlc < :restoreHlc")
    fun clearMetaBeforeRestore(restoreHlc: String)

    @Query("SELECT COUNT(*) FROM sync_entity_meta")
    fun countMeta(): Int

    @Query("SELECT MAX(lastHlc) FROM sync_entity_meta")
    fun maxMetaHlc(): String?

    /** Strokes on a page that sync has never seen: ink no other tablet has. */
    @Query(
        "SELECT COUNT(*) FROM stroke s WHERE s.pageId = :pageId AND NOT EXISTS (" +
            "SELECT 1 FROM sync_entity_meta m WHERE m.entityType = 'STROKE' AND m.entityId = s.id)"
    )
    fun countUntrackedStrokesOnPage(pageId: String): Int

    /**
     * Ink on a page the tablet that deleted the page cannot have seen: strokes whose add is still
     * waiting in the outbox, or stamped later than the delete ([sinceHlc]; stamps are fixed-width,
     * so text order is time order).
     */
    @Query(
        "SELECT COUNT(*) FROM stroke s WHERE s.pageId = :pageId AND (" +
            "EXISTS (SELECT 1 FROM sync_outbox_op o WHERE o.entityType = 'STROKE' AND o.entityId = s.id " +
            "AND o.opType = 'STROKE_ADD' AND o.hlc > :realStampFloor) OR " +
            "EXISTS (SELECT 1 FROM sync_entity_meta m WHERE m.entityType = 'STROKE' AND m.entityId = s.id " +
            "AND m.lastHlc > :sinceHlc))"
    )
    fun countStrokesUnseenByDelete(
        pageId: String,
        sinceHlc: String,
        /** Queued adds stamped "from before sync" (a restored backup's old ink) are not new writing. */
        realStampFloor: String = "1000000000000"
    ): Int

    /** Forgets that a page's strokes were sent, so the next scan sends them all again. */
    @Query(
        "DELETE FROM sync_entity_meta WHERE entityType = 'STROKE' AND entityId IN (" +
            "SELECT id FROM stroke WHERE pageId = :pageId)"
    )
    fun deleteStrokeMetaForPage(pageId: String)

    // ── Tombstones ──────────────────────────────────────────────────────────────────────────

    @Upsert
    fun upsertTombstone(tombstone: SyncTombstone)

    @Upsert
    fun upsertTombstones(tombstones: List<SyncTombstone>)

    @Query("SELECT * FROM sync_tombstone WHERE entityType = :entityType AND entityId = :entityId")
    fun getTombstone(entityType: String, entityId: String): SyncTombstone?

    @Query("SELECT * FROM sync_tombstone WHERE deletedHlc = '' ORDER BY deletedAt ASC")
    fun getUnstampedTombstones(): List<SyncTombstone>

    @Query("SELECT * FROM sync_tombstone WHERE deletedHlc != '' AND deletedAt >= :sinceMs ORDER BY deletedAt ASC")
    fun getRecentTombstones(sinceMs: Long): List<SyncTombstone>

    @Query("SELECT * FROM sync_tombstone")
    fun getAllTombstones(): List<SyncTombstone>

    @Query("DELETE FROM sync_tombstone WHERE entityType = :entityType AND entityId = :entityId")
    fun deleteTombstone(entityType: String, entityId: String)

    @Query("DELETE FROM sync_tombstone WHERE deletedHlc != '' AND deletedAt < :olderThanMs")
    fun pruneTombstonesOlderThan(olderThanMs: Long): Int

    @Query("DELETE FROM sync_tombstone")
    fun clearAllTombstones()

    // Unstamped deletes may have happened while the upload was in flight.
    @Query("DELETE FROM sync_tombstone WHERE deletedHlc != '' AND deletedHlc < :restoreHlc")
    fun clearStampedDeletesBeforeRestore(restoreHlc: String)

    // ── Peer Cursors ────────────────────────────────────────────────────────────────────────

    @Upsert
    fun upsertPeerCursor(cursor: SyncPeerCursor)

    @Query("SELECT * FROM sync_peer_cursor WHERE peerDeviceId = :peerDeviceId")
    fun getPeerCursor(peerDeviceId: String): SyncPeerCursor?

    @Query("SELECT * FROM sync_peer_cursor ORDER BY lastSeenAt DESC")
    fun getAllPeerCursors(): List<SyncPeerCursor>

    @Query("DELETE FROM sync_peer_cursor WHERE peerDeviceId = :peerDeviceId")
    fun deletePeerCursor(peerDeviceId: String)

    @Query("DELETE FROM sync_peer_cursor")
    fun clearAllPeerCursors()

    // ── Blobs ───────────────────────────────────────────────────────────────────────────────

    @Upsert
    fun upsertBlobState(blob: SyncBlobState)

    @Query("SELECT * FROM sync_blob_state WHERE sha256 = :sha256")
    fun getBlobState(sha256: String): SyncBlobState?

    @Query("SELECT * FROM sync_blob_state WHERE localPath = :localPath LIMIT 1")
    fun getBlobByLocalPath(localPath: String): SyncBlobState?

    @Query("SELECT * FROM sync_blob_state WHERE uploaded = 0")
    fun getPendingUploadBlobs(): List<SyncBlobState>

    @Query("SELECT * FROM sync_blob_state")
    fun getAllBlobStates(): List<SyncBlobState>

    @Query("UPDATE sync_blob_state SET uploaded = :uploaded, verifiedAt = :verifiedAt WHERE sha256 = :sha256")
    fun markBlobUploaded(sha256: String, uploaded: Boolean, verifiedAt: Long)

    @Query("DELETE FROM sync_blob_state")
    fun clearAllBlobStates()
}

/**
 * Non-Room SQLite guard table and AFTER DELETE triggers for Multi-Device Sync (v36).
 *
 * `sync_apply_guard` holds a single row (`id = 1`):
 * - `capture_enabled = 1`: Multi-Device Sync is enabled; local deletes record unstamped tombstones
 *   (`deletedHlc = ''`) in `sync_tombstone` for [DeviceSyncScanner] to stamp with an HLC and enqueue.
 * - `active = 1`: A remote apply or backup restore transaction is running; all local delete triggers
 *   stay silent so remote applies never echo back as local deletes.
 */
object DeviceSyncSchema {
    const val GUARD_TABLE = "sync_apply_guard"

    private const val GUARD_CHECK =
        "EXISTS (SELECT 1 FROM `$GUARD_TABLE` WHERE `id` = 1 AND `active` = 0 AND `captureEnabled` = 1)"

    fun createTriggers(db: SupportSQLiteDatabase) {
        db.execSQL("INSERT OR IGNORE INTO `$GUARD_TABLE` (`id`, `active`, `captureEnabled`) VALUES (1, 0, 0)")

        createDeleteTrigger(db, "device_sync_del_daypage", "DayPage", DeviceSyncEntityType.DAY_PAGE, "old.`date`")
        createDeleteTrigger(db, "device_sync_del_page", "Page", DeviceSyncEntityType.PAGE, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_stroke", "Stroke", DeviceSyncEntityType.STROKE, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_text", "text_annotations", DeviceSyncEntityType.TEXT_ANNOTATION, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_image", "Image", DeviceSyncEntityType.IMAGE, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_attachment", "Attachment", DeviceSyncEntityType.ATTACHMENT, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_folder", "Folder", DeviceSyncEntityType.FOLDER, "old.`id`")
        createDeleteTrigger(db, "device_sync_del_notebook", "Notebook", DeviceSyncEntityType.NOTEBOOK, "old.`id`")
        createDeleteTrigger(
            db, "device_sync_del_task", "task", DeviceSyncEntityType.TASK, "old.`syncTaskId`",
            extraCondition = "old.`syncTaskId` IS NOT NULL"
        )
        createDeleteTrigger(
            db, "device_sync_del_rec_tpl", "recurring_task_template", DeviceSyncEntityType.RECURRING_TEMPLATE, "old.`id`"
        )
        createDeleteTrigger(
            db, "device_sync_del_rec_exc", "recurring_task_exception", DeviceSyncEntityType.RECURRING_EXCEPTION,
            "old.`templateId` || ':' || old.`occurrenceDate`"
        )
        createDeleteTrigger(
            db, "device_sync_del_local_cal", "local_calendars", DeviceSyncEntityType.LOCAL_CALENDAR, "old.`id`",
            extraCondition = "old.`isDefault` = 0"
        )
        createDeleteTrigger(
            db, "device_sync_del_local_evt", "local_events", DeviceSyncEntityType.LOCAL_EVENT, "old.`id`",
            extraCondition = "old.`providerId` = 'LOCAL' AND old.`syncEnabled` = 0 AND old.`providerEventId` IS NULL AND old.`googleEventId` IS NULL"
        )
    }

    private fun createDeleteTrigger(
        db: SupportSQLiteDatabase,
        triggerName: String,
        tableName: String,
        entityType: String,
        entityIdExpr: String,
        extraCondition: String? = null
    ) {
        val whenClause = if (extraCondition != null) "$GUARD_CHECK AND $extraCondition" else GUARD_CHECK
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS `$triggerName`
            AFTER DELETE ON `$tableName`
            WHEN $whenClause
            BEGIN
                DELETE FROM `sync_tombstone` WHERE `entityType` = '$entityType' AND `entityId` = $entityIdExpr;
                INSERT INTO `sync_tombstone` (`entityType`, `entityId`, `deletedHlc`, `deletedAt`)
                VALUES ('$entityType', $entityIdExpr, '', CAST(strftime('%s', 'now') AS INTEGER) * 1000);
            END
            """.trimIndent()
        )
    }

    fun setCaptureEnabled(db: AppDatabase, enabled: Boolean) {
        val sql = db.openHelper.writableDatabase
        createTriggers(sql)
        sql.execSQL(
            "UPDATE `$GUARD_TABLE` SET `captureEnabled` = ? WHERE `id` = 1",
            arrayOf(if (enabled) 1 else 0)
        )
    }

    fun setRemoteApplyActive(sql: SupportSQLiteDatabase, active: Boolean) {
        sql.execSQL(
            "UPDATE `$GUARD_TABLE` SET `active` = ? WHERE `id` = 1",
            arrayOf(if (active) 1 else 0)
        )
    }

    /** Executes [block] inside a Room transaction with local delete triggers suppressed. */
    fun <T> runWithRemoteApplyGuard(db: AppDatabase, block: () -> T): T = db.runInTransaction<T> {
        val sql = db.openHelper.writableDatabase
        createTriggers(sql)
        setRemoteApplyActive(sql, true)
        try {
            block()
        } finally {
            setRemoteApplyActive(sql, false)
        }
    }

    val CALLBACK = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            createTriggers(db)
        }
    }
}
