package com.boox.day.ui.dialogs

import com.boox.day.R
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.ui.components.EinkDropdownMenu
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Checkbox
import androidx.compose.material.CheckboxDefaults
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.data.datastore.A4_HEIGHT
import com.boox.day.data.datastore.A4_WIDTH
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.DayPageRepository
import com.boox.day.data.db.KvProxy
import com.boox.day.editor.ui.MonthGrid
import com.boox.day.io.ExportChoices
import com.boox.day.io.ExportFolders
import com.boox.day.io.ExportKind
import com.boox.day.io.ExportPreview
import com.boox.day.io.ExportRun
import com.boox.day.io.ExportScope
import com.boox.day.io.ExportTarget
import com.boox.day.io.ExportWhat
import com.boox.day.ui.SnackConf
import com.boox.day.ui.SnackState
import com.boox.day.ui.components.DisabledReason
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.RadioOption
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/** Past this the dialog would only stretch: on a 13.3 inch screen 85% is wider than its content needs. */
private val MAX_WIDTH = 700.dp

private val SMALL_PREVIEW_WIDTH = 124.dp
private val LARGE_PREVIEW_WIDTH = 130.dp

private const val PREVIEW_PAUSE_MS = 150L

/**
 * The Export dialog (Nov 2026, Phase 1B): choose what and how, see the first page, save or share.
 *
 * @param date The day that's open; null outside the calendar, where only the page can be exported.
 * @param dayPageIds The pages of that day, in order.
 */
@Composable
fun ExportDialog(
    date: String?,
    currentPageId: String,
    dayPageIds: List<String>,
    onExport: (ExportRun.Job) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val openDay = remember(date) { date?.let(LocalDate::parse) ?: LocalDate.now() }
    val firstDay = GlobalAppSettings.current.firstDayOfWeek
    val hasPages = dayPageIds.size > 1

    var choices by remember {
        mutableStateOf(GlobalAppSettings.current.exportChoices.let { saved ->
            when {
                date == null -> saved.copy(what = ExportWhat.PAGE, kind = if (saved.kind == ExportKind.MARKDOWN) ExportKind.PDF else saved.kind)
                saved.what == ExportWhat.PAGE && !hasPages -> saved.copy(what = ExportWhat.DAY)
                saved.what == ExportWhat.PAGE && saved.kind == ExportKind.MARKDOWN -> saved.copy(what = ExportWhat.DAY)
                else -> saved
            }
        })
    }
    val week = remember(openDay, firstDay) { ExportScope.weekOf(openDay, firstDay) }
    var from by remember { mutableStateOf(week.start) }
    var to by remember { mutableStateOf(week.endInclusive) }
    var picking by remember { mutableStateOf<DateField?>(null) }
    // Second step: format, layout, ticks and folder (owner, 8 Dec 2026: one screen with all of it was
    // too much; most exports only need What and Save)
    var showOptions by remember { mutableStateOf(false) }

    var target by remember { mutableStateOf<ExportTarget?>(null) }
    var picture by remember { mutableStateOf<ImageBitmap?>(null) }
    var summary by remember { mutableStateOf<String?>(null) }
    var canExport by remember { mutableStateOf(false) }
    var folderLabel by remember(choices.kind) { mutableStateOf(ExportFolders.label(context, choices.kind)) }

    val rangeOk = choices.what != ExportWhat.DATES || ExportScope.isValid(from, to)
    val previewWidth = if (LayoutProfiles.isSmallTablet) SMALL_PREVIEW_WIDTH else LARGE_PREVIEW_WIDTH
    val previewPx = with(LocalDensity.current) { previewWidth.roundToPx() }

    // What each choice covers, and its picture; a new choice replaces the one being drawn
    LaunchedEffect(choices, from, to) {
        // A new choice drops the old target at once (8 Dec 2026, review): Share or Save tapped while the
        // new preview was still being made used the previous choice's pages (a week for "This page")
        target = null
        canExport = false
        summary = null
        if (!rangeOk) {
            target = null
            canExport = false
            summary = null
            picture = null
            return@LaunchedEffect
        }
        delay(PREVIEW_PAUSE_MS)
        val chosen = withContext(Dispatchers.IO) {
            val repository = DayPageRepository(context)
            when (choices.what) {
                ExportWhat.PAGE -> ExportTarget.Page(currentPageId)
                ExportWhat.DAY -> ExportTarget.DayPages(date ?: openDay.toString(), dayPageIds)
                ExportWhat.WEEK -> ExportScope.resolve(repository, week.start, week.endInclusive)
                ExportWhat.DATES -> ExportScope.resolve(repository, from, to)
            }
        }
        val view = runCatching { ExportPreview.make(context, chosen, choices, previewPx) }.getOrNull()
        target = chosen
        picture = view?.picture?.asImageBitmap()
        // A preview that couldn't be made says so, instead of "Getting the pages ready…" for ever
        summary = view?.summary ?: uiText(R.string.dialog_these_pages_couldn_t_be_prepared_try_another)
        canExport = view?.canExport == true
    }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) {
            runCatching { ExportFolders.choose(context, choices.kind, tree) }
                .onSuccess { folderLabel = ExportFolders.label(context, choices.kind) }
                .onFailure {
                    SnackState.globalSnackFlow.tryEmit(
                        SnackConf(text = uiText(R.string.message_that_folder_can_t_be_used_please_choose), duration = SnackConf.DURATION_ERROR)
                    )
                }
        }
    }

    fun finish(share: Boolean) {
        val chosen = target ?: return
        KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(exportChoices = choices))
        onExport(ExportRun.Job(chosen, choices, share))
    }

    Popup(
        alignment = Alignment.Center,
        // Back from the options step returns to the first one
        onDismissRequest = { if (showOptions) showOptions = false else onDismiss() },
        properties = PopupProperties(focusable = true)
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            ExportDialogContent(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.PanelDialog.widthFraction)
                    .widthIn(max = MAX_WIDTH),
                ui = ExportDialogUi(
                    choices = choices,
                    showPage = hasPages && date != null && choices.kind != ExportKind.MARKDOWN,
                    showDays = date != null,
                    from = dayLabel(from, openDay),
                    to = dayLabel(to, openDay),
                    rangeProblem = if (rangeOk) null else uiText(R.string.dialog_choose_up_to_days, ExportScope.MAX_DAYS),
                    summary = summary,
                    picture = picture,
                    previewWidth = previewWidth,
                    folder = folderLabel,
                    canExport = canExport && rangeOk,
                    showOptions = showOptions
                ),
                actions = ExportDialogActions(
                    change = { new ->
                        choices = if (new.kind == ExportKind.MARKDOWN && new.what == ExportWhat.PAGE) new.copy(what = ExportWhat.DAY) else new
                    },
                    pickDate = { picking = it },
                    changeFolder = { pickFolder.launch(null) },
                    cancel = onDismiss,
                    share = { finish(share = true) },
                    save = { finish(share = false) },
                    openOptions = { showOptions = true },
                    closeOptions = { showOptions = false }
                )
            )
        }
        picking?.let { field ->
            DatePopup(
                selected = if (field == DateField.FROM) from else to,
                onPick = { day ->
                    if (field == DateField.FROM) from = day else to = day
                    if (to.isBefore(from)) {
                        val first = to
                        to = from
                        from = first
                    }
                    picking = null
                },
                onDismiss = { picking = null }
            )
        }
    }
}

internal enum class DateField { FROM, TO }

/** "Mon 26 Oct"; with the year when it isn't the open day's. */
private fun dayLabel(day: LocalDate, openDay: LocalDate): String {
    val pattern = if (day.year == openDay.year) "EEE d MMM" else "EEE d MMM yyyy"
    return day.format(DisplayDates.dateTime(pattern, Locale.ENGLISH))
}

@Composable
private fun DatePopup(selected: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Popup(alignment = Alignment.Center, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Column(
            Modifier
                .width(EInkTheme.ExportDialog.datePopupWidth)
                .background(EInkTheme.ModernDialog.background, shape)
                .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
                .padding(EInkTheme.Global.padding),
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
        ) {
            MonthGrid(selected = selected, today = LocalDate.now(), onPick = onPick)
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** What the dialog shows, apart from how it's worked out, so the render test can draw it. */
internal data class ExportDialogUi(
    val choices: ExportChoices,
    val showPage: Boolean,
    val showDays: Boolean,
    val from: String,
    val to: String,
    val rangeProblem: String?,
    val summary: String?,
    val picture: ImageBitmap?,
    val previewWidth: Dp,
    val folder: String,
    val canExport: Boolean,
    /** The second step (format, layout, ticks, folder) is shown instead of the first. */
    val showOptions: Boolean = false
)

internal class ExportDialogActions(
    val change: (ExportChoices) -> Unit = {},
    val pickDate: (DateField) -> Unit = {},
    val changeFolder: () -> Unit = {},
    val cancel: () -> Unit = {},
    val share: () -> Unit = {},
    val save: () -> Unit = {},
    val openOptions: () -> Unit = {},
    val closeOptions: () -> Unit = {}
)

@Composable
internal fun ExportDialogContent(modifier: Modifier, ui: ExportDialogUi, actions: ExportDialogActions) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Column(
        modifier
            .background(EInkTheme.ModernDialog.background, shape)
            .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
            .padding(EInkTheme.ModernDialog.padding),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        if (ui.showOptions) {
            ExportOptionsStep(ui, actions)
        } else {
            ExportMainStep(ui, actions)
        }
    }
}

/**
 * First step (owner, 8 Dec 2026): what to export, its first page and size, and Cancel / Share / Save.
 * Format, layout, ticks and folder sit behind one line that opens the second step; they are kept
 * from the last export, so most exports never need it.
 */
@Composable
private fun ColumnScope.ExportMainStep(ui: ExportDialogUi, actions: ExportDialogActions) {
    val choices = ui.choices
    Text(
        uiText(R.string.label_export),
        fontWeight = FontWeight.Bold,
        fontSize = EInkTheme.ModernDialog.titleFontSize,
        color = EInkTheme.ModernDialog.titleColor
    )
    if (ui.showDays && LayoutProfiles.isPalmaScreen) {
        // Palma 3 (8 Dec 2026 audit): four choices in one row cut "This page" and "This week" to
        // "This" and "Choose dates…" to "Choose". Two rows there.
        Labeled(uiText(R.string.label_what)) {
            if (ui.showPage) WhatChip(uiText(R.string.label_this_page), ExportWhat.PAGE, 1f, choices, actions)
            WhatChip(uiText(R.string.label_this_day_2), ExportWhat.DAY, 1f, choices, actions)
            if (!ui.showPage) WhatChip(uiText(R.string.label_this_week_2), ExportWhat.WEEK, 1f, choices, actions)
        }
        Labeled("") {
            if (ui.showPage) WhatChip(uiText(R.string.label_this_week_2), ExportWhat.WEEK, 1f, choices, actions)
            WhatChip(uiText(R.string.label_choose_dates), ExportWhat.DATES, 1f, choices, actions)
        }
    } else {
        Labeled(uiText(R.string.label_what)) {
            if (ui.showPage) WhatChip(uiText(R.string.label_this_page), ExportWhat.PAGE, 1f, choices, actions)
            if (ui.showDays) {
                WhatChip(uiText(R.string.label_this_day_2), ExportWhat.DAY, 1f, choices, actions)
                WhatChip(uiText(R.string.label_this_week_2), ExportWhat.WEEK, 1f, choices, actions)
                WhatChip(uiText(R.string.label_choose_dates), ExportWhat.DATES, 1.35f, choices, actions)
            } else {
                WhatChip(uiText(R.string.label_this_page), ExportWhat.PAGE, 1f, choices, actions)
            }
        }
    }
    if (choices.what == ExportWhat.DATES) {
        Labeled("") {
            DateBox(uiText(R.string.label_from_5), ui.from, Modifier.weight(1f)) { actions.pickDate(DateField.FROM) }
            DateBox(uiText(R.string.label_to_3), ui.to, Modifier.weight(1f)) { actions.pickDate(DateField.TO) }
        }
        ui.rangeProblem?.let { Note(it, Modifier.padding(start = LABEL_WIDTH)) }
    }
    Hairline()
    Row(
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.padding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Preview(ui)
        // While the pages are being read the line above the buttons says so
        Text(
            ui.summary.orEmpty(),
            Modifier.weight(1f),
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
    OptionsLine(choices, ui.folder, actions.openOptions)
    // Why Save can't be used yet (owner, 8 Dec 2026: small black words above the buttons)
    // (A summary already says why when there is nothing to export, or the pages couldn't be prepared.)
    val reason = when {
        ui.canExport -> null
        ui.rangeProblem != null -> ui.rangeProblem
        ui.summary == null -> uiText(R.string.dialog_getting_the_pages_ready)
        else -> null
    }
    if (reason != null) DisabledReason(reason)
    if (choices.kind == ExportKind.MARKDOWN) {
        // Save only: a note and its pictures belong together in a folder
        Row(Modifier.fillMaxWidth()) {
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = actions.cancel, modifier = Modifier.weight(0.4f))
            Spacer(Modifier.weight(0.2f))
            ActionButton(text = uiText(R.string.label_save), modifier = Modifier.weight(0.4f), enabled = ui.canExport, onClick = actions.save)
        }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = actions.cancel, modifier = Modifier.weight(1f))
            EinkSecondaryButton(
                text = uiText(R.string.label_share), onClick = actions.share, modifier = Modifier.weight(1f),
                enabled = ui.canExport
            )
            ActionButton(text = uiText(R.string.label_save), modifier = Modifier.weight(1f), enabled = ui.canExport, onClick = actions.save)
        }
    }
}

/** The format, layout, ticks and folder in words, on one row that opens the options step. */
@Composable
private fun OptionsLine(choices: ExportChoices, folder: String, onOpen: () -> Unit) {
    val (title, details) = optionsInWords(choices, folder)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = EInkTheme.Global.touchTarget)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .noRippleClickable(onClick = onOpen)
            .padding(horizontal = EInkTheme.Global.paddingMedium, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
            Text(
                details,
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.darkGray,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(uiText(R.string.label_change), fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Medium, color = EInkTheme.Colors.primary)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = EInkTheme.Colors.primary)
    }
}

/** "PDF · One memo per page" and "Typed text · Events and tasks · Saves to Documents/BooxDay". */
internal fun optionsInWords(choices: ExportChoices, folder: String): Pair<String, String> {
    val savesTo = uiText(R.string.label_saves_to, folder)
    return when (choices.kind) {
        ExportKind.PDF -> "PDF · " + (if (choices.fitMore) FIT_MORE else ONE_PER_PAGE) to
            listOfNotNull(
                uiText(R.string.label_typed_text).takeIf { choices.typedText },
                uiText(R.string.dialog_events_and_tasks).takeIf { choices.eventsAndTasks },
                savesTo
            ).joinToString(" · ")
        ExportKind.IMAGES -> uiText(R.string.dialog_images_one_png_for_each_page) to savesTo
        ExportKind.MARKDOWN -> uiText(R.string.dialog_markdown_the_day_s_note) to
            listOfNotNull(uiText(R.string.dialog_with_page_images).takeIf { choices.pageImages }, savesTo).joinToString(" · ")
    }
}

/** Second step: everything about how the export is made. Done (or Back) returns to the first step. */
@Composable
private fun ColumnScope.ExportOptionsStep(ui: ExportDialogUi, actions: ExportDialogActions) {
    val choices = ui.choices
    Row(
        Modifier
            .heightIn(min = EInkTheme.Global.touchTarget)
            .noRippleClickable(onClick = actions.closeOptions),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
    ) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = uiText(R.string.label_back), tint = EInkTheme.Colors.primary)
        Text(
            uiText(R.string.label_export_options),
            fontWeight = FontWeight.Bold,
            fontSize = EInkTheme.ModernDialog.titleFontSize,
            color = EInkTheme.ModernDialog.titleColor
        )
    }
    Labeled(uiText(R.string.label_as)) {
        KindChip("PDF", ExportKind.PDF, choices, actions)
        KindChip(uiText(R.string.label_images_2), ExportKind.IMAGES, choices, actions)
        if (ui.showDays) KindChip("Markdown", ExportKind.MARKDOWN, choices, actions)
    }
    when (choices.kind) {
        ExportKind.PDF -> {
            LayoutPicker(choices, actions)
            Column {
                Tick(uiText(R.string.dialog_typed_text_under_each_page), choices.typedText) { actions.change(choices.copy(typedText = it)) }
                Tick(uiText(R.string.dialog_the_day_s_events_and_tasks), choices.eventsAndTasks) { actions.change(choices.copy(eventsAndTasks = it)) }
            }
        }
        ExportKind.IMAGES -> Note(uiText(R.string.dialog_one_png_for_each_page))
        ExportKind.MARKDOWN -> {
            Note(uiText(R.string.dialog_updates_the_day_s_note_anything_you_added))
            Tick(uiText(R.string.dialog_include_page_images), choices.pageImages) { actions.change(choices.copy(pageImages = it)) }
        }
    }
    Hairline()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(uiText(R.string.label_saves_to_2), fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
            Text(
                ui.folder,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(EInkTheme.Global.spacing))
        EinkSecondaryButton(text = uiText(R.string.label_change), onClick = actions.changeFolder)
    }
    ActionButton(text = uiText(R.string.label_done), modifier = Modifier.fillMaxWidth(), onClick = actions.closeOptions)
}

private val LABEL_WIDTH = 52.dp

@Composable
private fun Labeled(label: String, content: @Composable RowScope.() -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            modifier = Modifier.width(LABEL_WIDTH),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.darkGray
        )
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing), content = content)
    }
}

@Composable
private fun RowScope.WhatChip(label: String, what: ExportWhat, weight: Float, choices: ExportChoices, actions: ExportDialogActions) {
    Chip(label, choices.what == what, Modifier.weight(weight)) { actions.change(choices.copy(what = what)) }
}

@Composable
private fun RowScope.KindChip(label: String, kind: ExportKind, choices: ExportChoices, actions: ExportDialogActions) {
    Chip(label, choices.kind == kind, Modifier.weight(1f)) { actions.change(choices.copy(kind = kind)) }
}

/** 44 dp, black when picked. */
@Composable
private fun Chip(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Box(
        modifier
            .height(EInkTheme.Global.touchTarget)
            .background(if (selected) EInkTheme.Colors.primary else EInkTheme.Colors.background, shape)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, shape)
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = EInkTheme.Global.spacingSmall),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            maxLines = 1,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) EInkTheme.Colors.white else EInkTheme.Colors.primary
        )
    }
}

@Composable
private fun DateBox(label: String, value: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .height(EInkTheme.Global.touchTarget)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .noRippleClickable(onClick = onClick)
            .padding(horizontal = EInkTheme.Global.paddingMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, fontSize = EInkTheme.Typography.bodySmall, color = EInkTheme.Colors.darkGray)
        Text(value, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Medium, color = EInkTheme.Colors.primary, maxLines = 1)
    }
}

/** The chosen layout on one line; tapped, the two to choose from. */
@Composable
private fun LayoutPicker(choices: ExportChoices, actions: ExportDialogActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .height(EInkTheme.Global.touchTarget)
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                .noRippleClickable { open = true }
                .padding(horizontal = EInkTheme.Global.paddingMedium),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (choices.fitMore) FIT_MORE else ONE_PER_PAGE,
                Modifier.weight(1f),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(Icons.Default.KeyboardArrowDown, contentDescription = uiText(R.string.label_choose), tint = EInkTheme.Colors.primary)
        }
        // No shadow on e-ink (8 Dec 2026)
        EinkDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false }
        ) {
            val row = Modifier.heightIn(min = EInkTheme.Global.touchTarget).padding(horizontal = EInkTheme.Global.spacing)
            RadioOption(label = FIT_MORE, isSelected = choices.fitMore, modifier = row, onClick = {
                actions.change(choices.copy(fitMore = true))
                open = false
            })
            RadioOption(label = ONE_PER_PAGE, isSelected = !choices.fitMore, modifier = row, onClick = {
                actions.change(choices.copy(fitMore = false))
                open = false
            })
        }
    }
}

private val FIT_MORE: String get() = uiText(R.string.dialog_fit_more_on_each_page)
private val ONE_PER_PAGE: String get() = uiText(R.string.dialog_one_memo_per_page)

@Composable
private fun Tick(text: String, ticked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .heightIn(min = EInkTheme.Global.touchTarget)
            .offset(x = (-14).dp)  // the box sits 14 dp inside its touch area: line it up with the rest
            .noRippleClickable { onChange(!ticked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = ticked,
            onCheckedChange = onChange,
            colors = CheckboxDefaults.colors(
                checkedColor = EInkTheme.Colors.primary,
                uncheckedColor = EInkTheme.Colors.darkGray,
                checkmarkColor = EInkTheme.Colors.white
            )
        )
        Text(text, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
    }
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.darkGray)
}

/** A page-shaped box, so the dialog keeps its size while the picture is drawn. */
@Composable
private fun Preview(ui: ExportDialogUi) {
    val height = ui.previewWidth * A4_HEIGHT.toFloat() / A4_WIDTH.toFloat()
    Box(
        Modifier
            .size(ui.previewWidth, height)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.darkGray),
        contentAlignment = Alignment.TopCenter
    ) {
        ui.picture?.let { Image(it, contentDescription = uiText(R.string.dialog_preview_of_the_first_page), modifier = Modifier.fillMaxWidth()) }
    }
}

@Composable
private fun Hairline() {
    Box(Modifier.fillMaxWidth().height(EInkTheme.Global.borderWidth).background(EInkTheme.Colors.dividerHairline))
}
