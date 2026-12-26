package com.boox.day.devicesync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/** Supported Multi-Device Sync v1 transports (Owner Decision D3). */
enum class SyncProviderId(val wireKey: String, val displayName: String) {
    GOOGLE_DRIVE("GOOGLE_DRIVE", "Google Drive"),
    ONEDRIVE("ONEDRIVE", "OneDrive"),
    WEBDAV("WEBDAV", "WebDAV / Nextcloud");

    companion object {
        fun fromKey(key: String?): SyncProviderId? = values().firstOrNull { it.wireKey == key }
    }
}

/** Explicit pause reasons requiring user attention before automatic sync resumes. */
enum class SyncPausedReason(val key: String) {
    NONE("NONE"),
    TRASHED_FOLDER("TRASHED_FOLDER"),
    MASS_DELETE_GUARD("MASS_DELETE_GUARD"),
    AUTH_EXPIRED("AUTH_EXPIRED"),
    POST_RESTORE("POST_RESTORE");

    companion object {
        fun fromKey(key: String?): SyncPausedReason = values().firstOrNull { it.key == key } ?: NONE
    }
}

data class DeviceIdentityState(
    val deviceId: String,
    val deviceName: String,
    val wasClonedReset: Boolean
)

/**
 * Device-local Multi-Device Sync preferences and Keystore-bound device identity (§5.3).
 *
 * Stored in `SharedPreferences("device_sync")` (excluded from Android Auto Backup and OEM device
 * transfer in both `backup_rules.xml` and `data_extraction_rules.xml`). Additionally binds
 * `device_id` with an Android Keystore HMAC-SHA256 key (`booxday_device_sync_bind_v1`, never
 * exported or transferred) so if an OEM backup ever clones `device_sync.xml` to a second tablet,
 * verification fails and BooxDay automatically mints a fresh `device_id` with `last_uploaded_seq = 0`.
 */
class DeviceIdentityStore internal constructor(
    private val prefs: SharedPreferences,
    private val hmacSigner: HmacSigner,
    private val defaultModelName: () -> String = ::defaultDeviceLabel,
    private val uuidGenerator: () -> String = { UUID.randomUUID().toString() }
) {
    internal fun interface HmacSigner {
        fun sign(data: ByteArray): ByteArray?
    }

    /**
     * Returns this device's verified identity. If missing or cloned from another device (HMAC
     * mismatch), mints a fresh `device_id` and resets `last_uploaded_seq = 0` to protect the
     * single-writer invariant on `Sync/ops/<deviceId>/`.
     */
    fun ensureIdentity(): DeviceIdentityState {
        val existingId = prefs.getString(KEY_DEVICE_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
        val existingHmac = prefs.getString(KEY_KEYSTORE_BINDING_HMAC, null)?.trim()?.takeIf { it.isNotEmpty() }
        val existingName = prefs.getString(KEY_DEVICE_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultModelName()

        if (existingId != null) {
            // The Keystore can fail for a moment (busy, locked). That is "can't check", not "cloned":
            // minting a new id then would turn this tablet into a second device with a new op folder.
            val expected = computeBindingHmac(existingId)
                ?: return DeviceIdentityState(existingId, existingName, wasClonedReset = false)
            if (existingHmac == null) {
                // Minted while the Keystore was unavailable: bind it now that it works.
                prefs.edit().putString(KEY_KEYSTORE_BINDING_HMAC, expected).commit()
                return DeviceIdentityState(existingId, existingName, wasClonedReset = false)
            }
            if (MessageDigest.isEqual(
                    expected.toByteArray(Charsets.UTF_8),
                    existingHmac.toByteArray(Charsets.UTF_8)
                )
            ) {
                return DeviceIdentityState(existingId, existingName, wasClonedReset = false)
            }
            // Keystore binding mismatch => prefs were cloned from another device or keystore was wiped!
            Log.w(TAG, "Device identity binding mismatch detected; minting fresh deviceId and resetting seq")
            return mintFreshIdentity(existingName, wasClonedReset = true)
        }

        // Fresh install => mint new identity
        return mintFreshIdentity(existingName, wasClonedReset = false)
    }

    private fun mintFreshIdentity(deviceName: String, wasClonedReset: Boolean): DeviceIdentityState {
        val freshId = uuidGenerator()
        val hmac = computeBindingHmac(freshId)
        prefs.edit().apply {
            putString(KEY_DEVICE_ID, freshId)
            putString(KEY_DEVICE_NAME, deviceName)
            if (hmac != null) putString(KEY_KEYSTORE_BINDING_HMAC, hmac)
            else remove(KEY_KEYSTORE_BINDING_HMAC)
            putLong(KEY_LAST_UPLOADED_SEQ, 0L)
            remove(KEY_SYNC_ROOT_ID)
            remove(KEY_LAST_HLC)
            remove(KEY_LAST_JOINED_SPACE_ID)
            remove(KEY_DESCRIPTOR_DIRTY)
            remove(KEY_APPLIED_RESTORE_EPOCH)
            remove(KEY_PRE_SYNC_BASELINE_PENDING)
            commit()
        }
        return DeviceIdentityState(freshId, deviceName, wasClonedReset = wasClonedReset)
    }

    private fun computeBindingHmac(deviceId: String): String? {
        val digest = runCatching { hmacSigner.sign("booxday-sync-id:$deviceId".toByteArray(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null)?.trim()?.takeIf { it.isNotEmpty() } ?: defaultModelName()
        set(value) {
            val cleaned = value.trim().ifEmpty { defaultModelName() }
            prefs.edit().putString(KEY_DEVICE_NAME, cleaned).apply()
        }

    var syncEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYNC_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply() }

    var syncTransport: SyncProviderId?
        get() = SyncProviderId.fromKey(prefs.getString(KEY_SYNC_TRANSPORT, null))
        set(value) {
            prefs.edit().apply {
                if (value != null) putString(KEY_SYNC_TRANSPORT, value.wireKey)
                else remove(KEY_SYNC_TRANSPORT)
                apply()
            }
        }

    var syncAccountEmail: String?
        get() = prefs.getString(KEY_SYNC_ACCOUNT_EMAIL, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_ACCOUNT_EMAIL, value).apply() }

    var syncMsalAccountId: String?
        get() = prefs.getString(KEY_SYNC_MSAL_ACCOUNT_ID, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_MSAL_ACCOUNT_ID, value).apply() }

    var syncWebDavUrl: String?
        get() = prefs.getString(KEY_SYNC_WEBDAV_URL, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_WEBDAV_URL, value).apply() }

    var syncWebDavUsername: String?
        get() = prefs.getString(KEY_SYNC_WEBDAV_USERNAME, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_WEBDAV_USERNAME, value).apply() }

    var syncWebDavCertSha256: String?
        get() = prefs.getString(KEY_SYNC_WEBDAV_CERT_SHA256, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_WEBDAV_CERT_SHA256, value).apply() }

    var syncSpaceId: String?
        get() = prefs.getString(KEY_SYNC_SPACE_ID, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_SPACE_ID, value).apply() }

    var syncRootId: String?
        get() = prefs.getString(KEY_SYNC_ROOT_ID, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SYNC_ROOT_ID, value).apply() }

    /**
     * Highest op-file number this device has ever uploaded. It only goes up, for the whole life of
     * the device id: peers skip every file at or below the number they applied, so a reused number
     * is a batch they never read. Written with `commit()` (off the main thread) so a crash right
     * after an upload can't lose it.
     */
    var lastUploadedSeq: Long
        get() = prefs.getLong(KEY_LAST_UPLOADED_SEQ, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_UPLOADED_SEQ, value).commit() }

    // An unused sequence prefix or a damaged upload reissued at a new number requires
    // a verified baseline. A failed upload leaves this request pending for the next sync.
    var needsCoverageSnapshot: Boolean
        get() = syncSpaceId?.let { it == prefs.getString(KEY_COVERAGE_SPACE, null) } == true
        set(value) { prefs.edit().putString(KEY_COVERAGE_SPACE, if (value) syncSpaceId else null).commit() }

    // Only the digest of a fully downloaded, unreadable batch is needed across retries.
    var damagedUpload: String?
        get() = prefs.getString(KEY_DAMAGED_UPLOAD, null)
        set(value) { prefs.edit().putString(KEY_DAMAGED_UPLOAD, value).apply() }

    /** The sync space the local cursors, entity hashes and outbox belong to (kept when sync is turned off). */
    var lastJoinedSpaceId: String?
        get() = prefs.getString(KEY_LAST_JOINED_SPACE_ID, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_LAST_JOINED_SPACE_ID, value).commit() }

    /**
     * True from the moment an op file is uploaded (or peer ops are applied) until this device's
     * descriptor in the cloud says so. Peers only look for new op files when the descriptor changes,
     * so a descriptor write that failed must be repeated even when there is nothing else to sync.
     */
    var descriptorDirty: Boolean
        get() = prefs.getBoolean(KEY_DESCRIPTOR_DIRTY, false)
        set(value) { prefs.edit().putBoolean(KEY_DESCRIPTOR_DIRTY, value).commit() }

    var lastHlc: String?
        get() = prefs.getString(KEY_LAST_HLC, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_LAST_HLC, value).apply() }

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply() }

    var lastSyncError: String?
        get() = prefs.getString(KEY_LAST_SYNC_ERROR, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_LAST_SYNC_ERROR, value).apply() }

    var consecutiveFailures: Int
        get() = prefs.getInt(KEY_CONSECUTIVE_FAILURES, 0)
        set(value) { prefs.edit().putInt(KEY_CONSECUTIVE_FAILURES, value).apply() }

    var pausedReason: SyncPausedReason
        get() = SyncPausedReason.fromKey(prefs.getString(KEY_PAUSED_REASON, null))
        set(value) { prefs.edit().putString(KEY_PAUSED_REASON, value.key).apply() }

    /** Sync interval in hours: 1, 4, or 0 (Manual + on open). */
    var syncIntervalHours: Int
        get() = prefs.getInt(KEY_SYNC_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS)
        set(value) { prefs.edit().putInt(KEY_SYNC_INTERVAL_HOURS, value).apply() }

    var postRestorePending: Boolean
        get() = prefs.getBoolean(KEY_POST_RESTORE_PENDING, false)
        set(value) { prefs.edit().putBoolean(KEY_POST_RESTORE_PENDING, value).apply() }

    /**
     * Sync waits for the user's choice after a backup was restored. Saved before this returns
     * (`commit`, not `apply`): the app restarts right after a restore, and a write still waiting in
     * the background is lost when the process ends. Then sync ran unasked after the restart.
     */
    fun pauseAfterRestore(): Boolean = savePause(SyncPausedReason.POST_RESTORE, postRestorePending = true)

    /** Both values in one write that is on disk when this returns; false when it could not be saved. */
    fun savePause(reason: SyncPausedReason, postRestorePending: Boolean): Boolean =
        prefs.edit()
            .putBoolean(KEY_POST_RESTORE_PENDING, postRestorePending)
            .putString(KEY_PAUSED_REASON, reason.key)
            .commit()

    var lastCompactionAt: Long
        get() = prefs.getLong(KEY_LAST_COMPACTION_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_LAST_COMPACTION_AT, value).apply() }

    /**
     * True while the next full scan is the first look at content that existed before this device
     * had any sync history (sync just turned on for the first time, a different space joined,
     * full re-sync, "merge with synced data" after a restore). Null: never decided on this install.
     */
    var preSyncBaselinePending: Boolean?
        get() = if (prefs.contains(KEY_PRE_SYNC_BASELINE_PENDING)) prefs.getBoolean(KEY_PRE_SYNC_BASELINE_PENDING, false) else null
        set(value) {
            prefs.edit().apply {
                if (value == null) remove(KEY_PRE_SYNC_BASELINE_PENDING) else putBoolean(KEY_PRE_SYNC_BASELINE_PENDING, value)
                commit()
            }
        }

    /** The newest "restored backup replaces everything" snapshot this device has loaded (or made). */
    var appliedRestoreEpoch: Long
        get() = prefs.getLong(KEY_APPLIED_RESTORE_EPOCH, 0L)
        set(value) { prefs.edit().putLong(KEY_APPLIED_RESTORE_EPOCH, value).apply() }

    var pendingMassDeleteCount: Int
        get() = prefs.getInt(KEY_PENDING_MASS_DELETE_COUNT, 0)
        set(value) { prefs.edit().putInt(KEY_PENDING_MASS_DELETE_COUNT, value).apply() }

    /** One-time flag after recovering any legacy duplicate-seq op batches on existing sync spaces. */
    var duplicateSeqRecoveredV1: Boolean
        get() = prefs.getBoolean(KEY_DUPLICATE_SEQ_RECOVERED_V1, false)
        set(value) { prefs.edit().putBoolean(KEY_DUPLICATE_SEQ_RECOVERED_V1, value).apply() }

    /** Cached lightweight metadata fingerprint of remote peer descriptors (zero-download foreground peek). */
    var lastRemotePeekFingerprint: String?
        // An empty string is a real value ("no other tablet yet"); dropping it made every peek look changed.
        get() = prefs.getString(KEY_LAST_REMOTE_PEEK_FP, null)
        set(value) {
            prefs.edit().apply {
                if (value != null) putString(KEY_LAST_REMOTE_PEEK_FP, value)
                else remove(KEY_LAST_REMOTE_PEEK_FP)
                apply()
            }
        }

    /**
     * A number missing from a peer's update files: [missingSeq] is not listed although a later one
     * is (Dec 2026). The pull stops in front of it, because reading on would leave that change
     * out for good. A cloud listing can leave a file out for a moment, so the next pulls look
     * again. Older devices can legitimately use a number in another space. After the grace
     * period, show later changes but never acknowledge a number on the strength of time alone.
     *
     * @return true when the pull may go on past the missing number
     */
    fun mayPassGap(peerDeviceId: String, missingSeq: Long, nowMs: Long): Boolean {
        val key = gapKey(peerDeviceId)
        val parts = prefs.getString(key, null)?.split('|')?.mapNotNull { it.toLongOrNull() }
        val known = parts?.takeIf { it.size == 3 && it[0] == missingSeq }
        val firstSeen = known?.get(1) ?: nowMs
        val sightings = (known?.get(2) ?: 0L) + 1
        prefs.edit().putString(key, "$missingSeq|$firstSeen|$sightings").apply()
        return sightings >= GAP_SIGHTINGS && nowMs - firstSeen >= GAP_WAIT_MS
    }

    private fun gapKey(peerDeviceId: String) = "$KEY_PEER_GAP_PREFIX$syncSpaceId/$peerDeviceId"

    // Just a download cache. Room's cursor remains before the hole. When the missing prefix
    // arrives, replay from the cursor regardless of this cache, including any dependent writes.
    fun stagedFiles(peerDeviceId: String): Set<String> =
        prefs.getStringSet(gapKey(peerDeviceId) + "/staged", null).orEmpty()

    fun rememberStagedFiles(peerDeviceId: String, files: Set<String>) {
        prefs.edit().putStringSet(gapKey(peerDeviceId) + "/staged", files).apply()
    }

    fun clearGap(peerDeviceId: String) {
        val key = gapKey(peerDeviceId)
        if (prefs.contains(key) || prefs.contains("$key/staged")) {
            prefs.edit().remove(key).remove("$key/staged").apply()
        }
    }

    fun clearGaps() {
        val keys = prefs.all.keys.filter { it.startsWith(KEY_PEER_GAP_PREFIX) }
        if (keys.isNotEmpty()) prefs.edit().apply { keys.forEach { remove(it) } }.apply()
    }

    val updatesPending: Boolean get() = prefs.getBoolean(KEY_UPDATES_PENDING, false)

    fun recordDeferredUpdates() {
        prefs.edit().putBoolean(KEY_UPDATES_PENDING, true).remove(KEY_LAST_SYNC_ERROR).apply()
    }

    fun recordSyncSuccess(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putLong(KEY_LAST_SYNC_AT, nowMs)
            .remove(KEY_LAST_SYNC_ERROR)
            .remove(KEY_UPDATES_PENDING)
            .putInt(KEY_CONSECUTIVE_FAILURES, 0)
            .apply()
    }

    fun recordSyncFailure(reason: String, pause: SyncPausedReason = SyncPausedReason.NONE) {
        val nextFailures = consecutiveFailures + 1
        prefs.edit()
            .putString(KEY_LAST_SYNC_ERROR, reason.take(240))
            .putInt(KEY_CONSECUTIVE_FAILURES, nextFailures)
            .apply {
                if (pause != SyncPausedReason.NONE) {
                    putString(KEY_PAUSED_REASON, pause.key)
                }
            }
            .apply()
    }

    /**
     * Forgets the cloud connection. With [keepDeviceIdentity] the device id stays, and so does
     * everything that belongs to the id rather than to the connection: the upload counter (the
     * id's op folder in the cloud still holds the old files, and peers remember how far they read),
     * the clock, and which space the local sync tables describe.
     */
    fun clearSyncConnection(keepDeviceIdentity: Boolean = true) {
        val id = prefs.getString(KEY_DEVICE_ID, null)
        val name = prefs.getString(KEY_DEVICE_NAME, null)
        val hmac = prefs.getString(KEY_KEYSTORE_BINDING_HMAC, null)
        val seq = prefs.getLong(KEY_LAST_UPLOADED_SEQ, 0L)
        val hlc = prefs.getString(KEY_LAST_HLC, null)
        val space = prefs.getString(KEY_LAST_JOINED_SPACE_ID, null)
        val restoreEpoch = prefs.getLong(KEY_APPLIED_RESTORE_EPOCH, 0L)
        val baseline = if (prefs.contains(KEY_PRE_SYNC_BASELINE_PENDING)) prefs.getBoolean(KEY_PRE_SYNC_BASELINE_PENDING, false) else null
        prefs.edit().clear().apply {
            if (keepDeviceIdentity && id != null) {
                putString(KEY_DEVICE_ID, id)
                if (name != null) putString(KEY_DEVICE_NAME, name)
                if (hmac != null) putString(KEY_KEYSTORE_BINDING_HMAC, hmac)
                putLong(KEY_LAST_UPLOADED_SEQ, seq)
                if (hlc != null) putString(KEY_LAST_HLC, hlc)
                if (space != null) putString(KEY_LAST_JOINED_SPACE_ID, space)
                putLong(KEY_APPLIED_RESTORE_EPOCH, restoreEpoch)
                if (baseline != null) putBoolean(KEY_PRE_SYNC_BASELINE_PENDING, baseline)
            }
            commit()
        }
    }

    companion object {
        private const val TAG = "DeviceIdentityStore"
        const val PREFS_NAME = "device_sync"
        const val WEBDAV_SECRET_ACCOUNT_ID = "sync_webdav"
        const val DEFAULT_INTERVAL_HOURS = 1
        private const val KEY_ALIAS = "booxday_device_sync_bind_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val HMAC_ALGO = "HmacSHA256"

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_KEYSTORE_BINDING_HMAC = "keystore_binding_hmac"
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_SYNC_TRANSPORT = "sync_transport"
        private const val KEY_SYNC_ACCOUNT_EMAIL = "sync_account_email"
        private const val KEY_SYNC_MSAL_ACCOUNT_ID = "sync_msal_account_id"
        private const val KEY_SYNC_WEBDAV_URL = "sync_webdav_url"
        private const val KEY_SYNC_WEBDAV_USERNAME = "sync_webdav_username"
        private const val KEY_SYNC_WEBDAV_CERT_SHA256 = "sync_webdav_cert_sha256"
        private const val KEY_SYNC_SPACE_ID = "sync_space_id"
        private const val KEY_SYNC_ROOT_ID = "sync_root_id"
        private const val KEY_LAST_UPLOADED_SEQ = "last_uploaded_seq"
        private const val KEY_COVERAGE_SPACE = "coverage_space"
        private const val KEY_DAMAGED_UPLOAD = "damaged_upload"
        private const val KEY_LAST_HLC = "last_hlc"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_ERROR = "last_sync_error"
        private const val KEY_UPDATES_PENDING = "updates_pending"
        private const val KEY_CONSECUTIVE_FAILURES = "consecutive_failures"
        private const val KEY_PAUSED_REASON = "paused_reason"
        private const val KEY_SYNC_INTERVAL_HOURS = "sync_interval_hours"
        private const val KEY_POST_RESTORE_PENDING = "post_restore_pending"
        private const val KEY_LAST_COMPACTION_AT = "last_compaction_at"
        private const val KEY_PENDING_MASS_DELETE_COUNT = "pending_mass_delete_count"
        private const val KEY_DUPLICATE_SEQ_RECOVERED_V1 = "duplicate_seq_recovered_v1"
        private const val KEY_LAST_REMOTE_PEEK_FP = "last_remote_peek_fp"
        private const val KEY_PEER_GAP_PREFIX = "peer_gap_"
        /** Wait this many pulls and at least this long before staging independent later files. */
        const val GAP_SIGHTINGS = 3L
        const val GAP_WAIT_MS = 10 * 60_000L
        private const val KEY_LAST_JOINED_SPACE_ID = "last_joined_space_id"
        private const val KEY_DESCRIPTOR_DIRTY = "descriptor_dirty"
        private const val KEY_APPLIED_RESTORE_EPOCH = "applied_restore_epoch"
        private const val KEY_PRE_SYNC_BASELINE_PENDING = "pre_sync_baseline_pending"

        /** This tablet's sync id if it has one, without making one ("" otherwise). */
        fun storedDeviceId(context: Context): String =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_DEVICE_ID, null)?.trim().orEmpty()

        fun get(context: Context): DeviceIdentityStore = DeviceIdentityStore(
            prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            hmacSigner = HmacSigner(::signWithAndroidKeystore)
        )

        internal fun friendlyModelName(rawModel: String?): String {
            val model = rawModel?.trim().orEmpty()
            if (model.isEmpty()) return uiText(R.string.label_boox_tablet)
            val code = model.replace(" ", "").lowercase()
            // Later BOOX runs carry a suffix in Build.MODEL: the Go 10.3 says "Go103_2Lumi", the Go 6
            // "Go6_2" (read with getprop, 8 Dec 2026, Palma 3 audit). Without this they showed raw.
            return modelNameFor(code)
                ?: modelNameFor(code.replace(MODEL_SUFFIX, ""))
                ?: model
        }

        /** Matches a trailing run suffix ("_2", "_2lumi") or a bare "lumi" ending on a model code. */
        private val MODEL_SUFFIX = Regex("(_\\d+)?(lumi)?$")

        private fun modelNameFor(code: String): String? {
            return when (code) {
                "palma3" -> "BOOX Palma 3"
                "palma2" -> "BOOX Palma 2"
                "palma" -> "BOOX Palma"
                "noteminic" -> "BOOX Note Mini C"
                "go103", "go10.3" -> "BOOX Go 10.3"
                "go6" -> "BOOX Go 6"
                "noteair6c" -> "BOOX Note Air 6C"
                "noteair4c" -> "BOOX Note Air 4C"
                "noteair3c" -> "BOOX Note Air 3C"
                "notemax" -> "BOOX Note Max"
                "tabminic" -> "BOOX Tab Mini C"
                "tabultracpro" -> "BOOX Tab Ultra C Pro"
                else -> null
            }
        }

        private fun defaultDeviceLabel(): String = friendlyModelName(Build.MODEL)

        private fun signWithAndroidKeystore(data: ByteArray): ByteArray? = try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, ANDROID_KEYSTORE)
                generator.init(
                    KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN).build()
                )
                generator.generateKey()
            }
            Mac.getInstance(HMAC_ALGO).apply { init(key) }.doFinal(data)
        } catch (e: Exception) {
            Log.w(TAG, "Keystore HMAC unavailable: ${e.javaClass.simpleName}")
            null
        }
    }
}
