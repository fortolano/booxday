package com.boox.day.devicesync

import android.content.Context
import android.os.Build
import android.util.Log
import com.boox.day.BuildConfig
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.devicesync.transport.RemoteWriteResult
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.SyncTransportException
import com.boox.day.sync.SingleFlight
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

sealed class SyncRunResult {
    data class Success(
        val pulledOps: Int,
        val pushedOps: Int,
        val pushedBatches: Int,
        val appliedSnapshotEpoch: Long? = null,
        val uiReloadedImmediately: Boolean = true,
        val updatedMemoPages: Int = 0,
        val updatedTaskDays: Int = 0,
        val updatedEventDays: Int = 0,
        val pulledFromPeerNames: List<String> = emptyList(),
        val settingsUpdated: Boolean = false
    ) : SyncRunResult()

    data class Paused(
        val reason: SyncPausedReason,
        val detailCount: Int = 0,
        val message: String? = null
    ) : SyncRunResult()

    data class UnsupportedAccount(val message: String) : SyncRunResult()

    data class Failed(val message: String, val cause: Throwable? = null) : SyncRunResult()
}

/**
 * Bidirectional Pull -> Merge -> Apply -> Push sync orchestrator (§4.3).
 *
 * - Coalesces concurrent triggers via [SingleFlight].
 * - Crash-safe & idempotent: peer cursors advance inside the same Room transaction as applied ops,
 *   and outbox rows are deleted only after their gzipped batch upload succeeds.
 * - Supports pluggable blob upload/download and compaction hooks (Phase 5).
 */
class DeviceSyncEngine(
    private val context: Context,
    private val db: AppDatabase,
    private val identityStore: DeviceIdentityStore,
    private val transport: SyncTransport,
    private val hlc: HybridLogicalClock = HybridLogicalClock(
        deviceId = identityStore.ensureIdentity().deviceId,
        initialLastHlc = identityStore.lastHlc
    ),
    private val geometryProvider: () -> LocalDeviceGeometry = { LocalDeviceGeometry.fromDevice(context) },
    private val activeMemoPageIdProvider: () -> String? = { null },
    private val onRemoteApplyStateChanged: (Boolean) -> Unit = {},
    private val onProgress: (String) -> Unit = {},
    private val scanner: DeviceSyncScanner = DeviceSyncScanner(
        context = context,
        db = db,
        deviceId = identityStore.ensureIdentity().deviceId,
        hlc = hlc,
        geometryProvider = geometryProvider
    ),
    private val applier: DeviceSyncApplier = DeviceSyncApplier(
        context = context,
        db = db,
        localDeviceId = identityStore.ensureIdentity().deviceId,
        hlc = hlc,
        geometryProvider = geometryProvider,
        activeMemoPageIdProvider = activeMemoPageIdProvider
    ),
    private val reloader: LiveCanvasReloader = LiveCanvasReloader(context = context, db = db),
    private val onUploadPendingBlobs: (suspend (SyncTransport) -> Unit)? = null,
    private val onDownloadMissingBlobs: (suspend (SyncTransport) -> Unit)? = null,
    private val onAfterSyncCompaction: (suspend (SyncTransport, SyncManifest, List<DeviceDescriptor>) -> Unit)? = null,
    private val appVersionName: String = BuildConfig.VERSION_NAME,
    private val deviceModelName: String = Build.MODEL.orEmpty().ifBlank { "BOOX" },
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val singleFlight = SingleFlight<String, SyncRunResult>(clock)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun syncNow(
        allowMassDeletes: Boolean = false,
        forceListAllPeers: Boolean = false
    ): SyncRunResult = singleFlight.run("device-sync:${transport.providerId.wireKey}") {
        runSyncCycle(allowMassDeletes = allowMassDeletes, forceListAllPeers = forceListAllPeers)
    }

    /** Convenience helper for tests/lifecycle to flush deferred UI reloads once stylus rests. */
    fun flushDeferredUiIfIdle(): Boolean = reloader.flushDeferredIfIdle()

    private suspend fun runSyncCycle(
        allowMassDeletes: Boolean,
        forceListAllPeers: Boolean
    ): SyncRunResult {
        // Respect explicit pauses (unless caller explicitly resumed mass-delete approval)
        val currentPause = identityStore.pausedReason
        if (currentPause != SyncPausedReason.NONE) {
            if (currentPause == SyncPausedReason.MASS_DELETE_GUARD && allowMassDeletes) {
                identityStore.pausedReason = SyncPausedReason.NONE
                identityStore.pendingMassDeleteCount = 0
            } else {
                return SyncRunResult.Paused(currentPause, identityStore.pendingMassDeleteCount)
            }
        }

        val startWallMs = clock()
        val identity = identityStore.ensureIdentity()
        val deviceId = identity.deviceId
        DeviceSyncSchema.setCaptureEnabled(db, true)

        // Capture any pending local edits/tombstones BEFORE pulling so field-level HLCs and local
        // outbox ops exist during conflict merge (AC-3, AC-4, concurrent edit-vs-delete protection).
        scanner.scan()

        val tempDir = File(context.cacheDir, "device_sync_tmp").apply { mkdirs() }

        return try {
            // 1. Ensure cloud BooxDay/Sync/ root and verify syncSpaceId
            onProgress("Checking ${transport.providerId.displayName}")
            val rootState = transport.ensureSyncRoot(identityStore.syncSpaceId)
            val syncSpaceId = when (rootState) {
                is SyncRootState.Ready -> {
                    identityStore.syncSpaceId = rootState.syncSpaceId
                    identityStore.syncRootId = rootState.rootId
                    rootState.syncSpaceId
                }
                is SyncRootState.FreshEmpty -> {
                    val newSpaceId = identityStore.syncSpaceId ?: UUID.randomUUID().toString()
                    val freshManifest = SyncManifest(
                        syncSpaceId = newSpaceId,
                        protocolVersion = SyncProtocol.VERSION,
                        encryption = SyncProtocol.ENCRYPTION_NONE,
                        createdAt = clock(),
                        createdByDeviceId = deviceId
                    )
                    when (transport.writeManifestIfAbsent(freshManifest)) {
                        is RemoteWriteResult.Written -> {
                            identityStore.syncSpaceId = newSpaceId
                            identityStore.syncRootId = rootState.rootId
                            newSpaceId
                        }
                        is RemoteWriteResult.AlreadyExists, is RemoteWriteResult.PreconditionFailed -> {
                            val existing = transport.readManifest()?.content
                                ?: return SyncRunResult.Failed("Cloud manifest unreadable after concurrent init")
                            identityStore.syncSpaceId = existing.syncSpaceId
                            identityStore.syncRootId = rootState.rootId
                            existing.syncSpaceId
                        }
                    }
                }
                is SyncRootState.TrashedOrMissing -> {
                    identityStore.recordSyncFailure(rootState.message, SyncPausedReason.TRASHED_FOLDER)
                    return SyncRunResult.Paused(SyncPausedReason.TRASHED_FOLDER, message = rootState.message)
                }
                is SyncRootState.AuthRequired -> {
                    identityStore.recordSyncFailure(rootState.message, SyncPausedReason.AUTH_EXPIRED)
                    return SyncRunResult.Paused(SyncPausedReason.AUTH_EXPIRED, message = rootState.message)
                }
                is SyncRootState.UnsupportedAccount -> {
                    identityStore.recordSyncFailure(rootState.message)
                    return SyncRunResult.UnsupportedAccount(rootState.message)
                }
            }

            // 2. Read manifest + all peer device descriptors
            val manifest = transport.readManifest()?.content ?: SyncManifest(
                syncSpaceId = syncSpaceId,
                createdAt = clock(),
                createdByDeviceId = deviceId
            )
            val peerDescriptors = transport.listDeviceDescriptors().mapNotNull { remote ->
                runCatching { SyncBatchCodec.decodeDeviceDescriptor(remote.jsonBytes) }.getOrNull()
            }

            val syncDao = db.deviceSyncDao()
            val allPagesTouched = LinkedHashSet<String>()
            val allMemoDaysTouched = LinkedHashSet<String>()
            val allTaskDaysTouched = LinkedHashSet<String>()
            val allEventDaysTouched = LinkedHashSet<String>()
            val pulledFromPeers = LinkedHashSet<String>()
            var anySettingsChanged = false
            var totalPulledOps = 0
            var appliedSnapshotEpoch: Long? = null

            // 3. Check if a base snapshot must be applied (fresh joiner or dormant device whose needed ops were compacted)
            val needSnapshot = shouldApplySnapshot(manifest, peerDescriptors, deviceId)
            if (needSnapshot && manifest.latestSnapshotEpoch > 0) {
                val snapFile = transport.listSnapshots()
                    .firstOrNull { it.epoch == manifest.latestSnapshotEpoch || it.fileName == manifest.latestSnapshotFile }
                    ?: transport.listSnapshots().maxByOrNull { it.epoch }
                if (snapFile != null) {
                    onProgress("Downloading notes from ${transport.providerId.displayName}")
                    val localTmp = File(tempDir, "snap_${UUID.randomUUID()}.json.gz")
                    try {
                        transport.downloadFile(snapFile.remoteIdOrPath, localTmp)
                        val snapshot = SyncBatchCodec.decodeSnapshotFromFile(localTmp)
                        val cursorsFromSnapshot = buildSnapshotCursors(snapshot, peerDescriptors, deviceId)
                        val out = runWithRemoteApplyFlag {
                            applier.applySnapshot(snapshot, cursorsFromSnapshot, allowMassDeletes)
                        }
                        when (out) {
                            is ApplyOutcome.MassDeletePaused -> {
                                identityStore.pendingMassDeleteCount = out.nonEmptyDeleteCount
                                identityStore.pausedReason = SyncPausedReason.MASS_DELETE_GUARD
                                return SyncRunResult.Paused(SyncPausedReason.MASS_DELETE_GUARD, out.nonEmptyDeleteCount)
                            }
                            is ApplyOutcome.Applied -> {
                                appliedSnapshotEpoch = snapshot.epoch
                                totalPulledOps += out.summary.appliedOps
                                allPagesTouched.addAll(out.summary.modifiedPageIds)
                                allMemoDaysTouched.addAll(out.summary.modifiedMemoDays)
                                allTaskDaysTouched.addAll(out.summary.modifiedTaskDays)
                                allEventDaysTouched.addAll(out.summary.modifiedEventDays)
                                if (out.summary.settingsChanged) anySettingsChanged = true
                                if (out.summary.appliedOps > 0) {
                                    peerDescriptors
                                        .filter { it.deviceId != deviceId }
                                        .forEach { d ->
                                            pulledFromPeers.add(
                                                DeviceIdentityStore.friendlyModelName(d.displayName.ifBlank { d.model })
                                            )
                                        }
                                }
                            }
                        }
                    } finally {
                        localTmp.delete()
                    }
                }
            }

            // 4. Pull incremental op batches from every other active peer device
            // Groups sibling files sharing a seq number (self-heals any duplicate-seq files from older runs)
            val remotePeers = peerDescriptors.filter { it.deviceId != deviceId && it.active }
            val needDuplicateSeqRecovery = !identityStore.duplicateSeqRecoveredV1
            for (peer in remotePeers) {
                val cursor = syncDao.getPeerCursor(peer.deviceId)
                val lastAppliedSeq = cursor?.lastAppliedSeq ?: 0L
                val recoverLegacyDuplicates = needDuplicateSeqRecovery && lastAppliedSeq > 0L
                val shouldList = forceListAllPeers || recoverLegacyDuplicates || cursor == null || peer.lastSeq > lastAppliedSeq
                if (!shouldList) {
                    // Refresh peer metadata (display name / lastSeenAt) if changed
                    if (cursor.displayName != peer.displayName || cursor.lastSeenAt < peer.lastSeenAt) {
                        syncDao.upsertPeerCursor(
                            cursor.copy(
                                displayName = peer.displayName,
                                model = peer.model,
                                lastSeenAt = peer.lastSeenAt,
                                screenWidthPx = peer.screenWidthPx,
                                screenHeightPx = peer.screenHeightPx
                            )
                        )
                    }
                    continue
                }

                val rawOpFiles = transport.listOpFiles(
                    peer.deviceId,
                    afterSeq = if (recoverLegacyDuplicates) 0L else lastAppliedSeq
                )
                val peerFriendlyName = DeviceIdentityStore.friendlyModelName(peer.displayName.ifBlank { peer.model })
                var announcedPeerDownload = false
                val bySeq = rawOpFiles.groupBy { it.seq }.toSortedMap()
                var currentSeq = lastAppliedSeq
                val currentSnapEpoch = cursor?.appliedSnapshotEpoch ?: appliedSnapshotEpoch ?: 0L

                for ((seq, groupUnsorted) in bySeq) {
                    val isLegacyDuplicateRecovery = seq <= currentSeq && groupUnsorted.size > 1
                    if (seq <= currentSeq && !isLegacyDuplicateRecovery) continue
                    val group = groupUnsorted.sortedBy { it.fileName }
                    val filesToApply = if (isLegacyDuplicateRecovery) {
                        // First file in alphabetical order was already applied; idempotently apply sibling files
                        group.drop(1)
                    } else {
                        group
                    }
                    if (!announcedPeerDownload && filesToApply.isNotEmpty()) {
                        announcedPeerDownload = true
                        onProgress("Getting updates from $peerFriendlyName")
                    }
                    for ((idx, opFile) in filesToApply.withIndex()) {
                        val isLastInGroup = idx == filesToApply.lastIndex
                        val localTmp = File(tempDir, "op_${peer.deviceId}_${opFile.seq}_${UUID.randomUUID()}.json.gz")
                        try {
                            transport.downloadFile(opFile.remoteIdOrPath, localTmp)
                            val envelope = SyncBatchCodec.decodeBatchFromFile(localTmp)
                            val cursorUpdate = if (!isLegacyDuplicateRecovery && isLastInGroup) {
                                SyncPeerCursor(
                                    peerDeviceId = peer.deviceId,
                                    displayName = peer.displayName,
                                    model = peer.model,
                                    lastAppliedSeq = seq,
                                    appliedSnapshotEpoch = currentSnapEpoch,
                                    lastSeenAt = maxOf(peer.lastSeenAt, envelope.createdAtWallMs),
                                    screenWidthPx = peer.screenWidthPx,
                                    screenHeightPx = peer.screenHeightPx
                                )
                            } else {
                                null
                            }
                            val out = runWithRemoteApplyFlag {
                                applier.applyBatch(envelope, cursorUpdate, allowMassDeletes)
                            }
                            when (out) {
                                is ApplyOutcome.MassDeletePaused -> {
                                    identityStore.pendingMassDeleteCount = out.nonEmptyDeleteCount
                                    identityStore.pausedReason = SyncPausedReason.MASS_DELETE_GUARD
                                    return SyncRunResult.Paused(SyncPausedReason.MASS_DELETE_GUARD, out.nonEmptyDeleteCount)
                                }
                                is ApplyOutcome.Applied -> {
                                    totalPulledOps += out.summary.appliedOps
                                    allPagesTouched.addAll(out.summary.modifiedPageIds)
                                    allMemoDaysTouched.addAll(out.summary.modifiedMemoDays)
                                    allTaskDaysTouched.addAll(out.summary.modifiedTaskDays)
                                    allEventDaysTouched.addAll(out.summary.modifiedEventDays)
                                    if (out.summary.settingsChanged) anySettingsChanged = true
                                    if (out.summary.appliedOps > 0) {
                                        pulledFromPeers.add(peerFriendlyName)
                                    }
                                }
                            }
                        } finally {
                            localTmp.delete()
                        }
                    }
                    if (!isLegacyDuplicateRecovery) {
                        currentSeq = seq
                    }
                }
            }
            if (needDuplicateSeqRecovery) {
                identityStore.duplicateSeqRecoveredV1 = true
            }

            // 5. Optional blob download hook (Phase 5 BlobManager)
            onDownloadMissingBlobs?.invoke(transport)

            // 6. Trigger safe live UI reload (never restarts app; defers while stylus active)
            val combinedSummary = RemoteApplySummary(
                appliedOps = totalPulledOps,
                modifiedPageIds = allPagesTouched,
                modifiedMemoDays = allMemoDaysTouched,
                modifiedTaskDays = allTaskDaysTouched,
                modifiedEventDays = allEventDaysTouched,
                settingsChanged = anySettingsChanged
            )
            val reloadedImmediately = if (combinedSummary.hasChanges) {
                onProgress("Updating your pages")
                reloader.onRemoteApplyCommitted(combinedSummary)
            } else {
                true
            }

            // 7. Scan local deltas & push outbox batches
            scanner.scan()

            // Upload referenced local media blobs BEFORE uploading the op batch referencing them
            onUploadPendingBlobs?.invoke(transport)

            val pendingOutbox = syncDao.getAllOutboxOps()
            var pushedOps = 0
            var pushedBatches = 0

            if (pendingOutbox.isNotEmpty()) {
                onProgress("Sending your latest edits")
                val metaByKey = syncDao.getAllMeta().associateBy { it.entityType to it.entityId }
                val fieldHlcsLookup: (String, String) -> Map<String, String>? = { type, id ->
                    metaByKey[type to id]?.fieldHlcsJson?.let { raw ->
                        runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
                    }
                }
                val geometry = geometryProvider()
                val authorInfo = AuthorDeviceInfo(
                    model = deviceModelName,
                    canvasWidthPx = geometry.canvasWidthPx,
                    canvasHeightPx = geometry.canvasHeightPx,
                    physicalDpi = geometry.physicalDpi
                )
                val startSeq = identityStore.lastUploadedSeq + 1L
                val batches = SyncBatchCodec.packOutboxBatches(
                    syncSpaceId = syncSpaceId,
                    deviceId = deviceId,
                    startSeq = startSeq,
                    authorDevice = authorInfo,
                    outboxOps = pendingOutbox,
                    nowMs = clock(),
                    fieldHlcsLookup = fieldHlcsLookup
                )
                for ((envelope, rowIds) in batches) {
                    syncDao.assignBatchSeq(rowIds, envelope.seq)
                    val fileName = SyncBatchCodec.opFileName(envelope.seq, envelope.batchId)
                    val localTmp = File(tempDir, "up_${envelope.seq}_${UUID.randomUUID()}.json.gz")
                    try {
                        SyncBatchCodec.encodeBatchToFile(envelope, localTmp)
                        transport.uploadOpFile(deviceId, fileName, localTmp)
                        identityStore.lastUploadedSeq = envelope.seq
                        syncDao.deleteOutboxByIds(rowIds)
                        pushedOps += envelope.ops.size
                        pushedBatches++
                    } finally {
                        localTmp.delete()
                    }
                }
            }

            // 8. Publish updated device descriptor (lastSeq + peerAcks for safe compaction)
            val geometry = geometryProvider()
            val peerCursors = syncDao.getAllPeerCursors()
            val peerAcks = peerCursors.associate { it.peerDeviceId to it.lastAppliedSeq }
            val maxAppliedEpoch = maxOf(
                appliedSnapshotEpoch ?: 0L,
                peerCursors.maxOfOrNull { it.appliedSnapshotEpoch } ?: 0L
            )
            val selfDescriptor = DeviceDescriptor(
                deviceId = deviceId,
                displayName = identityStore.deviceName,
                model = deviceModelName,
                screenWidthPx = geometry.canvasWidthPx,
                screenHeightPx = geometry.canvasHeightPx,
                physicalDpi = geometry.physicalDpi,
                appVersion = appVersionName,
                protocolVersion = SyncProtocol.VERSION,
                lastSeq = identityStore.lastUploadedSeq,
                appliedSnapshotEpoch = maxAppliedEpoch,
                peerAcks = peerAcks,
                lastSeenAt = clock(),
                active = true
            )
            transport.writeDeviceDescriptor(deviceId, SyncBatchCodec.encodeDeviceDescriptor(selfDescriptor))

            // 9. Persist HLC & record success
            identityStore.lastHlc = hlc.current().format()
            identityStore.recordSyncSuccess(clock())

            // Refresh lightweight remote peek fingerprint so subsequent foreground peeks stay zero-download
            runCatching { transport.peekPeerActivityFingerprint(deviceId) }
                .getOrNull()
                ?.let { identityStore.lastRemotePeekFingerprint = it }

            // 10. Optional opportunistic compaction hook (Phase 5 CompactionManager)
            val allDescriptors = peerDescriptors.filterNot { it.deviceId == deviceId } + selfDescriptor
            runCatching { onAfterSyncCompaction?.invoke(transport, manifest, allDescriptors) }
                .onFailure { Log.w(TAG, "Opportunistic compaction skipped: ${it.javaClass.simpleName}") }

            val elapsedMs = (clock() - startWallMs).coerceAtLeast(0L)
            Log.i(
                TAG,
                "Sync complete (${transport.providerId.wireKey}): pulled=$totalPulledOps pushed=$pushedOps batches=$pushedBatches reloaded=$reloadedImmediately in ${elapsedMs}ms"
            )

            val updatedMemoCount = when {
                allMemoDaysTouched.isNotEmpty() -> allMemoDaysTouched.size
                allTaskDaysTouched.isEmpty() -> allPagesTouched.size
                else -> 0
            }

            SyncRunResult.Success(
                pulledOps = totalPulledOps,
                pushedOps = pushedOps,
                pushedBatches = pushedBatches,
                appliedSnapshotEpoch = appliedSnapshotEpoch,
                uiReloadedImmediately = reloadedImmediately,
                updatedMemoPages = updatedMemoCount,
                updatedTaskDays = allTaskDaysTouched.size,
                updatedEventDays = allEventDaysTouched.size,
                pulledFromPeerNames = pulledFromPeers.toList(),
                settingsUpdated = anySettingsChanged
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncTransportException.AuthExpired) {
            identityStore.recordSyncFailure(e.message ?: "Sign in again", SyncPausedReason.AUTH_EXPIRED)
            SyncRunResult.Paused(SyncPausedReason.AUTH_EXPIRED, message = e.message)
        } catch (e: SyncTransportException.TrashedRoot) {
            identityStore.recordSyncFailure(e.message ?: "BooxDay/Sync folder missing", SyncPausedReason.TRASHED_FOLDER)
            SyncRunResult.Paused(SyncPausedReason.TRASHED_FOLDER, message = e.message)
        } catch (e: SyncTransportException.UnsupportedAccount) {
            identityStore.recordSyncFailure(e.message ?: "Unsupported account")
            SyncRunResult.UnsupportedAccount(e.message ?: "Unsupported account")
        } catch (e: Exception) {
            Log.w(TAG, "Sync failed: ${e.javaClass.simpleName}")
            identityStore.recordSyncFailure(e.message ?: e.javaClass.simpleName)
            SyncRunResult.Failed(e.message ?: e.javaClass.simpleName, e)
        }
    }

    private suspend fun shouldApplySnapshot(
        manifest: SyncManifest,
        peerDescriptors: List<DeviceDescriptor>,
        localDeviceId: String
    ): Boolean {
        if (manifest.latestSnapshotEpoch <= 0) return false
        val syncDao = db.deviceSyncDao()
        val cursors = syncDao.getAllPeerCursors().associateBy { it.peerDeviceId }

        // Brand-new joiner with no prior peer cursors -> jump straight to snapshot!
        if (cursors.isEmpty() && peerDescriptors.any { it.deviceId != localDeviceId }) {
            return true
        }

        // Explicit restore snapshot published by another device (AC-11 Choice 3)
        val maxLocalEpoch = cursors.values.maxOfOrNull { it.appliedSnapshotEpoch } ?: 0L
        if (manifest.restoreEpoch > 0L && manifest.latestSnapshotEpoch > maxLocalEpoch) {
            return true
        }

        // Dormant device check: if any peer's earliest remaining op file skips past our cursor, we need the snapshot!
        for (peer in peerDescriptors) {
            if (peer.deviceId == localDeviceId || !peer.active) continue
            val cursor = cursors[peer.deviceId]
            val lastSeq = cursor?.lastAppliedSeq ?: 0L
            val snapSeqForPeer = manifest.vectorClock[peer.deviceId] ?: 0L
            if (snapSeqForPeer > lastSeq) {
                val ops = transport.listOpFiles(peer.deviceId, afterSeq = lastSeq)
                val minAvailable = ops.minOfOrNull { it.seq }
                if (minAvailable == null || minAvailable > lastSeq + 1L) {
                    return true
                }
            }
        }
        return false
    }

    private fun buildSnapshotCursors(
        snapshot: SyncSnapshotEnvelope,
        peerDescriptors: List<DeviceDescriptor>,
        localDeviceId: String
    ): List<SyncPeerCursor> {
        val descById = peerDescriptors.associateBy { it.deviceId }
        val existingById = db.deviceSyncDao().getAllPeerCursors().associateBy { it.peerDeviceId }
        return snapshot.vectorClock.entries
            .filter { (peerId, _) -> peerId != localDeviceId }
            .map { (peerId, snapSeq) ->
                val desc = descById[peerId]
                val existing = existingById[peerId]
                SyncPeerCursor(
                    peerDeviceId = peerId,
                    displayName = desc?.displayName ?: existing?.displayName ?: peerId.take(8),
                    model = desc?.model ?: existing?.model ?: "BOOX",
                    lastAppliedSeq = maxOf(existing?.lastAppliedSeq ?: 0L, snapSeq),
                    appliedSnapshotEpoch = maxOf(existing?.appliedSnapshotEpoch ?: 0L, snapshot.epoch),
                    lastSeenAt = maxOf(desc?.lastSeenAt ?: 0L, existing?.lastSeenAt ?: 0L, snapshot.createdAtWallMs),
                    screenWidthPx = desc?.screenWidthPx ?: existing?.screenWidthPx ?: 0,
                    screenHeightPx = desc?.screenHeightPx ?: existing?.screenHeightPx ?: 0
                )
            }
    }

    private suspend inline fun <T> runWithRemoteApplyFlag(block: () -> T): T {
        onRemoteApplyStateChanged(true)
        return try {
            block()
        } finally {
            onRemoteApplyStateChanged(false)
        }
    }

    companion object {
        private const val TAG = "DeviceSyncEngine"
    }
}
