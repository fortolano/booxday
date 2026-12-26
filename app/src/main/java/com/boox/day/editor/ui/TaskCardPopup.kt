package com.boox.day.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.R
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.RecurringTaskDraft
import com.boox.day.data.db.RecurringTaskTemplate
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskDueDates
import com.boox.day.ui.components.DisabledReason
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.keyboardHeight
import com.boox.day.ui.dialogs.ActionButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Task card (31 Oct 2026, task dialogs review option B; first built as plan T3 / 13.3): opened from
 * a row's chevron, or at its Due screen from the row's calendar icon. The main list shows each
 * setting's value; tapping a line opens that one setting inside the same popup, and Back returns to
 * the list, so no popup opens on top of another. Only shows values and calls back; MainScreen does
 * the work through the repository.
 *
 * Saving: priority and reminder save on tap; Due, Repeat and Other time need Save; Back keeps the
 * old value. E-ink: Popup (no Dialog), no ripples, ≥44 dp targets, buttons per DIALOG_RULEBOOK.
 */
enum class TaskCardScreen(private val titleRes: Int) {
    Main(0), Text(R.string.label_text), Due(R.string.label_due_date), Reminder(R.string.label_reminder), ReminderTime(R.string.label_reminder_time),
    Repeat(R.string.label_repeat), RepeatStart(R.string.label_repeat_starts), RepeatEnd(R.string.label_repeat_ends), Subtasks(R.string.label_subtasks_2),
    List(R.string.label_task_list);

    val title: String get() = if (titleRes == 0) "" else uiText(titleRes)

    /** Where Back goes; null on the main list (Back closes the card). */
    val parent: TaskCardScreen?
        get() = when (this) {
            Main -> null
            ReminderTime -> Reminder
            RepeatStart, RepeatEnd -> Repeat
            else -> Main
        }
}

data class TaskCardSubtask(val words: String, val done: Boolean)

/** What the task card shows besides the task row itself (loaded when the card opens). */
data class TaskCardData(
    val task: Task,
    val template: RecurringTaskTemplate?,
    /** Why this task can't repeat (subtask, has subtasks, no words), or null. */
    val repeatBlockedReason: String?,
    val subtasks: List<TaskCardSubtask>,
    /** The parent task's words, for a subtask. */
    val parentWords: String?,
    val startScreen: TaskCardScreen = TaskCardScreen.Main,
    /** The task's Google Tasks list (task sync, owner decisions 47 and 53); null hides the List line. */
    val list: TaskCardList? = null
)

data class TaskCardList(
    /** The lists BooxDay syncs: id to name. */
    val lists: List<Pair<String, String>>,
    /** The list it is in, or goes to when it first syncs. */
    val currentId: String?,
    /** Why it can't be changed here ("with its main task"), or null. */
    val fixedReason: String? = null,
    /** The list it is being moved to right now (owner decision 57), or null. */
    val movingToId: String? = null,
    /** The service, for the List screen's title ("Google Tasks list", "Nextcloud list"; owner decision 68). */
    val serviceName: String = "Google Tasks"
)

class TaskCardActions(
    val onEditText: () -> Unit,
    /** Turn recognized handwriting into typed text; null when there is nothing to convert. */
    val onConvertToText: (() -> Unit)?,
    val onPriorityChange: (String) -> Unit,
    val onSaveDue: (LocalDate) -> Unit,
    val onClearDue: () -> Unit,
    /** Go to that day on the Tasks page; null hides Show Day. */
    val onShowDay: ((LocalDate) -> Unit)?,
    /** Minutes after midnight, or null for the usual time (Preferences). */
    val onReminderChange: (Int?) -> Unit,
    val onSaveRepeat: (RecurringTaskDraft) -> Unit,
    /** Pause or resume the series; null when the task doesn't repeat. */
    val onPauseRepeat: (() -> Unit)?,
    /** Stop the series (asks first; tasks already made stay); null when the task doesn't repeat. */
    val onStopRepeat: (() -> Unit)?,
    /** AI break-down into subtasks; null hides it. */
    val onBreakDown: (() -> Unit)?,
    val onDelete: () -> Unit,
    val onMove: () -> Unit,
    val onDismiss: () -> Unit,
    /** "Move", or "Copy" for subtasks (they move with their parent). */
    val moveLabel: String = uiText(R.string.label_move),
    /** Move the task to that Google Tasks list (its subtasks along); null: can't be changed. */
    val onListChange: ((String) -> Unit)? = null
)

@Composable
fun TaskCardPopup(
    data: TaskCardData,
    /** Typed or AI-converted text (null for handwriting). */
    titleText: String?,
    /** Text recognized from the row's handwriting, when any. */
    recognizedText: String?,
    defaultReminderMinuteOfDay: Int,
    actions: TaskCardActions
) {
    var screen by remember(data.task.id, data.startScreen) { mutableStateOf(data.startScreen) }
    Popup(
        alignment = Alignment.Center,
        // The content fills the window, so this is the Back key only: one screen up, then close
        onDismissRequest = { screen.parent?.let { screen = it } ?: actions.onDismiss() },
        properties = PopupProperties(focusable = true, dismissOnBackPress = true)
    ) {
        val keyboard = keyboardHeight()
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = keyboard)
                .noRippleClickable { actions.onDismiss() },
            contentAlignment = Alignment.Center
        ) {
            val availableMaxHeight = minOf(
                EInkTheme.PopupOverlay.maxHeight,
                (maxHeight - 24.dp).coerceAtLeast(220.dp)
            )
            TaskCardContent(
                data = data,
                titleText = titleText,
                recognizedText = recognizedText,
                defaultReminderMinuteOfDay = defaultReminderMinuteOfDay,
                screen = screen,
                onScreen = { screen = it },
                actions = actions,
                maxHeight = availableMaxHeight,
                modifier = Modifier.padding(horizontal = 16.dp).noRippleClickable { }  // taps inside don't close
            )
        }
    }
}

/** The card without its popup (render tests draw this). */
@Composable
fun TaskCardContent(
    data: TaskCardData,
    titleText: String?,
    recognizedText: String?,
    defaultReminderMinuteOfDay: Int,
    screen: TaskCardScreen,
    onScreen: (TaskCardScreen) -> Unit,
    actions: TaskCardActions,
    modifier: Modifier = Modifier,
    today: LocalDate = LocalDate.now(),
    maxHeight: Dp = EInkTheme.PopupOverlay.maxHeight,
    isPalma: Boolean = LayoutProfiles.isPalmaScreen
) {
    val task = data.task
    val taskDay = TaskDueDates.toLocalDate(task.dayDate) ?: today
    // Repeat edits are shared by the Repeat, Starts and Ends screens; fresh each time Repeat opens from the list
    var repeatForm by remember(task.id, data.template) { mutableStateOf(RepeatForm.of(data.template, taskDay)) }
    val go: (TaskCardScreen) -> Unit = { next ->
        if (next == TaskCardScreen.Repeat && screen == TaskCardScreen.Main) repeatForm = RepeatForm.of(data.template, taskDay)
        onScreen(next)
    }
    val words = titleText ?: recognizedText
    val subtitle = words ?: uiText(R.string.label_handwritten_task)
    val borderWidth = if (isPalma) EInkTheme.Palma.taskCardBorderWidth else EInkTheme.ModernDialog.borderWidth
    val cardPadding = if (isPalma) EInkTheme.Palma.taskCardPadding else EInkTheme.ModernDialog.padding
    val labelWidth = if (isPalma) EInkTheme.Palma.taskCardLabelWidth else LABEL_WIDTH

    CompositionLocalProvider(LocalTaskCardLabelWidth provides labelWidth) {
    Column(
        modifier = modifier
            .widthIn(max = EInkTheme.PopupOverlay.width)
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .border(borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .padding(cardPadding)
    ) {
        when (screen) {
            TaskCardScreen.Main -> {
                val dayLine = uiText(R.string.label_on) + taskDay.format(LONG_DAY) +
                    (data.parentWords?.let { uiText(R.string.label_subtask_of, it) } ?: "")
                Header(title = words ?: uiText(R.string.label_handwritten_task), subtitle = dayLine, italic = titleText == null && words != null)
                Body { MainList(data, titleText, defaultReminderMinuteOfDay, today, go, actions) }
                Footer3(actions.onDismiss, uiText(R.string.label_close), actions.onDelete, uiText(R.string.label_delete), actions.onMove, actions.moveLabel)
            }
            TaskCardScreen.Text -> {
                Header(screen.title, subtitle)
                Body {
                    if (recognizedText != null) {
                        Note(uiText(R.string.writing_read_from_your_handwriting))
                        Box(
                            Modifier.fillMaxWidth()
                                .border(1.dp, EInkTheme.Colors.borderStrong, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                                .padding(12.dp)
                        ) {
                            Text(recognizedText, fontSize = EInkTheme.Typography.bodyLarge, fontStyle = FontStyle.Italic, color = EInkTheme.Colors.primary)
                        }
                        Note(uiText(R.string.writing_convert_to_text_puts_these_words_in_as))
                    } else {
                        Note(uiText(R.string.writing_no_words_have_been_read_from_this_handwriting))
                    }
                }
                val convert = actions.onConvertToText
                if (convert != null) {
                    Footer3({ go(TaskCardScreen.Main) }, uiText(R.string.label_back), actions.onEditText, uiText(R.string.label_edit_text), convert, uiText(R.string.writing_convert_to_text))
                } else {
                    Footer2({ go(TaskCardScreen.Main) }, uiText(R.string.label_back), actions.onEditText, uiText(R.string.label_edit_text))
                }
            }
            TaskCardScreen.Due -> DueScreen(task, subtitle, today, go, actions)
            TaskCardScreen.Reminder -> ReminderScreen(task, subtitle, defaultReminderMinuteOfDay, go, actions)
            TaskCardScreen.ReminderTime -> ReminderTimeScreen(task, subtitle, go, actions)
            TaskCardScreen.Repeat -> RepeatScreen(data, subtitle, repeatForm, { repeatForm = it }, go, actions)
            TaskCardScreen.RepeatStart -> {
                var picked by remember { mutableStateOf<LocalDate?>(repeatForm.start) }
                Header(screen.title, subtitle)
                Body { MonthGrid(picked, today) { picked = it } }
                Footer2({ go(TaskCardScreen.Repeat) }, uiText(R.string.label_back), {
                    picked?.let { repeatForm = repeatForm.withStart(it) }
                    go(TaskCardScreen.Repeat)
                }, uiText(R.string.label_use_date), enabled = picked != null, reason = uiText(R.string.writing_tap_a_day_first))
            }
            TaskCardScreen.RepeatEnd -> {
                var picked by remember { mutableStateOf(repeatForm.end) }
                Header(screen.title, subtitle)
                Body { MonthGrid(picked, today, initialMonth = picked ?: repeatForm.start) { picked = it } }
                Footer3({ go(TaskCardScreen.Repeat) }, uiText(R.string.label_back), {
                    repeatForm = repeatForm.copy(end = null)
                    go(TaskCardScreen.Repeat)
                }, uiText(R.string.writing_no_end_date), {
                    repeatForm = repeatForm.copy(end = picked)
                    go(TaskCardScreen.Repeat)
                }, uiText(R.string.label_use_date), enabled = picked != null && !picked!!.isBefore(repeatForm.start),
                    reason = if (picked == null) uiText(R.string.writing_tap_a_day_first) else uiText(R.string.writing_pick_a_day_on_or_after_the_start))
            }
            TaskCardScreen.List -> data.list?.let { ListScreen(it, subtitle, go, actions) }
            TaskCardScreen.Subtasks -> {
                Header(screen.title, subtitle)
                Body {
                    if (data.subtasks.isNotEmpty()) {
                        data.subtasks.forEach { SubtaskLine(it) }
                        Note(uiText(R.string.writing_they_are_the_rows_under_this_task_on))
                    } else {
                        Note(uiText(R.string.writing_no_subtasks_yet_break_down_asks_ai_to))
                    }
                }
                val breakDown = actions.onBreakDown
                if (breakDown != null) Footer2({ go(TaskCardScreen.Main) }, uiText(R.string.label_back), breakDown, uiText(R.string.label_break_down_2))
                else Footer1({ go(TaskCardScreen.Main) }, uiText(R.string.label_back))
            }
        }
    }
    }
}

// ---- Screens ------------------------------------------------------------------------------------------

@Composable
private fun MainList(
    data: TaskCardData,
    titleText: String?,
    defaultReminderMinuteOfDay: Int,
    today: LocalDate,
    go: (TaskCardScreen) -> Unit,
    actions: TaskCardActions
) {
    val task = data.task
    // Typed tasks go straight to the typing popup; handwriting gets the Text screen (Convert to Text)
    ValueLine(uiText(R.string.label_text), if (titleText != null) uiText(R.string.label_typed) else uiText(R.string.label_handwritten)) {
        if (titleText != null) actions.onEditText() else go(TaskCardScreen.Text)
    }
    PriorityLine(task.priority, actions.onPriorityChange)
    val due = TaskDueDates.toLocalDate(task.dueDay)
    val overdue = TaskDueDates.isOverdue(task.dueDay, task.isCompleted, today.toString())
    ValueLine(
        uiText(R.string.label_due_3),
        due?.let { if (overdue) uiText(R.string.label_overdue, it.format(SHORT_DAY)) else it.format(SHORT_DAY) } ?: uiText(R.string.label_none),
        bold = overdue
    ) { go(TaskCardScreen.Due) }
    if (due != null) {
        val custom = task.reminderMinuteOfDay
        ValueLine(uiText(R.string.label_reminder), custom?.let { formatMinuteOfDay(it) } ?: uiText(R.string.label_usual_time, formatMinuteOfDay(defaultReminderMinuteOfDay))) {
            go(TaskCardScreen.Reminder)
        }
    }
    val taskDay = TaskDueDates.toLocalDate(task.dayDate) ?: today
    ValueLine(uiText(R.string.label_repeat), data.template?.let { taskRepeatLabel(it, taskDay) } ?: uiText(R.string.label_off)) { go(TaskCardScreen.Repeat) }
    if (data.subtasks.isNotEmpty() || actions.onBreakDown != null) {
        val done = data.subtasks.count { it.done }
        ValueLine(uiText(R.string.label_subtasks_2), if (data.subtasks.isEmpty()) uiText(R.string.label_none) else uiText(R.string.label_done_2, data.subtasks.size, done)) {
            go(TaskCardScreen.Subtasks)
        }
    }
    data.list?.let { list ->
        val name = list.lists.firstOrNull { it.first == list.currentId }?.second ?: uiText(R.string.label_none)
        val moving = list.movingToId?.let { id -> list.lists.firstOrNull { it.first == id }?.second }
        if (moving != null) InfoLine(uiText(R.string.label_list), uiText(R.string.label_moving_to, moving))
        else if (list.fixedReason == null && actions.onListChange != null) ValueLine(uiText(R.string.label_list), name) { go(TaskCardScreen.List) }
        else InfoLine(uiText(R.string.label_list), list.fixedReason?.let { "$name ($it)" } ?: name)
    }
}

/** The task lists BooxDay syncs; picking one moves the task there (owner decision 47). */
@Composable
private fun ColumnScope.ListScreen(list: TaskCardList, subtitle: String, go: (TaskCardScreen) -> Unit, actions: TaskCardActions) {
    Header(uiText(R.string.label_list_2, list.serviceName), subtitle)
    for ((id, name) in list.lists) {
        ChoiceLine(name, id == list.currentId) {
            if (id != list.currentId) actions.onListChange?.invoke(id)
            go(TaskCardScreen.Main)
        }
    }
    Footer1({ go(TaskCardScreen.Main) }, uiText(R.string.label_back))
}

@Composable
private fun ColumnScope.DueScreen(task: Task, subtitle: String, today: LocalDate, go: (TaskCardScreen) -> Unit, actions: TaskCardActions) {
    val saved = TaskDueDates.toLocalDate(task.dueDay)
    var picked by remember(task.id) { mutableStateOf(saved) }
    Header(TaskCardScreen.Due.title, subtitle)
    Body {
        Row(Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
            Text(
                picked?.let { "${it.format(SHORT_DAY)} · ${relativeDay(it, today)}" } ?: uiText(R.string.writing_no_due_date),
                fontSize = EInkTheme.Typography.bodyLarge, fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary, modifier = Modifier.weight(1f)
            )
            val showDay = actions.onShowDay
            val day = picked
            if (showDay != null && day != null) EinkSecondaryButton(text = uiText(R.string.label_show_day), onClick = { showDay(day) })
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(uiText(R.string.label_today) to today, uiText(R.string.label_tomorrow) to today.plusDays(1), uiText(R.string.label_next_week) to today.plusWeeks(1)).forEach { (label, day) ->
                Chip(label, picked == day, Modifier.weight(1f)) { picked = day }
            }
        }
        Thin()
        MonthGrid(picked, today) { picked = it }
    }
    val save = { picked?.let { actions.onSaveDue(it) }; go(TaskCardScreen.Main) }
    val canSave = picked != null && picked != saved
    val reason = if (picked == null) uiText(R.string.writing_tap_a_day_first) else uiText(R.string.writing_that_s_already_the_due_date)
    if (saved != null) {
        Footer3({ go(TaskCardScreen.Main) }, uiText(R.string.label_back), { actions.onClearDue(); go(TaskCardScreen.Main) }, uiText(R.string.writing_remove_due_date), save, uiText(R.string.label_save), enabled = canSave, reason = reason)
    } else {
        Footer2({ go(TaskCardScreen.Main) }, uiText(R.string.label_back), save, uiText(R.string.label_save), enabled = canSave, reason = reason)
    }
}

private val REMINDER_PRESETS = listOf(8 * 60, 12 * 60, 15 * 60)

@Composable
private fun ColumnScope.ReminderScreen(
    task: Task, subtitle: String, defaultReminderMinuteOfDay: Int, go: (TaskCardScreen) -> Unit, actions: TaskCardActions
) {
    val custom = task.reminderMinuteOfDay
    val pick = { minute: Int? -> actions.onReminderChange(minute); go(TaskCardScreen.Main) }
    Header(TaskCardScreen.Reminder.title, subtitle)
    Body {
        val due = TaskDueDates.toLocalDate(task.dueDay)
        Note(due?.let { uiText(R.string.writing_on_the_due_day_at, it.format(SHORT_DAY)) } ?: uiText(R.string.writing_on_the_due_day_at_2))
        Thin()
        ChoiceLine(uiText(R.string.label_usual_time_2, formatMinuteOfDay(defaultReminderMinuteOfDay)), custom == null) { pick(null) }
        REMINDER_PRESETS.forEach { preset -> ChoiceLine(formatMinuteOfDay(preset), custom == preset) { pick(preset) } }
        val other = custom != null && custom !in REMINDER_PRESETS
        ChoiceLine(uiText(R.string.label_other_time), other, trailing = if (other) formatMinuteOfDay(custom!!) else "") { go(TaskCardScreen.ReminderTime) }
    }
    Footer1({ go(TaskCardScreen.Main) }, uiText(R.string.label_back))
}

@Composable
private fun ColumnScope.ReminderTimeScreen(task: Task, subtitle: String, go: (TaskCardScreen) -> Unit, actions: TaskCardActions) {
    val current = task.reminderMinuteOfDay
    var hour by remember(task.id) { mutableStateOf(current?.div(60)?.takeIf { it in 6..21 }) }
    var minute by remember(task.id) { mutableStateOf(current?.rem(60)?.takeIf { it % 15 == 0 }) }
    Header(TaskCardScreen.ReminderTime.title, subtitle)
    Body {
        Note(uiText(R.string.label_hour))
        (6..21).chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { h -> Chip(formatHour(h), hour == h, Modifier.weight(1f)) { hour = h } }
            }
        }
        Note(uiText(R.string.label_minutes))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0, 15, 30, 45).forEach { m -> Chip(":%02d".format(m), minute == m, Modifier.weight(1f)) { minute = m } }
        }
    }
    val h = hour
    val m = minute
    Footer2(
        { go(TaskCardScreen.Reminder) }, uiText(R.string.label_back),
        { if (h != null && m != null) { actions.onReminderChange(h * 60 + m); go(TaskCardScreen.Main) } },
        if (h != null && m != null) uiText(R.string.label_set, formatMinuteOfDay(h * 60 + m)) else uiText(R.string.label_set_time),
        enabled = h != null && m != null,
        reason = uiText(R.string.writing_pick_an_hour_and_minutes_first)
    )
}

@Composable
private fun ColumnScope.RepeatScreen(
    data: TaskCardData,
    subtitle: String,
    form: RepeatForm,
    onForm: (RepeatForm) -> Unit,
    go: (TaskCardScreen) -> Unit,
    actions: TaskCardActions
) {
    val series = data.template
    val blocked = data.repeatBlockedReason != null && series == null
    Header(TaskCardScreen.Repeat.title, subtitle)
    Body {
        if (blocked) {
            Note(data.repeatBlockedReason ?: "")
            return@Body
        }
        RepeatChoice.entries.forEach { choice ->
            ChoiceLine(repeatChoiceLabel(choice, form), form.choice == choice) { onForm(form.copy(choice = choice)) }
            if (choice == RepeatChoice.SOME_DAYS && form.choice == RepeatChoice.SOME_DAYS) {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DayOfWeek.entries.forEach { day ->
                        val on = day.value in form.days
                        Chip(day.getDisplayName(TextStyle.SHORT, DisplayDates.locale(Locale.getDefault())), on, Modifier.weight(1f), padding = 0.dp) {
                            onForm(form.copy(days = if (on) form.days - day.value else (form.days + day.value).sorted()))
                        }
                    }
                }
                Thin()
            }
        }
        if (form.choice != RepeatChoice.OFF) {
            ValueLine(uiText(R.string.label_starts), form.start.format(SHORT_DAY)) { go(TaskCardScreen.RepeatStart) }
            ValueLine(uiText(R.string.label_ends), form.end?.format(SHORT_DAY) ?: uiText(R.string.label_never)) { go(TaskCardScreen.RepeatEnd) }
        }
    }
    val back = { go(TaskCardScreen.Main) }
    if (blocked) {
        Footer1(back, uiText(R.string.label_back))
        return
    }
    val canSave = when (form.choice) {
        RepeatChoice.OFF -> series != null  // Off on a series stops it (asks first)
        RepeatChoice.SOME_DAYS -> form.days.isNotEmpty()
        else -> true
    }
    val reason = if (form.choice == RepeatChoice.SOME_DAYS) uiText(R.string.writing_pick_at_least_one_day) else uiText(R.string.writing_choose_how_often_it_repeats)
    val save = {
        val draft = form.toDraft()
        if (draft == null) actions.onStopRepeat?.invoke() else actions.onSaveRepeat(draft)
        go(TaskCardScreen.Main)
    }
    val pause = actions.onPauseRepeat
    if (series != null && pause != null) {
        Footer3(back, uiText(R.string.label_back), { pause(); go(TaskCardScreen.Main) }, if (series.isActive) uiText(R.string.label_pause_repeats) else uiText(R.string.label_resume_repeats), save, uiText(R.string.label_save), enabled = canSave, reason = reason)
    } else {
        Footer2(back, uiText(R.string.label_back), save, uiText(R.string.label_save), enabled = canSave, reason = reason)
    }
}

// ---- Building blocks ----------------------------------------------------------------------------------

private val ROW_HEIGHT = 56.dp
private val LABEL_WIDTH = 110.dp
private val LocalTaskCardLabelWidth = compositionLocalOf { LABEL_WIDTH }
private val SHORT_DAY: DateTimeFormatter get() = DisplayDates.dateTime("EEE, d MMM", Locale.getDefault())
private val LONG_DAY: DateTimeFormatter get() = DisplayDates.dateTime("EEEE, d MMMM", Locale.getDefault())

@Composable
private fun Header(title: String, subtitle: String, italic: Boolean = false) {
    Text(
        title, fontSize = EInkTheme.ModernDialog.titleFontSize, fontWeight = FontWeight.Bold,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        color = EInkTheme.Colors.primary, maxLines = 3, overflow = TextOverflow.Ellipsis
    )
    Spacer(Modifier.height(4.dp))
    Text(subtitle, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.darkGray, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Spacer(Modifier.height(12.dp))
    Divider(color = EInkTheme.Colors.primary, thickness = 1.dp)
}

/** The part between header and buttons; scrolls if a long subtask list or big font makes it too tall. */
@Composable
private fun ColumnScope.Body(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), content = content)
}

@Composable
private fun Thin() = Divider(color = EInkTheme.Colors.borderStrong, thickness = 0.5.dp)

@Composable
private fun Note(text: String) {
    Text(text, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.darkGray, modifier = Modifier.padding(vertical = 10.dp))
}

@Composable
private fun Chevron() {
    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = EInkTheme.Colors.primary, modifier = Modifier.size(EInkTheme.Global.iconSize))
}

@Composable
private fun ValueLine(label: String, value: String, bold: Boolean = false, onClick: () -> Unit) {
    val labelWidth = LocalTaskCardLabelWidth.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT).noRippleClickable { onClick() },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.darkGray, modifier = Modifier.width(labelWidth))
        Text(
            value, fontSize = EInkTheme.Typography.bodyLarge, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            color = EInkTheme.Colors.primary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Chevron()
    }
    Thin()
}

/** Like [ValueLine], for a value that can't be changed here: no arrow, no tap. */
@Composable
private fun InfoLine(label: String, value: String) {
    val labelWidth = LocalTaskCardLabelWidth.current
    Row(Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.darkGray, modifier = Modifier.width(labelWidth))
        Text(
            value, fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.primary,
            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
    Thin()
}

/** One choice of several: a round mark, the chosen one filled. */
@Composable
private fun ChoiceLine(text: String, selected: Boolean, trailing: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT).noRippleClickable { onClick() },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(24.dp).border(2.dp, EInkTheme.Colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(12.dp).background(EInkTheme.Colors.primary, CircleShape))
        }
        Spacer(Modifier.width(14.dp))
        Text(
            text, fontSize = EInkTheme.Typography.bodyLarge, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = EInkTheme.Colors.primary, modifier = Modifier.weight(1f)
        )
        if (trailing != null) {
            Text(trailing, fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.primary)
            Chevron()
        }
    }
    Thin()
}

@Composable
private fun Chip(text: String, selected: Boolean, modifier: Modifier = Modifier, padding: androidx.compose.ui.unit.Dp = 8.dp, onClick: () -> Unit) {
    Box(
        modifier
            .height(EInkTheme.Global.touchTarget)
            .widthIn(min = EInkTheme.Global.touchTarget)
            .background(if (selected) EInkTheme.Colors.primary else EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .border(1.dp, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .noRippleClickable { if (!selected) onClick() }
            .padding(horizontal = padding),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text, fontSize = EInkTheme.Typography.bodyLarge, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) EInkTheme.Colors.white else EInkTheme.Colors.primary, maxLines = 1
        )
    }
}

@Composable
private fun PriorityLine(priority: String, onChange: (String) -> Unit) {
    val labelWidth = LocalTaskCardLabelWidth.current
    Row(Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
        Text(uiText(R.string.label_priority), fontSize = EInkTheme.Typography.bodyLarge, color = EInkTheme.Colors.darkGray, modifier = Modifier.width(labelWidth))
        Row(horizontalArrangement = Arrangement.spacedBy(if (labelWidth < LABEL_WIDTH) 6.dp else 8.dp)) {
            listOf(uiText(R.string.label_none) to "", "A" to "A", "B" to "B", "C" to "C").forEach { (label, value) ->
                Chip(label, priority == value, padding = if (labelWidth < LABEL_WIDTH) 6.dp else 8.dp) { onChange(value) }
            }
        }
    }
    Thin()
}

@Composable
private fun SubtaskLine(subtask: TaskCardSubtask) {
    Row(Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(24.dp)
                .background(if (subtask.done) EInkTheme.Colors.primary else EInkTheme.Colors.background, RoundedCornerShape(4.dp))
                .border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (subtask.done) Icon(Icons.Default.Check, contentDescription = uiText(R.string.label_done), tint = EInkTheme.Colors.white, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(14.dp))
        Text(
            subtask.words, fontSize = EInkTheme.Typography.bodyLarge,
            color = if (subtask.done) EInkTheme.Colors.darkGray else EInkTheme.Colors.primary,
            textDecoration = if (subtask.done) TextDecoration.LineThrough else null,
            maxLines = 2, overflow = TextOverflow.Ellipsis
        )
    }
    Thin()
}

/**
 * Month calendar: opens on the chosen day's month (else today's), 44 dp days, every day shown can be
 * tapped (the next month's first days too), only the weeks the month needs, week start from Settings.
 */
@Composable
internal fun MonthGrid(selected: LocalDate?, today: LocalDate, initialMonth: LocalDate? = null, onPick: (LocalDate) -> Unit) {
    var month by remember { mutableStateOf((initialMonth ?: selected ?: today).withDayOfMonth(1)) }
    Row(Modifier.fillMaxWidth().height(EInkTheme.Global.touchTarget), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(EInkTheme.Global.touchTarget).noRippleClickable { month = month.minusMonths(1) }, contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, uiText(R.string.label_previous_month), tint = EInkTheme.Colors.primary, modifier = Modifier.size(28.dp))
        }
        Text(
            month.format(DisplayDates.dateTime("MMMM yyyy", Locale.getDefault())),
            fontSize = EInkTheme.Typography.bodyLarge, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary,
            textAlign = TextAlign.Center, modifier = Modifier.weight(1f)
        )
        Box(Modifier.size(EInkTheme.Global.touchTarget).noRippleClickable { month = month.plusMonths(1) }, contentAlignment = Alignment.Center) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, uiText(R.string.label_next_month), tint = EInkTheme.Colors.primary, modifier = Modifier.size(28.dp))
        }
    }
    val firstDayOfWeek = GlobalAppSettings.current.firstDayOfWeek
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        weekdayInitials(firstDayOfWeek).forEach {
            Text(it, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.darkGray, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
        }
    }
    val days = monthGridDays(month, firstDayOfWeek)
    days.chunked(7).forEach { week ->
        Row(Modifier.fillMaxWidth()) {
            week.forEach { day ->
                val isSelected = day == selected
                val isToday = day == today
                Box(
                    Modifier.weight(1f).height(EInkTheme.Global.touchTarget).padding(2.dp)
                        .background(if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                        .then(if (isToday && !isSelected) Modifier.border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.Global.cornerRadius)) else Modifier)
                        .noRippleClickable { onPick(day) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        day.dayOfMonth.toString(), fontSize = EInkTheme.Typography.bodyLarge,
                        fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                        color = when {
                            isSelected -> EInkTheme.Colors.white
                            day.month == month.month -> EInkTheme.Colors.primary
                            else -> EInkTheme.Colors.darkGray
                        }
                    )
                }
            }
        }
    }
}

/** The days a month grid shows: whole weeks from the week start before the 1st to the week of the last day. */
internal fun monthGridDays(month: LocalDate, firstDayOfWeek: com.boox.day.data.datastore.AppSettings.FirstDayOfWeek): List<LocalDate> {
    val first = month.withDayOfMonth(1)
    val start = first.minusDays(leadingDays(first, firstDayOfWeek).toLong())
    val last = first.withDayOfMonth(first.lengthOfMonth())
    val weeks = (ChronoUnit.DAYS.between(start, last) / 7 + 1).toInt()
    return (0 until weeks * 7).map { start.plusDays(it.toLong()) }
}

@Composable
private fun Footer1(onBack: () -> Unit, back: String) {
    Spacer(Modifier.height(EInkTheme.ModernDialog.contentSpacing))
    Row(Modifier.fillMaxWidth()) {
        EinkSecondaryButton(text = back, onClick = onBack, modifier = Modifier.weight(0.4f))
        Spacer(Modifier.weight(0.6f))
    }
}

@Composable
private fun Footer2(
    onBack: () -> Unit, back: String, onPrimary: () -> Unit, primary: String, enabled: Boolean = true, reason: String? = null
) {
    Spacer(Modifier.height(EInkTheme.ModernDialog.contentSpacing))
    // A dashed button says why it can't be used yet (the app's disabled look, 8 Dec 2026)
    if (!enabled && reason != null) DisabledReason(reason)
    Row(Modifier.fillMaxWidth()) {
        EinkSecondaryButton(text = back, onClick = onBack, modifier = Modifier.weight(0.4f))
        Spacer(Modifier.weight(0.2f))
        ActionButton(text = primary, onClick = onPrimary, enabled = enabled, modifier = Modifier.weight(0.4f))
    }
}

/** DIALOG_RULEBOOK 3-button layout: escape left, secondary or destructive middle, primary right. */
@Composable
private fun Footer3(
    onBack: () -> Unit, back: String, onMiddle: () -> Unit, middle: String, onPrimary: () -> Unit, primary: String,
    enabled: Boolean = true, reason: String? = null
) {
    Spacer(Modifier.height(EInkTheme.ModernDialog.contentSpacing))
    if (!enabled && reason != null) DisabledReason(reason)
    // Each button as wide as its words need: with fixed shares "Convert to Text" filled its button
    // edge to edge on the Palma 3 while "Back" had room to spare
    fun share(label: String) = (label.length + 6).toFloat()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        EinkSecondaryButton(text = back, onClick = onBack, modifier = Modifier.weight(share(back)))
        EinkSecondaryButton(text = middle, onClick = onMiddle, modifier = Modifier.weight(share(middle)))
        ActionButton(text = primary, onClick = onPrimary, enabled = enabled, modifier = Modifier.weight(share(primary)))
    }
}

private fun relativeDay(day: LocalDate, today: LocalDate): String = when (val n = ChronoUnit.DAYS.between(today, day)) {
    0L -> uiText(R.string.label_today_2)
    1L -> uiText(R.string.label_tomorrow_2)
    -1L -> uiText(R.string.label_yesterday)
    else -> if (n > 0) uiText(R.string.label_in_days, n) else uiText(R.string.label_days_ago, -n)
}

private fun formatHour(hour: Int): String =
    LocalTime.of(hour, 0).format(DisplayDates.dateTime("h a", Locale.getDefault()))

private fun formatMinuteOfDay(minuteOfDay: Int): String =
    LocalTime.of(minuteOfDay / 60, minuteOfDay % 60)
        .format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(Locale.getDefault()))
