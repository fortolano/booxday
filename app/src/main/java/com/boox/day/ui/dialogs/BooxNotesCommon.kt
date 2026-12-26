package com.boox.day.ui.dialogs

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.isSimplifiedChinese
import com.boox.day.i18n.uiText
import com.boox.day.booxnotes.BooxNotePreviewCoordinator
import com.boox.day.booxnotes.BooxNotePreviewResult
import com.boox.day.booxnotes.CrossDayLinkSuggestion
import com.boox.day.booxnotes.LinkConfidence
import com.boox.day.booxnotes.MatchReason
import com.boox.day.booxnotes.SmartLinkProgress
import com.boox.day.data.db.BooxNoteIndex
import com.boox.day.data.db.CalendarEvent
import com.boox.day.ui.components.DialogCloseButton
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.ScreenColour
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

// Shared pieces of the Boox Notes dialog (Oct 2026): wording for dates, times and suggestions, page
// thumbnails, the suggestion cache, and small controls used by its lists, note pane and suggestions.

// ═══════════════════════════════════════════════════════════════════════════
// WORDING
// ═══════════════════════════════════════════════════════════════════════════

private val dayFullFormat get() = DisplayDates.dateTime("EEEE, MMM d, yyyy", Locale.US)
private val dayShortFormat get() = DisplayDates.dateTime("EEE, MMM d", Locale.US)
private val dayShortYearFormat get() = DisplayDates.dateTime("EEE, MMM d, yyyy", Locale.US)
private val monthFormat get() = DisplayDates.dateTime("MMMM yyyy", Locale.US)
private val clockFormat get() = DisplayDates.dateTime("h:mm a", Locale.US)
private val titleDateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

internal fun parseNoteDay(date: String): LocalDate? = runCatching { LocalDate.parse(date) }.getOrNull()

/** "Monday, Oct 12, 2026" */
internal fun formatDayFull(date: String): String = parseNoteDay(date)?.format(dayFullFormat) ?: date

/** "Mon, Oct 12" this year, "Mon, Oct 12, 2025" otherwise */
internal fun formatDayShort(date: String): String {
    val day = parseNoteDay(date) ?: return date
    return if (day.year == LocalDate.now().year) day.format(dayShortFormat) else day.format(dayShortYearFormat)
}

/** "October 2026" (month headers) */
internal fun formatMonth(date: String): String = parseNoteDay(date)?.format(monthFormat) ?: date

/** "1:39 PM" */
internal fun formatClock(timeMillis: Long): String = runCatching {
    Instant.ofEpochMilli(timeMillis).atZone(ZoneId.systemDefault()).toLocalTime().format(clockFormat)
}.getOrDefault("")

internal fun pagesLabel(count: Int): String = when (count) {
    0 -> uiText(R.string.label_no_pages)
    1 -> uiText(R.string.label_1_page)
    else -> uiText(R.string.label_pages, count)
}

internal fun plural(count: Int, one: String, many: String = if (isSimplifiedChinese()) one else one + "s"): String =
    if (com.boox.day.i18n.isSimplifiedChinese()) "$count$one" else if (count == 1) "1 $one" else "$count $many"

/** "Mon, Oct 12 · 1:39 PM · 1 page" ([withDay]) or "1:39 PM · 1 page" */
internal fun noteMetaLine(note: BooxNoteIndex, withDay: Boolean, fullDay: Boolean = false): String = buildList {
    if (withDay) add(if (fullDay) formatDayFull(note.originalDate) else formatDayShort(note.originalDate))
    formatClock(note.originalTimestamp).takeIf { it.isNotEmpty() }?.let(::add)
    add(pagesLabel(note.pageCount))
}.joinToString(" · ")

/** "Wed, Oct 14 · 8:45 AM" ([withDay]) or "8:45 AM" / "All day" */
internal fun eventWhen(event: CalendarEvent, withDay: Boolean): String {
    val time = if (event.isAllDay) uiText(R.string.label_all_day) else formatClock(event.startTime)
    return if (withDay) "${formatDayShort(event.dayId)} · $time" else time
}

private fun durationText(minutes: Long): String {
    if (minutes < 60) return uiText(R.string.label_min, minutes.coerceAtLeast(1))
    val hours = minutes / 60
    val rest = minutes % 60
    return if (rest == 0L || hours >= 3) uiText(R.string.label_h_2, hours) else uiText(R.string.label_h_min, hours, rest)
}

/**
 * Where an event sits relative to a note, from the note's point of view:
 * "2 days after this note", "ended 3 h before the note", "the note was written during it".
 */
internal fun eventRelationToNote(note: BooxNoteIndex, event: CalendarEvent): String? {
    val noteDay = parseNoteDay(note.originalDate)
    val eventDay = parseNoteDay(event.dayId)
    if (noteDay != null && eventDay != null && noteDay != eventDay) {
        val days = abs(ChronoUnit.DAYS.between(noteDay, eventDay))
        val span = if (days == 1L) uiText(R.string.label_1_day) else uiText(R.string.label_days_2, days)
        return if (eventDay.isAfter(noteDay)) uiText(R.string.dialog_after_this_note, span) else uiText(R.string.dialog_before_this_note, span)
    }
    if (event.isAllDay) return null
    val noteTime = note.originalTimestamp
    val end = event.endTime ?: event.startTime
    return when {
        noteTime in event.startTime..end -> uiText(R.string.dialog_written_during_it)
        end < noteTime -> uiText(R.string.dialog_ended_before_the_note, durationText((noteTime - end) / 60_000))
        else -> uiText(R.string.dialog_starts_after_the_note, durationText((event.startTime - noteTime) / 60_000))
    }
}

/** "Likely" or "Maybe" (the only levels suggestions show) */
internal fun confidenceWord(confidence: LinkConfidence): String =
    if (confidence == LinkConfidence.HIGH) uiText(R.string.label_likely) else uiText(R.string.label_maybe)

/**
 * Why Smart Link suggests this event, in words that match what the user can see: when the note was
 * written relative to the event, and the word they share when the titles matched ([titleTerm]).
 */
internal fun suggestionReason(suggestion: CrossDayLinkSuggestion, titleTerm: String?): String {
    val reasons = suggestion.matchReasons
    val days = abs(suggestion.dayOffset)
    val span = if (days == 1) uiText(R.string.label_1_day) else uiText(R.string.label_days_2, days)
    val timing = when {
        // dayOffset > 0: the event is after the note's day
        suggestion.dayOffset > 0 -> uiText(R.string.dialog_written_before_the_event, span)
        suggestion.dayOffset < 0 -> uiText(R.string.dialog_written_after_the_event, span)
        MatchReason.DURING_EVENT in reasons -> uiText(R.string.dialog_written_during_the_event)
        MatchReason.SHORTLY_AFTER_EVENT in reasons -> uiText(R.string.dialog_written_soon_after_the_event)
        MatchReason.SHORTLY_BEFORE_EVENT in reasons -> uiText(R.string.dialog_written_shortly_before_the_event)
        else -> uiText(R.string.label_same_day_3)
    }
    return (listOf(timing) + suggestionSignals(suggestion, titleTerm)).take(3).joinToString(" · ")
}

/** The reasons beyond timing, for where the note's time beside the event already says that */
internal fun suggestionSignals(suggestion: CrossDayLinkSuggestion, titleTerm: String?): List<String> {
    val reasons = suggestion.matchReasons
    return buildList {
        if (titleTerm != null) add(uiText(R.string.label_both_mention, titleTerm))
        when {
            MatchReason.SEMANTIC_CONTEXT_MATCH in reasons -> add(uiText(R.string.label_similar_content))
            MatchReason.SEMANTIC_GROUP_MATCH in reasons -> add(uiText(R.string.dialog_similar_topic_words))
        }
        if (MatchReason.SPARSE_CONTEXT in reasons) add(uiText(R.string.dialog_few_other_events_nearby))
        if (MatchReason.WEEKDAY_PATTERN in reasons) add(uiText(R.string.label_same_weekday))
    }
}

/** A note's day when its title only repeats it: "Nov 4, 2026" needs no "Wed, Nov 4" under it */
internal fun titleIsItsDate(note: BooxNoteIndex): Boolean {
    val day = parseNoteDay(note.originalDate) ?: return false
    return note.title.trim().equals(day.format(titleDateFormat), ignoreCase = true)
}

// ═══════════════════════════════════════════════════════════════════════════
// SUGGESTION CACHE
// ═══════════════════════════════════════════════════════════════════════════

/**
 * Smart Link suggestions for this app session, from BooxNoteIndexer.suggestLinks (one engine for the
 * lists, the note pane and the Suggestions view). Kept between dialog opens; cleared when the notes or
 * the calendar change ([signature]).
 */
internal object BooxNotesSuggestionCache {
    /** noteId -> suggestions (Strong / Possible, best first); notes without one are absent */
    val byNote = mutableStateMapOf<String, List<CrossDayLinkSuggestion>>()

    /** Notes scored at least once since the last reset (absent from [byNote] = no suggestion) */
    val scored = mutableSetOf<String>()

    /** True once every note has been scored */
    var allScored = false

    /** Goes up with every store: a note scored with no suggestion changes [byNote] not at all */
    var revision by mutableIntStateOf(0)
        private set

    var signature: String? = null

    fun resetIfChanged(newSignature: String) {
        if (signature != newSignature) {
            byNote.clear()
            scored.clear()
            allScored = false
            signature = newSignature
            revision++
        }
    }

    fun store(noteIds: Collection<String>, results: Map<String, List<CrossDayLinkSuggestion>>) {
        noteIds.forEach { id ->
            val suggestions = results[id]
            if (suggestions.isNullOrEmpty()) byNote.remove(id) else byNote[id] = suggestions
            scored.add(id)
        }
        revision++
    }

    fun best(noteId: String): CrossDayLinkSuggestion? = byNote[noteId]?.firstOrNull()
}

/** Fastest the suggestions progress repaints (each repaint refreshes part of the e-ink panel) */
internal const val PROGRESS_REPAINT_MS = 500L

/** The line under the suggestions progress bar: what Smart Link is doing right now */
internal fun findingStepText(progress: SmartLinkProgress?, isScanning: Boolean): String {
    if (progress == null) return if (isScanning) uiText(R.string.dialog_checking_for_new_boox_notes) else uiText(R.string.label_getting_ready)
    val count = if (progress.total > 0) uiText(R.string.label_of_4, progress.done, progress.total) else ""
    return when (progress.step) {
        SmartLinkProgress.Step.READING_EVENTS -> uiText(R.string.dialog_reading_your_calendar)
        SmartLinkProgress.Step.READING_NOTES -> uiText(R.string.dialog_reading_your_notes)
        SmartLinkProgress.Step.READING_EVENT_DETAILS -> uiText(R.string.dialog_reading_event_details, count)
        SmartLinkProgress.Step.COMPARING -> uiText(R.string.dialog_comparing_notes_with_events, count)
    }
}

// ═══════════════════════════════════════════════════════════════════════════
// PAGE THUMBNAILS
// ═══════════════════════════════════════════════════════════════════════════

/**
 * First-page thumbnails: rendered one at a time (native BOOX rendering), scaled down, and kept in a
 * small cache so a long list never holds full-size page bitmaps. One size everywhere, so one cached
 * picture serves every list. [renderLock] also guards the big page: the native code has no lock.
 */
internal object BooxNoteThumbnails {
    private val coordinator = BooxNotePreviewCoordinator()
    val renderLock = Mutex()
    private val cache = LruCache<String, Bitmap>(120)

    private fun key(note: BooxNoteIndex, widthPx: Int) = "${note.uniqueId}:${note.shapeFileModified}:$widthPx"

    fun cached(notes: List<BooxNoteIndex>, widthPx: Int): Map<String, Bitmap> =
        notes.mapNotNull { note -> cache.get(key(note, widthPx))?.let { note.uniqueId to it } }.toMap()

    suspend fun load(note: BooxNoteIndex, widthPx: Int): Bitmap? {
        val key = key(note, widthPx)
        cache.get(key)?.let { return it }
        return renderLock.withLock {
            cache.get(key) ?: run {
                val preview = runCatching { coordinator.loadPreview(note, 0) }.getOrNull()
                val full = (preview as? BooxNotePreviewResult.ImagePreview)?.bitmap ?: return@run null
                val height = (full.height * widthPx / full.width.toFloat()).roundToInt().coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(full, widthPx, height, true)
                if (small != full) full.recycle()
                cache.put(key, small)
                small
            }
        }
    }
}

/** A page's thumbnail as a small bordered sheet (empty while loading or when it can't render). */
@Composable
internal fun NoteThumbnailSheet(
    bitmap: Bitmap?,
    description: String,
    modifier: Modifier = Modifier,
    width: Dp = EInkTheme.BooxNotes.cardThumbWidth,
    height: Dp = EInkTheme.BooxNotes.cardThumbHeight,
    onClick: (() -> Unit)? = null
) {
    val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
    Box(
        modifier = modifier
            .size(width, height)
            .background(EInkTheme.Colors.background)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary)
            .then(if (onClick != null) Modifier.noRippleClickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = description,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(2.dp)
            )
        }
    }
}

/** A single note's thumbnail, loaded on its own (cards in a list load a page's worth at once) */
@Composable
internal fun NotePageThumbnail(
    note: BooxNoteIndex,
    modifier: Modifier = Modifier,
    width: Dp = EInkTheme.BooxNotes.cardThumbWidth,
    height: Dp = EInkTheme.BooxNotes.cardThumbHeight,
    onClick: (() -> Unit)? = null
) {
    val widthPx = with(LocalDensity.current) { EInkTheme.BooxNotes.cardThumbWidth.roundToPx() }
    val bitmap by produceState<Bitmap?>(initialValue = null, note.uniqueId, note.shapeFileModified, widthPx) {
        value = BooxNoteThumbnails.load(note, widthPx)
    }
    NoteThumbnailSheet(bitmap, uiText(R.string.dialog_first_page_of, note.title), modifier, width, height, onClick)
}

// ═══════════════════════════════════════════════════════════════════════════
// SMALL CONTROLS
// ═══════════════════════════════════════════════════════════════════════════

/** Two or more options in one bordered row; the selected one is filled (ModernDialog.SegmentedControl). */
@Composable
internal fun BooxNotesSegmented(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = EInkTheme.ModernDialog.SegmentedControl
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
    Row(
        modifier = modifier
            .height(theme.height)
            .border(theme.borderWidth, theme.borderColor, shape)
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .background(if (selected) theme.backgroundSelected else theme.background)
                    .noRippleClickable { if (!selected) onSelect(index) }
                    .padding(horizontal = EInkTheme.Global.padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    fontSize = EInkTheme.BooxNotes.segmentFontSize,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) theme.textColorSelected else theme.textColor,
                    maxLines = 1
                )
            }
            if (index < options.lastIndex) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(theme.borderWidth)
                        .background(theme.borderColor)
                )
            }
        }
    }
}

/** "Likely" (filled) or "Maybe" (outlined) */
@Composable
internal fun ConfidenceTag(confidence: LinkConfidence, modifier: Modifier = Modifier) {
    val strong = confidence == LinkConfidence.HIGH
    val shape = RoundedCornerShape(EInkTheme.Global.spacingSmall)
    Box(
        modifier = modifier
            .background(if (strong) EInkTheme.Colors.primary else EInkTheme.Colors.background, shape)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, shape)
            .padding(horizontal = EInkTheme.Global.paddingSmall, vertical = 2.dp)
    ) {
        Text(
            text = confidenceWord(confidence),
            fontSize = EInkTheme.BooxNotes.labelFontSize,
            fontWeight = FontWeight.Bold,
            color = if (strong) EInkTheme.Colors.background else EInkTheme.Colors.primary
        )
    }
}

/** Outlined track with a black fill: no grey fills on e-ink */
@Composable
internal fun BooxNotesProgressBar(progress: Float, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .height(EInkTheme.BooxNotes.progressHeight)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary)
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .background(EInkTheme.Colors.primary)
        )
    }
}

/** What the last change did, with a way to undo it (shown at the bottom of the dialog) */
internal data class BooxNotesMessage(
    val text: String,
    /** The one note it is about: it stays while that note is on show */
    val noteId: String? = null,
    val undo: (suspend () -> Unit)? = null
)

@Composable
internal fun BooxNotesMessageBar(
    message: BooxNotesMessage,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = EInkTheme.Button.height + 10.dp)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .padding(start = EInkTheme.Global.paddingMedium, end = EInkTheme.Global.spacingSmall, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
    ) {
        Text(
            text = message.text,
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (message.undo != null) {
            // Full 44dp Undo touch target (Phase 4 / Decision D3 P7)
            EinkSecondaryButton(text = uiText(R.string.label_undo_2), onClick = onUndo, height = EInkTheme.Button.height)
        }
    }
}

/** Back (when there is somewhere to go), the place's title, what it needs, and the X */
@Composable
internal fun BooxNotesBar(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    closeModifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(EInkTheme.Global.touchTarget),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .size(EInkTheme.Global.touchTarget)
                    .noRippleClickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = uiText(R.string.label_back),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(EInkTheme.Global.iconSize)
                )
            }
        }
        Text(
            text = title,
            fontSize = EInkTheme.BooxNotes.titleFontSize,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        trailing()
        DialogCloseButton(onClose = onClose, modifier = closeModifier)
    }
}

/** A stripe in a calendar's colour down the left edge, on colour screens (see ScreenColour) */
internal fun Modifier.calendarStripe(color: Color?): Modifier =
    if (color == null) this else drawBehind {
        drawRect(color, topLeft = Offset.Zero, size = Size(8.dp.toPx(), size.height))
    }

/** Left padding that leaves room for the stripe, the same on every card so their edges line up */
internal val cardStartPadding: Dp get() = if (ScreenColour.isColourScreen) 16.dp else 8.dp
