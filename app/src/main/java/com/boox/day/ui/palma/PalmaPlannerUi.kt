package com.boox.day.ui.palma

import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.BooxNoteRepository
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.DueTasksData
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskRepository
import com.boox.day.editor.DrawCanvas
import com.boox.day.editor.ui.toolbar.TaskStatsPopup
import com.boox.day.ui.attention.SettingsAttention
import com.boox.day.ui.calendar.CalendarBadges
import com.boox.day.ui.calendar.CalendarGrid
import com.boox.day.ui.calendar.DayOfWeekHeader
import com.boox.day.ui.calendar.SettingsMenu
import com.boox.day.ui.components.CalendarSourceFilterControl
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.state.CalendarSource
import com.boox.day.ui.state.CalendarSourceFilter
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.views.DueTaskRow
import com.boox.day.ui.views.DueTaskSectionHeader
import com.boox.day.ui.views.EventItem
import com.boox.day.ui.views.EventNotesPopup
import com.boox.day.ui.views.EventsPanelTabs
import com.boox.day.ui.views.rememberDayPanelState
import com.boox.day.utils.DateTimeFormatUtils
import com.boox.day.viewmodel.EventsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Locale

private val SHORT_MONTH_NAMES = listOf(
    uiText(R.string.label_jan_2), uiText(R.string.label_feb_2), uiText(R.string.label_mar_2), uiText(R.string.label_apr_2), uiText(R.string.label_may), uiText(R.string.label_jun_2),
    uiText(R.string.label_jul_2), uiText(R.string.label_aug_2), uiText(R.string.label_sep_2), uiText(R.string.label_oct_2), uiText(R.string.label_nov_2), uiText(R.string.label_dec_2)
)

private val FULL_MONTH_NAMES = listOf(
    uiText(R.string.label_january), uiText(R.string.label_february), uiText(R.string.label_march), uiText(R.string.label_april), uiText(R.string.label_may), uiText(R.string.label_june),
    uiText(R.string.label_july), uiText(R.string.label_august), uiText(R.string.label_september), uiText(R.string.label_october), uiText(R.string.label_november), uiText(R.string.label_december)
)

/**
 * Palma 3 calm split-view planner section (Planner 1):
 * 1. Spacious month bar (< Oct 2026 v > · Week · Today · + · Settings)
 * 2. 7-day strip showing the week containing [selectedDate]
 * 3. Fixed 1-line agenda summary bar (next event + Events/Due counts; 1 tap opens Month + Agenda)
 *
 * Fixed height (~143 dp) so a busy agenda never pushes handwriting off the screen.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PalmaPlannerSection(
    year: Int,
    month: Int,
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    firstDayOfWeek: AppSettings.FirstDayOfWeek,
    eventsViewModel: EventsViewModel,
    booxNoteRepository: BooxNoteRepository,
    noteLinkRefreshTrigger: Int,
    isSyncing: Boolean,
    hasSyncError: Boolean,
    pendingSyncCount: Int,
    attention: SettingsAttention,
    isStandaloneMode: Boolean,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onOpenMonthAgenda: () -> Unit,
    onOpenWeek: () -> Unit,
    onTodayClick: () -> Unit,
    onAddEventClick: () -> Unit,
    onSyncClick: () -> Unit,
    onSearchClick: () -> Unit,
    onPreferences: () -> Unit,
    onCalendarSettings: () -> Unit,
    onCalendarAccounts: () -> Unit,
    onAiSettings: () -> Unit,
    onVoiceSettings: () -> Unit,
    onDataBackup: () -> Unit,
    onBooxNotesSettings: () -> Unit,
    onHelp: () -> Unit,
    onAbout: () -> Unit,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit,
    onHeaderPopupVisibleChange: (Boolean) -> Unit,
    onUserActivity: () -> Unit,
    weekSnapVersion: Int = 0,
    modifier: Modifier = Modifier
) {
    val dayPanel = rememberDayPanelState(
        selectedDate = selectedDate,
        eventsViewModel = eventsViewModel,
        booxNoteRepository = booxNoteRepository,
        noteLinkRefreshTrigger = noteLinkRefreshTrigger
    )

    var isSettingsMenuOpen by remember { mutableStateOf(false) }
    var showStatsPopup by remember { mutableStateOf(false) }
    var currentStreak by remember { mutableStateOf(0) }
    val context = LocalContext.current

    LaunchedEffect(isSettingsMenuOpen || showStatsPopup) {
        onHeaderPopupVisibleChange(isSettingsMenuOpen || showStatsPopup)
    }

    LaunchedEffect(Unit) {
        val taskRepo = TaskRepository(context)
        currentStreak = withContext(Dispatchers.IO) { taskRepo.getCurrentStreak() }
        TaskRepository.taskChanged.collect {
            currentStreak = withContext(Dispatchers.IO) { taskRepo.getCurrentStreak() }
        }
    }

    val syncLabel = when {
        isSyncing -> uiText(R.string.label_syncing)
        hasSyncError -> uiText(R.string.planner_sync_failed_retry)
        pendingSyncCount > 0 -> uiText(R.string.planner_sync_now_pending, pendingSyncCount)
        else -> uiText(R.string.label_sync_now)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EInkTheme.Colors.white)
            .pointerInteropFilter { event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    DrawCanvas.forceUnfreeze()
                    onUserActivity()
                }
                false
            }
    ) {
        PalmaTopBar(
            year = year,
            month = month,
            todayDayOfMonth = remember(today) {
                runCatching { LocalDate.parse(today).dayOfMonth }
                    .getOrElse { Calendar.getInstance().get(Calendar.DAY_OF_MONTH) }
            },
            attentionCount = attention.count + if (hasSyncError) 1 else 0,
            onPreviousMonth = onPreviousMonth,
            onNextMonth = onNextMonth,
            onMonthTitleClick = onOpenMonthAgenda,
            onWeekClick = onOpenWeek,
            onTodayClick = onTodayClick,
            onAddEventClick = onAddEventClick,
            onSettingsClick = { isSettingsMenuOpen = !isSettingsMenuOpen },
            settingsPopup = {
                if (isSettingsMenuOpen) {
                    SettingsMenu(
                        onPreferences = {
                            onPreferences()
                            isSettingsMenuOpen = false
                        },
                        onCalendarSettings = {
                            onCalendarSettings()
                            isSettingsMenuOpen = false
                        },
                        onCalendarAccounts = {
                            onCalendarAccounts()
                            isSettingsMenuOpen = false
                        },
                        onAiSettings = {
                            onAiSettings()
                            isSettingsMenuOpen = false
                        },
                        onVoiceSettings = {
                            onVoiceSettings()
                            isSettingsMenuOpen = false
                        },
                        onDataBackup = {
                            onDataBackup()
                            isSettingsMenuOpen = false
                        },
                        onBooxNotesSettings = {
                            onBooxNotesSettings()
                            isSettingsMenuOpen = false
                        },
                        onHelp = {
                            onHelp()
                            isSettingsMenuOpen = false
                        },
                        onAbout = {
                            onAbout()
                            isSettingsMenuOpen = false
                        },
                        onClose = { isSettingsMenuOpen = false },
                        attention = attention,
                        isStandaloneMode = isStandaloneMode,
                        taskStreak = currentStreak,
                        onTaskStreak = {
                            isSettingsMenuOpen = false
                            showStatsPopup = true
                        },
                        onSearchClick = onSearchClick,
                        onSyncClick = onSyncClick,
                        syncStatusLabel = syncLabel
                    )
                }
            }
        )

        PalmaTwoWeekStrip(
            selectedDate = selectedDate,
            today = today,
            badges = badges,
            firstDayOfWeek = firstDayOfWeek,
            weekSnapVersion = weekSnapVersion,
            onDateSelected = onDateSelected,
            onDayLongPress = onDayLongPress,
            onExpandMonth = onOpenMonthAgenda
        )

        PalmaSlimAgendaSummaryBar(
            events = dayPanel.sortedEvents,
            dueTasksData = dayPanel.dueTasksData,
            agendaReady = dayPanel.eventsReady && dayPanel.dueTasksReady,
            isSyncing = isSyncing,
            isToday = selectedDate == today,
            onClick = onOpenMonthAgenda
        )
    }

    if (showStatsPopup) {
        TaskStatsPopup(
            selectedDate = LocalDate.now(),
            onDismiss = { showStatsPopup = false }
        )
    }
}

/**
 * Pure stateless Palma 3 split-view top month bar (52 dp).
 * Generous 42-44 x 48 dp touch areas and crisp 24-26 dp icons spaced cleanly across 440 dp.
 */
@Composable
internal fun PalmaTopBar(
    year: Int,
    month: Int,
    todayDayOfMonth: Int,
    attentionCount: Int,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onMonthTitleClick: () -> Unit,
    onWeekClick: () -> Unit,
    onTodayClick: () -> Unit,
    onAddEventClick: () -> Unit,
    onSettingsClick: () -> Unit,
    settingsPopup: @Composable () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val monthLabel = uiText(R.string.label_month_year, SHORT_MONTH_NAMES.getOrElse(month) { "" }, year)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(EInkTheme.Palma.topBarHeight)
            .background(EInkTheme.Colors.white)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Previous month
        Box(
            modifier = Modifier
                .size(width = 42.dp, height = 48.dp)
                .noRippleClickable { onPreviousMonth() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = uiText(R.string.label_previous_month),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(30.dp)
            )
        }

        // Month title -> shortcut to Month + Agenda (primary cue is the pull-down Month handle below)
        Row(
            modifier = Modifier
                .height(48.dp)
                .noRippleClickable { onMonthTitleClick() }
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = monthLabel,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                softWrap = false
            )
        }

        // Next month
        Box(
            modifier = Modifier
                .size(width = 42.dp, height = 48.dp)
                .noRippleClickable { onNextMonth() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = uiText(R.string.label_next_month),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(30.dp)
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        // Week pill
        Box(
            modifier = Modifier
                .height(48.dp)
                .noRippleClickable { onWeekClick() },
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = uiText(R.string.label_week),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                modifier = Modifier
                    .border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Today button
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 48.dp)
                .noRippleClickable { onTodayClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.calendar_today_thin),
                contentDescription = uiText(R.string.planner_go_to_today),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(29.dp)
            )
            Text(
                text = todayDayOfMonth.toString(),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        Spacer(modifier = Modifier.width(4.dp))

        // Add Event button
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 48.dp)
                .noRippleClickable { onAddEventClick() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = uiText(R.string.label_add_event_2),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(30.dp)
            )
        }

        Spacer(modifier = Modifier.width(4.dp))

        // Settings button (carries Search, Sync, Streak, Settings)
        Box {
            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 48.dp)
                    .noRippleClickable { onSettingsClick() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = uiText(R.string.label_settings),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(28.dp)
                )
                if (attentionCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 4.dp, end = 3.dp)
                            .size(16.dp)
                            .background(EInkTheme.Colors.primary, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (attentionCount > 9) "9+" else attentionCount.toString(),
                            color = EInkTheme.Colors.white,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            settingsPopup()
        }
    }
}

internal fun palmaWeekStartFor(
    date: LocalDate,
    firstDayOfWeek: AppSettings.FirstDayOfWeek
): LocalDate {
    val startDow = when (firstDayOfWeek) {
        AppSettings.FirstDayOfWeek.Monday -> DayOfWeek.MONDAY
        AppSettings.FirstDayOfWeek.Saturday -> DayOfWeek.SATURDAY
        AppSettings.FirstDayOfWeek.Sunday -> DayOfWeek.SUNDAY
    }
    val diff = (date.dayOfWeek.value - startDow.value + 7) % 7
    return date.minusDays(diff.toLong())
}

/**
 * Compact two-row (14-day) Palma calendar strip with a shared 1-line weekday header.
 *
 * Keeps a stable 2-week window while tapping days across both visible rows so rows never jump
 * under the user's finger; snaps Row 1 to the week containing [selectedDate] whenever
 * [selectedDate] moves outside the visible 14 days or [weekSnapVersion] increments (e.g. closing
 * expanded Month + Agenda).
 */
@Composable
internal fun PalmaTwoWeekStrip(
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    firstDayOfWeek: AppSettings.FirstDayOfWeek,
    weekSnapVersion: Int = 0,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit,
    onExpandMonth: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val parsedSelected = remember(selectedDate) {
        runCatching { LocalDate.parse(selectedDate) }.getOrElse { LocalDate.now() }
    }
    val currentOnExpandMonth by rememberUpdatedState(onExpandMonth)
    val swipeThresholdPx = with(LocalDensity.current) { 28.dp.toPx() }

    var windowStart by remember(firstDayOfWeek) {
        mutableStateOf(palmaWeekStartFor(parsedSelected, firstDayOfWeek))
    }
    var lastSnapVersion by remember { mutableStateOf(weekSnapVersion) }

    val desiredStart = palmaWeekStartFor(parsedSelected, firstDayOfWeek)
    val inVisibleWindow = !parsedSelected.isBefore(windowStart) &&
        parsedSelected.isBefore(windowStart.plusDays(14))
    val activeStart = if (!inVisibleWindow || weekSnapVersion != lastSnapVersion) {
        windowStart = desiredStart
        lastSnapVersion = weekSnapVersion
        desiredStart
    } else {
        windowStart
    }

    val row1Dates = remember(activeStart) { (0..6).map { activeStart.plusDays(it.toLong()) } }
    val row2Dates = remember(activeStart) { (7..13).map { activeStart.plusDays(it.toLong()) } }
    val selectedColIndex = remember(parsedSelected, firstDayOfWeek) {
        val startDow = when (firstDayOfWeek) {
            AppSettings.FirstDayOfWeek.Monday -> DayOfWeek.MONDAY
            AppSettings.FirstDayOfWeek.Saturday -> DayOfWeek.SATURDAY
            AppSettings.FirstDayOfWeek.Sunday -> DayOfWeek.SUNDAY
        }
        (parsedSelected.dayOfWeek.value - startDow.value + 7) % 7
    }
    val row1Month = row1Dates.first().monthValue

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EInkTheme.Colors.white)
            .pointerInput(swipeThresholdPx) {
                var totalDownDrag = 0f
                var triggered = false
                detectVerticalDragGestures(
                    onDragStart = {
                        totalDownDrag = 0f
                        triggered = false
                    },
                    onDragEnd = {
                        totalDownDrag = 0f
                        triggered = false
                    },
                    onDragCancel = {
                        totalDownDrag = 0f
                        triggered = false
                    },
                    onVerticalDrag = { _, dragAmount ->
                        if (dragAmount > 0f) {
                            totalDownDrag += dragAmount
                            if (!triggered && totalDownDrag >= swipeThresholdPx) {
                                triggered = true
                                currentOnExpandMonth()
                            }
                        }
                    }
                )
            }
    ) {
        // Shared compact weekday header (19 dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(19.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            row1Dates.forEachIndexed { colIndex, date ->
                val isSelectedCol = colIndex == selectedColIndex
                val dowLabel = date.dayOfWeek.getDisplayName(TextStyle.SHORT, DisplayDates.locale(Locale.getDefault())).take(3)
                Text(
                    text = dowLabel,
                    fontSize = 12.sp,
                    fontWeight = if (isSelectedCol) FontWeight.Bold else FontWeight.SemiBold,
                    color = if (isSelectedCol) EInkTheme.Colors.primary else EInkTheme.Colors.darkGray,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Row 1 (week containing selectedDate on snap)
        PalmaTwoWeekDayRow(
            dates = row1Dates,
            selectedDate = selectedDate,
            today = today,
            badges = badges,
            anchorMonth = row1Month,
            showMonthTagOnFirst = false,
            onDateSelected = onDateSelected,
            onDayLongPress = onDayLongPress
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Row 2 (following week; marks day 1 when crossing into next month)
        PalmaTwoWeekDayRow(
            dates = row2Dates,
            selectedDate = selectedDate,
            today = today,
            badges = badges,
            anchorMonth = row1Month,
            showMonthTagOnFirst = true,
            onDateSelected = onDateSelected,
            onDayLongPress = onDayLongPress
        )

        Spacer(modifier = Modifier.height(2.dp))
        // Pull-down "Month" expand handle directly attached to the 2-week strip (tap or swipe down)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .noRippleClickable { currentOnExpandMonth() },
            contentAlignment = Alignment.Center
        ) {
            Divider(color = EInkTheme.Colors.lightGray, thickness = 0.75.dp)
            Row(
                modifier = Modifier
                    .background(EInkTheme.Colors.white, RoundedCornerShape(999.dp))
                    .border(1.25.dp, EInkTheme.Colors.darkGray, RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = uiText(R.string.planner_expand_to_full_month),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(3.dp))
                Text(
                    text = uiText(R.string.label_month),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun PalmaTwoWeekDayRow(
    dates: List<LocalDate>,
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    anchorMonth: Int,
    showMonthTagOnFirst: Boolean,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        dates.forEach { date ->
            val dateStr = date.toString()
            val isSelected = dateStr == selectedDate
            val isToday = dateStr == today
            val isPast = dateStr < today
            val hasEvents = dateStr in badges.datesWithEvents
            val hasBooxNotes = dateStr in badges.datesWithBooxNotes
            val monthTag = if (showMonthTagOnFirst && date.dayOfMonth == 1 && date.monthValue != anchorMonth) {
                SHORT_MONTH_NAMES.getOrElse(date.monthValue - 1) { "" }
            } else null

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 2.dp, vertical = 1.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .then(
                        if (isToday && !isSelected) {
                            Modifier.border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                        } else Modifier
                    )
                    .background(
                        if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.white,
                        RoundedCornerShape(6.dp)
                    )
                    .pointerInput(dateStr) {
                        detectTapGestures(
                            onTap = { onDateSelected(dateStr) },
                            onLongPress = { onDayLongPress(dateStr) }
                        )
                    }
            ) {
                if (hasBooxNotes) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 1.5.dp, top = 1.5.dp)
                            .size(EInkTheme.CalendarGrid.booxNoteContainerSize)
                            .clip(CircleShape)
                            .background(if (isSelected) EInkTheme.Colors.white else EInkTheme.Colors.primary),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.boox_b_letter_tiny),
                            contentDescription = uiText(R.string.planner_has_boox_notes_2),
                            tint = if (isSelected) EInkTheme.Colors.primary else EInkTheme.Colors.white,
                            modifier = Modifier.size(EInkTheme.CalendarGrid.booxNoteIconSize)
                        )
                    }
                }

                if (monthTag != null) {
                    Text(
                        text = monthTag,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isSelected) EInkTheme.Colors.white else EInkTheme.Colors.darkGray,
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = 3.dp, top = 1.dp)
                    )
                }

                Text(
                    text = date.dayOfMonth.toString(),
                    fontSize = 15.sp,
                    fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.SemiBold,
                    color = when {
                        isSelected -> EInkTheme.Colors.white
                        isPast -> EInkTheme.Colors.pastGray
                        else -> EInkTheme.Colors.primary
                    },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(start = if (hasBooxNotes) 4.dp else 0.dp, top = 2.dp)
                )

                if (hasEvents) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 3.dp)
                            .size(5.5.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isSelected -> EInkTheme.Colors.white
                                    isPast -> EInkTheme.Colors.pastGray
                                    else -> EInkTheme.Colors.primary
                                }
                            )
                    )
                }
            }
        }
    }
}

/**
 * Legacy single-row alias retained for preview callers if needed; delegates to [PalmaTwoWeekStrip].
 */
@Composable
internal fun PalmaWeekStrip(
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    firstDayOfWeek: AppSettings.FirstDayOfWeek,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    PalmaTwoWeekStrip(
        selectedDate = selectedDate,
        today = today,
        badges = badges,
        firstDayOfWeek = firstDayOfWeek,
        onDateSelected = onDateSelected,
        onDayLongPress = onDayLongPress,
        modifier = modifier
    )
}

/**
 * Slim 1-line agenda summary bar (42 dp). Shows the next upcoming event (or all-day / latest event
 * / next due task) on the left and total Events/Due counts + chevron on the right. Tapping anywhere
 * opens the full-width Month + Agenda overlay.
 */
@Composable
internal fun PalmaSlimAgendaSummaryBar(
    events: List<CalendarEvent>,
    dueTasksData: DueTasksData,
    agendaReady: Boolean = true,
    isSyncing: Boolean = false,
    nowMillis: Long = System.currentTimeMillis(),
    onClick: () -> Unit,
    isToday: Boolean = true,
    modifier: Modifier = Modifier
) {
    val featuredEvent = remember(events, nowMillis) {
        events.firstOrNull { !it.isAllDay && (it.endTime ?: it.startTime) >= nowMillis }
            ?: events.firstOrNull { it.isAllDay }
            ?: events.lastOrNull()
    }
    val featuredEventIsPast = featuredEvent != null &&
        !featuredEvent.isAllDay &&
        (featuredEvent.endTime ?: featuredEvent.startTime) < nowMillis

    val countSummary = remember(events.size, dueTasksData.totalCount) {
        when {
            events.isNotEmpty() && dueTasksData.totalCount > 0 ->
                uiText(R.string.label_ev_due, events.size, dueTasksData.totalCount)
            events.isNotEmpty() ->
                if (events.size == 1) uiText(R.string.label_1_event) else uiText(R.string.label_events_3, events.size)
            dueTasksData.totalCount > 0 ->
                uiText(R.string.label_due_6, dueTasksData.totalCount)
            else -> uiText(R.string.label_agenda)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EInkTheme.Colors.white)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Palma.slimAgendaBarHeight)
                .noRippleClickable { onClick() }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (featuredEvent != null) {
                val timeLabel = if (featuredEvent.isAllDay) {
                    uiText(R.string.label_all_day)
                } else {
                    DateTimeFormatUtils.formatTimeFromMillis(featuredEvent.startTime)
                }
                Text(
                    text = timeLabel,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (featuredEventIsPast) EInkTheme.Colors.pastGray else EInkTheme.Colors.primary,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .border(
                            1.5.dp,
                            if (featuredEventIsPast) EInkTheme.Colors.darkGray else EInkTheme.Colors.primary,
                            RoundedCornerShape(4.dp)
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = featuredEvent.title,
                    fontSize = 14.5.sp,
                    fontWeight = if (featuredEventIsPast) FontWeight.Medium else FontWeight.SemiBold,
                    color = if (featuredEventIsPast) EInkTheme.Colors.pastGray else EInkTheme.Colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else if (!agendaReady && !isSyncing) {
                Spacer(Modifier.weight(1f))
            } else {
                val firstDue = dueTasksData.overdueTasks.firstOrNull()
                    ?: dueTasksData.dueTodayTasks.firstOrNull()
                if (firstDue != null) {
                    val isOverdue = firstDue in dueTasksData.overdueTasks
                    Text(
                        text = if (isOverdue) uiText(R.string.label_overdue_2) else uiText(R.string.label_due_3),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isOverdue) EInkTheme.Colors.white else EInkTheme.Colors.primary,
                        modifier = Modifier
                            .background(
                                if (isOverdue) EInkTheme.Colors.primary else EInkTheme.Colors.white,
                                RoundedCornerShape(4.dp)
                            )
                            .border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = firstDue.typedText?.ifBlank { null }
                            ?: firstDue.recognizedText?.ifBlank { null }
                            ?: uiText(R.string.planner_task_on_row, firstDue.rowIndex + 1),
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Text(
                        text = when {
                            isSyncing -> uiText(R.string.label_syncing_calendar_2)
                            isToday -> uiText(R.string.planner_no_events_today_2)
                            else -> uiText(R.string.label_no_events_2)
                        },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.darkGray,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .height(20.dp)
                    .background(EInkTheme.Colors.lightGray)
            )
            Spacer(modifier = Modifier.width(8.dp))

            Text(
                text = countSummary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                softWrap = false
            )
            Spacer(modifier = Modifier.width(2.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = uiText(R.string.planner_open_full_agenda),
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(22.dp)
            )
        }
        Divider(color = EInkTheme.Colors.lightGray, thickness = 0.75.dp)
    }
}

/**
 * Screen 4: Palma 3 Full-Width Month + Agenda overlay.
 *
 * Rendered above the canvas inside MainScreen's root Box while [isEventsExpanded] is true so
 * DrawCanvas pauses raw drawing cleanly without resizing or recreating the SurfaceView.
 */
@Composable
internal fun PalmaMonthAgendaOverlay(
    year: Int,
    month: Int,
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    firstDayOfWeek: AppSettings.FirstDayOfWeek,
    eventsViewModel: EventsViewModel,
    booxNoteRepository: BooxNoteRepository,
    noteLinkRefreshTrigger: Int,
    selectedEventsTab: String,
    onTabSelected: (String) -> Unit,
    sourceFilter: CalendarSourceFilter,
    onToggleSource: (CalendarSource) -> Boolean,
    hasGoogleAccount: Boolean,
    hasOutlookAccount: Boolean,
    hasCalDavAccount: Boolean,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit,
    onTodayClick: () -> Unit,
    onAddEventClick: () -> Unit,
    onOpenWeek: () -> Unit,
    onEventClick: (CalendarEvent) -> Unit,
    onDueTaskClick: (Task) -> Unit,
    onWriteMemos: () -> Unit,
    onWriteTasks: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onClose() }

    val dayPanel = rememberDayPanelState(
        selectedDate = selectedDate,
        eventsViewModel = eventsViewModel,
        booxNoteRepository = booxNoteRepository,
        noteLinkRefreshTrigger = noteLinkRefreshTrigger
    )

    Box(modifier = modifier.fillMaxSize()) {
        PalmaMonthAgendaContent(
            year = year,
            month = month,
            selectedDate = selectedDate,
            today = today,
            badges = badges,
            firstDayOfWeek = firstDayOfWeek,
            sortedEvents = dayPanel.sortedEvents,
            dueTasksData = dayPanel.dueTasksData,
            eventsReady = dayPanel.eventsReady,
            dueTasksReady = dayPanel.dueTasksReady,
            eventToNoteLinks = dayPanel.eventToNoteLinks,
            eventNoteCounts = dayPanel.eventNoteCounts,
            eventsWithAttention = dayPanel.eventsWithAttention,
            selectedEventsTab = selectedEventsTab,
            onTabSelected = onTabSelected,
            sourceFilter = sourceFilter,
            onToggleSource = onToggleSource,
            hasGoogleAccount = hasGoogleAccount,
            hasOutlookAccount = hasOutlookAccount,
            hasCalDavAccount = hasCalDavAccount,
            onPreviousMonth = onPreviousMonth,
            onNextMonth = onNextMonth,
            onDateSelected = onDateSelected,
            onDayLongPress = onDayLongPress,
            onTodayClick = onTodayClick,
            onAddEventClick = onAddEventClick,
            onOpenWeek = onOpenWeek,
            onEventClick = onEventClick,
            onEventNoteClick = { eventId, noteId, noteCount, yPos ->
                if (noteCount > 1) {
                    dayPanel.openNotesPopup(eventId, yPos)
                } else {
                    com.boox.day.ui.dialogs.BooxNotesPlaces.openNote(noteId)
                }
            },
            onDueTaskClick = onDueTaskClick,
            onWriteMemos = onWriteMemos,
            onWriteTasks = onWriteTasks,
            onClose = onClose
        )

        if (dayPanel.notesPopupEventId != null && dayPanel.notesPopupNotes.isNotEmpty()) {
            val density = LocalDensity.current
            val popupOffsetY = (dayPanel.notesPopupY - with(density) { 30.dp.toPx() })
                .toInt()
                .coerceAtLeast(50)
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(0, popupOffsetY),
                onDismissRequest = dayPanel.dismissNotesPopup,
                properties = PopupProperties(
                    focusable = true,
                    dismissOnBackPress = true,
                    dismissOnClickOutside = true
                )
            ) {
                EventNotesPopup(
                    eventTitle = dayPanel.notesPopupEventTitle ?: uiText(R.string.label_notes_2),
                    notes = dayPanel.notesPopupNotes,
                    onNoteClick = { note ->
                        com.boox.day.ui.dialogs.BooxNotesPlaces.openNote(note.uniqueId)
                        dayPanel.dismissNotesPopup()
                    },
                    onClose = dayPanel.dismissNotesPopup
                )
            }
        }
    }
}

/**
 * Pure stateless content for Screen 4 (Month + Agenda) so both live UI and render tests share one layout.
 */
@Composable
internal fun PalmaMonthAgendaContent(
    year: Int,
    month: Int,
    selectedDate: String,
    today: String,
    badges: CalendarBadges,
    firstDayOfWeek: AppSettings.FirstDayOfWeek,
    sortedEvents: List<CalendarEvent>,
    dueTasksData: DueTasksData,
    eventsReady: Boolean = true,
    dueTasksReady: Boolean = true,
    eventToNoteLinks: Map<String, String> = emptyMap(),
    eventNoteCounts: Map<String, Int> = emptyMap(),
    eventsWithAttention: Set<String> = emptySet(),
    selectedEventsTab: String,
    onTabSelected: (String) -> Unit,
    sourceFilter: CalendarSourceFilter = CalendarSourceFilter(),
    onToggleSource: (CalendarSource) -> Boolean = { true },
    hasGoogleAccount: Boolean = false,
    hasOutlookAccount: Boolean = false,
    hasCalDavAccount: Boolean = false,
    onPreviousMonth: () -> Unit,
    onNextMonth: () -> Unit,
    onDateSelected: (String) -> Unit,
    onDayLongPress: (String) -> Unit,
    onTodayClick: () -> Unit,
    onAddEventClick: () -> Unit,
    onOpenWeek: () -> Unit,
    onEventClick: (CalendarEvent) -> Unit,
    onEventNoteClick: (eventId: String, noteId: String, noteCount: Int, yPos: Float) -> Unit = { _, _, _, _ -> },
    onDueTaskClick: (Task) -> Unit,
    onWriteMemos: () -> Unit,
    onWriteTasks: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val monthTitle = uiText(R.string.label_month_year, FULL_MONTH_NAMES.getOrElse(month) { "" }, year)
    val todayDayOfMonth = remember(today) {
        runCatching { LocalDate.parse(today).dayOfMonth }
            .getOrElse { Calendar.getInstance().get(Calendar.DAY_OF_MONTH) }
    }
    val formattedSelectedDay = remember(selectedDate) {
        runCatching {
            val d = LocalDate.parse(selectedDate)
            val wd = d.dayOfWeek.getDisplayName(TextStyle.SHORT, DisplayDates.locale(Locale.getDefault()))
            uiText(R.string.label_weekday_date, wd, d.format(DisplayDates.dateTime("MMM d", Locale.getDefault())))
        }.getOrDefault(selectedDate)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(EInkTheme.Colors.white)
    ) {
        // 1. Month navigation bar (52 dp, enlarged icons & touch targets matching PalmaTopBar)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Palma.topBarHeight)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 38.dp, height = 48.dp)
                        .noRippleClickable { onPreviousMonth() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = uiText(R.string.label_previous_month),
                        tint = EInkTheme.Colors.primary,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Text(
                    text = monthTitle,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Box(
                    modifier = Modifier
                        .size(width = 38.dp, height = 48.dp)
                        .noRippleClickable { onNextMonth() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = uiText(R.string.label_next_month),
                        tint = EInkTheme.Colors.primary,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .height(48.dp)
                    .noRippleClickable { onOpenWeek() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = uiText(R.string.label_week),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1,
                    modifier = Modifier
                        .border(1.5.dp, EInkTheme.Colors.primary, RoundedCornerShape(6.dp))
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Box(
                modifier = Modifier
                    .size(width = 42.dp, height = 48.dp)
                    .noRippleClickable { onTodayClick() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.calendar_today_thin),
                    contentDescription = uiText(R.string.planner_go_to_today),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(29.dp)
                )
                Text(
                    text = todayDayOfMonth.toString(),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            Box(
                modifier = Modifier
                    .size(width = 42.dp, height = 48.dp)
                    .noRippleClickable { onAddEventClick() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = uiText(R.string.label_add_event_2),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(30.dp)
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            Box(
                modifier = Modifier
                    .size(width = 44.dp, height = 48.dp)
                    .noRippleClickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = uiText(R.string.planner_close_month_view),
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(30.dp)
                )
            }
        }
        Divider(color = EInkTheme.Colors.primary, thickness = 1.25.dp)

        // 2. Full-width 6-week Month grid (supports six-week months cleanly)
        DayOfWeekHeader(
            selectedDate = selectedDate,
            firstDayOfWeekSetting = firstDayOfWeek,
            showWeekNumbers = false
        )
        CalendarGrid(
            year = year,
            month = month,
            selectedDate = selectedDate,
            today = today,
            badges = badges,
            onDateSelected = onDateSelected,
            onDayLongPress = onDayLongPress,
            firstDayOfWeekSetting = firstDayOfWeek,
            showWeekNumbers = false,
            modifier = Modifier
                .fillMaxWidth()
                .height(246.dp)
                .padding(vertical = 2.dp)
        )
        Divider(color = EInkTheme.Colors.primary, thickness = 1.25.dp)

        // 3. Full-width selected-day Events / Due agenda with active source filters
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                EventsPanelTabs(
                    selectedTab = selectedEventsTab,
                    onTabSelected = onTabSelected,
                    eventsCount = sortedEvents.size,
                    dueCount = dueTasksData.totalCount
                )

                val showFilters = (hasGoogleAccount || hasOutlookAccount || hasCalDavAccount) &&
                    selectedEventsTab == "events"
                if (showFilters) {
                    CalendarSourceFilterControl(
                        filter = sourceFilter,
                        onToggleSource = onToggleSource,
                        hasGoogleAccount = hasGoogleAccount,
                        hasOutlookAccount = hasOutlookAccount,
                        hasCalDavAccount = hasCalDavAccount,
                        selectedDayOfMonth = selectedDate.split("-").getOrNull(2)?.toIntOrNull() ?: 1,
                        isCompact = false
                    )
                } else {
                    Text(
                        text = formattedSelectedDay,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                }
            }

            when (selectedEventsTab) {
                "events" -> {
                    if (!eventsReady) {
                        Spacer(Modifier.weight(1f))
                    } else if (sortedEvents.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = uiText(R.string.planner_no_events_on, formattedSelectedDay),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = EInkTheme.Colors.darkGray,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        val currentTime = System.currentTimeMillis()
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(sortedEvents, key = { it.id }) { event ->
                                val linkedNoteId = eventToNoteLinks[event.id]
                                val isPast = !event.isAllDay && (event.endTime ?: event.startTime) < currentTime
                                val noteCount = eventNoteCounts[event.id] ?: 0
                                val hasAttention = eventsWithAttention.contains(event.id)
                                EventItem(
                                    event = event,
                                    selectedDate = selectedDate,
                                    linkedNoteId = linkedNoteId,
                                    onNoteClick = linkedNoteId?.let { noteId ->
                                        { yPos: Float ->
                                            onEventNoteClick(event.id, noteId, noteCount, yPos)
                                        }
                                    },
                                    isPast = isPast,
                                    noteCount = noteCount,
                                    hasAttention = hasAttention,
                                    onClick = { onEventClick(event) }
                                )
                            }
                        }
                    }
                }
                "due" -> {
                    if (!dueTasksReady) {
                        Spacer(Modifier.weight(1f))
                    } else if (dueTasksData.isEmpty) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier.size(30.dp),
                                    tint = EInkTheme.Colors.darkGray
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = uiText(R.string.planner_no_tasks_due),
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = EInkTheme.Colors.darkGray
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (dueTasksData.dueTodayTasks.isNotEmpty()) {
                                item(key = "palma-header-due-today") {
                                    DueTaskSectionHeader(
                                        title = uiText(R.string.label_due_today),
                                        count = dueTasksData.dueTodayTasks.size
                                    )
                                }
                                items(dueTasksData.dueTodayTasks, key = { "palma-due-${it.id}" }) { task ->
                                    DueTaskRow(
                                        task = task,
                                        isOverdue = false,
                                        onClick = { onDueTaskClick(task) }
                                    )
                                }
                            }
                            if (dueTasksData.overdueTasks.isNotEmpty()) {
                                if (dueTasksData.dueTodayTasks.isNotEmpty()) {
                                    item(key = "palma-spacer-overdue") { Spacer(Modifier.height(6.dp)) }
                                }
                                item(key = "palma-header-overdue") {
                                    DueTaskSectionHeader(
                                        title = uiText(R.string.label_overdue_2),
                                        count = dueTasksData.overdueTasks.size
                                    )
                                }
                                items(dueTasksData.overdueTasks, key = { "palma-overdue-${it.id}" }) { task ->
                                    DueTaskRow(
                                        task = task,
                                        isOverdue = true,
                                        onClick = { onDueTaskClick(task) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Pinned bottom return bar — always reachable even on a busy day (64 dp bar, 48 dp buttons, 16 sp Bold)
        Divider(color = EInkTheme.Colors.primary, thickness = 1.5.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Palma.monthReturnBarHeight)
                .background(EInkTheme.Colors.white)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
                    .background(EInkTheme.Colors.white, RoundedCornerShape(8.dp))
                    .noRippleClickable { onWriteMemos() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = uiText(R.string.label_write_memos),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    maxLines = 1
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(EInkTheme.Colors.primary, RoundedCornerShape(8.dp))
                    .noRippleClickable { onWriteTasks() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = uiText(R.string.label_write_tasks),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.white,
                    maxLines = 1
                )
            }
        }
    }
}
