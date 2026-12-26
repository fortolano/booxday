package com.boox.day.sync

import android.content.Context
import android.net.Uri
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Service for local backup operations using Storage Access Framework (SAF).
 *
 * Handles:
 * - Generating backup file names with timestamps
 * - Writing backup JSON to user-selected URI
 * - Reading backup JSON from user-selected URI
 * - Preview before restore
 *
 * Backup files are streamed in both directions (never read into one String), so large
 * handwriting histories don't run the app out of memory.
 */
class LocalBackupService(private val context: Context) {

    companion object {
        private const val TAG = "LocalBackupService"
        private const val BACKUP_FILE_PREFIX = "booxday_backup_"
        private const val BACKUP_FILE_EXTENSION = ".zip"
    }

    /**
     * Result of save operation.
     */
    sealed class SaveResult {
        data class Success(
            val fileName: String,
            val bytesWritten: Long,
            val metadata: BackupMetadata,
            val warnings: List<String> = emptyList()
        ) : SaveResult()
        data class Error(val message: String) : SaveResult()
    }

    /**
     * Result of preview operation.
     */
    sealed class PreviewResult {
        data class Success(val preview: ImportService.BackupPreview) : PreviewResult()
        data class Error(val message: String) : PreviewResult()
    }

    /**
     * Result of restore operation.
     */
    sealed class RestoreResult {
        data class Success(val result: ImportService.ImportResult.Success) : RestoreResult()
        data class Error(val message: String) : RestoreResult()
    }

    /**
     * Generate a backup file name with timestamp.
     * Format: booxday_backup_2026-01-20_153045.json
     */
    fun generateBackupFileName(): String {
        val timestamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        return "$BACKUP_FILE_PREFIX$timestamp$BACKUP_FILE_EXTENSION"
    }

    /**
     * Create a backup and save it to the provided URI.
     *
     * @param uri The SAF URI selected by the user
     * @return SaveResult indicating success or failure
     */
    suspend fun saveBackupToUri(uri: Uri): SaveResult = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Creating backup in the picked folder")

            // Create the backup file using ExportService, then copy it to the chosen location
            val exportService = ExportService(context)
            when (val exportResult = exportService.createBackup()) {
                is ExportService.ExportResult.Success -> {
                    try {
                        val bytesWritten = context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                            exportResult.backupFile.inputStream().use { it.copyTo(outputStream) }
                        } ?: throw Exception("Failed to open output stream for URI")

                        Log.i(TAG, "Backup saved successfully: $bytesWritten bytes")

                        SaveResult.Success(
                            fileName = uri.lastPathSegment ?: generateBackupFileName(),
                            bytesWritten = bytesWritten,
                            metadata = exportResult.metadata,
                            warnings = exportResult.warnings
                        )
                    } finally {
                        exportResult.backupFile.delete()
                    }
                }
                is ExportService.ExportResult.Error -> {
                    Log.e(TAG, "Export failed")
                    SaveResult.Error(exportResult.message)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save backup to URI: ${e.javaClass.simpleName}")
            SaveResult.Error(e.message ?: uiText(R.string.message_unknown_error_while_saving_backup))
        }
    }

    /**
     * Preview a backup file from the provided URI without restoring.
     *
     * @param uri The SAF URI selected by the user
     * @return PreviewResult with backup contents summary
     */
    suspend fun previewBackupFromUri(uri: Uri): PreviewResult = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Previewing a picked backup file")
            preview { openUri(uri) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to preview backup from URI: ${e.javaClass.simpleName}")
            PreviewResult.Error(e.message ?: uiText(R.string.message_unknown_error_while_reading_backup))
        }
    }

    /**
     * Restore a backup from the provided URI.
     *
     * @param uri The SAF URI selected by the user
     * @param clearExisting If true, clears the tables the backup covers before restore (default: true)
     * @return RestoreResult indicating success or failure
     */
    suspend fun restoreBackupFromUri(
        uri: Uri,
        clearExisting: Boolean = true
    ): RestoreResult = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Restoring a picked backup file")
            restore(clearExisting) { openUri(uri) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore backup from URI: ${e.javaClass.simpleName}")
            RestoreResult.Error(e.message ?: uiText(R.string.message_unknown_error_while_restoring_backup))
        }
    }

    /**
     * Preview a backup from a local file without restoring.
     */
    suspend fun previewBackupFromFile(file: File): PreviewResult = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Previewing backup from file")
            preview { file.inputStream() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to preview backup from file: ${e.javaClass.simpleName}")
            PreviewResult.Error(e.message ?: uiText(R.string.message_unknown_error_while_reading_backup))
        }
    }

    /**
     * Restore a backup from a local file.
     */
    suspend fun restoreBackupFromFile(
        file: File,
        clearExisting: Boolean = true
    ): RestoreResult = withContext(Dispatchers.IO) {
        try {
            Log.i(TAG, "Restoring backup from file")
            restore(clearExisting) { file.inputStream() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore backup from file: ${e.javaClass.simpleName}")
            RestoreResult.Error(e.message ?: uiText(R.string.message_unknown_error_while_restoring_backup))
        }
    }

    private fun openUri(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw Exception("Failed to open input stream for URI")

    private suspend fun preview(source: () -> InputStream): PreviewResult =
        ImportService(context).previewBackup(source).fold(
            onSuccess = { preview ->
                Log.i(TAG, "Preview successful: ${preview.eventCount} events, ${preview.taskCount} tasks")
                PreviewResult.Success(preview)
            },
            onFailure = { error ->
                Log.e(TAG, "Preview failed")
                PreviewResult.Error(error.message ?: uiText(R.string.message_failed_to_parse_backup_file))
            }
        )

    private suspend fun restore(clearExisting: Boolean, source: () -> InputStream): RestoreResult =
        when (val importResult = ImportService(context).restoreBackup(source, clearExisting)) {
            is ImportService.ImportResult.Success -> {
                Log.i(TAG, "Restore successful: ${importResult.eventsRestored} events, ${importResult.tasksRestored} tasks")
                RestoreResult.Success(importResult)
            }
            is ImportService.ImportResult.Error -> {
                Log.e(TAG, "Restore failed")
                RestoreResult.Error(importResult.message)
            }
        }

    /**
     * Get the file size of a backup at the given URI.
     *
     * @param uri The SAF URI to check
     * @return File size in bytes, or -1 if unknown
     */
    fun getBackupFileSize(uri: Uri): Long {
        return try {
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                inputStream.available().toLong()
            } ?: -1L
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get file size for URI: ${e.javaClass.simpleName}")
            -1L
        }
    }
}
