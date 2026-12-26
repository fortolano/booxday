package com.boox.day.editor.ui.toolbar

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.views.EditorTab

/**
 * Palma 3 approved all-top writing toolbar (Toolbars A):
 * - Row 1 (38 dp): [Memos | Tasks] folder tabs + page switcher (< 1/2 >) + Full-Screen toggle
 * - Row 2 (42 dp): 8 evenly spaced writing tools (Pen, Eraser, Undo, Redo, QuickAdd/Lasso, AI, Notes, Overflow)
 * - No bottom bar: leaves the bottom edge completely open for the hand while writing on lower rows.
 *
 * Extracted out of [SharedToolbar] to keep SharedToolbar safely under ART's JIT method-size limit.
 */
@Composable
internal fun PalmaAllTopToolbar(
    currentTab: EditorTab,
    memosPageCount: Int,
    tasksPageCount: Int,
    onSelectMemos: () -> Unit,
    onSelectTasks: () -> Unit,
    hasPageNav: Boolean,
    pageNumber: Int,
    totalPages: Int,
    isPageLabelClickable: Boolean,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onPageLabelClick: () -> Unit,
    currentStrokeSizePx: Float?,
    penTool: @Composable () -> Unit,
    eraserTool: @Composable () -> Unit,
    undoButton: @Composable () -> Unit,
    redoButton: @Composable () -> Unit,
    fifthTool: @Composable () -> Unit,
    aiTool: @Composable () -> Unit,
    notesTool: @Composable () -> Unit,
    menuButton: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(EInkTheme.Toolbar.background)
    ) {
        // Row 1: Sheet Header (Folder tabs + page switcher + expand/collapse)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(EInkTheme.Palma.sheetHeaderHeight)
                .padding(start = 6.dp, end = 4.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            // Memos / Tasks folder tabs
            Row(
                modifier = Modifier.height(46.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                PalmaSheetTab(
                    label = uiText(R.string.label_memos_2),
                    pageCount = memosPageCount,
                    isSelected = currentTab == EditorTab.Memos,
                    onClick = onSelectMemos
                )
                PalmaSheetTab(
                    label = uiText(R.string.label_tasks_2),
                    pageCount = tasksPageCount,
                    isSelected = currentTab == EditorTab.Tasks,
                    onClick = onSelectTasks
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            // Page switcher + Full-Screen toggle (vertically centered in sheet bar)
            Row(
                modifier = Modifier.fillMaxHeight(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasPageNav) {
                    PalmaPageNavControl(
                        pageNumber = pageNumber,
                        totalPages = totalPages,
                        isLabelClickable = isPageLabelClickable,
                        onPreviousPage = onPreviousPage,
                        onNextPage = onNextPage,
                        onLabelClick = onPageLabelClick
                    )
                    // A clear gap so a tap meant for > doesn't open full screen (owner, 8 Dec 2026)
                    Spacer(modifier = Modifier.width(8.dp))
                }
                FullScreenToolbarButton(buttonSize = 46.dp)
            }
        }

        Divider(color = EInkTheme.Colors.primary, thickness = 1.25.dp)

        // Row 2: All 8 writing tools evenly distributed across 440 dp (~54 dp each)
        CompositionLocalProvider(LocalToolbarIconScale provides 0.96f) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(EInkTheme.Palma.writingToolRowHeight)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    penTool()
                    // Subtle stroke-width bar showing current thickness at a glance
                    if (currentStrokeSizePx != null) {
                        val barThickness = when {
                            currentStrokeSizePx <= 3f -> 1.5.dp
                            currentStrokeSizePx <= 8f -> 2.dp
                            currentStrokeSizePx <= 20f -> 3.dp
                            else -> 4.dp
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 3.dp)
                                .width(16.dp)
                                .height(barThickness)
                                .background(EInkTheme.Colors.primary, RoundedCornerShape(1.dp))
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { eraserTool() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { undoButton() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { redoButton() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { fifthTool() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { aiTool() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { notesTool() }
                Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) { menuButton() }
            }
        }

        Divider(color = EInkTheme.Colors.primary, thickness = 1.25.dp)
    }
}

@Composable
private fun PalmaSheetTab(
    label: String,
    pageCount: Int,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val tabShape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
    Box(
        modifier = Modifier
            .height(if (isSelected) 44.dp else 40.dp)
            .noRippleClickable { onClick() }
            .then(
                if (isSelected) {
                    Modifier.background(EInkTheme.Toolbar.buttonBackgroundSelected, tabShape)
                } else {
                    Modifier
                        .background(Color.Transparent, tabShape)
                        .border(1.25.dp, EInkTheme.Colors.darkGray, tabShape)
                }
            )
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = buildAnnotatedString {
                append(label)
                if (pageCount > 1) {
                    withStyle(
                        SpanStyle(
                            fontSize = if (isSelected) 15.sp else 14.sp
                        )
                    ) {
                        append(" · $pageCount")
                    }
                }
            },
            fontSize = if (isSelected) 17.sp else 16.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
            color = if (isSelected) EInkTheme.Toolbar.iconColorSelected else EInkTheme.Colors.darkGray,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun PalmaPageNavControl(
    pageNumber: Int,
    totalPages: Int,
    isLabelClickable: Boolean,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onLabelClick: () -> Unit
) {
    val leftInteraction = remember { MutableInteractionSource() }
    val leftPressed by leftInteraction.collectIsPressedAsState()
    val rightInteraction = remember { MutableInteractionSource() }
    val rightPressed by rightInteraction.collectIsPressedAsState()

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 46.dp)
                .clickable(indication = null, interactionSource = leftInteraction) { onPreviousPage() }
                .background(
                    if (leftPressed) EInkTheme.Selection.background else Color.Transparent,
                    RoundedCornerShape(4.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            PalmaNavChevron(
                isLeft = true,
                color = if (leftPressed) EInkTheme.Selection.foreground else EInkTheme.Colors.primary,
                modifier = Modifier.size(26.dp)
            )
        }

        Box(
            modifier = Modifier
                .height(46.dp)
                .widthIn(min = 36.dp)
                .padding(horizontal = 4.dp)
                .then(
                    if (isLabelClickable) Modifier.noRippleClickable { onLabelClick() }
                    else Modifier
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "$pageNumber/$totalPages",
                modifier = Modifier.wrapContentWidth(unbounded = true),
                softWrap = false,
                maxLines = 1,
                overflow = TextOverflow.Visible,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                textAlign = TextAlign.Center,
                textDecoration = if (isLabelClickable) TextDecoration.Underline else null
            )
        }

        Box(
            modifier = Modifier
                .size(width = 44.dp, height = 46.dp)
                .clickable(indication = null, interactionSource = rightInteraction) { onNextPage() }
                .background(
                    if (rightPressed) EInkTheme.Selection.background else Color.Transparent,
                    RoundedCornerShape(4.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            PalmaNavChevron(
                isLeft = false,
                color = if (rightPressed) EInkTheme.Selection.foreground else EInkTheme.Colors.primary,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

@Composable
private fun PalmaNavChevron(
    isLeft: Boolean,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            if (isLeft) {
                moveTo(w * 0.68f, h * 0.24f)
                lineTo(w * 0.32f, h * 0.50f)
                lineTo(w * 0.68f, h * 0.76f)
            } else {
                moveTo(w * 0.32f, h * 0.24f)
                lineTo(w * 0.68f, h * 0.50f)
                lineTo(w * 0.32f, h * 0.76f)
            }
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = w * 0.10f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}
