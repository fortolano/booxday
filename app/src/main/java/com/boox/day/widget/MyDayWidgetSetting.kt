package com.boox.day.widget

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.boox.day.R
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.dialogs.ActionButton
import com.boox.day.ui.theme.EInkTheme

/**
 * Preferences card "My Day on your home screen" (9 Dec 2026). Until now the widget was only in the
 * home screen's widget list, where BOOX showed it as the app icon, and readers mixed it up with the
 * sleep screen. The card shows the widget itself, says whether it is on the home screen (read from
 * Android, never assumed) and how to add it. Where the home screen lets an app ask, a button does it.
 */
@Composable
fun MyDayHomeScreenSetting() {
    val context = LocalContext.current
    var placed by remember { mutableIntStateOf(MyDayWidget.activeWidgetIds(context).size) }
    val lifecycleOwner = LocalLifecycleOwner.current
    // Read again on coming back from the home screen
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) placed = MyDayWidget.activeWidgetIds(context).size
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val look = remember { MyDayWidget.bestLook() }
    val canAsk = remember { MyDayWidget.canAskToAdd(context) }
    var asked by remember { mutableStateOf(false) }

    SettingCard(
        title = "My Day on your home screen",
        // The Small widget (the only one on 6 and 7 inch tablets) has no task boxes
        description = if (look == WidgetLook.COMPACT) "Your next events and how many tasks are left, on your BOOX home screen."
        else "Today's events and open tasks on your BOOX home screen. Tick a task right there."
    ) {
        MyDayHomeScreenContent(
            look = look,
            placed = placed,
            canAsk = canAsk,
            asked = asked,
            onAdd = { asked = MyDayWidget.askToAdd(context, look) }
        )
    }
}

/** The card's inside: the widget's picture beside (or, on a narrow screen, above) what to know and do. */
@Composable
internal fun MyDayHomeScreenContent(look: WidgetLook, placed: Int, canAsk: Boolean, asked: Boolean, onAdd: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 400.dp
        val pictureWidth = if (stacked) minOf(maxWidth, 300.dp) else 168.dp
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                WidgetPicture(look, pictureWidth)
                HomeScreenWords(placed, canAsk, asked, onAdd)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.Top) {
                WidgetPicture(look, pictureWidth)
                Column(Modifier.weight(1f)) { HomeScreenWords(placed, canAsk, asked, onAdd) }
            }
        }
    }
}

@Composable
private fun WidgetPicture(look: WidgetLook, width: Dp) {
    val picture = if (look == WidgetLook.COMPACT) R.drawable.widget_my_day_compact_preview_image
    else R.drawable.widget_my_day_tall_preview_image
    Image(
        painter = painterResource(picture),
        contentDescription = "My Day as it shows on the home screen",
        contentScale = ContentScale.FillWidth,
        modifier = Modifier
            .width(width)
            .clip(RoundedCornerShape(8.dp))
            .border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
    )
}

@Composable
private fun HomeScreenWords(placed: Int, canAsk: Boolean, asked: Boolean, onAdd: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (placed > 0) {
            MyDayStatusLine(
                confirmed = true,
                title = if (placed == 1) "On your home screen" else "On your home screen ($placed)",
                detail = "It changes as your day does: new events, ticked tasks, the next meeting."
            )
        } else {
            MyDayStatusLine(confirmed = false, title = "Not on your home screen yet", detail = null)
            if (canAsk) {
                ActionButton(text = "Add to Home Screen", onClick = onAdd)
                if (asked) {
                    Text(
                        text = "Confirm in the home screen's window.",
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = EInkTheme.Colors.primary
                    )
                }
            }
            Text(
                text = if (canAsk) "Or add it yourself:" else "To add it:",
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = EInkTheme.Colors.primary
            )
            NumberedStep(1, "Hold an empty spot on the home screen.")
            NumberedStep(2, "Tap Widgets.")
            NumberedStep(3, "Near the end of the list, under BooxDay, pick My Day.")
        }
    }
}

@Composable
private fun NumberedStep(number: Int, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(22.dp)
                .border(1.5.dp, EInkTheme.Colors.primary, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(text = "$number", fontSize = EInkTheme.Typography.labelMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
        }
        Spacer(Modifier.width(10.dp))
        Text(text = text, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
    }
}

/**
 * A status headline for the My Day cards: a filled check when the app has seen it is in place, an
 * empty ring when it isn't (yet). All solid black, so it reads in every refresh mode.
 */
@Composable
internal fun MyDayStatusLine(confirmed: Boolean, title: String, detail: String?) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .padding(top = 1.dp)
                .size(22.dp)
                .then(
                    if (confirmed) Modifier.background(EInkTheme.Colors.primary, CircleShape)
                    else Modifier.border(1.5.dp, EInkTheme.Colors.primary, CircleShape)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (confirmed) {
                Icon(Icons.Default.Check, contentDescription = null, tint = EInkTheme.Colors.white, modifier = Modifier.size(16.dp))
            }
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(text = title, fontSize = EInkTheme.Typography.bodyLarge, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
            detail?.let {
                Text(text = it, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
            }
        }
    }
}
