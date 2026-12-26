package com.boox.day.ui.dialogs

import androidx.compose.runtime.Composable
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.Notebook

@Composable
fun EmptyBookWarningHandler(
    emptyBook: Notebook, onDelete: (String) -> Unit, onDismiss: () -> Unit
) {
    val title = emptyBook.title
    val createdAt = emptyBook.createdAt
    ShowSimpleConfirmationDialog(
        title = uiText(R.string.dialog_there_is_a_book_without_pages),
        message = uiText(R.string.dialog_we_suggest_deleting_book_it_was_created_at, title, createdAt),
        onConfirm = {
            onDelete(emptyBook.id)
        },
        onCancel = { onDismiss() },
        confirmButtonText = uiText(R.string.label_delete_book)
    )
}
