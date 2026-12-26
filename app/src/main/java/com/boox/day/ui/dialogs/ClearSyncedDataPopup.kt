package com.boox.day.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * Decision options for when all cloud accounts are removed.
 */
enum class ClearSyncedDataChoice {
    /** Clear all synced events and return to Standalone mode */
    CLEAR_AND_STANDALONE,
    /** Keep synced events (read-only) and stay in Hybrid mode */
    KEEP_AND_HYBRID,
    /** Cancel the operation */
    CANCEL
}

/**
 * Popup shown when the last cloud calendar account is disconnected.
 * Asks user whether to clear synced data and return to Standalone mode,
 * or keep data (read-only) and stay in Hybrid mode.
 *
 * E-Ink optimized:
 * - Uses Popup instead of Dialog (no scrim flicker)
 * - No ripple effects
 * - High contrast black/white styling
 * - Descriptive options with icons
 *
 * @param syncedEventCount Number of synced events that would be affected
 * @param onChoice Callback with user's decision
 */
@Composable
fun ClearSyncedDataPopup(
    syncedEventCount: Int = 0,
    onChoice: (ClearSyncedDataChoice) -> Unit
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = { onChoice(ClearSyncedDataChoice.CANCEL) },
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .width(340.dp)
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
                    text = uiText(R.string.dialog_all_accounts_disconnected),
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

                // Subtitle with event count
                Text(
                    text = if (syncedEventCount > 0) {
                        uiText(R.string.dialog_you_have_synced_event_from_cloud_calendars, syncedEventCount, if (syncedEventCount > 1) "s" else "")
                    } else {
                        uiText(R.string.dialog_you_have_synced_events_from_cloud_calendars)
                    },
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

                Text(
                    text = uiText(R.string.dialog_what_would_you_like_to_do),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.primary
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                // Option 1: Clear events & return to Standalone
                OptionCard(
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = null,
                            tint = EInkTheme.Colors.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    },
                    title = uiText(R.string.dialog_clear_events_go_standalone),
                    description = uiText(R.string.dialog_removes_all_synced_events_and_returns_to_standalone),
                    onClick = { onChoice(ClearSyncedDataChoice.CLEAR_AND_STANDALONE) }
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacing))

                // Option 2: Keep events & stay in Hybrid
                OptionCard(
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.calendar_today_40px),
                            contentDescription = null,
                            tint = EInkTheme.Colors.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    },
                    title = uiText(R.string.dialog_keep_events_stay_in_hybrid),
                    description = uiText(R.string.dialog_synced_events_remain_visible_read_only_you_can),
                    onClick = { onChoice(ClearSyncedDataChoice.KEEP_AND_HYBRID) }
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                // Cancel button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(EInkTheme.Global.touchTarget)
                        .border(
                            EInkTheme.Global.borderWidth,
                            EInkTheme.Colors.darkGray,
                            RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        )
                        .noRippleClickable(onClick = { onChoice(ClearSyncedDataChoice.CANCEL) }),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_cancel),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.primary
                    )
                }
            }
        }
    }
}

/**
 * Individual option card with icon, title, and description.
 * E-Ink optimized with high contrast and clear tap targets.
 */
@Composable
private fun OptionCard(
    icon: @Composable () -> Unit,
    title: String,
    description: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                EInkTheme.Global.borderWidth,
                EInkTheme.Colors.lightGray,
                RoundedCornerShape(EInkTheme.Global.cornerRadius)
            )
            .noRippleClickable(onClick = onClick)
            .padding(EInkTheme.Global.paddingMedium)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing),
            verticalAlignment = Alignment.Top
        ) {
            // Icon
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(
                        EInkTheme.Colors.offWhite,
                        RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                icon()
            }

            // Text content
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = title,
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary
                )
                Text(
                    text = description,
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray,
                    lineHeight = 16.sp
                )
            }
        }
    }
}
