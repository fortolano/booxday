package com.boox.day.devicesync

import com.boox.day.devicesync.transport.OpUpload
import com.boox.day.devicesync.transport.RemoteDeviceFile
import com.boox.day.devicesync.transport.RemoteFile
import com.boox.day.devicesync.transport.RemoteOpFile
import com.boox.day.devicesync.transport.RemoteSnapshotFile
import com.boox.day.devicesync.transport.RemoteWriteResult
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.SyncTransportException
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic in-memory [SyncTransport] for multi-device simulation, compaction, blob,
 * and fault-injection tests (Phase 2 & Phase 5).
 */
class FakeSyncTransport(
    override val providerId: SyncProviderId = SyncProviderId.GOOGLE_DRIVE
) : SyncTransport {
    private val lock = Any()
    private var manifest: SyncManifest? = null
    private var manifestTag: String = "v0"
    private var tagCounter = 0

    private val deviceFiles = LinkedHashMap<String, ByteArray>()
    private val opFiles = LinkedHashMap<String, LinkedHashMap<String, ByteArray>>() // deviceId -> (fileName -> bytes)
    private val blobs = LinkedHashMap<String, ByteArray>() // sha256 -> bytes
    private val snapshots = LinkedHashMap<String, ByteArray>() // fileName -> bytes

    // Fault injection toggles
    @Volatile var trashedRoot: Boolean = false
    @Volatile var authExpired: Boolean = false
    @Volatile var unsupportedAccount: Boolean = false
    val failNextUploads = AtomicInteger(0)
    val failNextDownloads = AtomicInteger(0)
    @Volatile var corruptNextDownload: Boolean = false
    /** The next op upload is stored in the cloud but the reply is "lost" (the caller sees a network error). */
    val loseReplyOfNextUploads = AtomicInteger(0)
    /** Op file numbers a listing leaves out for now, per device (the cloud not showing a file yet). */
    val unlistedOpSeqs = java.util.concurrent.ConcurrentHashMap<String, Set<Long>>()
    /** Runs once, right after the next descriptor listing: a peer doing something while this cycle is under way. */
    @Volatile var afterNextDescriptorListing: (suspend () -> Unit)? = null

    // Telemetry counters
    val uploadOpCallCount = AtomicInteger(0)
    val uploadBlobCallCount = AtomicInteger(0)
    val downloadBlobCallCount = AtomicInteger(0)
    val deleteFileCallCount = AtomicInteger(0)

    override suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState = synchronized(lock) {
        if (authExpired) return SyncRootState.AuthRequired("Token expired")
        if (unsupportedAccount) return SyncRootState.UnsupportedAccount("Work/School account unsupported")
        if (trashedRoot) return SyncRootState.TrashedOrMissing("BooxDay/Sync is in trash")
        val m = manifest
        if (m == null) {
            if (expectedSpaceId != null) {
                SyncRootState.TrashedOrMissing("Expected syncSpaceId=$expectedSpaceId not found")
            } else {
                SyncRootState.FreshEmpty(rootId = "fake-root")
            }
        } else {
            SyncRootState.Ready(syncSpaceId = m.syncSpaceId, rootId = "fake-root")
        }
    }

    override suspend fun readManifest(): RemoteFile<SyncManifest>? = synchronized(lock) {
        checkAuth()
        manifest?.let { RemoteFile("manifest.json", it, manifestTag) }
    }

    override suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult = synchronized(lock) {
        checkAuth()
        if (this.manifest != null) return RemoteWriteResult.AlreadyExists
        this.manifest = manifest
        tagCounter++
        manifestTag = "v$tagCounter"
        RemoteWriteResult.Written("manifest.json", manifestTag)
    }

    override suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult = synchronized(lock) {
        checkAuth()
        if (expectedTag != null && expectedTag != manifestTag) {
            return RemoteWriteResult.PreconditionFailed
        }
        this.manifest = manifest
        tagCounter++
        manifestTag = "v$tagCounter"
        RemoteWriteResult.Written("manifest.json", manifestTag)
    }

    override suspend fun listDeviceDescriptors(): List<RemoteDeviceFile> {
        val listed = synchronized(lock) {
            checkAuth()
            deviceFiles.map { (devId, bytes) ->
                RemoteDeviceFile(
                    deviceId = devId,
                    remoteIdOrPath = "devices/$devId.json",
                    fileName = "$devId.json",
                    jsonBytes = bytes.copyOf()
                )
            }
        }
        afterNextDescriptorListing?.let { hook ->
            afterNextDescriptorListing = null
            hook()
        }
        return listed
    }

    /** Like the real transports: changes exactly when another device's descriptor is rewritten. */
    override suspend fun peekPeerActivityFingerprint(localDeviceId: String): String? = synchronized(lock) {
        checkAuth()
        deviceFiles.entries
            .filter { it.key != localDeviceId }
            .sortedBy { it.key }
            .joinToString(";") { "${it.key}:${it.value.contentHashCode()}:${it.value.size}" }
    }

    override suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray) = synchronized(lock) {
        checkAuth()
        deviceFiles[deviceId] = jsonBytes.copyOf()
    }

    override suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile> = synchronized(lock) {
        checkAuth()
        val devOps = opFiles[deviceId] ?: return emptyList()
        devOps.entries.mapNotNull { (fileName, bytes) ->
            val seq = SyncBatchCodec.parseOpFileSeq(fileName) ?: return@mapNotNull null
            if (seq <= afterSeq) return@mapNotNull null
            if (seq in unlistedOpSeqs[deviceId].orEmpty()) return@mapNotNull null
            RemoteOpFile(
                deviceId = deviceId,
                seq = seq,
                fileName = fileName,
                remoteIdOrPath = "ops/$deviceId/$fileName",
                sizeBytes = bytes.size.toLong()
            )
        }.sortedBy { it.seq }
    }

    override suspend fun downloadFile(remoteIdOrPath: String, destFile: File) {
        checkAuth()
        if (failNextDownloads.get() > 0 && failNextDownloads.decrementAndGet() >= 0) {
            throw SyncTransportException.Offline("Injected download drop for $remoteIdOrPath")
        }
        val bytes = synchronized(lock) {
            when {
                remoteIdOrPath.startsWith("ops/") -> {
                    val parts = remoteIdOrPath.removePrefix("ops/").split("/", limit = 2)
                    opFiles[parts[0]]?.get(parts[1])
                }
                remoteIdOrPath.startsWith("snapshots/") -> {
                    snapshots[remoteIdOrPath.removePrefix("snapshots/")]
                }
                else -> null
            }
        } ?: throw SyncTransportException.ServerError(404, "Not found: $remoteIdOrPath")

        val outBytes = if (corruptNextDownload) {
            corruptNextDownload = false
            bytes.copyOf().also { if (it.isNotEmpty()) it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        } else {
            bytes
        }
        destFile.parentFile?.mkdirs()
        destFile.writeBytes(outBytes)
    }

    override suspend fun uploadOpFile(deviceId: String, fileName: String, localFile: File): OpUpload {
        checkAuth()
        if (failNextUploads.get() > 0 && failNextUploads.decrementAndGet() >= 0) {
            throw SyncTransportException.Offline("Injected upload drop for $fileName")
        }
        val data = localFile.readBytes()
        uploadOpCallCount.incrementAndGet()
        synchronized(lock) {
            val map = opFiles.getOrPut(deviceId) { LinkedHashMap() }
            if (fileName in map) return OpUpload("ops/$deviceId/$fileName", alreadyExists = true)
            map[fileName] = data
        }
        if (loseReplyOfNextUploads.get() > 0 && loseReplyOfNextUploads.decrementAndGet() >= 0) {
            throw SyncTransportException.Offline("Injected lost reply for $fileName")
        }
        return OpUpload("ops/$deviceId/$fileName", alreadyExists = false)
    }

    fun opFileSeqsForDevice(deviceId: String): List<Long> = synchronized(lock) {
        opFiles[deviceId]?.keys?.mapNotNull { SyncBatchCodec.parseOpFileSeq(it) }?.sorted().orEmpty()
    }

    override suspend fun deleteFile(remoteIdOrPath: String) = synchronized(lock) {
        checkAuth()
        deleteFileCallCount.incrementAndGet()
        when {
            remoteIdOrPath.startsWith("ops/") -> {
                val parts = remoteIdOrPath.removePrefix("ops/").split("/", limit = 2)
                opFiles[parts[0]]?.remove(parts[1])
            }
            remoteIdOrPath.startsWith("snapshots/") -> {
                snapshots.remove(remoteIdOrPath.removePrefix("snapshots/"))
            }
            remoteIdOrPath.startsWith("devices/") -> {
                val devId = remoteIdOrPath.removePrefix("devices/").removeSuffix(".json")
                deviceFiles.remove(devId)
            }
        }
        Unit
    }

    override suspend fun blobExists(sha256: String): Boolean = synchronized(lock) {
        checkAuth()
        sha256 in blobs
    }

    override suspend fun uploadBlob(sha256: String, localFile: File) {
        checkAuth()
        val data = localFile.readBytes()
        uploadBlobCallCount.incrementAndGet()
        synchronized(lock) {
            blobs[sha256] = data
        }
    }

    override suspend fun downloadBlob(sha256: String, destFile: File) {
        checkAuth()
        val data = synchronized(lock) { blobs[sha256] }
            ?: throw SyncTransportException.ServerError(404, "Blob not found: $sha256")
        downloadBlobCallCount.incrementAndGet()
        destFile.parentFile?.mkdirs()
        destFile.writeBytes(data)
    }

    override suspend fun listSnapshots(): List<RemoteSnapshotFile> = synchronized(lock) {
        checkAuth()
        snapshots.entries.mapNotNull { (fileName, bytes) ->
            val parsed = SyncBatchCodec.parseSnapshotFile(fileName) ?: return@mapNotNull null
            RemoteSnapshotFile(
                epoch = parsed.first,
                deviceId = parsed.second,
                fileName = fileName,
                remoteIdOrPath = "snapshots/$fileName",
                sizeBytes = bytes.size.toLong()
            )
        }.sortedBy { it.epoch }
    }

    override suspend fun uploadSnapshot(fileName: String, localFile: File): String {
        checkAuth()
        val data = localFile.readBytes()
        synchronized(lock) {
            snapshots[fileName] = data
        }
        return "snapshots/$fileName"
    }

    fun opFileCountForDevice(deviceId: String): Int = synchronized(lock) { opFiles[deviceId]?.size ?: 0 }
    fun totalOpFileCount(): Int = synchronized(lock) { opFiles.values.sumOf { it.size } }
    fun blobCount(): Int = synchronized(lock) { blobs.size }
    fun snapshotCount(): Int = synchronized(lock) { snapshots.size }

    private fun checkAuth() {
        if (authExpired) throw SyncTransportException.AuthExpired("Injected auth expiration")
        if (trashedRoot) throw SyncTransportException.TrashedRoot("Injected trashed root")
    }
}
