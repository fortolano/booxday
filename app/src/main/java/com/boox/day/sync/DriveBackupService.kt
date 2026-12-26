package com.boox.day.sync

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.devicesync.transport.DriveFolderRoles
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.FileContent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.boox.day.diagnostics.Log
import java.io.ByteArrayOutputStream

/**
 * Google Drive Backup Service for BooxDay.
 *
 * Handles cloud backup operations:
 * - Creating/finding the BooxDay backup folder
 * - Uploading backup files
 * - Downloading backup files for restore
 * - Listing available backups
 *
 * Uses DRIVE_FILE scope (app-specific files only).
 */
class DriveBackupService(private val context: Context) : CloudBackupService {

    private val authManager = GoogleAuthManager(context)

    /**
     * Get or create the Drive service instance.
     * Returns null if not signed in or credentials unavailable.
     */
    private fun getDriveService(): Drive? {
        val credential = authManager.getDriveCredential() ?: return null

        return Drive.Builder(
            NetHttpTransport(),
            GsonFactory.getDefaultInstance(),
            credential
        )
            .setApplicationName("BooxDay")
            .build()
    }

    /**
     * Result of folder operations.
     */
    sealed class FolderResult {
        data class Success(val folderId: String, val wasCreated: Boolean) : FolderResult()
        data class Error(val message: String) : FolderResult()
    }

    /**
     * Ensure the backup folder exists in Google Drive.
     * Creates it if it doesn't exist, or returns existing folder ID.
     *
     * Should be called immediately after sign-in to validate Drive access.
     */
    suspend fun ensureBackupFolder(): FolderResult = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                Log.e(TAG, "Drive service unavailable - not signed in")
                return@withContext FolderResult.Error(uiText(R.string.message_not_signed_in_to_google))
            }
            findOrCreateBackupFolder(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
        } catch (e: Exception) {
            Log.e(TAG, "Error ensuring backup folder: ${e.javaClass.simpleName}")
            FolderResult.Error(e.message ?: uiText(R.string.label_unknown_error))
        }
    }

    /**
     * Check if Drive backup is available (bound Google account with Drive scope).
     */
    fun isAvailable(): Boolean {
        return authManager.hasDriveScope() && authManager.getDriveBackupEmail() != null
    }

    // ========== Upload Operations ==========

    /**
     * Result of upload operation.
     */
    sealed class UploadResult {
        data class Success(val fileId: String, val fileName: String) : UploadResult()
        data class Error(val message: String, val retryable: Boolean = true) : UploadResult()
        /** Not uploaded: the backup was no longer wanted there (another cloud or account chosen meanwhile). */
        object Stopped : UploadResult()
    }

    /**
     * Upload a backup file to Google Drive.
     *
     * @param localFile The local backup file to upload
     * @return UploadResult indicating success or failure
     */
    override suspend fun uploadBackup(localFile: java.io.File, stillWanted: () -> Boolean): UploadResult = withContext(Dispatchers.IO) {
        try {
            // Nov 2026: the cloud or account may have changed while the backup was being made
            if (!stillWanted()) return@withContext UploadResult.Stopped
            val drive = getDriveService()
            if (drive == null) {
                return@withContext UploadResult.Error(uiText(R.string.message_not_signed_in_to_google), retryable = false)
            }

            // Found or made here (Oct 2026): only some setup steps in the backup dialog made the
            // folder, so Backup Now failed with "Backup folder not configured" after the others
            val folderId = when (val folder = findOrCreateBackupFolder(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)) {
                is FolderResult.Success -> folder.folderId
                is FolderResult.Error -> return@withContext UploadResult.Error(folder.message)
            }

            Log.i(TAG, "Uploading backup")

            val uploadMimeType = if (localFile.name.endsWith(".zip", ignoreCase = true)) {
                "application/zip"
            } else {
                "application/json"
            }

            // Create file metadata
            val fileMetadata = File().apply {
                name = localFile.name
                parents = listOf(folderId)
                mimeType = uploadMimeType
                description = uiText(R.string.label_booxday_backup, java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date()))
            }

            // Upload the file (one request: the last moment it can still be called off)
            if (!stillWanted()) return@withContext UploadResult.Stopped
            val mediaContent = FileContent(uploadMimeType, localFile)
            val uploadedFile = drive.files().create(fileMetadata, mediaContent)
                .setFields("id, name, size, createdTime")
                .execute()

            if (uploadedFile?.id != null) {
                Log.i(TAG, "Backup uploaded successfully (${uploadedFile.getSize()} bytes)")
                authManager.setLastBackupTime(System.currentTimeMillis())
                UploadResult.Success(uploadedFile.id, uploadedFile.name)
            } else {
                UploadResult.Error(uiText(R.string.message_upload_returned_no_file_id))
            }
        } catch (e: com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException) {
            Log.e(TAG, "Upload requires re-auth: ${e.javaClass.simpleName}")
            UploadResult.Error(uiText(R.string.message_google_drive_permission_needed_please_sign_in_again), retryable = false)
        } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
            val retryable = e.statusCode >= 500 || e.statusCode == 429
            Log.e(TAG, "Upload HTTP ${e.statusCode} (retryable=$retryable)")
            UploadResult.Error(e.details?.message ?: uiText(R.string.message_drive_error_http, e.statusCode), retryable = retryable)
        } catch (e: Exception) {
            Log.e(TAG, "Upload failed: ${e.javaClass.simpleName}")
            UploadResult.Error(e.message ?: uiText(R.string.message_unknown_upload_error), retryable = true)
        }
    }

    // ========== List Operations ==========

    /**
     * Info about a backup file in Google Drive.
     */
    data class BackupInfo(
        val fileId: String,
        val fileName: String,
        val createdTime: Long,
        val sizeBytes: Long
    )

    /**
     * Result of list operation.
     */
    sealed class ListResult {
        data class Success(val backups: List<BackupInfo>) : ListResult()
        data class Error(val message: String) : ListResult()
    }

    /**
     * List all backup files in the Google Drive backup folder.
     *
     * @return ListResult with available backups sorted by date (newest first)
     */
    override suspend fun listBackups(): ListResult = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext ListResult.Error(uiText(R.string.message_not_signed_in_to_google))
            }
            listBackupsFromDrive(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
        } catch (e: Exception) {
            Log.e(TAG, "List backups failed: ${e.javaClass.simpleName}")
            ListResult.Error(e.message ?: uiText(R.string.message_unknown_error_listing_backups))
        }
    }

    // ========== Download Operations ==========

    /**
     * Result of download operation.
     */
    sealed class DownloadResult {
        data class Success(val content: String) : DownloadResult()
        data class Error(val message: String) : DownloadResult()
    }

    sealed class FileDownloadResult {
        data class Success(val file: java.io.File) : FileDownloadResult()
        data class Error(val message: String) : FileDownloadResult()
    }

    /**
     * Streams a Google Drive backup directly to a temporary file on disk (supports both ZIP archives
     * and legacy JSON backups without buffering the whole payload in RAM: M5(5)).
     * Caller owns deleting the returned file when finished.
     */
    override suspend fun downloadBackupToFile(fileId: String): FileDownloadResult {
        val dir = java.io.File(context.cacheDir, "drive-restore")
        val tempFile = java.io.File(dir, "drive-backup-${java.util.UUID.randomUUID()}.tmp")
        // Nov 2026: a download finished just as the screen closed never reached the caller and
        // stayed in the cache; the caller owns the file only once it has the result
        var handedOver = false
        try {
            return withContext(Dispatchers.IO) {
                try {
                    dir.mkdirs()
                    val drive = getDriveService()
                    if (drive == null) {
                        return@withContext FileDownloadResult.Error(uiText(R.string.message_not_signed_in_to_google))
                    }
                    Log.i(TAG, "Streaming backup download to file")
                    java.io.FileOutputStream(tempFile).buffered().use { out ->
                        drive.files().get(fileId).executeMediaAndDownloadTo(out)
                    }
                    Log.i(TAG, "Downloaded backup file: ${tempFile.length()} bytes")
                    FileDownloadResult.Success(tempFile)
                } catch (e: Exception) {
                    Log.e(TAG, "Streaming download failed: ${e.javaClass.simpleName}")
                    FileDownloadResult.Error(e.message ?: uiText(R.string.message_unknown_download_error))
                }
            }.also { handedOver = it is FileDownloadResult.Success }
        } finally {
            if (!handedOver) tempFile.delete()
        }
    }

    /**
     * Download a backup file from Google Drive.
     *
     * @param fileId The Google Drive file ID of the backup to download
     * @return DownloadResult with the JSON content or error
     */
    suspend fun downloadBackup(fileId: String): DownloadResult = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext DownloadResult.Error(uiText(R.string.message_not_signed_in_to_google))
            }

            Log.i(TAG, "Downloading backup")

            val outputStream = ByteArrayOutputStream()
            drive.files().get(fileId)
                .executeMediaAndDownloadTo(outputStream)

            val content = outputStream.toString(Charsets.UTF_8.name())
            Log.i(TAG, "Downloaded backup: ${content.length} characters")

            DownloadResult.Success(content)
        } catch (e: Exception) {
            Log.e(TAG, "Download failed: ${e.javaClass.simpleName}")
            DownloadResult.Error(e.message ?: uiText(R.string.message_unknown_download_error))
        }
    }

    /**
     * Delete a backup file from Google Drive.
     *
     * @param fileId The Google Drive file ID to delete
     * @return true if deletion succeeded
     */
    suspend fun deleteBackup(fileId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                Log.e(TAG, "Delete failed: Not signed in")
                return@withContext false
            }

            drive.files().delete(fileId).execute()
            Log.i(TAG, "Deleted backup")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Delete failed: ${e.javaClass.simpleName}")
            false
        }
    }

    // ========== Smart Restore Detection (Phase 0) ==========

    /**
     * Summary of existing backups for UI display.
     * Used when detecting state for new device restore flow.
     */
    data class ExistingBackupSummary(
        val newestBackupDate: Long,
        val totalBackupCount: Int,
        val newestBackupType: BackupType,
        val memoPageCount: Int?,
        val taskCount: Int?,
        val ocrPageCount: Int?
    )

    /**
     * Check if any backup files exist without downloading them.
     * Used for quick state detection on dialog open.
     * Searches directly by folder name to work even without stored folder ID.
     */
    suspend fun hasExistingBackups(): Boolean = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                Log.d(TAG, "hasExistingBackups: Not signed in")
                return@withContext false
            }

            val folderIds = findAllReadableBackupFolders(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
            if (folderIds.isEmpty()) {
                Log.d(TAG, "hasExistingBackups: No backup folder found")
                return@withContext false
            }

            // Quick check across BooxDay/Backup and legacy "BooxDay Backups"
            val hasBackups = folderIds.any { folderId ->
                val query = "'$folderId' in parents and trashed=false"
                val result = drive.files().list()
                    .setQ(query)
                    .setSpaces("drive")
                    .setFields("files(id)")
                    .setPageSize(1)
                    .execute()
                !result.files.isNullOrEmpty()
            }
            Log.i(TAG, "hasExistingBackups: $hasBackups")
            hasBackups
        } catch (e: Exception) {
            Log.e(TAG, "hasExistingBackups check failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Get summary of existing backups for UI display.
     * Downloads only metadata files, not full backups.
     * Returns null if no backups exist or not signed in.
     */
    suspend fun getExistingBackupSummary(): ExistingBackupSummary? = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext null
            }

            val folderIds = findAllReadableBackupFolders(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
            if (folderIds.isEmpty()) {
                return@withContext null
            }

            val allFullMetaFiles = mutableListOf<File>()
            val allJsonOrZipFiles = mutableListOf<File>()
            for (folderId in folderIds) {
                allFullMetaFiles += listAllFiles(
                    drive = drive,
                    query = "'$folderId' in parents and name contains '_meta.json' and trashed=false",
                    fields = "files(id, name, createdTime, size)",
                    orderBy = "createdTime desc",
                    pageSize = 100
                )
                allJsonOrZipFiles += listAllFiles(
                    drive = drive,
                    query = "'$folderId' in parents and (mimeType='application/zip' or mimeType='application/json') and not name contains '_meta.json' and trashed=false",
                    fields = "files(id, name, createdTime, size)",
                    orderBy = "createdTime desc",
                    pageSize = 100
                )
            }

            val newestFullBackup = allFullMetaFiles.maxByOrNull { it.createdTime?.value ?: 0L }
            val newestJsonBackup = allJsonOrZipFiles.maxByOrNull { it.createdTime?.value ?: 0L }
            val jsonBackupCount = allJsonOrZipFiles.distinctBy { it.id }.size
            val fullBackupCount = allFullMetaFiles.distinctBy { it.id }.size

            // No backups at all
            if (newestFullBackup == null && newestJsonBackup == null) {
                return@withContext null
            }

            // Determine newest backup
            val fullBackupTime = newestFullBackup?.createdTime?.value ?: 0L
            val jsonBackupTime = newestJsonBackup?.createdTime?.value ?: 0L

            val isFullBackupNewer = fullBackupTime >= jsonBackupTime && newestFullBackup != null
            val newestBackupDate = if (isFullBackupNewer) fullBackupTime else jsonBackupTime
            val newestBackupType = if (isFullBackupNewer) BackupType.FULL_DATABASE else BackupType.JSON

            // Try to parse metadata from full backup if it's the newest
            var memoPageCount: Int? = null
            var taskCount: Int? = null
            var ocrPageCount: Int? = null

            if (isFullBackupNewer && newestFullBackup != null) {
                try {
                    val outputStream = ByteArrayOutputStream()
                    drive.files().get(newestFullBackup.id)
                        .executeMediaAndDownloadTo(outputStream)
                    val metadataJson = outputStream.toString(Charsets.UTF_8.name())
                    val metadata = kotlinx.serialization.json.Json {
                        ignoreUnknownKeys = true
                    }.decodeFromString<FullDatabaseBackupMetadata>(metadataJson)

                    memoPageCount = metadata.tableCounts["Page"]
                    taskCount = metadata.tableCounts["Task"]
                    ocrPageCount = metadata.ocrPagesIndexed
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse full backup metadata: ${e.javaClass.simpleName}")
                }
            }

            ExistingBackupSummary(
                newestBackupDate = newestBackupDate,
                totalBackupCount = jsonBackupCount + fullBackupCount,
                newestBackupType = newestBackupType,
                memoPageCount = memoPageCount,
                taskCount = taskCount,
                ocrPageCount = ocrPageCount
            )
        } catch (e: Exception) {
            Log.e(TAG, "getExistingBackupSummary failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Delete ALL backup files (JSON and Full Database).
     * Called before enabling new backup when user confirms overwrite.
     *
     * @return Result with count of files deleted, or error
     */
    suspend fun deleteAllBackups(): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext Result.failure(Exception("Not signed in to Google"))
            }

            val folderIds = findAllReadableBackupFolders(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
            if (folderIds.isEmpty()) {
                return@withContext Result.success(0)
            }

            Log.i(TAG, "Deleting all backups across ${folderIds.size} backup folder(s)")

            val files = folderIds.flatMap { folderId ->
                listAllFiles(
                    drive = drive,
                    query = "'$folderId' in parents and trashed=false",
                    fields = "files(id, name)",
                    pageSize = 100
                )
            }.distinctBy { it.id }
            var deletedCount = 0

            for (file in files) {
                try {
                    drive.files().delete(file.id).execute()
                    deletedCount++
                    Log.d(TAG, "Deleted backup file: ${file.name}")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to delete backup: ${e.javaClass.simpleName}")
                }
            }

            Log.i(TAG, "Deleted $deletedCount of ${files.size} backup files")
            Result.success(deletedCount)
        } catch (e: Exception) {
            Log.e(TAG, "deleteAllBackups failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    // ========== Full Database Backup Operations (Phase 2) ==========

    /**
     * Info about a full database backup in Google Drive.
     */
    data class FullBackupInfo(
        val databaseFileId: String,
        val metadataFileId: String,
        val fileName: String,
        val createdTime: Long,
        val databaseSizeBytes: Long,
        val metadata: FullDatabaseBackupMetadata?
    )

    /**
     * Result of full backup upload operation.
     */
    sealed class FullUploadResult {
        data class Success(
            val databaseFileId: String,
            val metadataFileId: String,
            val fileName: String
        ) : FullUploadResult()
        data class Error(val message: String) : FullUploadResult()
    }

    /**
     * Upload both database and metadata files for a full backup.
     *
     * @param databaseFile The SQLite database file
     * @param metadataFile The JSON metadata file
     * @return FullUploadResult indicating success or failure
     */
    suspend fun uploadFullBackup(
        databaseFile: java.io.File,
        metadataFile: java.io.File
    ): FullUploadResult = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext FullUploadResult.Error(uiText(R.string.message_not_signed_in_to_google))
            }

            val folderId = when (val folder = findOrCreateBackupFolder(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)) {
                is FolderResult.Success -> folder.folderId
                is FolderResult.Error -> return@withContext FullUploadResult.Error(folder.message)
            }

            Log.i(TAG, "Uploading full backup")

            // Upload database file
            val dbMetadata = File().apply {
                name = databaseFile.name
                parents = listOf(folderId)
                mimeType = MIME_TYPE_SQLITE
                description = uiText(R.string.message_booxday_full_database_backup)
            }
            val dbMediaContent = FileContent(MIME_TYPE_SQLITE, databaseFile)
            val uploadedDb = drive.files().create(dbMetadata, dbMediaContent)
                .setFields("id, name, size, createdTime")
                .execute()

            if (uploadedDb?.id == null) {
                return@withContext FullUploadResult.Error(uiText(R.string.message_database_upload_returned_no_file_id))
            }

            // Upload metadata file
            val metaMetadata = File().apply {
                name = metadataFile.name
                parents = listOf(folderId)
                mimeType = "application/json"
                description = uiText(R.string.message_booxday_full_backup_metadata)
            }
            val metaMediaContent = FileContent("application/json", metadataFile)
            val uploadedMeta = drive.files().create(metaMetadata, metaMediaContent)
                .setFields("id, name, size, createdTime")
                .execute()

            if (uploadedMeta?.id == null) {
                // Cleanup: delete the database file if metadata upload failed
                try { drive.files().delete(uploadedDb.id).execute() } catch (_: Exception) {}
                return@withContext FullUploadResult.Error(uiText(R.string.message_metadata_upload_returned_no_file_id))
            }

            Log.i(TAG, "Full backup uploaded (${uploadedDb.getSize()} bytes)")
            authManager.setLastBackupTime(System.currentTimeMillis())

            FullUploadResult.Success(
                databaseFileId = uploadedDb.id,
                metadataFileId = uploadedMeta.id,
                fileName = databaseFile.name.removeSuffix("_db.sqlite3")
            )
        } catch (e: Exception) {
            Log.e(TAG, "Full backup upload failed: ${e.javaClass.simpleName}")
            FullUploadResult.Error(e.message ?: uiText(R.string.message_unknown_upload_error))
        }
    }

    /**
     * List all full database backups.
     * Finds _meta.json files and matches them with corresponding _db.sqlite3 files.
     *
     * @return Result with list of full backups sorted by date (newest first)
     */
    suspend fun listFullBackups(): Result<List<FullBackupInfo>> = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext Result.failure(Exception("Not signed in to Google"))
            }

            val folderIds = findAllReadableBackupFolders(drive, authManager.getBackupFolderId(), authManager::setBackupFolderId)
            if (folderIds.isEmpty()) {
                return@withContext Result.success(emptyList())
            }

            val metaFiles = folderIds.flatMap { folderId ->
                listAllFiles(
                    drive = drive,
                    query = "'$folderId' in parents and name contains '_meta.json' and trashed=false",
                    fields = "files(id, name, createdTime, size)",
                    orderBy = "createdTime desc",
                    pageSize = 100
                )
            }.distinctBy { it.id }.sortedByDescending { it.createdTime?.value ?: 0L }

            val dbFileList = folderIds.flatMap { folderId ->
                listAllFiles(
                    drive = drive,
                    query = "'$folderId' in parents and name contains '_db.sqlite3' and trashed=false",
                    fields = "files(id, name, createdTime, size)",
                    pageSize = 100
                )
            }.distinctBy { it.id }

            // Map database files by their base name
            val dbFiles = dbFileList.associateBy { file ->
                file.name.removeSuffix("_db.sqlite3")
            }

            // Match metadata files with database files
            val fullBackups = metaFiles.mapNotNull { metaFile ->
                try {
                    val baseName = metaFile.name.removeSuffix("_meta.json")
                    val dbFile = dbFiles[baseName]

                    if (dbFile == null) {
                        Log.w(TAG, "No matching database file")
                        return@mapNotNull null
                    }

                    // Try to download and parse metadata
                    val metadata = try {
                        val outputStream = ByteArrayOutputStream()
                        drive.files().get(metaFile.id)
                            .executeMediaAndDownloadTo(outputStream)
                        val metadataJson = outputStream.toString(Charsets.UTF_8.name())
                        kotlinx.serialization.json.Json {
                            ignoreUnknownKeys = true
                        }.decodeFromString<FullDatabaseBackupMetadata>(metadataJson)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to parse metadata: ${e.javaClass.simpleName}")
                        null
                    }

                    FullBackupInfo(
                        databaseFileId = dbFile.id,
                        metadataFileId = metaFile.id,
                        fileName = baseName,
                        createdTime = metaFile.createdTime?.value ?: 0L,
                        databaseSizeBytes = dbFile.getSize() ?: 0L,
                        metadata = metadata
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Skipping invalid full backup")
                    null
                }
            }

            Log.i(TAG, "Found ${fullBackups.size} full backup(s)")
            Result.success(fullBackups)
        } catch (e: Exception) {
            Log.e(TAG, "List full backups failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    /**
     * Download both database and metadata files for a full backup.
     *
     * @param backup The full backup info
     * @param downloadDir Directory to save downloaded files
     * @return Result with Pair of (databaseFile, metadataFile)
     */
    suspend fun downloadFullBackup(
        backup: FullBackupInfo,
        downloadDir: java.io.File
    ): Result<Pair<java.io.File, java.io.File>> = withContext(Dispatchers.IO) {
        try {
            val drive = getDriveService()
            if (drive == null) {
                return@withContext Result.failure(Exception("Not signed in to Google"))
            }

            Log.i(TAG, "Downloading full backup")

            // Download database file
            val dbFile = java.io.File(downloadDir, "${backup.fileName}_db.sqlite3")
            val dbOutputStream = java.io.FileOutputStream(dbFile)
            drive.files().get(backup.databaseFileId)
                .executeMediaAndDownloadTo(dbOutputStream)
            dbOutputStream.close()
            Log.i(TAG, "Downloaded database: ${dbFile.length()} bytes")

            // Download metadata file
            val metaFile = java.io.File(downloadDir, "${backup.fileName}_meta.json")
            val metaOutputStream = java.io.FileOutputStream(metaFile)
            drive.files().get(backup.metadataFileId)
                .executeMediaAndDownloadTo(metaOutputStream)
            metaOutputStream.close()
            Log.i(TAG, "Downloaded metadata: ${metaFile.length()} bytes")

            Result.success(Pair(dbFile, metaFile))
        } catch (e: Exception) {
            Log.e(TAG, "Full backup download failed: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "DriveBackupService"
        private const val LEGACY_BACKUP_FOLDER_NAME = DriveFolderRoles.LEGACY_BACKUP_NAME
        private const val ROOT_FOLDER_NAME = DriveFolderRoles.ROOT_NAME
        private const val BACKUP_SUBFOLDER_NAME = DriveFolderRoles.BACKUP_NAME
        private const val FOLDER_MIME_TYPE = DriveFolderRoles.FOLDER_MIME_TYPE
        private const val MIME_TYPE_SQLITE = "application/x-sqlite3"

        /**
         * Lists every matching Drive file across all pages via `nextPageToken`.
         */
        internal fun listAllFiles(
            drive: Drive,
            query: String,
            fields: String,
            orderBy: String? = null,
            pageSize: Int = 100
        ): List<File> {
            val all = mutableListOf<File>()
            val pagedFields = if ("nextPageToken" in fields) fields else "nextPageToken, $fields"
            var pageToken: String? = null
            do {
                val request = drive.files().list()
                    .setQ(query)
                    .setSpaces("drive")
                    .setFields(pagedFields)
                    .setPageSize(pageSize)
                if (orderBy != null) request.setOrderBy(orderBy)
                if (pageToken != null) request.setPageToken(pageToken)
                val response = request.execute()
                response.files?.let { all.addAll(it) }
                pageToken = response.nextPageToken?.takeIf { it.isNotEmpty() }
            } while (pageToken != null)
            return all
        }

        /**
         * Dual-reads backups from BOTH the unified `BooxDay/Backup/` folder and the legacy
         * `"BooxDay Backups"` folder so existing users never lose visibility of older backups (D1).
         */
        internal fun listBackupsFromDrive(
            drive: Drive,
            storedFolderId: String?,
            saveFolderId: (String?) -> Unit
        ): ListResult {
            val folderIds = findAllReadableBackupFolders(drive, storedFolderId, saveFolderId)
            if (folderIds.isEmpty()) return ListResult.Success(emptyList())

            val seenIds = HashSet<String>()
            val backups = mutableListOf<BackupInfo>()
            for (folderId in folderIds) {
                val query = "'$folderId' in parents and (mimeType='application/zip' or mimeType='application/json') and trashed=false"
                val listedFiles = listAllFiles(
                    drive = drive,
                    query = query,
                    fields = "files(id, name, createdTime, size)",
                    orderBy = "createdTime desc",
                    pageSize = 100
                )
                for (file in listedFiles) {
                    val fileId = file.id ?: continue
                    if (!seenIds.add(fileId)) continue
                    val fileName = file.name ?: continue
                    if (fileName.endsWith("_meta.json", ignoreCase = true)) continue
                    backups += BackupInfo(
                        fileId = fileId,
                        fileName = fileName,
                        createdTime = file.createdTime?.value ?: 0L,
                        sizeBytes = file.getSize() ?: 0L
                    )
                }
            }
            backups.sortByDescending { it.createdTime }
            Log.i(TAG, "Found ${backups.size} backup(s) across ${folderIds.size} folder(s)")
            return ListResult.Success(backups)
        }

        /**
         * Returns all non-trashed backup folders visible to BooxDay: the unified `BooxDay/Backup/`
         * folder plus any legacy `"BooxDay Backups"` folder. Never creates folders.
         */
        internal fun findAllReadableBackupFolders(
            drive: Drive,
            storedFolderId: String?,
            saveFolderId: (String?) -> Unit
        ): List<String> {
            val result = LinkedHashSet<String>()
            findBackupFolder(drive, storedFolderId, saveFolderId)?.let { result += it }
            findLegacyBackupFolder(drive)?.let { result += it }
            return result.toList()
        }

        /**
         * The backup folder for writing new backups (`BooxDay/Backup/`, tagged `booxdayRole=backup`),
         * created under `BooxDay/` (`booxdayRole=root`) if absent. Saves what it uses through [saveFolderId].
         */
        internal fun findOrCreateBackupFolder(
            drive: Drive,
            storedFolderId: String?,
            saveFolderId: (String?) -> Unit
        ): FolderResult {
            findTaggedOrValidBackupFolder(drive, storedFolderId, saveFolderId)?.let {
                return FolderResult.Success(it, wasCreated = false)
            }
            val newFolderId = createUnifiedBackupFolder(drive)
                ?: return FolderResult.Error(uiText(R.string.message_failed_to_create_backup_folder))
            Log.i(TAG, "Created new BooxDay/Backup folder")
            saveFolderId(newFolderId)
            return FolderResult.Success(newFolderId, wasCreated = true)
        }

        /**
         * The saved backup folder if Drive still has it, else the tagged `BooxDay/Backup` folder,
         * else legacy `"BooxDay Backups"`, else null. Never creates a folder.
         */
        internal fun findBackupFolder(
            drive: Drive,
            storedFolderId: String?,
            saveFolderId: (String?) -> Unit
        ): String? {
            findTaggedOrValidBackupFolder(drive, storedFolderId, saveFolderId)?.let { return it }
            val legacyId = findLegacyBackupFolder(drive) ?: return null
            Log.i(TAG, "Found legacy backup folder")
            saveFolderId(legacyId)
            return legacyId
        }

        private fun findTaggedOrValidBackupFolder(
            drive: Drive,
            storedFolderId: String?,
            saveFolderId: (String?) -> Unit
        ): String? {
            if (storedFolderId != null) {
                val verified = verifyFolder(drive, storedFolderId)
                if (verified != null && verified.trashed != true) {
                    val isLegacyOnly = verified.name == LEGACY_BACKUP_FOLDER_NAME &&
                        verified.appProperties?.get(DriveFolderRoles.KEY_ROLE) != DriveFolderRoles.ROLE_BACKUP
                    if (!isLegacyOnly) {
                        Log.i(TAG, "Using existing backup folder")
                        return storedFolderId
                    }
                } else {
                    Log.w(TAG, "Stored folder ID no longer valid, looking for the folder again")
                    saveFolderId(null)
                }
            }

            val taggedBackupId = findTaggedFolder(drive, DriveFolderRoles.ROLE_BACKUP) ?: return null
            Log.i(TAG, "Found unified BooxDay/Backup folder")
            saveFolderId(taggedBackupId)
            return taggedBackupId
        }

        /**
         * Returns the Drive file metadata if present, or null on 404. Other errors are thrown.
         */
        private fun verifyFolder(drive: Drive, folderId: String): File? {
            return try {
                drive.files().get(folderId)
                    .setFields("id, name, trashed, appProperties")
                    .execute()
            } catch (e: GoogleJsonResponseException) {
                if (e.statusCode != 404) throw e
                Log.w(TAG, "Folder verification failed: ${e.javaClass.simpleName}")
                null
            }
        }

        private fun findTaggedFolder(drive: Drive, role: String): String? {
            val safeRole = DriveFolderRoles.escapeQueryLiteral(role)
            val query = "mimeType='$FOLDER_MIME_TYPE' and " +
                "appProperties has { key='${DriveFolderRoles.KEY_ROLE}' and value='$safeRole' } and trashed=false"
            val result = drive.files().list()
                .setQ(query)
                .setSpaces("drive")
                .setFields("files(id, name, createdTime)")
                .setPageSize(10)
                .execute()
            return result.files
                ?.sortedWith(compareBy<File>({ it.createdTime?.value ?: Long.MAX_VALUE }, { it.id.orEmpty() }))
                ?.firstOrNull()?.id
        }

        private fun findLegacyBackupFolder(drive: Drive): String? {
            val query = "mimeType='$FOLDER_MIME_TYPE' and name='$LEGACY_BACKUP_FOLDER_NAME' and trashed=false"
            val result = drive.files().list()
                .setQ(query)
                .setSpaces("drive")
                .setFields("files(id, name)")
                .setPageSize(1)
                .execute()
            return result.files?.firstOrNull()?.id
        }

        /**
         * Creates `My Drive/BooxDay/Backup/` (sharing `BooxDay/` root tagged `booxdayRole=root` with Sync).
         */
        private fun createUnifiedBackupFolder(drive: Drive): String? {
            return try {
                val rootId = findTaggedFolder(drive, DriveFolderRoles.ROLE_ROOT) ?: run {
                    val rootMeta = File().apply {
                        name = ROOT_FOLDER_NAME
                        mimeType = FOLDER_MIME_TYPE
                        appProperties = mapOf(DriveFolderRoles.KEY_ROLE to DriveFolderRoles.ROLE_ROOT)
                    }
                    drive.files().create(rootMeta).setFields("id").execute()?.id
                } ?: return null

                val backupMeta = File().apply {
                    name = BACKUP_SUBFOLDER_NAME
                    mimeType = FOLDER_MIME_TYPE
                    parents = listOf(rootId)
                    description = uiText(R.string.message_backup_folder_for_booxday_app_data)
                    appProperties = mapOf(DriveFolderRoles.KEY_ROLE to DriveFolderRoles.ROLE_BACKUP)
                }
                drive.files().create(backupMeta).setFields("id").execute()?.id
            } catch (e: Exception) {
                Log.e(TAG, "Error creating BooxDay/Backup folder: ${e.javaClass.simpleName}")
                null
            }
        }
    }
}
