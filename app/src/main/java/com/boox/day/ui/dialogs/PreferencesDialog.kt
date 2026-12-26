package com.boox.day.ui.dialogs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import java.util.Date
import java.util.Locale
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy
import android.Manifest
import com.boox.day.notifications.NotificationChannelManager
import com.boox.day.notifications.ReminderScheduling
import com.boox.day.ui.permissions.AskState
import com.boox.day.ui.permissions.rememberPermissionAsk
import com.boox.day.notifications.NotificationPermissionHelper
import com.boox.day.ocr.DigitalInkModelManager
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.IntervalChip
import com.boox.day.ui.components.RadioOption
import com.boox.day.ui.components.ScrollableWithIndicator
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.components.SetupStep
import kotlinx.coroutines.delay

/**
 * Preferences Dialog - Consolidates display/format settings.
 *
 * Contents:
 * - Display Section: Date Format, Time Format
 * - Startup Section: Default Tab
 * - Tips Section: Show Tips toggle + Tip Frequency chips
 *
 * E-Ink optimized: Uses Popup (not Dialog), noRippleClickable, EInkTheme constants.
 */
@Composable
fun PreferencesDialog(
    onDismiss: () -> Unit,
    // Date/Time Format
    dateFormat: AppSettings.DateFormat = AppSettings.DateFormat.MDY,
    onDateFormatChanged: (AppSettings.DateFormat) -> Unit = {},
    timeFormat: AppSettings.TimeFormat = AppSettings.TimeFormat.TwelveHour,
    onTimeFormatChanged: (AppSettings.TimeFormat) -> Unit = {},
    // Default Tab
    startTab: AppSettings.StartTab = AppSettings.StartTab.Memos,
    onStartTabChanged: (AppSettings.StartTab) -> Unit = {},
    // Tips feature
    tipsEnabled: Boolean = true,
    onTipsEnabledChanged: (Boolean) -> Unit = {},
    tipInterval: AppSettings.TipInterval = AppSettings.TipInterval.EVERY_HOUR,
    onTipIntervalChanged: (AppSettings.TipInterval) -> Unit = {},
    // Notification settings - decoupled task and event toggles
    taskNotificationsEnabled: Boolean = false,
    onTaskNotificationsEnabledChanged: (Boolean) -> Unit = {},
    eventNotificationsEnabled: Boolean = false,
    onEventNotificationsEnabledChanged: (Boolean) -> Unit = {},
    defaultTaskReminderHour: Int = 9,
    defaultTaskReminderMinute: Int = 0,
    onDefaultTaskReminderChanged: (hour: Int, minute: Int) -> Unit = { _, _ -> },
    defaultEventReminderMinutes: Int = 15,
    onDefaultEventReminderChanged: (minutes: Int) -> Unit = {},
    onOpenAlarmSettings: () -> Unit = {},
    onOpenBatteryOptimizationSettings: () -> Unit = {}
) {
    val context = LocalContext.current

    // Poll for permission changes when user returns from settings
    var currentNotificationPermission by remember {
        mutableStateOf(NotificationPermissionHelper.hasNotificationPermission(context))
    }
    var currentExactAlarmPermission by remember {
        mutableStateOf(NotificationPermissionHelper.canScheduleExactAlarms(context))
    }
    var currentBatteryOptimizationExempt by remember {
        mutableStateOf(NotificationPermissionHelper.isBatteryOptimizationExempt(context))
    }
    var isTaskChannelEnabled by remember {
        mutableStateOf(
            NotificationChannelManager.isChannelEnabled(
                context,
                NotificationChannelManager.CHANNEL_ID_DUE_TASKS
            )
        )
    }
    var isEventChannelEnabled by remember {
        mutableStateOf(
            NotificationChannelManager.isChannelEnabled(
                context,
                NotificationChannelManager.CHANNEL_ID_EVENT_REMINDERS
            )
        )
    }

    // State for showing battery optimization explanation dialog
    var showBatteryExplanationDialog by remember { mutableStateOf(false) }

    // Detect if running on a Boox/Onyx device
    val isBooxDevice = remember { NotificationPermissionHelper.isBooxDevice() }

    // Oct 2026: asks Android, or opens Settings once Android stopped asking (the button did nothing);
    // on a grant, reminders that couldn't be scheduled are scheduled now
    val notificationAsk = rememberPermissionAsk(Manifest.permission.POST_NOTIFICATIONS) {
        currentNotificationPermission = true
        ReminderScheduling.scheduleAfterGrant(context)
    }

    // Convenience: either notification type is enabled
    val anyNotificationsEnabled = taskNotificationsEnabled || eventNotificationsEnabled
    val disabledChannels = mutableListOf<String>().apply {
        if (taskNotificationsEnabled && !isTaskChannelEnabled) {
            add(uiText(R.string.dialog_task_due_date_reminders))
        }
        if (eventNotificationsEnabled && !isEventChannelEnabled) {
            add(uiText(R.string.label_event_reminders))
        }
    }
    val disabledChannelsText = disabledChannels.joinToString(", ")
    val anyChannelDisabled = disabledChannels.isNotEmpty()

    // Oct 2026 (plan B3) + Nov 2026 (P4-A): jump directly to Task Sync or Reminders card when requested
    val remindersInView = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    val taskSyncInView = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(Unit) {
        when {
            com.boox.day.ui.attention.SettingsJump.consume(com.boox.day.ui.attention.SettingsPlace.TASK_SYNC) -> {
                delay(150)  // laid out first
                taskSyncInView.bringIntoView()
            }
            com.boox.day.ui.attention.SettingsJump.consume(com.boox.day.ui.attention.SettingsPlace.PREFERENCES) -> {
                delay(150)  // laid out first
                remindersInView.bringIntoView()
            }
        }
    }

    // Oct 2026 (plan B2): read again when BooxDay comes back from Android settings or a system
    // prompt, instead of polling every second while something was missing
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                currentNotificationPermission = NotificationPermissionHelper.hasNotificationPermission(context)
                currentExactAlarmPermission = NotificationPermissionHelper.canScheduleExactAlarms(context)
                currentBatteryOptimizationExempt = NotificationPermissionHelper.isBatteryOptimizationExempt(context)
                isTaskChannelEnabled = NotificationChannelManager.isChannelEnabled(
                    context, NotificationChannelManager.CHANNEL_ID_DUE_TASKS
                )
                isEventChannelEnabled = NotificationChannelManager.isChannelEnabled(
                    context, NotificationChannelManager.CHANNEL_ID_EVENT_REMINDERS
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.PopupOverlay.padding)
            ) {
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
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = uiText(R.string.label_preferences),
                            modifier = Modifier.size(24.dp),
                            tint = EInkTheme.Colors.primary
                        )
                        Text(
                            text = uiText(R.string.label_preferences),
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

                // Content
                ScrollableWithIndicator(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
                    ) {
                        // Date Format Setting
                        SettingCard(
                            title = uiText(R.string.label_date_format),
                            description = uiText(R.string.dialog_choose_how_dates_are_displayed)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingLarge)
                            ) {
                                RadioOption(
                                    label = uiText(R.string.dialog_date_mdy),
                                    isSelected = dateFormat == AppSettings.DateFormat.MDY,
                                    onClick = { onDateFormatChanged(AppSettings.DateFormat.MDY) }
                                )
                                RadioOption(
                                    label = uiText(R.string.dialog_date_dmy),
                                    isSelected = dateFormat == AppSettings.DateFormat.DMY,
                                    onClick = { onDateFormatChanged(AppSettings.DateFormat.DMY) }
                                )
                            }
                        }

                        // Time Format Setting
                        SettingCard(
                            title = uiText(R.string.label_time_format),
                            description = uiText(R.string.dialog_choose_how_times_are_displayed)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingLarge)
                            ) {
                                RadioOption(
                                    label = uiText(R.string.label_12_hour),
                                    isSelected = timeFormat == AppSettings.TimeFormat.TwelveHour,
                                    onClick = { onTimeFormatChanged(AppSettings.TimeFormat.TwelveHour) }
                                )
                                RadioOption(
                                    label = uiText(R.string.label_24_hour),
                                    isSelected = timeFormat == AppSettings.TimeFormat.TwentyFourHour,
                                    onClick = { onTimeFormatChanged(AppSettings.TimeFormat.TwentyFourHour) }
                                )
                            }
                        }

                        // Start Tab Setting
                        SettingCard(
                            title = uiText(R.string.label_default_tab),
                            description = uiText(R.string.dialog_choose_which_tab_opens_by_default)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingLarge)
                            ) {
                                RadioOption(
                                    label = uiText(R.string.label_memos_2),
                                    isSelected = startTab == AppSettings.StartTab.Memos,
                                    onClick = { onStartTabChanged(AppSettings.StartTab.Memos) }
                                )
                                RadioOption(
                                    label = uiText(R.string.label_tasks_2),
                                    isSelected = startTab == AppSettings.StartTab.Tasks,
                                    onClick = { onStartTabChanged(AppSettings.StartTab.Tasks) }
                                )
                            }
                        }

                        // My Day outside the app, side by side so the two places can't be mixed up
                        // (9 Dec 2026): the home-screen widget, then the sleep screen (BOOX tablets only)
                        com.boox.day.widget.MyDayHomeScreenSetting()
                        com.boox.day.sleepscreen.SleepAgendaSetting()

                        // A Markdown note for each day (Oct 2026, export/DailyNotes)
                        com.boox.day.export.DailyNotesSetting()

                        // Opt-in read-only tasks feed for other apps (Decision D1, off by default)
                        com.boox.day.share.TasksFeedSetting()

                        // Tasks kept in step with Google Tasks (Oct 2026, tasksync/; builds with task sync only)
                        com.boox.day.ui.components.TaskSyncSetting(
                            Modifier.bringIntoViewRequester(taskSyncInView)
                        )

                        // Show Tips Setting
                        SettingCard(
                            title = uiText(R.string.label_show_tips),
                            description = uiText(R.string.dialog_display_helpful_tips_about_app_features_periodically)
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (tipsEnabled) uiText(R.string.label_enabled) else uiText(R.string.label_disabled),
                                        fontSize = EInkTheme.Typography.bodyMedium,
                                        color = EInkTheme.Colors.darkGray
                                    )
                                    EInkToggle(
                                        checked = tipsEnabled,
                                        onCheckedChange = onTipsEnabledChanged
                                    )
                                }

                                // Interval picker - only shown when tips are enabled
                                if (tipsEnabled) {
                                    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))
                                    Text(
                                        text = uiText(R.string.label_tip_frequency),
                                        fontSize = EInkTheme.Typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = EInkTheme.Colors.primary
                                    )
                                    Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
                                    // All chips on single row with equal distribution (90% width)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(0.9f),
                                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                                    ) {
                                        IntervalChip(
                                            interval = AppSettings.TipInterval.EVERY_15_MINUTES,
                                            isSelected = tipInterval == AppSettings.TipInterval.EVERY_15_MINUTES,
                                            onClick = { onTipIntervalChanged(AppSettings.TipInterval.EVERY_15_MINUTES) },
                                            modifier = Modifier.weight(1f)
                                        )
                                        IntervalChip(
                                            interval = AppSettings.TipInterval.EVERY_30_MINUTES,
                                            isSelected = tipInterval == AppSettings.TipInterval.EVERY_30_MINUTES,
                                            onClick = { onTipIntervalChanged(AppSettings.TipInterval.EVERY_30_MINUTES) },
                                            modifier = Modifier.weight(1f)
                                        )
                                        IntervalChip(
                                            interval = AppSettings.TipInterval.EVERY_HOUR,
                                            isSelected = tipInterval == AppSettings.TipInterval.EVERY_HOUR,
                                            onClick = { onTipIntervalChanged(AppSettings.TipInterval.EVERY_HOUR) },
                                            modifier = Modifier.weight(1f)
                                        )
                                        IntervalChip(
                                            interval = AppSettings.TipInterval.EVERY_4_HOURS,
                                            isSelected = tipInterval == AppSettings.TipInterval.EVERY_4_HOURS,
                                            onClick = { onTipIntervalChanged(AppSettings.TipInterval.EVERY_4_HOURS) },
                                            modifier = Modifier.weight(1f)
                                        )
                                        IntervalChip(
                                            interval = AppSettings.TipInterval.ONCE_A_DAY,
                                            isSelected = tipInterval == AppSettings.TipInterval.ONCE_A_DAY,
                                            onClick = { onTipIntervalChanged(AppSettings.TipInterval.ONCE_A_DAY) },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }

                        // ═══════════════════════════════════════════════════════════════
                        // NOTIFICATIONS SECTION
                        // ═══════════════════════════════════════════════════════════════

                        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                        Text(
                            modifier = Modifier.bringIntoViewRequester(remindersInView),
                            text = uiText(R.string.label_notifications),
                            fontSize = EInkTheme.Preferences.sectionHeaderFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Preferences.sectionHeaderColor
                        )

                        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))

                        // Oct 2026 (plan B2): one step at a time. The reminder switches show once
                        // Android lets BooxDay show notifications; until then, the step that allows it
                        // (on BOOX the battery step follows, elsewhere exact alarms)
                        val reminderSteps = 2
                        if (!currentNotificationPermission) {
                            SetupStep(
                                step = 1,
                                steps = reminderSteps,
                                title = uiText(R.string.dialog_reminders_need_notifications),
                                why = when {
                                    notificationAsk.state == AskState.OPEN_SETTINGS ->
                                        uiText(R.string.dialog_notifications_are_turned_off_for_booxday_in_android)
                                    anyNotificationsEnabled ->
                                        uiText(R.string.dialog_your_reminders_are_on_but_android_doesn_t)
                                    else -> uiText(R.string.dialog_allow_booxday_to_show_notifications_then_choose_which)
                                },
                                buttonText = if (notificationAsk.state == AskState.OPEN_SETTINGS) uiText(R.string.label_open_settings) else uiText(R.string.label_allow_notifications),
                                onClick = { notificationAsk.request() }
                            )
                        } else {
                        // Task Due Date Reminders Toggle
                        SettingCard(
                            title = uiText(R.string.dialog_task_due_date_reminders),
                            description = uiText(R.string.dialog_get_notified_when_tasks_are_due)
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = reminderStatus(
                                            on = taskNotificationsEnabled,
                                            notificationsAllowed = currentNotificationPermission,
                                            channelOn = isTaskChannelEnabled,
                                            batteryOk = !isBooxDevice || currentBatteryOptimizationExempt
                                        ),
                                        fontSize = EInkTheme.Typography.bodyMedium,
                                        color = EInkTheme.Colors.darkGray
                                    )
                                    EInkToggle(
                                        checked = taskNotificationsEnabled,
                                        onCheckedChange = { enabled ->
                                            onTaskNotificationsEnabledChanged(enabled)
                                            if (enabled && NotificationPermissionHelper.shouldPromptBatteryExemption(context)) {
                                                showBatteryExplanationDialog = true
                                            }
                                        }
                                    )
                                }

                                // Task reminder time picker (shown when enabled AND has permission)
                                if (taskNotificationsEnabled && currentNotificationPermission) {
                                    TaskReminderTimePicker(
                                        defaultTaskReminderHour = defaultTaskReminderHour,
                                        defaultTaskReminderMinute = defaultTaskReminderMinute,
                                        onDefaultTaskReminderChanged = onDefaultTaskReminderChanged
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))

                        // Event Reminders Toggle
                        SettingCard(
                            title = uiText(R.string.label_event_reminders),
                            description = uiText(R.string.dialog_get_notified_before_events_start)
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = reminderStatus(
                                            on = eventNotificationsEnabled,
                                            notificationsAllowed = currentNotificationPermission,
                                            channelOn = isEventChannelEnabled,
                                            batteryOk = !isBooxDevice || currentBatteryOptimizationExempt
                                        ),
                                        fontSize = EInkTheme.Typography.bodyMedium,
                                        color = EInkTheme.Colors.darkGray
                                    )
                                    EInkToggle(
                                        checked = eventNotificationsEnabled,
                                        onCheckedChange = { enabled ->
                                            onEventNotificationsEnabledChanged(enabled)
                                            if (enabled && NotificationPermissionHelper.shouldPromptBatteryExemption(context)) {
                                                showBatteryExplanationDialog = true
                                            }
                                        }
                                    )
                                }

                                // Event reminder time picker (shown when enabled AND has permission)
                                if (eventNotificationsEnabled && currentNotificationPermission) {
                                    EventReminderTimePicker(
                                        defaultEventReminderMinutes = defaultEventReminderMinutes,
                                        onDefaultEventReminderChanged = onDefaultEventReminderChanged
                                    )
                                }
                            }
                        }

                        if (anyNotificationsEnabled && anyChannelDisabled) {
                            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))
                            SetupStep(
                                title = uiText(R.string.dialog_turned_off_in_android_settings),
                                why = uiText(R.string.dialog_off_for_booxday_in_android_s_notification_settings, disabledChannelsText, if (disabledChannels.size > 1) "are" else "is"),
                                buttonText = uiText(R.string.label_open_settings),
                                onClick = { NotificationPermissionHelper.openNotificationSettings(context) }
                            )
                        }
                        // BOOX stops background work to save battery: reminders come late without this
                        if (anyNotificationsEnabled && isBooxDevice && !currentBatteryOptimizationExempt) {
                            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))
                            SetupStep(
                                step = 2,
                                steps = reminderSteps,
                                title = uiText(R.string.dialog_let_reminders_arrive_on_time),
                                why = uiText(R.string.dialog_boox_pauses_apps_in_the_background_to_save),
                                buttonText = uiText(R.string.dialog_allow_in_android),
                                onClick = { NotificationPermissionHelper.requestBatteryExemption(context) }
                            )
                        }
                        // Other tablets: exact alarms for precise times (BOOX always uses WorkManager)
                        if (anyNotificationsEnabled && !isBooxDevice && !currentExactAlarmPermission) {
                            Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))
                            SetupStep(
                                step = 2,
                                steps = reminderSteps,
                                title = uiText(R.string.dialog_exact_reminder_times),
                                why = uiText(R.string.dialog_allow_alarms_and_reminders_in_android_settings_so),
                                buttonText = uiText(R.string.dialog_open_alarm_settings),
                                onClick = onOpenAlarmSettings
                            )
                        }
                        }

                        // ═══════════════════════════════════════════════════════════════
                        // HANDWRITING RECOGNITION SECTION
                        // ═══════════════════════════════════════════════════════════════

                        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                        Text(
                            text = uiText(R.string.label_handwriting_recognition),
                            fontSize = EInkTheme.Preferences.sectionHeaderFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Preferences.sectionHeaderColor
                        )

                        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))

                        // Handwriting Language Status
                        HandwritingRecognitionSection()
                    }
                }
            }
        }
    }

    // Battery optimization explanation dialog
    if (showBatteryExplanationDialog) {
        BatteryExemptionExplanationDialog(
            onDismiss = { showBatteryExplanationDialog = false },
            onContinue = {
                showBatteryExplanationDialog = false
                NotificationPermissionHelper.requestBatteryExemption(context)
            }
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// NOTIFICATION PERMISSION UI
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun NotificationTimePickerSection(
    defaultTaskReminderHour: Int,
    defaultTaskReminderMinute: Int,
    onDefaultTaskReminderChanged: (hour: Int, minute: Int) -> Unit,
    defaultEventReminderMinutes: Int,
    onDefaultEventReminderChanged: (minutes: Int) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        // Task reminder time picker
        Column {
            Text(
                text = uiText(R.string.dialog_task_reminder_time),
                fontSize = EInkTheme.Preferences.subLabelFontSize,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = uiText(R.string.dialog_when_to_notify_on_the_due_date),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray
            )
            Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

            // Time display with hour/minute dropdowns
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Hour picker chips (common times)
                val hourOptions = listOf(6, 7, 8, 9, 12, 18)
                hourOptions.forEach { hour ->
                    val isSelected = defaultTaskReminderHour == hour && defaultTaskReminderMinute == 0
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .background(
                                if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background,
                                RoundedCornerShape(4.dp)
                            )
                            .border(1.dp, EInkTheme.Colors.borderStrong, RoundedCornerShape(4.dp))
                            .noRippleClickable { onDefaultTaskReminderChanged(hour, 0) }
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = when (hour) {
                                6 -> uiText(R.string.label_6_am)
                                7 -> uiText(R.string.label_7_am)
                                8 -> uiText(R.string.label_8_am)
                                9 -> uiText(R.string.label_9_am)
                                12 -> uiText(R.string.label_noon)
                                18 -> uiText(R.string.label_6_pm)
                                else -> "$hour:00"
                            },
                            fontSize = EInkTheme.Preferences.chipFontSize,
                            color = if (isSelected) Color.White else EInkTheme.Colors.darkGray
                        )
                    }
                }
            }
        }

        Divider(color = EInkTheme.Colors.dividerHairline, thickness = 1.dp)

        // Event reminder preset chips
        Column {
            Text(
                text = uiText(R.string.label_event_reminder),
                fontSize = EInkTheme.Preferences.subLabelFontSize,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = uiText(R.string.dialog_how_long_before_the_event),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray
            )
            Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

            // Preset chips (same as AddEditEventDialog)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val presets = listOf(5, 15, 30, 60, 1440)
                val labels = listOf(uiText(R.string.label_5m), uiText(R.string.label_15m_2), uiText(R.string.label_30m_2), uiText(R.string.label_1h_2), uiText(R.string.label_1d_2))

                presets.forEachIndexed { index, minutes ->
                    val isSelected = defaultEventReminderMinutes == minutes
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp)
                            .background(
                                if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background,
                                RoundedCornerShape(4.dp)
                            )
                            .border(1.dp, EInkTheme.Colors.borderStrong, RoundedCornerShape(4.dp))
                            .noRippleClickable { onDefaultEventReminderChanged(minutes) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = labels[index],
                            fontSize = EInkTheme.Preferences.chipFontSize,
                            color = if (isSelected) Color.White else EInkTheme.Colors.darkGray
                        )
                    }
                }
            }
        }
    }
}

/**
 * Task reminder time picker - shows preset hour chips for when to remind on due date.
 */
@Composable
private fun TaskReminderTimePicker(
    defaultTaskReminderHour: Int,
    defaultTaskReminderMinute: Int,
    onDefaultTaskReminderChanged: (hour: Int, minute: Int) -> Unit
) {
    Column {
        Text(
            text = uiText(R.string.label_reminder_time_2),
            fontSize = EInkTheme.Preferences.subLabelFontSize,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.gray
        )
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

        // Hour picker chips (common times)
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val hourOptions = listOf(6, 7, 8, 9, 12, 18)
            hourOptions.forEach { hour ->
                val isSelected = defaultTaskReminderHour == hour && defaultTaskReminderMinute == 0
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .background(
                            if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background,
                            RoundedCornerShape(4.dp)
                        )
                        .border(1.dp, EInkTheme.Colors.borderStrong, RoundedCornerShape(4.dp))
                        .noRippleClickable { onDefaultTaskReminderChanged(hour, 0) }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when (hour) {
                            6 -> uiText(R.string.label_6_am)
                            7 -> uiText(R.string.label_7_am)
                            8 -> uiText(R.string.label_8_am)
                            9 -> uiText(R.string.label_9_am)
                            12 -> uiText(R.string.label_noon)
                            18 -> uiText(R.string.label_6_pm)
                            else -> "$hour:00"
                        },
                        fontSize = EInkTheme.Preferences.chipFontSize,
                        color = if (isSelected) Color.White else EInkTheme.Colors.darkGray
                    )
                }
            }
        }
    }
}

/**
 * Event reminder time picker - shows preset chips for how long before event to remind.
 */
@Composable
private fun EventReminderTimePicker(
    defaultEventReminderMinutes: Int,
    onDefaultEventReminderChanged: (minutes: Int) -> Unit
) {
    Column {
        Text(
            text = uiText(R.string.label_remind_before),
            fontSize = EInkTheme.Preferences.subLabelFontSize,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.gray
        )
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

        // Preset chips (same as AddEditEventDialog)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val presets = listOf(5, 15, 30, 60, 1440)
            val labels = listOf(uiText(R.string.label_5m), uiText(R.string.label_15m_2), uiText(R.string.label_30m_2), uiText(R.string.label_1h_2), uiText(R.string.label_1d_2))

            presets.forEachIndexed { index, minutes ->
                val isSelected = defaultEventReminderMinutes == minutes
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .background(
                            if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background,
                            RoundedCornerShape(4.dp)
                        )
                        .border(1.dp, EInkTheme.Colors.borderStrong, RoundedCornerShape(4.dp))
                        .noRippleClickable { onDefaultEventReminderChanged(minutes) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = labels[index],
                        fontSize = EInkTheme.Preferences.chipFontSize,
                        color = if (isSelected) Color.White else EInkTheme.Colors.darkGray
                    )
                }
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// HANDWRITING RECOGNITION SECTION
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Handwriting Recognition section - manages handwriting language selection.
 * Shows active language with "Change" button that opens Language Pack Manager.
 * Supports 5 languages: English (Full), Spanish/French/German/Chinese (Basic).
 */
@Composable
private fun HandwritingRecognitionSection() {
    val context = LocalContext.current
    val activeLanguage by DigitalInkModelManager.activeLanguage.collectAsState()
    val languageStates by DigitalInkModelManager.languageStates.collectAsState()
    var showLanguageManager by remember { mutableStateOf(false) }

    val activeLanguageInfo = languageStates.find { it.isActive }

    SettingCard(
        title = uiText(R.string.label_task_handwriting),
        description = uiText(R.string.dialog_recognizes_handwritten_text_on_task_pages_for_search)
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
        ) {
            // Active language display
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        uiText(R.string.label_active_language),
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                    Text(
                        activeLanguageInfo?.displayName ?: uiText(R.string.label_loading),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                }
                OutlinedButton(
                    onClick = { showLanguageManager = true },
                    modifier = Modifier.height(EInkTheme.Button.height),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = EInkTheme.Colors.primary
                    ),
                    border = BorderStroke(
                        EInkTheme.Button.borderWidth,
                        EInkTheme.Button.borderColor
                    ),
                    shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                ) {
                    Text(
                        uiText(R.string.label_change),
                        fontSize = EInkTheme.Typography.button,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }

    // Language Pack Manager Popup
    if (showLanguageManager) {
        LanguagePackManagerPopup(
            onDismiss = { showLanguageManager = false },
            onLanguageSelected = { languageTag ->
                // Persist language selection to settings
                KvProxy(context).setAppSettings(
                    GlobalAppSettings.current.copy(handwritingLanguage = languageTag)
                )
                // Popup remains open so user can see updated active state
            }
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// BATTERY EXEMPTION EXPLANATION DIALOG
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Pre-prompt explanation dialog shown before the Android system battery optimization dialog.
 *
 * Explains why the exemption is needed and reassures users that it won't drain battery.
 * This improves conversion rate on the scary system dialog that follows.
 */
@Composable
private fun BatteryExemptionExplanationDialog(
    onDismiss: () -> Unit,
    onContinue: () -> Unit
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
            Card(
                modifier = Modifier
                    .fillMaxWidth(0.85f),
                backgroundColor = EInkTheme.Colors.background,
                border = BorderStroke(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor),
                elevation = 0.dp,
                shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
            ) {
                Column(
                    modifier = Modifier.padding(EInkTheme.Global.paddingLarge),
                    verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
                ) {
                    // Header
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Notifications,
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                            tint = EInkTheme.Colors.primary
                        )
                        Text(
                            text = uiText(R.string.dialog_enable_reliable_notifications),
                            fontSize = EInkTheme.Typography.bodyLarge,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )
                    }

                    // Explanation
                    Column(
                        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
                    ) {
                        Text(
                            text = uiText(R.string.dialog_boox_devices_aggressively_stop_background_apps_to_save) +
                                    uiText(R.string.dialog_this_means_scheduled_notifications_may_not_be_delivered),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.darkGray
                        )

                        Text(
                            text = uiText(R.string.dialog_to_fix_this_android_will_ask_you_to),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.darkGray
                        )

                        // Reassurance box
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    EInkTheme.Colors.primary.copy(alpha = 0.08f),
                                    RoundedCornerShape(8.dp)
                                )
                                .border(
                                    1.dp,
                                    EInkTheme.Colors.primary.copy(alpha = 0.2f),
                                    RoundedCornerShape(8.dp)
                                )
                                .padding(EInkTheme.Global.paddingMedium)
                        ) {
                            Text(
                                text = uiText(R.string.dialog_this_will_not_drain_your_battery_booxday_only) +
                                        uiText(R.string.dialog_to_deliver_scheduled_notifications),
                                fontSize = EInkTheme.Preferences.explanationFontSize,
                                fontWeight = FontWeight.Medium,
                                color = EInkTheme.Colors.primary
                            )
                        }

                        Text(
                            text = uiText(R.string.dialog_on_the_next_screen_tap_allow_so_booxday),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.Colors.darkGray
                        )
                    }

                    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))

                    // Buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
                    ) {
                        // Cancel button
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(EInkTheme.Button.height),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = EInkTheme.Button.textColor
                            ),
                            border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor),
                            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                        ) {
                            Text(
                                text = uiText(R.string.label_not_now),
                                fontSize = EInkTheme.Typography.button,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        // Continue button
                        OutlinedButton(
                            onClick = onContinue,
                            modifier = Modifier
                                .weight(1f)
                                .height(EInkTheme.Button.height),
                            colors = ButtonDefaults.outlinedButtonColors(
                                backgroundColor = EInkTheme.Colors.primary,
                                contentColor = Color.White
                            ),
                            border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Colors.primary),
                            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                        ) {
                            Text(
                                text = uiText(R.string.dialog_allow_in_android),
                                fontSize = EInkTheme.Typography.button,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}


/**
 * A reminder row's status (Oct 2026). It said "Enabled" while a card below said reminders wouldn't
 * arrive; now it says what stands in the way.
 */
internal fun reminderStatus(on: Boolean, notificationsAllowed: Boolean, channelOn: Boolean, batteryOk: Boolean): String = when {
    !on -> uiText(R.string.label_off_2)
    !notificationsAllowed -> uiText(R.string.dialog_on_but_notifications_are_off_for_booxday)
    !channelOn -> uiText(R.string.dialog_on_but_this_reminder_type_is_off_in)
    !batteryOk -> uiText(R.string.dialog_on_but_reminders_may_be_late_battery_saving)
    else -> uiText(R.string.label_on_4)
}
