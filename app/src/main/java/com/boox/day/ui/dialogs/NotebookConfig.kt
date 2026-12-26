package com.boox.day.ui.dialogs

import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText


import android.text.format.DateFormat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import com.boox.day.ui.noRippleClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowCircleRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.net.toUri
import com.boox.day.R
import com.boox.day.TAG
import com.boox.day.data.db.BookRepository
import com.boox.day.data.model.BackgroundType
import com.boox.day.io.getLinkedFilesDir
import com.boox.day.ui.LocalSnackContext
import com.boox.day.ui.SnackConf
import com.boox.day.ui.components.BreadCrumb
import com.boox.day.ui.components.disabledButtonLook
import com.boox.day.ui.components.PagePreview
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.diagnostics.Log
import kotlinx.coroutines.launch

@ExperimentalComposeUiApi
@Composable
fun NotebookConfigDialog(bookId: String, onClose: () -> Unit) {
    val bookRepository = BookRepository(LocalContext.current)
    val book by bookRepository.getByIdLive(bookId).observeAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackManager = LocalSnackContext.current

    if (book == null) return

    var bookTitle by remember {
        mutableStateOf(book!!.title)
    }
    val formattedCreatedAt = remember { DateFormat.format(DisplayDates.pattern("dd MMM yyyy HH:mm"), book!!.createdAt) }
    val formattedUpdatedAt = remember { DateFormat.format(DisplayDates.pattern("dd MMM yyyy HH:mm"), book!!.updatedAt) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showBackgroundSelector by remember { mutableStateOf(false) }


    var bookFolder by remember { mutableStateOf(book?.parentFolderId) }


    if (showBackgroundSelector) {
        BackgroundSelector(
            initialPageBackgroundType = book!!.defaultBackgroundType,
            initialPageBackground = book!!.defaultBackground,
            isNotebookBgSelector = true,
            notebookId = book!!.id,
            onChange = { backgroundType, background ->
                if (background == null) {
                    if (book!!.defaultBackgroundType != backgroundType) {
                        val updatedBook = book!!.copy(
                            defaultBackgroundType = backgroundType
                        )
                        bookRepository.update(updatedBook)
                    }
                } else if (book!!.defaultBackgroundType != backgroundType || book!!.defaultBackground != background) {
                    val updatedBook = book!!.copy(
                        defaultBackgroundType = backgroundType,
                        defaultBackground = background
                    )
                    bookRepository.update(updatedBook)
                }
            }) {
            showBackgroundSelector = false
        }
    }
    // Confirmation Dialog for Deletion
    if (showDeleteDialog) {
        ShowSimpleConfirmationDialog(
            title = uiText(R.string.label_confirm_deletion),
            message = uiText(R.string.dialog_are_you_sure_you_want_to_delete, book!!.title),
            onConfirm = {
                bookRepository.delete(bookId)
                showDeleteDialog = false
                onClose()
            },
            onCancel = {
                showDeleteDialog = false
            },
            confirmButtonText = uiText(R.string.label_delete_book)
        )
        return
    }
    // Confirmation Dialog for Deletion
    if (showExportDialog) {
        ShowExportDialog(
            snackManager = snackManager,
            bookId = bookId,
            context = context,
            onConfirm = {
                showExportDialog = false
                onClose()
            },
            onCancel = {
                showExportDialog = false
            })
        return
    }
    // Folder Selection Dialog
    if (showMoveDialog) {

        ShowFolderSelectionDialog(
            book = book!!,
            notebookName = book!!.title,
            initialFolderId = book!!.parentFolderId,
            onCancel = { showMoveDialog = false },
            onConfirm = { selectedFolder ->
                showMoveDialog = false
                onClose()
                Log.i(TAG, "folder: $selectedFolder")
                val updatedBook = book!!.copy(parentFolderId = selectedFolder)
                bookFolder = selectedFolder
                scope.launch {
                    // be careful, not to cause race condition.
                    bookRepository.update(updatedBook)
                }
            })
    }

    // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = {
            onClose()
        },
        properties = PopupProperties(focusable = true)
    ) {
        val focusManager = LocalFocusManager.current

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.85f)
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.PopupOverlay.padding)
                    .padding(top = 8.dp, bottom = 0.dp)
            ) {
            // Header Section
            Row(Modifier.padding(bottom = 16.dp)) {
                Box(
                    modifier = Modifier
                        .size(200.dp, 250.dp)
                        .background(EInkTheme.Colors.gray),
                    contentAlignment = Alignment.Center
                ) {
                    val pageId = book!!.pageIds[0]
                    PagePreview(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(3f / 4f)
                            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius)), pageId
                    )
                }
                Spacer(Modifier.width(16.dp))
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {

                    /* -------------- Title Field -----------*/
                    Row {
                        Text(
                            text = stringResource(R.string.details_notebook_title),
                            fontWeight = FontWeight.Bold,
                            fontSize = EInkTheme.PopupOverlay.titleFontSize,
                            color = EInkTheme.PopupOverlay.titleColor
                        )
                        Spacer(Modifier.width(20.dp))
                        BasicTextField(
                            value = bookTitle,
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Light,
                                fontSize = EInkTheme.PopupOverlay.titleFontSize,
                                color = EInkTheme.Colors.primary
                            ),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text, imeAction = ImeAction.Done
                            ),
                            onValueChange = { bookTitle = it },
                            keyboardActions = KeyboardActions(onDone = {
                                focusManager.clearFocus()
                            }),
                            modifier = Modifier
                                .background(EInkTheme.Colors.offWhite)
                                .padding(10.dp, 0.dp)
                                .onFocusChanged { focusState ->
                                    if (!focusState.isFocused) {
                                        Log.i(TAG, "loose focus")
                                        if (book!!.title != bookTitle) {
                                            val updatedBook = book!!.copy(title = bookTitle)
                                            bookRepository.update(updatedBook)
                                        }
                                    }
                                }


                        )
                    }

                    /* -------------- Template selection -----------*/
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.details_notebook_default_background_template),
                        )
                        Spacer(modifier = Modifier.width(40.dp))
                        Button(
                            onClick = { showBackgroundSelector = !showBackgroundSelector },
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = Color(Color.White.toArgb()),
                                contentColor = Color.Black
                            ),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, Color.Black)
                        ) {
                            val typeName =
                                when (BackgroundType.fromKey(book?.defaultBackgroundType ?: "")) {
                                    BackgroundType.AutoPdf -> uiText(R.string.label_observe_pdf)
                                    BackgroundType.CoverImage -> uiText(R.string.label_cover_image)
                                    BackgroundType.Image -> uiText(R.string.label_image)
                                    BackgroundType.ImageRepeating -> uiText(R.string.label_repeating_image)
                                    BackgroundType.Native -> uiText(R.string.label_native)
                                    is BackgroundType.Pdf -> uiText(R.string.dialog_static_pdf_page)
                                }
                            Text(
                                text = typeName,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Default.ArrowCircleRight,
                                contentDescription = uiText(R.string.label_expand_selector),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    /* -------------- Linking to external files -----------*/


                    val defaultPath = getLinkedFilesDir().toUri().toString()
                    NotebookLinkRow(
                        isLinkedInit = book!!.linkedExternalUri != null,
                        linkedUriInit = book!!.linkedExternalUri,
                        defaultPath = defaultPath,
                        onLinkChanged = { newUri ->
                            val updated = book!!.copy(linkedExternalUri = newUri)
                            bookRepository.update(updated)
                        })

                    /* -------------- Other book info -----------*/
                    Text(stringResource(R.string.details_notebook_pages, book!!.pageIds.size))
                    Text(uiText(R.string.label_size_todo))
                    Row {
                        Text(stringResource(R.string.details_notebook_in_folder))
                        BreadCrumb(folderId = bookFolder, fontSize = 16) { }
                    }
                    Text(stringResource(R.string.details_notebook_created, formattedCreatedAt))
                    Text(stringResource(R.string.details_notebook_last_updated, formattedUpdatedAt))
                }
            }

            Spacer(Modifier.height(16.dp))

            // Grid Actions Section
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround
            ) {
                ActionButton(stringResource(R.string.details_notebook_buttons_delete)) {
                    showDeleteDialog = true
                }
                ActionButton(stringResource(R.string.details_notebook_buttons_move)) {
                    showMoveDialog = true
                }
                ActionButton(stringResource(R.string.details_notebook_buttons_export)) {
                    showExportDialog = true
                }
                ActionButton(stringResource(R.string.details_notebook_buttons_copy)) {
                    scope.launch {
                        snackManager.displaySnack(
                            SnackConf(text = uiText(R.string.label_not_implemented), duration = SnackConf.DURATION_STANDARD)
                        )
                    }
                }

            }
            }
        }
    }

}

/**
 * Primary action button for dialogs - DarkGray background with white text (ModernDialog style).
 * Optimized for e-ink displays with high contrast.
 *
 * @param text Button text
 * @param modifier Modifier for the button
 * @param enabled Whether the button is enabled (default: true)
 * @param isLoading Whether to show loading indicator instead of text (default: false)
 * @param onClick Callback when button is clicked
 */
@Composable
fun ActionButton(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    onClick: () -> Unit
) {
    // Not usable yet: white with a dashed dark-grey outline (owner, 8 Dec 2026), never a grey block.
    val contentColor = if (enabled) {
        EInkTheme.ModernDialog.PrimaryButton.textColor
    } else {
        EInkTheme.Button.disabledTextColor
    }
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 100.dp)
            .height(EInkTheme.Button.height)
            .then(
                if (enabled) {
                    Modifier
                        .background(EInkTheme.ModernDialog.PrimaryButton.background, shape)
                        .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.PrimaryButton.background, shape)
                } else {
                    Modifier.disabledButtonLook()
                }
            )
            .then(
                if (enabled && !isLoading) {
                    Modifier.noRippleClickable { onClick() }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (isLoading) uiText(R.string.label_working) else text,
            fontWeight = FontWeight.Bold,
            color = contentColor,
            fontSize = EInkTheme.Typography.button
        )
    }
}


@Composable
fun NotebookLinkRow(
    isLinkedInit: Boolean,
    linkedUriInit: String?,
    defaultPath: String,
    onLinkChanged: (String?) -> Unit
) {
    var isLinked by remember { mutableStateOf(isLinkedInit) }

    val linkText = linkedUriInit?.let {
        if (it.length > 32) "${it.take(5)}...${it.takeLast(7)}/\${bookTitle}" else it
    } ?: uiText(R.string.label_none_3)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.details_notebook_linked_to, linkText),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (isLinked) {
            Button(
                onClick = {
                    isLinked = false
                    onLinkChanged(null)
                },
                modifier = Modifier.weight(0.3f, fill = false)
            ) {
                Text(uiText(R.string.label_unlink))
            }
        } else {
            Button(
                onClick = {
                    isLinked = true
                    onLinkChanged(defaultPath)
                },
                modifier = Modifier.weight(0.3f, fill = false)
            ) {
                Text(uiText(R.string.label_link_2))
            }
        }
    }
}
