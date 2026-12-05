package com.boox.day.devicesync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.boox.day.BuildConfig
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.DeviceSyncSchema
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.devicesync.transport.GoogleDriveSyncTransport
import com.boox.day.devicesync.transport.OneDriveSyncTransport
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.SyncTransport
import com.boox.day.devicesync.transport.WebDavSyncTransport
import com.boox.day.security.AccountSecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DeviceSyncUiStatus(
    val enabled: Boolean = false,
    val isSyncing: Boolean = false,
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
 * Drives all foreground/wake triggers (startup +2.5 s, `ON_RESUME`, Wi-Fi reconnect, pen-quiet
 * watcher, `onStop` WorkManager flush, manual Sync Now) and exposes lightweight state for
 * `MultiDeviceSyncDialog` and `SettingsAttention`.
 */
object DeviceSyncRuntime {
    private const val TAG = "DeviceSyncRuntime"
    private const val STARTUP_DELAY_MS = 2_500L
    private const val RESUME_MIN_ELAPSED_MS = 60_000L

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(DeviceSyncUiStatus())
    val status: StateFlow<DeviceSyncUiStatus> = _status.asStateFlow()

    /** Bumps whenever sync status/pause/error changes so `SettingsAttention` updates reactively. */
    private val _statusChanges = MutableStateFlow(0)
    val statusChanges: StateFlow<Int> = _statusChanges.asStateFlow()

    @Volatile private var watcher: DeviceSyncWatcher? = null
    @Volatile private var reloader: LiveCanvasReloader? = null
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var isForeground = false
    @Volatile private var lastStartedContext: Context? = null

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
            SyncPausedReason.AUTH_EXPIRED -> "Multi-Device Sync needs you to sign in again"
            SyncPausedReason.TRASHED_FOLDER -> "BooxDay/Sync folder is missing in cloud storage"
            SyncPausedReason.MASS_DELETE_GUARD -> {
                val n = store.pendingMassDeleteCount.coerceAtLeast(1)
                "Multi-Device Sync paused: review $n remote deletions"
            }
            SyncPausedReason.POST_RESTORE -> "Multi-Device Sync paused after backup restore"
            SyncPausedReason.NONE -> {
                if (store.consecutiveFailures >= 3) {
                    "Multi-Device Sync couldn't reach your cloud"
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
        val store = DeviceIdentityStore.get(app)
        refreshStatusSnapshot(app)
        if (!store.syncEnabled) return

        val db = AppDatabase.getDatabase(app)
        DeviceSyncSchema.setCaptureEnabled(db, true)
        startWatcher(app, db, appScope)
        DeviceSyncScheduler.updatePeriodicSchedule(app, true, store.syncIntervalHours)
        registerWifiReconnectCallback(app)

        // Startup sync: wait 2.5 s after app launch so cold start & stylus open are never delayed (§9)
        appScope.launch(Dispatchers.IO) {
            delay(STARTUP_DELAY_MS)
            if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                syncNow(app)
            }
        }
    }

    /** Called in `MainActivity.onResume` — refreshes deferred UI and runs a quiet pull/push if due. */
    fun onActivityResumed(context: Context) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val app = context.applicationContext
        isForeground = true
        reloader?.flushDeferredIfIdle()

        val store = DeviceIdentityStore.get(app)
        if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) {
            refreshStatusSnapshot(app)
            return
        }
        runtimeScope.launch {
            val db = AppDatabase.getDatabase(app)
            val elapsed = System.currentTimeMillis() - store.lastSyncAt
            val pending = runCatching { db.deviceSyncDao().countOutboxOps() }.getOrDefault(0)
            if (elapsed >= RESUME_MIN_ELAPSED_MS || pending > 0) {
                syncNow(app)
            } else {
                refreshStatusSnapshot(app)
            }
        }
    }

    /** Called in `MainActivity.onStop` — enqueues a one-time WorkManager flush before BOOX freezes app. */
    fun onActivityStopped(context: Context) {
        isForeground = false
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) return
        DeviceSyncScheduler.enqueueOneTimeFlush(app)
    }

    /** Runs a full Pull -> Merge -> Apply -> Push sync cycle safely off the main thread. */
    suspend fun syncNow(
        context: Context,
        allowMassDeletes: Boolean = false
    ): SyncRunResult = withContext(Dispatchers.IO) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) {
            return@withContext SyncRunResult.Failed("Multi-Device Sync is disabled in this build")
        }
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        if (!store.syncEnabled) {
            refreshStatusSnapshot(app)
            return@withContext SyncRunResult.Failed("Multi-Device Sync is turned off")
        }
        val transport = buildConfiguredTransport(app, store)
            ?: run {
                store.recordSyncFailure("Cloud account isn't configured", SyncPausedReason.AUTH_EXPIRED)
                refreshStatusSnapshot(app)
                return@withContext SyncRunResult.Paused(SyncPausedReason.AUTH_EXPIRED, message = "Cloud account isn't configured")
            }

        _status.value = _status.value.copy(isSyncing = true, lastError = null)
        try {
            val db = AppDatabase.getDatabase(app)
            val identity = store.ensureIdentity()
            val hlc = HybridLogicalClock(identity.deviceId, initialLastHlc = store.lastHlc)
            val blobManager = BlobManager(app, db)
            val compactionManager = CompactionManager(app, db, store, hlc)
            val liveReloader = reloader ?: LiveCanvasReloader(app, db).also { reloader = it }

            val engine = DeviceSyncEngine(
                context = app,
                db = db,
                identityStore = store,
                transport = transport,
                hlc = hlc,
                reloader = liveReloader,
                onUploadPendingBlobs = { blobManager.uploadPendingBlobs(it) },
                onDownloadMissingBlobs = { blobManager.downloadMissingBlobs(it) },
                onAfterSyncCompaction = { t, m, descs -> compactionManager.compactIfNeeded(t, m, descs) }
            )
            val result = engine.syncNow(allowMassDeletes = allowMassDeletes)
            result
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
        CloudPreviewInfo(
            rootState = rootState,
            remotePeerNames = peers,
            localPageCount = runCatching { db.pageDao().getAllPages().size }.getOrDefault(0),
            localTaskCount = runCatching {
                db.taskDao().getAllTasks().count { DeviceSyncScanner.taskHasSyncableContent(it) }
            }.getOrDefault(0),
            localEventCount = runCatching {
                db.localEventDao().getAllEvents().count(DeviceSyncScanner::isStrictlyLocalEvent)
            }.getOrDefault(0)
        )
    }

    /** Activates Multi-Device Sync after setup confirmation and immediately runs the initial sync. */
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
    ): SyncRunResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        store.ensureIdentity()
        store.deviceName = deviceName
        store.syncTransport = provider
        store.pausedReason = SyncPausedReason.NONE
        store.postRestorePending = false
        store.pendingMassDeleteCount = 0
        store.lastSyncError = null
        store.consecutiveFailures = 0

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
        startWatcher(app, db, runtimeScope)
        DeviceSyncScheduler.updatePeriodicSchedule(app, true, store.syncIntervalHours)
        registerWifiReconnectCallback(app)
        refreshStatusSnapshot(app)

        syncNow(app)
    }

    fun updateIntervalHours(context: Context, hours: Int) {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        store.syncIntervalHours = hours
        DeviceSyncScheduler.updatePeriodicSchedule(app, store.syncEnabled, hours)
        refreshStatusSnapshot(app)
    }

    fun renameThisDevice(context: Context, newName: String) {
        val app = context.applicationContext
        val store = DeviceIdentityStore.get(app)
        store.deviceName = newName
        refreshStatusSnapshot(app)
        if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
            runtimeScope.launch { syncNow(app) }
        }
    }

    suspend fun removePeerDevice(context: Context, peerDeviceId: String) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        val transport = buildConfiguredTransport(app, store)
        if (transport != null) {
            runCatching {
                val match = transport.listDeviceDescriptors().firstOrNull { it.deviceId == peerDeviceId }
                if (match != null) {
                    transport.deleteFile(match.remoteIdOrPath)
                }
            }
        }
        db.deviceSyncDao().deletePeerCursor(peerDeviceId)
        refreshStatusSnapshot(app)
    }

    /** Clears local cursors & entity metadata (never user content!) and runs a full reconciliation sync. */
    suspend fun forceFullResync(context: Context): SyncRunResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        db.runInTransaction {
            val syncDao = db.deviceSyncDao()
            syncDao.clearAllPeerCursors()
            syncDao.clearAllMeta()
        }
        store.pausedReason = SyncPausedReason.NONE
        store.pendingMassDeleteCount = 0
        syncNow(app)
    }

    /** Starts a fresh cloud sync space after `TRASHED_FOLDER` recovery confirmation. */
    suspend fun startFreshCloudSpace(context: Context): SyncRunResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val db = AppDatabase.getDatabase(app)
        val store = DeviceIdentityStore.get(app)
        db.runInTransaction {
            val syncDao = db.deviceSyncDao()
            syncDao.clearOutbox()
            syncDao.clearAllMeta()
            syncDao.clearAllTombstones()
            syncDao.clearAllPeerCursors()
        }
        store.syncSpaceId = null
        store.syncRootId = null
        store.lastUploadedSeq = 0L
        store.pausedReason = SyncPausedReason.NONE
        syncNow(app)
    }

    /** Applies one of the 3 post-restore recovery choices (AC-11). */
    suspend fun resolvePostRestore(
        context: Context,
        choice: PostRestoreChoice
    ): SyncRunResult? = withContext(Dispatchers.IO) {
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
                refreshStatusSnapshot(app)
                syncNow(app)
            }
            PostRestoreChoice.UPDATE_OTHER_DEVICES -> {
                val transport = buildConfiguredTransport(app, store)
                    ?: return@withContext SyncRunResult.Failed("Cloud account isn't connected")
                val identity = store.ensureIdentity()
                val hlc = HybridLogicalClock(identity.deviceId, initialLastHlc = store.lastHlc)
                PostRestoreSyncGate.updateOtherDevicesFromThisBackup(
                    context = app,
                    db = db,
                    identityStore = store,
                    transport = transport,
                    hlc = hlc
                )
                refreshStatusSnapshot(app)
                syncNow(app)
            }
        }
    }

    enum class PostRestoreChoice { KEEP_PAUSED, MERGE_WITH_CLOUD, UPDATE_OTHER_DEVICES }

    /** Turns off Multi-Device Sync on this tablet without deleting local or cloud data. */
    fun turnOffSync(context: Context) {
        val app = context.applicationContext
        watcher?.stop()
        watcher = null
        DeviceSyncScheduler.cancelAll(app)
        val store = DeviceIdentityStore.get(app)
        if (store.syncTransport == SyncProviderId.WEBDAV) {
            runCatching { AccountSecretStore.get(app).delete(DeviceIdentityStore.WEBDAV_SECRET_ACCOUNT_ID) }
        }
        store.clearSyncConnection(keepDeviceIdentity = true)
        runCatching {
            DeviceSyncSchema.setCaptureEnabled(AppDatabase.getDatabase(app), false)
        }
        refreshStatusSnapshot(app)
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
            provider = store.syncTransport,
            accountLabel = label,
            deviceId = identity.deviceId,
            deviceName = identity.deviceName,
            intervalHours = store.syncIntervalHours,
            lastSyncAt = store.lastSyncAt,
            lastError = store.lastSyncError,
            pausedReason = store.pausedReason,
            pendingMassDeleteCount = store.pendingMassDeleteCount,
            pendingOutboxCount = outbox,
            peers = peers
        )
        _statusChanges.value = _statusChanges.value + 1
    }

    private fun startWatcher(context: Context, db: AppDatabase, scope: CoroutineScope) {
        if (watcher != null) return
        val store = DeviceIdentityStore.get(context)
        val identity = store.ensureIdentity()
        val hlc = HybridLogicalClock(identity.deviceId, initialLastHlc = store.lastHlc)
        val scanner = DeviceSyncScanner(context, db, identity.deviceId, hlc)
        val newWatcher = DeviceSyncWatcher(
            db = db,
            scope = scope,
            scanner = scanner,
            onQueued = {
                if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                    if (isForeground) {
                        runtimeScope.launch { syncNow(context) }
                    } else {
                        DeviceSyncScheduler.enqueueOneTimeFlush(context)
                    }
                }
            }
        )
        watcher = newWatcher
        newWatcher.start()
    }

    private fun registerWifiReconnectCallback(context: Context) {
        if (networkCallbackRegistered) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (!isForeground) return
                        val store = DeviceIdentityStore.get(context)
                        if (store.syncEnabled && store.pausedReason == SyncPausedReason.NONE) {
                            runtimeScope.launch { syncNow(context) }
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
