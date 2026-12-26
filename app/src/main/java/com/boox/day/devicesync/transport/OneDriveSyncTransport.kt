package com.boox.day.devicesync.transport

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.devicesync.SyncBatchCodec
import com.boox.day.devicesync.SyncManifest
import com.boox.day.devicesync.SyncProviderId
import com.boox.day.sync.OneDriveBackupService
import com.boox.day.sync.microsoft.GraphException
import com.boox.day.sync.microsoft.MicrosoftGraph
import com.boox.day.sync.microsoft.MicrosoftScopes
import com.boox.day.sync.outlook.OutlookAuthManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.URLEncoder
import kotlin.math.min

/**
 * Personal OneDrive Multi-Device Sync transport (`Files.ReadWrite.AppFolder`, `Apps/BooxDay/Sync/`, §6.3).
 *
 * - Reuses `MicrosoftGraph` (`MicrosoftScopes.BACKUP` = `User.Read` + `Files.ReadWrite.AppFolder`).
 * - Explicitly detects Work/School (`organizations`) accounts that do not support `/special/approot`
 *   and returns `SyncRootState.UnsupportedAccount` with actionable guidance.
 * - Uses single-shot `PUT` for `< 4 MiB` payloads (manifests, descriptors, op batches, small blobs)
 *   and 5 MiB resumable upload sessions (`createUploadSession`) for `>= 4 MiB` blobs/snapshots.
 * - Full `@odata.nextLink` pagination on every directory listing.
 */
internal class OneDriveSyncTransport(
    private val graphProvider: () -> MicrosoftGraph?,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val pieceSize: Int = OneDriveBackupService.PIECE_SIZE,
    private val simplePutLimitBytes: Long = SIMPLE_PUT_LIMIT_BYTES,
    private val maxRetries: Int = 3
) : SyncTransport {

    override val providerId: SyncProviderId = SyncProviderId.ONEDRIVE

    override suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState = withContext(Dispatchers.IO) {
        val graph = graphProvider() ?: return@withContext SyncRootState.AuthRequired(uiText(R.string.message_sign_in_to_onedrive_again))
        try {
            // 1. Probe /me/drive/special/approot first to detect Work/School accounts cleanly
            val appRoot = try {
                withRetry { graph.call("GET", APP_FOLDER) }
            } catch (e: GraphException.Http) {
                if (e.status == 403 || e.status == 404 || e.status == 400) {
                    return@withContext SyncRootState.UnsupportedAccount(WORK_SCHOOL_UNSUPPORTED_MSG)
                }
                throw mapGraphException(e)
            }
            val appRootId = appRoot?.text("id") ?: "approot"

            if (expectedSpaceId != null) {
                // Previously synced device: check Sync/ and manifest.json WITHOUT silently recreating! (AC-9)
                val syncExists = itemExists(graph, "$APP_FOLDER:/$SYNC_DIR")
                if (!syncExists) {
                    return@withContext SyncRootState.TrashedOrMissing(
                        uiText(R.string.message_apps_booxday_sync_folder_was_deleted_from_onedrive)
                    )
                }
                val manifest = readManifestInternal(graph)
                    ?: return@withContext SyncRootState.TrashedOrMissing(
                        uiText(R.string.message_apps_booxday_sync_manifest_json_is_missing)
                    )
                ensureSubfolders(graph)
                return@withContext SyncRootState.Ready(manifest.content.syncSpaceId, appRootId)
            }

            // Initial setup: ensure Apps/BooxDay/Backup + Apps/BooxDay/Sync/{devices,ops,blobs,snapshots}
            ensureFolder(graph, APP_FOLDER, BACKUP_DIR)
            ensureFolder(graph, APP_FOLDER, SYNC_DIR)
            ensureSubfolders(graph)

            val existing = readManifestInternal(graph)
            if (existing != null) {
                SyncRootState.Ready(existing.content.syncSpaceId, appRootId)
            } else {
                SyncRootState.FreshEmpty(appRootId)
            }
        } catch (e: SyncTransportException.AuthExpired) {
            SyncRootState.AuthRequired(e.message ?: uiText(R.string.message_onedrive_sign_in_expired))
        } catch (e: GraphException) {
            val mapped = mapGraphException(e)
            if (mapped is SyncTransportException.AuthExpired) {
                SyncRootState.AuthRequired(mapped.message ?: uiText(R.string.message_onedrive_sign_in_expired))
            } else {
                throw mapped
            }
        }
    }

    private suspend fun ensureSubfolders(graph: MicrosoftGraph) {
        val syncParent = "$APP_FOLDER:/$SYNC_DIR:"
        ensureFolder(graph, syncParent, DEVICES_DIR)
        ensureFolder(graph, syncParent, OPS_DIR)
        ensureFolder(graph, syncParent, BLOBS_DIR)
        ensureFolder(graph, syncParent, SNAPSHOTS_DIR)
    }

    override suspend fun readManifest(): RemoteFile<SyncManifest>? = withContext(Dispatchers.IO) {
        readManifestInternal(requireGraph())
    }

    private suspend fun readManifestInternal(graph: MicrosoftGraph): RemoteFile<SyncManifest>? {
        val meta = try {
            withRetry { graph.call("GET", "$APP_FOLDER:/$SYNC_DIR/manifest.json") }
        } catch (e: GraphException.Http) {
            if (e.status == 404) return null
            throw mapGraphException(e)
        } ?: return null

        val etag = meta.text("eTag") ?: meta.text("@odata.etag")
        val baos = ByteArrayOutputStream()
        try {
            withRetry { graph.download("$APP_FOLDER:/$SYNC_DIR/manifest.json:/content", baos) }
        } catch (e: GraphException.Http) {
            if (e.status == 404) return null
            throw mapGraphException(e)
        }
        val manifest = SyncBatchCodec.decodeManifest(baos.toByteArray())
        return RemoteFile(
            remoteIdOrPath = "$SYNC_DIR/manifest.json",
            content = manifest,
            etag = etag
        )
    }

    override suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val bytes = SyncBatchCodec.encodeManifest(manifest)
        try {
            val resp = withRetry {
                graph.putBytes(
                    path = "$APP_FOLDER:/$SYNC_DIR/manifest.json:/content?@microsoft.graph.conflictBehavior=fail",
                    bytes = bytes,
                    contentType = "application/json",
                    ifNoneMatch = "*"
                )
            }
            val etag = resp?.text("eTag") ?: resp?.text("@odata.etag")
            RemoteWriteResult.Written("$SYNC_DIR/manifest.json", etag)
        } catch (e: GraphException.Http) {
            if (e.status == 409 || e.status == 412) RemoteWriteResult.AlreadyExists
            else throw mapGraphException(e)
        }
    }

    override suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult =
        withContext(Dispatchers.IO) {
            val graph = requireGraph()
            val bytes = SyncBatchCodec.encodeManifest(manifest)
            try {
                val resp = withRetry {
                    graph.putBytes(
                        path = "$APP_FOLDER:/$SYNC_DIR/manifest.json:/content?@microsoft.graph.conflictBehavior=replace",
                        bytes = bytes,
                        contentType = "application/json",
                        ifMatch = expectedTag
                    )
                }
                val etag = resp?.text("eTag") ?: resp?.text("@odata.etag")
                RemoteWriteResult.Written("$SYNC_DIR/manifest.json", etag)
            } catch (e: GraphException.Http) {
                if (e.status == 412) RemoteWriteResult.PreconditionFailed
                else throw mapGraphException(e)
            }
        }

    override suspend fun peekPeerActivityFingerprint(localDeviceId: String): String? = withContext(Dispatchers.IO) {
        val graph = runCatching { requireGraph() }.getOrNull() ?: return@withContext null
        val items = listChildrenPaginated(graph, "$SYNC_DIR/$DEVICES_DIR")
        val selfName = "$localDeviceId.json"
        items.asSequence()
            .filter { obj ->
                val name = obj.text("name")
                obj["file"] != null && name != null && name.endsWith(".json") && name != selfName
            }
            .sortedBy { it.text("name").orEmpty() }
            .joinToString(";") { obj ->
                val name = obj.text("name").orEmpty()
                val etag = obj.text("eTag") ?: obj.text("@odata.etag").orEmpty()
                val mod = obj.text("lastModifiedDateTime").orEmpty()
                val sz = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
                "$name:$etag:$mod:$sz"
            }
    }

    override suspend fun listDeviceDescriptors(): List<RemoteDeviceFile> = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val items = listChildrenPaginated(graph, "$SYNC_DIR/$DEVICES_DIR")
        items.mapNotNull { obj ->
            if (obj["file"] == null) return@mapNotNull null
            val name = obj.text("name") ?: return@mapNotNull null
            if (!name.endsWith(".json")) return@mapNotNull null
            val devId = name.removeSuffix(".json")
            val relPath = "$SYNC_DIR/$DEVICES_DIR/$name"
            val baos = ByteArrayOutputStream()
            withRetry { graph.download("$APP_FOLDER:/${encodePath(relPath)}:/content", baos) }
            RemoteDeviceFile(
                deviceId = devId,
                remoteIdOrPath = relPath,
                fileName = name,
                jsonBytes = baos.toByteArray()
            )
        }
    }

    override suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray) = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val relPath = "$SYNC_DIR/$DEVICES_DIR/$deviceId.json"
        withRetry {
            graph.putBytes(
                path = "$APP_FOLDER:/${encodePath(relPath)}:/content?@microsoft.graph.conflictBehavior=replace",
                bytes = jsonBytes,
                contentType = "application/json"
            )
        }
        Unit
    }

    override suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile> = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val items = listChildrenPaginated(graph, "$SYNC_DIR/$OPS_DIR/$deviceId")
        items.mapNotNull { obj ->
            if (obj["file"] == null) return@mapNotNull null
            val name = obj.text("name") ?: return@mapNotNull null
            val seq = SyncBatchCodec.parseOpFileSeq(name) ?: return@mapNotNull null
            if (seq <= afterSeq) return@mapNotNull null
            RemoteOpFile(
                deviceId = deviceId,
                seq = seq,
                fileName = name,
                remoteIdOrPath = "$SYNC_DIR/$OPS_DIR/$deviceId/$name",
                sizeBytes = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        }.sortedBy { it.seq }
    }

    override suspend fun downloadFile(remoteIdOrPath: String, destFile: File) = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        try {
            withRetry {
                FileOutputStream(tmp).buffered().use { out ->
                    graph.download("$APP_FOLDER:/${encodePath(remoteIdOrPath)}:/content", out)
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
            val graph = requireGraph()
            val relPath = "$SYNC_DIR/$OPS_DIR/$deviceId/$fileName"
            val created = uploadFileAuto(graph, relPath, localFile, "application/gzip", immutable = true)
            OpUpload(relPath, alreadyExists = !created)
        }

    override suspend fun deleteFile(remoteIdOrPath: String) = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        try {
            withRetry { graph.call("DELETE", "$APP_FOLDER:/${encodePath(remoteIdOrPath)}") }
        } catch (e: GraphException.Http) {
            if (e.status != 404) throw mapGraphException(e)
        }
        Unit
    }

    override suspend fun blobExists(sha256: String): Boolean = withContext(Dispatchers.IO) {
        itemExists(requireGraph(), "$APP_FOLDER:/$SYNC_DIR/$BLOBS_DIR/$sha256.bin")
    }

    override suspend fun uploadBlob(sha256: String, localFile: File) = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val relPath = "$SYNC_DIR/$BLOBS_DIR/$sha256.bin"
        uploadFileAuto(graph, relPath, localFile, "application/octet-stream", immutable = true)
        Unit
    }

    override suspend fun downloadBlob(sha256: String, destFile: File) = withContext(Dispatchers.IO) {
        downloadFile("$SYNC_DIR/$BLOBS_DIR/$sha256.bin", destFile)
    }

    override suspend fun listSnapshots(): List<RemoteSnapshotFile> = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val items = listChildrenPaginated(graph, "$SYNC_DIR/$SNAPSHOTS_DIR")
        items.mapNotNull { obj ->
            if (obj["file"] == null) return@mapNotNull null
            val name = obj.text("name") ?: return@mapNotNull null
            val parsed = SyncBatchCodec.parseSnapshotFile(name) ?: return@mapNotNull null
            RemoteSnapshotFile(
                epoch = parsed.first,
                deviceId = parsed.second,
                fileName = name,
                remoteIdOrPath = "$SYNC_DIR/$SNAPSHOTS_DIR/$name",
                sizeBytes = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
            )
        }.sortedBy { it.epoch }
    }

    override suspend fun uploadSnapshot(fileName: String, localFile: File): String = withContext(Dispatchers.IO) {
        val graph = requireGraph()
        val relPath = "$SYNC_DIR/$SNAPSHOTS_DIR/$fileName"
        uploadFileAuto(graph, relPath, localFile, "application/gzip", immutable = true)
        relPath
    }

    // ── Internals ───────────────────────────────────────────────────────────────────────────

    /** Returns false when an immutable name was already taken. */
    private suspend fun uploadFileAuto(
        graph: MicrosoftGraph,
        relPath: String,
        localFile: File,
        contentType: String,
        immutable: Boolean
    ): Boolean {
        val size = localFile.length()
        if (size < simplePutLimitBytes) {
            val bytes = localFile.readBytes()
            val behavior = if (immutable) "fail" else "replace"
            try {
                withRetry {
                    graph.putBytes(
                        path = "$APP_FOLDER:/${encodePath(relPath)}:/content?@microsoft.graph.conflictBehavior=$behavior",
                        bytes = bytes,
                        contentType = contentType,
                        ifNoneMatch = if (immutable) "*" else null
                    )
                }
            } catch (e: GraphException.Http) {
                if (immutable && (e.status == 409 || e.status == 412)) return false
                throw mapGraphException(e)
            }
            return true
        }

        // Large file (>= 4 MiB): resumable upload session (5 MiB chunks, multiple of 320 KiB)
        val behavior = if (immutable) "fail" else "replace"
        val session = try {
            withRetry {
                graph.call(
                    "POST",
                    "$APP_FOLDER:/${encodePath(relPath)}:/createUploadSession",
                    buildJsonObject {
                        putJsonObject("item") { put("@microsoft.graph.conflictBehavior", behavior) }
                    }
                )
            }
        } catch (e: GraphException.Http) {
            if (immutable && (e.status == 409 || e.status == 412)) return false
            throw mapGraphException(e)
        }
        val uploadUrl = session?.text("uploadUrl")
            ?: throw SyncTransportException.ServerError(500, uiText(R.string.message_onedrive_upload_session_returned_no_uploadurl))

        RandomAccessFile(localFile, "r").use { input ->
            val buf = ByteArray(minOf(pieceSize.toLong(), size).toInt())
            var offset = 0L
            while (offset < size) {
                val len = minOf(pieceSize.toLong(), size - offset).toInt()
                input.seek(offset)
                input.readFully(buf, 0, len)
                try {
                    withRetry { graph.uploadPiece(uploadUrl, buf, len, offset, size) }
                } catch (e: GraphException.Http) {
                    if (e.status == 416) {
                        // Server already received this range on a prior attempt
                    } else {
                        throw mapGraphException(e)
                    }
                }
                offset += len
            }
        }
        return true
    }

    private suspend fun ensureFolder(graph: MicrosoftGraph, parentEndpoint: String, folderName: String) {
        val childrenEndpoint = if (parentEndpoint.endsWith(":")) "$parentEndpoint/children" else "$parentEndpoint/children"
        try {
            withRetry {
                graph.call(
                    "POST",
                    childrenEndpoint,
                    buildJsonObject {
                        put("name", folderName)
                        putJsonObject("folder") {}
                        put("@microsoft.graph.conflictBehavior", "fail")
                    }
                )
            }
        } catch (e: GraphException.Http) {
            // 409 nameAlreadyExists means folder is already created
            if (e.status != 409) throw mapGraphException(e)
        }
    }

    private suspend fun itemExists(graph: MicrosoftGraph, path: String): Boolean = try {
        withRetry { graph.call("GET", path) } != null
    } catch (e: GraphException.Http) {
        if (e.status == 404) false else throw mapGraphException(e)
    }

    private suspend fun listChildrenPaginated(graph: MicrosoftGraph, relDir: String): List<JsonObject> {
        val result = mutableListOf<JsonObject>()
        var next: String? = "$APP_FOLDER:/${encodePath(relDir)}:/children?\$top=200&\$select=id,name,size,eTag,lastModifiedDateTime,file"
        var pages = 0
        while (next != null && pages < MAX_LIST_PAGES) {
            val page = try {
                withRetry { graph.call("GET", next!!) }
            } catch (e: GraphException.Http) {
                if (e.status == 404 && pages == 0) return emptyList()
                throw mapGraphException(e)
            } ?: break
            val arr = page["value"] as? JsonArray ?: break
            for (elem in arr) result += elem.jsonObject
            next = page.text("@odata.nextLink")
            pages++
        }
        return result
    }

    private fun requireGraph(): MicrosoftGraph =
        graphProvider() ?: throw SyncTransportException.AuthExpired(uiText(R.string.message_onedrive_isn_t_connected))

    private suspend fun <T> withRetry(block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: GraphException.Busy) {
                if (attempt >= maxRetries) {
                    throw SyncTransportException.RateLimited(e.retryAfterMs, "OneDrive is busy")
                }
                val wait = e.retryAfterMs?.coerceAtMost(30_000L) ?: min(16_000L, 500L shl attempt)
                delayFn(wait)
                attempt++
            } catch (e: GraphException.Http) {
                if (e.status in 500..599 && attempt < maxRetries) {
                    delayFn(min(16_000L, 500L shl attempt))
                    attempt++
                    continue
                }
                throw e
            } catch (e: GraphException.Offline) {
                if (attempt >= maxRetries) throw SyncTransportException.Offline("Couldn't reach OneDrive", e)
                delayFn(min(8_000L, 500L shl attempt))
                attempt++
            } catch (e: GraphException.SignInNeeded) {
                throw SyncTransportException.AuthExpired(uiText(R.string.message_sign_in_to_onedrive_again), e)
            }
        }
    }

    private fun mapGraphException(e: GraphException): SyncTransportException = when (e) {
        is GraphException.SignInNeeded -> SyncTransportException.AuthExpired(uiText(R.string.message_sign_in_to_onedrive_again), e)
        is GraphException.Busy -> SyncTransportException.RateLimited(e.retryAfterMs, uiText(R.string.message_onedrive_is_busy))
        is GraphException.Offline -> SyncTransportException.Offline(uiText(R.string.message_couldn_t_reach_onedrive), e)
        is GraphException.Http -> when (e.status) {
            401 -> SyncTransportException.AuthExpired(uiText(R.string.message_onedrive_token_expired), e)
            413 -> SyncTransportException.PayloadTooLarge(0L, uiText(R.string.message_file_too_large_for_onedrive))
            else -> SyncTransportException.ServerError(e.status, e.message ?: uiText(R.string.label_onedrive_http, e.status), e)
        }
    }

    private fun encodePath(relPath: String): String =
        relPath.split("/").filter { it.isNotEmpty() }.joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    companion object {
        private const val APP_FOLDER = "/me/drive/special/approot"
        private const val BACKUP_DIR = "Backup"
        private const val SYNC_DIR = "Sync"
        private const val DEVICES_DIR = "devices"
        private const val OPS_DIR = "ops"
        private const val BLOBS_DIR = "blobs"
        private const val SNAPSHOTS_DIR = "snapshots"
        private const val SIMPLE_PUT_LIMIT_BYTES = 4L * 1024L * 1024L
        private const val MAX_LIST_PAGES = 100

        val WORK_SCHOOL_UNSUPPORTED_MSG: String get() = uiText(R.string.message_onedrive_sync_requires_a_personal_microsoft_account_microsoft)

        fun create(context: Context, msalAccountId: String): OneDriveSyncTransport {
            val app = context.applicationContext
            val auth = OutlookAuthManager(app)
            return OneDriveSyncTransport(
                graphProvider = {
                    MicrosoftGraph.forAccount(auth, msalAccountId, MicrosoftScopes.BACKUP)
                }
            )
        }
    }
}
