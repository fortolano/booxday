package com.boox.day.devicesync.transport

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import com.boox.day.devicesync.SyncBatchCodec
import com.boox.day.devicesync.SyncManifest
import com.boox.day.devicesync.SyncProviderId
import com.boox.day.sync.DriveBackupService
import com.boox.day.sync.GoogleAuthManager
import com.google.android.gms.auth.GoogleAuthException
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.ByteArrayContent
import com.google.api.client.http.FileContent
import com.google.api.client.http.HttpExecuteInterceptor
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.HttpUnsuccessfulResponseHandler
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.min
import kotlin.random.Random

/** Shared `appProperties` tags for BooxDay's visible Google Drive folder tree (`BooxDay/{Backup,Sync}`). */
object DriveFolderRoles {
    const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
    const val KEY_ROLE = "booxdayRole"
    const val KEY_DEVICE_ID = "booxdayDeviceId"

    const val ROOT_NAME = "BooxDay"
    const val BACKUP_NAME = "Backup"
    const val LEGACY_BACKUP_NAME = "BooxDay Backups"
    const val SYNC_NAME = "Sync"

    const val ROLE_ROOT = "root"
    const val ROLE_BACKUP = "backup"
    const val ROLE_SYNC_ROOT = "syncRoot"
    const val ROLE_SYNC_DEVICES = "syncDevices"
    const val ROLE_SYNC_OPS = "syncOps"
    const val ROLE_SYNC_BLOBS = "syncBlobs"
    const val ROLE_SYNC_SNAPSHOTS = "syncSnapshots"
    const val ROLE_SYNC_OPS_DEVICE = "syncOpsDevice"

    fun escapeQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")
}

/**
 * Google Drive Multi-Device Sync transport (`drive.file` scope, visible `My Drive/BooxDay/Sync/`, §6.2).
 *
 * - Zero new OAuth scopes (reuses `DriveScopes.DRIVE_FILE` via per-account `GoogleAuthManager.getDriveCredentialForAccount`).
 * - Tags every folder with `appProperties["booxdayRole"]` so renames/moves in Drive UI never break sync.
 * - Deterministically resolves duplicate folders (oldest `createdTime`, tie-broken by `id`) by draining files
 *   into the canonical folder and deleting empty duplicates.
 * - Detects trashed/missing `BooxDay/Sync` folders and pauses with `SyncRootState.TrashedOrMissing` (AC-9).
 * - Full `nextPageToken` pagination on every `files.list` call and exponential backoff + jitter on 429/403-rateLimit/5xx.
 */
class GoogleDriveSyncTransport(
    private val context: Context,
    private val accountEmail: String,
    private val cachedSyncRootId: () -> String? = { null },
    private val saveSyncRootId: (String?) -> Unit = {},
    private val driveOverride: Drive? = null,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val maxRetries: Int = 4
) : SyncTransport {

    override val providerId: SyncProviderId = SyncProviderId.GOOGLE_DRIVE

    @Volatile private var syncRootFolderId: String? = null
    @Volatile private var verifiedSubfoldersForRootId: String? = null
    @Volatile private var manifestFileId: String? = null
    @Volatile private var devicesFolderId: String? = null
    @Volatile private var opsFolderId: String? = null
    @Volatile private var blobsFolderId: String? = null
    @Volatile private var snapshotsFolderId: String? = null
    @Volatile private var cachedDrive: Drive? = null
    private val driveLock = Any()
    private val deviceOpsFolderCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val descriptorFileIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val descriptorBytesCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ByteArray>>()

    private fun getDrive(): Drive? {
        if (driveOverride != null) return driveOverride
        cachedDrive?.let { return it }
        return synchronized(driveLock) {
            cachedDrive?.let { return@synchronized it }
            val credential = GoogleAuthManager(context).getDriveCredentialForAccount(accountEmail)
                ?: return@synchronized null
            val tokens = CachedAccessToken(
                fetch = { credential.token },
                discard = { bad -> runCatching { GoogleAuthUtil.clearToken(context, bad) } }
            )
            val initializer = HttpRequestInitializer { req ->
                var retriedAfter401 = false
                req.interceptor = HttpExecuteInterceptor { r ->
                    r.headers.authorization = "Bearer " + tokens.get()
                }
                req.unsuccessfulResponseHandler = HttpUnsuccessfulResponseHandler { _, response, _ ->
                    if (response.statusCode == 401 && !retriedAfter401) {
                        retriedAfter401 = true
                        tokens.discardCurrent()
                        true
                    } else {
                        false
                    }
                }
                req.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                req.readTimeout = HTTP_READ_TIMEOUT_MS
            }
            Drive.Builder(
                NetHttpTransport(),
                GsonFactory.getDefaultInstance(),
                initializer
            )
                .setApplicationName("BooxDay")
                .build()
                .also { cachedDrive = it }
        }
    }

    private fun invalidateCachedDrive() {
        synchronized(driveLock) {
            cachedDrive = null
        }
    }

    private fun invalidateFolderCache() {
        syncRootFolderId = null
        verifiedSubfoldersForRootId = null
        manifestFileId = null
        devicesFolderId = null
        opsFolderId = null
        blobsFolderId = null
        snapshotsFolderId = null
        deviceOpsFolderCache.clear()
        descriptorFileIds.clear()
        descriptorBytesCache.clear()
    }

    override suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState = withContext(Dispatchers.IO) {
        val drive = getDrive() ?: return@withContext SyncRootState.AuthRequired(uiText(R.string.message_sign_in_to_google_drive_again))
        try {
            if (expectedSpaceId != null) {
                // Previously synced device: verify cached root wasn't trashed or deleted (AC-9)
                val cached = cachedSyncRootId()
                var cachedAlive = false
                if (!cached.isNullOrBlank()) {
                    val state = checkFolderStatus(drive, cached)
                    if (state == FolderStatus.TRASHED) {
                        invalidateFolderCache()
                        return@withContext SyncRootState.TrashedOrMissing(
                            uiText(R.string.message_booxday_sync_was_moved_to_google_drive_trash)
                        )
                    }
                    if (state == FolderStatus.ALIVE) {
                        syncRootFolderId = cached
                        cachedAlive = true
                    } else {
                        invalidateFolderCache()
                    }
                }

                // Fast path: root verified alive and all subfolder IDs already cached in this process
                if (cachedAlive &&
                    cached != null &&
                    verifiedSubfoldersForRootId == cached &&
                    devicesFolderId != null &&
                    opsFolderId != null &&
                    blobsFolderId != null &&
                    snapshotsFolderId != null
                ) {
                    val fastManifest = readManifestFast(drive, cached)
                    if (fastManifest != null) {
                        return@withContext SyncRootState.Ready(
                            syncSpaceId = fastManifest.content.syncSpaceId,
                            rootId = cached,
                            manifest = fastManifest.content
                        )
                    }
                }

                // Full discovery path: resolves by appProperties (survives renames/moves; drains duplicates)
                val resolvedSyncRoot = resolveTaggedFolder(
                    drive = drive,
                    role = DriveFolderRoles.ROLE_SYNC_ROOT,
                    parentId = null,
                    folderName = DriveFolderRoles.SYNC_NAME,
                    createIfMissing = false
                ) ?: return@withContext SyncRootState.TrashedOrMissing(
                    uiText(R.string.message_booxday_sync_folder_could_not_be_found_in)
                )

                syncRootFolderId = resolvedSyncRoot
                saveSyncRootId(resolvedSyncRoot)
                ensureSyncSubfolders(drive, resolvedSyncRoot)
                verifiedSubfoldersForRootId = resolvedSyncRoot

                val manifest = readManifestInternal(drive, resolvedSyncRoot)
                    ?: return@withContext SyncRootState.TrashedOrMissing(
                        uiText(R.string.message_booxday_sync_manifest_json_is_missing)
                    )
                return@withContext SyncRootState.Ready(
                    syncSpaceId = manifest.content.syncSpaceId,
                    rootId = resolvedSyncRoot,
                    manifest = manifest.content
                )
            }

            // Initial setup (expectedSpaceId == null): ensure BooxDay/{Backup,Sync} tree
            val rootId = resolveTaggedFolder(
                drive = drive,
                role = DriveFolderRoles.ROLE_ROOT,
                parentId = null,
                folderName = DriveFolderRoles.ROOT_NAME,
                createIfMissing = true
            ) ?: return@withContext SyncRootState.TrashedOrMissing(uiText(R.string.message_could_not_create_booxday_folder))

            // Create sibling Backup/ folder under BooxDay/ (unified D1 layout)
            resolveTaggedFolder(
                drive = drive,
                role = DriveFolderRoles.ROLE_BACKUP,
                parentId = rootId,
                folderName = DriveFolderRoles.BACKUP_NAME,
                createIfMissing = true
            )

            val syncId = resolveTaggedFolder(
                drive = drive,
                role = DriveFolderRoles.ROLE_SYNC_ROOT,
                parentId = rootId,
                folderName = DriveFolderRoles.SYNC_NAME,
                createIfMissing = true
            ) ?: return@withContext SyncRootState.TrashedOrMissing(uiText(R.string.message_could_not_create_booxday_sync_folder))

            syncRootFolderId = syncId
            saveSyncRootId(syncId)
            ensureSyncSubfolders(drive, syncId)
            verifiedSubfoldersForRootId = syncId

            val existingManifest = readManifestInternal(drive, syncId)
            if (existingManifest != null) {
                SyncRootState.Ready(existingManifest.content.syncSpaceId, syncId, existingManifest.content)
            } else {
                SyncRootState.FreshEmpty(syncId)
            }
        } catch (e: SyncTransportException.AuthExpired) {
            invalidateCachedDrive()
            SyncRootState.AuthRequired(e.message ?: uiText(R.string.message_google_drive_sign_in_expired))
        }
    }

    private suspend fun ensureSyncSubfolders(drive: Drive, syncRootId: String) {
        devicesFolderId = resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_DEVICES, syncRootId, "devices", createIfMissing = true
        )
        opsFolderId = resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_OPS, syncRootId, "ops", createIfMissing = true
        )
        blobsFolderId = resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_BLOBS, syncRootId, "blobs", createIfMissing = true
        )
        snapshotsFolderId = resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_SNAPSHOTS, syncRootId, "snapshots", createIfMissing = true
        )
    }

    override suspend fun readManifest(): RemoteFile<SyncManifest>? = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val syncId = requireSyncRoot(drive)
        readManifestInternal(drive, syncId)
    }

    private suspend fun readManifestFast(drive: Drive, syncRootId: String): RemoteFile<SyncManifest>? {
        val knownId = manifestFileId
        if (!knownId.isNullOrBlank()) {
            try {
                val bytes = downloadBytes(drive, knownId)
                val manifest = SyncBatchCodec.decodeManifest(bytes)
                return RemoteFile(remoteIdOrPath = knownId, content = manifest, etag = null)
            } catch (e: GoogleJsonResponseException) {
                if (e.statusCode == 404) {
                    manifestFileId = null
                } else {
                    throw e
                }
            } catch (_: Exception) {
                manifestFileId = null
            }
        }
        return readManifestInternal(drive, syncRootId)
    }

    private suspend fun readManifestInternal(drive: Drive, syncRootId: String): RemoteFile<SyncManifest>? {
        val matches = listAllInParentByName(drive, syncRootId, "manifest.json")
        if (matches.isEmpty()) {
            manifestFileId = null
            return null
        }
        val sorted = matches.sortedWith(CANONICAL_ORDER)
        val target = sorted.first()
        // Self-heal duplicate manifest.json files from concurrent initial setups (keep canonical oldest)
        if (sorted.size > 1) {
            Log.i(TAG, "Cleaning up ${sorted.size - 1} duplicate manifest.json file(s) in BooxDay/Sync")
            for (dup in sorted.drop(1)) {
                runCatching { withDriveRetry { drive.files().delete(dup.id).execute() } }
            }
        }
        manifestFileId = target.id
        val bytes = downloadBytes(drive, target.id)
        val manifest = SyncBatchCodec.decodeManifest(bytes)
        return RemoteFile(
            remoteIdOrPath = target.id,
            content = manifest,
            etag = target.md5Checksum ?: target.version?.toString()
        )
    }

    override suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val syncId = requireSyncRoot(drive)
        val existing = listAllInParentByName(drive, syncId, "manifest.json")
        if (existing.isNotEmpty()) return@withContext RemoteWriteResult.AlreadyExists

        val bytes = SyncBatchCodec.encodeManifest(manifest)
        val created = withDriveRetry {
            val meta = DriveFile().apply {
                name = "manifest.json"
                parents = listOf(syncId)
                mimeType = "application/json"
            }
            drive.files().create(meta, ByteArrayContent("application/json", bytes))
                .apply { mediaHttpUploader.isDirectUploadEnabled = true }
                .setFields("id, md5Checksum, version")
                .execute()
        }
        manifestFileId = created.id
        RemoteWriteResult.Written(created.id, created.md5Checksum ?: created.version?.toString())
    }

    override suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult =
        withContext(Dispatchers.IO) {
            val drive = requireDrive()
            val syncId = requireSyncRoot(drive)
            val matches = listAllInParentByName(drive, syncId, "manifest.json")
            val target = matches.minWithOrNull(CANONICAL_ORDER)
                ?: return@withContext writeManifestIfAbsent(manifest)

            val currentTag = target.md5Checksum ?: target.version?.toString()
            if (expectedTag != null && currentTag != null && expectedTag != currentTag) {
                return@withContext RemoteWriteResult.PreconditionFailed
            }

            val bytes = SyncBatchCodec.encodeManifest(manifest)
            val updated = withDriveRetry {
                drive.files().update(target.id, DriveFile(), ByteArrayContent("application/json", bytes))
                    .apply { mediaHttpUploader.isDirectUploadEnabled = true }
                    .setFields("id, md5Checksum, version")
                    .execute()
            }
            RemoteWriteResult.Written(updated.id, updated.md5Checksum ?: updated.version?.toString())
        }

    override suspend fun peekPeerActivityFingerprint(localDeviceId: String): String? = withContext(Dispatchers.IO) {
        val drive = getDrive() ?: return@withContext null
        val syncId = syncRootFolderId ?: cachedSyncRootId()?.takeIf { it.isNotBlank() }?.also { syncRootFolderId = it }
            ?: resolveTaggedFolder(
                drive, DriveFolderRoles.ROLE_SYNC_ROOT, null, DriveFolderRoles.SYNC_NAME, createIfMissing = false
            )?.also {
                syncRootFolderId = it
                saveSyncRootId(it)
            } ?: return@withContext null
        val devFolder = devicesFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_DEVICES, syncId, "devices", createIfMissing = false
        )?.also { devicesFolderId = it } ?: return@withContext null

        val files = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = "'$devFolder' in parents and trashed=false",
                fields = "files(id, name, modifiedTime, md5Checksum, size)",
                pageSize = 100
            )
        }
        val selfName = "$localDeviceId.json"
        files.asSequence()
            .filter { f ->
                val name = f.name
                name != null && name.endsWith(".json") && name != selfName
            }
            .sortedBy { it.name }
            .joinToString(";") { f ->
                "${f.name}:${f.modifiedTime?.value ?: 0L}:${f.md5Checksum.orEmpty()}:${f.getSize() ?: 0L}"
            }
    }

    override suspend fun listDeviceDescriptors(): List<RemoteDeviceFile> = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val devFolder = requireDevicesFolder(drive)
        val files = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = "'$devFolder' in parents and trashed=false",
                fields = "files(id, name, size, createdTime, modifiedTime, md5Checksum, appProperties)",
                pageSize = 100
            )
        }
        // Deduplicate by filename (prefer canonical)
        val byName = LinkedHashMap<String, DriveFile>()
        for (f in files) {
            val name = f.name ?: continue
            if (!name.endsWith(".json")) continue
            byName[name] = f
        }
        byName.values.map { f ->
            val deviceId = f.appProperties?.get(DriveFolderRoles.KEY_DEVICE_ID)
                ?: f.name.removeSuffix(".json")
            descriptorFileIds[deviceId] = f.id
            val md5 = f.md5Checksum
            val mtime = f.modifiedTime?.value
            val cacheTag = if (!md5.isNullOrBlank() || (mtime != null && mtime > 0L)) {
                "${md5.orEmpty()}:${mtime ?: 0L}:${f.getSize() ?: 0L}"
            } else {
                null
            }
            val cached = cacheTag?.let { tag ->
                descriptorBytesCache[f.id]?.takeIf { it.first == tag }?.second
            }
            val bytes = cached ?: downloadBytes(drive, f.id).also { fresh ->
                if (cacheTag != null) {
                    descriptorBytesCache[f.id] = cacheTag to fresh
                }
            }
            RemoteDeviceFile(
                deviceId = deviceId,
                remoteIdOrPath = f.id,
                fileName = f.name,
                jsonBytes = bytes
            )
        }
    }

    override suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray) = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val devFolder = requireDevicesFolder(drive)
        val fileName = "$deviceId.json"
        val content = ByteArrayContent("application/json", jsonBytes)

        // Fast path: direct update using cached file ID (1 HTTP call instead of list + update)
        val cachedId = descriptorFileIds[deviceId]
        if (!cachedId.isNullOrBlank()) {
            try {
                val updated = withDriveRetry {
                    drive.files().update(cachedId, DriveFile(), content)
                        .apply { mediaHttpUploader.isDirectUploadEnabled = true }
                        .setFields("id, md5Checksum, modifiedTime, size")
                        .execute()
                }
                val tag = "${updated.md5Checksum.orEmpty()}:${updated.modifiedTime?.value ?: 0L}:${updated.getSize() ?: jsonBytes.size.toLong()}"
                if (!updated.md5Checksum.isNullOrBlank() || (updated.modifiedTime?.value ?: 0L) > 0L) {
                    descriptorBytesCache[cachedId] = tag to jsonBytes
                } else {
                    descriptorBytesCache.remove(cachedId)
                }
                return@withContext Unit
            } catch (e: GoogleJsonResponseException) {
                if (e.statusCode == 404) {
                    descriptorFileIds.remove(deviceId)
                    descriptorBytesCache.remove(cachedId)
                } else {
                    throw e
                }
            }
        }

        val existing = listAllInParentByName(drive, devFolder, fileName)
        if (existing.isNotEmpty()) {
            val canonical = existing.minWith(CANONICAL_ORDER)
            withDriveRetry {
                drive.files().update(canonical.id, DriveFile(), content)
                    .apply { mediaHttpUploader.isDirectUploadEnabled = true }
                    .setFields("id")
                    .execute()
            }
            descriptorFileIds[deviceId] = canonical.id
            descriptorBytesCache.remove(canonical.id)
            // Clean up any duplicate descriptor files
            for (dup in existing) {
                if (dup.id != canonical.id) {
                    runCatching { withDriveRetry { drive.files().delete(dup.id).execute() } }
                }
            }
        } else {
            val created = withDriveRetry {
                val meta = DriveFile().apply {
                    name = fileName
                    parents = listOf(devFolder)
                    mimeType = "application/json"
                    appProperties = mapOf(DriveFolderRoles.KEY_DEVICE_ID to deviceId)
                }
                drive.files().create(meta, content)
                    .apply { mediaHttpUploader.isDirectUploadEnabled = true }
                    .setFields("id")
                    .execute()
            }
            descriptorFileIds[deviceId] = created.id
        }
        Unit
    }

    override suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile> = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val devOpsFolder = resolveDeviceOpsFolder(drive, deviceId, createIfMissing = false) ?: return@withContext emptyList()
        val files = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = "'$devOpsFolder' in parents and trashed=false",
                fields = "files(id, name, size, createdTime)",
                orderBy = "name asc",
                pageSize = 200
            )
        }
        files.mapNotNull { f ->
            val name = f.name ?: return@mapNotNull null
            val seq = SyncBatchCodec.parseOpFileSeq(name) ?: return@mapNotNull null
            if (seq <= afterSeq) return@mapNotNull null
            RemoteOpFile(
                deviceId = deviceId,
                seq = seq,
                fileName = name,
                remoteIdOrPath = f.id,
                sizeBytes = f.getSize() ?: 0L
            )
        }.sortedBy { it.seq }
    }

    override suspend fun downloadFile(remoteIdOrPath: String, destFile: File) = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        try {
            withDriveRetry {
                FileOutputStream(tmp).buffered().use { out ->
                    drive.files().get(remoteIdOrPath).executeMediaAndDownloadTo(out)
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override suspend fun uploadOpFile(deviceId: String, fileName: String, localFile: File): OpUpload =
        withContext(Dispatchers.IO) {
            val drive = requireDrive()
            val devOpsFolder = resolveDeviceOpsFolder(drive, deviceId, createIfMissing = true)
                ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_failed_to_resolve_device_ops_folder))
            // Idempotent retry: if exact filename already uploaded, reuse its ID
            val existing = listAllInParentByName(drive, devOpsFolder, fileName).firstOrNull()
            if (existing != null) return@withContext OpUpload(existing.id, alreadyExists = true)

            val created = withDriveRetry {
                val meta = DriveFile().apply {
                    name = fileName
                    parents = listOf(devOpsFolder)
                    mimeType = "application/gzip"
                }
                drive.files().create(meta, FileContent("application/gzip", localFile))
                    .apply { mediaHttpUploader.isDirectUploadEnabled = localFile.length() < DIRECT_UPLOAD_LIMIT_BYTES }
                    .setFields("id")
                    .execute()
            }
            OpUpload(created.id, alreadyExists = false)
        }

    override suspend fun deleteFile(remoteIdOrPath: String) = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        try {
            withDriveRetry { drive.files().delete(remoteIdOrPath).execute() }
        } catch (e: GoogleJsonResponseException) {
            if (e.statusCode != 404) throw e
        }
        Unit
    }

    override suspend fun blobExists(sha256: String): Boolean = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val folder = requireBlobsFolder(drive)
        listAllInParentByName(drive, folder, "$sha256.bin").isNotEmpty()
    }

    override suspend fun uploadBlob(sha256: String, localFile: File) = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val folder = requireBlobsFolder(drive)
        val fileName = "$sha256.bin"
        if (listAllInParentByName(drive, folder, fileName).isNotEmpty()) return@withContext
        withDriveRetry {
            val meta = DriveFile().apply {
                name = fileName
                parents = listOf(folder)
                mimeType = "application/octet-stream"
            }
            drive.files().create(meta, FileContent("application/octet-stream", localFile))
                .apply { mediaHttpUploader.isDirectUploadEnabled = localFile.length() < DIRECT_UPLOAD_LIMIT_BYTES }
                .setFields("id")
                .execute()
        }
        Unit
    }

    override suspend fun downloadBlob(sha256: String, destFile: File) = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val folder = requireBlobsFolder(drive)
        val file = listAllInParentByName(drive, folder, "$sha256.bin").firstOrNull()
            ?: throw SyncTransportException.ServerError(404, uiText(R.string.message_blob_not_found, sha256))
        downloadFile(file.id, destFile)
    }

    override suspend fun listSnapshots(): List<RemoteSnapshotFile> = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val folder = requireSnapshotsFolder(drive)
        val files = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = "'$folder' in parents and trashed=false",
                fields = "files(id, name, size, createdTime)",
                pageSize = 100
            )
        }
        files.mapNotNull { f ->
            val name = f.name ?: return@mapNotNull null
            val parsed = SyncBatchCodec.parseSnapshotFile(name) ?: return@mapNotNull null
            RemoteSnapshotFile(
                epoch = parsed.first,
                deviceId = parsed.second,
                fileName = name,
                remoteIdOrPath = f.id,
                sizeBytes = f.getSize() ?: 0L
            )
        }.sortedBy { it.epoch }
    }

    override suspend fun uploadSnapshot(fileName: String, localFile: File): String = withContext(Dispatchers.IO) {
        val drive = requireDrive()
        val folder = requireSnapshotsFolder(drive)
        val existing = listAllInParentByName(drive, folder, fileName).firstOrNull()
        if (existing != null) return@withContext existing.id
        val created = withDriveRetry {
            val meta = DriveFile().apply {
                name = fileName
                parents = listOf(folder)
                mimeType = "application/gzip"
            }
            drive.files().create(meta, FileContent("application/gzip", localFile))
                .apply { mediaHttpUploader.isDirectUploadEnabled = localFile.length() < DIRECT_UPLOAD_LIMIT_BYTES }
                .setFields("id")
                .execute()
        }
        created.id
    }

    // ── Folder Resolution, Duplicate Draining & Retries ─────────────────────────────────────

    private enum class FolderStatus { ALIVE, TRASHED, MISSING }

    private suspend fun checkFolderStatus(drive: Drive, folderId: String): FolderStatus = try {
        val f = withDriveRetry {
            drive.files().get(folderId).setFields("id, trashed").execute()
        }
        if (f?.trashed == true) FolderStatus.TRASHED else FolderStatus.ALIVE
    } catch (e: GoogleJsonResponseException) {
        if (e.statusCode == 404) FolderStatus.MISSING else throw e
    }

    private suspend fun resolveDeviceOpsFolder(
        drive: Drive,
        deviceId: String,
        createIfMissing: Boolean
    ): String? {
        deviceOpsFolderCache[deviceId]?.let { return it }
        val opsParent = requireOpsFolder(drive)
        val safeDev = DriveFolderRoles.escapeQueryLiteral(deviceId)
        val query = "mimeType='${DriveFolderRoles.FOLDER_MIME_TYPE}' and " +
            "'$opsParent' in parents and " +
            "appProperties has { key='${DriveFolderRoles.KEY_ROLE}' and value='${DriveFolderRoles.ROLE_SYNC_OPS_DEVICE}' } and " +
            "appProperties has { key='${DriveFolderRoles.KEY_DEVICE_ID}' and value='$safeDev' } and trashed=false"
        val matches = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = query,
                fields = "files(id, name, createdTime, appProperties)",
                pageSize = 100
            )
        }
        val canonicalId = if (matches.isNotEmpty()) {
            electAndDrainDuplicateFolders(drive, matches)
        } else if (createIfMissing) {
            val created = withDriveRetry {
                val meta = DriveFile().apply {
                    name = deviceId
                    parents = listOf(opsParent)
                    mimeType = DriveFolderRoles.FOLDER_MIME_TYPE
                    appProperties = mapOf(
                        DriveFolderRoles.KEY_ROLE to DriveFolderRoles.ROLE_SYNC_OPS_DEVICE,
                        DriveFolderRoles.KEY_DEVICE_ID to deviceId
                    )
                }
                drive.files().create(meta).setFields("id").execute()
            }
            created.id
        } else {
            null
        }
        if (canonicalId != null) deviceOpsFolderCache[deviceId] = canonicalId
        return canonicalId
    }

    private suspend fun resolveTaggedFolder(
        drive: Drive,
        role: String,
        parentId: String?,
        folderName: String,
        createIfMissing: Boolean
    ): String? {
        val safeRole = DriveFolderRoles.escapeQueryLiteral(role)
        val parentClause = if (parentId != null) "'$parentId' in parents and " else ""
        val query = "mimeType='${DriveFolderRoles.FOLDER_MIME_TYPE}' and " +
            parentClause +
            "appProperties has { key='${DriveFolderRoles.KEY_ROLE}' and value='$safeRole' } and trashed=false"
        val matches = withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = query,
                fields = "files(id, name, createdTime, appProperties)",
                pageSize = 100
            )
        }
        if (matches.isNotEmpty()) {
            return electAndDrainDuplicateFolders(drive, matches)
        }
        if (!createIfMissing) return null

        val created = withDriveRetry {
            val meta = DriveFile().apply {
                name = folderName
                mimeType = DriveFolderRoles.FOLDER_MIME_TYPE
                if (parentId != null) parents = listOf(parentId)
                appProperties = mapOf(DriveFolderRoles.KEY_ROLE to role)
            }
            drive.files().create(meta).setFields("id").execute()
        }
        return created.id
    }

    /**
     * Deterministic duplicate-folder race resolution (§6.2):
     * Elects oldest (`createdTime asc`, tie-broken by `id asc`), moves all children from duplicate
     * folders into the canonical folder, and deletes empty duplicate folders.
     */
    private suspend fun electAndDrainDuplicateFolders(drive: Drive, matches: List<DriveFile>): String {
        val sorted = matches.sortedWith(CANONICAL_ORDER)
        val canonical = sorted.first()
        if (sorted.size == 1) return canonical.id

        for (dup in sorted.drop(1)) {
            val children = withDriveRetry {
                DriveBackupService.listAllFiles(
                    drive = drive,
                    query = "'${dup.id}' in parents and trashed=false",
                    fields = "files(id, name)",
                    pageSize = 200
                )
            }
            var movedAll = true
            for (child in children) {
                try {
                    withDriveRetry {
                        drive.files().update(child.id, null)
                            .setAddParents(canonical.id)
                            .setRemoveParents(dup.id)
                            .setFields("id, parents")
                            .execute()
                    }
                } catch (e: Exception) {
                    movedAll = false
                    Log.w(TAG, "Failed moving file out of duplicate Drive folder: ${e.javaClass.simpleName}")
                }
            }
            if (movedAll) {
                runCatching { withDriveRetry { drive.files().delete(dup.id).execute() } }
            }
        }
        return canonical.id
    }

    private suspend fun listAllInParentByName(drive: Drive, parentId: String, exactName: String): List<DriveFile> {
        val safeName = DriveFolderRoles.escapeQueryLiteral(exactName)
        return withDriveRetry {
            DriveBackupService.listAllFiles(
                drive = drive,
                query = "'$parentId' in parents and name='$safeName' and trashed=false",
                fields = "files(id, name, createdTime, size, md5Checksum, version)",
                pageSize = 100
            )
        }
    }

    private suspend fun downloadBytes(drive: Drive, fileId: String): ByteArray = withDriveRetry {
        val out = ByteArrayOutputStream()
        drive.files().get(fileId).executeMediaAndDownloadTo(out)
        out.toByteArray()
    }

    private fun requireDrive(): Drive =
        getDrive() ?: throw SyncTransportException.AuthExpired(uiText(R.string.message_not_signed_in_to_google_drive))

    private suspend fun requireSyncRoot(drive: Drive): String =
        syncRootFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_ROOT, null, DriveFolderRoles.SYNC_NAME, createIfMissing = false
        )?.also { syncRootFolderId = it }
            ?: throw SyncTransportException.TrashedRoot(uiText(R.string.message_booxday_sync_folder_not_found))

    private suspend fun requireDevicesFolder(drive: Drive): String =
        devicesFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_DEVICES, requireSyncRoot(drive), "devices", createIfMissing = true
        )?.also { devicesFolderId = it }
            ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_could_not_resolve_devices_folder))

    private suspend fun requireOpsFolder(drive: Drive): String =
        opsFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_OPS, requireSyncRoot(drive), "ops", createIfMissing = true
        )?.also { opsFolderId = it }
            ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_could_not_resolve_ops_folder))

    private suspend fun requireBlobsFolder(drive: Drive): String =
        blobsFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_BLOBS, requireSyncRoot(drive), "blobs", createIfMissing = true
        )?.also { blobsFolderId = it }
            ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_could_not_resolve_blobs_folder))

    private suspend fun requireSnapshotsFolder(drive: Drive): String =
        snapshotsFolderId ?: resolveTaggedFolder(
            drive, DriveFolderRoles.ROLE_SYNC_SNAPSHOTS, requireSyncRoot(drive), "snapshots", createIfMissing = true
        )?.also { snapshotsFolderId = it }
            ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_could_not_resolve_snapshots_folder))

    /** Exponential backoff + jitter for Drive 429, 403 rateLimitExceeded, 5xx, and transient IO errors. */
    private suspend fun <T> withDriveRetry(block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: AccessTokenUnavailable) {
                // Google Play services could not hand out a token right now (it reports this when it
                // has no network itself). Repeating it inside this call only adds its timeout several
                // times over; the caller tries the whole cycle again a few seconds later.
                throw SyncTransportException.Offline("Google sign-in is not reachable right now", e)
            } catch (e: UserRecoverableAuthException) {
                invalidateCachedDrive()
                throw SyncTransportException.AuthExpired(uiText(R.string.recovery_drive_permission), e)
            } catch (e: UserRecoverableAuthIOException) {
                invalidateCachedDrive()
                throw SyncTransportException.AuthExpired(uiText(R.string.recovery_drive_permission), e)
            } catch (e: GoogleAuthException) {
                invalidateCachedDrive()
                throw SyncTransportException.AuthExpired(uiText(R.string.recovery_drive_auth_failed), e)
            } catch (e: GoogleJsonResponseException) {
                val code = e.statusCode
                if (code == 401) {
                    invalidateCachedDrive()
                    throw SyncTransportException.AuthExpired(uiText(R.string.recovery_drive_token_expired), e)
                }
                val isRateLimit = code == 429 || (code == 403 && isDriveRateLimitReason(e))
                val isRetryableServer = code in 500..599
                if ((isRateLimit || isRetryableServer) && attempt < maxRetries) {
                    val baseMs = min(16_000L, 400L * (1L shl attempt))
                    val jitter = Random.nextLong(0L, 250L)
                    delayFn(baseMs + jitter)
                    attempt++
                    continue
                }
                if (isRateLimit) {
                    throw SyncTransportException.RateLimited(message = "Google Drive rate limit reached")
                }
                if (isRetryableServer) {
                    throw SyncTransportException.ServerError(code, "Google Drive server error ($code)", e)
                }
                throw e
            } catch (e: IOException) {
                // A dead connection costs a full timeout per try, so two more tries are the limit here;
                // the runtime repeats the whole cycle with its own, longer waits.
                if (attempt < min(maxRetries, MAX_NETWORK_RETRIES)) {
                    val baseMs = min(8_000L, 400L * (1L shl attempt))
                    delayFn(baseMs)
                    attempt++
                    continue
                }
                throw SyncTransportException.Offline("Network error talking to Google Drive", e)
            }
        }
    }

    private fun isDriveRateLimitReason(e: GoogleJsonResponseException): Boolean {
        val reasons = e.details?.errors?.mapNotNull { it.reason }.orEmpty()
        return reasons.any {
            it.equals("rateLimitExceeded", ignoreCase = true) ||
                it.equals("userRateLimitExceeded", ignoreCase = true) ||
                it.equals("quotaExceeded", ignoreCase = true)
        }
    }

    companion object {
        private const val TAG = "GoogleDriveSyncTransport"
        private const val DIRECT_UPLOAD_LIMIT_BYTES = 4L * 1024L * 1024L
        private const val HTTP_CONNECT_TIMEOUT_MS = 10_000
        private const val HTTP_READ_TIMEOUT_MS = 15_000
        private const val MAX_NETWORK_RETRIES = 2

        internal val CANONICAL_ORDER = compareBy<DriveFile>(
            { it.createdTime?.value ?: Long.MAX_VALUE },
            { it.id.orEmpty() }
        )
    }
}

/** Google Play services could not give an access token for a reason that is not about the account. */
internal class AccessTokenUnavailable(cause: Throwable) : IOException("Access token unavailable", cause)

/**
 * Keeps the Google access token for [maxAgeMs] instead of asking Google Play services before every
 * request. On BOOX that question is the weak link: Play services is often asleep or without network
 * (`NETWORK_ERROR`), and with one question per Drive call a single cycle asked ten times.
 * A token Drive refuses (401) is discarded and fetched again once.
 */
internal class CachedAccessToken(
    private val fetch: () -> String?,
    private val discard: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxAgeMs: Long = 40 * 60_000L
) {
    private var token: String? = null
    private var fetchedAt = 0L

    @Synchronized
    fun get(): String {
        val now = clock()
        token?.takeIf { now - fetchedAt in 0 until maxAgeMs }?.let { return it }
        val fresh = try {
            fetch()
        } catch (e: UserRecoverableAuthException) {
            throw e
        } catch (e: GoogleAuthException) {
            throw e
        } catch (e: IOException) {
            throw AccessTokenUnavailable(e)
        } ?: throw AccessTokenUnavailable(IllegalStateException("no token"))
        token = fresh
        fetchedAt = now
        return fresh
    }

    @Synchronized
    fun discardCurrent() {
        token?.let(discard)
        token = null
    }
}
