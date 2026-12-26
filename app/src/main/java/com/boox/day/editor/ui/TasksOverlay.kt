package com.boox.day.editor.ui

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import com.boox.day.i18n.uiText
import com.boox.day.editor.drawing.TasksRuledLinesSpec
import com.boox.day.editor.drawing.TaskRuleLines
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import com.boox.day.R
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.Task
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles
import com.boox.day.data.db.TaskDueDates

/**
 * Width of the control column containing checkbox, priority, due date, and move buttons.
 * This is used to ensure the canvas doesn't overlap with controls.
 *
 * Due dates are always enabled (no longer a user preference).
 */
val TASKS_CONTROL_COLUMN_WIDTH: Dp
    get() = tasksControlColumnWidth()

fun tasksControlColumnWidth(
    isPalma: Boolean = LayoutProfiles.isPalmaScreen,
    isNarrow: Boolean = LayoutProfiles.isNarrowScreen
): Dp = when {
    isPalma -> EInkTheme.TasksTab.controlColumnWidthPalma
    isNarrow -> EInkTheme.TasksTab.controlColumnWidthCompactProfile
    else -> EInkTheme.TasksTab.controlColumnWidthWithDueDates
}

/**
 * Height offset for top alignment.
 * OPTION C: SharedToolbar is now EXTERNAL to the canvas area, so minimal offset needed.
 * Just 1dp for visual separation/border alignment.
 */
val TASKS_TOOLBAR_OFFSET = 1.dp

/**
 * Control column for Tasks mode - positioned to the LEFT of the canvas.
 * Contains checkbox, priority dropdown, and chevron button for each task row.
 *
 * IMPORTANT: This is a SEPARATE composable from the canvas area.
 * The canvas (EditorSurface) should be placed to the RIGHT of this column
 * so that stylus input doesn't overlap with the controls.
 *
 * INTERACTIONS:
 * - Checkbox tap: Toggle task completion
 * - Priority tap: Open priority dropdown
 * - Chevron tap: Contextual action (type if empty, move if has content)
 * - Row long-press: Clear the task slot (if has content)
 *
 * @param tasks List of tasks for current page
 * @param taskHasContent Function to check if a task slot has content (strokes, text, metadata)
 * @param onCheckboxToggle Called when checkbox is toggled
 * @param onPriorityChange Called when priority is changed
 * @param onChevronTap Called when chevron is tapped (caller decides action based on content)
 * @param onChevronLongPress Called when chevron is long-pressed (direct edit)
 * @param onLongPressRow Called when row is long-pressed (for clearing)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TasksControlColumn(
    tasks: List<Task>,
    taskHasContent: (Task) -> Boolean,
    onCheckboxToggle: (Task) -> Unit,
    onCheckboxLongPress: () -> Unit,
    onPriorityChange: (Task, String) -> Unit,
    onDueDateTap: (Task) -> Unit,
    onChevronTap: (Task) -> Unit,
    onChevronLongPress: (Task) -> Unit,
    onLongPressRow: (Task) -> Unit,
    modifier: Modifier = Modifier,
    isPalma: Boolean = LayoutProfiles.isPalmaScreen,
    rules: TasksRuledLinesSpec? = null
) {
    val columnWidth = tasksControlColumnWidth(isPalma = isPalma)
    // With [rules] the column is as tall as the canvas rows and draws the canvas's own row lines
    // (TaskRuleLines), so each line runs straight from the column into the writing area
    val rowsHeight = rules?.let { with(LocalDensity.current) { it.rowsHeightPx.toDp() } }
    // Palma 3: the same grey as its row lines, not black (the owner, 8 Dec 2026: the lines were too strong)
    val railBorderColor = if (isPalma) EInkTheme.TasksTab.rowDividerColor else EInkTheme.Colors.darkGray
    Column(
        modifier = modifier
            .width(columnWidth)
            .fillMaxHeight()
            .background(EInkTheme.TasksTab.controlColumnBackground)
            .then(
                if (rules != null) {
                    Modifier.drawBehind {
                        val t = TaskRuleLines.thickness(rules.strokeWidthPx).toFloat()
                        val color = Color(rules.lineColorArgb)
                        // The same bottom limit as the canvas (drawTasksRuledLines): the rows, unless the
                        // column (as tall as the canvas) ends first, as during a full screen resize
                        for (top in TaskRuleLines.tops(rules, minOf(rules.rowsHeightPx, size.height))) {
                            drawRect(color, topLeft = Offset(0f, top.toFloat()), size = Size(size.width, t))
                        }
                    }
                } else Modifier
            )
            .then(
                if (isPalma) {
                    Modifier.drawBehind {
                        val stroke = EInkTheme.TasksTab.controlColumnBorderWidth.toPx()
                        drawLine(
                            color = railBorderColor,
                            start = Offset(size.width - stroke / 2f, 0f),
                            end = Offset(size.width - stroke / 2f, size.height),
                            strokeWidth = stroke
                        )
                    }
                } else Modifier
            )
    ) {
      // The rows fill the canvas rows' height (in full screen that can stop short of the bottom)
      Column(modifier = if (rowsHeight != null) Modifier.height(rowsHeight) else Modifier.fillMaxHeight()) {
        // Top spacer to match toolbar overlay offset - keeps rows aligned with canvas lines
        Spacer(modifier = Modifier.height(TASKS_TOOLBAR_OFFSET))

        tasks.forEachIndexed { index, task ->
            // key() provides stable identity to reduce unnecessary recomposition
            key(task.id) {
                val hasContent = taskHasContent(task)
                // Use extracted, stable composable to skip recomposition
                TaskControlRow(
                    isCompleted = task.isCompleted,
                    priority = task.priority,
                    dueDay = task.dueDay,
                    hasContent = hasContent,
                    rowIndex = index,
                    totalRows = tasks.size,
                    isPalma = isPalma,
                    showDivider = rules == null,
                    onCheckboxToggle = { onCheckboxToggle(task) },
                    onCheckboxLongPress = onCheckboxLongPress,
                    onPriorityChange = { newPriority -> onPriorityChange(task, newPriority) },
                    onDueDateTap = { onDueDateTap(task) },
                    onChevronTap = { onChevronTap(task) },
                    onChevronLongPress = { onChevronLongPress(task) },
                    onLongPressRow = { onLongPressRow(task) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
      }
    }
}

/**
 * Extracted row composable with stable parameters to enable skipping recomposition.
 * The Task object itself is unstable due to Date fields, so we pass primitives.
 *
 * Due dates are always enabled (no longer a user preference).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskControlRow(
    isCompleted: Boolean,
    priority: String,
    dueDay: String?,
    hasContent: Boolean,
    rowIndex: Int,
    totalRows: Int,
    isPalma: Boolean,
    showDivider: Boolean,
    onCheckboxToggle: () -> Unit,
    onCheckboxLongPress: () -> Unit,
    onPriorityChange: (String) -> Unit,
    onDueDateTap: () -> Unit,
    onChevronTap: () -> Unit,
    onChevronLongPress: () -> Unit,
    onLongPressRow: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showPriorityMenu by remember { mutableStateOf(false) }

    Column(modifier = modifier) {
        if (isPalma) {
            PalmaTaskControlRowContent(
                isCompleted = isCompleted,
                priority = priority,
                dueDay = dueDay,
                hasContent = hasContent,
                onCheckboxToggle = onCheckboxToggle,
                onCheckboxLongPress = onCheckboxLongPress,
                onCardTap = onChevronTap,
                onCardLongPress = onChevronLongPress,
                onLongPressRow = onLongPressRow,
                modifier = Modifier.weight(1f)
            )
        } else {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .combinedClickable(
                        // No ripple on e-ink (plan T3 / 13.3)
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { /* Regular tap does nothing on the row background */ },
                        onLongClick = {
                            // Long press clears the slot (if has content)
                            if (hasContent) {
                                onLongPressRow()
                            }
                        }
                    )
                    .padding(
                        start = EInkTheme.TasksTab.compactPaddingStart,
                        end = EInkTheme.TasksTab.compactPaddingEnd
                    ),
                verticalAlignment = Alignment.CenterVertically,
                // Use manual spacers for custom gaps
                horizontalArrangement = Arrangement.Start
            ) {
                // E-Ink Checkbox
                // Tap: toggle single task | Long-press: toggle all tasks on page
                EInkCheckbox(
                    checked = isCompleted,
                    onCheckedChange = { onCheckboxToggle() },
                    onLongPress = { onCheckboxLongPress() },
                    touchSize = EInkTheme.TasksTab.checkboxTouchCompact,
                    iconSize = EInkTheme.TasksTab.checkboxIconCompact
                )

                // Spacer after checkbox
                Spacer(modifier = Modifier.width(EInkTheme.TasksTab.compactGapAfterCheckbox))

                // Priority button with E-Ink optimized popup
                val isCompactProfile = LayoutProfiles.isNarrowScreen
                EInkPriorityButton(
                    priority = priority,
                    isCompleted = isCompleted,
                    showMenu = showPriorityMenu,
                    onShowMenuChange = { showPriorityMenu = it },
                    onPriorityChange = onPriorityChange,
                    touchSize = EInkTheme.TasksTab.priorityTouchCompact,
                    iconSize = EInkTheme.TasksTab.priorityIconCompact,
                    dueDay = if (isCompactProfile) dueDay else null,
                    onDueDateTap = if (isCompactProfile) onDueDateTap else null
                )

                if (!isCompactProfile) {
                    // Due Date button (always shown)
                    Spacer(modifier = Modifier.width(EInkTheme.TasksTab.compactGapAfterPriority))

                    EInkDueDateButton(
                        dueDay = dueDay,
                        isCompleted = isCompleted,
                        onClick = onDueDateTap
                    )
                }

                // Fixed gap before chevron
                Spacer(modifier = Modifier.width(EInkTheme.TasksTab.compactGap))

                val currentOnChevronTap by rememberUpdatedState(onChevronTap)
                val currentOnChevronLongPress by rememberUpdatedState(onChevronLongPress)
                Box(
                    modifier = Modifier
                        .width(if (isCompactProfile) 38.dp else EInkTheme.TasksTab.chevronTouchCompact)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { currentOnChevronTap() },
                                onLongPress = { currentOnChevronLongPress() }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = if (hasContent) uiText(R.string.writing_open_task_card) else uiText(R.string.label_type_task),
                        tint = EInkTheme.Colors.primary,
                        modifier = Modifier.size(EInkTheme.TasksTab.chevronIconCompact)
                    )
                }
            }
        }

        // Horizontal divider between rows (except last), when the column doesn't draw the canvas's lines
        if (showDivider && rowIndex < totalRows - 1) {
            Divider(
                color = EInkTheme.TasksTab.rowDividerColor,
                thickness = EInkTheme.TasksTab.rowDividerThickness,
                modifier = Modifier.padding(start = if (isPalma) 0.dp else 4.dp, end = if (isPalma) 0.dp else 4.dp)
            )
        }
    }
}

/**
 * Palma 3 calm 2-button left rail (88 dp total = 42 dp checkbox + 46 dp combined priority/card pill).
 * Every tap target is >= 6.7 mm wide and full row height. Priority changes live inside the Task Card.
 * Every row shows the pill, an empty row too (owner, 7 Dec 2026): until then an empty row showed
 * only its checkbox, and the place to tap for the card could not be seen.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PalmaTaskControlRowContent(
    isCompleted: Boolean,
    priority: String,
    dueDay: String?,
    hasContent: Boolean,
    onCheckboxToggle: () -> Unit,
    onCheckboxLongPress: () -> Unit,
    onCardTap: () -> Unit,
    onCardLongPress: () -> Unit,
    onLongPressRow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentOnCardTap by rememberUpdatedState(onCardTap)
    val currentOnCardLongPress by rememberUpdatedState(onCardLongPress)
    // A row in use gets the strong checkbox; an empty row a lighter one
    val rowInUse = hasContent || priority.isNotEmpty() || dueDay != null || isCompleted

    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
                onLongClick = { if (hasContent) onLongPressRow() }
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start
    ) {
        EInkCheckbox(
            checked = isCompleted,
            onCheckedChange = onCheckboxToggle,
            onLongPress = onCheckboxLongPress,
            touchSize = EInkTheme.TasksTab.checkboxTouchPalma,
            iconSize = EInkTheme.TasksTab.checkboxIconPalma,
            borderWidth = if (rowInUse) EInkTheme.TasksTab.checkboxBorderWidthPalma else 1.dp,
            borderColor = if (rowInUse) EInkTheme.Colors.primary else EInkTheme.Colors.darkGray
        )

        Box(
            modifier = Modifier
                .width(EInkTheme.TasksTab.cardPillTouchPalma)
                .fillMaxHeight()
                .padding(end = 4.dp)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { currentOnCardTap() },
                        onLongPress = { currentOnCardLongPress() }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            run {
                val isOverdue = dueDay != null && TaskDueDates.isOverdue(dueDay, isCompleted)
                val pillFill = when {
                    isCompleted -> EInkTheme.Colors.offWhite
                    priority == "A" -> EInkTheme.Colors.primary
                    else -> EInkTheme.Colors.white
                }
                val pillBorderColor = when {
                    isCompleted -> EInkTheme.Colors.gray
                    priority == "A" || priority == "B" -> EInkTheme.Colors.primary
                    else -> EInkTheme.Colors.darkGray
                }
                // Thinner on the Palma 3 since 8 Dec 2026 (the owner: the lines were too strong)
                val pillBorderWidth = when {
                    !isCompleted && priority == "B" -> 1.25.dp
                    !isCompleted && priority == "A" -> 1.25.dp
                    else -> 1.dp
                }
                val pillContentColor = when {
                    isCompleted -> EInkTheme.Colors.gray
                    priority == "A" -> EInkTheme.Colors.white
                    else -> EInkTheme.Colors.primary
                }

                Box(
                    modifier = Modifier.size(width = 38.dp, height = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 32.dp)
                            .height(25.dp)
                            .background(pillFill, RoundedCornerShape(5.dp))
                            .border(pillBorderWidth, pillBorderColor, RoundedCornerShape(5.dp))
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        if (priority.isNotEmpty()) {
                            Text(
                                text = priority,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = pillContentColor
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = if (hasContent) uiText(R.string.writing_open_task_card) else uiText(R.string.label_type_task),
                            tint = pillContentColor,
                            modifier = Modifier.size(if (priority.isNotEmpty()) 16.dp else 19.dp)
                        )
                    }

                    if (dueDay != null) {
                        if (isOverdue) {
                            OverdueAlertBadge(modifier = Modifier.align(Alignment.BottomEnd))
                        } else {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .size(8.dp)
                                    .background(EInkTheme.Colors.primary, CircleShape)
                                    .border(1.dp, EInkTheme.Colors.white, CircleShape)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Horizontal lines overlay for the canvas area.
 *
 * PERF: Uses drawWithCache to cache line position calculations.
 * The cache is invalidated only when size changes, avoiding redundant
 * calculations on every frame/composition.
 */
@Composable
fun TasksLinesOverlay(
    rowCount: Int = EInkTheme.TasksTab.rowCount,
    modifier: Modifier = Modifier
) {
    val lineColor = EInkTheme.TasksTab.rowDividerColor
    val strokeWidthDp = EInkTheme.TasksTab.rowDividerThickness
    val topOffsetDp = TASKS_TOOLBAR_OFFSET

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                // Cache these calculations - only recomputed when size changes
                val topOffsetPx = topOffsetDp.toPx()
                val strokeWidth = strokeWidthDp.toPx()
                val visibleHeight = size.height - topOffsetPx
                val rowHeight = visibleHeight / rowCount

                onDrawBehind {
                    // Draw a horizontal line at the BOTTOM of each row (row separators)
                    for (i in 0 until rowCount) {
                        val y = topOffsetPx + (i + 1) * rowHeight
                        drawLine(
                            color = lineColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = strokeWidth,
                            cap = StrokeCap.Butt
                        )
                    }
                }
            }
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EInkCheckbox(
    checked: Boolean,
    onCheckedChange: () -> Unit,
    onLongPress: () -> Unit = {},
    touchSize: Dp = EInkTheme.Global.touchTarget,
    iconSize: Dp = EInkTheme.Checkbox.size,
    borderWidth: Dp = EInkTheme.Checkbox.borderWidth,
    borderColor: androidx.compose.ui.graphics.Color = EInkTheme.Checkbox.borderColor,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .width(touchSize)
            .fillMaxHeight()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,  // No ripple for E-Ink
                onClick = { onCheckedChange() },
                onLongClick = { onLongPress() }
            ),
        contentAlignment = Alignment.Center
    ) {
        // Checkbox visual (can be smaller than touch target)
        Box(
            modifier = Modifier
                .size(iconSize)
                .background(
                    color = if (checked) EInkTheme.Checkbox.checkedBackground else EInkTheme.Colors.white,
                    shape = RoundedCornerShape(4.dp)
                )
                .border(
                    width = borderWidth,
                    color = if (checked) EInkTheme.Checkbox.borderColor else borderColor,
                    shape = RoundedCornerShape(4.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = EInkTheme.Checkbox.checkmarkColor,
                    modifier = Modifier.size((iconSize.value * 0.7f).dp)
                )
            }
        }
    }
}

@Composable
private fun EInkPriorityButton(
    priority: String,
    isCompleted: Boolean,
    showMenu: Boolean,
    onShowMenuChange: (Boolean) -> Unit,
    onPriorityChange: (String) -> Unit,
    touchSize: Dp = EInkTheme.TasksTab.priorityButtonSize,
    iconSize: Dp = EInkTheme.TasksTab.priorityButtonSize,
    // Compact screens only (plan Phase 1.5): due-date mark + calendar entry in the menu
    dueDay: String? = null,
    onDueDateTap: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .width(touchSize)
            .fillMaxHeight()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null  // No ripple for E-Ink
            ) { onShowMenuChange(true) },
        contentAlignment = Alignment.Center
    ) {
        // Priority button visual + badge snug on icon corner inside full-row-height tap target
        Box(
            modifier = Modifier.size(iconSize + 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(iconSize)
                    .background(
                        color = when {
                            isCompleted -> EInkTheme.Colors.offWhite
                            priority == "A" -> EInkTheme.Colors.primary  // Inverted for high priority
                            else -> EInkTheme.Colors.white
                        },
                        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    )
                    .border(
                        width = when {
                            isCompleted -> 1.dp
                            priority == "A" -> EInkTheme.Global.borderWidth
                            priority == "B" -> EInkTheme.Global.borderWidth
                            priority == "C" -> 1.dp
                            else -> 1.dp  // None - thin border
                        },
                        color = when {
                            isCompleted -> EInkTheme.Colors.gray
                            priority.isEmpty() -> EInkTheme.Colors.gray  // Gray for "none"
                            else -> EInkTheme.Colors.primary
                        },
                        shape = RoundedCornerShape(EInkTheme.Global.cornerRadius)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = priority.ifEmpty { "-" },
                    fontSize = EInkTheme.Typography.bodyMedium,
                    fontWeight = if (priority == "A" || priority == "B") FontWeight.Bold else FontWeight.Normal,
                    color = when {
                        isCompleted -> EInkTheme.Disabled.foreground
                        priority == "A" -> EInkTheme.Colors.white  // White text on black for "A"
                        else -> EInkTheme.Colors.primary
                    }
                )
            }

            // Compact: mark when a due date is set (monochrome-safe inverted "!" badge when overdue, dot otherwise)
            if (onDueDateTap != null && dueDay != null) {
                val isOverdue = TaskDueDates.isOverdue(dueDay, isCompleted)
                if (isOverdue) {
                    OverdueAlertBadge(modifier = Modifier.align(Alignment.BottomEnd))
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(7.dp)
                            .background(EInkTheme.Colors.primary, CircleShape)
                    )
                }
            }
        }

        // E-Ink optimized priority popup (no scrim, no shadow, no animation)
        if (showMenu) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, touchSize.value.toInt() + 4),
                onDismissRequest = { onShowMenuChange(false) },
                properties = PopupProperties(focusable = true)
            ) {
                Column(
                    modifier = Modifier
                        .width(140.dp)
                        .background(EInkTheme.PopupMenu.background)
                        .border(
                            width = EInkTheme.PopupMenu.borderWidth,
                            color = EInkTheme.PopupMenu.borderColor
                        )
                ) {
                    listOf(
                        "" to uiText(R.string.label_none),
                        "A" to uiText(R.string.label_a_high),
                        "B" to uiText(R.string.label_b_medium),
                        "C" to uiText(R.string.label_c_low)
                    ).forEach { (value, label) ->
                        val isSelected = priority == value
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(EInkTheme.MenuItem.height)
                                .background(
                                    if (isSelected) EInkTheme.Selection.background
                                    else EInkTheme.PopupMenu.background
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    onPriorityChange(value)
                                    onShowMenuChange(false)
                                }
                                .padding(horizontal = EInkTheme.MenuItem.horizontalPadding),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                text = label,
                                fontSize = EInkTheme.MenuItem.fontSize,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) EInkTheme.Selection.foreground
                                        else EInkTheme.MenuItem.textColor
                            )
                        }
                    }
                    // Compact: due date lives here until the task card (Phase T3)
                    if (onDueDateTap != null) {
                        Divider(color = EInkTheme.PopupMenu.borderColor, thickness = 0.5.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(EInkTheme.MenuItem.height)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    onShowMenuChange(false)
                                    onDueDateTap()
                                }
                                .padding(horizontal = EInkTheme.MenuItem.horizontalPadding),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Icon(
                                painter = painterResource(
                                    id = if (dueDay != null) R.drawable.ic_calendar_due_set
                                         else R.drawable.ic_calendar_due
                                ),
                                contentDescription = if (dueDay != null) uiText(R.string.writing_change_due_date) else uiText(R.string.writing_set_due_date),
                                tint = EInkTheme.Colors.primary,
                                modifier = Modifier.size(EInkTheme.TasksTab.calendarIconCompact)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Due date button for Tasks control column.
 * Shows calendar icon with visual state indicating:
 * - Empty (gray outline): No due date set
 * - Filled (black): Due date set
 * - Filled with badge: Overdue
 */
@Composable
private fun EInkDueDateButton(
    dueDay: String?,
    isCompleted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // One overdue rule (plan T2): overdue only from the day after the due day
    val isOverdue = TaskDueDates.isOverdue(dueDay, isCompleted)
    val hasDueDate = dueDay != null
    val touchSize = EInkTheme.TasksTab.calendarTouchCompact
    val iconSize = EInkTheme.TasksTab.calendarIconCompact

    Box(
        modifier = modifier
            .width(touchSize)
            .fillMaxHeight()
            // A ticked task's due date opens too (owner, 31 Oct 2026)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier.size(iconSize + 4.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(
                    id = if (hasDueDate) R.drawable.ic_calendar_due_set
                         else R.drawable.ic_calendar_due
                ),
                contentDescription = when {
                    isOverdue -> uiText(R.string.label_overdue_2)
                    hasDueDate -> uiText(R.string.writing_due_date_set)
                    else -> uiText(R.string.writing_set_due_date)
                },
                tint = when {
                    isOverdue -> EInkTheme.Colors.primary
                    hasDueDate -> EInkTheme.Colors.primary
                    else -> EInkTheme.TasksTab.dueDateIconColorEmpty
                },
                modifier = Modifier.size(iconSize)
            )

            // Overdue badge (monochrome-safe inverted "!" badge visible on Carta B&W and Kaleido)
            if (isOverdue) {
                OverdueAlertBadge(modifier = Modifier.align(Alignment.TopEnd))
            }
        }
    }
}

/** Monochrome-safe overdue alert badge: solid high-contrast circle with bold "!" and white rim. */
@Composable
private fun OverdueAlertBadge(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(13.dp)
            .background(EInkTheme.Colors.primary, CircleShape)
            .border(1.dp, EInkTheme.Colors.background, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "!",
            color = EInkTheme.Colors.background,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            lineHeight = 9.sp
        )
    }
}
