package com.boox.day.ui.attention

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.AiPickStatus
import com.boox.day.booxnotes.BooxNotesAccess
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.notifications.NotificationChannelManager
import com.boox.day.notifications.NotificationPermissionHelper
import com.boox.day.security.UserOpenRouterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The Settings menu entries that can need the user (Oct 2026, plan B3; Task Sync added P4-A; Multi-Device Sync added Dec 2026). */
enum class SettingsPlace { PREFERENCES, TASK_SYNC, CALENDAR_ACCOUNTS, AI_SETTINGS, MULTI_DEVICE_SYNC, BOOX_NOTES }

/** Something that stops a feature the user turned on, and where to fix it. */
data class AttentionItem(val place: SettingsPlace, val reason: String)

/**
 * What needs the user's action in Settings (Oct 2026, plan B3). The gear's number counts these and
 * the menu marks their entries with a dot and the reason. Before, the number counted settings screens
 * not opened yet, so it stayed up after setup and said nothing about real problems.
 */
data class SettingsAttention(val items: List<AttentionItem> = emptyList()) {
    val count: Int get() = items.size
    fun reasonFor(place: SettingsPlace): String? = items.firstOrNull { it.place == place }?.reason
}

/**
 * A Settings entry opened from its dot (Oct 2026, plan B3): its dialog scrolls once to the card that
 * needs the user (Preferences: reminders; AI Settings: AI Models when a pick fails).
 */
object SettingsJump {
    private var target: SettingsPlace? = null

    fun request(place: SettingsPlace) {
        target = place
    }

    /** True once after [request] for [place]. */
    fun consume(place: SettingsPlace): Boolean {
        if (target != place) return false
        target = null
        return true
    }
}

/** The facts the rules read; plain values, so the rules are tested without Android. */
data class AttentionInputs(
    val aiEnabled: Boolean,
    val hasKey: Boolean,
    val failingPicks: Int,
    val remindersOn: Boolean,
    val notificationsAllowed: Boolean,
    val reminderChannelsOn: Boolean,
    val batteryOk: Boolean,
    /** File access was allowed once (the Boox Notes dialog marks it) and Boox Notes is on. */
    val booxNotesUsed: Boolean,
    val booxNotesAccess: Boolean,
    val accountsToReconnect: Int,
    /** Task sync needs the user (sign in again, deletes to approve): why; null when it doesn't. */
    val taskSyncNeeds: String? = null,
    /** Multi-Device Sync needs the user (auth expired, trashed folder, mass-delete/post-restore pause, or >=3 failures). */
    val multiDeviceSyncNeeds: String? = null
)

object SettingsAttentionRules {

    fun items(inputs: AttentionInputs): List<AttentionItem> = buildList {
        with(inputs) {
            if (remindersOn) {
                when {
                    !notificationsAllowed -> add(AttentionItem(SettingsPlace.PREFERENCES, uiText(R.string.planner_reminders_are_on_but_notifications_are_off)))
                    !reminderChannelsOn -> add(AttentionItem(SettingsPlace.PREFERENCES, uiText(R.string.planner_a_reminder_type_is_off_in_android_settings)))
                    !batteryOk -> add(AttentionItem(SettingsPlace.PREFERENCES, uiText(R.string.planner_reminders_may_be_late_battery_saving)))
                }
            }
            taskSyncNeeds?.let { add(AttentionItem(SettingsPlace.TASK_SYNC, it)) }
            if (accountsToReconnect > 0) {
                add(AttentionItem(SettingsPlace.CALENDAR_ACCOUNTS, if (accountsToReconnect == 1) uiText(R.string.planner_an_account_needs_to_reconnect) else uiText(R.string.planner_accounts_need_to_reconnect, accountsToReconnect)))
            }
            if (aiEnabled && !hasKey) {
                add(AttentionItem(SettingsPlace.AI_SETTINGS, uiText(R.string.planner_connect_openrouter_or_turn_ai_features_off)))
            } else if (aiEnabled && failingPicks > 0) {
                add(AttentionItem(SettingsPlace.AI_SETTINGS, uiText(R.string.planner_a_model_you_picked_isn_t_working)))
            }
            // Only access that was allowed and is gone: never using Boox Notes needs no action
            if (booxNotesUsed && !booxNotesAccess) {
                add(AttentionItem(SettingsPlace.BOOX_NOTES, uiText(R.string.planner_boox_notes_lost_its_file_access)))
            }
            multiDeviceSyncNeeds?.let { add(AttentionItem(SettingsPlace.MULTI_DEVICE_SYNC, it)) }
        }
    }
}

/**
 * The live list for the main screen. Settings and the key are Compose state; Android permissions
 * aren't, so they are read again each time BooxDay comes back to the front (no polling).
 */
@Composable
fun rememberSettingsAttention(accountsToReconnect: Int): SettingsAttention {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumes by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumes++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val settings = GlobalAppSettings.current
    val hasKey = UserOpenRouterKey.hasKey
    val failingPicks = AiPickStatus.failures.size
    // Task Sync's and Multi-Device Sync's needs change with their runs, also while BooxDay stays in front
    val taskSyncStatus by com.boox.day.tasksync.TaskSync.statusChanges.collectAsState()
    val deviceSyncStatus by com.boox.day.devicesync.DeviceSyncRuntime.statusChanges.collectAsState()
    // Read off the main thread (Dec 2026): Task Sync's part asks the database, and with a sync writing
    // that query waited and the whole screen with it (Note Mini C, 11 Dec 2026: over 5 s, then
    // "BooxDay isn't responding"). Until a read ends, the list shown is the one before it.
    var attention by remember { mutableStateOf(lastAttention) }
    LaunchedEffect(settings, hasKey, failingPicks, accountsToReconnect, resumes, taskSyncStatus, deviceSyncStatus) {
        val read = withContext(Dispatchers.IO) { readSettingsAttention(context.applicationContext, settings, accountsToReconnect, hasKey, failingPicks) }
        lastAttention = read
        attention = read
    }
    return attention
}

/** The last list read, so a screen built again starts from it instead of from "nothing needs you". */
@Volatile
private var lastAttention = SettingsAttention()

/** Reads the facts and applies the rules. Asks the database: never call it on the main thread. */
internal fun readSettingsAttention(
    context: Context,
    settings: AppSettings,
    accountsToReconnect: Int,
    hasKey: Boolean,
    failingPicks: Int
): SettingsAttention =
    SettingsAttention(SettingsAttentionRules.items(inputsFor(context, settings, accountsToReconnect, hasKey, failingPicks)))

private fun inputsFor(
    context: Context,
    settings: AppSettings,
    accountsToReconnect: Int,
    hasKey: Boolean,
    failingPicks: Int
): AttentionInputs {
    val tasksOn = settings.taskNotificationsEnabled
    val eventsOn = settings.eventNotificationsEnabled
    val remindersOn = tasksOn || eventsOn
    val channelsOn = !remindersOn ||
        ((!tasksOn || NotificationChannelManager.isChannelEnabled(context, NotificationChannelManager.CHANNEL_ID_DUE_TASKS)) &&
            (!eventsOn || NotificationChannelManager.isChannelEnabled(context, NotificationChannelManager.CHANNEL_ID_EVENT_REMINDERS)))
    return AttentionInputs(
        aiEnabled = settings.aiEnabled,
        hasKey = hasKey,
        failingPicks = failingPicks,
        remindersOn = remindersOn,
        notificationsAllowed = !remindersOn || NotificationPermissionHelper.hasNotificationPermission(context),
        reminderChannelsOn = channelsOn,
        batteryOk = !remindersOn || !NotificationPermissionHelper.isBooxDevice() ||
            NotificationPermissionHelper.isBatteryOptimizationExempt(context),
        booxNotesUsed = settings.booxNotesEnabled && settings.setupChecklist.booxNotesConfigured,
        booxNotesAccess = !settings.booxNotesEnabled || BooxNotesAccess.has(context),
        accountsToReconnect = accountsToReconnect,
        taskSyncNeeds = com.boox.day.tasksync.TaskSync.attentionReason(context),
        multiDeviceSyncNeeds = com.boox.day.devicesync.DeviceSyncRuntime.attentionReason(context)
    )
}
