package com.boox.day.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Checkbox
import androidx.compose.material.CheckboxDefaults
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.data.model.CalendarSelection
import com.boox.day.data.model.ConnectedAccount
import com.boox.day.data.model.ProviderId
import com.boox.day.data.model.typeLabel
import com.boox.day.ui.messages.AiFeedbackMessages
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * Displays a connected account with its calendars for the sync settings dialog.
 * Provides controls for:
 * - Disconnecting the account
 * - Selecting which calendars to sync
 * - Setting the default calendar for new events
 * - Refreshing the calendar list from the provider
 *
 * E-Ink optimized:
 * - No ripple effects
 * - 48dp minimum touch targets
 * - High contrast black/white styling
 * - Vector icons only
 *
 * @param account The connected account to display
 * @param calendars List of calendars for this account
 * @param onDisconnectAccount Callback when user taps disconnect
 * @param onToggleCalendar Callback when user toggles a calendar's sync status
 * @param onSetDefaultCalendar Callback when user sets a calendar as default
 * @param onRefreshCalendars Callback when user taps refresh
 * @param isExpanded Whether the calendar list is expanded
 * @param onToggleExpanded Callback when user taps to expand/collapse
 * @param isLoadingCalendars Whether calendars are currently being loaded
 * @param isSyncing Whether events are currently being synced for this account
 * @param needsReauth Whether the account needs re-authentication (token expired)
 * @param error Error message for this account, if any
 * @param lastSyncMessage Last sync result message for display
 * @param onReauth Callback when user taps to re-authenticate
 * @param modifier Modifier for the root element
 */
@Composable
fun AccountCalendarList(
    account: ConnectedAccount,
    calendars: List<CalendarSelection>,
    onDisconnectAccount: () -> Unit,
    onToggleCalendar: (calendarId: String) -> Unit,
    onSetDefaultCalendar: (calendarId: String) -> Unit,
    onRefreshCalendars: () -> Unit,
    isExpanded: Boolean = true,
    onToggleExpanded: () -> Unit = {},
    isLoadingCalendars: Boolean = false,
    isSyncing: Boolean = false,
    /** Current sync progress for this account (phase + counts) */
    syncProgress: com.boox.day.sync.MultiAccountSyncViewModel.SyncProgress? = null,
    needsReauth: Boolean = false,
    error: String? = null,
    lastSyncMessage: String? = null,
    onReauth: (() -> Unit)? = null,
    /** A CalDAV account: what its server has and what it's used for (owner decision 78); null for Google and Outlook. */
    uses: CalDavUses? = null,
    onUseCalendars: (Boolean) -> Unit = {},
    onUseTasks: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    // Legacy parameter name for backward compatibility - maps to onDisconnectAccount
    onRemoveAccount: (() -> Unit)? = null,
    syncSucceeded: Boolean = false
) {
    // Use legacy parameter if provided, otherwise use new parameter
    val handleDisconnect = onRemoveAccount ?: onDisconnectAccount
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(
                width = EInkTheme.Global.borderWidth,
                color = EInkTheme.Colors.lightGray,
                shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
            )
            .background(
                color = EInkTheme.Colors.background,
                shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
            )
    ) {
        // Account Header with calendar count for collapsed state
        AccountHeader(
            account = account,
            isExpanded = isExpanded,
            onToggleExpanded = onToggleExpanded,
            onDisconnectAccount = handleDisconnect,
            calendarCount = calendars.size,
            isSyncing = isSyncing,
            syncSucceeded = syncSucceeded,
            syncProgress = syncProgress,
            needsReauth = needsReauth,
            error = error,
            lastSyncMessage = lastSyncMessage,
            onReauth = onReauth
        )

        // Expanded content
        if (isExpanded) {
            // Divider
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Divider.thickness)
                    .background(EInkTheme.Colors.lightGray)
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(EInkTheme.Global.paddingMedium),
                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
            ) {
                if (uses != null) CalDavUsesSection(uses, onUseCalendars, onUseTasks)
                // A CalDAV account's calendars only while it's used for them (a tasks-only server has none)
                val showCalendars = uses == null || (uses.hasCalendars && uses.calendarsOn)
                // Default calendar selector
                if (!showCalendars) {
                    // nothing more: the switches say it all
                } else if (calendars.isNotEmpty()) {
                    DefaultCalendarSelector(
                        calendars = calendars,
                        onSetDefault = onSetDefaultCalendar,
                        onRefresh = onRefreshCalendars,
                        isLoading = isLoadingCalendars
                    )

                    Spacer(modifier = Modifier.height(4.dp))  // Tightened from spacingSmall

                    // Calendars to sync label
                    Text(
                        text = uiText(R.string.planner_calendars_to_sync),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.darkGray
                    )

                    // Calendar list
                    CalendarCheckboxList(
                        calendars = calendars,
                        onToggleCalendar = onToggleCalendar
                    )
                } else {
                    // Empty state
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isLoadingCalendars) uiText(R.string.label_loading_calendars) else uiText(R.string.planner_no_calendars_found),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.gray
                        )
                        if (!isLoadingCalendars) {
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = EInkTheme.Global.touchTarget, minHeight = EInkTheme.Global.touchTarget)
                                    .noRippleClickable(onClick = onRefreshCalendars),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = uiText(R.string.label_refresh_calendars),
                                    tint = EInkTheme.Colors.primary,
                                    modifier = Modifier.size(EInkTheme.Global.iconSize)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Account header with email, type badge, expand/collapse button, and disconnect button.
 * Uses explicit "Show/Hide" button instead of ambiguous chevron for better discoverability.
 * Shows sync status when events are being fetched.
 * Shows warning icon and re-auth button when authentication expires.
 * Shows error message when sync fails.
 */
@Composable
private fun AccountHeader(
    account: ConnectedAccount,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    onDisconnectAccount: () -> Unit,
    calendarCount: Int = 0,
    isSyncing: Boolean = false,
    syncSucceeded: Boolean,
    syncProgress: com.boox.day.sync.MultiAccountSyncViewModel.SyncProgress? = null,
    needsReauth: Boolean = false,
    error: String? = null,
    lastSyncMessage: String? = null,
    onReauth: (() -> Unit)? = null
) {
    var showDisconnectConfirmation by remember { mutableStateOf(false) }

    var syncingFunMessage by remember(account.id, isSyncing) {
        mutableStateOf(AiFeedbackMessages.getRandomSyncingMessage())
    }
    var completionMessage by remember(account.id) { mutableStateOf<String?>(null) }
    val confirmation = completionMessage.takeIf { syncSucceeded && !needsReauth && error == null }

    LaunchedEffect(account.id, isSyncing) {
        if (isSyncing) {
            // Prepare the next line before the loop. Finishing a sync cancels this effect,
            // so the same space can show the result immediately without collapsing first.
            completionMessage = AiFeedbackMessages.getRandomSyncCompleteMessage()
            while (true) {
                delay(4500)
                syncingFunMessage = AiFeedbackMessages.getRandomSyncingMessage()
            }
        } else {
            if (confirmation != null) delay(3000)
            completionMessage = null
        }
    }

    // Wrap in Column to allow full-width syncing message below the header row
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = EInkTheme.Global.paddingMedium, vertical = EInkTheme.Global.paddingSmall)
    ) {
        // Narrow card (Palma 3, ~380 dp): the e-mail, Hide and Disconnect on one line cut the e-mail
        // with no ellipsis ("flavio@ortolanos") and lost the status after "Google Workspace •". Below
        // 420 dp (Palma ~356 dp here) the e-mail and status get the full width and the buttons a row
        // under them. Wider cards (Go 6 ~480 dp here, Go 10.3) keep the one line (8 Dec 2026, owner's
        // Palma 3 audit).
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 420.dp
        val statusLines = if (stacked) 3 else 1
        val identity: @Composable (Modifier) -> Unit = { identityModifier ->
            // Provider icon + email + type badge
            Row(
                modifier = identityModifier,
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Provider icon (Google Calendar, Outlook or the CalDAV mark) with optional warning overlay
                Box(contentAlignment = Alignment.BottomEnd) {
                    if (account.providerId == ProviderId.CALDAV) CalDavMark(24.dp) else Icon(
                        painter = painterResource(
                            if (account.providerId == ProviderId.GOOGLE) R.drawable.ic_google_calendar else R.drawable.ic_outlook
                        ),
                        contentDescription = uiText(R.string.label_account, account.providerId.displayName),
                        modifier = Modifier.size(24.dp),
                        tint = androidx.compose.ui.graphics.Color.Unspecified // Preserve original icon colors
                    )
                    // Warning badge when re-auth needed
                    if (needsReauth) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = uiText(R.string.planner_re_authentication_required),
                            modifier = Modifier.size(14.dp),
                            tint = EInkTheme.Colors.primary
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = account.email,
                        fontSize = EInkTheme.Typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary,
                        maxLines = 1,
                        // A cut e-mail ends in "…", not mid-word (8 Dec 2026, owner's Palma 3 audit)
                        overflow = TextOverflow.Ellipsis
                    )
                    // Account type + status indicators
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = account.typeLabel,
                            fontSize = EInkTheme.Typography.bodySmall,
                            color = EInkTheme.Colors.darkGray
                        )
                        // Show status indicators (not the fun message - that goes below)
                        when {
                            isSyncing -> {
                                Text(
                                    text = uiText(R.string.label_syncing_2),
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = EInkTheme.Colors.darkGray
                                )
                            }
                            needsReauth -> {
                                Text(
                                    text = uiText(R.string.planner_sign_in_expired),
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    color = EInkTheme.Colors.primary
                                )
                            }
                            error != null -> {
                                Text(
                                    text = "• $error",
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    color = EInkTheme.Colors.primary,
                                    // Narrow card: the status in full, over up to 3 lines (Palma 3 audit)
                                    maxLines = statusLines,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            lastSyncMessage != null && isExpanded -> {
                                Text(
                                    text = "• $lastSyncMessage",
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    color = EInkTheme.Colors.gray,
                                    // Narrow card: the status in full, over up to 3 lines (Palma 3 audit)
                                    maxLines = statusLines,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            !isExpanded && calendarCount > 0 -> {
                                Text(
                                    text = uiText(R.string.label_calendar_2, calendarCount, if (calendarCount > 1) "s" else ""),
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    color = EInkTheme.Colors.gray
                                )
                            }
                        }
                    }
                }
            }
        }

        val toggleButton: @Composable () -> Unit = {
            // Re-auth button (when needed) OR Show/Hide button
            if (needsReauth && onReauth != null) {
                // Re-authenticate button - emphasized with filled background
                Box(
                    modifier = Modifier
                        .width(80.dp)
                        .background(
                            EInkTheme.Colors.primary,
                            RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = onReauth)
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = EInkTheme.Colors.white,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = uiText(R.string.label_re_auth),
                            fontSize = EInkTheme.Typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.white
                        )
                    }
                }
            } else {
                // Show/Hide button - explicit and discoverable (fixed width to prevent layout shift)
                Box(
                    modifier = Modifier
                        .width(72.dp)
                        .border(
                            width = EInkTheme.Global.borderWidth,
                            color = EInkTheme.Colors.darkGray,
                            shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = onToggleExpanded)
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = EInkTheme.Colors.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (isExpanded) uiText(R.string.label_hide) else uiText(R.string.label_show),
                            fontSize = EInkTheme.Typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.primary
                        )
                    }
                }
            }
        }

        val disconnectButton: @Composable () -> Unit = {
            // Disconnect button - same style and width as Show/Hide for symmetry
            Box(
                modifier = Modifier
                    .width(88.dp)
                    .border(
                        width = EInkTheme.Global.borderWidth,
                        color = EInkTheme.Colors.darkGray,
                        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .noRippleClickable(onClick = { showDisconnectConfirmation = true })
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = uiText(R.string.label_disconnect),
                    fontSize = EInkTheme.Typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.primary
                )
            }
        }

        if (stacked) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
            ) {
                identity(Modifier.fillMaxWidth())
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    toggleButton()
                    disconnectButton()
                }
            }
        } else {
            // Main header row: icon + info + buttons
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .sizeIn(minHeight = EInkTheme.Global.touchTarget),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                identity(Modifier.weight(1f))
                // Spacer for visual separation
                Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))
                toggleButton()
                Spacer(modifier = Modifier.width(20.dp))
                disconnectButton()
            }
        }
        } // End BoxWithConstraints

        // Message area (48dp fits fun message + phase progress line), shown only while syncing or just
        // completed. It used to be reserved always, which left an empty band under the account row on
        // every tablet (8 Dec 2026, owner's Palma 3 audit): the card now grows only during a sync.
        if (isSyncing || confirmation != null) Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)  // Fixed height for message + phase row
                .padding(top = 6.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            run {
                if (isSyncing) {
                    // Syncing state - fun message + phase progress
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = EInkTheme.Colors.darkGray,
                            modifier = Modifier
                                .size(18.dp)
                                .padding(top = 2.dp)
                        )
                        Column {
                            // Line 1: Rotating fun message
                            Text(
                                text = syncingFunMessage,
                                fontSize = EInkTheme.Typography.bodyMedium,
                                color = EInkTheme.Colors.darkGray,
                                maxLines = 1
                            )
                            // Line 2: Phase progress
                            Text(
                                text = when (syncProgress?.phase) {
                                    com.boox.day.sync.MultiAccountSyncViewModel.SyncPhase.INDEXING ->
                                        uiText(R.string.planner_indexing_of_events, syncProgress.current, syncProgress.total)
                                    com.boox.day.sync.MultiAccountSyncViewModel.SyncPhase.FETCHING ->
                                        uiText(R.string.label_fetching_events)
                                    null -> uiText(R.string.label_fetching_events)
                                },
                                fontSize = EInkTheme.Typography.bodySmall,
                                color = EInkTheme.Colors.gray,
                                maxLines = 1
                            )
                        }
                    }
                } else if (confirmation != null) {
                    // Sync complete state - checkmark icon
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = EInkTheme.Colors.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = confirmation,
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.primary,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    } // End outer Column

    // Disconnect confirmation dialog
    if (showDisconnectConfirmation) {
        DisconnectAccountConfirmation(
            email = account.email,
            // Google Tasks, or an Outlook account's Microsoft To Do (owner decision 90)
            mayRunTaskSync = account.providerId == ProviderId.GOOGLE || account.providerId == ProviderId.OUTLOOK,
            onConfirm = {
                showDisconnectConfirmation = false
                onDisconnectAccount()
            },
            onDismiss = { showDisconnectConfirmation = false }
        )
    }
}

/**
 * Confirmation dialog for disconnecting an account: its events leave BooxDay, the calendars online
 * stay as they are. [mayRunTaskSync]: a Google or Outlook account, which Task Sync may use.
 */
@Composable
private fun DisconnectAccountConfirmation(
    email: String,
    mayRunTaskSync: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    androidx.compose.ui.window.Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.PopupProperties(focusable = true)
    ) {
        Column(
            modifier = Modifier
                .width(320.dp)
                .background(
                    EInkTheme.Colors.background,
                    RoundedCornerShape(EInkTheme.Global.cornerRadius)
                )
                .border(
                    EInkTheme.Global.borderWidth,
                    EInkTheme.Colors.primary,
                    RoundedCornerShape(EInkTheme.Global.cornerRadius)
                )
                .padding(EInkTheme.Global.padding)
        ) {
            // Title
            Text(
                text = uiText(R.string.label_disconnect_account),
                fontSize = EInkTheme.Typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )

            Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

            // Email being disconnected
            Text(
                text = email,
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.darkGray
            )

            Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

            // Explanation
            Text(
                // What really happens (owner, 2 Nov 2026): it said the events stay, but removing an
                // account deletes them (MultiAccountSyncManager.removeAccount)
                text = uiText(R.string.planner_its_events_are_removed_from_booxday_your_calendars) +
                    if (com.boox.day.BuildConfig.TASK_SYNC_ENABLED && mayRunTaskSync) uiText(R.string.planner_if_task_sync_uses_this_account_it_stops) else "",
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray,
                lineHeight = 18.sp
            )


            Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

            // Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
            ) {
                // Cancel button
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(EInkTheme.Global.touchTarget)
                        .border(
                            EInkTheme.Global.borderWidth,
                            EInkTheme.Colors.darkGray,
                            RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_cancel),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                }

                // Disconnect button
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(EInkTheme.Global.touchTarget)
                        .background(
                            EInkTheme.Colors.primary,
                            RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = onConfirm),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_disconnect),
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
 * Dropdown to select the default calendar for new events, with refresh button.
 */
@Composable
private fun DefaultCalendarSelector(
    calendars: List<CalendarSelection>,
    onSetDefault: (calendarId: String) -> Unit,
    onRefresh: () -> Unit,
    isLoading: Boolean
) {
    var showDropdown by remember { mutableStateOf(false) }
    val defaultCalendar = calendars.find { it.isDefaultForAccount }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = uiText(R.string.planner_default_calendar_for_new_events),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.darkGray
        )

        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Dropdown button
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(EInkTheme.Global.touchTarget)
                        .border(
                            width = EInkTheme.Global.borderWidth,
                            color = EInkTheme.Colors.darkGray,
                            shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = { showDropdown = true })
                        .padding(horizontal = EInkTheme.Global.paddingMedium),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = defaultCalendar?.calendarName ?: uiText(R.string.label_select_calendar),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = if (defaultCalendar != null) EInkTheme.Colors.primary else EInkTheme.Colors.gray,
                        maxLines = 1,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = uiText(R.string.label_select),
                        tint = EInkTheme.Colors.darkGray,
                        modifier = Modifier.size(EInkTheme.Global.iconSizeSmall)
                    )
                }

                // Dropdown menu
                DropdownMenu(
                    expanded = showDropdown,
                    onDismissRequest = { showDropdown = false },
                    modifier = Modifier
                        .background(EInkTheme.Colors.background)
                        .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary)
                ) {
                    calendars.forEach { calendar ->
                        DropdownMenuItem(
                            onClick = {
                                onSetDefault(calendar.calendarId)
                                showDropdown = false
                            },
                            modifier = Modifier.height(EInkTheme.Global.touchTarget)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = calendar.calendarName,
                                    fontSize = EInkTheme.Typography.bodyMedium,
                                    color = EInkTheme.Colors.primary
                                )
                                if (calendar.isDefaultForAccount) {
                                    Icon(
                                        imageVector = Icons.Default.Star,
                                        contentDescription = uiText(R.string.label_current_default),
                                        tint = EInkTheme.Colors.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Refresh button
            Box(
                modifier = Modifier
                    .size(EInkTheme.Global.touchTarget)
                    .border(
                        width = EInkTheme.Global.borderWidth,
                        color = EInkTheme.Colors.darkGray,
                        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .noRippleClickable(enabled = !isLoading, onClick = onRefresh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = uiText(R.string.label_refresh_calendars),
                    tint = if (isLoading) EInkTheme.Colors.gray else EInkTheme.Colors.primary,
                    modifier = Modifier.size(EInkTheme.Global.iconSize)
                )
            }
        }
    }
}

/**
 * List of calendars with checkboxes to enable/disable sync.
 * Default calendar is marked with a star.
 */
@Composable
private fun CalendarCheckboxList(
    calendars: List<CalendarSelection>,
    onToggleCalendar: (calendarId: String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        calendars.forEach { calendar ->
            CalendarCheckboxRow(
                calendar = calendar,
                onToggle = { onToggleCalendar(calendar.calendarId) }
            )
        }
    }
}

/**
 * Single calendar row with checkbox and default indicator.
 */
@Composable
private fun CalendarCheckboxRow(
    calendar: CalendarSelection,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 40.dp)  // Reduced from touchTarget (48dp) - checkbox provides its own touch area
            .noRippleClickable(onClick = onToggle)
            .padding(vertical = 2.dp),  // Tightened from spacingSmall (8dp)
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = calendar.isFetchEnabled,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(
                    checkedColor = EInkTheme.Colors.primary,
                    uncheckedColor = EInkTheme.Colors.darkGray,
                    checkmarkColor = EInkTheme.Colors.white
                )
            )

            Text(
                text = calendar.calendarName,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
        }

        // Default calendar indicator (star)
        if (calendar.isDefaultForAccount) {
            Icon(
                imageVector = Icons.Default.Star,
                contentDescription = uiText(R.string.label_default_calendar),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier
                    .size(EInkTheme.Global.iconSizeSmall)
                    .padding(end = EInkTheme.Global.spacingSmall)
            )
        }
    }
}
