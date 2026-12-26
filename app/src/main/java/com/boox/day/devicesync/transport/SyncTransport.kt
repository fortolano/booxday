package com.boox.day.devicesync.transport

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.devicesync.SyncManifest
import com.boox.day.devicesync.SyncProviderId
import java.io.File

/** Result of verifying or initializing the cloud `BooxDay/Sync/` root folder (§6.1). */
sealed class SyncRootState {
    data class Ready(
        val syncSpaceId: String,
        val rootId: String,
        val manifest: SyncManifest? = null
    ) : SyncRootState()
    data class FreshEmpty(val rootId: String) : SyncRootState()
    data class TrashedOrMissing(val message: String) : SyncRootState()
    data class AuthRequired(val message: String) : SyncRootState()
    data class UnsupportedAccount(val message: String) : SyncRootState()
}

data class RemoteFile<T>(
    val remoteIdOrPath: String,
    val content: T,
    val etag: String? = null
)

sealed class RemoteWriteResult {
    data class Written(val remoteIdOrPath: String, val etag: String? = null) : RemoteWriteResult()
    data object AlreadyExists : RemoteWriteResult()
    data object PreconditionFailed : RemoteWriteResult()
}

data class RemoteDeviceFile(
    val deviceId: String,
    val remoteIdOrPath: String,
    val fileName: String,
    val jsonBytes: ByteArray
)

/** A name conflict needs a read-back before the sender can retire the queued edits. */
data class OpUpload(val remoteIdOrPath: String, val alreadyExists: Boolean)

data class RemoteOpFile(
    val deviceId: String,
    val seq: Long,
    val fileName: String,
    val remoteIdOrPath: String,
    val sizeBytes: Long = 0L
)

data class RemoteSnapshotFile(
    val epoch: Long,
    val deviceId: String,
    val fileName: String,
    val remoteIdOrPath: String,
    val sizeBytes: Long = 0L
)

/** Transport-level failures mapped to actionable UI status and retry policy. */
sealed class SyncTransportException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class AuthExpired(message: String = uiText(R.string.message_sign_in_again), cause: Throwable? = null) : SyncTransportException(message, cause)
    class Offline(message: String = uiText(R.string.message_no_internet_connection), cause: Throwable? = null) : SyncTransportException(message, cause)
    class RateLimited(val retryAfterMs: Long? = null, message: String = uiText(R.string.message_cloud_storage_is_busy)) : SyncTransportException(message)
    class PayloadTooLarge(val sizeBytes: Long, message: String = uiText(R.string.message_file_exceeds_server_upload_limit_http_413)) : SyncTransportException(message)
    class TrashedRoot(message: String = uiText(R.string.message_booxday_sync_folder_was_deleted_or_moved_to)) : SyncTransportException(message)
    class UnsupportedAccount(message: String) : SyncTransportException(message)
    class ServerError(val statusCode: Int, message: String, cause: Throwable? = null) : SyncTransportException(message, cause)
}

/**
 * Unified pluggable cloud storage transport for BooxDay Multi-Device Sync (§6.1).
 * Implemented by Google Drive (`BooxDay/Sync`), Personal OneDrive (`Apps/BooxDay/Sync`),
 * WebDAV/Nextcloud (`<base>/BooxDay/Sync`), and in-memory `FakeSyncTransport` for tests.
 */
interface SyncTransport {
    val providerId: SyncProviderId
    suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState
    suspend fun readManifest(): RemoteFile<SyncManifest>?
    suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult
    suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult
    suspend fun listDeviceDescriptors(): List<RemoteDeviceFile>
    suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray)
    suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile>
    suspend fun downloadFile(remoteIdOrPath: String, destFile: File)
    suspend fun uploadOpFile(deviceId: String, fileName: String, localFile: File): OpUpload
    suspend fun deleteFile(remoteIdOrPath: String)
    suspend fun blobExists(sha256: String): Boolean
    suspend fun uploadBlob(sha256: String, localFile: File)
    suspend fun downloadBlob(sha256: String, destFile: File)
    suspend fun listSnapshots(): List<RemoteSnapshotFile>
    suspend fun uploadSnapshot(fileName: String, localFile: File): String

    /**
     * Ultra-lightweight metadata-only fingerprint of remote peer descriptors (zero file downloads).
     * Returns `null` if not supported by this transport (caller falls back to normal sync).
     */
    suspend fun peekPeerActivityFingerprint(localDeviceId: String): String? = null
}
