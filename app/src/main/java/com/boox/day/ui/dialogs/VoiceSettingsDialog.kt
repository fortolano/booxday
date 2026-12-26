package com.boox.day.ui.dialogs

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.components.disabledButtonLook
import com.boox.day.ui.permissions.AskState
import com.boox.day.ui.permissions.rememberPermissionAsk
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.api.AiJob
import com.boox.day.api.ModelConfigProvider
import com.boox.day.data.datastore.VoiceTextMode
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * Voice-to-Text Settings Dialog
 *
 * Shown when user needs to configure voice input:
 * - First time use without Google Search app installed
 * - Via Settings menu for manual configuration
 *
 * Options:
 * 1. Google Speech Recognition (SpeechRecognizer) - free; the Google Search app, or Google's speech
 *    services that some BOOX tablets ship with. [hasGoogleSearchApp] = the tablet has either.
 * 2. AI on OpenRouter - the VOICE job's model (AI Models), on the user's own key; only without 1
 *    (TranscriptionService.voiceSource)
 */
@Composable
fun VoiceSettingsDialog(
    hasGoogleSearchApp: Boolean,
    currentMode: VoiceTextMode,
    onSelectMode: (VoiceTextMode) -> Unit,
    onInstallGoogleSearch: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    // Oct 2026: the microphone's state, which no screen showed; "Open Settings" once Android stopped asking
    val micAsk = rememberPermissionAsk(android.Manifest.permission.RECORD_AUDIO)
    val initialMode = if (hasGoogleSearchApp) VoiceTextMode.AUTO else currentMode
    var selectedMode by remember { mutableStateOf(initialMode) }

    // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                    .background(
                        EInkTheme.ModernDialog.background,
                        RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                    )
                    .border(
                        EInkTheme.ModernDialog.borderWidth,
                        EInkTheme.ModernDialog.borderColor,
                        RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                    )
                    .padding(EInkTheme.ModernDialog.padding),
                verticalArrangement = Arrangement.spacedBy(EInkTheme.ModernDialog.contentSpacing)
            ) {
                // Header: title only. Cancel at the bottom is the one way out (Dialog Rulebook Rule 4;
                // the header X went, 8 Dec 2026, owner's Palma 3 audit)
                Text(
                    text = uiText(R.string.dialog_voice_to_text_settings),
                    fontWeight = FontWeight.Bold,
                    fontSize = EInkTheme.ModernDialog.titleFontSize,
                    color = EInkTheme.ModernDialog.titleColor
                )

                // Explanatory header
                Text(
                    text = uiText(R.string.dialog_choose_your_voice_transcription_method),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )

                // Recommendation tip
                Text(
                    text = if (hasGoogleSearchApp)
                        uiText(R.string.dialog_this_tablet_has_google_s_speech_recognition_it)
                    else
                        uiText(R.string.dialog_tip_install_the_google_search_app_for_free),
                    fontSize = EInkTheme.Typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = EInkTheme.Colors.primary
                )

                // Microphone permission (both ways need it)
                Text(
                    text = when (micAsk.state) {
                        AskState.GRANTED -> uiText(R.string.label_microphone_allowed)
                        AskState.CAN_ASK -> uiText(R.string.dialog_microphone_booxday_asks_the_first_time_you_speak)
                        AskState.OPEN_SETTINGS -> uiText(R.string.dialog_microphone_off_for_booxday_in_android_settings_tap)
                    },
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = if (micAsk.state == AskState.OPEN_SETTINGS) FontWeight.Bold else FontWeight.Normal,
                    color = EInkTheme.Colors.primary,
                    modifier = if (micAsk.state == AskState.OPEN_SETTINGS) Modifier.noRippleClickable { micAsk.request() } else Modifier
                )

                // Option 1: Google Speech Recognition
                VoiceOptionCard(
                    title = uiText(R.string.guide_google_speech_recognition),
                    isSelected = selectedMode == VoiceTextMode.AUTO || selectedMode == VoiceTextMode.SPEECH_RECOGNIZER,
                    isAvailable = hasGoogleSearchApp,
                    statusText = if (hasGoogleSearchApp) uiText(R.string.dialog_ready_on_this_tablet) else uiText(R.string.dialog_needs_the_google_search_app),
                    descriptionText = uiText(R.string.dialog_free_no_key_or_openrouter_credit_needed_google),
                    showInstallButton = !hasGoogleSearchApp,
                    onSelect = {
                        if (hasGoogleSearchApp) {
                            selectedMode = VoiceTextMode.AUTO
                        }
                    },
                    onInstall = {
                        openGoogleSearchPlayStore(context)
                        onInstallGoogleSearch()
                    }
                )

                // Option 2: AI on OpenRouter, with the model the voice job uses now (Oct 2026: the
                // title said "Gemini 2.5 AI" whatever the AI Models card had)
                val voiceModel = ModelConfigProvider.modelInUse(AiJob.VOICE)
                val geminiStatusText = if (hasGoogleSearchApp) {
                    uiText(R.string.dialog_not_used_while_google_speech_is_ready_which)
                } else {
                    uiText(R.string.dialog_runs_on_your_own_openrouter_account)
                }
                val geminiDescriptionText = uiText(R.string.label_model, voiceModel.name) +
                    (if (voiceModel.isUserChoice) uiText(R.string.label_your_choice_3) else uiText(R.string.dialog_booxday_s_choice_2)) +
                    uiText(R.string.dialog_change_it_in_ai_settings_ai_models)
                VoiceOptionCard(
                    title = uiText(R.string.dialog_ai_on_openrouter),
                    isSelected = selectedMode == VoiceTextMode.GEMINI,
                    isAvailable = !hasGoogleSearchApp,
                    statusText = geminiStatusText,
                    descriptionText = geminiDescriptionText,
                    showInstallButton = false,
                    onSelect = { selectedMode = VoiceTextMode.GEMINI },
                    onInstall = {}
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Action buttons (40% / 20% / 40%)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Cancel button
                    Box(
                        modifier = Modifier
                            .weight(0.4f)
                            .height(EInkTheme.Button.height)
                            .border(
                                EInkTheme.Button.borderWidth,
                                EInkTheme.Button.borderColor,
                                RoundedCornerShape(EInkTheme.Global.cornerRadius)
                            )
                            .noRippleClickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.label_cancel),
                            fontSize = EInkTheme.Typography.button,
                            color = EInkTheme.Button.textColor
                        )
                    }

                    Spacer(modifier = Modifier.weight(0.2f))

                    // Save button
                    val canSave = hasGoogleSearchApp || selectedMode == VoiceTextMode.GEMINI
                    Box(
                        modifier = Modifier
                            .weight(0.4f)
                            .height(EInkTheme.Button.height)
                            .then(
                                if (canSave) Modifier
                                    .background(EInkTheme.Button.primaryBackground, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                                    .border(EInkTheme.Button.primaryBorderWidth, EInkTheme.Button.primaryBorderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                                // The app's disabled look (8 Dec 2026)
                                else Modifier.disabledButtonLook(EInkTheme.Global.cornerRadius)
                            )
                            .noRippleClickable(enabled = canSave) {
                                onSelectMode(selectedMode)
                                onDismiss()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = uiText(R.string.label_save),
                            fontSize = EInkTheme.Typography.button,
                            color = if (canSave) EInkTheme.Button.primaryTextColor
                            else EInkTheme.Button.disabledTextColor
                        )
                    }
                }
            }
        }
    }
}

/**
 * Individual voice option card with radio selection.
 */
@Composable
private fun VoiceOptionCard(
    title: String,
    isSelected: Boolean,
    isAvailable: Boolean,
    statusText: String,
    descriptionText: String,
    showInstallButton: Boolean,
    onSelect: () -> Unit,
    onInstall: () -> Unit
) {
    val borderColor = if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.lightGray
    val borderWidth = if (isSelected) 2.dp else EInkTheme.ModernDialog.OptionCard.borderWidth

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(borderWidth, borderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .background(
                EInkTheme.ModernDialog.OptionCard.background,
                RoundedCornerShape(EInkTheme.Global.cornerRadius)
            )
            .noRippleClickable {
                if (isAvailable) onSelect()
            }
            .padding(EInkTheme.ModernDialog.OptionRow.paddingHorizontal)
            .padding(vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Round radio indicator, drawn exactly like the app's other radio choices
            // (components/RadioOption, Preferences' Date Format). It was a square whose filled
            // centre looked like a stop button for a one-of-two choice (8 Dec 2026, owner's Palma 3
            // audit). RadioOption itself carries its own label and tap, so only its circle is used here.
            Box(
                modifier = Modifier
                    .size(EInkTheme.Checkbox.size)
                    .border(EInkTheme.Checkbox.borderWidth, EInkTheme.Checkbox.borderColor, CircleShape)
                    .padding(EInkTheme.Global.spacingSmall),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .size(EInkTheme.Global.paddingMedium)
                            .clip(CircleShape)
                            .background(EInkTheme.Checkbox.checkedBackground)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = EInkTheme.ModernDialog.OptionRow.fontSize,
                    fontWeight = FontWeight.Medium,
                    color = if (isAvailable) EInkTheme.ModernDialog.OptionRow.textColor
                    else EInkTheme.Colors.gray
                )

                Spacer(modifier = Modifier.height(4.dp))

                // Status row
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isAvailable) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = EInkTheme.Colors.primary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }
                    Text(
                        text = statusText,
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = if (isAvailable) EInkTheme.Colors.primary else EInkTheme.Colors.gray
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = descriptionText,
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.darkGray
                )
            }

            // Install button if needed
            if (showInstallButton) {
                Box(
                    modifier = Modifier
                        .height(EInkTheme.Global.touchTarget)
                        .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(4.dp))
                        .noRippleClickable { onInstall() }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = uiText(R.string.label_install),
                            modifier = Modifier.size(16.dp),
                            tint = EInkTheme.Colors.primary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = uiText(R.string.label_install),
                            fontSize = EInkTheme.Typography.bodySmall,
                            color = EInkTheme.Colors.primary
                        )
                    }
                }
            }
        }
    }
}

/**
 * Opens Google Play Store to the Google Search app page.
 */
fun openGoogleSearchPlayStore(context: Context) {
    val packageName = "com.google.android.googlequicksearchbox"
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName"))
        )
    } catch (e: ActivityNotFoundException) {
        context.startActivity(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
            )
        )
    }
}




