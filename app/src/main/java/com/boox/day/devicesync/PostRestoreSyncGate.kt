package com.boox.day.devicesync

import android.content.Context
import com.boox.day.data.db.AppDatabase
import com.boox.day.devicesync.transport.SyncTransport

/**
 * Post-Backup-Restore Safety Gate (AC-11, §8.2).
 *
 * Restoring a manual backup NEVER automatically overwrites or deletes other synced tablets!
 * Instead, [ImportService] clears stale local sync metadata inside the guarded restore transaction
 * and invokes [markRestoreCompleted], pausing Multi-Device Sync with [SyncPausedReason.POST_RESTORE]
 * until the user explicitly chooses:
 * 1. [keepSyncPaused] — Stay offline / keep sync paused with the restored backup.
 * 2. [mergeWithCurrentSyncedData] — Merge restored local data with cloud sync state via HLC.
 * 3. [updateOtherDevicesFromThisBackup] — Promote this restored backup as a new `restoreEpoch` snapshot.
 */
object PostRestoreSyncGate {

    /**
     * Called by `ImportService` right after a full restore commits (before `PostRestore` restarts the app).
     * Pauses Multi-Device Sync if enabled so the app wakes up with an explicit user choice prompt.
     */
    fun markRestoreCompleted(context: Context, identityStore: DeviceIdentityStore = DeviceIdentityStore.get(context)) {
        if (!identityStore.syncEnabled) return
        identityStore.postRestorePending = true
        identityStore.pausedReason = SyncPausedReason.POST_RESTORE
    }

    /** Choice 1: Keep Multi-Device Sync paused (and optionally disable automatic sync). */
    fun keepSyncPaused(identityStore: DeviceIdentityStore, disableSync: Boolean = false) {
        identityStore.postRestorePending = false
        if (disableSync) {
            identityStore.syncEnabled = false
            identityStore.pausedReason = SyncPausedReason.NONE
        } else {
            identityStore.pausedReason = SyncPausedReason.POST_RESTORE
        }
    }

    /**
     * Choice 2: Merge the restored local backup cleanly with current cloud sync data.
     * Clears peer cursors and entity metadata so the next sync cycle pulls the cloud snapshot/ops
     * and merges them non-destructively with the restored local data via HLC.
     */
    fun mergeWithCurrentSyncedData(db: AppDatabase, identityStore: DeviceIdentityStore) {
        db.runInTransaction {
            val syncDao = db.deviceSyncDao()
            syncDao.clearOutbox()
            syncDao.clearAllMeta()
            syncDao.clearAllTombstones()
            syncDao.clearAllPeerCursors()
        }
        // What the backup holds is "from before": newer edits in the cloud win over it.
        identityStore.preSyncBaselinePending = true
        identityStore.postRestorePending = false
        identityStore.pausedReason = SyncPausedReason.NONE
    }

    /**
     * Choice 3: Update other devices from this restored backup by publishing a fresh snapshot
     * with an incremented `restoreEpoch` in `manifest.json`.
     */
    suspend fun updateOtherDevicesFromThisBackup(
        context: Context,
        db: AppDatabase,
        identityStore: DeviceIdentityStore,
        transport: SyncTransport,
        hlc: HybridLogicalClock,
        geometryProvider: () -> LocalDeviceGeometry = { LocalDeviceGeometry.fromDevice(context) },
        clock: () -> Long = System::currentTimeMillis
    ): CompactionResult {
        db.runInTransaction {
            val syncDao = db.deviceSyncDao()
            syncDao.clearOutbox()
            syncDao.clearAllMeta()
            syncDao.clearAllTombstones()
        }
        // Here the backup is meant to win: its content is stamped as edited now.
        identityStore.preSyncBaselinePending = false
        val manifest = transport.readManifest()?.content ?: SyncManifest(
            syncSpaceId = identityStore.syncSpaceId ?: java.util.UUID.randomUUID().toString(),
            createdAt = clock(),
            createdByDeviceId = identityStore.ensureIdentity().deviceId
        )
        val descriptors = transport.listDeviceDescriptors().mapNotNull {
            runCatching { SyncBatchCodec.decodeDeviceDescriptor(it.jsonBytes) }.getOrNull()
        }
        val compaction = CompactionManager(
            context = context,
            db = db,
            identityStore = identityStore,
            hlc = hlc,
            geometryProvider = geometryProvider,
            clock = clock
        )
        val result = compaction.compactIfNeeded(
            transport = transport,
            manifest = manifest,
            allDescriptors = descriptors,
            force = true,
            bumpRestoreEpoch = true
        )
        if (result is CompactionResult.Compacted) {
            identityStore.postRestorePending = false
            identityStore.pausedReason = SyncPausedReason.NONE
        }
        return result
    }
}
