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
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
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
import com.boox.day.data.db.SyncPeerCursor
import com.boox.day.data.model.AccountType
import com.boox.day.devicesync.CloudPreviewInfo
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
import java.text.SimpleDateFormat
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
    data object ConfirmTurnOff : SyncDialogScreen()
    data class ConfirmRemovePeer(val peer: SyncPeerCursor) : SyncDialogScreen()
}

/**
 * E-Ink Multi-Device Sync Dialog (`Popup` / `KeyboardSafePopup` only, never `Dialog`; §10.2).
 *
 * Registered inside `SettingsDialogsHost` via `overlayRegistry.Overlay("multi_device_sync", ...)`
 * so BOOX raw stylus input is strictly blocked while open.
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
        } else if (!status.enabled && screen is SyncDialogScreen.ConnectedDashboard) {
            screen = SyncDialogScreen.ChooseCloud
        }
    }

    fun inspectGoogleDriveAccount(email: String) {
        scope.launch {
            busyMessage = "Checking Google Drive"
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
            } catch (e: Exception) {
                feedbackMessage = "Couldn't reach Google Drive. Check your connection and try again."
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
            feedbackMessage = "Google sign-in was cancelled."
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
            feedbackMessage = "Open this screen from BooxDay's main window to sign in."
            isErrorFeedback = true
            return
        }
        scope.launch {
            busyMessage = "Signing in to Personal OneDrive"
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
                    } catch (e: Exception) {
                        feedbackMessage = "Couldn't check OneDrive. Try again later."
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
            busyMessage = "Connecting to WebDAV server"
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
                feedbackMessage = "WebDAV requires a secure https:// server address."
                isErrorFeedback = true
            } catch (e: WebDavUntrustedCertificateException) {
                screen = SyncDialogScreen.TrustServerCert(
                    url = url,
                    username = user.trim(),
                    password = pass,
                    sha256 = e.sha256,
                    subject = e.subject
                )
            } catch (e: Exception) {
                feedbackMessage = "Couldn't reach the WebDAV server. Check the address, username, and password."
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
            onSelectWebDav = {
                feedbackMessage = null
                screen = SyncDialogScreen.WebDavForm
            },
            onBackToChooseCloud = {
                feedbackMessage = null
                screen = SyncDialogScreen.ChooseCloud
            },
            onTestWebDav = { probeWebDav(webDavHostOrUrl, webDavUsername, webDavPassword, null) },
            onTrustServerCert = { cert ->
                probeWebDav(cert.url, cert.username, cert.password, cert.sha256)
            },
            onSaveLocalBackupFirst = {
                scope.launch {
                    busyMessage = "Saving local backup"
                    val msg = withContext(Dispatchers.IO) {
                        when (val res = ExportService(context).createBackup()) {
                            is ExportService.ExportResult.Success -> {
                                val targetDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "BooxDayBackups").apply { mkdirs() }
                                val dest = File(targetDir, res.backupFile.name)
                                try {
                                    res.backupFile.copyTo(dest, overwrite = true)
                                    "Backup saved (${dest.name})."
                                } finally {
                                    res.backupFile.delete()
                                }
                            }
                            is ExportService.ExportResult.Error -> "Backup failed: ${res.message}"
                        }
                    }
                    backupSavedNote = msg
                    busyMessage = null
                }
            },
            onConfirmEnableSync = { previewStep ->
                scope.launch {
                    busyMessage = "Starting initial sync"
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
                            feedbackMessage = "Sync complete."
                            isErrorFeedback = false
                            screen = SyncDialogScreen.ConnectedDashboard
                        }
                        is SyncRunResult.Paused -> {
                            feedbackMessage = res.message ?: "Sync paused for review."
                            isErrorFeedback = true
                            screen = SyncDialogScreen.ConnectedDashboard
                        }
                        is SyncRunResult.UnsupportedAccount -> {
                            feedbackMessage = res.message
                            isErrorFeedback = true
                        }
                        is SyncRunResult.Failed -> {
                            feedbackMessage = res.message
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
                            feedbackMessage = "Up to date (pulled ${res.pulledOps}, sent ${res.pushedOps})."
                            isErrorFeedback = false
                        }
                        is SyncRunResult.Paused -> {
                            feedbackMessage = res.message ?: "Sync paused."
                            isErrorFeedback = true
                        }
                        is SyncRunResult.UnsupportedAccount -> {
                            feedbackMessage = res.message
                            isErrorFeedback = true
                        }
                        is SyncRunResult.Failed -> {
                            feedbackMessage = res.message
                            isErrorFeedback = true
                        }
                    }
                }
            },
            onIntervalChange = { hours -> DeviceSyncRuntime.updateIntervalHours(context, hours) },
            onSaveDeviceName = {
                DeviceSyncRuntime.renameThisDevice(context, deviceNameDraft)
                feedbackMessage = "Device name saved."
                isErrorFeedback = false
            },
            onRequestRemovePeer = { peer -> screen = SyncDialogScreen.ConfirmRemovePeer(peer) },
            onConfirmRemovePeer = { peer ->
                scope.launch {
                    busyMessage = "Removing device"
                    DeviceSyncRuntime.removePeerDevice(context, peer.peerDeviceId)
                    busyMessage = null
                    screen = SyncDialogScreen.ConnectedDashboard
                }
            },
            onCancelSubScreen = { screen = SyncDialogScreen.ConnectedDashboard },
            onForceFullResync = {
                scope.launch {
                    busyMessage = "Re-syncing from cloud"
                    val res = DeviceSyncRuntime.forceFullResync(context)
                    busyMessage = null
                    feedbackMessage = if (res is SyncRunResult.Success) "Full re-sync complete." else "Re-sync finished with notice."
                    isErrorFeedback = res !is SyncRunResult.Success
                }
            },
            onCopyDiagnostics = {
                val diag = DeviceSyncRuntime.buildDiagnosticsText(context)
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("BooxDay Sync Diagnostics", diag))
                feedbackMessage = "Sync diagnostics copied to clipboard."
                isErrorFeedback = false
            },
            onRequestTurnOff = { screen = SyncDialogScreen.ConfirmTurnOff },
            onConfirmTurnOff = {
                DeviceSyncRuntime.turnOffSync(context)
                feedbackMessage = "Multi-Device Sync turned off. Your notes stay on this tablet and in your cloud."
                isErrorFeedback = false
                screen = SyncDialogScreen.ChooseCloud
            },
            onResolvePostRestore = { choice ->
                scope.launch {
                    busyMessage = "Applying restore choice"
                    DeviceSyncRuntime.resolvePostRestore(context, choice)
                    busyMessage = null
                }
            },
            onApplyMassDeletes = {
                scope.launch {
                    busyMessage = "Applying remote deletions"
                    DeviceSyncRuntime.syncNow(context, allowMassDeletes = true)
                    busyMessage = null
                }
            },
            onStartFreshCloudSpace = {
                scope.launch {
                    busyMessage = "Creating fresh sync folder"
                    DeviceSyncRuntime.startFreshCloudSpace(context)
                    busyMessage = null
                }
            },
            onReconnectCloud = {
                when (status.provider) {
                    SyncProviderId.GOOGLE_DRIVE -> connectGoogleDrive()
                    SyncProviderId.ONEDRIVE -> connectOneDrivePersonal()
                    SyncProviderId.WEBDAV -> screen = SyncDialogScreen.WebDavForm
                    null -> screen = SyncDialogScreen.ChooseCloud
                }
            },
            existingGoogleEmail = existingGoogleEmail,
            onKeepLocalData = {
                DeviceSyncRuntime.keepLocalDataAfterMassDelete(context)
                feedbackMessage = "Your local notes were kept. Multi-Device Sync is now off on this tablet."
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
    onIntervalChange: (Int) -> Unit = {},
    onSaveDeviceName: () -> Unit = {},
    onRequestRemovePeer: (SyncPeerCursor) -> Unit = {},
    onConfirmRemovePeer: (SyncPeerCursor) -> Unit = {},
    onCancelSubScreen: () -> Unit = {},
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
            .widthIn(max = 520.dp)
            .heightIn(max = 680.dp)
            .background(EInkTheme.ModernDialog.background, shape)
            .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
            .padding(EInkTheme.ModernDialog.padding),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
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
                    imageVector = Icons.Default.Devices,
                    contentDescription = null,
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = "Multi-Device Sync",
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .size(EInkTheme.Global.touchTarget)
                    .noRippleClickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close",
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Divider
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Divider.thickness)
                .background(EInkTheme.Divider.color)
        )

        // Scrollable Body
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (busyMessage != null || status.isSyncing) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = busyMessage ?: "Syncing with your cloud",
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                    EinkLoadingDotsInline()
                }
            }

            if (!feedbackMessage.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = if (isErrorFeedback) 2.dp else 1.dp,
                            color = EInkTheme.Colors.primary,
                            shape = RoundedCornerShape(6.dp)
                        )
                        .padding(10.dp)
                ) {
                    Text(
                        text = feedbackMessage,
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = EInkTheme.Colors.primary
                    )
                }
            }

            // Actionable pause/recovery banners take top priority when Sync is enabled
            if (status.enabled && status.pausedReason != SyncPausedReason.NONE && screen is SyncDialogScreen.ConnectedDashboard) {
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
                    onPasswordChange = onWebDavPasswordChange,
                    onBack = onBackToChooseCloud,
                    onConnect = onTestWebDav
                )

                is SyncDialogScreen.TrustServerCert -> TrustCertificateSection(
                    cert = screen,
                    onCancel = { onSelectWebDav() },
                    onTrust = { onTrustServerCert(screen) }
                )

                is SyncDialogScreen.MergePreview -> MergePreviewSection(
                    step = screen,
                    deviceName = deviceNameDraft,
                    onDeviceNameChange = onDeviceNameDraftChange,
                    backupSavedNote = backupSavedNote,
                    onSaveLocalBackupFirst = onSaveLocalBackupFirst,
                    onBack = onBackToChooseCloud,
                    onStartSyncing = { onConfirmEnableSync(screen) }
                )

                is SyncDialogScreen.ConnectedDashboard -> ConnectedDashboardSection(
                    status = status,
                    deviceNameDraft = deviceNameDraft,
                    onDeviceNameDraftChange = onDeviceNameDraftChange,
                    onSaveDeviceName = onSaveDeviceName,
                    onSyncNow = onSyncNow,
                    onIntervalChange = onIntervalChange,
                    onRequestRemovePeer = onRequestRemovePeer,
                    onForceFullResync = onForceFullResync,
                    onCopyDiagnostics = onCopyDiagnostics,
                    onRequestTurnOff = onRequestTurnOff
                )

                is SyncDialogScreen.ConfirmTurnOff -> ConfirmTurnOffSection(
                    onCancel = onCancelSubScreen,
                    onConfirmTurnOff = onConfirmTurnOff
                )

                is SyncDialogScreen.ConfirmRemovePeer -> ConfirmRemovePeerSection(
                    peer = screen.peer,
                    onCancel = onCancelSubScreen,
                    onConfirmRemove = { onConfirmRemovePeer(screen.peer) }
                )
            }
        }

        // Bottom Close bar on root screens
        if (screen is SyncDialogScreen.ChooseCloud || screen is SyncDialogScreen.ConnectedDashboard) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start
            ) {
                EinkSecondaryButton(text = "Close", onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun ChooseCloudSection(
    existingGoogleEmail: String? = null,
    onSelectGoogleDrive: () -> Unit,
    onSelectOneDrive: () -> Unit,
    onSelectWebDav: () -> Unit
) {
    Text(
        text = "Keep your handwritten memos, tasks, and local events synced across all your BOOX tablets.",
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = "BooxDay has no servers. Your notes sync directly through a visible BooxDay/Sync folder in your own cloud.",
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )

    CloudProviderOptionRow(
        title = "Google Drive",
        subtitle = if (!existingGoogleEmail.isNullOrBlank()) {
            "Tap to connect $existingGoogleEmail (My Drive / BooxDay / Sync, app files only)."
        } else {
            "Stores sync data in My Drive / BooxDay / Sync (app files only)."
        },
        icon = Icons.Default.Cloud,
        onClick = onSelectGoogleDrive
    )
    CloudProviderOptionRow(
        title = "OneDrive (Personal)",
        subtitle = "Stores sync data in OneDrive / Apps / BooxDay / Sync. Requires a personal Microsoft account.",
        icon = Icons.Default.CloudSync,
        onClick = onSelectOneDrive
    )
    CloudProviderOptionRow(
        title = "WebDAV / Nextcloud",
        subtitle = "Sync directly to your own HTTPS Nextcloud or WebDAV server.",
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
    onPasswordChange: (String) -> Unit,
    onBack: () -> Unit,
    onConnect: () -> Unit
) {
    Text(
        text = "Connect WebDAV / Nextcloud",
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SelectableChip(
            label = "Nextcloud preset",
            selected = nextcloudMode,
            onClick = { onNextcloudModeChange(true) },
            modifier = Modifier.weight(1f)
        )
        SelectableChip(
            label = "Custom WebDAV URL",
            selected = !nextcloudMode,
            onClick = { onNextcloudModeChange(false) },
            modifier = Modifier.weight(1f)
        )
    }

    EinkLabeledField(
        label = if (nextcloudMode) "Nextcloud host (HTTPS)" else "WebDAV folder URL (HTTPS)",
        value = hostOrUrl,
        onValueChange = onHostOrUrlChange,
        placeholder = if (nextcloudMode) "cloud.example.com" else "https://dav.example.com/files/"
    )
    EinkLabeledField(
        label = "Username",
        value = username,
        onValueChange = onUsernameChange,
        placeholder = "your-username"
    )
    EinkLabeledField(
        label = "App password",
        value = password,
        onValueChange = onPasswordChange,
        placeholder = "App password",
        isPassword = true
    )

    if (nextcloudMode && hostOrUrl.isNotBlank() && username.isNotBlank()) {
        val preview = runCatching { WebDavSyncTransport.buildNextcloudUrl(hostOrUrl, username) }.getOrNull()
        if (preview != null) {
            Text(
                text = "Sync path: ${preview}BooxDay/Sync/",
                fontSize = EInkTheme.Typography.labelSmall,
                color = EInkTheme.Colors.darkGray
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EinkSecondaryButton(text = "Back", onClick = onBack)
        EinkPrimaryButton(
            text = "Connect Server",
            onClick = onConnect,
            enabled = hostOrUrl.isNotBlank() && username.isNotBlank() && password.isNotBlank(),
            width = 140.dp
        )
    }
}

@Composable
private fun TrustCertificateSection(
    cert: SyncDialogScreen.TrustServerCert,
    onCancel: () -> Unit,
    onTrust: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(22.dp))
        Text(
            text = "Server Certificate Not Trusted",
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
    Text(
        text = "Your server presented a self-signed or private certificate. Verify this SHA-256 fingerprint before trusting it:",
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
            .padding(10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = cert.subject, fontSize = EInkTheme.Typography.labelSmall, color = EInkTheme.Colors.darkGray)
            Text(text = cert.sha256, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EinkSecondaryButton(text = "Cancel", onClick = onCancel)
        EinkPrimaryButton(text = "Trust This Server", onClick = onTrust, width = 160.dp)
    }
}

@Composable
private fun MergePreviewSection(
    step: SyncDialogScreen.MergePreview,
    deviceName: String,
    onDeviceNameChange: (String) -> Unit,
    backupSavedNote: String?,
    onSaveLocalBackupFirst: () -> Unit,
    onBack: () -> Unit,
    onStartSyncing: () -> Unit
) {
    val hasCloudData = step.preview.rootState is SyncRootState.Ready
    val hasLocalData = step.preview.localPageCount > 0 || step.preview.localTaskCount > 0 || step.preview.localEventCount > 0

    Text(
        text = "Ready to Sync with ${step.provider.displayName}",
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    val summaryText = when {
        !hasCloudData -> "This tablet is the first device in this sync space. Your existing memos (${step.preview.localPageCount}), tasks (${step.preview.localTaskCount}), and local events (${step.preview.localEventCount}) will upload to BooxDay/Sync."
        !hasLocalData -> "Existing synced data found from ${step.preview.remotePeerNames.joinToString(", ").ifBlank { "your other tablet" }}. Everything will download to this tablet."
        else -> "Both this tablet and your cloud (${step.preview.remotePeerNames.joinToString(", ").ifBlank { "other device" }}) have notes. BooxDay will safely merge both without overwriting either side."
    }
    Text(
        text = summaryText,
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )

    EinkLabeledField(
        label = "Name for this tablet",
        value = deviceName,
        onValueChange = onDeviceNameChange,
        placeholder = "e.g., BOOX Go 10.3"
    )

    if (hasCloudData && hasLocalData) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            EinkSecondaryButton(
                text = "Save Local Backup First",
                onClick = onSaveLocalBackupFirst,
                modifier = Modifier.fillMaxWidth()
            )
            if (backupSavedNote != null) {
                Text(
                    text = backupSavedNote,
                    fontSize = EInkTheme.Typography.labelSmall,
                    color = EInkTheme.Colors.darkGray
                )
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EinkSecondaryButton(text = "Back", onClick = onBack)
        EinkPrimaryButton(
            text = "Start Syncing",
            onClick = onStartSyncing,
            enabled = deviceName.isNotBlank(),
            width = 140.dp
        )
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
                    SyncPausedReason.POST_RESTORE -> "Sync Paused After Backup Restore"
                    SyncPausedReason.MASS_DELETE_GUARD -> "Review $pendingMassDeletes Remote Deletions"
                    SyncPausedReason.TRASHED_FOLDER -> "BooxDay/Sync Folder Missing"
                    SyncPausedReason.AUTH_EXPIRED -> "Sign-In Needed"
                    SyncPausedReason.NONE -> ""
                },
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
        }

        when (reason) {
            SyncPausedReason.POST_RESTORE -> {
                Text(
                    text = "A backup was restored on this tablet. Choose how to proceed with your other synced tablets:",
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
                EinkSecondaryButton(
                    text = "Keep Sync Paused",
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.KEEP_PAUSED) },
                    modifier = Modifier.fillMaxWidth()
                )
                EinkSecondaryButton(
                    text = "Merge With Synced Data",
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.MERGE_WITH_CLOUD) },
                    modifier = Modifier.fillMaxWidth()
                )
                EinkPrimaryButton(
                    text = "Update Other Devices From Backup",
                    onClick = { onResolvePostRestore(DeviceSyncRuntime.PostRestoreChoice.UPDATE_OTHER_DEVICES) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SyncPausedReason.MASS_DELETE_GUARD -> {
                Text(
                    text = "Another device deleted $pendingMassDeletes non-empty notes or tasks. Sync paused to protect your data.",
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    EinkSecondaryButton(
                        text = "Keep Local Data",
                        onClick = onKeepLocalData,
                        modifier = Modifier.weight(1f)
                    )
                    EinkPrimaryButton(
                        text = "Apply Deletions",
                        onClick = onApplyMassDeletes,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            SyncPausedReason.TRASHED_FOLDER -> {
                Text(
                    text = "Your BooxDay/Sync folder was moved to Trash or deleted. Restore it in your cloud app and tap Retry, or start fresh.",
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    EinkSecondaryButton(
                        text = "Start Fresh",
                        onClick = onStartFreshCloudSpace,
                        modifier = Modifier.weight(1f)
                    )
                    EinkPrimaryButton(
                        text = "Retry Connection",
                        onClick = onRetryConnection,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            SyncPausedReason.AUTH_EXPIRED -> {
                Text(
                    text = "Your cloud sign-in expired. Reconnect your account to resume syncing.",
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
                EinkPrimaryButton(
                    text = "Reconnect Account",
                    onClick = onReconnectCloud,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            SyncPausedReason.NONE -> Unit
        }
    }
}

@Composable
private fun ConnectedDashboardSection(
    status: DeviceSyncUiStatus,
    deviceNameDraft: String,
    onDeviceNameDraftChange: (String) -> Unit,
    onSaveDeviceName: () -> Unit,
    onSyncNow: () -> Unit,
    onIntervalChange: (Int) -> Unit,
    onRequestRemovePeer: (SyncPeerCursor) -> Unit,
    onForceFullResync: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onRequestTurnOff: () -> Unit
) {
    // Cloud status card
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "${status.provider?.displayName ?: "Cloud"} — ${status.accountLabel.ifBlank { "Connected" }}",
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = if (status.lastSyncAt > 0L) "Last synced: ${formatTimestamp(status.lastSyncAt)}" else "Not synced yet",
            fontSize = EInkTheme.Typography.bodySmall,
            color = EInkTheme.Colors.darkGray
        )
        Text(
            text = "Syncs automatically after you write and quietly checks for changes while open.",
            fontSize = EInkTheme.Typography.labelSmall,
            color = EInkTheme.Colors.darkGray
        )
        if (status.pendingOutboxCount > 0) {
            Text(
                text = "Pending local changes: ${status.pendingOutboxCount}",
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray
            )
        }
        if (!status.lastError.isNullOrBlank() && status.pausedReason == SyncPausedReason.NONE) {
            Text(
                text = "Last notice: ${status.lastError}",
                fontSize = EInkTheme.Typography.labelSmall,
                color = EInkTheme.Colors.primary
            )
        }
        Spacer(Modifier.height(2.dp))
        EinkPrimaryButton(
            text = "Sync Now",
            onClick = onSyncNow,
            enabled = !status.isSyncing && status.pausedReason == SyncPausedReason.NONE,
            modifier = Modifier.fillMaxWidth()
        )
    }

    // Interval picker
    Text(
        text = "Background Sync Frequency",
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SelectableChip("Every 1h", status.intervalHours == 1, { onIntervalChange(1) }, Modifier.weight(1f))
        SelectableChip("Every 4h", status.intervalHours == 4, { onIntervalChange(4) }, Modifier.weight(1f))
        SelectableChip("On open only", status.intervalHours == 0, { onIntervalChange(0) }, Modifier.weight(1f))
    }

    // Connected devices list
    Text(
        text = "Connected Devices",
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )

    // This device (inline rename)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, EInkTheme.Colors.gray, RoundedCornerShape(6.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "This tablet",
            fontSize = EInkTheme.Typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.darkGray
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                BasicTextField(
                    value = deviceNameDraft,
                    onValueChange = onDeviceNameDraftChange,
                    singleLine = true,
                    textStyle = TextStyle(fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary),
                    cursorBrush = SolidColor(EInkTheme.Colors.primary),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            EinkSecondaryButton(
                text = "Save",
                onClick = onSaveDeviceName,
                enabled = deviceNameDraft.isNotBlank() && deviceNameDraft.trim() != status.deviceName,
                width = 76.dp
            )
        }
    }

    if (status.peers.isEmpty()) {
        Text(
            text = "No other tablets linked yet. Turn on Multi-Device Sync with the same cloud account on your second BOOX tablet.",
            fontSize = EInkTheme.Typography.bodySmall,
            color = EInkTheme.Colors.darkGray
        )
    } else {
        for (peer in status.peers) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, EInkTheme.Colors.gray, RoundedCornerShape(6.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = peer.displayName.ifBlank { peer.model },
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                    val dims = if (peer.screenWidthPx > 0) "${peer.screenWidthPx}×${peer.screenHeightPx} • " else ""
                    Text(
                        text = "${dims}Last seen: ${formatTimestamp(peer.lastSeenAt)}",
                        fontSize = EInkTheme.Typography.labelSmall,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                EinkSecondaryButton(
                    text = "Remove",
                    onClick = { onRequestRemovePeer(peer) },
                    width = 84.dp
                )
            }
        }
    }

    // Recovery & Diagnostics
    Text(
        text = "Recovery & Diagnostics",
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        EinkSecondaryButton(
            text = "Force Full Re-Sync",
            onClick = onForceFullResync,
            enabled = !status.isSyncing,
            modifier = Modifier.weight(1f)
        )
        EinkSecondaryButton(
            text = "Copy Diagnostics",
            onClick = onCopyDiagnostics,
            modifier = Modifier.weight(1f)
        )
    }
    EinkSecondaryButton(
        text = "Turn Off Multi-Device Sync",
        onClick = onRequestTurnOff,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ConfirmTurnOffSection(
    onCancel: () -> Unit,
    onConfirmTurnOff: () -> Unit
) {
    Text(
        text = "Turn Off Multi-Device Sync?",
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = "Your notes remain safely on this tablet and in your cloud folder, but new edits on this tablet will no longer sync with other devices.",
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EinkSecondaryButton(text = "Keep Sync On", onClick = onCancel, width = 128.dp)
        EinkPrimaryButton(text = "Turn Off Sync", onClick = onConfirmTurnOff, width = 136.dp)
    }
}

@Composable
private fun ConfirmRemovePeerSection(
    peer: SyncPeerCursor,
    onCancel: () -> Unit,
    onConfirmRemove: () -> Unit
) {
    Text(
        text = "Remove ${peer.displayName.ifBlank { peer.model }}?",
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Text(
        text = "This removes the tablet from your synced device list. Its existing notes already synced to this tablet stay intact.",
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.darkGray
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EinkSecondaryButton(text = "Cancel", onClick = onCancel)
        EinkPrimaryButton(text = "Remove Device", onClick = onConfirmRemove, width = 140.dp)
    }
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
            fontSize = EInkTheme.Typography.bodySmall,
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
            fontSize = EInkTheme.Typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.gray
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                textStyle = TextStyle(fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary),
                cursorBrush = SolidColor(EInkTheme.Colors.primary),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

private fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return "Never"
    return SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(epochMs))
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
