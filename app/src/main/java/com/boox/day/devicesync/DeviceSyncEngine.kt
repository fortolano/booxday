package com.boox.day.devicesync

import android.content.Context
import android.os.Build
import com.boox.day.diagnostics.Log
import com.boox.day.BuildConfig
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncEntityType
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.SyncOutboxOp
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.devicesync.transport.RemoteWriteResult
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.SyncTransportException
import com.boox.day.sync.SingleFlight
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import com.boox.day.data.db.DeviceSyncOpType
import kotlinx.serialization.json.encodeToJsonElement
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
 * - Split into small private suspend helpers so every method stays well below ART's 16,383 JIT limit.
 * - Skips rewriting our own device descriptor when nothing changed (prevents cross-tablet ping-pong).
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
        geometryProvider = geometryProvider,
        preSyncBaselinePending = { identityStore.preSyncBaselinePending },
        onPreSyncBaselineDone = { identityStore.preSyncBaselinePending = false }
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
    private val clock: () -> Long = System::currentTimeMillis,
    /** Notes that landed on top of each other, found while applying: told to the other tablets with the next upload. */
    private val overlapStore: com.boox.day.editor.MemoOverlapStore = com.boox.day.editor.MemoOverlapStore.get(context)
) {
    private val singleFlight = SingleFlight<String, SyncRunResult>(clock)
    private val json = Json { ignoreUnknownKeys = true }
    private val overlapJson = Json { encodeDefaults = true }

    private sealed class RootInitResult {
        data class Ready(val syncSpaceId: String, val manifest: SyncManifest) : RootInitResult()
        data class Abort(val result: SyncRunResult) : RootInitResult()
    }

    private data class PullAccumulator(
        val pagesTouched: LinkedHashSet<String> = LinkedHashSet(),
        val memoDaysTouched: LinkedHashSet<String> = LinkedHashSet(),
        val taskDaysTouched: LinkedHashSet<String> = LinkedHashSet(),
        val eventDaysTouched: LinkedHashSet<String> = LinkedHashSet(),
        val pulledFromPeers: LinkedHashSet<String> = LinkedHashSet(),
        var anySettingsChanged: Boolean = false,
        var totalPulledOps: Int = 0,
        var appliedSnapshotEpoch: Long? = null,
        /** A peer's batch was left for the next cycle: the peers must not be recorded as "seen". */
        var peerNeedsRetry: Boolean = false,
        var peerProblem: String? = null
    ) {
        fun addSummary(summary: RemoteApplySummary) {
            totalPulledOps += summary.appliedOps
            pagesTouched.addAll(summary.modifiedPageIds)
            memoDaysTouched.addAll(summary.modifiedMemoDays)
            taskDaysTouched.addAll(summary.modifiedTaskDays)
            eventDaysTouched.addAll(summary.modifiedEventDays)
            if (summary.settingsChanged) anySettingsChanged = true
        }
    }

    private data class PushStats(val pushedOps: Int, val pushedBatches: Int)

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
        applier.beginCycle()
        val deviceId = identityStore.ensureIdentity().deviceId
        DeviceSyncSchema.setCaptureEnabled(db, true)

        // Capture any pending local edits/tombstones BEFORE pulling so field-level HLCs and local
        // outbox ops exist during conflict merge (AC-3, AC-4, concurrent edit-vs-delete protection).
        // (On a device with no sync history the scanner stamps what it finds as "from before sync",
        // not as edited now: see DeviceSyncScanner.scan.)
        scanner.scan()

        val tempDir = File(context.cacheDir, "device_sync_tmp").apply { mkdirs() }

        return try {
            // 1-2. Ensure cloud BooxDay/Sync/ root, read manifest (zero duplicate reads), and list peer descriptors
            onProgress("Checking ${transport.providerId.displayName}")
            val rootInit = ensureRootAndManifest(deviceId)
            val (syncSpaceId, manifest) = when (rootInit) {
                is RootInitResult.Abort -> return rootInit.result
                is RootInitResult.Ready -> rootInit.syncSpaceId to rootInit.manifest
            }
            // Taken BEFORE the descriptors are read: a peer that uploads while this cycle runs must
            // still look "changed" at the next peek. (Taken after the pull, as it was, the new upload
            // was recorded as seen without ever being read, and stayed unread until that peer's next edit.)
            val peekBeforePull = runCatching { transport.peekPeerActivityFingerprint(deviceId) }.getOrNull()
            val peerDescriptors = transport.listDeviceDescriptors().mapNotNull { remote ->
                runCatching { SyncBatchCodec.decodeDeviceDescriptor(remote.jsonBytes) }.getOrNull()
            }
            val ownDescriptorSeq = peerDescriptors.firstOrNull { it.deviceId == deviceId }?.lastSeq ?: 0L
            // The cloud remembers this device's counter too (its descriptor, the last snapshot). A local
            // value below that (lost prefs, a turn-off under an older build) is raised before the
            // descriptor is written again, also when there is nothing to upload.
            val knownOwnSeq = maxOf(ownDescriptorSeq, manifest.vectorClock[deviceId] ?: 0L)
            if (knownOwnSeq > identityStore.lastUploadedSeq) identityStore.lastUploadedSeq = knownOwnSeq

            val pulled = PullAccumulator()

            // 3. Apply base snapshot if fresh joiner or dormant device
            val snapshotWaits = try {
                pullSnapshotIfNeeded(manifest, peerDescriptors, deviceId, allowMassDeletes, tempDir, pulled)?.let {
                    return it
                }
                snapshotFailures.remove(manifest.latestSnapshotEpoch)
                false
            } catch (e: SyncApplyDeferredException) {
                // The snapshot can't be placed yet (Tasks rows never measured here). The op files build
                // on it, so they wait too, but this tablet's own edits are still sent below.
                Log.i(TAG, "Snapshot waits: ${e.message}")
                pulled.peerNeedsRetry = true
                true
            } catch (e: SyncApplyFailedException) {
                snapshotFailures[manifest.latestSnapshotEpoch] = (snapshotFailures[manifest.latestSnapshotEpoch] ?: 0) + 1
                throw e
            }

            // 4. Pull incremental op batches from every active remote peer
            if (!snapshotWaits) {
                pullPeerBatches(peerDescriptors, deviceId, allowMassDeletes, forceListAllPeers, tempDir, pulled)?.let {
                    return it
                }
            }

            // 5. Optional blob download hook (Phase 5 BlobManager)
            onDownloadMissingBlobs?.invoke(transport)

            // 6. Trigger safe live UI reload (never restarts app; defers while stylus active)
            val combinedSummary = RemoteApplySummary(
                appliedOps = pulled.totalPulledOps,
                modifiedPageIds = pulled.pagesTouched,
                modifiedMemoDays = pulled.memoDaysTouched,
                modifiedTaskDays = pulled.taskDaysTouched,
                modifiedEventDays = pulled.eventDaysTouched,
                settingsChanged = pulled.anySettingsChanged
            )
            val reloadedImmediately = if (combinedSummary.hasChanges) {
                onProgress("Updating your pages")
                reloader.onRemoteApplyCommitted(combinedSummary)
            } else {
                true
            }

            // 7. Scan local deltas & push outbox batches
            scanner.scan()
            onUploadPendingBlobs?.invoke(transport)
            val pushStats = pushOutboxBatches(syncSpaceId, deviceId, tempDir, ownDescriptorSeq)

            // 8. Publish updated device descriptor ONLY when state changed (prevents empty-sync ping-pong)
            val selfDescriptor = publishSelfDescriptorIfNeeded(
                deviceId = deviceId,
                peerDescriptors = peerDescriptors,
                pulled = pulled,
                pushStats = pushStats
            )

            // 9. Persist HLC, record success, and remember what the peers looked like before the pull
            identityStore.lastHlc = hlc.current().format()
            identityStore.recordSyncSuccess(clock())
            // The cycle itself worked, but one tablet's updates could not be read: keep that visible.
            pulled.peerProblem?.let { identityStore.lastSyncError = it }
            if (pulled.peerNeedsRetry) {
                identityStore.lastRemotePeekFingerprint = null
            } else {
                peekBeforePull?.let { identityStore.lastRemotePeekFingerprint = it }
            }

            // 10. Optional opportunistic compaction hook (Phase 5 CompactionManager)
            val allDescriptors = peerDescriptors.filterNot { it.deviceId == deviceId } + selfDescriptor
            runCatching { onAfterSyncCompaction?.invoke(transport, manifest, allDescriptors) }
                .onFailure { Log.w(TAG, "Opportunistic compaction skipped: ${it.javaClass.simpleName}") }

            val elapsedMs = (clock() - startWallMs).coerceAtLeast(0L)
            Log.i(
                TAG,
                "Sync complete (${transport.providerId.wireKey}): pulled=${pulled.totalPulledOps} pushed=${pushStats.pushedOps} batches=${pushStats.pushedBatches} reloaded=$reloadedImmediately in ${elapsedMs}ms"
            )

            val updatedMemoCount = when {
                pulled.memoDaysTouched.isNotEmpty() -> pulled.memoDaysTouched.size
                pulled.taskDaysTouched.isEmpty() -> pulled.pagesTouched.size
                else -> 0
            }
            SyncRunResult.Success(
                pulledOps = pulled.totalPulledOps,
                pushedOps = pushStats.pushedOps,
                pushedBatches = pushStats.pushedBatches,
                appliedSnapshotEpoch = pulled.appliedSnapshotEpoch,
                uiReloadedImmediately = reloadedImmediately,
                updatedMemoPages = updatedMemoCount,
                updatedTaskDays = pulled.taskDaysTouched.size,
                updatedEventDays = pulled.eventDaysTouched.size,
                pulledFromPeerNames = pulled.pulledFromPeers.toList(),
                settingsUpdated = pulled.anySettingsChanged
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
        } catch (e: SyncTransportException.Offline) {
            // No network is normal on a tablet: the edits wait in the outbox. It is not counted
            // toward the "couldn't reach your cloud" badge.
            Log.i(TAG, "Sync postponed: offline")
            SyncRunResult.Failed(e.message ?: "Offline", e)
        } catch (e: Exception) {
            Log.w(TAG, "Sync failed: ${e.javaClass.simpleName}")
            identityStore.recordSyncFailure(e.message ?: e.javaClass.simpleName)
            SyncRunResult.Failed(e.message ?: e.javaClass.simpleName, e)
        }
    }

    private suspend fun ensureRootAndManifest(deviceId: String): RootInitResult {
        return when (val rootState = transport.ensureSyncRoot(identityStore.syncSpaceId)) {
            is SyncRootState.Ready -> {
                adoptSpace(rootState.syncSpaceId)
                identityStore.syncRootId = rootState.rootId
                val manifest = rootState.manifest
                    ?: transport.readManifest()?.content
                    ?: SyncManifest(
                        syncSpaceId = rootState.syncSpaceId,
                        createdAt = clock(),
                        createdByDeviceId = deviceId
                    )
                RootInitResult.Ready(rootState.syncSpaceId, manifest)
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
                        adoptSpace(newSpaceId)
                        identityStore.syncRootId = rootState.rootId
                        RootInitResult.Ready(newSpaceId, freshManifest)
                    }
                    is RemoteWriteResult.AlreadyExists, is RemoteWriteResult.PreconditionFailed -> {
                        val existing = transport.readManifest()?.content
                            ?: return RootInitResult.Abort(
                                SyncRunResult.Failed("Cloud manifest unreadable after concurrent init")
                            )
                        adoptSpace(existing.syncSpaceId)
                        identityStore.syncRootId = rootState.rootId
                        RootInitResult.Ready(existing.syncSpaceId, existing)
                    }
                }
            }
            is SyncRootState.TrashedOrMissing -> {
                identityStore.recordSyncFailure(rootState.message, SyncPausedReason.TRASHED_FOLDER)
                RootInitResult.Abort(SyncRunResult.Paused(SyncPausedReason.TRASHED_FOLDER, message = rootState.message))
            }
            is SyncRootState.AuthRequired -> {
                identityStore.recordSyncFailure(rootState.message, SyncPausedReason.AUTH_EXPIRED)
                RootInitResult.Abort(SyncRunResult.Paused(SyncPausedReason.AUTH_EXPIRED, message = rootState.message))
            }
            is SyncRootState.UnsupportedAccount -> {
                identityStore.recordSyncFailure(rootState.message)
                RootInitResult.Abort(SyncRunResult.UnsupportedAccount(rootState.message))
            }
        }
    }

    /**
     * The local cursors, entity hashes, tombstones and outbox describe ONE sync space. Joining another
     * (a different cloud account, or a fresh space after the folder was deleted) with the old ones
     * would skip the new peers' files and never upload what the old space already had.
     */
    private fun adoptSpace(spaceId: String) {
        val previous = identityStore.lastJoinedSpaceId
        if (previous != null && previous != spaceId) {
            Log.i(TAG, "Joined a different sync space: local sync bookkeeping starts over")
            resetLocalSyncTables(db)
            overlapStore.clearAll()
            identityStore.preSyncBaselinePending = true
            identityStore.lastRemotePeekFingerprint = null
        }
        if (previous != spaceId) identityStore.lastJoinedSpaceId = spaceId
        identityStore.syncSpaceId = spaceId
    }

    private suspend fun pullSnapshotIfNeeded(
        manifest: SyncManifest,
        peerDescriptors: List<DeviceDescriptor>,
        deviceId: String,
        allowMassDeletes: Boolean,
        tempDir: File,
        pulled: PullAccumulator
    ): SyncRunResult.Paused? {
        if (!shouldApplySnapshot(manifest, peerDescriptors, deviceId) || manifest.latestSnapshotEpoch <= 0) {
            return null
        }
        val snapshots = transport.listSnapshots()
        // The manifest names the file; a same-epoch file may be the leftover of a tablet that lost the race.
        val snapFile = snapshots.firstOrNull { it.fileName == manifest.latestSnapshotFile }
            ?: snapshots.firstOrNull { it.epoch == manifest.latestSnapshotEpoch }
            ?: snapshots.maxByOrNull { it.epoch }
            ?: return null

        onProgress("Downloading notes from ${transport.providerId.displayName}")
        val localTmp = File(tempDir, "snap_${UUID.randomUUID()}.json.gz")
        try {
            transport.downloadFile(snapFile.remoteIdOrPath, localTmp)
            val snapshot = SyncBatchCodec.decodeSnapshotFromFile(localTmp)
            val cursorsFromSnapshot = buildSnapshotCursors(snapshot, peerDescriptors, deviceId)
            // Strict like op files; only a snapshot that failed to write several times drops the bad op(s).
            val skipFailingOps = (snapshotFailures[snapshot.epoch] ?: 0) >= PEER_FAILURES_BEFORE_BACKOFF
            val out = runWithRemoteApplyFlag {
                applier.applySnapshot(snapshot, cursorsFromSnapshot, allowMassDeletes, skipFailingOps)
            }
            when (out) {
                is ApplyOutcome.MassDeletePaused -> {
                    identityStore.pendingMassDeleteCount = out.nonEmptyDeleteCount
                    identityStore.pausedReason = SyncPausedReason.MASS_DELETE_GUARD
                    return SyncRunResult.Paused(SyncPausedReason.MASS_DELETE_GUARD, out.nonEmptyDeleteCount)
                }
                is ApplyOutcome.Applied -> {
                    identityStore.appliedRestoreEpoch = maxOf(identityStore.appliedRestoreEpoch, snapshot.restoreEpoch)
                    pulled.appliedSnapshotEpoch = snapshot.epoch
                    pulled.addSummary(out.summary)
                    if (out.summary.appliedOps > 0) {
                        peerDescriptors
                            .filter { it.deviceId != deviceId }
                            .forEach { d ->
                                pulled.pulledFromPeers.add(
                                    DeviceIdentityStore.friendlyModelName(d.displayName.ifBlank { d.model })
                                )
                            }
                    }
                }
            }
        } finally {
            localTmp.delete()
        }
        return null
    }

    private suspend fun pullPeerBatches(
        peerDescriptors: List<DeviceDescriptor>,
        deviceId: String,
        allowMassDeletes: Boolean,
        forceListAllPeers: Boolean,
        tempDir: File,
        pulled: PullAccumulator
    ): SyncRunResult.Paused? {
        val syncDao = db.deviceSyncDao()
        val remotePeers = peerDescriptors.filter { it.deviceId != deviceId && it.active }
        val needDuplicateSeqRecovery = !identityStore.duplicateSeqRecoveredV1

        var allPeersRead = true
        for (peer in remotePeers) {
            val retryAt = peerRetryNotBefore[peer.deviceId]
            if (retryAt != null && clock() < retryAt) {
                allPeersRead = false
                continue
            }
            try {
                pullOnePeer(peer, needDuplicateSeqRecovery, allowMassDeletes, forceListAllPeers, tempDir, pulled)
                    ?.let { return it }
                peerFailures.remove(peer.deviceId)
                peerRetryNotBefore.remove(peer.deviceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SyncApplyDeferredException) {
                // Nothing is wrong with the file; this device isn't ready for it. Asked again next cycle.
                Log.i(TAG, "A peer's batch waits: ${e.message}")
                pulled.peerNeedsRetry = true
                allPeersRead = false
            } catch (e: Exception) {
                // The connection itself failing ends the cycle; a single listed file that is gone
                // (pruned between listing and download) is this one peer's matter.
                if (e is SyncTransportException &&
                    !(e is SyncTransportException.ServerError && e.statusCode == 404)
                ) {
                    throw e
                }
                allPeersRead = false
                // One tablet's unreadable or unwritable file must not stop this tablet from sending
                // its own edits or reading the other tablets. Its cursor did not move: the same file
                // is tried again, a few times at once and then every ten minutes.
                val failures = (peerFailures[peer.deviceId] ?: 0) + 1
                peerFailures[peer.deviceId] = failures
                Log.w(TAG, "Could not read a peer's batch (try $failures): ${e.javaClass.simpleName}")
                pulled.peerProblem = "Couldn't read updates from ${peer.displayName.ifBlank { peer.model }}"
                if (failures > PEER_FAILURES_BEFORE_BACKOFF) {
                    val at = clock() + PEER_RETRY_BACKOFF_MS
                    peerRetryNotBefore[peer.deviceId] = at
                    nextPeerRetryAt = at
                } else {
                    pulled.peerNeedsRetry = true
                }
            }
        }
        // The one-time re-read of old duplicate files counts as done only if every peer was read.
        if (needDuplicateSeqRecovery && allPeersRead) {
            identityStore.duplicateSeqRecoveredV1 = true
        }
        return null
    }

    private suspend fun pullOnePeer(
        peer: DeviceDescriptor,
        needDuplicateSeqRecovery: Boolean,
        allowMassDeletes: Boolean,
        forceListAllPeers: Boolean,
        tempDir: File,
        pulled: PullAccumulator
    ): SyncRunResult.Paused? {
        val syncDao = db.deviceSyncDao()
        run {
            val cursor = syncDao.getPeerCursor(peer.deviceId)
            val lastAppliedSeq = cursor?.lastAppliedSeq ?: 0L
            val recoverLegacyDuplicates = needDuplicateSeqRecovery && lastAppliedSeq > 0L
            val shouldList = forceListAllPeers || recoverLegacyDuplicates || cursor == null || peer.lastSeq > lastAppliedSeq
            if (!shouldList) {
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
                return null
            }

            val rawOpFiles = transport.listOpFiles(
                peer.deviceId,
                afterSeq = if (recoverLegacyDuplicates) 0L else lastAppliedSeq
            )
            val peerFriendlyName = DeviceIdentityStore.friendlyModelName(peer.displayName.ifBlank { peer.model })
            var announcedPeerDownload = false
            val bySeq = rawOpFiles.groupBy { it.seq }.toSortedMap()
            var currentSeq = lastAppliedSeq
            val currentSnapEpoch = cursor?.appliedSnapshotEpoch ?: pulled.appliedSnapshotEpoch ?: 0L

            var gapSeen = false
            for ((seq, groupUnsorted) in bySeq) {
                val isLegacyDuplicateRecovery = seq <= currentSeq && groupUnsorted.size > 1
                if (seq <= currentSeq && !isLegacyDuplicateRecovery) continue
                // A number is missing in front of this file (Dec 2026). Reading on would move the
                // cursor past a change this tablet never got, for good. The pull stops here and
                // looks again next time; a file that stays missing is passed (see mayPassGap).
                // Only where this tablet knows the number before it: at a first read a peer's
                // files may start anywhere (older ones are in the snapshot).
                if (!isLegacyDuplicateRecovery && currentSeq > 0 && seq > currentSeq + 1) {
                    gapSeen = true
                    if (!identityStore.mayPassGap(peer.deviceId, currentSeq + 1, clock())) {
                        throw SyncApplyDeferredException("update ${currentSeq + 1} of a peer is not listed yet (update $seq is)")
                    }
                    Log.w(TAG, "A peer's update ${currentSeq + 1} stays missing: reading on from $seq")
                    identityStore.clearGap(peer.deviceId)
                    gapSeen = false
                }
                val group = groupUnsorted.sortedBy { it.fileName }
                val filesToApply = if (isLegacyDuplicateRecovery) group.drop(1) else group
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
                        // A batch that failed to write several times is applied without the op(s) that
                        // can't be written, so a single bad op can't hold back everything after it.
                        val fileKey = "${peer.deviceId}/${opFile.fileName}"
                        val skipFailingOps = (fileFailures[fileKey] ?: 0) >= PEER_FAILURES_BEFORE_BACKOFF
                        val out = try {
                            runWithRemoteApplyFlag {
                                applier.applyBatch(
                                    envelope, cursorUpdate, allowMassDeletes, skipFailingOps,
                                    senderHasReadMySeq = peer.peerAcks[identityStore.ensureIdentity().deviceId]
                                )
                            }
                        } catch (e: SyncApplyFailedException) {
                            fileFailures[fileKey] = (fileFailures[fileKey] ?: 0) + 1
                            throw e
                        }
                        fileFailures.remove(fileKey)
                        when (out) {
                            is ApplyOutcome.MassDeletePaused -> {
                                identityStore.pendingMassDeleteCount = out.nonEmptyDeleteCount
                                identityStore.pausedReason = SyncPausedReason.MASS_DELETE_GUARD
                                return SyncRunResult.Paused(SyncPausedReason.MASS_DELETE_GUARD, out.nonEmptyDeleteCount)
                            }
                            is ApplyOutcome.Applied -> {
                                pulled.addSummary(out.summary)
                                if (out.summary.appliedOps > 0) {
                                    pulled.pulledFromPeers.add(peerFriendlyName)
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
            if (!gapSeen) identityStore.clearGap(peer.deviceId)
        }
        return null
    }

    /**
     * Uploads the outbox as numbered op files. Three rules keep peers from ever missing one:
     * - A number is never used twice. The next number comes from the highest of: what this device
     *   remembers, what its descriptor in the cloud says, and the files already in its cloud folder.
     * - A batch keeps its rows and its number once it is formed (`batchSeq`), and its file name is
     *   derived from them. A retry after a lost reply finds the file already there and skips it;
     *   edits made in between go into the NEXT file instead of a second file with the same number.
     * - A batch whose number turns out to be taken by other content gets a new number.
     */
    private suspend fun pushOutboxBatches(
        syncSpaceId: String,
        deviceId: String,
        tempDir: File,
        ownDescriptorSeq: Long
    ): PushStats {
        val syncDao = db.deviceSyncDao()
        if (syncDao.countOutboxOps() == 0) return PushStats(0, 0)

        onProgress("Sending your latest edits")
        val remoteOwn = transport.listOpFiles(deviceId, afterSeq = 0L)
        val remoteNames = remoteOwn.mapTo(HashSet()) { it.fileName }
        var lastSeq = maxOf(
            identityStore.lastUploadedSeq,
            ownDescriptorSeq,
            remoteOwn.maxOfOrNull { it.seq } ?: 0L
        )
        if (lastSeq != identityStore.lastUploadedSeq) identityStore.lastUploadedSeq = lastSeq

        val fieldHlcsLookup: (String, String) -> Map<String, String>? = { type, id ->
            if (type == DeviceSyncEntityType.STROKE) {
                null
            } else {
                syncDao.getMeta(type, id)?.fieldHlcsJson?.let { raw ->
                    runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()
                }
            }
        }
        val geometry = geometryProvider()
        val authorInfo = AuthorDeviceInfo(
            model = deviceModelName,
            canvasWidthPx = geometry.canvasWidthPx,
            canvasHeightPx = geometry.canvasHeightPx,
            physicalDpi = geometry.physicalDpi
        )
        var pushedOps = 0
        var pushedBatches = 0

        suspend fun upload(envelope: SyncBatchEnvelope, rowIds: List<Long>) {
            val fileName = SyncBatchCodec.opFileName(envelope.seq, envelope.batchId)
            val localTmp = File(tempDir, "up_${envelope.seq}_${UUID.randomUUID()}.json.gz")
            try {
                syncDao.assignBatchSeq(rowIds, envelope.seq)
                identityStore.descriptorDirty = true
                // Overlapping notes found since the last upload ride on this one (outside the ops
                // and their hash); they stay queued until an upload has arrived
                val overlapNotes = overlapStore.notesToSend()
                overlapStore.markRiding(envelope.seq, overlapNotes)
                SyncBatchCodec.encodeBatchToFile(
                    if (overlapNotes.isEmpty()) envelope
                    else envelope.copy(overlaps = overlapJson.encodeToJsonElement(overlapNotes)),
                    localTmp
                )
                transport.uploadOpFile(deviceId, fileName, localTmp)
                overlapStore.arrived(envelope.seq)
                overlapStore.clearSent(overlapNotes)
                overlapStore.recordUploaded(
                    envelope.seq, envelope.ops.filter { it.type == DeviceSyncOpType.STROKE_ADD }.map { it.entityId }
                )
                identityStore.lastUploadedSeq = envelope.seq
                syncDao.deleteOutboxByIds(rowIds)
                lastSeq = envelope.seq
                pushedOps += envelope.ops.size
                pushedBatches++
            } finally {
                localTmp.delete()
            }
        }

        fun pack(startSeq: Long, rows: List<SyncOutboxOp>) = SyncBatchCodec.packOutboxBatches(
            syncSpaceId = syncSpaceId,
            deviceId = deviceId,
            startSeq = startSeq,
            authorDevice = authorInfo,
            outboxOps = rows,
            nowMs = clock(),
            fieldHlcsLookup = fieldHlcsLookup
        ).map { (envelope, rowIds) ->
            envelope.copy(batchId = stableBatchId(deviceId, envelope.seq, envelope.ops.map { it.opId })) to rowIds
        }

        // 1. Batches formed by an earlier try: the upload may or may not have arrived.
        val formed = syncDao.getAllOutboxOps().filter { it.batchSeq != null }.groupBy { it.batchSeq!! }.toSortedMap()
        for ((seq, rows) in formed) {
            val rowIds = rows.map { it.id }
            val fileName = SyncBatchCodec.opFileName(seq, stableBatchId(deviceId, seq, rows.map { it.opId }))
            val repacked = if (seq == lastSeq + 1L) pack(seq, rows).singleOrNull() else null
            when {
                fileName in remoteNames -> {
                    // It did arrive: only the reply was lost.
                    identityStore.descriptorDirty = true
                    overlapStore.arrived(seq)
                    overlapStore.recordUploaded(
                        seq, rows.filter { it.opType == DeviceSyncOpType.STROKE_ADD }.map { it.entityId }
                    )
                    syncDao.deleteOutboxByIds(rowIds)
                    pushedOps += rows.size
                    pushedBatches++
                }
                repacked != null -> upload(repacked.first, repacked.second)
                else -> syncDao.assignBatchSeq(rowIds, null)
            }
        }

        // 2. Everything that is not in a batch yet
        val unbatched = syncDao.getAllOutboxOps().filter { it.batchSeq == null }
        for ((envelope, rowIds) in pack(lastSeq + 1L, unbatched)) {
            upload(envelope, rowIds)
        }
        return PushStats(pushedOps = pushedOps, pushedBatches = pushedBatches)
    }

    private suspend fun publishSelfDescriptorIfNeeded(
        deviceId: String,
        peerDescriptors: List<DeviceDescriptor>,
        pulled: PullAccumulator,
        pushStats: PushStats
    ): DeviceDescriptor {
        val geometry = geometryProvider()
        val syncDao = db.deviceSyncDao()
        val peerCursors = syncDao.getAllPeerCursors()
        val peerAcks = peerCursors.associate { it.peerDeviceId to it.lastAppliedSeq }
        val maxAppliedEpoch = maxOf(
            pulled.appliedSnapshotEpoch ?: 0L,
            peerCursors.maxOfOrNull { it.appliedSnapshotEpoch } ?: 0L
        )
        val nowMs = clock()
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
            lastSeenAt = nowMs,
            active = true
        )

        val existingSelf = peerDescriptors.firstOrNull { it.deviceId == deviceId }
        val descriptorChanged = existingSelf == null ||
            identityStore.descriptorDirty ||
            pushStats.pushedOps > 0 ||
            pulled.totalPulledOps > 0 ||
            existingSelf.displayName != selfDescriptor.displayName ||
            existingSelf.lastSeq != selfDescriptor.lastSeq ||
            existingSelf.appliedSnapshotEpoch != selfDescriptor.appliedSnapshotEpoch ||
            existingSelf.peerAcks != selfDescriptor.peerAcks ||
            !existingSelf.active ||
            (nowMs - existingSelf.lastSeenAt) >= DESCRIPTOR_HEARTBEAT_MS

        if (descriptorChanged) {
            identityStore.descriptorDirty = true
            transport.writeDeviceDescriptor(deviceId, SyncBatchCodec.encodeDeviceDescriptor(selfDescriptor))
            identityStore.descriptorDirty = false
        }
        return selfDescriptor
    }

    private suspend fun shouldApplySnapshot(
        manifest: SyncManifest,
        peerDescriptors: List<DeviceDescriptor>,
        localDeviceId: String
    ): Boolean {
        if (manifest.latestSnapshotEpoch <= 0) return false
        val syncDao = db.deviceSyncDao()
        val cursors = syncDao.getAllPeerCursors().associateBy { it.peerDeviceId }

        if (cursors.isEmpty() && peerDescriptors.any { it.deviceId != localDeviceId }) {
            return true
        }

        val maxLocalEpoch = cursors.values.maxOfOrNull { it.appliedSnapshotEpoch } ?: 0L
        // A restored backup was published for everyone: load it once (not every later snapshot too).
        if (manifest.restoreEpoch > identityStore.appliedRestoreEpoch && manifest.latestSnapshotEpoch > maxLocalEpoch) {
            return true
        }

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
        private const val DESCRIPTOR_HEARTBEAT_MS = 30 * 60_000L
        private const val PEER_FAILURES_BEFORE_BACKOFF = 3
        private const val PEER_RETRY_BACKOFF_MS = 10 * 60_000L

        // Per process: how often each peer's next batch failed, and when a peer in back-off is due again.
        private val peerFailures = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val fileFailures = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private val snapshotFailures = java.util.concurrent.ConcurrentHashMap<Long, Int>()
        private val peerRetryNotBefore = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** When a peer whose batch keeps failing should be tried again (0 = none); the runtime's peek watches it. */
        @Volatile var nextPeerRetryAt: Long = 0L
            private set

        fun peerRetryStarted() { nextPeerRetryAt = 0L }

        /** The same rows under the same number always give the same file name, so a retry can be recognised. */
        internal fun stableBatchId(deviceId: String, seq: Long, opIds: List<String>): String =
            UUID.nameUUIDFromBytes("$deviceId|$seq|${opIds.joinToString(",")}".toByteArray(Charsets.UTF_8)).toString()

        /**
         * Empties the device-local sync bookkeeping (never user content): the next scan queues
         * everything again and the next pull reads every peer from the start.
         */
        fun resetLocalSyncTables(db: AppDatabase) {
            db.runInTransaction {
                val syncDao = db.deviceSyncDao()
                syncDao.clearOutbox()
                syncDao.clearAllMeta()
                syncDao.clearAllTombstones()
                syncDao.clearAllPeerCursors()
                syncDao.clearAllBlobStates()
                // Task ink is sent from its originals: all of them are to be sent again
                db.taskInkOriginDao().clearAllHlc()
            }
        }
    }
}
