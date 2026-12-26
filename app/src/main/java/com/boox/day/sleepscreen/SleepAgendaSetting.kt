package com.boox.day.sleepscreen

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy
import com.boox.day.ui.ScreenCentre
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Preferences card "Today on sleep screen" (Oct 2026): the switch, and a preview of the image.
 * Keeps its own state, so the Preferences dialog and MainScreen (at its method-size limit) need no
 * new parameters. Shown on BOOX tablets only.
 */
@Composable
fun SleepAgendaSetting() {
    if (!SleepAgenda.isSupported) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(GlobalAppSettings.current.sleepScreenAgendaEnabled) }
    var offMessage by remember { mutableStateOf<String?>(null) }
    var askTurnOn by remember { mutableStateOf(false) }
    var pickToTurnOn by rememberSaveable { mutableStateOf(false) }
    var pickFailed by remember { mutableStateOf(false) }
    var backVersion by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var loadingPreview by remember { mutableStateOf(false) }
    val backImage by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, backVersion) {
        value = withContext(Dispatchers.IO) { SleepBackImage.thumbnail(context)?.asImageBitmap() }
    }

    fun turnOn() {
        enabled = true
        offMessage = null
        KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(sleepScreenAgendaEnabled = true))
        SleepAgenda.setEnabled(context, true)
    }

    // Backing out of the picker changes nothing: the switch stays where it was
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val thenTurnOn = pickToTurnOn
        pickToTurnOn = false
        if (uri != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) { SleepBackImage.save(context, uri) }
                pickFailed = !saved
                if (saved) {
                    backVersion++
                    if (thenTurnOn) turnOn()
                }
            }
        }
    }

    // 9 Dec 2026: the card shows the picture itself and when it was sent to BOOX, so "Where will I see
    // this?" and "Did it work?" are answered on the card (readers took the widget for this, and this
    // for the widget)
    var previewVersion by remember { mutableIntStateOf(0) }
    val thumbnail by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, enabled, previewVersion) {
        value = if (!enabled) null else withContext(Dispatchers.Default) {
            val full = SleepScreenPublisher.preview(context) ?: return@withContext null
            val width = 360
            val height = (full.height * width / full.width.toFloat()).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(full, width, height, true).also { if (it !== full) full.recycle() }.asImageBitmap()
        }
    }
    var status by remember { mutableStateOf(SleepScreenPublisher.status(context)) }
    LaunchedEffect(enabled) {
        // The hand-off runs in the background: follow it while the card is open
        while (enabled) {
            status = withContext(Dispatchers.IO) { SleepScreenPublisher.status(context) }
            delay(2_000)
        }
    }

    SettingCard(
        title = uiText(R.string.planner_my_day_on_your_sleep_screen),
        description = uiText(R.string.planner_when_you_press_the_power_button_the_sleep) +
            uiText(R.string.planner_not_when_the_tablet_is_turned_off_anyone)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = uiText(R.string.planner_show_it_when_the_tablet_sleeps),
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Colors.primary,
                    modifier = Modifier.weight(1f)
                )
                EInkToggle(
                    checked = enabled,
                    onCheckedChange = { on ->
                        pickFailed = false
                        if (on) {
                            askTurnOn = true
                        } else {
                            enabled = false
                            preview?.recycle()
                            preview = null
                            KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(sleepScreenAgendaEnabled = false))
                            SleepAgenda.turnOff(context) { handed -> offMessage = turnedOffMessage(handed) }
                        }
                    }
                )
            }
            // Oct 2026 (plan B2): it updates unseen, so say when (or what went wrong). Off means nothing
            // to preview (owner, 5 Nov 2026)
            if (enabled) {
                SleepScreenPictureAndStatus(
                    thumbnail = thumbnail,
                    status = status,
                    loadingLarge = loadingPreview,
                    use24Hour = GlobalAppSettings.current.timeFormat == com.boox.day.data.datastore.AppSettings.TimeFormat.TwentyFourHour,
                    onOpenLarge = {
                        if (!loadingPreview) {
                            loadingPreview = true
                            scope.launch {
                                val made = withContext(Dispatchers.Default) { SleepScreenPublisher.preview(context) }
                                if (enabled) preview = made else made?.recycle()
                                loadingPreview = false
                            }
                        }
                    }
                )
                Spacer(Modifier.height(EInkTheme.Global.spacingSmall))
                ContentChoices(onChanged = { previewVersion++ })
                Spacer(Modifier.height(EInkTheme.Global.spacingSmall))
                SleepBackImageRow(backImage) { pickImage.launch(arrayOf("image/*")) }
            }
            offMessage?.let {
                Text(text = it, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
            }
            if (pickFailed) {
                Text(
                    text = uiText(R.string.planner_that_image_couldn_t_be_used_try_another),
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.primary
                )
            }
        }
    }

    if (askTurnOn) {
        Popup(popupPositionProvider = ScreenCentre, onDismissRequest = { askTurnOn = false }, properties = PopupProperties(focusable = true)) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                SleepTurnOnCard(
                    onCancel = { askTurnOn = false },
                    onSkip = {
                        askTurnOn = false
                        SleepBackImage.clear(context)
                        backVersion++
                        turnOn()
                    },
                    onPick = {
                        askTurnOn = false
                        pickToTurnOn = true
                        pickImage.launch(arrayOf("image/*"))
                    }
                )
            }
        }
    }

    preview?.let { bitmap ->
        SleepAgendaPreviewPopup(bitmap) {
            preview = null
            bitmap.recycle()
        }
    }
}

private fun turnedOffMessage(handedBack: Boolean?): String = when (handedBack) {
    true -> uiText(R.string.planner_turned_off_your_image_was_sent_back_to)
    false -> uiText(R.string.planner_turned_off_boox_didn_t_take_your_image)
    null -> uiText(R.string.planner_turned_off_the_sleep_screen_shows_boox_s)
}

/** What to show, one switch each; the last one on can't be turned off. Saved at once, and the image follows. */
@Composable
private fun ContentChoices(onChanged: () -> Unit) {
    val context = LocalContext.current
    var choice by remember { mutableStateOf(GlobalAppSettings.current.sleepScreenContent) }
    val withMemo = !com.boox.day.ui.theme.LayoutProfiles.isSmallTablet  // 6 and 7 inch: no room for it
    SleepContentRows(choice, withMemo) { changed ->
        choice = changed
        KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(sleepScreenContent = changed))
        SleepAgenda.requestRefresh(context, force = true)
        onChanged()
    }
}

/**
 * The sleep screen's picture as it looks now (tap for a big one) beside what BooxDay knows about it:
 * when it was sent to BOOX, or why the last try failed (SleepScreenPublisher.status).
 */
@Composable
internal fun SleepScreenPictureAndStatus(
    thumbnail: androidx.compose.ui.graphics.ImageBitmap?,
    status: SleepScreenPublisher.Status,
    loadingLarge: Boolean,
    use24Hour: Boolean,
    onOpenLarge: () -> Unit
) {
    val nowMs = System.currentTimeMillis()
    val zone = java.time.ZoneId.systemDefault()
    fun at(ms: Long) = com.boox.day.today.LastWrite.whenText(ms, nowMs, zone, use24Hour)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .width(112.dp)
                .aspectRatio(3f / 4f)
                .border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                .padding(3.dp)
                .noRippleClickable(onClick = onOpenLarge),
            contentAlignment = Alignment.Center
        ) {
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail,
                    contentDescription = uiText(R.string.planner_your_sleep_screen_tap_to_see_it_bigger),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Text("…", fontSize = EInkTheme.Typography.titleLarge, color = EInkTheme.Colors.primary)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (status.shown) {
                SleepScreenPublisher.Shown.SENT -> com.boox.day.widget.MyDayStatusLine(
                    confirmed = true, title = uiText(R.string.planner_sent_to_boox, at(status.atMs)),
                    detail = uiText(R.string.planner_press_the_power_button_to_see_it_boox)
                )
                SleepScreenPublisher.Shown.FAILED -> com.boox.day.widget.MyDayStatusLine(
                    confirmed = false, title = uiText(R.string.label_not_updated),
                    detail = uiText(R.string.planner_the_last_try_failed, at(status.atMs)) + (status.failReason?.let { uiText(R.string.label_failure_reason_sentence, it) } ?: ".")
                )
                SleepScreenPublisher.Shown.NOT_YET -> com.boox.day.widget.MyDayStatusLine(
                    confirmed = false, title = uiText(R.string.planner_getting_it_ready), detail = null
                )
            }
            Text(
                text = if (loadingLarge) uiText(R.string.label_opening) else uiText(R.string.planner_tap_the_picture_to_see_it_bigger),
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.primary
            )
        }
    }
}

@Composable
internal fun SleepContentRows(choice: SleepScreenContent, withMemo: Boolean, onChange: (SleepScreenContent) -> Unit) {
    val lastOne = choice.switchedOn(withMemo) == 1
    Column {
        Text(
            text = uiText(R.string.planner_what_to_show),
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        ContentRow(
            uiText(R.string.label_month_calendar), choice.month == true, lastOne,
            note = if (choice.month == null) uiText(R.string.planner_now_shown_when_there_s_room) else null
        ) { onChange(choice.copy(month = it)) }
        ContentRow(uiText(R.string.label_events_2), choice.events, lastOne) { onChange(choice.copy(events = it)) }
        ContentRow(uiText(R.string.label_tasks_2), choice.tasks, lastOne) { onChange(choice.copy(tasks = it)) }
        if (withMemo) ContentRow(uiText(R.string.label_memo_page), choice.memo, lastOne) { onChange(choice.copy(memo = it)) }
        if (lastOne) {
            Text(
                text = uiText(R.string.planner_keep_at_least_one),
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray
            )
        }
    }
}

@Composable
private fun ContentRow(label: String, on: Boolean, lastOne: Boolean, note: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = EInkTheme.Global.touchTarget),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(text = label, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
            note?.let { Text(text = it, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray) }
        }
        EInkToggle(checked = on, onCheckedChange = onChange, enabled = !(on && lastOne))
    }
}

/** The sleep-screen image, scaled to fit, with a Close button. */
@Composable
private fun SleepAgendaPreviewPopup(bitmap: Bitmap, onClose: () -> Unit) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Popup(popupPositionProvider = ScreenCentre, onDismissRequest = onClose, properties = PopupProperties(focusable = true)) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .width(EInkTheme.PopupOverlay.width)
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.PopupOverlay.padding),
                verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = uiText(R.string.planner_sleep_screen_preview),
                    fontSize = EInkTheme.PopupOverlay.titleFontSize,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.PopupOverlay.titleColor,
                    modifier = Modifier.fillMaxWidth()
                )
                Image(
                    bitmap = image,
                    contentDescription = uiText(R.string.planner_today_s_agenda_as_it_shows_on_the),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxWidth(0.8f)
                        .aspectRatio(bitmap.width.toFloat() / bitmap.height)
                        .border(1.dp, EInkTheme.Colors.primary)
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    EinkSecondaryButton(text = uiText(R.string.label_close), onClick = onClose)
                }
            }
        }
    }
}
