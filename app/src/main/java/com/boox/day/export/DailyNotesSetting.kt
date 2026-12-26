package com.boox.day.export

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * Preferences card "Daily notes (Markdown)" (Oct 2026): the switch, the folder, and writing
 * today's note now. Keeps its own state, so the Preferences dialog and MainScreen need no new
 * parameters.
 */
@Composable
fun DailyNotesSetting() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(GlobalAppSettings.current.dailyNotesEnabled) }
    var folder by remember { mutableStateOf(DailyNoteWriter.folderLabel(context)) }
    var hasChosenFolder by remember { mutableStateOf(DailyNoteWriter.chosenFolder(context) != null) }
    var status by remember { mutableStateOf<String?>(null) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            runCatching { DailyNoteWriter.chooseFolder(context, tree) }
                .onSuccess {
                    folder = DailyNoteWriter.folderLabel(context)
                    hasChosenFolder = true
                    status = null
                }
                .onFailure { status = uiText(R.string.message_that_folder_can_t_be_used_please_choose) }
        }
    }

    SettingCard(
        title = uiText(R.string.message_daily_notes_markdown),
        description = uiText(R.string.message_a_text_file_for_each_day_with_your) +
            uiText(R.string.message_notes_apps_text_you_add_outside_booxday_s)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (enabled) uiText(R.string.message_written_for_each_day) else uiText(R.string.label_disabled),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray
                )
                EInkToggle(
                    checked = enabled,
                    onCheckedChange = { on ->
                        enabled = on
                        KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(dailyNotesEnabled = on))
                        DailyNotes.setEnabled(context, on)
                    }
                )
            }
            // Oct 2026 (plan B2): the notes are written unseen, so say when (or what went wrong)
            if (enabled) {
                Text(
                    text = com.boox.day.today.LastWrite.statusText(
                        DailyNotes.lastWrite.read(context), done = "written",
                        use24Hour = GlobalAppSettings.current.timeFormat == com.boox.day.data.datastore.AppSettings.TimeFormat.TwentyFourHour
                    ),
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.primary
                )
            }
            Text(
                text = uiText(R.string.label_folder, folder),
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.primary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
                EinkSecondaryButton(text = uiText(R.string.label_choose_folder), onClick = { pickFolder.launch(null) }, width = 150.dp)
                if (hasChosenFolder) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_use_default),
                        onClick = {
                            DailyNoteWriter.useDefaultFolder(context)
                            folder = DailyNoteWriter.folderLabel(context)
                            hasChosenFolder = false
                        },
                        width = 130.dp
                    )
                }
                EinkSecondaryButton(
                    text = uiText(R.string.message_write_today_s_note),
                    onClick = {
                        status = uiText(R.string.label_writing_2)
                        scope.launch {
                            status = runCatching { DailyNotes.writeNote(context, LocalDate.now()) }
                                .fold({ uiText(R.string.label_saved, it) }, { uiText(R.string.label_not_saved, it.message ?: uiText(R.string.message_the_folder_can_t_be_written_to)) })
                        }
                    },
                    width = 190.dp
                )
            }
            status?.let {
                Text(text = it, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
            }
        }
    }
}
