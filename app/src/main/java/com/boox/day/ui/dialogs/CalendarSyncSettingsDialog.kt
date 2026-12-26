package com.boox.day.ui.dialogs

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import kotlinx.coroutines.delay
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import com.boox.day.i18n.uiText
import com.boox.day.R
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.data.model.AccountType
import com.boox.day.sync.SyncResult
import com.boox.day.ui.components.ScrollableWithIndicator
import com.boox.day.sync.MultiAccountSyncViewModel
import com.boox.day.ui.messages.AiFeedbackMessages
import com.boox.day.diagnostics.Log
import com.boox.day.ui.components.AccountCalendarList
import com.boox.day.ui.components.CALDAV_TAB_LABEL
import com.boox.day.ui.components.CalDavAddButtons
import com.boox.day.ui.components.CalDavEmptyMessage
import com.boox.day.ui.components.CalDavSignInState
import com.boox.day.ui.components.CalDavTabLabel
import com.boox.day.ui.components.CalDavUses
import com.boox.day.ui.components.TaskSyncSwitchContent
import com.boox.day.ui.components.loadCalDavUses
import com.boox.day.tasksync.TaskSync
import com.boox.day.tasksync.TaskSyncStart
import com.boox.day.tasksync.TaskSyncTarget
import kotlinx.coroutines.launch
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles

/**
 * Tab options for the sync settings dialog.
 */
private enum class SyncSettingsTab(val label: String) {
    GOOGLE("Google"),
    OUTLOOK("Outlook"),
    // iCloud, Fastmail, Nextcloud and other CalDAV servers (plan stage 3, owner decision 58)
    CALDAV(CALDAV_TAB_LABEL)
}

/** What the banner says when a sync finishes ([syncFinishedBanner]). */
internal data class SyncFinishedBanner(val failed: Boolean, val title: String, val subtext: String)

/**
 * The banner after Sync All Now. Any account that didn't sync makes it "Sync didn't finish" with that
 * account's own message (owner's choice, 31 Oct 2026). Until then it always said a fun "all caught up"
 * line, so a Google sign-in Google had refused looked like a successful sync ("Events up to date").
 */
internal fun syncFinishedBanner(results: Collection<SyncResult>, funMessage: String): SyncFinishedBanner {
    if (results.isEmpty()) return SyncFinishedBanner(
        failed = true, title = uiText(R.string.dialog_sync_didn_t_finish), subtext = uiText(R.string.dialog_no_sync_result_was_received_please_try_again)
    )
    val problem = results.firstOrNull { it !is SyncResult.Success }
    if (problem != null) return SyncFinishedBanner(failed = true, title = uiText(R.string.dialog_sync_didn_t_finish), subtext = problem.getDisplayMessage())
    val successResults = results.filterIsInstance<SyncResult.Success>()
    successResults.firstOrNull { it.hasConflicts }?.let {
        return SyncFinishedBanner(failed = true, title = uiText(R.string.dialog_check_your_calendar), subtext = it.getDisplayMessage())
    }
    val totalNew = successResults.sumOf { it.newEvents }
    val totalUpdated = successResults.sumOf { it.updatedEvents }
    val subtext = when {
        totalNew > 0 && totalUpdated > 0 -> uiText(R.string.label_new_updated, totalNew, totalUpdated)
        totalNew > 0 -> uiText(R.string.label_new_events, totalNew)
        totalUpdated > 0 -> uiText(R.string.label_events_updated, totalUpdated)
        else -> uiText(R.string.dialog_events_up_to_date)
    }
    return SyncFinishedBanner(failed = false, title = funMessage, subtext = subtext)
}

/**
 * Multi-provider calendar sync settings dialog.
 * Supports Google and Outlook accounts with per-account calendar selection.
 *
 * E-Ink optimized:
 * - Uses Popup instead of Dialog (no scrim)
 * - No ripple effects
 * - High contrast styling
 * - 48dp minimum touch targets
 *
 * @param viewModel The multi-account sync ViewModel
 * @param onDismiss Callback when dialog should close
 * @param onGoogleSignIn Callback to initiate Google sign-in with account type
 * @param onOutlookSignIn Callback to initiate Outlook sign-in with account type
 * @param autoSyncEnabled Whether background auto-sync is enabled
 * @param syncFrequency Current sync frequency setting
 * @param onAutoSyncChanged Callback when auto-sync toggle changes
 * @param onSyncFrequencyChanged Callback when frequency selection changes
 * @param onFirstAccountAdded Callback when the first account is added (0 → 1+) - used to switch to hybrid mode
 * @param onClearDataAndStandalone Callback when user chooses to clear synced data and return to standalone
 * @param onKeepDataAndHybrid Callback when user chooses to keep synced data and stay in hybrid mode
 * @param syncedEventCount Number of synced events (for display in clear data popup)
 * @param modifier Modifier for the dialog
 */
@Composable
fun CalendarSyncSettingsDialog(
    viewModel: MultiAccountSyncViewModel,
    onDismiss: () -> Unit,
    onGoogleSignIn: (AccountType) -> Unit,
    onOutlookSignIn: (AccountType) -> Unit,
    onFirstAccountAdded: () -> Unit = {},
    onClearDataAndStandalone: () -> Unit = {},
    onKeepDataAndHybrid: () -> Unit = {},
    syncedEventCount: Int = 0,
    // Legacy callback - kept for backward compatibility
    onAllAccountsRemoved: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsState()

    // Smart tab default: the first tab with accounts (Google, then Outlook, then iCloud & more).
    // Only computed once on dialog open — doesn't reset when user manually switches tabs.
    var selectedTab by remember {
        val state = viewModel.uiState.value
        val default = when {
            state.googleAccounts.isNotEmpty() -> SyncSettingsTab.GOOGLE
            state.outlookAccounts.isNotEmpty() -> SyncSettingsTab.OUTLOOK
            state.calDavAccounts.isNotEmpty() -> SyncSettingsTab.CALDAV
            else -> SyncSettingsTab.GOOGLE
        }
        mutableStateOf(default)
    }

    // The CalDAV sign-in form, when open (a new account, or signing in again)
    var calDavForm by remember { mutableStateOf<CalDavSignInState?>(null) }

    // Track previous account count to detect when all accounts are removed
    var previousAccountCount by remember { mutableStateOf<Int?>(null) }

    // State for showing the "Clear synced data?" popup
    var showClearDataPopup by remember { mutableStateOf(false) }

    // ═══════════════════════════════════════════════════════════════════════════
    // SUCCESS BANNER STATE (Option A + B)
    // Track sync completion for showing success banner and transforming button
    // ═══════════════════════════════════════════════════════════════════════════
    var showSuccessBanner by remember { mutableStateOf(false) }
    var wasSyncing by remember { mutableStateOf(false) }
    var successBannerSubtext by remember { mutableStateOf("") }
    var successMessage by remember { mutableStateOf(AiFeedbackMessages.getRandomSyncCompleteMessage()) }
    var syncFailed by remember { mutableStateOf(false) }

    // Detect sync completion (was syncing → not syncing)
    LaunchedEffect(uiState.isSyncing) {
        if (uiState.isSyncing) showSuccessBanner = false
        if (wasSyncing && !uiState.isSyncing) {
            val banner = syncFinishedBanner(uiState.completedSync, AiFeedbackMessages.getRandomSyncCompleteMessage())
            successMessage = banner.title
            successBannerSubtext = banner.subtext
            syncFailed = banner.failed
            showSuccessBanner = true
            Log.i("CalendarSyncSettings", "Sync completed - showing banner (failed=${banner.failed})")

            // Auto-hide banner after 20 seconds
            delay(20000)
            showSuccessBanner = false
        }
        wasSyncing = uiState.isSyncing
    }

    // Load accounts when dialog opens
    LaunchedEffect(Unit) {
        viewModel.loadAccounts()
    }

    // Detect when account count changes to trigger mode switches
    LaunchedEffect(uiState.accountCount) {
        val current = uiState.accountCount
        val previous = previousAccountCount

        // Only trigger callbacks after initial load (previous != null)
        if (previous != null) {
            // First account added (0 → 1+): switch to HYBRID mode
            if (previous == 0 && current > 0) {
                Log.i("CalendarSyncSettings", "First account added (was $previous, now $current) - triggering hybrid mode switch")
                onFirstAccountAdded()
            }
            // All accounts removed (>0 → 0): show clear data popup
            else if (previous > 0 && current == 0) {
                Log.i("CalendarSyncSettings", "All accounts disconnected (was $previous, now $current) - showing clear data popup")
                showClearDataPopup = true
            }
        }

        previousAccountCount = current
    }

    // Show "Clear synced data?" popup when last account is disconnected
    if (showClearDataPopup) {
        ClearSyncedDataPopup(
            syncedEventCount = syncedEventCount,
            onChoice = { choice ->
                showClearDataPopup = false
                when (choice) {
                    ClearSyncedDataChoice.CLEAR_AND_STANDALONE -> {
                        Log.i("CalendarSyncSettings", "User chose: Clear data and return to Standalone")
                        onClearDataAndStandalone()
                        onDismiss() // Close main dialog - user switched to standalone
                    }
                    ClearSyncedDataChoice.KEEP_AND_HYBRID -> {
                        Log.i("CalendarSyncSettings", "User chose: Keep data and stay in Hybrid")
                        onKeepDataAndHybrid()
                        onDismiss() // Close main dialog - decision complete
                    }
                    ClearSyncedDataChoice.CANCEL -> {
                        Log.i("CalendarSyncSettings", "User cancelled clear data decision")
                        // Do nothing - user cancelled, keep dialog open
                    }
                }
            }
        )
    }

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        calDavForm?.let { form ->
            androidx.compose.runtime.key(form) {
                CalDavSignInPopup(
                    initial = form,
                    signIn = { f, address, trust, choice -> viewModel.signInCalDav(f.type, address, f.name, f.password, trust, choice) },
                    onDismiss = { calDavForm = null }
                )
            }
        }
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = modifier
                    .fillMaxWidth(EInkTheme.PanelDialog.widthFraction)  // Oct 2026: was 0.78f
                    .fillMaxHeight(EInkTheme.PanelDialog.heightFraction)  // was 0.72f
                    .background(
                        EInkTheme.PopupOverlay.background,
                        RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .border(
                        EInkTheme.PopupOverlay.borderWidth,
                        EInkTheme.PopupOverlay.borderColor,
                        RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .padding(EInkTheme.PopupOverlay.padding)
            ) {
                // Header: title only. The bottom Close is the one way out (Dialog Rulebook Rule 4;
                // the header X went, 8 Dec 2026, owner's Palma 3 audit)
                DialogHeader()

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

                // Tab selector
                TabSelector(
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it }
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

                // ═══════════════════════════════════════════════════════════════
                // SUCCESS BANNER - shows after sync completes with fun message + Done button
                // Takes room only while shown: its always-reserved 56 dp left an empty band between
                // the tabs and the account card (8 Dec 2026, owner's Palma 3 audit)
                // ═══════════════════════════════════════════════════════════════
                if (showSuccessBanner) Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    contentAlignment = Alignment.Center
                ) {
                    run {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = EInkTheme.Global.paddingSmall, vertical = 8.dp)
                                .background(
                                    EInkTheme.Colors.offWhite,
                                    RoundedCornerShape(EInkTheme.Global.cornerRadius)
                                )
                                .border(
                                    EInkTheme.Global.borderWidth,
                                    EInkTheme.Colors.primary,
                                    RoundedCornerShape(EInkTheme.Global.cornerRadius)
                                )
                                .padding(horizontal = EInkTheme.Global.paddingSmall, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (syncFailed) Icons.Default.Warning else Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = EInkTheme.Colors.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column {
                                    Text(
                                        text = successMessage,
                                        fontSize = EInkTheme.Typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        color = EInkTheme.Colors.primary,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = successBannerSubtext,
                                        fontSize = EInkTheme.Typography.labelSmall,
                                        color = EInkTheme.Colors.darkGray
                                    )
                                }
                            }
                            // Close button inside banner (44dp touch target per Dialog Rulebook)
                            Box(
                                modifier = Modifier
                                    .height(EInkTheme.Button.height)
                                    .background(
                                        EInkTheme.Colors.primary,
                                        RoundedCornerShape(EInkTheme.Global.cornerRadius)
                                    )
                                    .noRippleClickable {
                                        showSuccessBanner = false
                                        onDismiss()
                                    }
                                    .padding(horizontal = 16.dp),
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

                // Tab content (scrollable with indicator)
                ScrollableWithIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                    ) {
                        when (selectedTab) {
                            SyncSettingsTab.GOOGLE -> GoogleTabContent(
                                accounts = uiState.googleAccounts,
                                isLoading = uiState.isLoading,
                                isConnecting = uiState.isConnectingGoogle,
                                error = uiState.error,
                                syncResults = uiState.syncResults,
                                onSignIn = onGoogleSignIn,
                                onRemoveAccount = { viewModel.removeAccount(it) },
                                onToggleCalendar = { accountId, calendarId ->
                                    viewModel.toggleCalendarEnabled(accountId, calendarId)
                                },
                                onSetDefaultCalendar = { accountId, calendarId ->
                                    viewModel.setDefaultCalendar(accountId, calendarId)
                                },
                                onRefreshCalendars = { viewModel.refreshCalendars(it) },
                                onToggleExpanded = { viewModel.toggleAccountExpanded(it) },
                                // Re-auth: trigger sign-in flow again for the account's type
                                onReauth = { accountId ->
                                    val account = uiState.googleAccounts.find { it.account.id == accountId }
                                    account?.let { onGoogleSignIn(it.account.accountType) }
                                }
                            )
                            SyncSettingsTab.OUTLOOK -> OutlookTabContent(
                                accounts = uiState.outlookAccounts,
                                isLoading = uiState.isLoading,
                                error = uiState.error,
                                syncResults = uiState.syncResults,
                                onSignIn = onOutlookSignIn,
                                onRemoveAccount = { viewModel.removeAccount(it) },
                                onToggleCalendar = { accountId, calendarId ->
                                    viewModel.toggleCalendarEnabled(accountId, calendarId)
                                },
                                onSetDefaultCalendar = { accountId, calendarId ->
                                    viewModel.setDefaultCalendar(accountId, calendarId)
                                },
                                onRefreshCalendars = { viewModel.refreshCalendars(it) },
                                onToggleExpanded = { viewModel.toggleAccountExpanded(it) },
                                // Re-auth: trigger sign-in flow again for the account's type
                                onReauth = { accountId ->
                                    val account = uiState.outlookAccounts.find { it.account.id == accountId }
                                    account?.let { onOutlookSignIn(it.account.accountType) }
                                }
                            )
                            SyncSettingsTab.CALDAV -> CalDavTabContent(
                                accounts = uiState.calDavAccounts,
                                isLoading = uiState.isLoading,
                                error = uiState.error,
                                syncResults = uiState.syncResults,
                                onAdd = { type -> calDavForm = CalDavSignInState(type) },
                                onRemoveAccount = { viewModel.removeAccount(it) },
                                onToggleCalendar = { accountId, calendarId ->
                                    viewModel.toggleCalendarEnabled(accountId, calendarId)
                                },
                                onSetDefaultCalendar = { accountId, calendarId ->
                                    viewModel.setDefaultCalendar(accountId, calendarId)
                                },
                                onRefreshCalendars = { viewModel.refreshCalendars(it) },
                                onToggleExpanded = { viewModel.toggleAccountExpanded(it) },
                                // Re-auth: the password again (the server refused the saved one)
                                onReauth = { accountId ->
                                    uiState.calDavAccounts.find { it.account.id == accountId }
                                        ?.let { calDavForm = CalDavSignInState.again(it.account) }
                                },
                                onUseCalendars = { accountId, on -> viewModel.setCalDavCalendarsOn(accountId, on) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(30.dp))

                // Footer: Close button (left) + Sync All button (right)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                ) {
                    // Close button (leftmost - escape action per Dialog Rulebook)
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(0.4f)
                            .height(EInkTheme.Global.touchTarget),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = EInkTheme.Button.textColor
                        ),
                        border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor),
                        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    ) {
                        Text(
                            text = uiText(R.string.label_close),
                            fontSize = EInkTheme.Typography.button,
                            fontWeight = FontWeight.Medium
                        )
                    }

                    // Sync All button (rightmost - primary action)
                    Box(modifier = Modifier.weight(0.6f)) {
                        SyncAllButton(
                            isSyncing = uiState.isSyncing,
                            syncProgress = uiState.syncProgress,
                            hasAccounts = uiState.accountCount > 0,
                            showDoneState = showSuccessBanner && !syncFailed,
                            onSyncAll = { viewModel.syncAllAccounts() },
                            onDone = {
                                showSuccessBanner = false
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Dialog header with the title. No close X: the footer's Close is the one way out
 * (Dialog Rulebook Rule 4; 8 Dec 2026, owner's Palma 3 audit).
 */
@Composable
private fun DialogHeader() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
        ) {
            // E-ink: No spinner - just show refresh icon always
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(EInkTheme.Global.iconSize)
            )
            Text(
                text = uiText(R.string.dialog_calendar_sync_settings),
                fontSize = EInkTheme.PopupOverlay.titleFontSize,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.PopupOverlay.titleColor
            )
        }
    }
}

/**
 * Tab selector for Google/Outlook.
 * E-Ink optimized: icon-only buttons with inverted colors for selection.
 * Uses provider logos (ic_google_provider, ic_outlook_provider) that invert
 * from black to white when selected.
 */
@Composable
private fun TabSelector(
    selectedTab: SyncSettingsTab,
    onTabSelected: (SyncSettingsTab) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
    ) {
        SyncSettingsTab.entries.forEach { tab ->
            val isSelected = selectedTab == tab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(EInkTheme.Global.touchTarget)
                    .background(
                        if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background,
                        RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .border(
                        EInkTheme.Global.borderWidth,
                        EInkTheme.Colors.primary,
                        RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .noRippleClickable(onClick = { onTabSelected(tab) }),
                contentAlignment = Alignment.Center
            ) {
                // Provider wordmark logo - height constrained, width scales with aspect ratio
                // E-ink: black when unselected, white when selected (inverted). CalDAV: words.
                if (tab == SyncSettingsTab.CALDAV) CalDavTabLabel(selected = isSelected) else Icon(
                    painter = painterResource(
                        if (tab == SyncSettingsTab.GOOGLE) R.drawable.ic_google_provider else R.drawable.ic_outlook_provider
                    ),
                    contentDescription = tab.label,
                    // Palma 3: at 20 dp the Outlook.com wordmark is 138 dp wide and ran into its
                    // ~124 dp tab's border; 16 dp makes it 110 dp (8 Dec 2026, owner's Palma 3 audit)
                    modifier = Modifier.height(if (LayoutProfiles.isPalmaScreen) 16.dp else 20.dp),
                    tint = if (isSelected) EInkTheme.Colors.white else EInkTheme.Colors.primary
                )
            }
        }
    }
}

/**
 * Google tab content: accounts list + add buttons.
 */
@Composable
private fun GoogleTabContent(
    accounts: List<MultiAccountSyncViewModel.AccountWithCalendars>,
    isLoading: Boolean,
    isConnecting: Boolean,
    error: String?,
    syncResults: Map<String, com.boox.day.sync.SyncResult>,
    onSignIn: (AccountType) -> Unit,
    onRemoveAccount: (accountId: String) -> Unit,
    onToggleCalendar: (accountId: String, calendarId: String) -> Unit,
    onSetDefaultCalendar: (accountId: String, calendarId: String) -> Unit,
    onRefreshCalendars: (accountId: String) -> Unit,
    onToggleExpanded: (accountId: String) -> Unit,
    onReauth: (accountId: String) -> Unit
) {
    // Loading state
    if (isLoading && accounts.isEmpty() && !isConnecting) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(EInkTheme.Global.padding),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = uiText(R.string.label_loading_accounts),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray
            )
        }
        return
    }

    // Error state
    error?.let { errorMsg ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.Colors.offWhite)
                .padding(EInkTheme.Global.paddingMedium)
        ) {
            Text(
                text = errorMsg,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.primary
            )
        }
    }

    // Google sign-in in progress: plain text (a spinner ghosts on e-ink)
    if (isConnecting) {
        ConnectingMessage(message = uiText(R.string.dialog_connecting_your_google_account_u2026))
    }

    // Accounts list
    if (accounts.isEmpty()) {
        if (!isConnecting) {
            EmptyStateMessage(
                message = uiText(R.string.dialog_no_google_accounts_connected_nadd_an_account_to)
            )
        }
    } else {
        accounts.forEach { accountWithCalendars ->
            // Get sync result for this account
            val syncResult = syncResults[accountWithCalendars.account.id]
            val lastSyncMessage = syncResult?.getDisplayMessage()

            AccountCalendarList(
                account = accountWithCalendars.account,
                calendars = accountWithCalendars.calendars,
                onDisconnectAccount = { onRemoveAccount(accountWithCalendars.account.id) },
                onToggleCalendar = { calendarId ->
                    onToggleCalendar(accountWithCalendars.account.id, calendarId)
                },
                onSetDefaultCalendar = { calendarId ->
                    onSetDefaultCalendar(accountWithCalendars.account.id, calendarId)
                },
                onRefreshCalendars = { onRefreshCalendars(accountWithCalendars.account.id) },
                isExpanded = accountWithCalendars.isExpanded,
                onToggleExpanded = { onToggleExpanded(accountWithCalendars.account.id) },
                isLoadingCalendars = accountWithCalendars.isLoadingCalendars,
                isSyncing = accountWithCalendars.isSyncing,
                syncProgress = accountWithCalendars.syncProgress,
                syncSucceeded = accountWithCalendars.syncSucceeded,
                needsReauth = accountWithCalendars.needsReauth,
                error = accountWithCalendars.error,
                lastSyncMessage = lastSyncMessage,
                onReauth = { onReauth(accountWithCalendars.account.id) }
            )
        }
    }

    Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

    // Add account buttons - one account per TYPE (Gmail + Workspace can coexist)
    val hasPersonalAccount = accounts.any { it.account.accountType == AccountType.GOOGLE_PERSONAL }
    val hasWorkspaceAccount = accounts.any { it.account.accountType == AccountType.GOOGLE_WORKSPACE }

    AddAccountButtons(
        onAddPersonal = { onSignIn(AccountType.GOOGLE_PERSONAL) },
        onAddWorkspace = { onSignIn(AccountType.GOOGLE_WORKSPACE) },
        personalLabel = if (hasPersonalAccount) uiText(R.string.label_gmail_connected) else uiText(R.string.dialog_add_gmail_account),
        workspaceLabel = if (hasWorkspaceAccount) uiText(R.string.label_workspace_connected) else uiText(R.string.dialog_add_workspace_account),
        personalDescription = when {
            hasPersonalAccount -> uiText(R.string.dialog_account_already_connected)
            else -> uiText(R.string.dialog_regular_free_gmail_account)
        },
        workspaceDescription = when {
            hasWorkspaceAccount -> uiText(R.string.dialog_account_already_connected)
            else -> uiText(R.string.dialog_google_business_account)
        },
        // Off while a sign-in is in progress, so a second tap can't start another one
        personalEnabled = !hasPersonalAccount && !isConnecting,
        workspaceEnabled = !hasWorkspaceAccount && !isConnecting,
        // Visual distinction: connected type vs unavailable type
        personalConnected = hasPersonalAccount,
        workspaceConnected = hasWorkspaceAccount
    )
}

/**
 * Outlook tab content: accounts list + add buttons.
 */
@Composable
private fun OutlookTabContent(
    accounts: List<MultiAccountSyncViewModel.AccountWithCalendars>,
    isLoading: Boolean,
    error: String?,
    syncResults: Map<String, com.boox.day.sync.SyncResult>,
    onSignIn: (AccountType) -> Unit,
    onRemoveAccount: (accountId: String) -> Unit,
    onToggleCalendar: (accountId: String, calendarId: String) -> Unit,
    onSetDefaultCalendar: (accountId: String, calendarId: String) -> Unit,
    onRefreshCalendars: (accountId: String) -> Unit,
    onToggleExpanded: (accountId: String) -> Unit,
    onReauth: (accountId: String) -> Unit
) {
    // Loading state
    if (isLoading && accounts.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(EInkTheme.Global.padding),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = uiText(R.string.label_loading_accounts),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray
            )
        }
        return
    }

    // Error state
    error?.let { errorMsg ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.Colors.offWhite)
                .padding(EInkTheme.Global.paddingMedium)
        ) {
            Text(
                text = errorMsg,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.primary
            )
        }
    }

    // Accounts list
    if (accounts.isEmpty()) {
        EmptyStateMessage(
            message = uiText(R.string.dialog_no_outlook_accounts_connected_nadd_an_account_to)
        )
    } else {
        accounts.forEach { accountWithCalendars ->
            // Get sync result for this account
            val syncResult = syncResults[accountWithCalendars.account.id]
            val lastSyncMessage = syncResult?.getDisplayMessage()

            AccountCalendarList(
                account = accountWithCalendars.account,
                calendars = accountWithCalendars.calendars,
                onDisconnectAccount = { onRemoveAccount(accountWithCalendars.account.id) },
                onToggleCalendar = { calendarId ->
                    onToggleCalendar(accountWithCalendars.account.id, calendarId)
                },
                onSetDefaultCalendar = { calendarId ->
                    onSetDefaultCalendar(accountWithCalendars.account.id, calendarId)
                },
                onRefreshCalendars = { onRefreshCalendars(accountWithCalendars.account.id) },
                isExpanded = accountWithCalendars.isExpanded,
                onToggleExpanded = { onToggleExpanded(accountWithCalendars.account.id) },
                isLoadingCalendars = accountWithCalendars.isLoadingCalendars,
                isSyncing = accountWithCalendars.isSyncing,
                syncProgress = accountWithCalendars.syncProgress,
                syncSucceeded = accountWithCalendars.syncSucceeded,
                needsReauth = accountWithCalendars.needsReauth,
                error = accountWithCalendars.error,
                lastSyncMessage = lastSyncMessage,
                onReauth = { onReauth(accountWithCalendars.account.id) }
            )
        }
    }

    Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

    // Add account buttons - one account per provider rule
    // When an account exists: connected type shows "Connected", other type is grayed out
    // Add account buttons - one account per TYPE (Personal + Work/School can coexist)
    val hasPersonalAccount = accounts.any { it.account.accountType == AccountType.OUTLOOK_PERSONAL }
    val hasWorkspaceAccount = accounts.any { it.account.accountType == AccountType.OUTLOOK_WORK_SCHOOL }

    AddAccountButtons(
        onAddPersonal = { onSignIn(AccountType.OUTLOOK_PERSONAL) },
        onAddWorkspace = { onSignIn(AccountType.OUTLOOK_WORK_SCHOOL) },
        personalLabel = if (hasPersonalAccount) uiText(R.string.dialog_outlook_com_connected) else uiText(R.string.dialog_add_outlook_com_account),
        workspaceLabel = if (hasWorkspaceAccount) uiText(R.string.dialog_work_school_connected) else uiText(R.string.dialog_add_work_school_account),
        personalDescription = when {
            hasPersonalAccount -> uiText(R.string.dialog_account_already_connected)
            else -> uiText(R.string.dialog_personal_microsoft_account)
        },
        workspaceDescription = when {
            hasWorkspaceAccount -> uiText(R.string.dialog_account_already_connected)
            else -> uiText(R.string.dialog_microsoft_365_business)
        },
        personalEnabled = !hasPersonalAccount,
        workspaceEnabled = !hasWorkspaceAccount,
        // Visual distinction: connected type vs unavailable type
        personalConnected = hasPersonalAccount,
        workspaceConnected = hasWorkspaceAccount
    )
}

/**
 * "iCloud & more" tab content (plan step 3.6): CalDAV accounts, then the four add buttons. Any number
 * of accounts; signing in happens in [CalDavSignInPopup].
 */
@Composable
private fun CalDavTabContent(
    accounts: List<MultiAccountSyncViewModel.AccountWithCalendars>,
    isLoading: Boolean,
    error: String?,
    syncResults: Map<String, com.boox.day.sync.SyncResult>,
    onAdd: (AccountType) -> Unit,
    onRemoveAccount: (accountId: String) -> Unit,
    onToggleCalendar: (accountId: String, calendarId: String) -> Unit,
    onSetDefaultCalendar: (accountId: String, calendarId: String) -> Unit,
    onRefreshCalendars: (accountId: String) -> Unit,
    onToggleExpanded: (accountId: String) -> Unit,
    onReauth: (accountId: String) -> Unit,
    onUseCalendars: (accountId: String, on: Boolean) -> kotlinx.coroutines.Job
) {
    // "Use for" (owner decision 78): what each account's server has and what it's used for
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var usesReload by remember { mutableStateOf(0) }
    var uses by remember { mutableStateOf<Map<String, CalDavUses>>(emptyMap()) }
    var switching by remember { mutableStateOf<Pair<TaskSyncTarget, TaskSyncTarget>?>(null) }
    var tasksWorking by remember { mutableStateOf(false) }
    var tasksMessage by remember { mutableStateOf<String?>(null) }
    // Task Sync turned on or off anywhere (the connect step, Preferences) shows on the rows at once
    val taskSyncChanges by TaskSync.statusChanges.collectAsState()
    LaunchedEffect(accounts.map { it.account.id to it.calendars.size }, usesReload, taskSyncChanges) {
        uses = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            loadCalDavUses(context, accounts.map { it.account }, accounts.associate { it.account.id to it.calendars.size })
        }
    }
    fun startTasks(target: TaskSyncTarget) {
        tasksWorking = true
        tasksMessage = null
        scope.launch {
            tasksMessage = TaskSyncStart.turnOn(context, target)
            tasksWorking = false
            usesReload++
        }
    }
    fun useTasks(account: com.boox.day.data.model.ConnectedAccount, on: Boolean) {
        val target = TaskSyncTarget.calDav(account)
        when {
            !on -> {
                TaskSync.turnOff(context)
                tasksMessage = null
                usesReload++
            }
            else -> TaskSyncStart.otherServiceOn(context, target)?.let { other -> switching = target to other } ?: startTasks(target)
        }
    }
    switching?.let { (target, other) ->
        Popup(alignment = Alignment.Center, onDismissRequest = { switching = null }, properties = PopupProperties(focusable = true)) {
            Box(
                modifier = Modifier
                    .width(EInkTheme.PopupOverlay.width)
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                    .padding(EInkTheme.PopupOverlay.padding)
            ) {
                TaskSyncSwitchContent(
                    currentService = other.nameBeside(target),
                    newServer = target.nameBeside(other),
                    onKeep = { switching = null },
                    onSwitch = {
                        switching = null
                        startTasks(target)
                    }
                )
            }
        }
    }

    if (isLoading && accounts.isEmpty()) {
        ConnectingMessage(message = uiText(R.string.label_loading_accounts))
        return
    }
    error?.let { errorMsg ->
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.Colors.offWhite)
                .padding(EInkTheme.Global.paddingMedium)
        ) {
            Text(text = errorMsg, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
        }
    }
    (if (tasksWorking) uiText(R.string.dialog_starting_task_sync) else tasksMessage)?.let { line ->
        Text(text = line, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
    }
    if (accounts.isEmpty()) {
        CalDavEmptyMessage()
    } else {
        accounts.forEach { accountWithCalendars ->
            val accountId = accountWithCalendars.account.id
            AccountCalendarList(
                account = accountWithCalendars.account,
                calendars = accountWithCalendars.calendars,
                onDisconnectAccount = { onRemoveAccount(accountId) },
                onToggleCalendar = { calendarId -> onToggleCalendar(accountId, calendarId) },
                onSetDefaultCalendar = { calendarId -> onSetDefaultCalendar(accountId, calendarId) },
                onRefreshCalendars = { onRefreshCalendars(accountId) },
                isExpanded = accountWithCalendars.isExpanded,
                onToggleExpanded = { onToggleExpanded(accountId) },
                isLoadingCalendars = accountWithCalendars.isLoadingCalendars,
                isSyncing = accountWithCalendars.isSyncing,
                syncProgress = accountWithCalendars.syncProgress,
                syncSucceeded = accountWithCalendars.syncSucceeded,
                needsReauth = accountWithCalendars.needsReauth,
                error = accountWithCalendars.error,
                lastSyncMessage = syncResults[accountId]?.getDisplayMessage(),
                onReauth = { onReauth(accountId) },
                uses = uses[accountId],
                onUseCalendars = { on ->
                    // Shown at once; read again once saved
                    uses[accountId]?.let { uses = uses + (accountId to it.copy(calendarsOn = on)) }
                    scope.launch {
                        onUseCalendars(accountId, on).join()
                        usesReload++
                    }
                },
                onUseTasks = { on -> useTasks(accountWithCalendars.account, on) }
            )
        }
    }
    Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))
    CalDavAddButtons(onAdd = onAdd)
}

/**
 * Empty state message for when no accounts are connected.
 */
@Composable
private fun ConnectingMessage(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(EInkTheme.Global.padding),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun EmptyStateMessage(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(EInkTheme.Global.padding),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message,
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.gray,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * Add account buttons (personal + workspace) with descriptions.
 * Shows three visual states:
 * - Connected: checkmark icon, primary border, disabled (account already linked)
 * - Unavailable: add icon, gray border, disabled (one account per provider rule)
 * - Available: add icon, primary border, enabled (can add this account type)
 */
@Composable
private fun AddAccountButtons(
    onAddPersonal: () -> Unit,
    onAddWorkspace: () -> Unit,
    personalLabel: String,
    workspaceLabel: String,
    personalDescription: String = "",
    workspaceDescription: String = "",
    personalEnabled: Boolean = true,
    workspaceEnabled: Boolean = true,
    personalConnected: Boolean = false,
    workspaceConnected: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
    ) {
        // Personal account column
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Connected state uses primary color for visual distinction
            val personalBorderColor = when {
                personalConnected -> EInkTheme.Colors.primary  // Connected - emphasis
                personalEnabled -> EInkTheme.Colors.primary    // Available
                else -> EInkTheme.Colors.gray                  // Unavailable - grayed out
            }
            val personalContentColor = when {
                personalConnected -> EInkTheme.Colors.primary  // Connected - emphasis
                personalEnabled -> EInkTheme.Colors.primary    // Available
                else -> EInkTheme.Colors.gray                  // Unavailable - grayed out
            }

            OutlinedButton(
                onClick = onAddPersonal,
                enabled = personalEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Global.touchTarget),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = EInkTheme.Colors.primary,
                    disabledContentColor = personalContentColor
                ),
                border = BorderStroke(EInkTheme.Global.borderWidth, personalBorderColor),
                shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
            ) {
                Icon(
                    imageVector = if (personalConnected) Icons.Default.CheckCircle else Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(EInkTheme.Global.spacingSmall))
                Text(
                    text = personalLabel,
                    fontSize = EInkTheme.Typography.bodySmall,
                    maxLines = 1
                )
            }
            if (personalDescription.isNotEmpty()) {
                Text(
                    text = personalDescription,
                    fontSize = 11.sp,
                    color = if (personalConnected) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        // Workspace account column
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Connected state uses primary color for visual distinction
            val workspaceBorderColor = when {
                workspaceConnected -> EInkTheme.Colors.primary  // Connected - emphasis
                workspaceEnabled -> EInkTheme.Colors.primary    // Available
                else -> EInkTheme.Colors.gray                   // Unavailable - grayed out
            }
            val workspaceContentColor = when {
                workspaceConnected -> EInkTheme.Colors.primary  // Connected - emphasis
                workspaceEnabled -> EInkTheme.Colors.primary    // Available
                else -> EInkTheme.Colors.gray                   // Unavailable - grayed out
            }

            OutlinedButton(
                onClick = onAddWorkspace,
                enabled = workspaceEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Global.touchTarget),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = EInkTheme.Colors.primary,
                    disabledContentColor = workspaceContentColor
                ),
                border = BorderStroke(EInkTheme.Global.borderWidth, workspaceBorderColor),
                shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
            ) {
                Icon(
                    imageVector = if (workspaceConnected) Icons.Default.CheckCircle else Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(EInkTheme.Global.spacingSmall))
                Text(
                    text = workspaceLabel,
                    fontSize = EInkTheme.Typography.bodySmall,
                    maxLines = 1
                )
            }
            if (workspaceDescription.isNotEmpty()) {
                Text(
                    text = workspaceDescription,
                    fontSize = 11.sp,
                    color = if (workspaceConnected) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

/**
 * Sync All button.
 * Shows phase-aware text during sync (Fetching/Indexing), transforms to "Done - Close" after.
 */
@Composable
private fun SyncAllButton(
    isSyncing: Boolean,
    syncProgress: MultiAccountSyncViewModel.SyncProgress? = null,
    hasAccounts: Boolean,
    showDoneState: Boolean = false,
    onSyncAll: () -> Unit,
    onDone: () -> Unit = {}
) {
    Button(
        onClick = {
            if (showDoneState) {
                onDone()
            } else {
                onSyncAll()
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(EInkTheme.Global.touchTarget),
        enabled = showDoneState || (!isSyncing && hasAccounts),
        colors = ButtonDefaults.buttonColors(
            backgroundColor = EInkTheme.Colors.primary,
            contentColor = EInkTheme.Colors.white,
            // E-ink: Keep same colors when disabled (syncing) - lightGray looks bad on Kaleido 3
            disabledBackgroundColor = EInkTheme.Colors.primary,
            disabledContentColor = EInkTheme.Colors.white
        ),
        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius),
        elevation = ButtonDefaults.elevation(0.dp)
    ) {
        when {
            isSyncing -> {
                // Phase-aware text during sync (no spinner - causes ghosting on Kaleido 3)
                Text(
                    text = when (syncProgress?.phase) {
                        MultiAccountSyncViewModel.SyncPhase.INDEXING ->
                            uiText(R.string.label_indexing_of, syncProgress.current, syncProgress.total)
                        MultiAccountSyncViewModel.SyncPhase.FETCHING ->
                            uiText(R.string.label_fetching_events)
                        null -> uiText(R.string.label_syncing)
                    },
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }
            showDoneState -> {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(EInkTheme.Global.spacingSmall))
                Text(
                    text = uiText(R.string.label_done_close),
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }
            else -> {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(EInkTheme.Global.spacingSmall))
                Text(
                    text = uiText(R.string.dialog_sync_all_now),
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
