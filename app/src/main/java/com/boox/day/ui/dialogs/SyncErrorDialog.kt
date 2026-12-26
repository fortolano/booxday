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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.components.ScrollableWithIndicator
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.sync.SyncErrorType
import com.boox.day.sync.SyncResult
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.theme.EInkTheme
import androidx.compose.foundation.layout.Spacer

/**
 * Dialog for displaying detailed sync error information.
 * Shows error type, message, and appropriate recovery actions.
 *
 * E-Ink optimized: Uses Popup instead of Dialog, clear iconography.
 */
@Composable
fun SyncErrorDialog(
    syncResult: SyncResult.Error,
    onRetry: (() -> Unit)? = null,
    onSignIn: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val errorInfo = getErrorInfo(syncResult.errorType)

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
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.ModernDialog.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header with icon
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = errorInfo.icon,
                        contentDescription = null,
                        tint = EInkTheme.ModernDialog.titleColor,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = errorInfo.title,
                        fontSize = EInkTheme.ModernDialog.titleFontSize,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.ModernDialog.titleColor
                    )
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                Divider(
                    color = EInkTheme.Divider.color,
                    thickness = EInkTheme.Divider.thickness
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Error message - E-Ink: use ScrollableWithIndicator for scroll feedback
                ScrollableWithIndicator(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = syncResult.message,
                            fontSize = EInkTheme.Typography.bodyLarge,
                            color = EInkTheme.Colors.primary
                        )

                        // Helpful description
                        Text(
                            text = errorInfo.description,
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.darkGray
                        )

                        // Suggestion
                        if (errorInfo.suggestion.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = uiText(R.string.label_suggestion_2),
                                fontSize = EInkTheme.Typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = EInkTheme.Colors.primary
                            )
                            Text(
                                text = errorInfo.suggestion,
                                fontSize = EInkTheme.Typography.bodyMedium,
                                color = EInkTheme.Colors.darkGray
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                // Action buttons - 40% / 20% / 40% layout
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_close),
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.4f)
                    )

                    Spacer(modifier = Modifier.weight(0.2f))

                    // Show appropriate action button based on error type
                    when {
                        syncResult.errorType == SyncErrorType.AUTHENTICATION && onSignIn != null -> {
                            ActionButton(
                                text = uiText(R.string.label_sign_in_2),
                                onClick = {
                                    onSignIn()
                                    onDismiss()
                                },
                                modifier = Modifier.weight(0.4f)
                            )
                        }
                        syncResult.isRecoverable && onRetry != null -> {
                            ActionButton(
                                text = uiText(R.string.label_retry),
                                onClick = {
                                    onRetry()
                                    onDismiss()
                                },
                                modifier = Modifier.weight(0.4f)
                            )
                        }
                        else -> {
                            Spacer(modifier = Modifier.weight(0.4f))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Dialog for showing partial sync results.
 * Lists which operations succeeded and failed.
 */
@Composable
fun PartialSyncResultDialog(
    result: SyncResult.PartialSuccess,
    onRetryFailed: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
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
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.ModernDialog.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = EInkTheme.ModernDialog.titleColor,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = uiText(R.string.label_partial_sync),
                        fontSize = EInkTheme.ModernDialog.titleFontSize,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.ModernDialog.titleColor
                    )
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                Divider(
                    color = EInkTheme.Divider.color,
                    thickness = EInkTheme.Divider.thickness
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Results summary
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Success count
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = uiText(R.string.label_synced_successfully),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.primary
                        )
                        Text(
                            text = "${result.successCount}",
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )
                    }

                    // Failure count
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = uiText(R.string.label_failed_2),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            color = EInkTheme.Colors.primary
                        )
                        Text(
                            text = "${result.failureCount}",
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )
                    }

                    // Error details
                    if (result.errors.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = uiText(R.string.label_errors),
                            fontSize = EInkTheme.Typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(EInkTheme.Colors.offWhite, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
                                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.borderStrong, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
                                .padding(8.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            result.errors.take(5).forEach { error ->
                                Text(
                                    text = "• $error",
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    color = EInkTheme.Colors.darkGray
                                )
                            }
                            if (result.errors.size > 5) {
                                Text(
                                    text = uiText(R.string.label_and_more_2, result.errors.size - 5),
                                    fontSize = EInkTheme.Typography.bodySmall,
                                    color = EInkTheme.Colors.gray
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                // Action buttons - 40% / 20% / 40% layout
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_close),
                        onClick = onDismiss,
                        modifier = Modifier.weight(0.4f)
                    )

                    Spacer(modifier = Modifier.weight(0.2f))

                    if (onRetryFailed != null && result.failureCount > 0) {
                        ActionButton(
                            text = uiText(R.string.label_retry_failed),
                            onClick = {
                                onRetryFailed()
                                onDismiss()
                            },
                            modifier = Modifier.weight(0.4f)
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(0.4f))
                    }
                }
            }
        }
    }
}

/**
 * Simple offline notification dialog.
 */
@Composable
fun OfflineModeDialog(
    pendingChanges: Int,
    onDismiss: () -> Unit
) {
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
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.ModernDialog.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CloudOff,
                        contentDescription = null,
                        tint = EInkTheme.ModernDialog.titleColor,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = uiText(R.string.label_offline_mode),
                        fontSize = EInkTheme.ModernDialog.titleFontSize,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.ModernDialog.titleColor
                    )
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                Text(
                    text = uiText(R.string.dialog_you_re_currently_offline_your_changes_are_saved),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary
                )

                if (pendingChanges > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = uiText(R.string.dialog_change_s_pending_sync, pendingChanges),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                }

                Spacer(modifier = Modifier.height(EInkTheme.ModernDialog.contentSpacing))

                ActionButton(
                    text = uiText(R.string.label_close),
                    onClick = onDismiss
                )
            }
        }
    }
}

// =============================================================================
// Helper Functions
// =============================================================================

private data class ErrorInfo(
    val icon: ImageVector,
    val title: String,
    val description: String,
    val suggestion: String
)

private fun getErrorInfo(errorType: SyncErrorType): ErrorInfo {
    return when (errorType) {
        SyncErrorType.NETWORK -> ErrorInfo(
            icon = Icons.Filled.CloudOff,
            title = uiText(R.string.label_network_error_4),
            description = uiText(R.string.dialog_unable_to_connect_to_your_calendar_service_please),
            suggestion = uiText(R.string.dialog_make_sure_you_have_a_stable_internet_connection)
        )
        SyncErrorType.AUTHENTICATION -> ErrorInfo(
            icon = Icons.Filled.Lock,
            title = uiText(R.string.label_authentication_required),
            description = uiText(R.string.dialog_your_calendar_sign_in_has_expired_or_is),
            suggestion = uiText(R.string.dialog_please_sign_in_again_to_continue_syncing)
        )
        SyncErrorType.PERMISSION -> ErrorInfo(
            icon = Icons.Filled.Lock,
            title = uiText(R.string.label_permission_denied_3),
            description = uiText(R.string.dialog_you_don_t_have_permission_to_access_this),
            suggestion = uiText(R.string.dialog_check_your_calendar_sharing_settings_or_select_a)
        )
        SyncErrorType.QUOTA -> ErrorInfo(
            icon = Icons.Filled.Speed,
            title = uiText(R.string.dialog_rate_limit_exceeded),
            description = uiText(R.string.dialog_too_many_requests_to_the_calendar_service_please),
            suggestion = uiText(R.string.dialog_wait_a_few_minutes_and_try_syncing_again)
        )
        SyncErrorType.CONFLICT -> ErrorInfo(
            icon = Icons.Filled.Warning,
            title = uiText(R.string.label_sync_conflict),
            description = uiText(R.string.dialog_this_event_was_modified_both_locally_and_on_2),
            suggestion = uiText(R.string.dialog_review_the_changes_and_choose_which_version_to)
        )
        SyncErrorType.SERVER -> ErrorInfo(
            icon = Icons.Filled.Error,
            title = uiText(R.string.label_server_error_2),
            description = uiText(R.string.dialog_the_calendar_service_is_temporarily_unavailable),
            suggestion = uiText(R.string.dialog_try_again_later_if_the_problem_persists_check)
        )
        SyncErrorType.CLIENT -> ErrorInfo(
            icon = Icons.Filled.Error,
            title = uiText(R.string.label_invalid_data),
            description = uiText(R.string.dialog_the_event_data_is_invalid_and_cannot_be),
            suggestion = uiText(R.string.dialog_check_the_event_details_and_make_sure_all)
        )
        SyncErrorType.NOT_FOUND -> ErrorInfo(
            icon = Icons.Filled.Error,
            title = uiText(R.string.label_calendar_removed),
            description = uiText(R.string.dialog_one_of_your_selected_calendars_no_longer_exists),
            suggestion = uiText(R.string.dialog_refresh_your_calendar_list_or_re_enable_the)
        )
        SyncErrorType.UNKNOWN -> ErrorInfo(
            icon = Icons.Filled.Error,
            title = uiText(R.string.label_sync_error_2),
            description = uiText(R.string.dialog_an_unexpected_error_occurred_during_sync),
            suggestion = uiText(R.string.dialog_try_again_if_the_problem_persists_check_the)
        )
    }
}
