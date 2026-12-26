package com.boox.day.ui.calendar

import com.boox.day.i18n.uiText
import com.boox.day.ui.LocalNestedPopupOffset
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.BuildConfig
import com.boox.day.ui.dialogs.MultiDeviceSyncUiGate
import com.boox.day.ui.dialogs.SupportPopup
import com.boox.day.R
import com.boox.day.ui.attention.SettingsAttention
import com.boox.day.ui.attention.SettingsJump
import com.boox.day.ui.attention.SettingsPlace
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * Dropdown menu for the settings button in the calendar header.
 * Dec 2025 redesign: Sectioned structure with icons.
 *
 * Sections:
 * - General: Preferences
 * - Calendar: Calendar & Sync, Calendar Accounts
 * - AI & Voice: AI Settings, Voice-to-Text
 * - Data: Data & Backup, Boox Notes
 * - Info: Task streak (narrow screens), Help, About
 *
 * @param attention What needs the user's action (ui/attention): a dot on its entry
 * @param isStandaloneMode When true, "Calendar Accounts" is grayed out and shows tooltip on tap
 */
@Composable
fun SettingsMenu(
    onPreferences: () -> Unit,
    onCalendarSettings: () -> Unit,
    onCalendarAccounts: () -> Unit,
    onAiSettings: () -> Unit,
    onVoiceSettings: () -> Unit,
    onDataBackup: () -> Unit,
    onBooxNotesSettings: () -> Unit,
    onHelp: () -> Unit,
    onAbout: () -> Unit,
    onClose: () -> Unit,
    attention: SettingsAttention = SettingsAttention(),
    isStandaloneMode: Boolean = false,
    // Narrow screens (Go 6, Oct 2026): the header's streak button doesn't fit, so the streak is
    // listed here (null hides it)
    taskStreak: Int? = null,
    onTaskStreak: () -> Unit = {},
    // Palma 3 calm top bar: Search and Sync live here so the 70 mm header stays spacious
    onSearchClick: (() -> Unit)? = null,
    onSyncClick: (() -> Unit)? = null,
    syncStatusLabel: String? = null
) {
    // State for showing tooltip when tapping disabled Calendar Accounts
    var showStandaloneTooltip by remember { mutableStateOf(false) }

    val popupOffset = with(LocalDensity.current) {
        IntOffset((-8).dp.roundToPx(), (EInkTheme.Global.touchTarget + 4.dp).roundToPx())
    }

    Popup(
        alignment = Alignment.TopEnd,
        onDismissRequest = onClose,
        properties = PopupProperties(focusable = true),
        offset = popupOffset + LocalNestedPopupOffset.current
    ) {
        SettingsMenuContent(
            onPreferences = onPreferences,
            onCalendarSettings = onCalendarSettings,
            onCalendarAccounts = onCalendarAccounts,
            onAiSettings = onAiSettings,
            onVoiceSettings = onVoiceSettings,
            onDataBackup = onDataBackup,
            onBooxNotesSettings = onBooxNotesSettings,
            onHelp = onHelp,
            onAbout = onAbout,
            onClose = onClose,
            attention = attention,
            isStandaloneMode = isStandaloneMode,
            taskStreak = taskStreak,
            onTaskStreak = onTaskStreak,
            onSearchClick = onSearchClick,
            onSyncClick = onSyncClick,
            syncStatusLabel = syncStatusLabel,
            showStandaloneTooltip = showStandaloneTooltip,
            onShowStandaloneTooltipChange = { showStandaloneTooltip = it }
        )
    }
}

@Composable
internal fun SettingsMenuContent(
    onPreferences: () -> Unit,
    onCalendarSettings: () -> Unit,
    onCalendarAccounts: () -> Unit,
    onAiSettings: () -> Unit,
    onVoiceSettings: () -> Unit,
    onDataBackup: () -> Unit,
    onBooxNotesSettings: () -> Unit,
    onHelp: () -> Unit,
    onAbout: () -> Unit,
    onClose: () -> Unit,
    attention: SettingsAttention = SettingsAttention(),
    isStandaloneMode: Boolean = false,
    taskStreak: Int? = null,
    onTaskStreak: () -> Unit = {},
    onSearchClick: (() -> Unit)? = null,
    onSyncClick: (() -> Unit)? = null,
    syncStatusLabel: String? = null,
    showStandaloneTooltip: Boolean = false,
    onShowStandaloneTooltipChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier
            .width(EInkTheme.PopupMenu.settingsWidth)
            .background(EInkTheme.PopupMenu.background)
            .border(EInkTheme.PopupMenu.borderWidth, EInkTheme.PopupMenu.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .padding(EInkTheme.PopupMenu.padding)
    ) {
        if (onSearchClick != null || onSyncClick != null) {
            SectionHeader(uiText(R.string.label_quick_actions))
            if (onSearchClick != null) {
                SettingsMenuItemWithIcon(uiText(R.string.label_search), Icons.Default.Search) {
                    onClose()
                    onSearchClick()
                }
            }
            if (onSyncClick != null) {
                SettingsMenuItemWithIcon(
                    label = syncStatusLabel ?: uiText(R.string.label_sync_now),
                    icon = Icons.Default.Sync
                ) {
                    onClose()
                    onSyncClick()
                }
            }
            MenuDivider()
        }

        // GENERAL SECTION
        SectionHeader(uiText(R.string.label_general))
        SettingsMenuItemWithIcon(
            label = uiText(R.string.label_preferences),
            icon = Icons.Default.Settings,
            reason = attention.reasonFor(SettingsPlace.PREFERENCES),
            onClick = {
                if (attention.reasonFor(SettingsPlace.PREFERENCES) != null) SettingsJump.request(SettingsPlace.PREFERENCES)
                onPreferences()
            }
        )

        MenuDivider()

        // SYNC & CALENDAR SECTION (P4-A: surfaces Task Sync directly via SettingsJump)
        SectionHeader(uiText(R.string.label_calendar_sync))
        SettingsMenuItemWithIcon(
            label = uiText(R.string.label_calendar_sync),
            icon = Icons.Default.CalendarToday,
            onClick = { onCalendarSettings() }
        )
        SettingsMenuItemWithIcon(
            label = uiText(R.string.label_calendar_accounts),
            icon = Icons.Default.AccountCircle,
            enabled = !isStandaloneMode,
            reason = attention.reasonFor(SettingsPlace.CALENDAR_ACCOUNTS),
            onClick = {
                if (isStandaloneMode) {
                    onShowStandaloneTooltipChange(true)
                } else {
                    onCalendarAccounts()
                }
            }
        )
        SettingsMenuItemWithIcon(
            label = uiText(R.string.label_task_sync),
            icon = Icons.Default.TaskAlt,
            reason = attention.reasonFor(SettingsPlace.TASK_SYNC),
            onClick = {
                SettingsJump.request(SettingsPlace.TASK_SYNC)
                onPreferences()
            }
        )

        // Tooltip shown when tapping disabled Calendar Accounts
        if (showStandaloneTooltip) {
            StandaloneTooltip(
                onDismiss = { onShowStandaloneTooltipChange(false) },
                onNavigateToCalendarSync = {
                    onShowStandaloneTooltipChange(false)
                    onCalendarSettings()
                }
            )
        }

        MenuDivider()

        // AI & VOICE SECTION
        SectionHeader(uiText(R.string.label_ai_voice))
        SettingsMenuItemWithIcon(
            label = uiText(R.string.label_ai_settings),
            icon = Icons.Default.Psychology,
            reason = attention.reasonFor(SettingsPlace.AI_SETTINGS),
            onClick = {
                if (attention.reasonFor(SettingsPlace.AI_SETTINGS) != null) SettingsJump.request(SettingsPlace.AI_SETTINGS)
                onAiSettings()
            }
        )
        SettingsMenuItemWithIcon(uiText(R.string.planner_voice_to_text), Icons.Default.Mic) { onVoiceSettings() }

        MenuDivider()

        // DATA SECTION (P4-A: merged BOOX Notes & Search row; Multi-Device Sync gated by BuildConfig)
        SectionHeader(uiText(R.string.label_data))
        if (BuildConfig.MULTI_DEVICE_SYNC_ENABLED) {
            SettingsMenuItemWithIcon(
                label = uiText(R.string.planner_multi_device_sync),
                icon = Icons.Default.Devices,
                reason = attention.reasonFor(SettingsPlace.MULTI_DEVICE_SYNC),
                onClick = {
                    MultiDeviceSyncUiGate.open()
                    onClose()
                }
            )
        }
        SettingsMenuItemWithIcon(uiText(R.string.label_data_backup), Icons.Default.CloudSync) { onDataBackup() }
        SettingsMenuItemWithIcon(
            label = uiText(R.string.planner_boox_notes_search),
            icon = painterResource(R.drawable.boox_b_letter),
            reason = attention.reasonFor(SettingsPlace.BOOX_NOTES),
            onClick = {
                com.boox.day.ui.dialogs.BooxNotesPlaces.settingsPage = com.boox.day.ui.dialogs.BooxNotesPlaces.SettingsPage.SETUP
                onBooxNotesSettings()
            }
        )

        MenuDivider()

        // INFO SECTION
        if (taskStreak != null) {
            SettingsMenuItemWithIcon(
                label = if (taskStreak > 0) uiText(R.string.label_task_streak_2, taskStreak) else uiText(R.string.label_task_streak),
                icon = ImageVector.vectorResource(R.drawable.local_fire_department_40px),
                onClick = onTaskStreak
            )
        }
        SettingsMenuItemWithIcon(uiText(R.string.label_help), Icons.AutoMirrored.Filled.Help) { onHelp() }
        SettingsMenuItemWithIcon(uiText(R.string.label_support_booxday), Icons.Default.LocalCafe) {
            SupportPopup.open()
            onClose()
        }
        SettingsMenuItemWithIcon(uiText(R.string.label_about_2), Icons.Default.Info) { onAbout() }
    }
}

/**
 * Individual menu item with optional enabled state.
 * When disabled, shows grayed text but still responds to taps (for tooltip).
 */
@Composable
private fun SettingsMenuItem(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(EInkTheme.MenuItem.height)
            .noRippleClickable { onClick() }
            .padding(horizontal = EInkTheme.MenuItem.horizontalPadding),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = label,
            color = if (enabled) EInkTheme.MenuItem.textColor else EInkTheme.Colors.gray,
            fontSize = EInkTheme.MenuItem.fontSize
        )
    }
}

@Composable
private fun MenuDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = EInkTheme.MenuItem.horizontalPadding)
            .height(EInkTheme.Divider.thickness)
            .background(EInkTheme.Divider.color)
    )
}

/**
 * Section header for grouping menu items.
 * E-Ink optimized: uppercase, subtle gray, smaller text.
 */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text.uppercase(),
        fontSize = EInkTheme.Typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.gray,
        letterSpacing = 1.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = EInkTheme.MenuItem.horizontalPadding)
            .padding(top = EInkTheme.Global.paddingSmall, bottom = EInkTheme.Global.spacingSmall)
    )
}

/**
 * Menu item with icon for better visual hierarchy.
 * E-Ink optimized: uses noRippleClickable, proper touch targets.
 *
 * @param reason Why this setting needs the user's action: shown with a dot (null = nothing to do)
 */
@Composable
private fun SettingsMenuItemWithIcon(
    label: String,
    icon: ImageVector,
    enabled: Boolean = true,
    reason: String? = null,
    onClick: () -> Unit
) = SettingsMenuItemWithIcon(label, rememberVectorPainter(icon), enabled, reason, onClick)

/** Same item with a drawable icon (e.g. the Boox Notes "B", `R.drawable.boox_b_letter`). */
@Composable
private fun SettingsMenuItemWithIcon(
    label: String,
    icon: Painter,
    enabled: Boolean = true,
    reason: String? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = EInkTheme.MenuItem.height)
            .noRippleClickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            tint = if (enabled) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            color = if (enabled) EInkTheme.MenuItem.textColor else EInkTheme.Colors.gray,
            fontSize = EInkTheme.MenuItem.fontSize,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        // Trailing dot keeps all icons vertically aligned and shows what needs attention
        if (reason != null) {
            BadgeDot()
        }
    }
}

/**
 * Small badge dot indicating a setting needs attention.
 * E-ink optimized: solid black circle, no animation.
 */
@Composable
private fun BadgeDot(
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(8.dp)
            .background(EInkTheme.Colors.primary, CircleShape)
    )
}

/**
 * Tooltip popup explaining why Calendar Accounts is disabled in Private Mode.
 * E-Ink optimized: high contrast, no animations.
 */
@Composable
private fun StandaloneTooltip(
    onDismiss: () -> Unit,
    onNavigateToCalendarSync: () -> Unit
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        // Outer wrapper with start padding to keep dialog away from left screen edge
        Box(modifier = Modifier.padding(start = 60.dp)) {
            Box(
                modifier = Modifier
                    .width(300.dp)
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
            Column(
                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = EInkTheme.Colors.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = uiText(R.string.label_private_mode),
                        fontSize = EInkTheme.Typography.bodyLarge,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                }

                Text(
                    text = uiText(R.string.planner_calendar_accounts_can_only_be_connected_in_cloud),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )

                Text(
                    text = uiText(R.string.planner_private_mode_keeps_all_calendars_on_your_device),
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.gray,
                    lineHeight = 18.sp
                )

                // Button row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                ) {
                    // OK button (secondary - outlined)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Global.touchTarget)
                            .border(
                                EInkTheme.Global.borderWidth,
                                EInkTheme.Colors.primary,
                                RoundedCornerShape(EInkTheme.Global.cornerRadius)
                            )
                            .noRippleClickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.label_close),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.primary
                        )
                    }

                    // Take me there button (primary - filled)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Global.touchTarget)
                            .background(
                                EInkTheme.Colors.primary,
                                RoundedCornerShape(EInkTheme.Global.cornerRadius)
                            )
                            .noRippleClickable(onClick = onNavigateToCalendarSync),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.planner_take_me_there),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.white
                        )
                    }
                }
            }
        }
        }
    }
}
