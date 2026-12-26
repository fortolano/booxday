package com.boox.day.devicesync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import com.boox.day.BuildConfig
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.devicesync.transport.GoogleDriveSyncTransport
import com.boox.day.devicesync.transport.OneDriveSyncTransport
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.WebDavSyncTransport
import com.boox.day.editor.DrawCanvas
import com.boox.day.security.AccountSecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class DeviceSyncUiStatus(
    val enabled: Boolean = false,
    val isSyncing: Boolean = false,
    val syncPhase: String? = null,
    val lastSyncSummary: String? = null,
    val provider: SyncProviderId? = null,
    val accountLabel: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val intervalHours: Int = DeviceIdentityStore.DEFAULT_INTERVAL_HOURS,
    val lastSyncAt: Long = 0L,
    val lastError: String? = null,
    val pausedReason: SyncPausedReason = SyncPausedReason.NONE,
    val pendingMassDeleteCount: Int = 0,
    val pendingOutboxCount: Int = 0,
    val updatesPending: Boolean = false,
    val peers: List<SyncPeerCursor> = emptyList()
)

data class CloudPreviewInfo(
    val rootState: SyncRootState,
    val remotePeerNames: List<String> = emptyList(),
    val localPageCount: Int = 0,
    val localTaskCount: Int = 0,
    val localEventCount: Int = 0
)

/**
 * Process-wide Multi-Device Sync coordinator & BOOX lifecycle hub (§9, §10).
 *
 * Guarantees:
 * - Strictly serialized single-flight sync loop across the entire process (zero overlapping
 *   `DeviceSyncEngine` runs, zero duplicate `manifest.json` or `seq` races).
 * - Runs all sync/recovery actions on process-wide `runtimeScope` so closing Settings or dialogs
 *   never cancels an active sync (`ForgottenCoroutineScopeException` is impossible).
 * - Coalesces local edits arriving mid-sync into one clean follow-up cycle.
 * - Ultra-lightweight metadata-only `peekAndPullIfChanged` (~500 B Drive list, zero downloads)
 *   for hands-off foreground freshness with near-zero battery/CPU impact.
 */
object DeviceSyncRuntime {
    private const val TAG = "DeviceSyncRuntime"
    private const val STARTUP_DELAY_MS = 2_500L
    private const val RESUME_PEEK_MIN_ELAPSED_MS = 5_000L
    private const val FALLBACK_FULL_PULL_ELAPSED_MS = 5 * 60_000L
    private const val NETWORK_CALLBACK_GRACE_MS = 3_000L

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    /** Orders "turn off" and "turn on" so a slow turn-off can never wipe a connection made after it. */
    private val connectionMutex = Mutex()
    private val syncQueueLock = Any()
    private val transportCacheLock = Any()

    private var activeSyncDeferred: Deferred<SyncRunResult>? = null
    private var followUpSyncRequested: Boolean = false
    private var followUpAllowMassDeletes: Boolean = false

    private var cachedTransportKey: String? = null
    private var cachedTransport: SyncTransport? = null

    private val _status = MutableStateFlow(DeviceSyncUiStatus())
    val status: StateFlow<DeviceSyncUiStatus> = _status.asStateFlow()

    /** Bumps whenever sync status/pause/error changes so `SettingsAttention` updates reactively. */
    private val _statusChanges = MutableStateFlow(0)
    val statusChanges: StateFlow<Int> = _statusChanges.asStateFlow()

    @Volatile private var watcher: DeviceSyncWatcher? = null
    @Volatile private var reloader: LiveCanvasReloader? = null
    @Volatile private var sharedHlc: HybridLogicalClock? = null
    @Volatile private var sharedHlcDeviceId: String? = null
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var networkCallbackRegisteredAtMs = 0L
    @Volatile private var networkWasLost = false
    @Volatile private var isForeground = false
    @Volatile private var lastPeekAttemptMs = 0L
    @Volatile private var activeDate: String? = null
    @Volatile private var activeMemoPageId: String? = null
    @Volatile private var lastStartedContext: Context? = null
    @Volatile private var lastSyncSummary: String? = null
    @Volatile private var lastAttentionReason: String? = null
    @Volatile private var attentionReasonKnown = false

    /** Tracks the currently open calendar day and Memo page ID for safe live reload & active-page protection. */
    fun updateActiveScreen(date: String?, memoPageId: String?) {
        activeDate = date
        activeMemoPageId = memoPageId
        flushDeferredReloadsIfIdle()
    }

    fun hasDeferredReloads(): Boolean = reloader?.hasDeferredReloads() == true

    /** The reload reads pages from the database, so it never runs on the caller's (main) thread. */
    fun flushDeferredReloadsIfIdle() {
        val r = reloader ?: return
        if (!r.hasDeferredReloads()) return
        runtimeScope.launch {
            runCatching { r.flushDeferredIfIdle() }
                .onFailure { Log.w(TAG, "Deferred reload failed: ${it.javaClass.simpleName}") }
        }
    }

    /**
     * Attention badge rule (§10.1):
     * Triggers ONLY on actionable problems (auth expired, trashed folder, paused mass-delete /
     * post-restore, or >= 3 consecutive sync failures). Never nags on normal offline drops.
     */
    fun attentionReason(context: Context): String? {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return null
        val store = DeviceIdentityStore.get(context)
        if (!store.syncEnabled) return null
        return when (store.pausedReason) {
            SyncPausedReason.AUTH_EXPIRED -> uiText(R.string.message_multi_device_sync_needs_you_to_sign_in)
            SyncPausedReason.TRASHED_FOLDER -> uiText(R.string.message_booxday_sync_folder_is_missing_in_cloud_storage)
            SyncPausedReason.MASS_DELETE_GUARD -> {
                val n = store.pendingMassDeleteCount.coerceAtLeast(1)
                uiText(R.string.message_multi_device_sync_paused_review_remote_deletions, n)
            }
            SyncPausedReason.POST_RESTORE -> uiText(R.string.message_multi_device_sync_paused_after_backup_restore)
            SyncPausedReason.NONE -> {
                if (store.consecutiveFailures >= 3) {
                    uiText(R.string.message_multi_device_sync_couldn_t_reach_your_cloud)
                } else {
                    null
                }
            }
        }
    }

    /** Called in `BooxDayApp.onCreate` — non-blocking, zero work when feature is off. */
    fun startIfOn(context: Context, appScope: CoroutineScope) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val app = context.applicationContext
        lastStartedContext = app
        // Off the main thread: this opens the database and the Keystore (BooxDayApp.onCreate calls it).
        runtimeScope.launch {
            runCatching {
                val store = DeviceIdentityStore.get(app)
                refreshStatusSnapshot(app)
                if (!store.syncEnabled) return@launch

                val db = AppDatabase.getDatabase(app)
                DeviceSyncSchema.setCaptureEnabled(db, true)
                startWatcher(app, db, appScope, initialScan = false)
                DeviceSyncScheduler.updatePeriodicSchedule(app, true, store.syncIntervalHours)
                registerWifiReconnectCallback(app)

                // Startup sync: wait 2.5 s after app launch so cold start & stylus open are never delayed (§9)
                delay(STARTUP_DELAY_MS)
                if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                    peekAndPullIfChanged(app, minElapsedMs = 0L, forceFullOnFirstStartup = true)
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "Sync start failed: ${it.javaClass.simpleName}")
            }
        }
    }

    /** Called in `MainActivity.onResume` — flushes deferred UI and performs a quiet lightweight peek/pull. */
    fun onActivityResumed(context: Context) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val app = context.applicationContext
        isForeground = true
        flushDeferredReloadsIfIdle()

        runtimeScope.launch {
            runCatching {
                val store = DeviceIdentityStore.get(app)
                if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) {
                    refreshStatusSnapshot(app)
                    return@launch
                }
                val didSync = peekAndPullIfChanged(app, minElapsedMs = RESUME_PEEK_MIN_ELAPSED_MS)
                if (!didSync) {
                    refreshStatusSnapshot(app)
                }
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) throw it
                Log.w(TAG, "Resume check failed: ${it.javaClass.simpleName}")
            }
        }
    }

    /**
     * Called in `MainActivity.onStop` — performs a fast best-effort in-process flush so edits made
     * seconds before sleeping upload immediately before BOOX freezes background jobs, falling back
     * to WorkManager if offline or interrupted.
     */
    fun onActivityStopped(context: Context) {
        isForeground = false
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val app = context.applicationContext

        runtimeScope.launch {
            val store = DeviceIdentityStore.get(app)
            if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) return@launch
            val scanned = runCatching { watcher?.scanNow() }.getOrNull()
            val pending = runCatching { AppDatabase.getDatabase(app).deviceSyncDao().countOutboxOps() }.getOrDefault(0)
            val hasWork = pending > 0 || (scanned != null && (scanned.enqueuedOps > 0 || scanned.stampedTombstones > 0))
            if (!hasWork) return@launch
            if (!isNetworkAvailable(app)) {
                DeviceSyncScheduler.enqueueOneTimeFlush(app)
                return@launch
            }
            val result = syncNow(app)
            if (result !is SyncRunResult.Success && result !is SyncRunResult.Paused) {
                DeviceSyncScheduler.enqueueOneTimeFlush(app)
            }
        }
    }

    /**
     * Ultra-lightweight foreground check (~500 byte Drive metadata list, zero file downloads).
     * Runs a full sync ONLY when local outbox has pending ops, a remote peer's descriptor changed,
     * or legacy duplicate-seq recovery hasn't run yet.
     *
     * Returns `true` if a sync ran and transferred remote or local changes.
     */
    suspend fun peekAndPullIfChanged(
        context: Context,
        minElapsedMs: Long = 30_000L,
        forceFullOnFirstStartup: Boolean = false
    ): Boolean = try {
        peekAndPull(context, minElapsedMs, forceFullOnFirstStartup)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Called from screen loops: one bad check must not end the loop (or the app).
        Log.w(TAG, "Peek failed: ${e.javaClass.simpleName}")
        false
    }

    private suspend fun peekAndPull(
        context: Context,
        minElapsedMs: Long,
        forceFullOnFirstStartup: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return@withContext false
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) return@withContext false
        if (isSyncInFlight()) return@withContext false
        if (DrawCanvas.isStylusActiveWithin(LiveCanvasReloader.STYLUS_IDLE_GUARD_MS)) return@withContext false

        val now = System.currentTimeMillis()
        if (minElapsedMs > 0L && (now - lastPeekAttemptMs) < minElapsedMs) return@withContext false
        if (!isNetworkAvailable(app)) return@withContext false
        lastPeekAttemptMs = now

        val db = AppDatabase.getDatabase(app)
        val pending = runCatching { db.deviceSyncDao().countOutboxOps() }.getOrDefault(0)
        // descriptorDirty: an upload went out but this device's descriptor doesn't say so yet, and
        // peers only look for new files when the descriptor changes.
        val peerRetryAt = DeviceSyncEngine.nextPeerRetryAt
        val peerRetryDue = peerRetryAt in 1..now
        if (peerRetryDue) DeviceSyncEngine.peerRetryStarted()
        if (pending > 0 || store.descriptorDirty || store.needsCoverageSnapshot || peerRetryDue || !store.duplicateSeqRecoveredV1) {
            val res = syncNow(app)
            return@withContext res is SyncRunResult.Success && (res.pulledOps > 0 || res.pushedOps > 0)
        }

        val transport = getOrBuildTransport(app, store) ?: return@withContext false
        val identity = store.ensureIdentity()
        val remoteFp = runCatching { transport.peekPeerActivityFingerprint(identity.deviceId) }.getOrNull()

        if (remoteFp != null) {
            val lastFp = store.lastRemotePeekFingerprint
            if (remoteFp == lastFp && !forceFullOnFirstStartup) {
                Log.d(TAG, "Lightweight peek: unchanged")
                return@withContext false
            }
            if (remoteFp == lastFp && forceFullOnFirstStartup && store.lastSyncAt > 0L) {
                Log.d(TAG, "Lightweight startup peek: unchanged")
                return@withContext false
            }
            Log.i(TAG, "Lightweight peek detected remote peer update; syncing")
            val res = syncNow(app)
            return@withContext res is SyncRunResult.Success && (res.pulledOps > 0 || res.pushedOps > 0)
        }

        // Fallback for transports without metadata peek
        if (forceFullOnFirstStartup || (now - store.lastSyncAt) >= FALLBACK_FULL_PULL_ELAPSED_MS) {
            val res = syncNow(app)
            return@withContext res is SyncRunResult.Success && (res.pulledOps > 0 || res.pushedOps > 0)
        }
        false
    }

    /**
     * Runs a full Pull -> Merge -> Apply -> Push sync cycle on process-wide `runtimeScope`.
     * Closing the caller's UI scope (e.g. dismissing Settings) never cancels the running sync.
     */
    suspend fun syncNow(
        context: Context,
        allowMassDeletes: Boolean = false
    ): SyncRunResult {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) {
            return SyncRunResult.Failed(uiText(R.string.message_multi_device_sync_is_disabled_in_this_build))
        }
        val app = context.applicationContext
        val deferred = enqueueOrJoinSync(app, allowMassDeletes)
        return try {
            deferred.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The cycle was stopped (sync turned off), not the caller: the caller's loop must live on.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            SyncRunResult.Failed(uiText(R.string.message_sync_was_stopped))
        }
    }

    private fun isSyncInFlight(): Boolean = synchronized(syncQueueLock) {
        activeSyncDeferred?.isActive == true
    }

    private fun enqueueOrJoinSync(app: Context, allowMassDeletes: Boolean): Deferred<SyncRunResult> {
        synchronized(syncQueueLock) {
            val existing = activeSyncDeferred
            if (existing != null && existing.isActive) {
                if (allowMassDeletes) followUpAllowMassDeletes = true
                followUpSyncRequested = true
                return existing
            }
            val job = runtimeScope.async {
                runSerializedSyncLoop(app, initialAllowMassDeletes = allowMassDeletes)
            }
            activeSyncDeferred = job
            return job
        }
    }

    private suspend fun runSerializedSyncLoop(app: Context, initialAllowMassDeletes: Boolean): SyncRunResult {
        var allowDeletes = initialAllowMassDeletes
        var lastResult: SyncRunResult = SyncRunResult.Failed(uiText(R.string.message_sync_did_not_run))
        try {
            while (true) {
                lastResult = syncMutex.withLock {
                    executeSingleSyncCycle(app, allowDeletes)
                }
                allowDeletes = false
                val shouldRunFollowUp = synchronized(syncQueueLock) {
                    if (followUpSyncRequested && lastResult is SyncRunResult.Success) {
                        followUpSyncRequested = false
                        allowDeletes = followUpAllowMassDeletes
                        followUpAllowMassDeletes = false
                        true
                    } else {
                        followUpSyncRequested = false
                        followUpAllowMassDeletes = false
                        activeSyncDeferred = null
                        false
                    }
                }
                if (!shouldRunFollowUp) break
            }
        } finally {
            synchronized(syncQueueLock) {
                if (activeSyncDeferred?.isActive != true) {
                    activeSyncDeferred = null
                }
                followUpSyncRequested = false
                followUpAllowMassDeletes = false
            }
        }
        return lastResult
    }

    private suspend fun executeSingleSyncCycle(
        app: Context,
        allowMassDeletes: Boolean
    ): SyncRunResult {
        val store = DeviceIdentityStore.get(app)
        if (!store.syncEnabled) {
            refreshStatusSnapshot(app, isSyncing = false)
            return SyncRunResult.Failed(uiText(R.string.message_multi_device_sync_is_turned_off))
        }
        val transport = try {
            getOrBuildTransport(app, store)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Cloud connection could not be built: ${e.javaClass.simpleName}")
            refreshStatusSnapshot(app, isSyncing = false)
            return SyncRunResult.Failed(e.message ?: e.javaClass.simpleName, e)
        } ?: run {
            store.recordSyncFailure(uiText(R.string.message_cloud_account_isn_t_configured), SyncPausedReason.AUTH_EXPIRED)
            refreshStatusSnapshot(app, isSyncing = false)
            return SyncRunResult.Paused(SyncPausedReason.AUTH_EXPIRED, message = uiText(R.string.message_cloud_account_isn_t_configured))
        }

        val providerName = store.syncTransport?.displayName ?: uiText(R.string.label_your_cloud)
        _status.value = _status.value.copy(
            isSyncing = true,
            syncPhase = uiText(R.string.label_checking, providerName),
            lastError = null
        )
        return try {
            val db = AppDatabase.getDatabase(app)
            val identity = store.ensureIdentity()
            val hlc = getOrCreateHlc(identity, store)
            val blobManager = BlobManager(app, db)
            val compactionManager = CompactionManager(app, db, store, hlc)
            val liveReloader = reloader ?: LiveCanvasReloader(
                context = app,
                db = db,
                activeDateProvider = { activeDate },
                activeMemoPageIdProvider = { activeMemoPageId }
            ).also { reloader = it }

            val engine = DeviceSyncEngine(
                context = app,
                db = db,
                identityStore = store,
                transport = transport,
                hlc = hlc,
                activeMemoPageIdProvider = { activeMemoPageId },
                onRemoteApplyStateChanged = { applying -> watcher?.setRemoteApplying(applying) },
                onProgress = { phase ->
                    _status.value = _status.value.copy(isSyncing = true, syncPhase = phase)
                },
                reloader = liveReloader,
                onUploadPendingBlobs = { blobManager.uploadPendingBlobs(it) },
                onDownloadMissingBlobs = { blobManager.downloadMissingBlobs(it) },
                onAfterSyncCompaction = { t, m, descs -> compactionManager.compactIfNeeded(t, m, descs) }
            )
            val result = engine.syncNow(allowMassDeletes = allowMassDeletes)
            when (result) {
                is SyncRunResult.Success -> {
                    lastSyncSummary = formatSyncSummary(result, providerName)
                }
                is SyncRunResult.Paused -> {
                    if (result.reason == SyncPausedReason.AUTH_EXPIRED || result.reason == SyncPausedReason.TRASHED_FOLDER) {
                        clearCachedTransport()
                    }
                }
                is SyncRunResult.Failed -> {
                    lastSyncSummary = null
                    if (result.cause != null && store.consecutiveFailures >= 2) {
                        clearCachedTransport()
                    }
                }
                else -> Unit
            }
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Anything thrown outside the engine's own handling must not crash the callers' coroutines.
            Log.w(TAG, "Sync cycle failed: ${e.javaClass.simpleName}")
            SyncRunResult.Failed(e.message ?: e.javaClass.simpleName, e)
        } finally {
            refreshStatusSnapshot(app, isSyncing = false)
        }
    }

    /** Probes cloud storage before enabling sync so the UI can show Scenario A / B / C merge preview. */
    suspend fun inspectCloudBeforeEnabling(
        context: Context,
        transport: SyncTransport
    ): CloudPreviewInfo = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val rootState = transport.ensureSyncRoot(expectedSpaceId = null)
        val peers = if (rootState is SyncRootState.Ready) {
            runCatching {
                transport.listDeviceDescriptors().mapNotNull { remote ->
                    runCatching { SyncBatchCodec.decodeDeviceDescriptor(remote.jsonBytes).displayName }.getOrNull()
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val strokeDao = db.strokeDao()
        val nonEmptyMemoPages = runCatching {
            val taskPageIds = db.taskDao().getAllTasks().mapTo(HashSet()) { it.pageId }
            db.pageDao().getAllPages().count { p ->
                p.id !in taskPageIds &&
                    (strokeDao.pageHasAnyContent(p.id) ||
                        !com.boox.day.data.model.PageBackgrounds.isPlain(p.background, p.backgroundType) ||
                        p.linkedEventId != null)
            }
        }.getOrDefault(0)
        CloudPreviewInfo(
            rootState = rootState,
            remotePeerNames = peers,
            localPageCount = nonEmptyMemoPages,
            localTaskCount = runCatching {
                db.taskDao().getAllTasks().count { DeviceSyncScanner.taskHasSyncableContent(it) }
            }.getOrDefault(0),
            localEventCount = runCatching {
                db.localEventDao().getAllEvents().count(DeviceSyncScanner::isStrictlyLocalEvent)
            }.getOrDefault(0)
        )
    }

    /** Activates Multi-Device Sync after setup confirmation and runs ONE clean serialized initial sync. */
    suspend fun enableAndStartSync(
        context: Context,
        provider: SyncProviderId,
        deviceName: String,
        googleEmail: String? = null,
        msalAccountId: String? = null,
        oneDriveEmail: String? = null,
        webDavUrl: String? = null,
        webDavUsername: String? = null,
        webDavPassword: String? = null,
        webDavCertSha256: String? = null
    ): SyncRunResult = runtimeScope.async {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        connectionMutex.withLock {
        store.ensureIdentity()
        store.deviceName = deviceName
        store.syncTransport = provider
        store.pausedReason = SyncPausedReason.NONE
        store.postRestorePending = false
        store.pendingMassDeleteCount = 0
        store.lastSyncError = null
        store.consecutiveFailures = 0
        store.lastRemotePeekFingerprint = null
        clearCachedTransport()

        when (provider) {
            SyncProviderId.GOOGLE_DRIVE -> {
                store.syncAccountEmail = googleEmail
            }
            SyncProviderId.ONEDRIVE -> {
                store.syncMsalAccountId = msalAccountId
                store.syncAccountEmail = oneDriveEmail
            }
            SyncProviderId.WEBDAV -> {
                store.syncWebDavUrl = webDavUrl
                store.syncWebDavUsername = webDavUsername
                store.syncWebDavCertSha256 = webDavCertSha256
                if (webDavPassword != null) {
                    AccountSecretStore.get(app).save(DeviceIdentityStore.WEBDAV_SECRET_ACCOUNT_ID, webDavPassword)
                }
            }
        }
        store.syncEnabled = true

        val db = AppDatabase.getDatabase(app)
        DeviceSyncSchema.setCaptureEnabled(db, true)
        // Start watcher WITHOUT initialScan so it doesn't race against the immediate syncNow() below
        startWatcher(app, db, runtimeScope, initialScan = false)
        DeviceSyncScheduler.updatePeriodicSchedule(app, true, store.syncIntervalHours)
        registerWifiReconnectCallback(app)
        refreshStatusSnapshot(app)
        }

        syncNow(app)
    }.await()

    fun updateIntervalHours(context: Context, hours: Int) {
        val app = context.applicationContext
        _status.value = _status.value.copy(intervalHours = hours)
        runtimeScope.launch {
            val store = DeviceIdentityStore.get(app)
            store.syncIntervalHours = hours
            DeviceSyncScheduler.updatePeriodicSchedule(app, store.syncEnabled, hours)
            refreshStatusSnapshot(app)
        }
    }

    fun renameThisDevice(context: Context, newName: String) {
        val app = context.applicationContext
        runtimeScope.launch {
            val store = DeviceIdentityStore.get(app)
            store.deviceName = newName
            refreshStatusSnapshot(app)
            if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                syncNow(app)
            }
        }
    }

    suspend fun removePeerDevice(context: Context, peerDeviceId: String) = runtimeScope.async {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        val transport = getOrBuildTransport(app, store)
        if (transport != null) {
            runCatching {
                val match = transport.listDeviceDescriptors().firstOrNull { it.deviceId == peerDeviceId }
                if (match != null) {
                    transport.deleteFile(match.remoteIdOrPath)
                }
            }
        }
        db.deviceSyncDao().deletePeerCursor(peerDeviceId)
        store.clearGap(peerDeviceId)
        store.lastRemotePeekFingerprint = null
        refreshStatusSnapshot(app)
    }.await()

    /**
     * Reads every other tablet's op files again from the start (never touches user content).
     * What this tablet knows about its own items (their time stamps) is kept: with it, an old file
     * read again changes nothing that is newer here, and anything that was missed before is filled in.
     * (Clearing that knowledge too, as before, let an older cloud version replace an edit this tablet
     * had already sent, because a tablet does not read its own files back.)
     */
    suspend fun forceFullResync(context: Context): SyncRunResult = runtimeScope.async {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        // After a restore the user chooses first what happens to the restored data: a re-sync
        // would lift that pause and send it out unasked
        if (store.pausedReason == SyncPausedReason.POST_RESTORE) {
            return@async SyncRunResult.Paused(SyncPausedReason.POST_RESTORE)
        }
        syncMutex.withLock {
            DeviceSyncEngine.preparePeerReplay(db, store)
            store.pausedReason = SyncPausedReason.NONE
            store.pendingMassDeleteCount = 0
            clearCachedTransport()
        }
        syncNow(app)
    }.await()

    /** Returns once no sync round is running (a restore waits here after it has paused sync). */
    suspend fun awaitSyncIdle() {
        syncMutex.withLock { }
    }

    /** Starts a fresh cloud sync space after `TRASHED_FOLDER` recovery confirmation. */
    suspend fun startFreshCloudSpace(context: Context): SyncRunResult = runtimeScope.async {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        syncMutex.withLock {
            DeviceSyncEngine.resetLocalSyncTables(db)
            store.clearGaps()
            store.preSyncBaselinePending = true
            store.syncSpaceId = null
            store.syncRootId = null
            // The upload counter is NOT reset: other tablets remember how far they read this device.
            store.lastRemotePeekFingerprint = null
            store.duplicateSeqRecoveredV1 = true
            store.pausedReason = SyncPausedReason.NONE
            lastSyncSummary = null
            clearCachedTransport()
        }
        syncNow(app)
    }.await()

    /** Keeps all local data untouched when user declines a mass-delete batch (turns sync off cleanly on this tablet). */
    fun keepLocalDataAfterMassDelete(context: Context) {
        turnOffSync(context)
    }

    /** Applies one of the 3 post-restore recovery choices (AC-11). */
    suspend fun resolvePostRestore(
        context: Context,
        choice: PostRestoreChoice
    ): SyncRunResult? = runtimeScope.async {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        when (choice) {
            PostRestoreChoice.KEEP_PAUSED -> {
                PostRestoreSyncGate.keepSyncPaused(store, disableSync = false)
                refreshStatusSnapshot(app)
                null
            }
            PostRestoreChoice.MERGE_WITH_CLOUD -> {
                PostRestoreSyncGate.mergeWithCurrentSyncedData(db, store)
                store.lastRemotePeekFingerprint = null
                refreshStatusSnapshot(app)
                syncNow(app)
            }
            PostRestoreChoice.UPDATE_OTHER_DEVICES -> {
                val transport = getOrBuildTransport(app, store)
                    ?: return@async SyncRunResult.Failed(uiText(R.string.message_cloud_account_isn_t_connected))
                val identity = store.ensureIdentity()
                val hlc = getOrCreateHlc(identity, store)
                val published = try {
                    PostRestoreSyncGate.updateOtherDevicesFromThisBackup(
                        context = app, db = db, identityStore = store, transport = transport, hlc = hlc
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@async SyncRunResult.Failed(uiText(R.string.message_could_not_verify_the_backup_sync_is_still), e)
                }
                if (published !is CompactionResult.Compacted) {
                    return@async SyncRunResult.Failed(uiText(R.string.message_could_not_publish_the_backup_sync_is_still))
                }
                store.lastRemotePeekFingerprint = null
                refreshStatusSnapshot(app)
                syncNow(app)
            }
        }
    }.await()

    enum class PostRestoreChoice { KEEP_PAUSED, MERGE_WITH_CLOUD, UPDATE_OTHER_DEVICES }

    /** Turns off Multi-Device Sync on this tablet without deleting local or cloud data. */
    fun turnOffSync(context: Context) {
        val app = context.applicationContext
        // The screen shows "off" at once; the work (Keystore, database, WorkManager) runs off the main
        // thread, after any cycle that is still running, so that cycle can't write the connection back.
        _status.value = _status.value.copy(enabled = false, isSyncing = false, syncPhase = null)
        watcher?.stop()
        watcher = null
        synchronized(syncQueueLock) { activeSyncDeferred }?.cancel()
        runtimeScope.launch {
            connectionMutex.withLock {
                syncMutex.withLock {
                    runCatching {
                        clearCachedTransport()
                        DeviceSyncScheduler.cancelAll(app)
                        val store = DeviceIdentityStore.get(app)
                        if (store.syncTransport == SyncProviderId.WEBDAV) {
                            runCatching { AccountSecretStore.get(app).delete(DeviceIdentityStore.WEBDAV_SECRET_ACCOUNT_ID) }
                        }
                        store.clearSyncConnection(keepDeviceIdentity = true)
                        lastSyncSummary = null
                        runCatching {
                            DeviceSyncSchema.setCaptureEnabled(AppDatabase.getDatabase(app), false)
                        }
                    }.onFailure { Log.w(TAG, "Turn off failed: ${it.javaClass.simpleName}") }
                    refreshStatusSnapshot(app, isSyncing = false)
                }
            }
        }
    }

    /** Privacy-safe diagnostics snippet (zero strokes, text, titles, tokens, or passwords). */
    fun buildDiagnosticsText(context: Context): String {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        val identity = store.ensureIdentity()
        val db = AppDatabase.getDatabase(app)
        val outbox = runCatching { db.deviceSyncDao().countOutboxOps() }.getOrDefault(-1)
        val peers = runCatching { db.deviceSyncDao().getAllPeerCursors() }.getOrDefault(emptyList())
        val geom = runCatching { LocalDeviceGeometry.fromDevice(app) }.getOrNull()
        return buildString {
            appendLine("BooxDay Multi-Device Sync Diagnostics")
            appendLine("App version: ${BuildConfig.VERSION_NAME}")
            appendLine("Device model: ${Build.MODEL}")
            appendLine("Device ID prefix: ${identity.deviceId.take(8)}")
            appendLine("Screen: ${geom?.canvasWidthPx ?: 0}x${geom?.canvasHeightPx ?: 0} (${geom?.physicalDpi ?: 0} dpi)")
            appendLine("Enabled: ${store.syncEnabled}")
            appendLine("Provider: ${store.syncTransport?.wireKey ?: "NONE"}")
            appendLine("Interval hours: ${store.syncIntervalHours}")
            appendLine("Paused reason: ${store.pausedReason.key}")
            appendLine("Last uploaded seq: ${store.lastUploadedSeq}")
            appendLine("Pending outbox ops: $outbox")
            appendLine("Consecutive failures: ${store.consecutiveFailures}")
            appendLine("Last error: ${store.lastSyncError ?: "none"}")
            appendLine("Descriptor waiting to be published: ${store.descriptorDirty}")
            appendLine("Last sync epoch ms: ${store.lastSyncAt}")
            appendLine("Connected peers: ${peers.size}")
            for (p in peers) {
                appendLine("  - ${p.model} (${p.peerDeviceId.take(8)}): seq=${p.lastAppliedSeq}, snap=${p.appliedSnapshotEpoch}")
            }
        }
    }

    fun buildConfiguredTransport(context: Context, store: DeviceIdentityStore = DeviceIdentityStore.get(context)): SyncTransport? {
        val app = context.applicationContext
        return when (store.syncTransport) {
            SyncProviderId.GOOGLE_DRIVE -> {
                val email = store.syncAccountEmail ?: return null
                GoogleDriveSyncTransport(
                    context = app,
                    accountEmail = email,
                    cachedSyncRootId = { store.syncRootId },
                    saveSyncRootId = { store.syncRootId = it }
                )
            }
            SyncProviderId.ONEDRIVE -> {
                val msalId = store.syncMsalAccountId ?: return null
                OneDriveSyncTransport.create(app, msalId)
            }
            SyncProviderId.WEBDAV -> {
                val url = store.syncWebDavUrl ?: return null
                val user = store.syncWebDavUsername ?: return null
                val pass = runCatching {
                    AccountSecretStore.get(app).read(DeviceIdentityStore.WEBDAV_SECRET_ACCOUNT_ID)
                }.getOrNull() ?: return null
                WebDavSyncTransport(
                    rawBaseUrl = url,
                    username = user,
                    password = pass,
                    pinnedCertSha256 = store.syncWebDavCertSha256
                )
            }
            null -> null
        }
    }

    private fun getOrBuildTransport(app: Context, store: DeviceIdentityStore): SyncTransport? {
        val key = when (store.syncTransport) {
            SyncProviderId.GOOGLE_DRIVE -> "GDRIVE:${store.syncAccountEmail.orEmpty()}:${store.syncRootId.orEmpty()}"
            SyncProviderId.ONEDRIVE -> "ONEDRIVE:${store.syncMsalAccountId.orEmpty()}"
            SyncProviderId.WEBDAV -> "WEBDAV:${store.syncWebDavUrl.orEmpty()}:${store.syncWebDavUsername.orEmpty()}:${store.syncWebDavCertSha256.orEmpty()}"
            null -> return null
        }
        synchronized(transportCacheLock) {
            if (cachedTransportKey == key && cachedTransport != null) {
                return cachedTransport
            }
            val built = buildConfiguredTransport(app, store) ?: return null
            cachedTransportKey = key
            cachedTransport = built
            return built
        }
    }

    private fun clearCachedTransport() {
        synchronized(transportCacheLock) {
            cachedTransportKey = null
            cachedTransport = null
        }
    }

    private fun getOrCreateHlc(identity: DeviceIdentityState, store: DeviceIdentityStore): HybridLogicalClock {
        val existing = sharedHlc
        if (existing != null && sharedHlcDeviceId == identity.deviceId) return existing
        // The stored value is written at the end of a good cycle only; stamps issued since (by a scan,
        // or in a cycle that failed) live in the database. Starting below them on a tablet whose
        // clock runs behind would make new edits look older than ones already sent.
        val issued = lastStartedContext?.let { ctx ->
            runCatching {
                val dao = AppDatabase.getDatabase(ctx).deviceSyncDao()
                HlcTimestamp.maxRaw(dao.maxMetaHlc(), dao.maxOutboxHlc())
            }.getOrNull()
        }
        val start = HlcTimestamp.maxRaw(store.lastHlc, issued).takeIf { it.isNotEmpty() }
        return HybridLogicalClock(identity.deviceId, initialLastHlc = start).also {
            sharedHlc = it
            sharedHlcDeviceId = identity.deviceId
        }
    }

    fun refreshStatusSnapshot(context: Context, isSyncing: Boolean = _status.value.isSyncing) {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        val identity = store.ensureIdentity()
        val db = runCatching { AppDatabase.getDatabase(app) }.getOrNull()
        val outbox = db?.let { runCatching { it.deviceSyncDao().countOutboxOps() }.getOrDefault(0) } ?: 0
        val peers = db?.let { runCatching { it.deviceSyncDao().getAllPeerCursors() }.getOrDefault(emptyList()) } ?: emptyList()
        val label = when (store.syncTransport) {
            SyncProviderId.GOOGLE_DRIVE -> store.syncAccountEmail.orEmpty()
            SyncProviderId.ONEDRIVE -> store.syncAccountEmail.orEmpty()
            SyncProviderId.WEBDAV -> store.syncWebDavUrl.orEmpty()
            null -> ""
        }
        _status.value = DeviceSyncUiStatus(
            enabled = store.syncEnabled,
            isSyncing = isSyncing,
            syncPhase = if (isSyncing) _status.value.syncPhase else null,
            lastSyncSummary = lastSyncSummary,
            provider = store.syncTransport,
            accountLabel = label,
            deviceId = identity.deviceId,
            // Shown, not stored: a name saved before 5 Dec 2026 is the raw model code ("Palma3"). Only that
            // untouched default is shown friendly; a name the user typed ("Go 6") stays exactly as typed.
            // 8 Dec 2026, Palma 3 audit.
            deviceName = if (identity.deviceName.trim() == android.os.Build.MODEL.trim()) {
                DeviceIdentityStore.friendlyModelName(identity.deviceName)
            } else {
                identity.deviceName
            },
            intervalHours = store.syncIntervalHours,
            lastSyncAt = store.lastSyncAt,
            lastError = store.lastSyncError,
            pausedReason = store.pausedReason,
            pendingMassDeleteCount = store.pendingMassDeleteCount,
            pendingOutboxCount = outbox,
            updatesPending = store.updatesPending,
            peers = peers.filter { it.lastSeenAt > 0L }
        )
        // Only what the Settings badge shows: this runs after every cycle, and each bump redraws the main screen.
        val reason = attentionReason(app)
        if (reason != lastAttentionReason || !attentionReasonKnown) {
            lastAttentionReason = reason
            attentionReasonKnown = true
            _statusChanges.value = _statusChanges.value + 1
        }
    }

    /** Formats a plain-English summary of what changed in a completed sync run (zero raw op/stroke counts). */
    fun formatSyncSummary(result: SyncRunResult.Success, providerName: String): String {
        if (result.updatesPending) return uiText(R.string.message_some_updates_are_waiting_booxday_will_retry)
        val didPull = result.pulledOps > 0 || result.appliedSnapshotEpoch != null
        val didPush = result.pushedOps > 0
        val peerSource = when (result.pulledFromPeerNames.size) {
            0 -> null
            1 -> result.pulledFromPeerNames.first()
            else -> uiText(R.string.message_your_other_tablets)
        }

        if (didPull && didPush) {
            return if (peerSource != null) {
                uiText(R.string.message_sent_your_edits_and_updated_from, peerSource)
            } else {
                uiText(R.string.message_sent_your_edits_and_pulled_updates)
            }
        }
        if (didPush) {
            return uiText(R.string.message_sent_your_latest_edits_to, providerName)
        }
        if (didPull) {
            val kinds = buildList {
                if (result.updatedMemoPages > 0) add(uiText(R.string.label_memos))
                if (result.updatedTaskDays > 0) add(uiText(R.string.label_tasks))
                if (result.updatedEventDays > 0) add(uiText(R.string.label_events))
            }
            val what = when (kinds.size) {
                1 -> uiText(R.string.label_updated, kinds[0])
                2 -> uiText(R.string.label_updated_and, kinds[0], kinds[1])
                3 -> uiText(R.string.message_updated_memos_tasks_and_events)
                else -> if (result.settingsUpdated) uiText(R.string.label_updated_settings) else uiText(R.string.message_got_latest_updates)
            }
            return if (peerSource != null) uiText(R.string.label_from, what, peerSource) else what
        }
        return uiText(R.string.message_everything_is_up_to_date)
    }

    private fun startWatcher(context: Context, db: AppDatabase, scope: CoroutineScope, initialScan: Boolean) {
        if (watcher != null) return
        val store = DeviceIdentityStore.get(context)
        val identity = store.ensureIdentity()
        val hlc = getOrCreateHlc(identity, store)
        val scanner = DeviceSyncScanner(
            context, db, identity.deviceId, hlc,
            preSyncBaselinePending = { store.preSyncBaselinePending },
            onPreSyncBaselineDone = { store.preSyncBaselinePending = false }
        )
        val newWatcher = DeviceSyncWatcher(
            db = db,
            scope = scope,
            scanner = scanner,
            onQueued = {
                if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                    if (isForeground) {
                        launchForegroundPushWithRetry(context)
                    } else {
                        DeviceSyncScheduler.enqueueOneTimeFlush(context)
                    }
                }
            }
        )
        watcher = newWatcher
        newWatcher.start(initialScan = initialScan)
    }

    private fun launchForegroundPushWithRetry(context: Context) {
        val app = context.applicationContext
        runtimeScope.launch {
            if (!isNetworkAvailable(app)) {
                // Not a failure: the edits wait in the outbox; the network callback and the job send them.
                DeviceSyncScheduler.enqueueOneTimeFlush(app)
                return@launch
            }
            Log.i(TAG, "Watcher queued local edits; pushing immediately")
            val first = syncNow(app)
            if (first is SyncRunResult.Success || first is SyncRunResult.Paused) return@launch

            // Always arm WorkManager fallback in case the tablet sleeps before retry finishes
            DeviceSyncScheduler.enqueueOneTimeFlush(app)
            val retryDelaysMs = longArrayOf(4_000L, 8_000L, 15_000L, 30_000L)
            for (waitMs in retryDelaysMs) {
                delay(waitMs)
                val store = DeviceIdentityStore.get(app)
                if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) return@launch
                val pending = runCatching { AppDatabase.getDatabase(app).deviceSyncDao().countOutboxOps() }.getOrDefault(0)
                if (pending <= 0) return@launch
                if (!isNetworkAvailable(app)) continue
                Log.i(TAG, "Retrying foreground push for $pending pending op(s)")
                val retry = syncNow(app)
                if (retry is SyncRunResult.Success || retry is SyncRunResult.Paused) return@launch
            }
        }
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerWifiReconnectCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        networkCallbackRegisteredAtMs = System.currentTimeMillis()
        networkWasLost = false
        runCatching {
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onLost(network: Network) {
                        networkWasLost = true
                    }

                    override fun onAvailable(network: Network) {
                        // Ignore Android's immediate initial callback when already online at registration
                        val elapsedSinceReg = System.currentTimeMillis() - networkCallbackRegisteredAtMs
                        if (!networkWasLost && elapsedSinceReg < NETWORK_CALLBACK_GRACE_MS) return
                        networkWasLost = false
                        if (!isForeground) return
                        val store = DeviceIdentityStore.get(context)
                        if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                            runtimeScope.launch { peekAndPullIfChanged(context, minElapsedMs = 5_000L) }
                        }
                    }
                }
            )
            networkCallbackRegistered = true
        }.onFailure {
            Log.w(TAG, "Network callback registration skipped: ${it.javaClass.simpleName}")
        }
    }
}
