package com.boox.day.devicesync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Wire protocol version & limits (§4.5). */
object SyncProtocol {
    const val VERSION = 1
    const val ENCRYPTION_NONE = "none"
    const val DEFAULT_CALENDAR_CANONICAL_ID = "__DEFAULT__"
    const val MAX_BATCH_OPS = 500
    const val MAX_BATCH_COMPRESSED_BYTES = 4 * 1024 * 1024 // 4 MiB cap (WebDAV PHP & OneDrive PUT)
    const val TOMBSTONE_RETENTION_DAYS = 90L
    const val MASS_DELETE_THRESHOLD = 20
}

@Serializable
data class SyncManifest(
    val syncSpaceId: String,
    val protocolVersion: Int = SyncProtocol.VERSION,
    val encryption: String = SyncProtocol.ENCRYPTION_NONE,
    val createdAt: Long,
    val createdByDeviceId: String,
    val latestSnapshotEpoch: Long = 0,
    val latestSnapshotFile: String? = null,
    val vectorClock: Map<String, Long> = emptyMap(),
    val restoreEpoch: Long = 0
)

@Serializable
data class DeviceDescriptor(
    val deviceId: String,
    val displayName: String,
    val model: String,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val physicalDpi: Int = 300,
    val appVersion: String,
    val protocolVersion: Int = SyncProtocol.VERSION,
    val lastSeq: Long = 0,
    val appliedSnapshotEpoch: Long = 0,
    val peerAcks: Map<String, Long> = emptyMap(),
    val lastSeenAt: Long,
    val active: Boolean = true
)

@Serializable
data class AuthorDeviceInfo(
    val model: String,
    val canvasWidthPx: Int,
    val canvasHeightPx: Int,
    val physicalDpi: Int = 300
)

@Serializable
data class SyncBatchEnvelope(
    val protocolVersion: Int = SyncProtocol.VERSION,
    val encryption: String = SyncProtocol.ENCRYPTION_NONE,
    val syncSpaceId: String,
    val deviceId: String,
    val seq: Long,
    val batchId: String,
    val createdAtWallMs: Long,
    val minHlc: String,
    val maxHlc: String,
    val authorDevice: AuthorDeviceInfo,
    val opsSha256: String,
    val ops: List<SyncWireOp>,
    /**
     * Notes that landed on top of each other, found by the sender while applying (Dec 2026).
     * Outside [ops] and their hash: a hint for the other tablets, never data. A build without the
     * field ignores it. Kept as raw JSON here and read leniently where it is used: a hint this
     * build cannot read must never stop a batch whose ops are good.
     */
    val overlaps: JsonElement? = null
)

/**
 * On memo page [pageId], [senderNote] (ink the sender wrote and had not sent yet) and [otherNote]
 * (ink that arrived from another tablet) lie on top of each other.
 */
@Serializable
data class MemoOverlapNote(
    val pageId: String = "",
    val senderNote: List<String> = emptyList(),
    val otherNote: List<String> = emptyList()
)

@Serializable
data class SyncWireOp(
    val opId: String,
    val type: String,
    val entityType: String,
    val entityId: String,
    val hlc: String,
    val payload: JsonElement? = null,
    val fieldHlcs: Map<String, String>? = null
)

/** Compacted base snapshot (§4.8). */
@Serializable
data class SyncSnapshotEnvelope(
    val protocolVersion: Int = SyncProtocol.VERSION,
    val encryption: String = SyncProtocol.ENCRYPTION_NONE,
    val syncSpaceId: String,
    val epoch: Long,
    val restoreEpoch: Long = 0,
    val createdByDeviceId: String,
    val createdAtWallMs: Long,
    val vectorClock: Map<String, Long>,
    val tombstoneWatermarkHlc: String,
    val authorDevice: AuthorDeviceInfo,
    val opsSha256: String,
    val ops: List<SyncWireOp>,
    val tombstones: List<SyncTombstoneWire> = emptyList()
)

@Serializable
data class SyncTombstoneWire(
    val entityType: String,
    val entityId: String,
    val deletedHlc: String,
    val deletedAt: Long
)

// ── Per-Entity Wire Payloads ────────────────────────────────────────────────────────────────

@Serializable
data class PortableLinkedEventRef(
    val kind: String, // "LOCAL" | "GOOGLE" | "OUTLOOK" | "CALDAV" | "RAW"
    val localEventId: String? = null,
    val providerEventId: String? = null,
    val accountEmail: String? = null,
    val serverUrl: String? = null,
    val hrefHash: String? = null,
    val occurrence: String? = null,
    val rawEventId: String? = null
)

@Serializable
data class DayPageEntryWire(
    val pageId: String,
    val addedAtHlc: String
)

@Serializable
data class DayPagePayload(
    val date: String,
    val pageIds: List<String>,
    val entries: List<DayPageEntryWire> = emptyList(),
    val isAutoCreatedEmpty: Boolean = false,
    val createdAt: Long
)

@Serializable
data class PagePayload(
    val id: String,
    val notebookId: String? = null,
    val parentFolderId: String? = null,
    val background: String = "blank",
    val backgroundType: String = "native",
    val backgroundBlobSha256: String? = null,
    val backgroundRelativePath: String? = null,
    val linkedEventRef: PortableLinkedEventRef? = null,
    val authorCanvasWidth: Int? = null,
    val authorCanvasHeight: Int? = null,
    val authorDpi: Int? = null,
    val createdAt: Long
)

@Serializable
data class TaskRowFrameWire(
    val rowIndex: Int,
    val rowTopPx: Float,
    val rowHeightPx: Float,
    val drawLeftPx: Float,
    val drawWidthPx: Float
)

@Serializable
data class StrokePayload(
    val id: String,
    val pageId: String,
    val pageKind: String, // "MEMO" | "TASK"
    val syncTaskId: String? = null,
    val pen: String,
    val color: Int,
    val size: Float,
    val maxPressure: Int = 4096,
    val top: Float,
    val bottom: Float,
    val left: Float,
    val right: Float,
    val sb1Base64: String,
    val taskRowFrame: TaskRowFrameWire? = null,
    val createdAt: Long,
    /**
     * [INK_SPACE_TASK] marks task ink sent as it was written (docs/CROSS_DEVICE_CONTENT_PLAN.md,
     * phase 1): the points are measured from the start of the row's writing area and the top of the
     * row box, and [taskRowFrame] is that box (`rowTopPx` and `drawLeftPx` 0). Left out of the JSON
     * when null, so memo strokes and what older builds send read and hash as before.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val inkSpace: String? = null
) {
    companion object {
        const val INK_SPACE_TASK = "task"

        /** Task ink belongs to its task, not to a page: every tablet keeps it on a page of its own. */
        const val TASK_INK_PAGE_ID = "task-ink"
    }
}

@Serializable
data class TextAnnotationPayload(
    val id: String,
    val pageId: String,
    val content: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val fontSize: Float = 16f,
    val fontFamily: String = "sans-serif",
    val fontWeight: Int = 400,
    val fontStyle: String = "normal",
    val textColor: Int = 0xFF000000.toInt(),
    val backgroundColor: Int = 0,
    val textAlign: String = "left",
    val padding: Float = 8f,
    val spans: String? = null,
    val sourceFormat: String = "plain",
    val sourceType: String = "handwriting",
    val sourceStrokeIds: String? = null,
    val recognitionLanguage: String? = null,
    val recognitionConfidence: Float? = null,
    val createdAt: Long
)

@Serializable
data class ImagePayload(
    val id: String,
    val pageId: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val blobSha256: String? = null,
    val mimeType: String? = null,
    val originalExt: String? = null,
    val relativeSubpath: String? = null,
    val externalUri: String? = null,
    val createdAt: Long
)

@Serializable
data class AttachmentPayload(
    val id: String,
    val pageId: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val displayName: String,
    val fileType: String,
    val sourceFilePath: String,
    val createdAt: Long
)

@Serializable
data class FolderPayload(
    val id: String,
    val title: String,
    val parentFolderId: String? = null,
    val createdAt: Long
)

@Serializable
data class NotebookPayload(
    val id: String,
    val title: String,
    val pageIds: List<String>,
    val parentFolderId: String? = null,
    val defaultBackground: String = "blank",
    val defaultBackgroundType: String = "native",
    val defaultBackgroundBlobSha256: String? = null,
    val defaultBackgroundRelativePath: String? = null,
    val createdAt: Long
)

@Serializable
data class ExternalTaskSyncLinkWire(
    val provider: String,
    val accountEmail: String,
    val serverUrl: String = "",
    val listId: String,
    val remoteId: String,
    val remoteVersion: String? = null,
    val syncedTitle: String? = null,
    val syncedCompleted: Boolean = false,
    val syncedDueDay: String? = null,
    val syncedParentRemoteId: String? = null,
    val contentHash: String? = null,
    val remoteUndated: Boolean = false,
    val syncedAt: Long,
    val remoteParentId: String? = null,
    val keptOnTablet: Boolean = false,
    val keptReason: String? = null,
    val syncedPriority: String? = null,
    val syncedReminder: Int? = null
)

@Serializable
data class TaskPayload(
    val syncTaskId: String,
    val dayDate: String,
    val preferredPageIndex: Int,
    val preferredRowIndex: Int,
    val isCompleted: Boolean = false,
    val priority: String = "",
    val typedText: String? = null,
    val recognizedText: String? = null,
    val convertedText: String? = null,
    val parentSyncTaskId: String? = null,
    val dueDay: String? = null,
    val reminderMinuteOfDay: Int? = null,
    val estimatedMinutes: Int? = null,
    val migrationCount: Int = 0,
    val originalDate: String? = null,
    val lastMigratedAt: Long? = null,
    val templateId: String? = null,
    val externalSyncLink: ExternalTaskSyncLinkWire? = null,
    val createdAt: Long
)

@Serializable
data class RecurringTemplatePayload(
    val id: String,
    val title: String,
    val defaultPriority: String = "",
    val defaultEstimatedMinutes: Int? = null,
    val recurrenceType: String,
    val daysOfWeek: String? = null,
    val dayOfMonth: Int? = null,
    val intervalDays: Int = 1,
    val anchorDate: String,
    val endDate: String? = null,
    val isActive: Boolean = true,
    val isHabit: Boolean = false,
    val createdAt: Long
)

@Serializable
data class RecurringExceptionPayload(
    val id: String,
    val templateId: String,
    val occurrenceDate: String,
    val exceptionType: String,
    val createdAt: Long
)

@Serializable
data class LocalCalendarPayload(
    val id: String, // "__DEFAULT__" when isDefault == true
    val name: String,
    val colorHex: String? = null,
    val sortOrder: Int,
    val isDefault: Boolean,
    val createdAt: Long
)

@Serializable
data class LocalEventPayload(
    val id: String,
    val title: String,
    val dayId: String,
    val endDayId: String,
    val startTime: Long,
    val endTime: Long? = null,
    val isAllDay: Boolean = false,
    val location: String? = null,
    val description: String? = null,
    val colorHex: String? = null,
    val attendees: String? = null,
    val localCalendarId: String? = null, // "__DEFAULT__" when referencing default calendar
    val linkedMemoPageId: String? = null,
    val createdAt: Long
)

@Serializable
data class SettingsPatchPayload(
    val settingKey: String,
    val fields: Map<String, JsonElement> = emptyMap(),
    val rawValueJson: String? = null
)

@Serializable
data class OcrPagePayload(
    val id: String,
    val sourceType: String, // "MEMO" | "TASK" only
    val sourceId: String,
    val pageId: String,
    val sourceCreatedAt: Long,
    val sourceModifiedAt: Long,
    val ocrVersion: Int,
    val ocrAt: Long,
    val textHash: String? = null,
    val text: String,
    val textNormalized: String,
    val synopsis: String? = null,
    val wordCount: Int = 0,
    val confidence: Float? = null,
    val language: String? = null,
    val updatedAt: Long
)
