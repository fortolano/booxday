package com.boox.day.ui.dialogs

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.Divider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.data.StorageCalculator
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.model.AccountType
import com.boox.day.sync.BackupCloud
import com.boox.day.sync.BackupStateDetector
import com.boox.day.sync.CloudBackupService
import com.boox.day.sync.DriveBackupService
import com.boox.day.sync.OneDriveAccount
import com.boox.day.sync.OneDriveBackupService
import com.boox.day.sync.OneDriveSignIn
import com.boox.day.sync.turnsOnAutoBackupAfterSignIn
import com.boox.day.sync.outlook.OutlookAuthManager
import com.boox.day.sync.ExportService
import com.boox.day.sync.GoogleAuthManager
import com.boox.day.sync.LocalBackupService
import com.boox.day.sync.PostRestore
import com.boox.day.sync.SignInErrorText
import com.boox.day.ui.components.CloudBackupCard
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.ExistingBackupDetectedCard
import com.boox.day.ui.components.LocalBackupCard
import com.boox.day.ui.components.keyboardHeight
import com.boox.day.ui.components.LocalRestoreConfirmationPopup
import com.boox.day.ui.components.RestoreCard
import com.boox.day.ui.components.ScrollableWithIndicator
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.components.StorageInfoCard
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.google.android.gms.auth.api.signin.GoogleSignIn
import kotlinx.coroutines.launch

/**
 * Data & Backup Dialog - Storage, backup, restore, and maintenance.
 *
 * Contents (2 tabs):
 * - Tab 1 "Storage & Backup": StorageInfoCard, CloudBackupCard, RestoreCard
 * - Tab 2 "Maintenance": Clear Synced Data, Wipe All Data (with confirmations)
 *
 * E-Ink optimized: Uses Popup (not Dialog), noRippleClickable, EInkTheme constants.
 */

private enum class DataBackupTab {
    BackupRestore,
    Maintenance
}

/**
 * Phases for the intent-based backup workflow.
 * Users progress through: Intent → Destination/Source → Action
 */
sealed class BackupDialogPhase {
    /** Initial screen: "What would you like to do?" */
    object IntentSelection : BackupDialogPhase()

    /** Backup flow: "Where do you want to save?" */
    object BackupDestination : BackupDialogPhase()

    /** Restore flow: "Where is your backup?" */
    object RestoreSource : BackupDialogPhase()

    /** Cloud backup configuration and execution, for Google Drive or OneDrive (Nov 2026) */
    data class CloudBackupFlow(val cloud: BackupCloud) : BackupDialogPhase()

    /** Local backup execution (SAF file picker) */
    object LocalBackupFlow : BackupDialogPhase()

    /** Cloud restore: list backups, select, confirm */
    data class CloudRestoreFlow(val cloud: BackupCloud) : BackupDialogPhase()

    /** Which Microsoft account keeps the OneDrive backups (owner decision 86) */
    data class MicrosoftAccountChoice(val forRestore: Boolean) : BackupDialogPhase()

    /** Local restore: file picker, preview, confirm */
    object LocalRestoreFlow : BackupDialogPhase()

    /** Processing state with message */
    data class Processing(val message: String) : BackupDialogPhase()

    /** Success state with title and optional detail items */
    data class Success(
        val title: String,
        val details: List<String> = emptyList()
    ) : BackupDialogPhase()

    /** Error state with message */
    data class Error(val message: String) : BackupDialogPhase()
}

@Composable
fun DataBackupDialog(
    onDismiss: () -> Unit,
    // Danger Zone callbacks
    onClearSyncedDataOnly: (() -> Unit)? = null,
    onClearSyncedDataAndResync: (() -> Unit)? = null,
    onWipeAllData: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(DataBackupTab.BackupRestore) }
    var showWipeConfirmation by remember { mutableStateOf(false) }
    var showClearSyncedConfirmation by remember { mutableStateOf(false) }

    // Phase-based navigation state for intent workflow
    var currentPhase by remember { mutableStateOf<BackupDialogPhase>(BackupDialogPhase.IntentSelection) }
    val phaseHistory = remember { mutableStateListOf<BackupDialogPhase>() }

    // Navigation helpers
    fun navigateTo(phase: BackupDialogPhase) {
        phaseHistory.add(currentPhase)
        currentPhase = phase
    }

    fun navigateBack() {
        if (phaseHistory.isNotEmpty()) {
            currentPhase = phaseHistory.removeAt(phaseHistory.lastIndex)
        }
    }

    fun resetToIntent() {
        phaseHistory.clear()
        currentPhase = BackupDialogPhase.IntentSelection
    }

    // Storage state
    var storageInfo by remember { mutableStateOf<StorageCalculator.StorageInfo?>(null) }
    var isLoadingStorage by remember { mutableStateOf(true) }

    // Google Auth Manager, Drive Backup Service and Export Service
    val authManager = remember { GoogleAuthManager(context) }
    val driveBackupService = remember { DriveBackupService(context) }
    val exportService = remember { ExportService(context) }

    // Cloud backup state
    var isSignedIn by remember { mutableStateOf(authManager.isSignedIn()) }
    var userEmail by remember { mutableStateOf(authManager.getUserEmail()) }
    // Why the last Google sign-in failed, shown in the Google Drive card in place of "Not connected"
    var signInError by remember { mutableStateOf<String?>(null) }
    // The Google sign-in was started from the restore card: it never turns Auto Backup on (owner, Nov 2026)
    var googleSignInForRestore by remember { mutableStateOf(false) }
    // One backup cloud at a time (owner decision 85): Google Drive, OneDrive or none
    var backupDestination by remember { mutableStateOf(authManager.getBackupDestination()) }
    var backupFrequency by remember { mutableStateOf(authManager.getBackupFrequency()) }
    var lastBackupTime by remember { mutableStateOf(authManager.getLastBackupTime()) }
    var isBackupInProgress by remember { mutableStateOf(false) }
    var folderStatus by remember { mutableStateOf<String?>(null) }

    // OneDrive backup (owner decisions 85-88, Nov 2026)
    val oneDriveService = remember { OneDriveBackupService.create(context) }
    val outlookAuth = remember { OutlookAuthManager(context.applicationContext) }
    var oneDriveAccount by remember { mutableStateOf(authManager.getOneDriveAccount()) }
    var oneDriveSignInError by remember { mutableStateOf<String?>(null) }
    var oneDriveLastBackupTime by remember { mutableStateOf(authManager.getLastBackupTime(BackupCloud.ONEDRIVE)) }
    var oneDriveStatus by remember { mutableStateOf<String?>(null) }
    var calendarMicrosoftAccounts by remember { mutableStateOf<List<OneDriveAccount>>(emptyList()) }
    var isConnectingOneDrive by remember { mutableStateOf(false) }

    fun serviceFor(cloud: BackupCloud): CloudBackupService =
        if (cloud == BackupCloud.GOOGLE_DRIVE) driveBackupService else oneDriveService

    fun setDestination(cloud: BackupCloud?) {
        authManager.setBackupDestination(cloud)
        backupDestination = cloud
    }

    // Restore state
    var availableBackups by remember { mutableStateOf<List<DriveBackupService.BackupInfo>>(emptyList()) }
    var listedCloud by remember { mutableStateOf<BackupCloud?>(null) }
    var isLoadingBackups by remember { mutableStateOf(false) }
    var isRestoreInProgress by remember { mutableStateOf(false) }
    var restoreStatus by remember { mutableStateOf<String?>(null) }

    // Smart restore detection state (Phase 0)
    val backupStateDetector = remember { BackupStateDetector(context, driveBackupService) }
    var detectedBackupState by remember { mutableStateOf<BackupStateDetector.BackupState?>(null) }
    var isDetectingState by remember { mutableStateOf(false) }
    var showOverwriteConfirmation by remember { mutableStateOf(false) }

    // Local backup state
    val localBackupService = remember { LocalBackupService(context) }
    var isLocalSaveInProgress by remember { mutableStateOf(false) }
    var isLocalRestoreInProgress by remember { mutableStateOf(false) }
    var localSaveStatus by remember { mutableStateOf<String?>(null) }
    var localRestoreStatus by remember { mutableStateOf<String?>(null) }
    // A device file or a downloaded cloud backup waiting for "Restore from Backup?" (owner decision 87)
    val pendingRestore = remember { PendingRestore() }
    DisposableEffect(Unit) { onDispose { pendingRestore.cancel() } }
    var showBackupFilePicker by remember { mutableStateOf(false) }
    var lastLocalBackupTime by remember { mutableStateOf(GlobalAppSettings.current.lastLocalBackupTime) }

    // Function to detect backup state
    fun detectBackupState() {
        coroutineScope.launch {
            isDetectingState = true
            detectedBackupState = backupStateDetector.detectState()
            isDetectingState = false
        }
    }

    // Function to load backups from Drive (defined before enableBackupAfterOverwrite which calls it).
    // Nov 2026: the list of the cloud being shown, loaded when its list opens; a late answer from
    // the other cloud is dropped
    fun loadBackups(cloud: BackupCloud) {
        listedCloud = cloud
        availableBackups = emptyList()
        restoreStatus = null
        coroutineScope.launch {
            isLoadingBackups = true
            val result = serviceFor(cloud).listBackups()
            if (listedCloud != cloud) return@launch
            when (result) {
                is DriveBackupService.ListResult.Success -> {
                    availableBackups = result.backups
                }
                is DriveBackupService.ListResult.Error -> {
                    restoreStatus = uiText(R.string.dialog_failed_to_load_backups, result.message)
                }
            }
            isLoadingBackups = false
        }
    }

    // A cloud's list is read each time it opens (also back from a cancelled restore)
    LaunchedEffect(currentPhase) {
        (currentPhase as? BackupDialogPhase.CloudRestoreFlow)?.let { loadBackups(it.cloud) }
    }

    // "Back Up Now" for either cloud
    fun backUpNow(cloud: BackupCloud) {
        fun status(text: String?) {
            if (cloud == BackupCloud.GOOGLE_DRIVE) folderStatus = text else oneDriveStatus = text
        }
        coroutineScope.launch {
            isBackupInProgress = true
            status(uiText(R.string.label_creating_backup))
            // Only to the account on screen: Turn Off Backup or another account meanwhile stops it
            val account = authManager.backupAccountOf(cloud)

            when (val exportResult = exportService.createBackup()) {
                is ExportService.ExportResult.Success -> {
                    try {
                        status(uiText(R.string.label_uploading_to, cloud.label))

                        val stillWanted = { account != null && authManager.backupAccountOf(cloud) == account }
                        when (val uploadResult = serviceFor(cloud).uploadBackup(exportResult.backupFile, stillWanted)) {
                            is DriveBackupService.UploadResult.Success -> {
                                val now = System.currentTimeMillis()
                                if (cloud == BackupCloud.GOOGLE_DRIVE) lastBackupTime = now else oneDriveLastBackupTime = now
                                status(uiText(R.string.label_backup_complete, uploadResult.fileName))
                                currentPhase = BackupDialogPhase.Success(
                                    title = if (exportResult.warnings.isEmpty()) uiText(R.string.label_backup_complete_2) else uiText(R.string.dialog_backup_complete_with_notes),
                                    details = listOf(uiText(R.string.label_saved_to_2, cloud.label, uploadResult.fileName)) + exportResult.warnings
                                )
                            }
                            is DriveBackupService.UploadResult.Error -> {
                                status(uiText(R.string.label_upload_failed, uploadResult.message))
                            }
                            // Turned off or another account: the user has left this screen already
                            is DriveBackupService.UploadResult.Stopped -> status(null)
                        }
                    } finally {
                        exportResult.backupFile.delete()
                    }
                }
                is ExportService.ExportResult.Error -> {
                    status(uiText(R.string.label_backup_failed, exportResult.message))
                }
            }

            isBackupInProgress = false
        }
    }

    // Microsoft accounts already in Calendar Accounts, offered first (owner decision 86)
    LaunchedEffect(currentPhase) {
        if (currentPhase is BackupDialogPhase.MicrosoftAccountChoice) {
            calendarMicrosoftAccounts = OneDriveSignIn.calendarAccounts(context.applicationContext, outlookAuth)
        }
    }

    // Signs in to Microsoft for OneDrive backup, then opens OneDrive's backup or restore screen
    fun connectOneDrive(forRestore: Boolean, signIn: suspend (android.app.Activity) -> Result<OneDriveAccount>) {
        val activity = context as? android.app.Activity ?: return
        if (isConnectingOneDrive) return
        coroutineScope.launch {
            isConnectingOneDrive = true
            oneDriveSignInError = null
            signIn(activity).fold(
                onSuccess = { account ->
                    authManager.setOneDriveAccount(account)
                    oneDriveAccount = account
                    oneDriveLastBackupTime = authManager.getLastBackupTime(BackupCloud.ONEDRIVE)
                    oneDriveStatus = uiText(R.string.dialog_connected_to_onedrive)
                    // Like Google Drive: automatic backup starts by itself only when no cloud is
                    // chosen yet and the folder was read and has no backups to restore first; never
                    // on the way to restoring. A list that couldn't be read is said, Auto Backup stays off
                    val lookup = if (!forRestore && backupDestination == null) oneDriveService.listBackups() else null
                    if (turnsOnAutoBackupAfterSignIn(forRestore, backupDestination, lookup)) {
                        setDestination(BackupCloud.ONEDRIVE)
                    } else if (lookup is DriveBackupService.ListResult.Error) {
                        oneDriveStatus = lookup.message
                    }
                    // Only from the account choice: the user may have gone elsewhere meanwhile
                    if (currentPhase is BackupDialogPhase.MicrosoftAccountChoice) {
                        navigateBack()
                        navigateTo(
                            if (forRestore) BackupDialogPhase.CloudRestoreFlow(BackupCloud.ONEDRIVE)
                            else BackupDialogPhase.CloudBackupFlow(BackupCloud.ONEDRIVE)
                        )
                    }
                },
                onFailure = { oneDriveSignInError = OneDriveSignIn.errorText(it) }
            )
            isConnectingOneDrive = false
        }
    }

    // Function to handle enabling backup after overwrite confirmation
    fun enableBackupAfterOverwrite() {
        coroutineScope.launch {
            folderStatus = uiText(R.string.dialog_deleting_old_backups)
            val deleteResult = driveBackupService.deleteAllBackups()
            if (deleteResult.isSuccess) {
                val deletedCount = deleteResult.getOrNull() ?: 0
                folderStatus = uiText(R.string.dialog_deleted_old_backup_s, deletedCount)

                // Enable backup
                setDestination(BackupCloud.GOOGLE_DRIVE)

                // Reset detected state to show normal UI
                detectedBackupState = null

                // Ensure folder exists
                when (val folderResult = driveBackupService.ensureBackupFolder()) {
                    is DriveBackupService.FolderResult.Success -> {
                        folderStatus = uiText(R.string.label_backup_enabled)
                    }
                    is DriveBackupService.FolderResult.Error -> {
                        folderStatus = uiText(R.string.dialog_folder_setup_failed, folderResult.message)
                    }
                }
            } else {
                folderStatus = uiText(R.string.dialog_failed_to_delete_old_backups, deleteResult.exceptionOrNull()?.message)
            }
        }
    }

    // Activity result launcher for Google sign-in
    val signInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // A failed or cancelled sign-in is said in the card (Oct 2026); it used to show nothing
        if (result.resultCode == android.app.Activity.RESULT_CANCELED && result.data == null) {
            signInError = SignInErrorText.google(SignInErrorText.CANCELLED)
            return@rememberLauncherForActivityResult
        }
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        try {
            val account = task.getResult(com.google.android.gms.common.api.ApiException::class.java)
            if (account != null) {
                signInError = null
                authManager.setSelectedAccount(account)
                authManager.setDriveBackupEmail(account.email)
                isSignedIn = true
                userEmail = account.email

                // A sign-in started from the place list goes on to Google Drive's own step (8 Dec 2026,
                // review): it used to land back on the list, so Google Drive had to be tapped again
                when (currentPhase) {
                    is BackupDialogPhase.RestoreSource -> navigateTo(BackupDialogPhase.CloudRestoreFlow(BackupCloud.GOOGLE_DRIVE))
                    is BackupDialogPhase.BackupDestination -> navigateTo(BackupDialogPhase.CloudBackupFlow(BackupCloud.GOOGLE_DRIVE))
                    else -> Unit
                }

                // Owner, 25 Nov 2026: the same rule as OneDrive's sign-in. Auto Backup turns on by
                // itself only when no cloud is chosen yet and Drive's backups were listed and there
                // are none; never from the restore card, never after a list that couldn't be read
                // (the old "any backups?" check counted an error as none)
                val forRestore = googleSignInForRestore
                coroutineScope.launch {
                    val lookup = if (!forRestore && backupDestination == null) {
                        folderStatus = uiText(R.string.dialog_checking_for_existing_backups)
                        driveBackupService.listBackups()
                    } else {
                        null
                    }
                    if (turnsOnAutoBackupAfterSignIn(forRestore, backupDestination, lookup)) {
                        // Never in place of OneDrive's: one cloud at a time, the user switches on its screen
                        setDestination(BackupCloud.GOOGLE_DRIVE)

                        when (val folderResult = driveBackupService.ensureBackupFolder()) {
                            is DriveBackupService.FolderResult.Success -> {
                                folderStatus = if (folderResult.wasCreated) {
                                    uiText(R.string.dialog_backup_folder_created_on_google_drive)
                                } else {
                                    uiText(R.string.dialog_connected_to_backup_folder)
                                }
                            }
                            is DriveBackupService.FolderResult.Error -> {
                                folderStatus = uiText(R.string.dialog_folder_setup_failed, folderResult.message)
                            }
                        }
                    } else if (backupDestination == BackupCloud.GOOGLE_DRIVE) {
                        // Backup already enabled
                        folderStatus = uiText(R.string.dialog_backup_folder_ready)
                    } else {
                        // Backups there to restore first, a list that couldn't be read, or on the
                        // way to restoring: Auto Backup stays off until turned on on Drive's screen
                        folderStatus = null
                    }
                }
            }
        } catch (e: Exception) {
            // Sign-in failed - stay in disconnected state
            isSignedIn = false
            userEmail = null
            signInError = SignInErrorText.google((e as? com.google.android.gms.common.api.ApiException)?.statusCode)
        }
    }

    // SAF launcher for creating local backup archive (.zip)
    val createBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            coroutineScope.launch {
                // Navigate to Processing phase to show user we're working
                currentPhase = BackupDialogPhase.Processing(uiText(R.string.label_creating_backup))
                phaseHistory.clear() // Clear history so back button doesn't interfere

                when (val result = localBackupService.saveBackupToUri(uri)) {
                    is LocalBackupService.SaveResult.Success -> {
                        lastLocalBackupTime = System.currentTimeMillis()
                        // Update global settings
                        GlobalAppSettings.update(
                            GlobalAppSettings.current.copy(lastLocalBackupTime = lastLocalBackupTime)
                        )
                        // Refresh storage info
                        storageInfo = StorageCalculator.calculateStorage(context)
                        // Navigate to success with file name + any media/stroke omission warnings (Decision D2)
                        currentPhase = BackupDialogPhase.Success(
                            title = if (result.warnings.isEmpty()) uiText(R.string.label_backup_complete_2) else uiText(R.string.dialog_backup_complete_with_notes),
                            details = listOf(uiText(R.string.label_saved_to_3, result.fileName)) + result.warnings
                        )
                    }
                    is LocalBackupService.SaveResult.Error -> {
                        currentPhase = BackupDialogPhase.Error(uiText(R.string.label_backup_failed, result.message))
                    }
                }
            }
        }
    }



    // On initial load, detect backup state if already signed in
    LaunchedEffect(isSignedIn) {
        if (isSignedIn) {
            // Check if backup is already enabled
            if (backupDestination == BackupCloud.GOOGLE_DRIVE) {
                // Backup enabled - verify folder and show normal UI
                val existingFolderId = authManager.getBackupFolderId()
                if (existingFolderId != null) {
                    folderStatus = uiText(R.string.dialog_backup_folder_ready)
                } else {
                    folderStatus = uiText(R.string.dialog_verifying_backup_folder)
                    when (val folderResult = driveBackupService.ensureBackupFolder()) {
                        is DriveBackupService.FolderResult.Success -> {
                            folderStatus = if (folderResult.wasCreated) {
                                uiText(R.string.dialog_backup_folder_created_on_google_drive)
                            } else {
                                uiText(R.string.dialog_connected_to_existing_backup_folder)
                            }
                        }
                        is DriveBackupService.FolderResult.Error -> {
                            folderStatus = uiText(R.string.dialog_folder_setup_failed, folderResult.message)
                        }
                    }
                }
            } else {
                // Backup not enabled - detect state to determine UI
                folderStatus = uiText(R.string.dialog_checking_for_existing_backups)
                isDetectingState = true
                detectedBackupState = backupStateDetector.detectState()
                isDetectingState = false

                // Nov 2026: cleared either way; with backups found it stayed on "Checking..."
                folderStatus = null
            }
        }
    }

    // Load storage info on first composition
    LaunchedEffect(Unit) {
        isLoadingStorage = true
        storageInfo = StorageCalculator.calculateStorage(context)
        isLoadingStorage = false
    }

    // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.PanelDialog.widthFraction)  // Oct 2026: was 0.85f
                    .fillMaxHeight(EInkTheme.PanelDialog.heightFraction)  // was 0.75f
                    // Oct 2026 (owner): as tall as the content, up to the panel height, with the
                    // top where a full panel's top is, so the header and tabs never move
                    .wrapContentHeight(Alignment.Top)
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.PopupOverlay.padding)
            ) {
                // Dynamic header title based on phase
                val headerTitle = when {
                    selectedTab == DataBackupTab.Maintenance -> uiText(R.string.label_maintenance)
                    currentPhase is BackupDialogPhase.IntentSelection -> uiText(R.string.label_data_backup)
                    currentPhase is BackupDialogPhase.BackupDestination -> uiText(R.string.label_create_backup)
                    currentPhase is BackupDialogPhase.RestoreSource -> uiText(R.string.label_restore_backup)
                    currentPhase is BackupDialogPhase.CloudBackupFlow -> uiText(R.string.label_cloud_backup)
                    currentPhase is BackupDialogPhase.CloudRestoreFlow -> uiText(R.string.label_cloud_restore)
                    currentPhase is BackupDialogPhase.MicrosoftAccountChoice -> uiText(R.string.label_microsoft_account)
                    currentPhase is BackupDialogPhase.LocalBackupFlow -> uiText(R.string.label_local_backup_2)
                    currentPhase is BackupDialogPhase.LocalRestoreFlow -> uiText(R.string.label_local_restore)
                    currentPhase is BackupDialogPhase.Processing -> uiText(R.string.label_processing_2)
                    currentPhase is BackupDialogPhase.Success -> uiText(R.string.label_complete)
                    currentPhase is BackupDialogPhase.Error -> uiText(R.string.label_error_2)
                    else -> uiText(R.string.label_data_backup)
                }

                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                    ) {
                        // Back button (only show when in sub-phase)
                        if (phaseHistory.isNotEmpty() && selectedTab == DataBackupTab.BackupRestore) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = uiText(R.string.label_back),
                                modifier = Modifier
                                    .size(24.dp)
                                    .noRippleClickable { navigateBack() },
                                tint = EInkTheme.Colors.primary
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.CloudSync,
                                contentDescription = uiText(R.string.label_data_backup),
                                modifier = Modifier.size(24.dp),
                                tint = EInkTheme.Colors.primary
                            )
                        }
                        Text(
                            text = headerTitle,
                            fontSize = EInkTheme.PopupOverlay.titleFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.PopupOverlay.titleColor
                        )
                    }

                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Button.textColor
                        ),
                        border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_close),
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                // Tab Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.borderStrong),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    TabButton(
                        text = uiText(R.string.label_backup_restore),
                        isSelected = selectedTab == DataBackupTab.BackupRestore,
                        onClick = {
                            selectedTab = DataBackupTab.BackupRestore
                            resetToIntent() // Reset to intent selection when switching tabs
                        },
                        modifier = Modifier.weight(1f)
                    )
                    TabButton(
                        text = uiText(R.string.label_maintenance),
                        isSelected = selectedTab == DataBackupTab.Maintenance,
                        onClick = { selectedTab = DataBackupTab.Maintenance },
                        isDanger = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                // Tab Content
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                ) {
                    when (selectedTab) {
                        DataBackupTab.BackupRestore -> {
                            // Phase-based rendering for backup/restore workflow
                            when (currentPhase) {
                                is BackupDialogPhase.IntentSelection -> IntentSelectionContent(
                                    storageInfo = storageInfo,
                                    isLoadingStorage = isLoadingStorage,
                                    onBackupSelected = { navigateTo(BackupDialogPhase.BackupDestination) },
                                    onRestoreSelected = { navigateTo(BackupDialogPhase.RestoreSource) }
                                )

                                is BackupDialogPhase.BackupDestination, is BackupDialogPhase.RestoreSource -> {
                                    val google = CloudCardInfo(BackupCloud.GOOGLE_DRIVE, isSignedIn, userEmail, signInError, backupDestination == BackupCloud.GOOGLE_DRIVE)
                                    val oneDrive = CloudCardInfo(BackupCloud.ONEDRIVE, oneDriveAccount != null, oneDriveAccount?.address, oneDriveSignInError, backupDestination == BackupCloud.ONEDRIVE)
                                    val forRestore = currentPhase is BackupDialogPhase.RestoreSource
                                    val onConnect: (BackupCloud) -> Unit = { cloud ->
                                        if (cloud == BackupCloud.GOOGLE_DRIVE) {
                                            googleSignInForRestore = forRestore
                                            signInLauncher.launch(authManager.getSignInIntent())
                                        } else {
                                            navigateTo(BackupDialogPhase.MicrosoftAccountChoice(forRestore))
                                        }
                                    }
                                    if (forRestore) {
                                        RestoreSourceContent(
                                            clouds = listOf(google, oneDrive),
                                            onCloudSelected = { navigateTo(BackupDialogPhase.CloudRestoreFlow(it)) },
                                            onLocalSelected = { showBackupFilePicker = true },
                                            onConnect = onConnect
                                        )
                                    } else {
                                        BackupDestinationContent(
                                            clouds = listOf(google, oneDrive),
                                            onCloudSelected = { navigateTo(BackupDialogPhase.CloudBackupFlow(it)) },
                                            onLocalSelected = {
                                                createBackupLauncher.launch(localBackupService.generateBackupFileName())
                                            },
                                            onConnect = onConnect
                                        )
                                    }
                                }

                                is BackupDialogPhase.MicrosoftAccountChoice -> {
                                    val forRestore = (currentPhase as BackupDialogPhase.MicrosoftAccountChoice).forRestore
                                    MicrosoftAccountChoiceContent(
                                        calendarAccounts = calendarMicrosoftAccounts,
                                        isConnecting = isConnectingOneDrive,
                                        error = oneDriveSignInError,
                                        onUseAccount = { account ->
                                            connectOneDrive(forRestore) { OneDriveSignIn.useCalendarAccount(it, outlookAuth, account) }
                                        },
                                        onSignIn = { type ->
                                            connectOneDrive(forRestore) { OneDriveSignIn.signIn(it, outlookAuth, type) }
                                        }
                                    )
                                }

                                is BackupDialogPhase.CloudBackupFlow -> {
                                    val cloud = (currentPhase as BackupDialogPhase.CloudBackupFlow).cloud
                                    val isGoogle = cloud == BackupCloud.GOOGLE_DRIVE
                                    CloudBackupFlowContent(
                                        cloud = cloud,
                                        userEmail = if (isGoogle) userEmail else oneDriveAccount?.address,
                                        isAutoBackupOn = backupDestination == cloud,
                                        otherCloudOn = backupDestination?.takeIf { it != cloud },
                                        backupFrequency = backupFrequency,
                                        lastBackupTime = if (isGoogle) lastBackupTime else oneDriveLastBackupTime,
                                        isBackupInProgress = isBackupInProgress,
                                        statusMessage = if (isGoogle) folderStatus else oneDriveStatus,
                                        // One cloud at a time (owner decision 85): on here stops the other's
                                        onBackupEnabledChanged = { enabled ->
                                            setDestination(if (enabled) cloud else backupDestination.takeIf { it != cloud })
                                        },
                                        onBackupFrequencyChanged = { frequency ->
                                            backupFrequency = frequency
                                            authManager.setBackupFrequency(frequency)
                                        },
                                        onBackupNowClick = { backUpNow(cloud) },
                                        // Owner decision 74 (Nov 2026): stops backup on this tablet only. It was a
                                        // "Sign Out" that withdrew every Google permission BooxDay had, so calendar
                                        // sync and Task Sync stopped too, and reset the sync settings. OneDrive's
                                        // forgets its account the same way, never signing it out of Microsoft.
                                        onTurnOffBackupClick = {
                                            if (backupDestination == cloud) setDestination(null)
                                            if (isGoogle) {
                                                authManager.setBackupFolderId(null)
                                                detectedBackupState = null
                                            } else {
                                                authManager.setOneDriveAccount(null)
                                                oneDriveAccount = null
                                                oneDriveLastBackupTime = 0L
                                                oneDriveStatus = null
                                            }
                                            resetToIntent()
                                        }
                                    )
                                }

                                is BackupDialogPhase.CloudRestoreFlow -> {
                                    val cloud = (currentPhase as BackupDialogPhase.CloudRestoreFlow).cloud
                                    CloudRestoreFlowContent(
                                        cloud = cloud,
                                        userEmail = if (cloud == BackupCloud.GOOGLE_DRIVE) userEmail else oneDriveAccount?.address,
                                        backups = availableBackups,
                                        isLoadingBackups = isLoadingBackups,
                                        isRestoreInProgress = isRestoreInProgress,
                                        restoreStatus = restoreStatus,
                                        onRefreshBackups = { loadBackups(cloud) },
                                        onRestoreBackup = { backup ->
                                            coroutineScope.launch {
                                                // Owner decision 87: downloaded and previewed, then the
                                                // same "Restore from Backup?" as a device file. Cancel
                                                // goes back to this list.
                                                navigateTo(BackupDialogPhase.Processing(uiText(R.string.dialog_downloading_backup_from, cloud.label)))
                                                val problem = pendingRestore.offerDownload(
                                                    { serviceFor(cloud).downloadBackupToFile(backup.fileId) },
                                                    { localBackupService.previewBackupFromFile(it) }
                                                )
                                                if (problem != null) {
                                                    phaseHistory.clear()
                                                    currentPhase = BackupDialogPhase.Error(problem)
                                                }
                                            }
                                        }
                                    )
                                }

                                is BackupDialogPhase.LocalBackupFlow,
                                is BackupDialogPhase.LocalRestoreFlow -> {
                                    // These are handled by SAF launchers, show processing state
                                    BackupProgressContent(
                                        message = if (isLocalSaveInProgress) uiText(R.string.label_creating_backup) else uiText(R.string.label_restoring_data)
                                    )
                                }

                                is BackupDialogPhase.Processing -> {
                                    val phase = currentPhase as BackupDialogPhase.Processing
                                    BackupProgressContent(message = phase.message)
                                }

                                is BackupDialogPhase.Success -> {
                                    val phase = currentPhase as BackupDialogPhase.Success
                                    BackupSuccessContent(
                                        title = phase.title,
                                        details = phase.details,
                                        onDone = { resetToIntent() }
                                    )
                                }

                                is BackupDialogPhase.Error -> {
                                    val phase = currentPhase as BackupDialogPhase.Error
                                    BackupErrorContent(
                                        message = phase.message,
                                        onRetry = { resetToIntent() }, // Reset to start so user can try again
                                        onDone = { resetToIntent() }
                                    )
                                }
                            }
                        }

                        DataBackupTab.Maintenance -> MaintenanceContent(
                            showClearSyncedOption = onClearSyncedDataOnly != null || onClearSyncedDataAndResync != null,
                            onClearSyncedData = { showClearSyncedConfirmation = true },
                            onWipeAllData = if (onWipeAllData != null) {
                                { showWipeConfirmation = true }
                            } else null
                        )
                    }
                }
            }
        }
    }

    // Wipe confirmation dialog with typed "delete" confirmation
    if (showWipeConfirmation) {
        WipeAllDataConfirmationDialog(
            onDismiss = { showWipeConfirmation = false },
            onConfirm = {
                showWipeConfirmation = false
                onWipeAllData?.invoke()
            }
        )
    }

    // Clear synced data confirmation dialog
    if (showClearSyncedConfirmation) {
        ClearSyncedDataConfirmationDialog(
            onDismiss = { showClearSyncedConfirmation = false },
            onClearOnly = {
                showClearSyncedConfirmation = false
                onClearSyncedDataOnly?.invoke()
            },
            onClearAndResync = {
                showClearSyncedConfirmation = false
                onClearSyncedDataAndResync?.invoke()
            }
        )
    }

    // Overwrite backup confirmation popup (Smart Restore Detection)
    if (showOverwriteConfirmation && detectedBackupState?.existingBackupInfo != null) {
        OverwriteBackupConfirmationPopup(
            existingBackupInfo = detectedBackupState!!.existingBackupInfo!!,
            onConfirm = {
                showOverwriteConfirmation = false
                enableBackupAfterOverwrite()
            },
            onCancel = {
                showOverwriteConfirmation = false
            }
        )
    }

    // In-app backup file picker (replaces SAF system picker)
    if (showBackupFilePicker) {
        BackupFilePickerDialog(
            onFileSelected = { file ->
                showBackupFilePicker = false
                coroutineScope.launch {
                    isLocalRestoreInProgress = true
                    localRestoreStatus = uiText(R.string.dialog_reading_backup_file)

                    when (val result = localBackupService.previewBackupFromFile(file)) {
                        is LocalBackupService.PreviewResult.Success -> {
                            pendingRestore.offerFile(result.preview, file)
                            localRestoreStatus = null
                        }
                        is LocalBackupService.PreviewResult.Error -> {
                            localRestoreStatus = uiText(R.string.label_preview_failed, result.message)
                            currentPhase = BackupDialogPhase.Error(uiText(R.string.dialog_cannot_open_backup, result.message))
                        }
                    }

                    isLocalRestoreInProgress = false
                }
            },
            onDismiss = { showBackupFilePicker = false }
        )
    }

    // "Restore from Backup?" for a device file or a downloaded cloud backup (owner decision 87)
    pendingRestore.waiting?.let { waiting ->
        LocalRestoreConfirmationPopup(
            preview = waiting.preview,
            onConfirm = {
                coroutineScope.launch {
                    // Navigate to Processing phase to show user we're working
                    currentPhase = BackupDialogPhase.Processing(uiText(R.string.dialog_restoring_your_data))
                    phaseHistory.clear() // Clear history so back button doesn't interfere

                    when (val restoreResult = pendingRestore.confirm { localBackupService.restoreBackupFromFile(it) }) {
                        is LocalBackupService.RestoreResult.Success -> {
                            // Caches and page previews still hold the old data
                            PostRestore.invalidateCachesAndRestart(context)
                        }
                        is LocalBackupService.RestoreResult.Error -> {
                            currentPhase = BackupDialogPhase.Error(uiText(R.string.label_restore_failed, restoreResult.message))
                        }
                        null -> resetToIntent()
                    }
                }
            },
            onCancel = {
                pendingRestore.cancel()
                // A cloud backup was downloaded on the Processing screen: back to its list
                if (waiting.isDownload && currentPhase is BackupDialogPhase.Processing) navigateBack()
            }
        )
    }
}

@Composable
private fun TabButton(
    text: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    isDanger: Boolean = false,
    modifier: Modifier = Modifier
) {
    val backgroundColor = when {
        isSelected -> EInkTheme.Colors.primary
        else -> EInkTheme.Colors.background
    }
    val textColor = when {
        isSelected -> EInkTheme.Colors.white
        else -> EInkTheme.Colors.primary
    }
    // Show warning icon for danger tab when not selected
    val showWarning = isDanger && !isSelected

    Box(
        modifier = modifier
            .background(backgroundColor)
            .noRippleClickable(onClick = onClick)
            .padding(vertical = EInkTheme.Global.paddingSmall),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (showWarning) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = uiText(R.string.label_warning),
                    tint = textColor,
                    modifier = Modifier.size(16.dp)
                )
            }
            Text(
                text = text,
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                color = textColor
            )
        }
    }
}

@Composable
private fun MaintenanceContent(
    showClearSyncedOption: Boolean,
    onClearSyncedData: () -> Unit,
    onWipeAllData: (() -> Unit)?
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
        ) {
            // Warning banner - E-Ink styled (grayscale)
            Card(
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = EInkTheme.Colors.offWhite,
                border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.darkGray),
                elevation = 0.dp,
                shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(EInkTheme.Global.paddingMedium),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.warning_40px),
                        contentDescription = uiText(R.string.label_warning),
                        modifier = Modifier.size(24.dp),
                        tint = EInkTheme.Colors.primary
                    )
                    Text(
                        text = uiText(R.string.dialog_actions_in_this_section_can_permanently_delete_your),
                        fontSize = EInkTheme.Preferences.explanationFontSize,
                        color = EInkTheme.Colors.primary
                    )
                }
            }

            // Clear Synced Data - styled like SettingCard
            if (showClearSyncedOption) {
                SettingCard(
                    title = uiText(R.string.dialog_clear_all_synced_data),
                    description = uiText(R.string.dialog_remove_all_google_calendar_events_that_booxday_has)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.black)
                            .noRippleClickable { onClearSyncedData() }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.dialog_clear_synced_data),
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.black
                        )
                    }
                }
            }

            // Wipe All Data - styled like SettingCard but with warning emphasis
            if (onWipeAllData != null) {
                SettingCard(
                    title = uiText(R.string.dialog_wipe_all_app_data),
                    description = uiText(R.string.dialog_erase_everything_booxday_keeps_on_this_tablet_memos)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                        modifier = Modifier.padding(bottom = EInkTheme.Global.spacingSmall)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.warning_40px),
                            contentDescription = uiText(R.string.label_warning),
                            modifier = Modifier.size(20.dp),
                            tint = EInkTheme.Colors.primary
                        )
                        Text(
                            text = uiText(R.string.dialog_warning_this_cannot_be_undone),
                            fontSize = EInkTheme.Preferences.subLabelFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(EInkTheme.Colors.black)
                            .noRippleClickable { onWipeAllData() }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.label_wipe_everything),
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.white
                        )
                    }
                }
            }
        }
    }
}

/**
 * Wipe All Data confirmation dialog with typed "delete" confirmation.
 */
@Composable
private fun WipeAllDataConfirmationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    var typedText by remember { mutableStateOf("") }
    val confirmWord = "delete"
    val canConfirm = typedText.lowercase() == confirmWord

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        // The Popup gets no keyboard room of its own: center in the space above the keyboard
        // so the typed word and the buttons stay visible (scrolls if a small screen can't fit it)
        Box(
            modifier = Modifier.fillMaxSize().padding(bottom = keyboardHeight()),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .background(EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .verticalScroll(rememberScrollState())
                    .padding(EInkTheme.Global.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    painter = painterResource(R.drawable.warning_40px),
                    contentDescription = uiText(R.string.label_warning),
                    modifier = Modifier.size(48.dp),
                    tint = EInkTheme.Colors.primary
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = uiText(R.string.dialog_permanently_delete_all_data),
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                Text(
                    text = uiText(R.string.dialog_this_erases_from_this_tablet_n) +
                            uiText(R.string.dialog_memos_and_handwriting_n) +
                            uiText(R.string.dialog_tasks_and_task_pages_n) +
                            uiText(R.string.dialog_events_and_the_copies_of_your_synced_calendars) +
                            uiText(R.string.dialog_boox_notes_links_and_the_search_index_n) +
                            uiText(R.string.dialog_settings_ai_preferences_and_your_openrouter_key_n) +
                            uiText(R.string.dialog_calendar_account_sign_ins),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                // Oct 2026: say what stays, so nobody believes it is gone
                Text(
                    text = uiText(R.string.dialog_not_erased_your_google_outlook_or_icloud_calendars) +
                            (if (com.boox.day.BuildConfig.TASK_SYNC_ENABLED) uiText(R.string.dialog_your_tasks_in_google_tasks_or_on_your) else "") +
                            uiText(R.string.dialog_google_drive_and_onedrive_backups_and) +
                            uiText(R.string.dialog_android_s_own_backup_files_saved_to_documents) +
                            uiText(R.string.dialog_daily_notes_and_your_openrouter_key_in_your) +
                            uiText(R.string.dialog_delete_it_at_openrouter_ai_settings_keys_n),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                Text(
                    text = uiText(R.string.dialog_this_action_cannot_be_undone),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.padding))

                Text(
                    text = uiText(R.string.dialog_type_delete_to_confirm),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

                // Text input field
                BasicTextField(
                    value = typedText,
                    onValueChange = { typedText = it },
                    textStyle = TextStyle(
                        fontSize = EInkTheme.Typography.bodyLarge,
                        color = EInkTheme.Colors.primary,
                        textAlign = TextAlign.Center
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.darkGray, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
                        .padding(EInkTheme.Global.paddingMedium),
                    singleLine = true,
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            if (typedText.isEmpty()) {
                                Text(
                                    text = "delete",
                                    fontSize = EInkTheme.Typography.bodyLarge,
                                    color = EInkTheme.Colors.lightGray
                                )
                            }
                            innerTextField()
                        }
                    }
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.padding))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Colors.primary
                        ),
                        border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Colors.primary),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_cancel),
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    OutlinedButton(
                        onClick = onConfirm,
                        enabled = canConfirm,
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = if (canConfirm) EInkTheme.Colors.white else EInkTheme.Colors.gray,
                            backgroundColor = if (canConfirm) EInkTheme.Colors.primary else EInkTheme.Colors.lightGray,
                            disabledContentColor = EInkTheme.Colors.darkGray
                        ),
                        border = BorderStroke(
                            EInkTheme.Global.borderWidth,
                            if (canConfirm) EInkTheme.Colors.primary else EInkTheme.Colors.lightGray
                        ),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = uiText(R.string.dialog_wipe_all_data),
                                fontSize = EInkTheme.Typography.button,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Clear Synced Data confirmation dialog.
 */
@Composable
private fun ClearSyncedDataConfirmationDialog(
    onDismiss: () -> Unit,
    onClearOnly: () -> Unit,
    onClearAndResync: () -> Unit
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .background(EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.darkGray, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
                    .padding(EInkTheme.Global.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    painter = painterResource(R.drawable.warning_40px),
                    contentDescription = uiText(R.string.label_warning),
                    modifier = Modifier.size(40.dp),
                    tint = EInkTheme.Colors.primary
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = uiText(R.string.dialog_clear_synced_calendar_data_2),
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                Text(
                    text = uiText(R.string.dialog_this_will_remove_all_google_calendar_events_that) +
                            uiText(R.string.dialog_your_events_on_google_calendar_will_not_be),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = uiText(R.string.dialog_you_can_optionally_run_a_fresh_sync_right),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.darkGray,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

                // Three button row: Cancel, Clear Only, Clear & Sync. Each as wide as its words need and with
                // a smaller side padding: with equal thirds "Clear & Sync" broke onto two lines on the Palma 3
                fun share(label: String) = (label.length + 6).toFloat()
                val buttonPadding = PaddingValues(horizontal = 6.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                ) {
                    // Cancel button
                    OutlinedButton(
                        onClick = onDismiss,
                        contentPadding = buttonPadding,
                        modifier = Modifier
                            .weight(share(uiText(R.string.label_cancel)))
                            .height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Colors.primary
                        ),
                        border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Colors.primary),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_cancel),
                            maxLines = 1,
                            softWrap = false,
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    // Clear only button
                    OutlinedButton(
                        onClick = onClearOnly,
                        contentPadding = buttonPadding,
                        modifier = Modifier
                            .weight(share(uiText(R.string.label_clear_2)))
                            .height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Colors.primary
                        ),
                        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_clear_2),
                            maxLines = 1,
                            softWrap = false,
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    // Clear & Sync button
                    OutlinedButton(
                        onClick = onClearAndResync,
                        contentPadding = buttonPadding,
                        modifier = Modifier
                            .weight(share(uiText(R.string.label_clear_sync)))
                            .height(EInkTheme.Button.height),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Colors.white,
                            backgroundColor = EInkTheme.Colors.primary
                        ),
                        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary),
                        shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_clear_sync),
                            maxLines = 1,
                            softWrap = false,
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// Phase Content Composables
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Initial intent selection: "What would you like to do?"
 */
@Composable
private fun IntentSelectionContent(
    storageInfo: StorageCalculator.StorageInfo?,
    isLoadingStorage: Boolean,
    onBackupSelected: () -> Unit,
    onRestoreSelected: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        // Question prompt
        Text(
            text = uiText(R.string.dialog_what_would_you_like_to_do),
            fontSize = EInkTheme.Typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary,
            modifier = Modifier.padding(bottom = EInkTheme.Global.paddingSmall)
        )

        // Two option cards side by side
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            // Create Backup option
            IntentOptionCard(
                icon = Icons.Default.Backup,
                title = uiText(R.string.label_create_backup),
                description = uiText(R.string.dialog_save_your_data_to_keep_it_safe),
                onClick = onBackupSelected,
                modifier = Modifier.weight(1f)
            )

            // Restore Backup option
            IntentOptionCard(
                icon = Icons.Default.Restore,
                title = uiText(R.string.label_restore_backup),
                description = uiText(R.string.dialog_get_your_data_back_from_a_backup),
                onClick = onRestoreSelected,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))

        // Storage summary below the options (Oct 2026: the panel is as tall as its content)
        Divider(
            color = EInkTheme.Divider.subtleColor,
            thickness = EInkTheme.Divider.subtleThickness
        )

        StorageSummaryRow(
            storageInfo = storageInfo,
            isLoading = isLoadingStorage
        )
    }
}

/**
 * Clickable card for intent selection (Backup or Restore).
 */
@Composable
private fun IntentOptionCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .noRippleClickable(onClick = onClick),
        backgroundColor = EInkTheme.Colors.background,
        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary),
        elevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .padding(EInkTheme.Global.paddingMedium),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = EInkTheme.Colors.primary
            )
            Text(
                text = title,
                fontSize = EInkTheme.Preferences.cardTitleFontSize,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                textAlign = TextAlign.Center
            )
            Text(
                text = description,
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Compact storage summary row.
 */
@Composable
private fun StorageSummaryRow(
    storageInfo: StorageCalculator.StorageInfo?,
    isLoading: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = EInkTheme.Global.paddingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
    ) {
        Text(
            text = uiText(R.string.label_your_data),
            fontSize = EInkTheme.Preferences.subLabelFontSize,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )

        if (isLoading) {
            Text(
                text = uiText(R.string.label_loading),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.darkGray
            )
        } else if (storageInfo != null) {
            Text(
                text = uiText(R.string.dialog_pages_strokes_tasks_events, storageInfo.memoPagesCount, storageInfo.strokesCount, storageInfo.tasksCount, storageInfo.eventsCount),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray
            )
        }
    }
}

/** One cloud's card on "where to save" and "where is your backup" (Nov 2026: Google Drive or OneDrive). */
internal class CloudCardInfo(
    val cloud: BackupCloud,
    val isConnected: Boolean,
    val address: String?,
    /** Why the last sign-in failed, shown in place of "Not connected". */
    val signInError: String?,
    /** This cloud is where automatic backup goes (owner decision 85). */
    val isAutoBackupOn: Boolean
)

/**
 * One place on "where to save" and "where is your backup" (owner, 8 Dec 2026): a plain row to tap, with
 * the place's state in words. The screens used to show three cards, each with its bullets and its own
 * big black button, which was too much at once. A tap goes to that place's own step (its settings, its
 * backups, the sign-in or the system file picker), where its buttons are.
 */
@Composable
private fun CloudCard(info: CloudCardInfo, forRestore: Boolean, onOpen: () -> Unit, onConnect: () -> Unit) {
    PlaceRow(
        icon = Icons.Default.Cloud,
        title = info.cloud.label,
        status = when {
            !info.isConnected -> (info.signInError ?: uiText(R.string.label_not_connected)) + uiText(R.string.dialog_tap_to_connect)
            info.isAutoBackupOn && !forRestore -> listOfNotNull(info.address, uiText(R.string.dialog_automatic_backup_on)).joinToString(" · ")
            else -> info.address ?: uiText(R.string.label_connected)
        },
        hint = if (!forRestore && !info.isAutoBackupOn) uiText(R.string.dialog_can_back_up_automatically) else null,
        onClick = if (info.isConnected) onOpen else onConnect
    )
}

/**
 * Backup destination selection: "Where do you want to save?"
 */
@Composable
internal fun BackupDestinationContent(
    clouds: List<CloudCardInfo>,
    onCloudSelected: (BackupCloud) -> Unit,
    onLocalSelected: () -> Unit,
    onConnect: (BackupCloud) -> Unit
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            Text(
                text = uiText(R.string.dialog_where_should_the_backup_go),
                fontSize = EInkTheme.Preferences.cardTitleFontSize,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )

            // Google Drive and OneDrive
            clouds.forEach { info ->
                CloudCard(info, forRestore = false, onOpen = { onCloudSelected(info.cloud) }, onConnect = { onConnect(info.cloud) })
            }

            // A file on this tablet
            PlaceRow(
                icon = Icons.Default.PhoneAndroid,
                title = uiText(R.string.label_this_tablet),
                status = uiText(R.string.dialog_save_a_file_in_downloads_or_on_an),
                hint = null,
                onClick = onLocalSelected
            )

            // What's included section
            WhatsIncludedSection()
        }
    }
}

/**
 * Restore source selection: "Where is your backup?"
 */
@Composable
internal fun RestoreSourceContent(
    clouds: List<CloudCardInfo>,
    onCloudSelected: (BackupCloud) -> Unit,
    onLocalSelected: () -> Unit,
    onConnect: (BackupCloud) -> Unit
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            Text(
                text = uiText(R.string.dialog_where_is_your_backup),
                fontSize = EInkTheme.Preferences.cardTitleFontSize,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )

            // Google Drive and OneDrive
            clouds.forEach { info ->
                CloudCard(info, forRestore = true, onOpen = { onCloudSelected(info.cloud) }, onConnect = { onConnect(info.cloud) })
            }

            // A backup file on this tablet
            PlaceRow(
                icon = Icons.Default.PhoneAndroid,
                title = uiText(R.string.dialog_a_file_on_this_tablet),
                status = uiText(R.string.dialog_pick_the_backup_file),
                hint = null,
                onClick = onLocalSelected
            )

            // Warning message
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = EInkTheme.Colors.primary
                )
                Text(
                    text = uiText(R.string.dialog_restoring_replaces_everything_on_this_tablet_you_see),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.primary
                )
            }
        }
    }
}
/**
 * Which Microsoft account keeps the OneDrive backups (owner decision 86, Nov 2026): an Outlook
 * account already in Calendar Accounts first (Microsoft then shows only its consent page), or a
 * new sign-in with a personal or a work or school account.
 */
@Composable
internal fun MicrosoftAccountChoiceContent(
    calendarAccounts: List<OneDriveAccount>,
    isConnecting: Boolean,
    error: String?,
    onUseAccount: (OneDriveAccount) -> Unit,
    onSignIn: (AccountType) -> Unit
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            Text(
                text = uiText(R.string.dialog_which_microsoft_account_should_keep_your_backups),
                fontSize = EInkTheme.Preferences.cardTitleFontSize,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )

            if (calendarAccounts.isNotEmpty()) {
                Text(
                    text = uiText(R.string.dialog_already_in_calendar_accounts_no_password_needed),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.gray
                )
                calendarAccounts.forEach { account ->
                    AccountChoiceButton(
                        label = uiText(R.string.label_use_2, account.address),
                        caption = null,
                        filled = true,
                        enabled = !isConnecting,
                        onClick = { onUseAccount(account) }
                    )
                }
                Text(
                    text = uiText(R.string.dialog_or_sign_in_with_another_account),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.gray
                )
            }

            AccountChoiceButton(
                label = uiText(R.string.label_personal_account),
                caption = uiText(R.string.dialog_outlook_com_hotmail_or_live),
                filled = calendarAccounts.isEmpty(),
                enabled = !isConnecting,
                onClick = { onSignIn(AccountType.OUTLOOK_PERSONAL) }
            )
            AccountChoiceButton(
                label = uiText(R.string.dialog_work_or_school_account),
                caption = uiText(R.string.dialog_microsoft_365_at_work_or_school),
                filled = false,
                enabled = !isConnecting,
                onClick = { onSignIn(AccountType.OUTLOOK_WORK_SCHOOL) }
            )

            if (isConnecting) {
                Text(
                    text = uiText(R.string.dialog_finish_signing_in_on_microsoft_s_page),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.primary
                )
            } else if (error != null) {
                Text(
                    text = error,
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.primary
                )
            }

            Text(
                text = uiText(R.string.dialog_booxday_can_see_only_its_own_folder_in),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(EInkTheme.Colors.offWhite, RoundedCornerShape(6.dp))
                    .padding(12.dp)
            )
        }
    }
}

@Composable
private fun AccountChoiceButton(label: String, caption: String?, filled: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Button.height)
                .background(if (filled) EInkTheme.Colors.primary else EInkTheme.Colors.background, RoundedCornerShape(6.dp))
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                .then(if (enabled) Modifier.noRippleClickable(onClick = onClick) else Modifier)
                .padding(horizontal = EInkTheme.Global.paddingMedium),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (filled) EInkTheme.Colors.white else EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (caption != null) {
            Text(
                text = caption,
                fontSize = EInkTheme.Preferences.infoLabelFontSize,
                color = EInkTheme.Colors.gray
            )
        }
    }
}

/** A place to save to or restore from: icon, name, state, and a chevron saying "tap to go on". */
@Composable
private fun PlaceRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    status: String,
    hint: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = EInkTheme.Global.paddingMedium, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(26.dp),
            tint = EInkTheme.Colors.primary
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = EInkTheme.Preferences.cardTitleFontSize,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = status,
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.darkGray,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (hint != null) {
                Text(
                    text = hint,
                    fontSize = EInkTheme.Preferences.infoLabelFontSize,
                    color = EInkTheme.Colors.darkGray
                )
            }
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(28.dp),
            tint = EInkTheme.Colors.primary
        )
    }
}

/**
 * What's included in a backup: one short paragraph (8 Dec 2026), not a box of seven bullets.
 */
@Composable
private fun WhatsIncludedSection() {
    Text(
        text = uiText(R.string.dialog_a_backup_holds_your_memos_and_drawings_tasks) +
            uiText(R.string.dialog_notebooks_read_handwriting_daily_summaries_and_settings),
        fontSize = EInkTheme.Preferences.explanationFontSize,
        color = EInkTheme.Colors.darkGray
    )
}

/**
 * Cloud backup configuration flow.
 */
@Composable
internal fun CloudBackupFlowContent(
    cloud: BackupCloud,
    userEmail: String?,
    /** This cloud is where automatic backup goes. */
    isAutoBackupOn: Boolean,
    /** The other cloud, when automatic backup goes there now (owner decision 85: one at a time). */
    otherCloudOn: BackupCloud?,
    backupFrequency: String,
    lastBackupTime: Long,
    isBackupInProgress: Boolean,
    statusMessage: String?,
    onBackupEnabledChanged: (Boolean) -> Unit,
    onBackupFrequencyChanged: (String) -> Unit,
    onBackupNowClick: () -> Unit,
    onTurnOffBackupClick: () -> Unit
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            // Header with account info
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Cloud,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = EInkTheme.Colors.primary
                    )
                    Column {
                        Text(
                            text = uiText(R.string.label_backup, cloud.label),
                            fontSize = EInkTheme.Preferences.cardTitleFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )
                        Text(
                            text = uiText(R.string.label_connected_3, userEmail ?: uiText(R.string.label_unknown)),
                            fontSize = EInkTheme.Preferences.infoLabelFontSize,
                            color = EInkTheme.Colors.gray
                        )
                        if (cloud == BackupCloud.ONEDRIVE) {
                            Text(
                                text = uiText(R.string.dialog_kept_in_onedrive_apps_booxday),
                                fontSize = EInkTheme.Preferences.infoLabelFontSize,
                                color = EInkTheme.Colors.gray
                            )
                        }
                    }
                }

                // Review, Nov 2026: a button of the standard 44 dp height; the text alone was a
                // touch target well under the 42 dp minimum
                EinkSecondaryButton(
                    text = uiText(R.string.dialog_turn_off_backup),
                    onClick = onTurnOffBackupClick
                )
            }

            Divider(
                color = EInkTheme.Divider.subtleColor,
                thickness = EInkTheme.Divider.subtleThickness
            )

            // Auto Backup toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = uiText(R.string.label_auto_backup),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                    Text(
                        text = uiText(R.string.dialog_automatically_backup_your_data),
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
                EInkToggle(
                    checked = isAutoBackupOn,
                    onCheckedChange = { onBackupEnabledChanged(it) }
                )
            }

            // Said before the switch is turned on: one backup cloud at a time (owner decision 85)
            if (otherCloudOn != null && !isAutoBackupOn) {
                Text(
                    text = uiText(R.string.dialog_auto_backup_goes_to_now_turning_it_on, otherCloudOn.label) +
                        uiText(R.string.dialog_the_backups_on_stay_there, otherCloudOn.label),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.primary
                )
            }

            // Frequency selector (if enabled)
            if (isAutoBackupOn) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiText(R.string.label_frequency),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = EInkTheme.Colors.primary
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf("Daily", "Weekly", "Monthly").forEach { freq ->
                            val isSelected = backupFrequency == freq
                            Box(
                                modifier = Modifier
                                    .background(
                                        if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.offWhite,
                                        RoundedCornerShape(4.dp)
                                    )
                                    .border(
                                        EInkTheme.Global.borderWidth,
                                        if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.lightGray,
                                        RoundedCornerShape(4.dp)
                                    )
                                    .noRippleClickable { onBackupFrequencyChanged(freq) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = frequencyLabel(freq),
                                    fontSize = EInkTheme.Preferences.chipFontSize,
                                    color = if (isSelected) EInkTheme.Colors.white else EInkTheme.Colors.primary
                                )
                            }
                        }
                    }
                }
            }

            // Last backup info
            if (lastBackupTime > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiText(R.string.label_last_backup),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = EInkTheme.Colors.primary
                    )
                    Text(
                        text = formatBackupTimestamp(lastBackupTime),
                        fontSize = EInkTheme.Preferences.infoValueFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
            }

            Divider(
                color = EInkTheme.Divider.subtleColor,
                thickness = EInkTheme.Divider.subtleThickness
            )

            // Status message
            if (statusMessage != null) {
                Text(
                    text = statusMessage,
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = if (statusMessage.startsWith("\u2713")) EInkTheme.Colors.primary else EInkTheme.Colors.gray
                )
            }

            // Backup Now button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Button.height)
                    .background(
                        if (isBackupInProgress) EInkTheme.Colors.lightGray else EInkTheme.Colors.primary,
                        RoundedCornerShape(6.dp)
                    )
                    .then(
                        if (isBackupInProgress) Modifier else Modifier.noRippleClickable(onClick = onBackupNowClick)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isBackupInProgress) {
                    Text(
                        text = uiText(R.string.label_backing_up),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                } else {
                    Text(
                        text = uiText(R.string.label_backup_now),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.white
                    )
                }
            }
        }
    }
}

/**
 * Cloud restore flow - list and select backups.
 */
@Composable
internal fun CloudRestoreFlowContent(
    cloud: BackupCloud,
    userEmail: String?,
    backups: List<DriveBackupService.BackupInfo>,
    isLoadingBackups: Boolean,
    isRestoreInProgress: Boolean,
    restoreStatus: String?,
    onRefreshBackups: () -> Unit,
    onRestoreBackup: (DriveBackupService.BackupInfo) -> Unit
) {
    ScrollableWithIndicator(
        modifier = Modifier.fillMaxWidth(),
        wrapHeight = true
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = uiText(R.string.label_backups_on, cloud.label),
                        fontSize = EInkTheme.Preferences.cardTitleFontSize,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                    Text(
                        text = uiText(R.string.label_from_4, userEmail ?: uiText(R.string.label_unknown)),
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = uiText(R.string.label_refresh),
                    modifier = Modifier
                        .size(24.dp)
                        .noRippleClickable(onClick = onRefreshBackups),
                    tint = EInkTheme.Colors.primary
                )
            }

            Divider(
                color = EInkTheme.Divider.subtleColor,
                thickness = EInkTheme.Divider.subtleThickness
            )

            // Status message
            if (restoreStatus != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(EInkTheme.Colors.offWhite, RoundedCornerShape(4.dp))
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isRestoreInProgress && restoreStatus.startsWith("\u2713")) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = EInkTheme.Colors.primary
                        )
                    }
                    Text(
                        text = restoreStatus,
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.primary
                    )
                }
            }

            // Loading state
            if (isLoadingBackups) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = EInkTheme.Global.paddingLarge),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_loading_backups),
                        fontSize = EInkTheme.Preferences.explanationFontSize,
                        color = EInkTheme.Colors.darkGray
                    )
                }
            } else if (backups.isEmpty()) {
                Text(
                    text = uiText(R.string.dialog_no_backups_found_on, cloud.label),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.gray,
                    modifier = Modifier.padding(vertical = EInkTheme.Global.paddingMedium)
                )
            } else {
                // Backup list
                backups.forEach { backup ->
                    BackupListItem(
                        backup = backup,
                        isRestoreInProgress = isRestoreInProgress,
                        onRestore = { onRestoreBackup(backup) }
                    )
                }
            }
        }
    }
}

/**
 * Single backup item in the list.
 */
@Composable
private fun BackupListItem(
    backup: DriveBackupService.BackupInfo,
    isRestoreInProgress: Boolean,
    onRestore: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        backgroundColor = EInkTheme.Colors.background,
        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.lightGray),
        elevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(EInkTheme.Global.paddingMedium),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = backup.fileName,
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.primary
                )
                Text(
                    text = uiText(R.string.label_created_2, formatBackupTimestamp(backup.createdTime)),
                    fontSize = EInkTheme.Preferences.infoLabelFontSize,
                    color = EInkTheme.Colors.gray
                )
                Text(
                    text = uiText(R.string.label_size_2, formatFileSize(backup.sizeBytes)),
                    fontSize = EInkTheme.Preferences.infoLabelFontSize,
                    color = EInkTheme.Colors.gray
                )
            }

            Box(
                modifier = Modifier
                    .background(
                        if (isRestoreInProgress) EInkTheme.Colors.lightGray else EInkTheme.Colors.primary,
                        RoundedCornerShape(4.dp)
                    )
                    .then(
                        if (isRestoreInProgress) Modifier else Modifier.noRippleClickable(onClick = onRestore)
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = uiText(R.string.label_restore),
                    fontSize = EInkTheme.Preferences.chipFontSize,
                    fontWeight = FontWeight.Medium,
                    color = if (isRestoreInProgress) EInkTheme.Colors.gray else EInkTheme.Colors.white
                )
            }
        }
    }
}

/**
 * Progress content during backup/restore operations.
 * E-Ink optimized: Uses static icon instead of animated spinner.
 */
@Composable
internal fun BackupProgressContent(message: String) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = EInkTheme.Global.padding),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .background(EInkTheme.Colors.offWhite, RoundedCornerShape(12.dp))
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.lightGray, RoundedCornerShape(12.dp))
                .padding(EInkTheme.Global.paddingLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            // Static sync icon instead of animated spinner (e-ink friendly)
            Icon(
                imageVector = Icons.Default.Sync,
                contentDescription = uiText(R.string.label_processing_2),
                modifier = Modifier.size(48.dp),
                tint = EInkTheme.Colors.primary
            )
            Text(
                text = message,
                fontSize = EInkTheme.Typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                textAlign = TextAlign.Center
            )
            Text(
                text = uiText(R.string.label_please_wait),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray
            )
        }
    }
}

/**
 * Success content after backup/restore completes.
 * E-Ink optimized: Clean layout with structured details display.
 */
@Composable
private fun BackupSuccessContent(
    title: String,
    details: List<String>,
    onDone: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = EInkTheme.Global.padding),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .background(EInkTheme.Colors.background, RoundedCornerShape(12.dp))
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(12.dp))
                .padding(EInkTheme.Global.paddingLarge),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Success icon with checkmark
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(EInkTheme.Colors.offWhite, RoundedCornerShape(28.dp))
                    .border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(28.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = uiText(R.string.label_success),
                    modifier = Modifier.size(32.dp),
                    tint = EInkTheme.Colors.primary
                )
            }

            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

            // Title
            Text(
                text = title,
                fontSize = EInkTheme.Typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                textAlign = TextAlign.Center
            )

            // Details list (if any)
            if (details.isNotEmpty()) {
                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(EInkTheme.Colors.offWhite, RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    details.forEach { detail ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "\u2022",
                                fontSize = EInkTheme.Typography.bodyMedium,
                                color = EInkTheme.Colors.primary
                            )
                            Text(
                                text = detail,
                                fontSize = EInkTheme.Preferences.explanationFontSize,
                                color = EInkTheme.Colors.gray
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

            // Close button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Button.height)
                    .background(EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                    .noRippleClickable(onClick = onDone),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = uiText(R.string.label_close),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.white
                )
            }
        }
    }
}

/**
 * Error content when backup/restore fails.
 */
@Composable
private fun BackupErrorContent(
    message: String,
    onRetry: () -> Unit,
    onDone: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = EInkTheme.Global.padding),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = uiText(R.string.label_error_2),
                modifier = Modifier.size(64.dp),
                tint = EInkTheme.Colors.primary
            )
            Text(
                text = uiText(R.string.dialog_something_went_wrong),
                fontSize = EInkTheme.Typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = message,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.gray,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

            Row(
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
            ) {
                Box(
                    modifier = Modifier
                        .height(EInkTheme.Button.height)
                        .background(EInkTheme.Colors.offWhite, RoundedCornerShape(6.dp))
                        .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                        .noRippleClickable(onClick = onRetry)
                        .padding(horizontal = EInkTheme.Global.paddingLarge),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_try_again),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                }

                Box(
                    modifier = Modifier
                        .height(EInkTheme.Button.height)
                        .background(EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                        .noRippleClickable(onClick = onDone)
                        .padding(horizontal = EInkTheme.Global.paddingLarge),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_go_back_2),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.white
                    )
                }
            }
        }
    }
}

/**
 * Format timestamp for display.
 */
private fun formatBackupTimestamp(timestamp: Long): String {
    val sdf = DisplayDates.simple("MMM d, yyyy 'at' h:mm a", java.util.Locale.getDefault())
    return sdf.format(java.util.Date(timestamp))
}

/**
 * Format file size for display.
 */
private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
