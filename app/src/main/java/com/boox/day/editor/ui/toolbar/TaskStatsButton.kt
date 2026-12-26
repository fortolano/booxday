package com.boox.day.editor.ui.toolbar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Celebration
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.MilitaryTech
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Star
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.data.db.TaskRepository
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Get appropriate icon and message based on streak count.
 * 8 Dec 2026 (owner's Palma 3 audit): black vector icons on every tablet; the colour emoji used
 * before (flame, trophy, bolt) showed as grey blobs on e-ink.
 */
private fun getStreakFeedback(streak: Int): Pair<ImageVector, String> {
    return when {
        streak == 0 -> Icons.Default.AcUnit to uiText(R.string.writing_complete_a_task_today)
        streak == 1 -> Icons.Default.LocalFireDepartment to uiText(R.string.writing_keep_it_up)
        streak in 2..4 -> Icons.Default.LocalFireDepartment to uiText(R.string.label_building_momentum)
        streak in 5..9 -> Icons.Default.LocalFireDepartment to uiText(R.string.label_on_fire)
        streak in 10..19 -> Icons.Default.Bolt to uiText(R.string.label_unstoppable)
        streak in 20..29 -> Icons.Default.Star to uiText(R.string.label_productivity_star)
        else -> Icons.Default.EmojiEvents to uiText(R.string.label_legendary)
    }
}

/** A vector icon as big as the text symbol it replaced (sp token turned into dp). */
@Composable
private fun StatIcon(icon: ImageVector, size: TextUnit, tint: Color) {
    val sizeDp = with(LocalDensity.current) { size.toDp() }
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(sizeDp)
    )
}

/**
 * Mini stat row for the right column (Best Streak, Total Done, Days Active).
 * E-Ink optimized: enlarged text, black vector icon.
 */
@Composable
private fun MiniStatRow(
    symbol: ImageVector,
    label: String,
    value: String,
    theme: EInkTheme.StatsDialog
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(theme.miniStatHeight)
            .background(EInkTheme.Colors.offWhite, RoundedCornerShape(theme.miniStatCornerRadius))
            .padding(horizontal = theme.miniStatPaddingH, vertical = theme.miniStatPaddingV),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatIcon(symbol, theme.miniStatIconSize, EInkTheme.Colors.primary)
            Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))
            Text(
                text = label,
                fontSize = theme.miniStatLabelFontSize,
                color = EInkTheme.Colors.darkGray
            )
        }
        Text(
            text = value,
            fontSize = theme.miniStatValueFontSize,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
}

/**
 * Period stats row with progress bar (Today, This Week, This Month).
 * E-Ink optimized: thicker progress bar for visibility, enlarged fonts.
 */
@Composable
private fun CompactPeriodRow(
    title: String,
    completed: Int,
    total: Int,
    theme: EInkTheme.StatsDialog
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            fontSize = theme.labelFontSize,
            color = EInkTheme.Colors.darkGray,
            modifier = Modifier.width(theme.periodLabelWidth)
        )
        // Palma 3 (8 Dec 2026, owner's Palma 3 audit): "This Month" touched its bar there; a gap keeps them apart
        if (LayoutProfiles.isPalmaScreen) Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))

        // Progress bar - thicker for E-Ink visibility
        Box(
            modifier = Modifier
                .weight(1f)
                .height(theme.progressBarHeight)
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(theme.progressBarCornerRadius))
        ) {
            if (total > 0) {
                val progress = (completed.toFloat() / total).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .height(theme.progressBarHeight)
                        .background(EInkTheme.Colors.primary, RoundedCornerShape(theme.progressBarFillCornerRadius))
                )
            }
        }

        Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))

        Text(
            text = if (total > 0) "$completed/$total" else "—",
            fontSize = theme.labelFontSize,
            fontWeight = FontWeight.Bold,
            color = if (total > 0) EInkTheme.Colors.primary else EInkTheme.Colors.gray,
            modifier = Modifier.width(theme.periodCountWidth),
            textAlign = TextAlign.End
        )
    }
}

/**
 * Personal best record row (Best Day, Week, Month).
 * E-Ink optimized: enlarged badge and fonts, black vector icon in the badge.
 */
@Composable
private fun CompactBestRow(
    symbol: ImageVector,
    category: String,
    label: String?,
    count: Int?,
    theme: EInkTheme.StatsDialog
) {
    val hasData = label != null && count != null
    // Palma 3 (8 Dec 2026, owner's Palma 3 audit): the fixed row height cut "Nov 1 - …" after its first
    // line there; the row grows so a date range that wraps shows in full. Other tablets keep the fixed height.
    val isPalma = LayoutProfiles.isPalmaScreen

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isPalma) Modifier.heightIn(min = theme.bestRowHeight) else Modifier.height(theme.bestRowHeight))
            .background(EInkTheme.Colors.offWhite, RoundedCornerShape(theme.cornerRadius))
            .padding(horizontal = theme.bestRowPaddingH, vertical = theme.bestRowPaddingV),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(theme.bestBadgeSize)
                .background(if (hasData) EInkTheme.Colors.primary else EInkTheme.Colors.lightGray, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            StatIcon(symbol, theme.bestBadgeIconSize, EInkTheme.Colors.white)
        }

        Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = uiText(R.string.label_best_2, category),
                fontSize = theme.bestLabelFontSize,
                color = EInkTheme.Colors.gray
            )
            Text(
                text = label ?: "—",
                fontSize = theme.bestDateFontSize,
                fontWeight = FontWeight.Medium,
                color = if (hasData) EInkTheme.Colors.primary else EInkTheme.Colors.gray
            )
        }

        // Palma 3 (8 Dec 2026, owner's Palma 3 audit): "November" ran into "23"; a gap keeps the count clear
        if (isPalma) Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))

        Text(
            text = count?.toString() ?: "—",
            fontSize = theme.bestCountFontSize,
            fontWeight = FontWeight.Bold,
            color = if (hasData) EInkTheme.Colors.primary else EInkTheme.Colors.gray
        )
    }
}

/** Section title: a black vector icon and bold text ("Current Progress", "Personal Bests"). */
@Composable
private fun StatsSectionTitle(icon: ImageVector, text: String, theme: EInkTheme.StatsDialog) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatIcon(icon, theme.sectionTitleFontSize, EInkTheme.Colors.primary)
        Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))
        Text(
            text = text,
            fontSize = theme.sectionTitleFontSize,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
}

/** Period progress (day, week, month): the left half on tablets, full width on the Palma 3. */
@Composable
private fun PeriodStatsSection(
    isCurrentMonth: Boolean,
    selectedDate: LocalDate,
    todayStats: TaskRepository.PeriodStats?,
    weekStats: TaskRepository.PeriodStats?,
    monthStats: TaskRepository.PeriodStats?,
    theme: EInkTheme.StatsDialog,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        StatsSectionTitle(
            Icons.AutoMirrored.Filled.TrendingUp,
            if (isCurrentMonth) uiText(R.string.label_current_progress) else uiText(R.string.label_period_stats),
            theme
        )

        Spacer(modifier = Modifier.height(theme.sectionSpacing))

        todayStats?.let { stats ->
            CompactPeriodRow(stats.periodLabel, stats.completedCount, stats.totalWithContent, theme)
        }
        Spacer(modifier = Modifier.height(theme.periodRowSpacing))

        weekStats?.let { stats ->
            val weekLabel = if (isCurrentMonth) uiText(R.string.label_this_week) else stats.periodLabel
            CompactPeriodRow(weekLabel, stats.completedCount, stats.totalWithContent, theme)
        }
        Spacer(modifier = Modifier.height(theme.periodRowSpacing))

        monthStats?.let { stats ->
            val monthLabel = if (isCurrentMonth) uiText(R.string.label_this_month) else
                selectedDate.format(DisplayDates.dateTime("MMM yyyy"))
            CompactPeriodRow(monthLabel, stats.completedCount, stats.totalWithContent, theme)
        }
    }
}

/** Personal bests (day, week, month): the right half on tablets, full width on the Palma 3. */
@Composable
private fun PersonalBestsSection(
    engagementStats: TaskRepository.EngagementStats?,
    theme: EInkTheme.StatsDialog,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        StatsSectionTitle(Icons.Default.MilitaryTech, uiText(R.string.label_personal_bests), theme)

        Spacer(modifier = Modifier.height(theme.sectionSpacing))

        engagementStats?.let { stats ->
            CompactBestRow(Icons.Default.Star, uiText(R.string.label_day), stats.bestDay?.label, stats.bestDay?.count, theme)
            Spacer(modifier = Modifier.height(theme.bestRowSpacing))
            CompactBestRow(Icons.AutoMirrored.Filled.TrendingUp, uiText(R.string.label_week), stats.bestWeek?.label, stats.bestWeek?.count, theme)
            Spacer(modifier = Modifier.height(theme.bestRowSpacing))
            CompactBestRow(Icons.Default.Celebration, uiText(R.string.label_month), stats.bestMonth?.label, stats.bestMonth?.count, theme)
        }
    }
}

/**
 * Standalone Task Statistics Popup.
 * Extracted from TaskStatsButton for reuse in:
 * - Toolbar streak badge tap
 * - Hamburger menu "Statistics" item
 *
 * Shows comprehensive task statistics including:
 * - Current streak with motivational feedback
 * - Mini stats (best streak, total done, days active)
 * - Period progress (day, week, month)
 * - Personal bests (best day, week, month)
 */
@Composable
fun TaskStatsPopup(
    selectedDate: LocalDate = LocalDate.now(),
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    // Stats state
    var todayStats by remember { mutableStateOf<TaskRepository.PeriodStats?>(null) }
    var weekStats by remember { mutableStateOf<TaskRepository.PeriodStats?>(null) }
    var monthStats by remember { mutableStateOf<TaskRepository.PeriodStats?>(null) }
    var engagementStats by remember { mutableStateOf<TaskRepository.EngagementStats?>(null) }

    val today = LocalDate.now()
    val monthsFromNow = ChronoUnit.MONTHS.between(today.withDayOfMonth(1), selectedDate.withDayOfMonth(1))
    val isCurrentMonth = monthsFromNow == 0L
    val isFuture = selectedDate.isAfter(today)
    val isFarFuture = monthsFromNow >= 3
    val isFarPast = monthsFromNow <= -12

    // Load stats when popup opens or date changes
    LaunchedEffect(selectedDate) {
        withContext(Dispatchers.IO) {
            val taskRepo = TaskRepository(context)

            // Day label - contextual
            val dayLabel = when {
                selectedDate == today -> uiText(R.string.label_today)
                selectedDate == today.minusDays(1) -> uiText(R.string.label_yesterday_2)
                selectedDate == today.plusDays(1) -> uiText(R.string.label_tomorrow)
                else -> selectedDate.format(DisplayDates.dateTime("MMM d"))
            }
            todayStats = taskRepo.getStatsForDateRange(
                selectedDate.toString(),
                selectedDate.toString(),
                dayLabel
            )

            // Week stats with contextual label
            weekStats = taskRepo.getWeekStatsForDate(selectedDate)

            // Month stats with contextual label
            monthStats = taskRepo.getMonthStatsForDate(selectedDate)

            // Engagement stats (always global)
            engagementStats = taskRepo.getEngagementStats()
        }
    }

    val theme = EInkTheme.StatsDialog  // Shorthand for readability
    // Palma 3 (8 Dec 2026, owner's Palma 3 audit): the 407 dp window stacks the progress and bests
    // sections and may be taller than the screen, so it scrolls there.
    val isPalma = LayoutProfiles.isPalmaScreen
    val palmaScroll = rememberScrollState()

    Popup(
        alignment = Alignment.TopStart,  // Anchor at top-left
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        // Full-screen Box to achieve true screen-center positioning
        // (Popup alignment is relative to anchor, not screen)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .noRippleClickable { onDismiss() },  // Dismiss on background click
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .width(theme.width)
                    .background(EInkTheme.Colors.background, RoundedCornerShape(theme.cornerRadius))
                    .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(theme.cornerRadius))
                    .padding(theme.padding)
                    .noRippleClickable { /* Consume clicks on dialog content */ }
                    .then(if (isPalma) Modifier.verticalScroll(palmaScroll) else Modifier)
            ) {
            // Loading state
            if (todayStats == null || engagementStats == null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_loading_statistics),
                        fontSize = theme.labelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
            } else {
                // Header with contextual title
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val headerSymbol = when {
                        isFarFuture -> Icons.Default.Schedule
                        isFarPast -> Icons.Default.History
                        else -> Icons.Default.EmojiEvents
                    }
                    StatIcon(headerSymbol, theme.titleFontSize, EInkTheme.Colors.primary)
                    Spacer(modifier = Modifier.width(EInkTheme.Global.spacing))
                    Text(
                        text = when {
                            isCurrentMonth -> uiText(R.string.label_your_progress)
                            isFarFuture -> uiText(R.string.label_planning_ahead)
                            isFarPast -> uiText(R.string.label_looking_back)
                            isFuture -> uiText(R.string.label_future_tasks)
                            else -> selectedDate.format(DisplayDates.dateTime("MMMM yyyy"))
                        },
                        fontSize = theme.titleFontSize,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.Colors.primary
                    )
                }

                // Contextual hint for non-current dates
                if (!isCurrentMonth) {
                    Spacer(modifier = Modifier.height(theme.headerSpacing))
                    Text(
                        text = when {
                            isFarFuture -> uiText(R.string.writing_tasks_you_re_planning_for, selectedDate.format(DisplayDates.dateTime("MMMM yyyy")))
                            isFarPast -> uiText(R.string.writing_your_task_history_from, selectedDate.format(DisplayDates.dateTime("MMMM yyyy")))
                            isFuture -> uiText(R.string.writing_upcoming_tasks_for, selectedDate.format(DisplayDates.dateTime("MMM d, yyyy")))
                            else -> uiText(R.string.label_viewing, selectedDate.format(DisplayDates.dateTime("MMMM yyyy")))
                        },
                        fontSize = theme.hintFontSize,
                        color = EInkTheme.Colors.gray,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(theme.sectionSpacing))

                // ═══════════════════════════════════════════════════════════
                // STREAK + STATS ROW (enlarged E-Ink layout)
                // ═══════════════════════════════════════════════════════════
                engagementStats?.let { stats ->
                    val (streakSymbol, streakMessage) = getStreakFeedback(stats.currentStreak)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(theme.columnSpacing)
                    ) {
                        // Streak box (left)
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .background(EInkTheme.Colors.offWhite, RoundedCornerShape(theme.cornerRadius))
                                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(theme.cornerRadius))
                                .padding(theme.sectionSpacing),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(theme.streakBadgeSize)
                                    .background(EInkTheme.Colors.primary, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                StatIcon(streakSymbol, theme.streakBadgeIconSize, EInkTheme.Colors.white)
                            }
                            Spacer(modifier = Modifier.width(theme.columnSpacing))
                            Column {
                                Text(
                                    text = if (stats.currentStreak > 0) uiText(R.string.label_day_streak, stats.currentStreak) else uiText(R.string.label_no_streak),
                                    fontSize = theme.streakTitleFontSize,
                                    fontWeight = FontWeight.Bold,
                                    color = EInkTheme.Colors.primary
                                )
                                Text(
                                    text = streakMessage,
                                    fontSize = theme.streakMessageFontSize,
                                    color = EInkTheme.Colors.darkGray,
                                    maxLines = 2
                                )
                            }
                        }

                        // Mini stat boxes (right)
                        Column(
                            modifier = Modifier.width(theme.miniStatColumnWidth),
                            verticalArrangement = Arrangement.spacedBy(theme.miniStatRowSpacing)
                        ) {
                            MiniStatRow(Icons.Default.LocalFireDepartment, uiText(R.string.label_best_streak), "${stats.longestStreak}", theme)
                            MiniStatRow(Icons.Default.Check, uiText(R.string.label_total_done), "${stats.totalCompleted}", theme)
                            MiniStatRow(Icons.Default.Bolt, uiText(R.string.label_days_active), "${stats.totalDaysActive}", theme)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(theme.dividerSpacing))
                Divider(color = EInkTheme.Divider.color, thickness = EInkTheme.Divider.thickness)
                Spacer(modifier = Modifier.height(theme.dividerSpacing))

                // ═══════════════════════════════════════════════════════════
                // TWO-COLUMN LAYOUT: Period Stats | Personal Bests
                // ═══════════════════════════════════════════════════════════
                if (isPalma) {
                    // Palma 3 (8 Dec 2026, owner's Palma 3 audit): side by side the halves were ~170 dp
                    // wide there, so the progress bars shrank to small squares and the best-week dates
                    // were cut. Stacked, each section gets the full width.
                    PeriodStatsSection(isCurrentMonth, selectedDate, todayStats, weekStats, monthStats, theme, Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(theme.dividerSpacing))
                    Divider(color = EInkTheme.Divider.color, thickness = EInkTheme.Divider.thickness)
                    Spacer(modifier = Modifier.height(theme.dividerSpacing))
                    PersonalBestsSection(engagementStats, theme, Modifier.fillMaxWidth())
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(theme.columnSpacing)
                    ) {
                        // LEFT COLUMN: Period Stats
                        PeriodStatsSection(isCurrentMonth, selectedDate, todayStats, weekStats, monthStats, theme, Modifier.weight(1f))

                        // Vertical divider
                        Box(
                            modifier = Modifier
                                .width(theme.verticalDividerWidth)
                                .height(180.dp)
                                .background(theme.verticalDividerColor)
                        )

                        // RIGHT COLUMN: Personal Bests
                        PersonalBestsSection(engagementStats, theme, Modifier.weight(1f))
                    }
                }

                Spacer(modifier = Modifier.height(theme.buttonTopSpacing))

                // Close button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(theme.buttonHeight)
                        .background(EInkTheme.Colors.primary, RoundedCornerShape(theme.buttonCornerRadius))
                        .noRippleClickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = uiText(R.string.label_close),
                        fontSize = theme.buttonFontSize,
                        fontWeight = FontWeight.Medium,
                        color = EInkTheme.Colors.white
                    )
                }
            }
        }  // End Column
        }  // End Box (full-screen wrapper)
    }
}
