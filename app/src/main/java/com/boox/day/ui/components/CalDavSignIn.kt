package com.boox.day.ui.components

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.model.AccountType
import com.boox.day.data.model.ConnectedAccount
import com.boox.day.data.model.ProviderId
import com.boox.day.data.model.serviceName
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * CalDAV accounts in Calendar Accounts (plan stage 3, step 3.6, Nov 2026; owner decisions 58-59,
 * pictures approved 2 Nov 2026): the "iCloud & more" tab's add buttons, the sign-in form, the Trust
 * This Server question and the CalDAV mark. Stateless content; CalDavSignInPopup draws the popup
 * and does the signing in.
 */

/** The words on the third tab of Calendar Accounts (owner decisions 58 and 3.6's 1A: words only). */
internal val CALDAV_TAB_LABEL: String get() = uiText(R.string.label_icloud_more)

/**
 * The CalDAV mark on accounts, the events filter and events (owner's choice 2A): a calendar with a
 * small globe, a calendar on a server. Never a service's own logo (Apple doesn't allow its logo in
 * other apps, and one mark covers every server). [background] fills behind the globe.
 */
@Composable
fun CalDavMark(size: Dp, tint: Color = EInkTheme.Colors.primary, background: Color = Color.White) {
    Box(Modifier.size(size)) {
        Icon(Icons.Outlined.CalendarMonth, contentDescription = null, tint = tint, modifier = Modifier.size(size))
        Box(
            Modifier
                .size(size * 0.55f)
                .align(Alignment.BottomEnd)
                .offset(x = size * 0.08f, y = size * 0.08f)
                .background(background, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Filled.Public, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.48f))
        }
    }
}

/** The third tab's face. */
@Composable
internal fun CalDavTabLabel(selected: Boolean) {
    Text(
        text = CALDAV_TAB_LABEL,
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = if (selected) EInkTheme.Colors.white else EInkTheme.Colors.primary,
        maxLines = 1
    )
}

// ── Tab content ──

/** One add button on the tab (owner decision 59): what it adds and a line under it. */
internal data class CalDavChoice(val type: AccountType, val label: String, val detail: String)

internal val calDavChoices = listOf(
    CalDavChoice(AccountType.CALDAV_ICLOUD, uiText(R.string.planner_add_icloud_account), uiText(R.string.label_apple_calendars)),
    CalDavChoice(AccountType.CALDAV_FASTMAIL, uiText(R.string.planner_add_fastmail_account), uiText(R.string.label_fastmail_calendars)),
    CalDavChoice(AccountType.CALDAV_NEXTCLOUD, uiText(R.string.planner_add_nextcloud_account), uiText(R.string.planner_your_nextcloud_server)),
    CalDavChoice(AccountType.CALDAV_OTHER, uiText(R.string.planner_add_other_account), uiText(R.string.planner_any_caldav_server_https))
)

internal val CALDAV_EMPTY_MESSAGE: String get() = uiText(R.string.planner_no_icloud_or_other_calendars_connected_nadd_an)

@Composable
internal fun CalDavEmptyMessage() {
    Box(Modifier.fillMaxWidth().padding(EInkTheme.Global.padding), contentAlignment = Alignment.Center) {
        Text(CALDAV_EMPTY_MESSAGE, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.gray, textAlign = TextAlign.Center)
    }
}

/** Two rows of two, styled like the Google and Outlook add buttons. Always on: any number of accounts. */
@Composable
internal fun CalDavAddButtons(enabled: Boolean = true, onAdd: (AccountType) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
        calDavChoices.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
                pair.forEach { choice ->
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        OutlinedButton(
                            onClick = { onAdd(choice.type) },
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().height(EInkTheme.Global.touchTarget),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = EInkTheme.Colors.primary,
                                disabledContentColor = EInkTheme.Colors.gray
                            ),
                            border = BorderStroke(EInkTheme.Global.borderWidth, if (enabled) EInkTheme.Colors.primary else EInkTheme.Colors.gray),
                            shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(EInkTheme.Global.spacingSmall))
                            Text(choice.label, fontSize = EInkTheme.Typography.bodySmall, maxLines = 1)
                        }
                        Text(choice.detail, fontSize = 11.sp, color = EInkTheme.Colors.gray, maxLines = 1, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
        }
    }
}

// ── Sign-in form ──

/** The form's words for each kind of account (help steps checked against Apple's, Fastmail's and Nextcloud's help, Nov 2026). */
internal data class CalDavFormText(
    val title: String,
    val askAddress: Boolean,
    val addressHint: String,
    val nameLabel: String,
    val nameHint: String,
    val passwordLabel: String,
    val howTitle: String,
    val steps: List<String>
)

internal fun calDavFormText(type: AccountType): CalDavFormText = when (type) {
    AccountType.CALDAV_ICLOUD -> CalDavFormText(
        title = uiText(R.string.planner_add_icloud_account),
        askAddress = false, addressHint = "",
        nameLabel = uiText(R.string.planner_apple_account_email), nameHint = "name@icloud.com",
        passwordLabel = uiText(R.string.planner_app_specific_password),
        howTitle = uiText(R.string.planner_icloud_needs_an_app_specific_password_not_your),
        steps = listOf(
            uiText(R.string.planner_on_a_phone_or_computer_sign_in_at),
            uiText(R.string.planner_sign_in_and_security_app_specific_passwords),
            uiText(R.string.planner_make_one_named_booxday_and_type_it_here)
        )
    )
    AccountType.CALDAV_FASTMAIL -> CalDavFormText(
        title = uiText(R.string.planner_add_fastmail_account),
        askAddress = false, addressHint = "",
        nameLabel = uiText(R.string.label_fastmail_email), nameHint = "name@fastmail.com",
        passwordLabel = uiText(R.string.label_app_password),
        howTitle = uiText(R.string.planner_fastmail_needs_an_app_password_not_your_usual),
        steps = listOf(
            uiText(R.string.planner_sign_in_at_fastmail_com),
            uiText(R.string.planner_settings_privacy_security_app_passwords),
            uiText(R.string.planner_make_one_with_access_to_calendars_caldav_and)
        )
    )
    AccountType.CALDAV_NEXTCLOUD -> CalDavFormText(
        title = uiText(R.string.planner_add_nextcloud_account),
        askAddress = true, addressHint = "cloud.example.com",
        nameLabel = uiText(R.string.label_user_name), nameHint = "",
        passwordLabel = uiText(R.string.label_app_password),
        howTitle = uiText(R.string.planner_use_an_app_password_not_your_usual_password),
        steps = listOf(
            uiText(R.string.planner_in_nextcloud_your_picture_settings_security),
            uiText(R.string.planner_devices_sessions_type_booxday_then_create_new_app),
            uiText(R.string.planner_type_it_here)
        )
    )
    else -> CalDavFormText(
        title = uiText(R.string.planner_add_a_calendar_server),
        askAddress = true, addressHint = "dav.example.com",
        nameLabel = uiText(R.string.label_user_name), nameHint = "",
        passwordLabel = uiText(R.string.label_password),
        howTitle = uiText(R.string.planner_any_server_with_caldav_over_https_for_example),
        steps = emptyList()
    )
}

internal val CALDAV_PASSWORD_NOTE: String get() = uiText(R.string.planner_your_password_stays_on_this_tablet_encrypted_and)

internal data class CalDavSignInState(
    val type: AccountType,
    val address: String = "",
    val name: String = "",
    val password: String = "",
    val showPassword: Boolean = false,
    val connecting: Boolean = false,
    /** What went wrong, in plain words (bold above the buttons). */
    val message: String? = null,
    /** Signing in again to an account whose password the server refused: the account can't change. */
    val again: Boolean = false
) {
    val ready: Boolean
        get() = password.isNotBlank() && name.isNotBlank() && (!calDavFormText(type).askAddress || address.isNotBlank())

    companion object {
        /** The form for signing in again (Re-auth): the account's server and name, a new password. */
        fun again(account: ConnectedAccount) = CalDavSignInState(
            type = account.accountType,
            address = account.serverUrl,
            name = account.email,
            again = true
        )
    }
}

/** The sign-in form: fields, how to get the password, the privacy note, Cancel / Connect. */
@Composable
internal fun CalDavSignInContent(
    state: CalDavSignInState,
    onAddress: (String) -> Unit = {},
    onName: (String) -> Unit = {},
    onPassword: (String) -> Unit = {},
    onShowPassword: () -> Unit = {},
    onPaste: () -> Unit = {},
    onCancel: () -> Unit = {},
    onConnect: () -> Unit = {}
) {
    val text = calDavFormText(state.type)
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
        Text(
            // The service, or the server for Other ("Sign In to dav.example.com Again"), as on the account row
            text = if (state.again) uiText(R.string.planner_sign_in_to_again, serviceName(ProviderId.CALDAV, state.type, state.address)) else text.title,
            fontSize = EInkTheme.PopupOverlay.titleFontSize,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.PopupOverlay.titleColor
        )
        if (text.askAddress) {
            FormField(uiText(R.string.label_server_address), state.address, text.addressHint, onAddress, enabled = !state.again && !state.connecting)
        }
        FormField(
            text.nameLabel, state.name, text.nameHint, onName,
            enabled = !state.again && !state.connecting, keyboard = KeyboardType.Email
        )
        FormField(
            text.passwordLabel, state.password, "", onPassword,
            enabled = !state.connecting, password = !state.showPassword, keyboard = KeyboardType.Password
        ) {
            SmallSquareButton(Icons.Default.ContentPaste, uiText(R.string.label_paste), onPaste)
            SmallSquareButton(
                if (state.showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                if (state.showPassword) uiText(R.string.label_hide_password) else uiText(R.string.label_show_password),
                onShowPassword
            )
        }
        HowToBox(text)
        Text(CALDAV_PASSWORD_NOTE, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
        state.message?.let {
            Text(it, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
        }
        if (!state.ready && !state.connecting) {
            // Why Connect can't be used yet, naming the fields still empty ("Add the app password to connect.")
            val missing = listOfNotNull(
                uiText(R.string.label_server_address_2).takeIf { text.askAddress && state.address.isBlank() },
                text.nameLabel.lowercaseFirst().takeIf { state.name.isBlank() },
                text.passwordLabel.lowercaseFirst().takeIf { state.password.isBlank() }
            )
            if (missing.isNotEmpty()) {
                val words = if (missing.size == 1) missing[0]
                else missing.dropLast(1).joinToString(", ") + uiText(R.string.label_and) + missing.last()
                DisabledReason(uiText(R.string.planner_add_the_to_connect, words), Modifier.padding(top = EInkTheme.Global.spacingSmall))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = EInkTheme.Global.spacingSmall)) {
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onCancel, modifier = Modifier.weight(0.4f))
            Spacer(Modifier.weight(0.2f))
            EinkPrimaryButton(
                text = if (state.connecting) uiText(R.string.label_connecting) else uiText(R.string.label_connect),
                enabled = state.ready && !state.connecting,
                onClick = onConnect,
                modifier = Modifier.weight(0.4f)
            )
        }
    }
}

@Composable
private fun FormField(
    label: String,
    value: String,
    hint: String,
    onChange: (String) -> Unit,
    enabled: Boolean = true,
    password: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Uri,
    trailing: (@Composable () -> Unit)? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = EInkTheme.TextField.labelFontSize, fontWeight = FontWeight.Medium, color = EInkTheme.TextField.labelColor)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(EInkTheme.Global.touchTarget)
                    .border(1.dp, if (enabled) EInkTheme.Colors.darkGray else EInkTheme.Colors.lightGray)
                    .background(EInkTheme.Colors.white)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = onChange,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    textStyle = TextStyle(
                        fontSize = EInkTheme.Typography.bodyMedium,
                        color = if (enabled) EInkTheme.Colors.primary else EInkTheme.Colors.darkGray
                    ),
                    singleLine = true,
                    visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
                    decorationBox = { inner ->
                        if (value.isEmpty() && hint.isNotEmpty()) {
                            Text(hint, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.gray)
                        }
                        inner()
                    }
                )
            }
            trailing?.invoke()
        }
    }
}

@Composable
private fun SmallSquareButton(icon: ImageVector, description: String, onClick: () -> Unit) {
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

/** How to get the password: a light box with numbered steps. */
@Composable
private fun HowToBox(text: CalDavFormText) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(EInkTheme.Colors.offWhite, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .padding(EInkTheme.Global.paddingMedium),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text.howTitle, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Medium, color = EInkTheme.Colors.primary)
        text.steps.forEachIndexed { i, step ->
            Row {
                Text("${i + 1}. ", fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
                Text(step, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
            }
        }
    }
}

// ── Trust This Server (owner decision 5) ──

/**
 * A server whose certificate Android can't check (a home server's own). Plain words first; the
 * fingerprint, which only matters to someone comparing it with the server's, is folded away
 * (owner, 2 Nov 2026: hide the technical part). [changed]: it was trusted before and the
 * certificate is now another one.
 */
@Composable
internal fun TrustServerContent(
    host: String,
    issuedTo: String,
    sha256: String,
    changed: Boolean = false,
    showDetails: Boolean = false,
    onToggleDetails: () -> Unit = {},
    onCancel: () -> Unit = {},
    onTrust: () -> Unit = {}
) {
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
        Text(
            text = if (changed) uiText(R.string.planner_server_certificate_changed) else uiText(R.string.planner_trust_this_server),
            fontSize = EInkTheme.PopupOverlay.titleFontSize,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.PopupOverlay.titleColor
        )
        Text(
            text = if (changed) {
                uiText(R.string.planner_now_shows_a_different_security_certificate_from_the, host) +
                    uiText(R.string.planner_it_on_your_server_don_t_trust_it)
            } else {
                uiText(R.string.planner_uses_its_own_security_certificate_which_android_can, host) +
                    uiText(R.string.planner_server_trust_it_only_if_it_s_your)
            },
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary
        )
        Row(
            modifier = Modifier.heightIn(min = EInkTheme.Global.touchTarget).noRippleClickable { onToggleDetails() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                if (showDetails) uiText(R.string.planner_hide_certificate_details) else uiText(R.string.planner_show_certificate_details),
                fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray
            )
            Icon(
                if (showDetails) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null, tint = EInkTheme.Colors.darkGray, modifier = Modifier.size(18.dp)
            )
        }
        if (showDetails) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, EInkTheme.Colors.lightGray, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                    .padding(EInkTheme.Global.paddingMedium),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(uiText(R.string.label_issued_to, issuedTo), fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
                Text(uiText(R.string.planner_fingerprint_sha_256_to_compare_with_your_server), fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
                fingerprintLines(sha256).forEach {
                    Text(it, fontSize = EInkTheme.Typography.bodySmall, fontFamily = FontFamily.Monospace, color = EInkTheme.Colors.primary)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = EInkTheme.Global.spacingSmall)) {
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onCancel, modifier = Modifier.weight(0.4f))
            Spacer(Modifier.weight(0.15f))
            EinkPrimaryButton(text = uiText(R.string.planner_trust_this_server_2), onClick = onTrust, modifier = Modifier.weight(0.45f))
        }
    }
}

/** "AB:CD:…" (32 pairs) as two lines of 16. */
internal fun fingerprintLines(sha256: String): List<String> =
    sha256.split(':').chunked(16).map { it.joinToString(":") }

/** "App password" → "app password"; a name that starts with a brand ("Apple Account email") stays. */
private fun String.lowercaseFirst(): String =
    if (substringBefore(' ') in setOf("Apple", "Fastmail")) this else replaceFirstChar { it.lowercase() }
