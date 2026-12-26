package com.boox.day.ui.dialogs

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.diagnostics.Log

@Composable
fun PdfImportChoiceDialog(
    uri: Uri,
    onCopy: (Uri) -> Unit,
    onObserve: (Uri) -> Unit,
    onDismiss: () -> Unit
) {
    val pathLength = remember(uri) { uri.path?.length ?: 0 }
    Log.d("PdfImportChoiceDialog", "Path Length: $pathLength")
    val pathTooLong = pathLength > 100

    ShowConfirmationDialog(
        title = uiText(R.string.dialog_import_pdf_background),
        content = {
            Column {
                Text(
                    text = uiText(R.string.dialog_do_you_want_to_copy_or_observe_the),
                    fontWeight = FontWeight.Bold,
                    fontSize = EInkTheme.PopupOverlay.titleFontSize,
                    color = EInkTheme.PopupOverlay.titleColor
                )
                Spacer(modifier = Modifier.height(12.dp))

                // --- Observe Option ---
                Text(
                    text = uiText(R.string.label_observe),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Colors.primary
                )
                Text(
                    text = uiText(R.string.dialog_the_app_will_link_to_the_original_file),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary
                )
                // Add a warning if the file path is too long
                if (pathTooLong) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = uiText(R.string.dialog_warning_the_file_path_is_very_long_characters, pathLength),
                        color = MaterialTheme.colors.error, // Use theme's error color for emphasis
                        fontWeight = FontWeight.Bold,
                        fontSize = EInkTheme.Typography.bodyLarge
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // --- Copy Option ---
                Text(
                    text = uiText(R.string.label_copy_2),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Colors.primary
                )
                Text(
                    text = uiText(R.string.dialog_the_app_will_make_its_own_copy_of),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary
                )
            }
        },
        onConfirm = { onCopy(uri) },
        onCancel = { onObserve(uri) },
        onDismiss = { onDismiss() },
        confirmButtonText = uiText(R.string.label_copy),
        cancelButtonText = uiText(R.string.label_observe_2)
    )
}