package com.boox.day.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.api.OpenRouterConnect
import com.boox.day.api.OpenRouterKeyCheck
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.security.UserOpenRouterKey
import com.boox.day.ui.AiKeyGate
import com.boox.day.ui.dialogs.ActionButton
import com.boox.day.ui.dialogs.OpenRouterIntroPopup
import com.boox.day.ui.dialogs.OpenRouterKeySteps
import com.boox.day.ui.dialogs.OpenRouterLinks
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The OpenRouter key card in AI Settings (Oct 2026): every AI feature runs on the user's own
 * OpenRouter account, so there is no app key to fall back to.
 *
 * - No key: Connect OpenRouter (OpenRouter's sign-in for apps, [OpenRouterConnect]), which first
 *   explains OpenRouter ([OpenRouterIntroPopup]). "I already have a key" shows a paste field for a
 *   key or the return page's connection code, Paste and Show (44 dp), Save Key, and the steps to
 *   get a key by hand.
 * - Saved: whether AI is ready (credit or free models only, not checked yet, AI Features off),
 *   masked key, spending limit, Remove Key (which says the key stays on OpenRouter) and Replace Key.
 *
 * Save Key first asks OpenRouter whether the key works ([OpenRouterKeyCheck], no tokens used);
 * a rejected key is not saved, and a key that could not be checked (offline) is saved anyway.
 * The key itself lives in encrypted storage ([UserOpenRouterKey]), never in the settings JSON.
 */
@Composable
fun ApiKeySettingsCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val savedKey = UserOpenRouterKey.value
    val connectStatus = OpenRouterConnect.status
    var replacing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var startingConnect by remember { mutableStateOf(false) }
    var showIntro by remember { mutableStateOf(false) }
    // The paste field and the steps by hand, behind "I already have a key" (Oct 2026); open at once
    // when the key popup's "I already have a key" (or a missing browser) brought the user here
    var manualEntry by remember { mutableStateOf(AiKeyGate.consumePasteRequest()) }
    var confirmingRemove by remember { mutableStateOf(false) }
    // What OpenRouter last said about the saved key (null = not checked yet in this popup)
    var lastCheck by remember { mutableStateOf<OpenRouterKeyCheck.Result?>(null) }
    var entryMessage by remember { mutableStateOf<String?>(null) }

    // Saved key: ask OpenRouter once when the card opens (status and spending limit). A key saved
    // by Connect OpenRouter while the card is open shows here too.
    LaunchedEffect(savedKey) {
        replacing = false
        lastCheck = null
        lastCheck = if (savedKey.isNullOrBlank()) null else OpenRouterKeyCheck.check(savedKey)
    }

    fun startConnect() {
        if (startingConnect) return
        startingConnect = true
        entryMessage = null
        scope.launch {
            OpenRouterLinks.connect(context)
            startingConnect = false
        }
    }

    fun retryConnect() {
        if (startingConnect) return
        startingConnect = true
        scope.launch {
            OpenRouterConnect.retry(context)
            startingConnect = false
        }
    }

    fun saveKey() {
        val text = input.trim()
        if (text.isEmpty() || checking) return
        checking = true
        entryMessage = null
        scope.launch {
            // Oct 2026: the same field takes the connection code the return page shows when its
            // button can't open the app; anything else is checked as a key, as before
            if (!OpenRouterConnect.looksLikeKey(text) && OpenRouterConnect.hasPending(context)) {
                if (OpenRouterConnect.finishWithCode(context, text) is OpenRouterConnect.Status.Connected) {
                    input = ""
                    showKey = false
                }
                checking = false
                return@launch
            }
            val key = text
            val result = OpenRouterKeyCheck.check(key)
            if (result is OpenRouterKeyCheck.Result.Rejected) {
                entryMessage = if (OpenRouterConnect.looksLikeKey(key)) {
                    uiText(R.string.planner_openrouter_did_not_accept_this_key_check_that)
                } else {
                    // Not a key: most likely a connection code that expired or was already used
                    uiText(R.string.planner_that_isn_t_a_working_key_if_it)
                }
            } else {
                val saved = withContext(Dispatchers.IO) { UserOpenRouterKey.save(context, key) }
                if (saved) {
                    lastCheck = result
                    input = ""
                    showKey = false
                    replacing = false
                    entryMessage = null
                } else {
                    entryMessage = uiText(R.string.planner_this_tablet_s_encrypted_storage_isn_t_available)
                }
            }
            checking = false
        }
    }

    SettingCard(
        title = uiText(R.string.label_openrouter_key),
        description = uiText(R.string.planner_every_ai_feature_runs_on_your_own_openrouter),
        modifier = modifier
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
            if (!savedKey.isNullOrBlank() && !replacing) {
                // ── Saved key ──
                val check = lastCheck
                when {
                    check is OpenRouterKeyCheck.Result.Accepted && check.isFreeTier -> StatusLine(
                        Icons.Default.Check,
                        uiText(R.string.planner_connected_no_credit_yet_ai_uses_free_models) +
                            uiText(R.string.planner_search_indexing_starts_when_you_add_credit)
                    )
                    check is OpenRouterKeyCheck.Result.Accepted -> StatusLine(Icons.Default.Check, uiText(R.string.planner_connected_ai_is_ready))
                    check == OpenRouterKeyCheck.Result.Rejected -> StatusLine(Icons.Default.Info, uiText(R.string.planner_openrouter_did_not_accept_this_key_replace_it), bold = true)
                    check is OpenRouterKeyCheck.Result.Unreachable -> StatusLine(Icons.Default.Info, uiText(R.string.planner_connected_not_checked_yet_openrouter_couldn_t_be))
                    else -> StatusLine(Icons.Default.Info, uiText(R.string.planner_key_saved_checking_with_openrouter))
                }
                if (!GlobalAppSettings.current.aiEnabled) {
                    StatusLine(Icons.Default.Info, uiText(R.string.planner_ai_features_is_off_so_nothing_is_sent), bold = true)
                }
                if (check is OpenRouterKeyCheck.Result.Accepted && check.isFreeTier) {
                    OpenRouterLink(uiText(R.string.planner_add_credit_openrouter_ai_settings_credits)) {
                        OpenRouterLinks.open(context, OpenRouterLinks.CREDITS)
                    }
                }
                KeyBox {
                    Text(
                        text = maskKey(savedKey),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                if (check is OpenRouterKeyCheck.Result.Accepted && !check.isFreeTier) {
                    Text(
                        text = limitText(check),
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                if (confirmingRemove) {
                    Text(
                        text = uiText(R.string.planner_remove_the_key_from_this_tablet_ai_features) +
                            uiText(R.string.planner_the_key_stays_in_your_openrouter_account_delete),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = EInkTheme.Colors.primary
                    )
                    OpenRouterLink(uiText(R.string.planner_your_keys_openrouter_ai_settings_keys)) {
                        OpenRouterLinks.open(context, OpenRouterLinks.KEYS)
                    }
                    Row(modifier = Modifier.fillMaxWidth()) {
                        EinkSecondaryButton(
                            text = uiText(R.string.label_cancel),
                            onClick = { confirmingRemove = false },
                            modifier = Modifier.weight(0.4f)
                        )
                        Spacer(modifier = Modifier.weight(0.2f))
                        ActionButton(
                            text = uiText(R.string.label_remove_key),
                            onClick = {
                                confirmingRemove = false
                                scope.launch { withContext(Dispatchers.IO) { UserOpenRouterKey.save(context, null) } }
                            },
                            modifier = Modifier.weight(0.4f)
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                    ) {
                        EinkSecondaryButton(
                            text = uiText(R.string.label_remove_key),
                            onClick = { confirmingRemove = true },
                            modifier = Modifier.weight(1f)
                        )
                        EinkSecondaryButton(
                            text = uiText(R.string.label_replace_key),
                            onClick = {
                                replacing = true
                                manualEntry = true
                                input = ""
                                entryMessage = null
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            } else {
                // ── No key (or replacing it) ──
                when (connectStatus) {
                    OpenRouterConnect.Status.Connecting -> StatusLine(Icons.Default.Info, uiText(R.string.message_connecting_to_openrouter))
                    is OpenRouterConnect.Status.Failed -> StatusLine(Icons.Default.Info, connectStatus.message, bold = true)
                    else -> StatusLine(Icons.Default.Info, if (replacing) uiText(R.string.planner_connect_again_or_paste_the_new_key) else uiText(R.string.planner_no_key_saved))
                }

                // Oct 2026: OpenRouter's sign-in for apps, so nothing has to be copied on e-ink.
                // No spinner (e-ink): the label says it's working and taps wait
                val busy = startingConnect || connectStatus == OpenRouterConnect.Status.Connecting
                if (connectStatus is OpenRouterConnect.Status.Failed && connectStatus.canRetry && !busy) {
                    // Network or server trouble: the code is kept, Try Again finishes without the browser
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                    ) {
                        EinkSecondaryButton(
                            text = uiText(R.string.label_start_again),
                            onClick = { startConnect() },
                            modifier = Modifier.weight(0.4f)
                        )
                        ActionButton(
                            text = uiText(R.string.label_try_again),
                            onClick = { retryConnect() },
                            modifier = Modifier.weight(0.6f)
                        )
                    }
                } else {
                    ActionButton(
                        text = if (busy) uiText(R.string.label_connecting) else uiText(R.string.label_connect_openrouter),
                        onClick = { if (!busy) showIntro = true },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (showIntro) {
                    OpenRouterIntroPopup(
                        rejected = false,
                        onNotNow = { showIntro = false },
                        onContinue = {
                            showIntro = false
                            startConnect()
                        },
                        onHaveKey = null
                    )
                }
                if (!manualEntry) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = EInkTheme.Global.touchTarget)
                            .noRippleClickable { manualEntry = true },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = uiText(R.string.planner_i_already_have_a_key),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.primary,
                            textDecoration = TextDecoration.Underline
                        )
                    }
                }
            }
            if ((savedKey.isNullOrBlank() || replacing) && manualEntry) {
                Text(
                    text = uiText(R.string.planner_or_paste_a_key_or_connection_code),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                ) {
                    KeyBox(modifier = Modifier.weight(1f)) {
                        BasicTextField(
                            value = input,
                            onValueChange = {
                                input = it
                                entryMessage = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            textStyle = TextStyle(
                                fontSize = EInkTheme.Typography.bodyMedium,
                                color = EInkTheme.Colors.primary
                            ),
                            singleLine = true,
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            decorationBox = { innerTextField ->
                                if (input.isEmpty()) {
                                    Text(
                                        text = uiText(R.string.planner_sk_or_v1_or_a_code),
                                        fontSize = EInkTheme.Typography.bodyMedium,
                                        color = EInkTheme.Colors.gray
                                    )
                                }
                                innerTextField()
                            }
                        )
                    }
                    SquareIconButton(Icons.Default.ContentPaste, uiText(R.string.label_paste)) {
                        clipboardManager.getText()?.let { text ->
                            input = text.toString().trim()
                            entryMessage = null
                        }
                    }
                    SquareIconButton(
                        if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        if (showKey) uiText(R.string.label_hide_key) else uiText(R.string.label_show_key)
                    ) { showKey = !showKey }
                }
                entryMessage?.let {
                    Text(
                        text = it,
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                }
                // Connect OpenRouter is the main button now, so Save Key is the outlined one
                val saveLabel = if (checking) uiText(R.string.label_checking_2) else uiText(R.string.label_save_key)
                if (replacing) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        EinkSecondaryButton(
                            text = uiText(R.string.label_cancel),
                            onClick = {
                                replacing = false
                                manualEntry = false
                                input = ""
                                entryMessage = null
                            },
                            modifier = Modifier.weight(0.4f)
                        )
                        Spacer(modifier = Modifier.weight(0.2f))
                        EinkSecondaryButton(
                            text = saveLabel,
                            enabled = input.isNotBlank() && !checking,
                            onClick = { saveKey() },
                            modifier = Modifier.weight(0.4f)
                        )
                    }
                } else {
                    EinkSecondaryButton(
                        text = saveLabel,
                        enabled = input.isNotBlank() && !checking,
                        onClick = { saveKey() },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Divider(color = EInkTheme.Divider.subtleColor, thickness = EInkTheme.Divider.subtleThickness)
                Text(
                    text = uiText(R.string.planner_how_to_get_a_key_by_hand),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary
                )
                OpenRouterKeySteps(
                    context = context,
                    lastStepTitle = uiText(R.string.planner_paste_it_above),
                    lastStepDetail = uiText(R.string.planner_and_tap_save_key)
                )
            }
        }
    }
}

@Composable
private fun StatusLine(icon: ImageVector, text: String, bold: Boolean = false) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(20.dp))
        Text(
            text = text,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
            color = EInkTheme.Colors.primary
        )
    }
}

/** The key's text area: 44 dp tall, bordered. */
@Composable
private fun KeyBox(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(EInkTheme.Global.touchTarget)
            .border(1.dp, EInkTheme.Colors.darkGray)
            .background(EInkTheme.Colors.white)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        content()
    }
}

@Composable
private fun SquareIconButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(EInkTheme.Global.touchTarget)
            .border(1.dp, EInkTheme.Colors.lightGray, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .noRippleClickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = description, tint = EInkTheme.Colors.darkGray, modifier = Modifier.size(20.dp))
    }
}

/** "sk-or-v1-••••••••7f3a": enough to recognise the key, never the whole of it. */
private fun maskKey(key: String): String {
    val k = key.trim()
    if (k.length <= 13) return "••••••••"
    return k.take(9) + "••••••••" + k.takeLast(4)
}

/** A link that opens OpenRouter in the browser: 44 dp tall, underlined, with the open icon. */
@Composable
private fun OpenRouterLink(text: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = EInkTheme.Global.touchTarget)
            .noRippleClickable { onClick() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
    ) {
        Icon(
            imageVector = Icons.Default.OpenInNew,
            contentDescription = uiText(R.string.planner_open_in_browser),
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = text,
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary,
            textDecoration = TextDecoration.Underline
        )
    }
}

/** Spending limit of a key that has bought credit (the free-tier case has its own status line). */
private fun limitText(check: OpenRouterKeyCheck.Result.Accepted): String {
    fun dollars(v: Double) = "$" + String.format(Locale.US, "%.2f", v)
    return when {
        check.limit != null && check.limitRemaining != null ->
            uiText(R.string.planner_spending_limit_on_this_key_left_of, dollars(check.limitRemaining), dollars(check.limit))
        else -> uiText(R.string.planner_no_spending_limit_on_this_key)
    }
}
