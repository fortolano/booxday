package com.boox.day.devicesync

import com.boox.day.data.db.SyncOutboxOp
import com.boox.day.devicesync.transport.RemoteDeviceFile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

open class SyncIntegrityException(message: String) : Exception(message)
internal class BatchChecksumException(seq: Long) : SyncIntegrityException("Batch SHA-256 mismatch for seq=$seq")

/**
 * Streaming GZIP + canonical SHA-256 wire codec for operation batches and compacted snapshots (§4.5, §11.3).
 *
 * Guarantees:
 * - Every batch and snapshot carries `opsSha256` verified on decode before applying any op.
 * - Automatic chunking keeps every op file `<= 500 ops` and `<= 4 MiB` compressed (WebDAV/PHP `413`
 *   and OneDrive simple `PUT` safe).
 */
object SyncBatchCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val OP_FILE_REGEX = Regex("""^(\d{8,})_([A-Za-z0-9-]+)\.json\.gz$""")
    private val SNAPSHOT_FILE_REGEX = Regex("""^epoch_(\d{6,})_([^_]+)_([A-Za-z0-9-]+)\.json\.gz$""")

    fun opFileName(seq: Long, batchId: String): String =
        String.format(Locale.US, "%08d_%s.json.gz", seq, batchId)

    fun parseOpFileSeq(fileName: String): Long? =
        OP_FILE_REGEX.matchEntire(fileName)?.groupValues?.get(1)?.toLongOrNull()

    fun snapshotFileName(epoch: Long, deviceId: String, uuid: String = UUID.randomUUID().toString()): String {
        val safeDev = deviceId.replace('_', '-')
        return String.format(Locale.US, "epoch_%06d_%s_%s.json.gz", epoch, safeDev, uuid)
    }

    fun parseSnapshotFile(fileName: String): Pair<Long, String>? {
        val match = SNAPSHOT_FILE_REGEX.matchEntire(fileName) ?: return null
        val epoch = match.groupValues[1].toLongOrNull() ?: return null
        val dev = match.groupValues[2]
        return epoch to dev
    }

    fun computeOpsSha256(ops: List<SyncWireOp>): String {
        val canonical = json.encodeToString(ops)
        return sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    /** Packs [outboxOps] into one or more size-bounded [SyncBatchEnvelope]s with consecutive `seq`s. */
    fun packOutboxBatches(
        syncSpaceId: String,
        deviceId: String,
        startSeq: Long,
        authorDevice: AuthorDeviceInfo,
        outboxOps: List<SyncOutboxOp>,
        nowMs: Long = System.currentTimeMillis(),
        maxOpsPerBatch: Int = SyncProtocol.MAX_BATCH_OPS,
        maxCompressedBytes: Int = SyncProtocol.MAX_BATCH_COMPRESSED_BYTES,
        fieldHlcsLookup: (entityType: String, entityId: String) -> Map<String, String>? = { _, _ -> null }
    ): List<Pair<SyncBatchEnvelope, List<Long>>> {
        if (outboxOps.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<SyncBatchEnvelope, List<Long>>>()
        var currentSeq = startSeq
        val wireEntries = outboxOps.map { row ->
            val payloadElem = runCatching { json.parseToJsonElement(row.payloadJson) }.getOrNull()
            // Field stamps are read now, but the payload is from when the op was queued. A field edited
            // again since then has a later stamp that belongs to the LATER op: sent with this (older)
            // payload it would tie with the newer value and the receiver could keep the old one.
            // So no field stamp of an op is ever later than the op itself.
            val fHlcs = fieldHlcsLookup(row.entityType, row.entityId)
                ?.mapValues { (_, fieldHlc) -> if (HlcTimestamp.compareRaw(fieldHlc, row.hlc) > 0) row.hlc else fieldHlc }
                ?.takeIf { it.isNotEmpty() }
            row.id to SyncWireOp(
                opId = row.opId,
                type = row.opType,
                entityType = row.entityType,
                entityId = row.entityId,
                hlc = row.hlc,
                payload = payloadElem,
                fieldHlcs = fHlcs
            )
        }

        var idx = 0
        while (idx < wireEntries.size) {
            val chosenOps = mutableListOf<SyncWireOp>()
            val chosenIds = mutableListOf<Long>()
            var approxRawBytes = 512

            while (idx < wireEntries.size && chosenOps.size < maxOpsPerBatch) {
                val (rowId, wireOp) = wireEntries[idx]
                val estSize = json.encodeToString(wireOp).length
                // Conservative 2x raw-to-gzip headroom check; always allow at least 1 op per batch
                if (chosenOps.isNotEmpty() && approxRawBytes + estSize > maxCompressedBytes * 2) {
                    val probe = buildEnvelope(syncSpaceId, deviceId, currentSeq, authorDevice, chosenOps + wireOp, nowMs)
                    val gzSize = encodeBatchBytes(probe).size
                    if (gzSize > maxCompressedBytes) break
                }
                chosenOps += wireOp
                chosenIds += rowId
                approxRawBytes += estSize
                idx++
            }

            val env = buildEnvelope(syncSpaceId, deviceId, currentSeq, authorDevice, chosenOps, nowMs)
            result += env to chosenIds
            currentSeq++
        }
        return result
    }

    fun buildEnvelope(
        syncSpaceId: String,
        deviceId: String,
        seq: Long,
        authorDevice: AuthorDeviceInfo,
        ops: List<SyncWireOp>,
        nowMs: Long = System.currentTimeMillis(),
        batchId: String = UUID.randomUUID().toString()
    ): SyncBatchEnvelope {
        val sortedHlcs = ops.map { it.hlc }.sortedWith { a, b -> HlcTimestamp.compareRaw(a, b) }
        return SyncBatchEnvelope(
            protocolVersion = SyncProtocol.VERSION,
            encryption = SyncProtocol.ENCRYPTION_NONE,
            syncSpaceId = syncSpaceId,
            deviceId = deviceId,
            seq = seq,
            batchId = batchId,
            createdAtWallMs = nowMs,
            minHlc = sortedHlcs.firstOrNull().orEmpty(),
            maxHlc = sortedHlcs.lastOrNull().orEmpty(),
            authorDevice = authorDevice,
            opsSha256 = computeOpsSha256(ops),
            ops = ops
        )
    }

    fun encodeBatchToFile(envelope: SyncBatchEnvelope, destFile: File) {
        destFile.parentFile?.mkdirs()
        GZIPOutputStream(BufferedOutputStream(FileOutputStream(destFile))).use { gz ->
            gz.write(json.encodeToString(envelope).toByteArray(Charsets.UTF_8))
        }
    }

    fun encodeBatchBytes(envelope: SyncBatchEnvelope): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            gz.write(json.encodeToString(envelope).toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    fun decodeBatchFromFile(file: File): SyncBatchEnvelope {
        val text = GZIPInputStream(BufferedInputStream(FileInputStream(file))).bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        val envelope = json.decodeFromString(SyncBatchEnvelope.serializer(), text)
        verifyEnvelope(envelope)
        return envelope
    }

    fun verifyEnvelope(envelope: SyncBatchEnvelope) {
        if (envelope.protocolVersion > SyncProtocol.VERSION) {
            throw SyncIntegrityException("Unsupported protocol version ${envelope.protocolVersion}")
        }
        if (envelope.encryption != SyncProtocol.ENCRYPTION_NONE) {
            throw SyncIntegrityException("Unsupported encryption mode: ${envelope.encryption}")
        }
        val expected = computeOpsSha256(envelope.ops)
        if (!expected.equals(envelope.opsSha256, ignoreCase = true)) {
            throw BatchChecksumException(envelope.seq)
        }
    }

    fun encodeSnapshotToFile(snapshot: SyncSnapshotEnvelope, destFile: File) {
        destFile.parentFile?.mkdirs()
        GZIPOutputStream(BufferedOutputStream(FileOutputStream(destFile))).use { gz ->
            gz.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
        }
    }

    fun decodeSnapshotFromFile(file: File): SyncSnapshotEnvelope {
        val text = GZIPInputStream(BufferedInputStream(FileInputStream(file))).bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        val snapshot = json.decodeFromString(SyncSnapshotEnvelope.serializer(), text)
        if (snapshot.protocolVersion > SyncProtocol.VERSION) {
            throw SyncIntegrityException("Unsupported snapshot protocol version ${snapshot.protocolVersion}")
        }
        if (snapshot.encryption != SyncProtocol.ENCRYPTION_NONE) {
            throw SyncIntegrityException("Unsupported snapshot encryption: ${snapshot.encryption}")
        }
        val expected = computeOpsSha256(snapshot.ops)
        if (!expected.equals(snapshot.opsSha256, ignoreCase = true)) {
            throw SyncIntegrityException("Snapshot SHA-256 mismatch for epoch=${snapshot.epoch}")
        }
        return snapshot
    }

    fun encodeManifest(manifest: SyncManifest): ByteArray =
        json.encodeToString(manifest).toByteArray(Charsets.UTF_8)

    fun decodeManifest(bytes: ByteArray): SyncManifest =
        json.decodeFromString(SyncManifest.serializer(), bytes.toString(Charsets.UTF_8))

    // The app version may differ. Only the sync format determines compatibility.
    fun supportsManifest(manifest: SyncManifest): Boolean =
        manifest.protocolVersion == SyncProtocol.VERSION && manifest.encryption == SyncProtocol.ENCRYPTION_NONE

    fun encodeDeviceDescriptor(descriptor: DeviceDescriptor): ByteArray =
        json.encodeToString(descriptor).toByteArray(Charsets.UTF_8)

    fun decodeDeviceDescriptor(bytes: ByteArray): DeviceDescriptor =
        json.decodeFromString(DeviceDescriptor.serializer(), bytes.toString(Charsets.UTF_8))

    // Never replace a readable document just because this build does not understand its fields.
    fun isMalformedJson(bytes: ByteArray): Boolean = try {
        json.parseToJsonElement(bytes.toString(Charsets.UTF_8))
        false
    } catch (_: IllegalArgumentException) {
        true
    }

    fun readCompatibleDescriptor(remote: RemoteDeviceFile): DeviceDescriptor? {
        val descriptor = try {
            decodeDeviceDescriptor(remote.jsonBytes)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return descriptor.takeIf {
            it.deviceId.isNotBlank() && it.deviceId == remote.deviceId &&
                it.protocolVersion == SyncProtocol.VERSION && it.lastSeq >= 0L
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
