package com.boox.day.ui.dialogs

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.R
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.data.model.AccountType
import com.boox.day.devicesync.CloudPreviewInfo
import com.boox.day.devicesync.DeviceIdentityStore
import com.boox.day.devicesync.DeviceSyncRuntime
import com.boox.day.devicesync.DeviceSyncUiStatus
import com.boox.day.devicesync.SyncPausedReason
import com.boox.day.devicesync.SyncProviderId
import com.boox.day.devicesync.SyncRunResult
import com.boox.day.devicesync.transport.GoogleDriveSyncTransport
import com.boox.day.devicesync.transport.OneDriveSyncTransport
import com.boox.day.devicesync.transport.SyncRootState
import com.boox.day.devicesync.transport.WebDavNotHttpsException
import com.boox.day.devicesync.transport.WebDavSyncTransport
import com.boox.day.devicesync.transport.WebDavUntrustedCertificateException
import com.boox.day.sync.ExportService
import com.boox.day.sync.GoogleAuthManager
import com.boox.day.sync.OneDriveSignIn
import com.boox.day.sync.outlook.OutlookAuthManager
import com.boox.day.ui.components.EinkLoadingDotsInline
import com.boox.day.ui.components.EinkPrimaryButton
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.KeyboardSafePopup
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.google.android.gms.auth.api.signin.GoogleSignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Process-wide gate so `SettingsMenu` opens `MultiDeviceSyncDialog` inside `SettingsDialogsHost` with zero `MainScreen` bloat. */
object MultiDeviceSyncUiGate {
    var isOpen by mutableStateOf(false)
        private set

    fun open() {
        isOpen = true
    }

    fun close() {
        isOpen = false
    }
}

internal sealed class SyncDialogScreen {
    data object ChooseCloud : SyncDialogScreen()
    data object WebDavForm : SyncDialogScreen()
    data class TrustServerCert(
        val url: String,
        val username: String,
        val password: String,
        val sha256: String,
        val subject: String
    ) : SyncDialogScreen()
    data class MergePreview(
        val provider: SyncProviderId,
        val preview: CloudPreviewInfo,
        val googleEmail: String? = null,
        val msalAccountId: String? = null,
        val oneDriveEmail: String? = null,
        val webDavUrl: String? = null,
        val webDavUsername: String? = null,
        val webDavPassword: String? = null,
        val webDavCertSha256: String? = null
    ) : SyncDialogScreen()
    data object ConnectedDashboard : SyncDialogScreen()
    data object ConnectedDevices : SyncDialogScreen()
    data object OptionsAndRecovery : SyncDialogScreen()
    data object ConfirmTurnOff : SyncDialogScreen()
    data class ConfirmRemovePeer(val peer: SyncPeerCursor) : SyncDialogScreen()
}

/**
 * E-Ink Multi-Device Sync Dialog (`Popup` / `KeyboardSafePopup` only, never `Dialog`; §10.2).
 *
 * Follows `docs/DIALOG_RULEBOOK.md` and `EINK_UI_UX_GUIDE.md`:
 * - Calm overview screen with 2 focused sub-screens (`ConnectedDevices`, `OptionsAndRecovery`).
 * - Single dismiss button on bottom-left (no dual top-right X), primary action on bottom-right.
 * - Registered inside `SettingsDialogsHost` via `overlayRegistry.Overlay("multi_device_sync", ...)`
 *   so BOOX raw stylus input is strictly blocked while open.
 */
@Composable
fun MultiDeviceSyncDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by DeviceSyncRuntime.status.collectAsState()
    val authManager = remember { GoogleAuthManager(context) }
    val outlookAuth = remember { OutlookAuthManager(context.applicationContext) }
    val existingGoogleEmail = remember(status.enabled) {
        if (authManager.hasDriveScope()) {
            authManager.getDriveBackupEmail() ?: authManager.getUserEmail()
        } else {
            null
        }
    }

    var screen by remember {
        mutableStateOf<SyncDialogScreen>(
            if (status.enabled) SyncDialogScreen.ConnectedDashboard else SyncDialogScreen.ChooseCloud
        )
    }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var feedbackMessage by remember { mutableStateOf<String?>(null) }
    var isErrorFeedback by remember { mutableStateOf(false) }

    // WebDAV setup state
    var webDavNextcloudMode by remember { mutableStateOf(true) }
    var webDavHostOrUrl by remember { mutableStateOf("") }
    var webDavUsername by remember { mutableStateOf("") }
    var webDavPassword by remember { mutableStateOf("") }

    // Device name input (setup & rename)
    var deviceNameDraft by remember(status.deviceName) { mutableStateOf(status.deviceName) }
    var backupSavedNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { DeviceSyncRuntime.refreshStatusSnapshot(context) }
    }

    LaunchedEffect(status.enabled) {
        if (status.enabled && screen is SyncDialogScreen.ChooseCloud) {
            screen = SyncDialogScreen.ConnectedDashboard
        } else if (!status.enabled &&
            (screen is SyncDialogScreen.ConnectedDashboard ||
                screen is SyncDialogScreen.ConnectedDevices ||
                screen is SyncDialogScreen.OptionsAndRecovery)
        ) {
            screen = SyncDialogScreen.ChooseCloud
        }
    }

    fun navigateTo(target: SyncDialogScreen) {
        feedbackMessage = null
        isErrorFeedback = false
        screen = target
    }

    fun inspectGoogleDriveAccount(email: String) {
        scope.launch {
            busyMessage = uiText(R.string.dialog_checking_google_drive)
            feedbackMessage = null
            try {
                val transport = GoogleDriveSyncTransport(context, email)
                val preview = DeviceSyncRuntime.inspectCloudBeforeEnabling(context, transport)
                when (val r = preview.rootState) {
                    is SyncRootState.AuthRequired -> {
                        feedbackMessage = r.message
                        isErrorFeedback = true
                    }
                    else -> {
                        backupSavedNote = null
                        screen = SyncDialogScreen.MergePreview(
                            provider = SyncProviderId.GOOGLE_DRIVE,
                            preview = preview,
                            googleEmail = email
                        )
                    }
                }
            } catch (_: Exception) {
                feedbackMessage = uiText(R.string.dialog_couldn_t_reach_google_drive_check_your_connection)
                isErrorFeedback = true
            } finally {
                busyMessage = null
            }
        }
    }

    val googleSignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        val account = runCatching { task.result }.getOrNull()
        val email = account?.email?.trim()?.takeIf { it.isNotEmpty() }
        if (email != null) {
            authManager.setDriveBackupEmail(email)
            inspectGoogleDriveAccount(email)
        } else {
            feedbackMessage = uiText(R.string.dialog_google_sign_in_was_cancelled)
            isErrorFeedback = true
        }
    }

    fun connectGoogleDrive() {
        val existingEmail = authManager.getDriveBackupEmail()
            ?: authManager.getUserEmail()?.takeIf { authManager.hasDriveScope() }
        if (existingEmail != null && authManager.hasDriveScope()) {
            inspectGoogleDriveAccount(existingEmail)
        } else {
            googleSignInLauncher.launch(authManager.getSignInIntent())
        }
    }

    fun connectOneDrivePersonal() {
        val activity = context.findActivity()
        if (activity == null) {
            feedbackMessage = uiText(R.string.dialog_open_this_screen_from_booxday_s_main_window)
            isErrorFeedback = true
            return
        }
        scope.launch {
            busyMessage = uiText(R.string.dialog_signing_in_to_personal_onedrive)
            feedbackMessage = null
            val signIn = OneDriveSignIn.signIn(activity, outlookAuth, AccountType.OUTLOOK_PERSONAL)
            signIn.fold(
                onSuccess = { acct ->
                    try {
                        val transport = OneDriveSyncTransport.create(context, acct.msalAccountId)
                        val preview = DeviceSyncRuntime.inspectCloudBeforeEnabling(context, transport)
                        when (val r = preview.rootState) {
                            is SyncRootState.UnsupportedAccount -> {
                                feedbackMessage = r.message
                                isErrorFeedback = true
                            }
                            is SyncRootState.AuthRequired -> {
                                feedbackMessage = r.message
                                isErrorFeedback = true
                            }
                            else -> {
                                backupSavedNote = null
                                screen = SyncDialogScreen.MergePreview(
                                    provider = SyncProviderId.ONEDRIVE,
                                    preview = preview,
                                    msalAccountId = acct.msalAccountId,
                                    oneDriveEmail = acct.address
                                )
                            }
                        }
                    } catch (_: Exception) {
                        feedbackMessage = uiText(R.string.dialog_couldn_t_check_onedrive_try_again_later)
                        isErrorFeedback = true
                    }
                },
                onFailure = { err ->
                    feedbackMessage = OneDriveSignIn.errorText(err)
                    isErrorFeedback = true
                }
            )
            busyMessage = null
        }
    }

    fun probeWebDav(url: String, user: String, pass: String, pinnedSha256: String?) {
        scope.launch {
            busyMessage = uiText(R.string.dialog_connecting_to_webdav_server)
            feedbackMessage = null
            try {
                val resolvedUrl = if (webDavNextcloudMode && !url.contains("/remote.php/dav/")) {
                    WebDavSyncTransport.buildNextcloudUrl(url, user)
                } else {
                    WebDavSyncTransport.parseHttpsBaseUrl(url).toString()
                }
                val transport = WebDavSyncTransport(
                    rawBaseUrl = resolvedUrl,
                    username = user.trim(),
                    password = pass,
                    pinnedCertSha256 = pinnedSha256
                )
                val preview = DeviceSyncRuntime.inspectCloudBeforeEnabling(context, transport)
                when (val r = preview.rootState) {
                    is SyncRootState.AuthRequired -> {
                        feedbackMessage = r.message
                        isErrorFeedback = true
                    }
                    else -> {
                        backupSavedNote = null
                        screen = SyncDialogScreen.MergePreview(
                            provider = SyncProviderId.WEBDAV,
                            preview = preview,
                            webDavUrl = resolvedUrl,
                            webDavUsername = user.trim(),
                            webDavPassword = pass,
                            webDavCertSha256 = pinnedSha256
                        )
                    }
                }
            } catch (_: WebDavNotHttpsException) {
                feedbackMessage = uiText(R.string.dialog_webdav_requires_a_secure_https_server_address)
                isErrorFeedback = true
            } catch (e: WebDavUntrustedCertificateException) {
                screen = SyncDialogScreen.TrustServerCert(
                    url = url,
                    username = user.trim(),
                    password = pass,
                    sha256 = e.sha256,
                    subject = e.subject
                )
            } catch (_: Exception) {
                feedbackMessage = uiText(R.string.dialog_couldn_t_reach_the_webdav_server_check_the)
                isErrorFeedback = true
            } finally {
                busyMessage = null
            }
        }
    }

    KeyboardSafePopup(onDismissRequest = onDismiss) {
        MultiDeviceSyncDialogCard(
            status = status,
            screen = screen,
            busyMessage = busyMessage,
            feedbackMessage = feedbackMessage,
            isErrorFeedback = isErrorFeedback,
            deviceNameDraft = deviceNameDraft,
            onDeviceNameDraftChange = { deviceNameDraft = it },
            webDavNextcloudMode = webDavNextcloudMode,
            onWebDavNextcloudModeChange = { webDavNextcloudMode = it },
            webDavHostOrUrl = webDavHostOrUrl,
            onWebDavHostOrUrlChange = { webDavHostOrUrl = it },
            webDavUsername = webDavUsername,
            onWebDavUsernameChange = { webDavUsername = it },
            webDavPassword = webDavPassword,
            onWebDavPasswordChange = { webDavPassword = it },
            backupSavedNote = backupSavedNote,
            onDismiss = onDismiss,
            onSelectGoogleDrive = { connectGoogleDrive() },
            onSelectOneDrive = { connectOneDrivePersonal() },
            onSelectWebDav = { navigateTo(SyncDialogScreen.WebDavForm) },
            onBackToChooseCloud = { navigateTo(SyncDialogScreen.ChooseCloud) },
            onTestWebDav = { probeWebDav(webDavHostOrUrl, webDavUsername, webDavPassword, null) },
            onTrustServerCert = { cert ->
                probeWebDav(cert.url, cert.username, cert.password, cert.sha256)
            },
            onSaveLocalBackupFirst = {
                scope.launch {
                    busyMessage = uiText(R.string.dialog_saving_local_backup)
                    val msg = withContext(Dispatchers.IO) {
                        when (val res = ExportService(context).createBackup()) {
                            is ExportService.ExportResult.Success -> {
                                val targetDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "BooxDayBackups").apply { mkdirs() }
                                val dest = File(targetDir, res.backupFile.name)
                                try {
                                    res.backupFile.copyTo(dest, overwrite = true)
                                    uiText(R.string.label_backup_saved, dest.name)
                                } finally {
                                    res.backupFile.delete()
                                }
                            }
                            is ExportService.ExportResult.Error -> uiText(R.string.label_backup_failed, res.message)
                        }
                    }
                    backupSavedNote = msg
                    busyMessage = null
                }
            },
            onConfirmEnableSync = { previewStep ->
                scope.launch {
                    busyMessage = uiText(R.string.dialog_starting_first_sync)
                    feedbackMessage = null
                    val res = DeviceSyncRuntime.enableAndStartSync(
                        context = context,
                        provider = previewStep.provider,
                        deviceName = deviceNameDraft,
                        googleEmail = previewStep.googleEmail,
                        msalAccountId = previewStep.msalAccountId,
                        oneDriveEmail = previewStep.oneDriveEmail,
                        webDavUrl = previewStep.webDavUrl,
                        webDavUsername = previewStep.webDavUsername,
                        webDavPassword = previewStep.webDavPassword,
                        webDavCertSha256 = previewStep.webDavCertSha256
                    )
                    busyMessage = null
                    when (res) {
                        is SyncRunResult.Success -> {
                            feedbackMessage = null
                            isErrorFeedback = false
                            screen = SyncDialogScreen.ConnectedDashboard
                        }
                        is SyncRunResult.Paused -> {
                            feedbackMessage = null
                            isErrorFeedback = false
                            screen = SyncDialogScreen.ConnectedDashboard
                        }
                        is SyncRunResult.UnsupportedAccount -> {
                            feedbackMessage = res.message
                            isErrorFeedback = true
                        }
                        is SyncRunResult.Failed -> {
                            feedbackMessage = uiText(R.string.dialog_connected_but_the_first_sync_is_incomplete_booxday)
                            isErrorFeedback = true
                            screen = SyncDialogScreen.ConnectedDashboard
                        }
                    }
                }
            },
            onSyncNow = {
                scope.launch {
                    feedbackMessage = null
                    when (val res = DeviceSyncRuntime.syncNow(context)) {
                        is SyncRunResult.Success -> {
                            // Status hero card updates directly to the plain-English lastSyncSummary
                            feedbackMessage = null
                            isErrorFeedback = false
                        }
                        is SyncRunResult.Paused -> {
                            feedbackMessage = null
                            isErrorFeedback = false
                        }
                        is SyncRunResult.UnsupportedAccount -> {
                            feedbackMessage = res.message
                            isErrorFeedback = true
                        }
                        is SyncRunResult.Failed -> {
                            feedbackMessage = uiText(R.string.dialog_sync_couldn_t_finish_booxday_will_retry)
                            isErrorFeedback = true
                        }
                    }
                }
            },
            onOpenConnectedDevices = { navigateTo(SyncDialogScreen.ConnectedDevices) },
            onOpenOptions = { navigateTo(SyncDialogScreen.OptionsAndRecovery) },
            onBackToDashboard = { navigateTo(SyncDialogScreen.ConnectedDashboard) },
            onIntervalChange = { hours -> DeviceSyncRuntime.updateIntervalHours(context, hours) },
            onSaveDeviceName = {
                DeviceSyncRuntime.renameThisDevice(context, deviceNameDraft.trim())
                feedbackMessage = uiText(R.string.dialog_tablet_name_saved)
                isErrorFeedback = false
            },
            onRequestRemovePeer = { peer -> navigateTo(SyncDialogScreen.ConfirmRemovePeer(peer)) },
            onConfirmRemovePeer = { peer ->
                scope.launch {
                    busyMessage = uiText(R.string.label_removing_tablet)
                    DeviceSyncRuntime.removePeerDevice(context, peer.peerDeviceId)
                    busyMessage = null
                    val label = DeviceIdentityStore.friendlyModelName(peer.displayName.ifBlank { peer.model })
                    feedbackMessage = uiText(R.string.dialog_removed_from_your_synced_list, label)
                    isErrorFeedback = false
                    screen = SyncDialogScreen.ConnectedDevices
                }
            },
            onCancelRemovePeer = { navigateTo(SyncDialogScreen.ConnectedDevices) },
            onCancelTurnOff = { navigateTo(SyncDialogScreen.OptionsAndRecovery) },
            onForceFullResync = {
                scope.launch {
                    busyMessage = uiText(R.string.dialog_re_syncing_all_notes)
                    val res = DeviceSyncRuntime.forceFullResync(context)
                    busyMessage = null
                    if (res is SyncRunResult.Success) {
                        feedbackMessage = if (res.updatesPending) uiText(R.string.dialog_some_updates_are_still_waiting_booxday_will_retry)
                            else uiText(R.string.dialog_re_sync_complete_everything_is_up_to_date)
                        isErrorFeedback = false
                    } else {
                        feedbackMessage = uiText(R.string.dialog_re_sync_couldn_t_finish_some_updates_may)
                        isErrorFeedback = true
                    }
                }
            },
            onCopyDiagnostics = {
                scope.launch {
                    val diag = withContext(Dispatchers.IO) { DeviceSyncRuntime.buildDiagnosticsText(context) }
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText(uiText(R.string.dialog_booxday_sync_log), diag))
                    feedbackMessage = uiText(R.string.dialog_sync_log_copied_to_clipboard)
                    isErrorFeedback = false
                }
            },
            onRequestTurnOff = { navigateTo(SyncDialogScreen.ConfirmTurnOff) },
            onConfirmTurnOff = {
                DeviceSyncRuntime.turnOffSync(context)
                feedbackMessage = uiText(R.string.dialog_multi_device_sync_turned_off_your_notes_stay)
                isErrorFeedback = false
                screen = SyncDialogScreen.ChooseCloud
            },
            onResolvePostRestore = { choice ->
                scope.launch {
                    busyMessage = uiText(R.string.dialog_applying_your_choice)
                    val result = DeviceSyncRuntime.resolvePostRestore(context, choice)
                    isErrorFeedback = result is SyncRunResult.Failed
                    feedbackMessage = if (result is SyncRunResult.Failed) uiText(R.string.dialog_could_not_finish_syncing_the_backup_please_try) else null
                    busyMessage = null
                }
            },
            onApplyMassDeletes = {
                scope.launch {
                    busyMessage = uiText(R.string.dialog_applying_remote_deletions)
                    DeviceSyncRuntime.syncNow(context, allowMassDeletes = true)
                    busyMessage = null
                }
            },
            onStartFreshCloudSpace = {
                scope.launch {
                    busyMessage = uiText(R.string.dialog_creating_fresh_sync_folder)
                    DeviceSyncRuntime.startFreshCloudSpace(context)
                    busyMessage = null
                }
            },
            onReconnectCloud = {
                when (status.provider) {
                    SyncProviderId.GOOGLE_DRIVE -> connectGoogleDrive()
                    SyncProviderId.ONEDRIVE -> connectOneDrivePersonal()
                    SyncProviderId.WEBDAV -> navigateTo(SyncDialogScreen.WebDavForm)
                    null -> navigateTo(SyncDialogScreen.ChooseCloud)
                }
            },
            existingGoogleEmail = existingGoogleEmail,
            onKeepLocalData = {
                DeviceSyncRuntime.keepLocalDataAfterMassDelete(context)
                feedbackMessage = uiText(R.string.dialog_your_local_notes_were_kept_multi_device_sync)
                isErrorFeedback = false
                screen = SyncDialogScreen.ChooseCloud
            }
        )
    }
}

@Composable
internal fun MultiDeviceSyncDialogCard(
    status: DeviceSyncUiStatus,
    screen: SyncDialogScreen,
    busyMessage: String? = null,
    feedbackMessage: String? = null,
    isErrorFeedback: Boolean = false,
    deviceNameDraft: String = status.deviceName,
    onDeviceNameDraftChange: (String) -> Unit = {},
    webDavNextcloudMode: Boolean = true,
    onWebDavNextcloudModeChange: (Boolean) -> Unit = {},
    webDavHostOrUrl: String = "",
    onWebDavHostOrUrlChange: (String) -> Unit = {},
    webDavUsername: String = "",
    onWebDavUsernameChange: (String) -> Unit = {},
    webDavPassword: String = "",
    onWebDavPasswordChange: (String) -> Unit = {},
    backupSavedNote: String? = null,
    onDismiss: () -> Unit = {},
    onSelectGoogleDrive: () -> Unit = {},
    onSelectOneDrive: () -> Unit = {},
    onSelectWebDav: () -> Unit = {},
    onBackToChooseCloud: () -> Unit = {},
    onTestWebDav: () -> Unit = {},
    onTrustServerCert: (SyncDialogScreen.TrustServerCert) -> Unit = {},
    onSaveLocalBackupFirst: () -> Unit = {},
    onConfirmEnableSync: (SyncDialogScreen.MergePreview) -> Unit = {},
    onSyncNow: () -> Unit = {},
    onOpenConnectedDevices: () -> Unit = {},
    onOpenOptions: () -> Unit = {},
    onBackToDashboard: () -> Unit = {},
    onIntervalChange: (Int) -> Unit = {},
    onSaveDeviceName: () -> Unit = {},
    onRequestRemovePeer: (SyncPeerCursor) -> Unit = {},
    onConfirmRemovePeer: (SyncPeerCursor) -> Unit = {},
    onCancelRemovePeer: () -> Unit = {},
    onCancelTurnOff: () -> Unit = {},
    onForceFullResync: () -> Unit = {},
    onCopyDiagnostics: () -> Unit = {},
    onRequestTurnOff: () -> Unit = {},
    onConfirmTurnOff: () -> Unit = {},
    onResolvePostRestore: (DeviceSyncRuntime.PostRestoreChoice) -> Unit = {},
    onApplyMassDeletes: () -> Unit = {},
    onStartFreshCloudSpace: () -> Unit = {},
    onReconnectCloud: () -> Unit = {},
    existingGoogleEmail: String? = null,
    onKeepLocalData: () -> Unit = {}
) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Column(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .widthIn(max = 500.dp)
            .heightIn(max = 680.dp)
            .background(EInkTheme.ModernDialog.background, shape)
            .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
            .padding(EInkTheme.ModernDialog.padding),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SyncDialogHeader(
            screen = screen,
            status = status,
            busyMessage = busyMessage
        )

        SyncThinDivider()

        // Scrollable body
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Show standalone busy banner on non-dashboard screens (dashboard hero card displays live status directly)
            if (screen !is SyncDialogScreen.ConnectedDashboard && (busyMessage != null || status.isSyncing)) {
                SyncInlineBusyBanner(
                    text = busyMessage ?: status.syncPhase ?: uiText(R.string.dialog_checking_your_cloud)
                )
            }

            if (!feedbackMessage.isNullOrBlank()) {
                SyncFeedbackBanner(
                    message = feedbackMessage,
                    isError = isErrorFeedback
                )
            }

            if (status.enabled &&
                status.pausedReason != SyncPausedReason.NONE &&
                screen is SyncDialogScreen.ConnectedDashboard
            ) {
                SyncPausedRecoveryCard(
                    reason = status.pausedReason,
                    pendingMassDeletes = status.pendingMassDeleteCount,
                    onResolvePostRestore = onResolvePostRestore,
                    onKeepLocalData = onKeepLocalData,
                    onApplyMassDeletes = onApplyMassDeletes,
                    onRetryConnection = onSyncNow,
                    onStartFreshCloudSpace = onStartFreshCloudSpace,
                    onReconnectCloud = onReconnectCloud
                )
            }

            when (screen) {
                is SyncDialogScreen.ChooseCloud -> ChooseCloudSection(
                    existingGoogleEmail = existingGoogleEmail,
                    onSelectGoogleDrive = onSelectGoogleDrive,
                    onSelectOneDrive = onSelectOneDrive,
                    onSelectWebDav = onSelectWebDav
                )

                is SyncDialogScreen.WebDavForm -> WebDavSetupSection(
                    nextcloudMode = webDavNextcloudMode,
                    onNextcloudModeChange = onWebDavNextcloudModeChange,
                    hostOrUrl = webDavHostOrUrl,
                    onHostOrUrlChange = onWebDavHostOrUrlChange,
                    username = webDavUsername,
                    onUsernameChange = onWebDavUsernameChange,
                    password = webDavPassword,
                    onPasswordChange = onWebDavPasswordChange
                )

                is SyncDialogScreen.TrustServerCert -> TrustCertificateSection(cert = screen)

                is SyncDialogScreen.MergePreview -> MergePreviewSection(
                    step = screen,
                    deviceName = deviceNameDraft,
                    onDeviceNameChange = onDeviceNameDraftChange,
                    backupSavedNote = backupSavedNote,
                    onSaveLocalBackupFirst = onSaveLocalBackupFirst
                )

                is SyncDialogScreen.ConnectedDashboard -> ConnectedOverviewSection(
                    status = status,
                    busyMessage = busyMessage,
                    onOpenConnectedDevices = onOpenConnectedDevices,
                    onOpenOptions = onOpenOptions
                )

                is SyncDialogScreen.ConnectedDevices -> ConnectedDevicesSection(
                    status = status,
                    deviceNameDraft = deviceNameDraft,
                    onDeviceNameDraftChange = onDeviceNameDraftChange,
                    onSaveDeviceName = onSaveDeviceName,
                    onRequestRemovePeer = onRequestRemovePeer
                )

                is SyncDialogScreen.OptionsAndRecovery -> OptionsAndRecoverySection(
                    status = status,
                    onIntervalChange = onIntervalChange,
                    onForceFullResync = onForceFullResync,
                    onCopyDiagnostics = onCopyDiagnostics,
                    onRequestTurnOff = onRequestTurnOff
                )

                is SyncDialogScreen.ConfirmTurnOff -> ConfirmTurnOffSection()

                is SyncDialogScreen.ConfirmRemovePeer -> ConfirmRemovePeerSection(peer = screen.peer)
            }
        }

        SyncThinDivider()

        SyncDialogFooter(
            screen = screen,
            status = status,
            busyMessage = busyMessage,
            deviceNameDraft = deviceNameDraft,
            webDavCanConnect = webDavHostOrUrl.isNotBlank() && webDavUsername.isNotBlank() && webDavPassword.isNotBlank(),
            onDismiss = onDismiss,
            onSyncNow = onSyncNow,
            onBackToDashboard = onBackToDashboard,
            onBackToChooseCloud = onBackToChooseCloud,
            onSelectWebDav = onSelectWebDav,
            onTestWebDav = onTestWebDav,
            onTrustServerCert = onTrustServerCert,
            onConfirmEnableSync = onConfirmEnableSync,
            onCancelTurnOff = onCancelTurnOff,
            onConfirmTurnOff = onConfirmTurnOff,
            onCancelRemovePeer = onCancelRemovePeer,
            onConfirmRemovePeer = onConfirmRemovePeer
        )
    }
}

@Composable
private fun SyncDialogHeader(
    screen: SyncDialogScreen,
    status: DeviceSyncUiStatus,
    busyMessage: String?
) {
    val (icon, title) = when (screen) {
        is SyncDialogScreen.ChooseCloud,
        is SyncDialogScreen.ConnectedDashboard -> Icons.Default.Devices to uiText(R.string.planner_multi_device_sync)
        is SyncDialogScreen.WebDavForm,
        is SyncDialogScreen.TrustServerCert,
        is SyncDialogScreen.MergePreview -> Icons.Default.Cloud to uiText(R.string.label_connect_cloud)
        is SyncDialogScreen.ConnectedDevices,
        is SyncDialogScreen.ConfirmRemovePeer -> Icons.Default.Devices to uiText(R.string.label_connected_devices)
        is SyncDialogScreen.OptionsAndRecovery,
        is SyncDialogScreen.ConfirmTurnOff -> Icons.Default.Settings to uiText(R.string.label_sync_options)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = title,
                fontSize = EInkTheme.Typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (screen is SyncDialogScreen.ConnectedDashboard && status.enabled) {
            SyncStatusBadge(status = status, isBusy = busyMessage != null || status.isSyncing)
        }
    }
}

@Composable
private fun SyncStatusBadge(status: DeviceSyncUiStatus, isBusy: Boolean) {
    val (label, solid, boldBorder) = when {
        isBusy -> Triple(uiText(R.string.label_syncing_3), true, false)
        status.pausedReason != SyncPausedReason.NONE -> Triple(uiText(R.string.label_action_needed), false, true)
        status.pendingOutboxCount > 0 -> Triple(uiText(R.string.label_pending_2), false, false)
        !status.lastError.isNullOrBlank() -> Triple(uiText(R.string.label_retry_needed), false, true)
        status.updatesPending -> Triple(uiText(R.string.label_pending_2), false, false)
        else -> Triple(uiText(R.string.dialog_up_to_date), false, false)
    }
    val bg = if (solid) EInkTheme.Colors.primary else EInkTheme.ModernDialog.background
    val fg = if (solid) EInkTheme.Colors.white else EInkTheme.Colors.primary
    val borderWidth = if (boldBorder) 2.dp else 1.dp

    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(14.dp))
            .border(borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = EInkTheme.Typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1
        )
    }
}

@Composable
private fun SyncDialogFooter(
    screen: SyncDialogScreen,
    status: DeviceSyncUiStatus,
    busyMessage: String?,
    deviceNameDraft: String,
    webDavCanConnect: Boolean,
    onDismiss: () -> Unit,
    onSyncNow: () -> Unit,
    onBackToDashboard: () -> Unit,
    onBackToChooseCloud: () -> Unit,
    onSelectWebDav: () -> Unit,
    onTestWebDav: () -> Unit,
    onTrustServerCert: (SyncDialogScreen.TrustServerCert) -> Unit,
    onConfirmEnableSync: (SyncDialogScreen.MergePreview) -> Unit,
    onCancelTurnOff: () -> Unit,
    onConfirmTurnOff: () -> Unit,
    onCancelRemovePeer: () -> Unit,
    onConfirmRemovePeer: (SyncPeerCursor) -> Unit
) {
    when (screen) {
        is SyncDialogScreen.ChooseCloud -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                EinkSecondaryButton(text = uiText(R.string.label_close), onClick = onDismiss)
            }
        }

        is SyncDialogScreen.ConnectedDashboard -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                EinkSecondaryButton(
                    text = uiText(R.string.label_close),
                    onClick = onDismiss,
                    modifier = Modifier.weight(0.42f)
                )
                EinkPrimaryButton(
                    text = if (status.isSyncing) uiText(R.string.label_syncing) else uiText(R.string.label_sync_now_2),
                    onClick = onSyncNow,
                    enabled = !status.isSyncing && busyMessage == null && status.pausedReason == SyncPausedReason.NONE,
                    modifier = Modifier.weight(0.58f)
                )
            }
        }

        is SyncDialogScreen.ConnectedDevices,
        is SyncDialogScreen.OptionsAndRecovery -> {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                EinkSecondaryButton(text = uiText(R.string.label_back), onClick = onBackToDashboard)
            }
        }

        is SyncDialogScreen.WebDavForm -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EinkSecondaryButton(text = uiText(R.string.label_back), onClick = onBackToChooseCloud)
                EinkPrimaryButton(
                    text = uiText(R.string.label_connect_server),
                    onClick = onTestWebDav,
                    enabled = webDavCanConnect && busyMessage == null,
                    width = 148.dp
                )
            }
        }

        is SyncDialogScreen.TrustServerCert -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onSelectWebDav)
                EinkPrimaryButton(
                    text = uiText(R.string.planner_trust_this_server_2),
                    onClick = { onTrustServerCert(screen) },
                    enabled = busyMessage == null,
                    width = 164.dp
                )
            }
        }

        is SyncDialogScreen.MergePreview -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EinkSecondaryButton(text = uiText(R.string.label_back), onClick = onBackToChooseCloud)
                EinkPrimaryButton(
                    text = uiText(R.string.label_start_syncing),
                    onClick = { onConfirmEnableSync(screen) },
                    enabled = deviceNameDraft.isNotBlank() && busyMessage == null,
                    width = 148.dp
                )
            }
        }

        is SyncDialogScreen.ConfirmTurnOff -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EinkSecondaryButton(text = uiText(R.string.dialog_keep_sync_on), onClick = onCancelTurnOff, width = 132.dp)
                EinkPrimaryButton(text = uiText(R.string.dialog_turn_off_sync), onClick = onConfirmTurnOff, width = 140.dp)
            }
        }

        is SyncDialogScreen.ConfirmRemovePeer -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onCancelRemovePeer)
                EinkPrimaryButton(
                    text = uiText(R.string.label_remove_device),
                    onClick = { onConfirmRemovePeer(screen.peer) },
                    enabled = busyMessage == null,
                    width = 148.dp
                )
            }
        }
    }
}

@Composable
private fun ConnectedOverviewSection(
    status: DeviceSyncUiStatus,
    busyMessage: String?,
    onOpenConnectedDevices: () -> Unit,
    onOpenOptions: () -> Unit
) {
    ConnectedStatusHeroCard(status = status, busyMessage = busyMessage)

    val totalDevices = 1 + status.peers.size
    val tabletCountLabel = if (totalDevices == 1) uiText(R.string.label_1_tablet) else uiText(R.string.label_tablets, totalDevices)
    val thisTabletName = status.deviceName.ifBlank { uiText(R.string.label_this_tablet_2) }

    SyncNavigationRow(
        icon = Icons.Default.Devices,
        title = uiText(R.string.label_connected_devices),
        subtitle = uiText(R.string.label_this_tablet_3, tabletCountLabel, thisTabletName),
        onClick = onOpenConnectedDevices
    )

    val bgLabel = when (status.intervalHours) {
        1 -> uiText(R.string.label_every_1h)
        4 -> uiText(R.string.label_every_4h)
        else -> uiText(R.string.label_when_opened)
    }
    SyncNavigationRow(
        icon = Icons.Default.Settings,
        title = uiText(R.string.dialog_sync_options_recovery),
        subtitle = uiText(R.string.dialog_when_closed_re_sync_turn_off, bgLabel),
        onClick = onOpenOptions
    )
}

@Composable
private fun ConnectedStatusHeroCard(
    status: DeviceSyncUiStatus,
    busyMessage: String?
) {
    val providerName = status.provider?.displayName ?: uiText(R.string.label_cloud)
    val isBusy = busyMessage != null || status.isSyncing

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isBusy) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = busyMessage ?: status.syncPhase ?: uiText(R.string.label_checking, providerName),
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    modifier = Modifier.weight(1f, fill = false)
                )
                EinkLoadingDotsInline()
            }
        } else {
            val headline = when {
                status.pausedReason != SyncPausedReason.NONE -> uiText(R.string.dialog_sync_is_paused)
                !status.lastError.isNullOrBlank() -> uiText(R.string.dialog_sync_couldn_t_finish)
                status.updatesPending -> uiText(R.string.dialog_some_updates_are_waiting_booxday_will_retry)
                status.pendingOutboxCount > 0 -> uiText(R.string.dialog_edits_waiting_to_send)
                !status.lastSyncSummary.isNullOrBlank() -> status.lastSyncSummary
                status.lastSyncAt > 0L -> uiText(R.string.message_everything_is_up_to_date)
                else -> uiText(R.string.dialog_ready_to_sync)
            }
            Text(
                text = headline,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
        }

        Text(
            text = "$providerName · ${status.accountLabel.ifBlank { uiText(R.string.label_connected) }}",
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        Text(
            text = if (status.lastSyncAt > 0L) {
                uiText(R.string.label_last_synced_3, formatRelativeTime(status.lastSyncAt))
            } else {
                uiText(R.string.planner_not_synced_yet)
            },
            fontSize = EInkTheme.Typography.bodySmall,
            color = EInkTheme.Colors.darkGray
        )

        if (status.pendingOutboxCount > 0 && !isBusy) {
            Text(
                text = uiText(R.string.dialog_edits_waiting_to_send_will_upload_automatically),
                fontSize = EInkTheme.Typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )
        }

        if (!status.lastError.isNullOrBlank() &&
            status.pausedReason == SyncPausedReason.NONE &&
            !isBusy
        ) {
            Text(
                text = uiText(R.string.dialog_some_updates_may_still_be_missing_booxday_will),
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.primary
            )
        }

        SyncThinDivider()

        Text(
            text = uiText(R.string.dialog_automatic_sync_is_on_edits_send_a_few),
            fontSize = EInkTheme.Typography.bodySmall,
            color = EInkTheme.Colors.darkGray
        )
    }
}

@Composable
private fun SyncNavigationRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .noRippleClickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(22.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(24.dp)
        )
    }
}

@Composable
private fun ConnectedDevicesSection(
    status: DeviceSyncUiStatus,
    deviceNameDraft: String,
    onDeviceNameDraftChange: (String) -> Unit,
    onSaveDeviceName: () -> Unit,
    onRequestRemovePeer: (SyncPeerCursor) -> Unit
) {
    // This tablet (inline rename)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = uiText(R.string.label_this_tablet_2),
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = EInkTheme.TextField.height)
                    .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = deviceNameDraft,
                    onValueChange = onDeviceNameDraftChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = EInkTheme.Typography.bodyLarge,
                        color = EInkTheme.Colors.primary
                    ),
                    cursorBrush = SolidColor(EInkTheme.Colors.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            EinkSecondaryButton(
                text = uiText(R.string.label_save_name),
                onClick = onSaveDeviceName,
                enabled = deviceNameDraft.isNotBlank() && deviceNameDraft.trim() != status.deviceName,
                width = 108.dp
            )
        }
    }

    Text(
        text = uiText(R.string.label_other_tablets),
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    if (status.peers.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, EInkTheme.Colors.gray, RoundedCornerShape(8.dp))
                .padding(12.dp)
        ) {
            Text(
                text = uiText(R.string.dialog_no_other_tablets_linked_yet_turn_on_multi),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray
            )
        }
    } else {
        for (peer in status.peers) {
            val friendlyName = DeviceIdentityStore.friendlyModelName(peer.displayName.ifBlank { peer.model })
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .border(1.dp, EInkTheme.Colors.gray, RoundedCornerShape(8.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = friendlyName,
                        fontSize = EInkTheme.Typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = uiText(R.string.label_last_synced_3, formatRelativeTime(peer.lastSeenAt)),
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                EinkSecondaryButton(
                    text = uiText(R.string.label_remove),
                    onClick = { onRequestRemovePeer(peer) },
                    width = 88.dp
                )
            }
        }
    }
}

@Composable
private fun OptionsAndRecoverySection(
    status: DeviceSyncUiStatus,
    onIntervalChange: (Int) -> Unit,
    onForceFullResync: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onRequestTurnOff: () -> Unit
) {
    // How automatic sync works
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.gray, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = uiText(R.string.dialog_while_booxday_is_open),
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        Text(
            text = uiText(R.string.dialog_your_edits_upload_a_few_seconds_after_you),
            fontSize = EInkTheme.Typography.bodySmall,
            color = EInkTheme.Colors.darkGray
        )
    }

    // Background schedule when closed
    Text(
        text = uiText(R.string.dialog_when_booxday_is_closed),
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SelectableChip(uiText(R.string.label_every_1h), status.intervalHours == 1, { onIntervalChange(1) }, Modifier.weight(1f))
        SelectableChip(uiText(R.string.label_every_4h), status.intervalHours == 4, { onIntervalChange(4) }, Modifier.weight(1f))
        SelectableChip(uiText(R.string.label_when_opened), status.intervalHours == 0, { onIntervalChange(0) }, Modifier.weight(1f))
    }

    // Troubleshooting
    Text(
        text = uiText(R.string.guide_troubleshooting),
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        EinkSecondaryButton(
            text = uiText(R.string.dialog_re_sync_all),
            onClick = onForceFullResync,
            enabled = !status.isSyncing,
            modifier = Modifier.weight(1f)
        )
        EinkSecondaryButton(
            text = uiText(R.string.dialog_copy_sync_log),
            onClick = onCopyDiagnostics,
            modifier = Modifier.weight(1f)
        )
    }

    SyncThinDivider()

    EinkSecondaryButton(
        text = uiText(R.string.dialog_turn_off_sync),
        onClick = onRequestTurnOff,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ChooseCloudSection(
    existingGoogleEmail: String? = null,
    onSelectGoogleDrive: () -> Unit,
    onSelectOneDrive: () -> Unit,
    onSelectWebDav: () -> Unit
) {
    Text(
        text = uiText(R.string.dialog_keep_your_handwritten_memos_tasks_and_local_events),
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = uiText(R.string.dialog_booxday_has_no_servers_it_all_goes_through) +
            uiText(R.string.dialog_accounts_and_boox_notes_aren_t_copied_each),
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )

    CloudProviderOptionRow(
        title = uiText(R.string.label_google_drive),
        subtitle = if (!existingGoogleEmail.isNullOrBlank()) {
            uiText(R.string.dialog_tap_to_connect_my_drive_booxday_sync_app, existingGoogleEmail)
        } else {
            uiText(R.string.dialog_stores_sync_data_in_my_drive_booxday_sync)
        },
        icon = Icons.Default.Cloud,
        onClick = onSelectGoogleDrive
    )
    CloudProviderOptionRow(
        title = uiText(R.string.label_onedrive_personal),
        subtitle = uiText(R.string.dialog_stores_sync_data_in_onedrive_apps_booxday_sync),
        icon = Icons.Default.CloudSync,
        onClick = onSelectOneDrive
    )
    CloudProviderOptionRow(
        title = "WebDAV / Nextcloud",
        subtitle = uiText(R.string.dialog_sync_directly_to_your_own_https_nextcloud_or),
        icon = Icons.Default.Dns,
        onClick = onSelectWebDav
    )
}

@Composable
private fun CloudProviderOptionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .noRippleClickable { onClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(24.dp)
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = subtitle,
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun WebDavSetupSection(
    nextcloudMode: Boolean,
    onNextcloudModeChange: (Boolean) -> Unit,
    hostOrUrl: String,
    onHostOrUrlChange: (String) -> Unit,
    username: String,
    onUsernameChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit
) {
    Text(
        text = uiText(R.string.dialog_connect_webdav_nextcloud),
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SelectableChip(
            label = uiText(R.string.label_nextcloud_preset),
            selected = nextcloudMode,
            onClick = { onNextcloudModeChange(true) },
            modifier = Modifier.weight(1f)
        )
        SelectableChip(
            label = uiText(R.string.dialog_custom_webdav_url),
            selected = !nextcloudMode,
            onClick = { onNextcloudModeChange(false) },
            modifier = Modifier.weight(1f)
        )
    }

    EinkLabeledField(
        label = if (nextcloudMode) uiText(R.string.dialog_nextcloud_host_https) else uiText(R.string.dialog_webdav_folder_url_https),
        value = hostOrUrl,
        onValueChange = onHostOrUrlChange,
        placeholder = if (nextcloudMode) "cloud.example.com" else "https://dav.example.com/files/"
    )
    EinkLabeledField(
        label = uiText(R.string.label_username),
        value = username,
        onValueChange = onUsernameChange,
        placeholder = uiText(R.string.label_your_username)
    )
    EinkLabeledField(
        label = uiText(R.string.label_app_password),
        value = password,
        onValueChange = onPasswordChange,
        placeholder = uiText(R.string.label_app_password),
        isPassword = true
    )

    if (nextcloudMode && hostOrUrl.isNotBlank() && username.isNotBlank()) {
        val preview = runCatching { WebDavSyncTransport.buildNextcloudUrl(hostOrUrl, username) }.getOrNull()
        if (preview != null) {
            Text(
                text = uiText(R.string.dialog_sync_path_booxday_sync, preview),
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray
            )
        }
    }
}

@Composable
private fun TrustCertificateSection(cert: SyncDialogScreen.TrustServerCert) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(22.dp))
        Text(
            text = uiText(R.string.dialog_server_certificate_not_trusted),
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
    Text(
        text = uiText(R.string.dialog_your_server_presented_a_self_signed_or_private),
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.darkGray
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = cert.subject, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
            Text(text = cert.sha256, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
        }
    }
}

@Composable
private fun MergePreviewSection(
    step: SyncDialogScreen.MergePreview,
    deviceName: String,
    onDeviceNameChange: (String) -> Unit,
    backupSavedNote: String?,
    onSaveLocalBackupFirst: () -> Unit
) {
    val hasCloudData = step.preview.rootState is SyncRootState.Ready
    val hasLocalData = step.preview.localPageCount > 0 || step.preview.localTaskCount > 0 || step.preview.localEventCount > 0
    val remotePeersText = step.preview.remotePeerNames
        .map { DeviceIdentityStore.friendlyModelName(it) }
        .joinToString(", ")
        .ifBlank { uiText(R.string.dialog_your_other_tablet) }

    Text(
        text = uiText(R.string.dialog_ready_to_sync_with, step.provider.displayName),
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    val summaryText = when {
        !hasCloudData -> uiText(R.string.dialog_this_tablet_is_the_first_device_in_this, step.preview.localPageCount, step.preview.localTaskCount, step.preview.localEventCount)
        !hasLocalData -> uiText(R.string.dialog_existing_synced_notes_found_from_everything_will_download, remotePeersText)
        else -> uiText(R.string.dialog_both_this_tablet_and_your_cloud_have_notes, remotePeersText)
    }
    Text(
        text = summaryText,
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.darkGray
    )

    EinkLabeledField(
        label = uiText(R.string.dialog_name_for_this_tablet),
        value = deviceName,
        onValueChange = onDeviceNameChange,
        placeholder = uiText(R.string.dialog_e_g_boox_go_10_3)
    )

    if (hasCloudData && hasLocalData) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            EinkSecondaryButton(
                text = uiText(R.string.dialog_save_local_backup_first),
                onClick = onSaveLocalBackupFirst,
                modifier = Modifier.fillMaxWidth()
            )
            if (backupSavedNote != null) {
                Text(
                    text = backupSavedNote,
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
            }
        }
    }
}

@Composable
private fun SyncPausedRecoveryCard(
    reason: SyncPausedReason,
    pendingMassDeletes: Int,
    onResolvePostRestore: (DeviceSyncRuntime.PostRestoreChoice) -> Unit,
    onKeepLocalData: () -> Unit,
    onApplyMassDeletes: () -> Unit,
    onRetryConnection: () -> Unit,
    onStartFreshCloudSpace: () -> Unit,
    onReconnectCloud: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(20.dp))
            Text(
                text = when (reason) {
                    SyncPausedReason.POST_RESTORE -> uiText(R.string.dialog_sync_paused_after_backup_restore)
                    SyncPausedReason.MASS_DELETE_GUARD -> uiText(R.string.dialog_review_remote_deletions, pendingMassDeletes)
                    SyncPausedReason.TRASHED_FOLDER -> uiText(R.string.dialog_booxday_sync_folder_missing)
                    SyncPausedReason.AUTH_EXPIRED -> uiText(R.string.dialog_sign_in_needed)
                    SyncPausedReason.NONE -> ""
                },
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
        }

        when (reason) {
            SyncPausedReason.POST_RESTORE -> {
                Text(
                    text = uiText(R.string.dialog_a_backup_was_restored_on_this_tablet_choose),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )
                EinkSecondaryButton(
                    text = uiText(R.string.dialog_keep_sync_paused),
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.KEEP_PAUSED) },
                    modifier = Modifier.fillMaxWidth()
                )
                EinkSecondaryButton(
                    text = uiText(R.string.dialog_merge_with_synced_data),
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.MERGE_WITH_CLOUD) },
                    modifier = Modifier.fillMaxWidth()
                )
                EinkPrimaryButton(
                    text = uiText(R.string.dialog_update_other_devices_from_backup),
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.UPDATE_OTHER_DEVICES) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SyncPausedReason.MASS_DELETE_GUARD -> {
                Text(
                    text = uiText(R.string.dialog_another_tablet_deleted_non_empty_notes_or_tasks, pendingMassDeletes),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    EinkSecondaryButton(
                        text = uiText(R.string.dialog_keep_local_data),
                        onClick = onKeepLocalData,
                        modifier = Modifier.weight(1f)
                    )
                    EinkPrimaryButton(
                        text = uiText(R.string.label_apply_deletions),
                        onClick = onApplyMassDeletes,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            SyncPausedReason.TRASHED_FOLDER -> {
                Text(
                    text = uiText(R.string.dialog_your_booxday_sync_folder_was_moved_to_trash),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_start_fresh),
                        onClick = onStartFreshCloudSpace,
                        modifier = Modifier.weight(1f)
                    )
                    EinkPrimaryButton(
                        text = uiText(R.string.label_retry_connection),
                        onClick = onRetryConnection,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            SyncPausedReason.AUTH_EXPIRED -> {
                Text(
                    text = uiText(R.string.dialog_your_cloud_sign_in_expired_reconnect_your_account),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )
                EinkPrimaryButton(
                    text = uiText(R.string.label_reconnect_account),
                    onClick = onReconnectCloud,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SyncPausedReason.NONE -> Unit
        }
    }
}

@Composable
private fun ConfirmTurnOffSection() {
    Text(
        text = uiText(R.string.dialog_turn_off_multi_device_sync),
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = uiText(R.string.dialog_your_notes_remain_safely_on_this_tablet_and),
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.darkGray
    )
}

@Composable
private fun ConfirmRemovePeerSection(peer: SyncPeerCursor) {
    val name = DeviceIdentityStore.friendlyModelName(peer.displayName.ifBlank { peer.model })
    Text(
        text = uiText(R.string.label_remove_2, name),
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = uiText(R.string.dialog_this_removes_the_tablet_from_your_synced_device),
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.darkGray
    )
}

@Composable
private fun SyncInlineBusyBanner(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = text,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )
        EinkLoadingDotsInline()
    }
}

@Composable
private fun SyncFeedbackBanner(message: String, isError: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (isError) 2.dp else 1.dp,
                color = EInkTheme.Colors.primary,
                shape = RoundedCornerShape(8.dp)
            )
            .padding(12.dp)
    ) {
        Text(
            text = message,
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
    }
}

@Composable
private fun SyncThinDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(EInkTheme.Divider.thickness)
            .background(EInkTheme.Divider.color)
    )
}

@Composable
private fun SelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = if (selected) EInkTheme.Colors.primary else EInkTheme.ModernDialog.background
    val fg = if (selected) EInkTheme.Colors.white else EInkTheme.Colors.primary
    Box(
        modifier = modifier
            .height(EInkTheme.Global.touchTarget)
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
            .noRippleClickable { onClick() }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun EinkLabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    isPassword: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EInkTheme.TextField.height)
                .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 10.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Colors.gray
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = TextStyle(fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.primary),
                cursorBrush = SolidColor(EInkTheme.Colors.primary),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

internal fun formatRelativeTime(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0L) return uiText(R.string.label_never_3)
    val diffMs = (nowMs - epochMs).coerceAtLeast(0L)
    if (diffMs < 60_000L) return uiText(R.string.label_just_now)
    if (diffMs < 60 * 60_000L) {
        val mins = (diffMs / 60_000L).coerceAtLeast(1L)
        return uiText(R.string.label_min_ago, mins)
    }
    val timeFmt = DisplayDates.simple("h:mm a", Locale.getDefault())
    val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
    val thenCal = Calendar.getInstance().apply { timeInMillis = epochMs }
    if (nowCal.get(Calendar.YEAR) == thenCal.get(Calendar.YEAR) &&
        nowCal.get(Calendar.DAY_OF_YEAR) == thenCal.get(Calendar.DAY_OF_YEAR)
    ) {
        return uiText(R.string.label_today_at, timeFmt.format(Date(epochMs)))
    }
    nowCal.add(Calendar.DAY_OF_YEAR, -1)
    if (nowCal.get(Calendar.YEAR) == thenCal.get(Calendar.YEAR) &&
        nowCal.get(Calendar.DAY_OF_YEAR) == thenCal.get(Calendar.DAY_OF_YEAR)
    ) {
        return uiText(R.string.label_yesterday_at, timeFmt.format(Date(epochMs)))
    }
    return DisplayDates.simple("MMM d, h:mm a", Locale.getDefault()).format(Date(epochMs))
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
