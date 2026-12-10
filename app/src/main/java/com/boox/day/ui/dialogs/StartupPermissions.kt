package com.boox.day.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.theme.EInkTheme

/**
 * What the startup window offers to allow, with its words (owner's idea, 10 Dec 2026: friendly, short,
 * a little humour, nothing forced). BooxDay works without all three; each is asked again where its
 * feature is first used, and can be changed in Settings.
 */
enum class StartupPermission(val icon: ImageVector, val title: String, val why: String) {
    FILES(
        Icons.Default.FolderOpen, "Files on this tablet",
        "To find your BOOX Notes and add pictures or files to a memo. Android calls it \"All files access\", which sounds scarier than it is."
    ),
    REMINDERS(
        Icons.Default.Notifications, "Reminders",
        "So the reminder for the dentist arrives before the dentist does."
    ),
    MICROPHONE(
        Icons.Default.Mic, "Microphone",
        "Only while you tap the mic to dictate. BooxDay isn't that curious."
    )
}

/**
 * The startup window's content (a proposal: not shown anywhere yet). A switch opens Android's own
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
            text = "Three small favors",
            fontSize = EInkTheme.Typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.PopupOverlay.titleColor
        )
        Text(
            text = "BooxDay works without these. It just works better with them. Flip what you like, skip what you don't.",
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
        StartupPermission.entries.forEach { permission ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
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
            text = "Each switch opens Android's own question. Say yes there and you land right back here. Changed your mind? Settings, any time.",
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
            EinkSecondaryButton(text = "Not Now", onClick = onNotNow, modifier = Modifier.weight(0.4f))
            ActionButton(text = "Done", onClick = onDone, modifier = Modifier.weight(0.6f))
        }
    }
}
