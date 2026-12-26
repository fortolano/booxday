package com.boox.day.ui.dialogs

import android.Manifest
import android.content.Context
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.booxnotes.BooxNotesAccess
import com.boox.day.data.AppRepository
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.permissions.AskState
import com.boox.day.ui.permissions.FileAccess
import com.boox.day.ui.permissions.PermissionAsks
import com.boox.day.ui.permissions.rememberPermissionAsk
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * What the startup window offers to allow, with its words (owner's idea, 10 Dec 2026: friendly, short,
 * a little humour, nothing forced). BooxDay works without all three; each is asked again where its
 * feature is first used, and can be changed in Settings.
 */
enum class StartupPermission(val icon: ImageVector, private val titleRes: Int, private val whyRes: Int) {
    FILES(
        Icons.Default.FolderOpen, R.string.dialog_files_on_this_tablet,
        R.string.dialog_to_find_your_boox_notes_and_add_pictures
    ),
    REMINDERS(
        Icons.Default.Notifications, R.string.label_reminders,
        R.string.dialog_so_the_reminder_for_the_dentist_arrives_before
    ),
    MICROPHONE(
        Icons.Default.Mic, R.string.label_microphone,
        R.string.dialog_only_while_you_tap_the_mic_to_dictate
    );

    val title: String get() = uiText(titleRes)
    val why: String get() = uiText(whyRes)
}

/** What the startup window shows as on: Android allows it, and for reminders BooxDay's own switches are on too. */
internal fun startupAllowed(files: Boolean, remindersOn: Boolean, notifications: Boolean, microphone: Boolean): Set<StartupPermission> =
    buildSet {
        if (files) add(StartupPermission.FILES)
        if (remindersOn && notifications) add(StartupPermission.REMINDERS)
        if (microphone) add(StartupPermission.MICROPHONE)
    }

/**
 * The startup window at work: shown once, after Welcome's Get Started, so only on a new install
 * (owner, 10 Dec 2026). Nothing is forced: Not Now and Done both go on, and every feature still asks
 * where it is first used.
 *
 * - Files: Android's All files access page (Android 10: the storage question), read again on the way back.
 * - Reminders: BooxDay's task and event reminders are turned on once Android allows notifications
 *   (a no leaves them off, so the Settings gear has nothing to nag about), and only when this switch
 *   was tapped: allowing notifications some other way while the window is open turns nothing on. The
 *   wish is kept across a trip to Android settings. On-time alarms and battery saving stay with the
 *   Reminders card in Preferences.
 * - Microphone: Android's own question.
 * A switch that is on can't take a permission back (only Android settings can), so it opens them;
 * the Reminders switch turns BooxDay's reminders off again.
 */
@Composable
fun StartupPermissionsStep(onFinished: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current

    var files by remember { mutableStateOf(BooxNotesAccess.has(context)) }
    val filesSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        files = BooxNotesAccess.has(context)
    }
    var filesAskedAt by remember { mutableLongStateOf(0L) }
    val filesQuestion = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        files = BooxNotesAccess.has(context)
        // Android 10, denied for good: no question was shown, so the tap goes to Android settings
        if (PermissionAsks.isInstantDenial(files, SystemClock.elapsedRealtime() - filesAskedAt)) {
            FileAccess.openAllFilesSettings(context) { filesSettings.launch(it) }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) files = BooxNotesAccess.has(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifications = rememberPermissionAsk(Manifest.permission.POST_NOTIFICATIONS)
    // The Reminders switch was tapped and Android's answer is awaited (kept if the activity is rebuilt)
    var wantReminders by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(wantReminders, notifications.state) {
        if (wantReminders && notifications.state == AskState.GRANTED) {
            wantReminders = false
            StartupReminders.set(context, on = true)
        }
    }
    val microphone = rememberPermissionAsk(Manifest.permission.RECORD_AUDIO)
    val settings = GlobalAppSettings.current
    val remindersOn = settings.taskNotificationsEnabled && settings.eventNotificationsEnabled

    val allowed = startupAllowed(
        files = files,
        remindersOn = remindersOn,
        notifications = notifications.state == AskState.GRANTED,
        microphone = microphone.state == AskState.GRANTED
    )

    BackHandler(onBack = onBack)
    Box(modifier = Modifier.fillMaxSize().background(EInkTheme.Colors.background)) {
        Box(modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(16.dp)) {
            StartupPermissionsCard(
                allowed = allowed,
                onToggle = { permission ->
                    val on = permission in allowed
                    when (permission) {
                        StartupPermission.FILES ->
                            if (!on && BooxNotesAccess.usesRuntimePermission) {
                                filesAskedAt = SystemClock.elapsedRealtime()
                                filesQuestion.launch(BooxNotesAccess.LEGACY_PERMISSIONS)
                            } else {
                                FileAccess.openAllFilesSettings(context) { filesSettings.launch(it) }
                            }
                        StartupPermission.REMINDERS -> if (on) {
                            wantReminders = false
                            StartupReminders.set(context, on = false)
                        } else {
                            wantReminders = true  // turned on above, once Android allows notifications
                            if (notifications.state != AskState.GRANTED) notifications.request()
                        }
                        StartupPermission.MICROPHONE ->
                            if (on) PermissionAsks.openSettings(context, Manifest.permission.RECORD_AUDIO) else microphone.request()
                    }
                },
                onNotNow = onFinished,
                onDone = onFinished
            )
        }
    }
}

/**
 * Turns BooxDay's task and event reminders on or off for the startup window. The switch is saved at
 * once; the reminders themselves are set in the background, one change after the other and each from
 * the settings as they are then, so quick taps can't leave them out of step with the switch, and
 * Done can be tapped while they are still being set.
 */
private object StartupReminders {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inOrder = Mutex()

    fun set(context: Context, on: Boolean) {
        val repository = AppRepository(context.applicationContext)
        repository.kvProxy.setAppSettings(
            GlobalAppSettings.current.copy(taskNotificationsEnabled = on, eventNotificationsEnabled = on)
        )
        scope.launch {
            inOrder.withLock {
                val settings = GlobalAppSettings.current
                repository.taskRepository.applyTaskNotificationsSetting(settings)
                repository.localEventRepository.applyEventNotificationsSetting(settings)
            }
        }
    }
}

/**
 * The startup window's content; its own composable for the render test. A switch opens Android's own
 * question or settings page; [allowed] is what Android says afterwards.
 */
@Composable
internal fun StartupPermissionsCard(
    allowed: Set<StartupPermission>,
    onToggle: (StartupPermission) -> Unit,
    onNotNow: () -> Unit,
    onDone: () -> Unit
) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Column(
        modifier = Modifier
            .width(EInkTheme.PopupOverlay.width)
            .background(EInkTheme.PopupOverlay.background, shape)
            .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, shape)
            .padding(EInkTheme.PopupOverlay.padding),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        Text(
            text = uiText(R.string.dialog_three_small_favors),
            fontSize = EInkTheme.Typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.PopupOverlay.titleColor
        )
        Text(
            text = uiText(R.string.dialog_booxday_works_without_these_it_just_works_better),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
        StartupPermission.entries.forEach { permission ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(permission.icon, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(26.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = permission.title,
                        fontSize = EInkTheme.Typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                    Text(text = permission.why, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
                }
                EInkToggle(checked = permission in allowed, onCheckedChange = { onToggle(permission) })
            }
        }
        Text(
            text = uiText(R.string.dialog_each_switch_opens_android_s_own_question_say),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
            EinkSecondaryButton(text = uiText(R.string.label_not_now), onClick = onNotNow, modifier = Modifier.weight(0.4f))
            ActionButton(text = uiText(R.string.label_done), onClick = onDone, modifier = Modifier.weight(0.6f))
        }
    }
}
