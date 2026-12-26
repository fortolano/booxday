package com.boox.day.devicesync

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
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

    /** A restore that has begun: sync stands still. [cancel] when it ends without changing anything. */
    class RestoreInProgress internal constructor(
        private val identityStore: DeviceIdentityStore,
        private val reasonBefore: SyncPausedReason,
        private val pendingBefore: Boolean
    ) {
        /** The restore failed and nothing was changed: sync goes on as it was. */
        fun cancel() {
            identityStore.savePause(reasonBefore, pendingBefore)
        }
    }

    /**
     * Called by `ImportService` BEFORE it changes a row. Sync is paused on disk first, then a round
     * that is already running is left to end. From here no round can read or send a database that
     * is half restored, and if the process ends at any later point, sync still waits for the
     * user's choice. Null when sync is off; throws when the pause could not be saved.
     */
    suspend fun beginRestore(
        context: Context,
        identityStore: DeviceIdentityStore = DeviceIdentityStore.get(context),
        awaitSyncIdle: suspend () -> Unit = { DeviceSyncRuntime.awaitSyncIdle() }
    ): RestoreInProgress? {
        if (!identityStore.syncEnabled) return null
        val begun = RestoreInProgress(identityStore, identityStore.pausedReason, identityStore.postRestorePending)
        check(identityStore.pauseAfterRestore()) { uiText(R.string.recovery_pause_failed) }
        awaitSyncIdle()
        return begun
    }

    /**
     * Called by `ImportService` right after a full restore commits (before `PostRestore` restarts the app).
     * Pauses Multi-Device Sync if enabled so the app wakes up with an explicit user choice prompt.
     */
    fun markRestoreCompleted(context: Context, identityStore: DeviceIdentityStore = DeviceIdentityStore.get(context)) {
        if (!identityStore.syncEnabled) return
        identityStore.pauseAfterRestore()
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
        val manifest = transport.readManifest()?.content ?: SyncManifest(
            syncSpaceId = identityStore.syncSpaceId ?: java.util.UUID.randomUUID().toString(),
            createdAt = clock(),
            createdByDeviceId = identityStore.ensureIdentity().deviceId
        )
        if (!SyncBatchCodec.supportsManifest(manifest)) {
            return CompactionResult.Aborted(uiText(R.string.message_update_booxday_to_read_this_sync_folder))
        }
        val descriptors = transport.listDeviceDescriptors().map {
            SyncBatchCodec.readCompatibleDescriptor(it)
                ?: return CompactionResult.Aborted(uiText(R.string.message_could_not_read_another_device_s_sync_information))
        }
        val syncDao = db.deviceSyncDao()
        val lastQueued = syncDao.lastOutboxId()
        val restoreHlc = hlc.tick().format()
        val compaction = CompactionManager(
            context = context,
            db = db,
            identityStore = identityStore,
            hlc = hlc,
            geometryProvider = geometryProvider,
            clock = clock
        )
        // The watcher may see edits during the upload. Those are new even on a fresh install.
        val priorBaseline = identityStore.preSyncBaselinePending
        identityStore.preSyncBaselinePending = false
        val result = try {
            compaction.compactIfNeeded(
                transport = transport,
                manifest = manifest,
                allDescriptors = descriptors,
                force = true,
                restoreHlc = restoreHlc
            )
        } catch (e: Exception) {
            identityStore.preSyncBaselinePending = priorBaseline
            throw e
        }
        if (result is CompactionResult.Compacted) {
            db.runInTransaction {
                syncDao.clearOutboxThrough(lastQueued)
                syncDao.clearMetaBeforeRestore(restoreHlc)
                syncDao.clearStampedDeletesBeforeRestore(restoreHlc)
            }
            identityStore.lastHlc = hlc.current().format()
            identityStore.postRestorePending = false
            identityStore.pausedReason = SyncPausedReason.NONE
        } else {
            identityStore.preSyncBaselinePending = priorBaseline
        }
        return result
    }
}
