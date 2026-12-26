package com.boox.day.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.booxnotes.BooxNoteIndexer
import com.boox.day.data.db.BooxNoteIndex
import com.boox.day.data.db.CalendarEvent
import com.boox.day.editor.ui.TaskDatePickerContent
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.ScrollMoreBar
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import java.time.format.DateTimeFormatter
import kotlin.math.abs

// Choose Event and Link a Note (Nov 2026): the same panel from either side, over the notes (no popup on a
// popup). Same day first, then the days around it; Choose a Date, at the top, reaches any other day.

private sealed interface PickerStep {
    data object Nearby : PickerStep
    data object Calendar : PickerStep
    data class Day(val date: String) : PickerStep
}

@Composable
internal fun BooxNoteEventPicker(
    note: BooxNoteIndex,
    linkedEventId: String?,
    suggestedEventId: String?,
    loadEventsInRange: suspend (from: String, to: String) -> List<CalendarEvent>,
    onPick: (CalendarEvent) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val searchDays = BooxNoteIndexer.DAY_MODE_SEARCH_DAYS.toLong()
    var step by remember { mutableStateOf<PickerStep>(PickerStep.Nearby) }
    var nearby by remember { mutableStateOf<List<CalendarEvent>?>(null) }
    var dayEvents by remember { mutableStateOf<List<CalendarEvent>?>(null) }

    LaunchedEffect(note.uniqueId) {
        val noteDay = parseNoteDay(note.originalDate)
        nearby = if (noteDay == null) {
            emptyList()
        } else {
            loadEventsInRange(
                noteDay.minusDays(searchDays).format(DateTimeFormatter.ISO_LOCAL_DATE),
                noteDay.plusDays(searchDays).format(DateTimeFormatter.ISO_LOCAL_DATE)
            )
        }
    }
    val currentStep = step
    LaunchedEffect(currentStep) {
        if (currentStep is PickerStep.Day) {
            dayEvents = null
            dayEvents = loadEventsInRange(currentStep.date, currentStep.date)
        }
    }

    PickerSurface(
        title = uiText(R.string.label_choose_event_2),
        onBack = { if (currentStep == PickerStep.Nearby) onBack() else step = PickerStep.Nearby },
        onClose = onClose,
        onChooseDate = if (currentStep == PickerStep.Calendar) null else ({ step = PickerStep.Calendar }),
        header = {
            NoteThumbnailRow(note)
        },
        modifier = modifier
    ) {
        when (currentStep) {
            PickerStep.Nearby -> {
                val events = nearby
                if (events == null) {
                    PickerNote(uiText(R.string.label_loading_events))
                } else {
                    val sameDay = events
                        .filter { it.dayId == note.originalDate }
                        .sortedWith(
                            compareBy<CalendarEvent> { it.isAllDay }
                                .thenBy { abs(it.startTime - note.originalTimestamp) }
                        )
                    val around = events
                        .filter { it.dayId != note.originalDate }
                        .sortedWith(compareBy<CalendarEvent> { it.dayId }.thenBy { it.isAllDay }.thenBy { it.startTime })
                    PickerSection(uiText(R.string.label_same_day_2, formatDayShort(note.originalDate)))
                    if (sameDay.isEmpty()) PickerNote(uiText(R.string.dialog_no_events_on_this_day))
                    sameDay.forEach { event ->
                        PickerEventRow(note, event, showDay = false, linkedEventId, suggestedEventId) { onPick(event) }
                    }
                    PickerSection(uiText(R.string.label_within_days, BooxNoteIndexer.DAY_MODE_SEARCH_DAYS))
                    if (around.isEmpty()) PickerNote(uiText(R.string.dialog_no_events_in_the_days_around_it))
                    around.forEach { event ->
                        PickerEventRow(note, event, showDay = true, linkedEventId, suggestedEventId) { onPick(event) }
                    }
                }
            }

            PickerStep.Calendar -> TaskDatePickerContent(
                currentDate = note.originalDate,
                selectedDate = null,
                onDateSelected = { step = PickerStep.Day(it) }
            )

            is PickerStep.Day -> {
                PickerSection(uiText(R.string.label_events_on, formatDayShort(currentStep.date)))
                val events = dayEvents
                when {
                    events == null -> PickerNote(uiText(R.string.label_loading_events))
                    events.isEmpty() -> PickerNote(uiText(R.string.dialog_no_events_on_this_day))
                    else -> events
                        .sortedWith(compareBy<CalendarEvent> { it.isAllDay }.thenBy { it.startTime })
                        .forEach { event ->
                            PickerEventRow(note, event, showDay = false, linkedEventId, suggestedEventId) { onPick(event) }
                        }
                }
            }
        }
    }
}

/** Link a Note: the same place from the event's side, notes in plain time order */
@Composable
internal fun BooxNoteNotePicker(
    event: CalendarEvent,
    notes: List<BooxNoteIndex>,
    linkedEventOf: (BooxNoteIndex) -> String?,
    onPick: (BooxNoteIndex) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val searchDays = BooxNoteIndexer.DAY_MODE_SEARCH_DAYS.toLong()
    var step by remember { mutableStateOf<PickerStep>(PickerStep.Nearby) }
    val eventDay = remember(event.dayId) { parseNoteDay(event.dayId) }
    val currentStep = step
    val byTime = compareBy<BooxNoteIndex> { it.originalTimestamp }

    PickerSurface(
        title = uiText(R.string.dialog_link_a_note),
        onBack = { if (currentStep == PickerStep.Nearby) onBack() else step = PickerStep.Nearby },
        onClose = onClose,
        onChooseDate = if (currentStep == PickerStep.Calendar) null else ({ step = PickerStep.Calendar }),
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = event.title,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = eventWhen(event, withDay = true),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray,
                    maxLines = 1
                )
            }
        },
        modifier = modifier
    ) {
        when (currentStep) {
            PickerStep.Nearby -> {
                val sameDay = notes.filter { it.originalDate == event.dayId }.sortedWith(byTime)
                val around = notes.filter { note ->
                    val day = parseNoteDay(note.originalDate)
                    note.originalDate != event.dayId && day != null && eventDay != null &&
                        abs(java.time.temporal.ChronoUnit.DAYS.between(eventDay, day)) <= searchDays
                }.sortedWith(byTime)
                PickerSection(uiText(R.string.label_same_day_2, formatDayShort(event.dayId)))
                if (sameDay.isEmpty()) PickerNote(uiText(R.string.dialog_no_notes_on_this_day))
                sameDay.forEach { note ->
                    PickerNoteRow(note, showDay = false, linkedHere = linkedEventOf(note) == event.id) { onPick(note) }
                }
                PickerSection(uiText(R.string.label_within_days, BooxNoteIndexer.DAY_MODE_SEARCH_DAYS))
                if (around.isEmpty()) PickerNote(uiText(R.string.dialog_no_notes_in_the_days_around_it))
                around.forEach { note ->
                    PickerNoteRow(note, showDay = true, linkedHere = linkedEventOf(note) == event.id) { onPick(note) }
                }
            }

            PickerStep.Calendar -> TaskDatePickerContent(
                currentDate = event.dayId,
                selectedDate = null,
                onDateSelected = { step = PickerStep.Day(it) }
            )

            is PickerStep.Day -> {
                PickerSection(uiText(R.string.label_notes_on, formatDayShort(currentStep.date)))
                val dayNotes = notes.filter { it.originalDate == currentStep.date }.sortedWith(byTime)
                if (dayNotes.isEmpty()) PickerNote(uiText(R.string.dialog_no_notes_on_this_day))
                dayNotes.forEach { note ->
                    PickerNoteRow(note, showDay = false, linkedHere = linkedEventOf(note) == event.id) { onPick(note) }
                }
            }
        }
    }
}

@Composable
private fun PickerSurface(
    title: String,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onChooseDate: (() -> Unit)?,
    header: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Column(
        modifier = modifier
            .background(EInkTheme.ModernDialog.background, shape)
            .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
            .padding(EInkTheme.Global.paddingMedium),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
    ) {
        BooxNotesBar(title = title, onClose = onClose, onBack = onBack)
        header()
        // At the top: under a busy week's events it took a long scroll to reach
        if (onChooseDate != null) {
            EinkSecondaryButton(text = uiText(R.string.dialog_choose_a_date), onClick = onChooseDate, modifier = Modifier.fillMaxWidth())
        }
        Divider(color = EInkTheme.Colors.primary, thickness = EInkTheme.Global.borderWidth)
        val pickerScroll = rememberScrollState()
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(pickerScroll)
            ) {
                content()
            }
            ScrollMoreBar(pickerScroll)
        }
    }
}

/** Thumbnail and title: which note this is about */
@Composable
private fun NoteThumbnailRow(note: BooxNoteIndex) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        NotePageThumbnail(note = note, width = 45.dp, height = 60.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = note.title.ifBlank { uiText(R.string.label_untitled_note_2) },
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = noteMetaLine(note, withDay = true),
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PickerSection(text: String) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary,
        modifier = Modifier.padding(top = EInkTheme.Global.paddingMedium, bottom = EInkTheme.Global.spacingSmall)
    )
}

@Composable
private fun PickerNote(text: String) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.darkGray,
        modifier = Modifier.padding(vertical = EInkTheme.Global.paddingSmall)
    )
}

@Composable
private fun PickerEventRow(
    note: BooxNoteIndex,
    event: CalendarEvent,
    showDay: Boolean,
    linkedEventId: String?,
    suggestedEventId: String?,
    onClick: () -> Unit
) {
    val isLinked = event.id == linkedEventId
    val isSuggested = !isLinked && event.id == suggestedEventId
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EInkTheme.MenuItem.height)
                .then(
                    if (isSuggested || isLinked) {
                        Modifier.border(
                            EInkTheme.BooxNotes.cardStrongBorderWidth,
                            EInkTheme.Colors.primary,
                            RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                        )
                    } else {
                        Modifier
                    }
                )
                .noRippleClickable(onClick = onClick)
                .padding(horizontal = EInkTheme.Global.paddingSmall, vertical = EInkTheme.Global.paddingSmall),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.width(EInkTheme.BooxNotes.pickerTimeColumnWidth)) {
                if (showDay) {
                    Text(
                        text = formatDayShort(event.dayId),
                        fontSize = EInkTheme.Typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary,
                        maxLines = 1
                    )
                }
                Text(
                    text = eventWhen(event, withDay = false),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = event.title,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = if (isLinked || isSuggested) FontWeight.Bold else FontWeight.Normal,
                    color = EInkTheme.Colors.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val detail = listOfNotNull(
                    when {
                        isLinked -> uiText(R.string.label_linked_now)
                        isSuggested -> uiText(R.string.label_suggested_3)
                        else -> null
                    },
                    eventRelationToNote(note, event)
                ).joinToString(" · ")
                if (detail.isNotEmpty()) {
                    Text(
                        text = detail,
                        fontSize = EInkTheme.Typography.bodySmall,
                        color = EInkTheme.Colors.darkGray,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Divider(color = EInkTheme.Colors.dividerHairline, thickness = EInkTheme.Global.borderWidth)
    }
}

@Composable
private fun PickerNoteRow(note: BooxNoteIndex, showDay: Boolean, linkedHere: Boolean, onClick: () -> Unit) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .noRippleClickable(onClick = onClick)
                .padding(vertical = EInkTheme.Global.paddingSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            NotePageThumbnail(note = note)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = note.title.ifBlank { uiText(R.string.label_untitled_note_2) },
                    fontSize = EInkTheme.Typography.bodyLarge,
                    fontWeight = if (linkedHere) FontWeight.Bold else FontWeight.Normal,
                    color = EInkTheme.Colors.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = listOfNotNull(
                        if (linkedHere) uiText(R.string.label_linked_now) else null,
                        noteMetaLine(note, withDay = showDay)
                    ).joinToString(" · "),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.darkGray,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Divider(color = EInkTheme.Colors.dividerHairline, thickness = EInkTheme.Global.borderWidth)
    }
}
