package com.boox.day.devicesync

import android.content.Context
import com.boox.day.diagnostics.Log
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.SyncBlobState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.SyncTransportException
import java.io.File
import java.time.LocalDate

data class BlobSyncStats(
    val uploadedCount: Int = 0,
    val dedupSkippedCount: Int = 0,
    val downloadedCount: Int = 0,
    val failedCount: Int = 0,
    val payloadTooLargeCount: Int = 0
)

/**
 * Content-addressed media blob uploader & verified downloader (`Sync/blobs/<sha256>.bin`, §4.2, §12 Phase 5).
 *
 * - Upload deduplication: checks `transport.blobExists(sha256)` before uploading, so reusing the same
 *   background template or pasted image across 20 pages uploads it exactly ONCE.
 * - Verified downloads: streams into `.tmp`, verifies exact SHA-256 match against `blob.sha256`,
 *   then atomically renames into `filesDir/booxdaydb/<localPath>` (rejecting path traversal).
 * - Priority ordering: downloads media referenced by active/recent (±7 day) pages before older archive media.
 */
class BlobManager(
    private val context: Context,
    private val db: AppDatabase,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val mediaRoot: File
        get() = File(context.filesDir, "booxdaydb").apply { mkdirs() }

    suspend fun uploadPendingBlobs(transport: SyncTransport): BlobSyncStats {
        val syncDao = db.deviceSyncDao()
        val pending = syncDao.getPendingUploadBlobs()
        var uploaded = 0
        var dedupSkipped = 0
        var failed = 0
        var tooLarge = 0

        for (blob in pending) {
            val file = resolveSafeLocalFile(blob.localPath)
            if (file == null || !file.isFile || !file.canRead()) {
                failed++
                continue
            }
            try {
                if (transport.blobExists(blob.sha256)) {
                    syncDao.markBlobUploaded(blob.sha256, uploaded = true, verifiedAt = clock())
                    dedupSkipped++
                    continue
                }
                transport.uploadBlob(blob.sha256, file)
                syncDao.markBlobUploaded(blob.sha256, uploaded = true, verifiedAt = clock())
                uploaded++
            } catch (e: SyncTransportException.PayloadTooLarge) {
                Log.w(TAG, "Blob skipped (HTTP 413 too large): kind=${blob.kind} bytes=${file.length()}")
                tooLarge++
                failed++
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Blob upload failed: ${e.javaClass.simpleName}")
                failed++
                // No network, sign-in gone or the cloud asking to slow down: the next file would fail
                // the same way after the same long wait. Stop; the next cycle carries on.
                if (stopsTheRun(e)) break
            }
        }
        return BlobSyncStats(
            uploadedCount = uploaded,
            dedupSkippedCount = dedupSkipped,
            failedCount = failed,
            payloadTooLargeCount = tooLarge
        )
    }

    suspend fun downloadMissingBlobs(
        transport: SyncTransport,
        priorityWindowDays: Long = 7L
    ): BlobSyncStats {
        val syncDao = db.deviceSyncDao()
        val allBlobs = syncDao.getAllBlobStates()
        val missing = allBlobs.filter { blob ->
            val target = resolveSafeLocalFile(blob.localPath)
            target != null && (blob.verifiedAt == 0L || !target.isFile || target.length() == 0L)
        }
        if (missing.isEmpty()) return BlobSyncStats()

        // Prioritize images/backgrounds referenced by recent (±7 day) memo pages first
        val recentPaths = findRecentMediaLocalPaths(priorityWindowDays)
        val ordered = missing.sortedBy { if (it.localPath in recentPaths) 0 else 1 }

        var downloaded = 0
        var failed = 0
        val now = clock()
        for (blob in ordered) {
            // A file the cloud doesn't have (yet) is asked for again later, not on every cycle.
            val missedAt = notInCloudAt[blob.sha256]
            if (missedAt != null && (now - missedAt) in 0 until RETRY_MISSING_AFTER_MS) continue
            val dest = resolveSafeLocalFile(blob.localPath) ?: continue
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.sync.tmp")
            try {
                transport.downloadBlob(blob.sha256, tmp)
                val actualSha = DeviceSyncScanner.sha256File(tmp)
                if (!actualSha.equals(blob.sha256, ignoreCase = true)) {
                    Log.w(TAG, "Downloaded blob SHA-256 mismatch; discarding corrupt temp file")
                    tmp.delete()
                    failed++
                    continue
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                syncDao.upsertBlobState(
                    blob.copy(
                        sizeBytes = dest.length(),
                        uploaded = true,
                        verifiedAt = clock()
                    )
                )
                notInCloudAt.remove(blob.sha256)
                downloaded++
            } catch (e: kotlinx.coroutines.CancellationException) {
                tmp.delete()
                throw e
            } catch (e: Exception) {
                tmp.delete()
                Log.w(TAG, "Blob download failed: ${e.javaClass.simpleName}")
                failed++
                if (e is SyncTransportException.ServerError && e.statusCode == 404) {
                    notInCloudAt[blob.sha256] = now
                }
                if (stopsTheRun(e)) break
            }
        }
        return BlobSyncStats(downloadedCount = downloaded, failedCount = failed)
    }

    /** Resolves `images/...` or `backgrounds/...` strictly inside `filesDir/booxdaydb/` (rejecting traversal). */
    internal fun resolveSafeLocalFile(relativePath: String): File? {
        if (relativePath.isBlank() || relativePath.startsWith("/") || relativePath.contains("..")) return null
        val rootCanonical = mediaRoot.canonicalFile
        val candidate = File(rootCanonical, relativePath).canonicalFile
        val prefix = rootCanonical.path + File.separator
        return if (candidate.path.startsWith(prefix)) candidate else null
    }

    private fun findRecentMediaLocalPaths(windowDays: Long): Set<String> {
        val today = LocalDate.now()
        val minDay = today.minusDays(windowDays).toString()
        val maxDay = today.plusDays(windowDays).toString()
        val recentPageIds = db.dayPageDao().getAllDayPages()
            .filter { it.date in minDay..maxDay }
            .flatMapTo(HashSet()) { it.pageIds }
        if (recentPageIds.isEmpty()) return emptySet()

        val paths = HashSet<String>()
        val rootPrefix = mediaRoot.canonicalPath + File.separator
        for (img in db.ImageDao().getAllImages()) {
            if (img.pageId !in recentPageIds) continue
            val uri = img.uri ?: continue
            val rawPath = if (uri.startsWith("file://")) uri.removePrefix("file://") else uri
            val canon = runCatching { File(rawPath).canonicalPath }.getOrNull() ?: continue
            if (canon.startsWith(rootPrefix)) {
                paths += canon.removePrefix(rootPrefix).replace('\\', '/')
            }
        }
        for (page in db.pageDao().getByIds(recentPageIds.toList())) {
            val canon = runCatching { File(page.background).canonicalPath }.getOrNull() ?: continue
            if (canon.startsWith(rootPrefix)) {
                paths += canon.removePrefix(rootPrefix).replace('\\', '/')
            }
        }
        return paths
    }

    private fun stopsTheRun(e: Exception): Boolean =
        e is SyncTransportException.Offline ||
            e is SyncTransportException.AuthExpired ||
            e is SyncTransportException.RateLimited ||
            e is SyncTransportException.TrashedRoot

    companion object {
        private const val TAG = "BlobManager"
        private const val RETRY_MISSING_AFTER_MS = 10 * 60_000L
        private val notInCloudAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }
}
