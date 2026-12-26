package com.boox.day.ui.dialogs

import com.boox.day.i18n.uiText
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import com.boox.day.ProjectInfo
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.components.ScrollableWithIndicator
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import com.boox.day.R
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.material.LocalTextStyle
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.ui.components.ScrollMoreBar
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ScrollState
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.LayoutProfiles

/**
 * Help Dialog for BooxDay
 * Split-screen layout: Left navigation (30%) + Right content (70%)
 * Optimized for e-ink display with high contrast and clear typography
 */
@Composable
fun HelpDialog(
    onDismiss: () -> Unit
) {
    // Palma 3 (8 Dec 2026, owner's Palma 3 audit): its ~407 dp window left the text a 210 dp column
    // beside the menu, so there Help is one column: the topic list first, then one topic full width.
    // Nothing is marked in the list until a topic has been opened.
    val isPalma = LayoutProfiles.isPalmaScreen
    var selectedSection by remember { mutableIntStateOf(if (isPalma) -1 else 0) }
    var palmaShowingTopic by remember { mutableStateOf(false) }

    val sections = remember {
        listOf(
            HelpSection(uiText(R.string.guide_quick_start), Icons.Default.PlayArrow),
            HelpSection(uiText(R.string.guide_touch_gestures), Icons.Default.TouchApp),
            HelpSection(uiText(R.string.guide_writing_memos), Icons.Default.Edit),
            HelpSection(uiText(R.string.label_task_management), Icons.Default.CheckBox),
            HelpSection(uiText(R.string.label_calendar_sync), Icons.Default.CalendarToday),
            HelpSection(uiText(R.string.label_search), Icons.Default.Search),
            HelpSection(uiText(R.string.label_ai_features), Icons.Default.AutoAwesome),
            HelpSection(uiText(R.string.guide_smart_link), Icons.Default.Link),
            HelpSection(uiText(R.string.guide_voice_input), Icons.Default.Mic),
            HelpSection(uiText(R.string.guide_e_ink_sleep_screen), Icons.Default.PhoneAndroid),
            HelpSection(uiText(R.string.guide_data_troubleshooting), Icons.Default.Warning),
            HelpSection(uiText(R.string.guide_key_legends), Icons.Default.VpnKey),
            HelpSection(uiText(R.string.label_support_booxday), Icons.Default.LocalCafe)
        )
    }

    Popup(
        alignment = Alignment.Center,
        // Palma 3: Back from a topic returns to the topic list; from the list it closes Help
        onDismissRequest = { if (isPalma && palmaShowingTopic) palmaShowingTopic = false else onDismiss() },
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.PanelDialog.widthFraction)  // Oct 2026: was 0.85f
                    .fillMaxHeight(EInkTheme.PanelDialog.heightFraction)  // was 0.80f
                    .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            ) {
                // Header
                HelpHeader(onDismiss = onDismiss)

                Divider(color = EInkTheme.Colors.primary, thickness = EInkTheme.Global.borderWidth)

                // Main content: Split screen
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    if (isPalma) {
                        // Palma 3 (8 Dec 2026, owner's Palma 3 audit): one column, list or topic
                        if (palmaShowingTopic) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                HelpBackToTopics(onBack = { palmaShowingTopic = false })
                                Divider(color = EInkTheme.Colors.primary, thickness = EInkTheme.Global.borderWidth)
                                HelpContent(
                                    sectionIndex = selectedSection,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                )
                            }
                        } else {
                            NavigationMenu(
                                sections = sections,
                                selectedIndex = selectedSection,
                                onSectionSelected = {
                                    selectedSection = it
                                    palmaShowingTopic = true
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    } else {
                        val menuWidth = helpMenuWidth(sections, maxWidth)
                        Row(modifier = Modifier.fillMaxSize()) {
                            // Left Navigation (30%, wider only if a word wouldn't fit)
                            NavigationMenu(
                                sections = sections,
                                selectedIndex = selectedSection,
                                onSectionSelected = { selectedSection = it },
                                modifier = Modifier
                                    .width(menuWidth)
                                    .fillMaxHeight()
                            )

                            // Vertical Divider
                            Divider(
                                color = EInkTheme.Colors.primary,
                                modifier = Modifier
                                    .width(EInkTheme.Global.borderWidth)
                                    .fillMaxHeight()
                            )

                            // Right Content (the rest)
                            HelpContent(
                                sectionIndex = selectedSection,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HelpHeader(onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = EInkTheme.Global.padding, vertical = EInkTheme.Global.paddingMedium),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Help,
                contentDescription = null,
                tint = EInkTheme.Colors.primary,
                modifier = Modifier.size(EInkTheme.Global.iconSize)
            )
            Text(
                text = uiText(R.string.guide_help_user_guide),
                fontSize = EInkTheme.Typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
        }

        OutlinedButton(
            onClick = onDismiss,
            modifier = Modifier.height(EInkTheme.Button.height),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = EInkTheme.Colors.primary
            ),
            border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary),
            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
        ) {
            Text(
                text = uiText(R.string.label_close),
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

/**
 * "← Topics" row above a topic on the Palma 3 (8 Dec 2026, owner's Palma 3 audit): goes back to the
 * topic list. The whole row is the target, at least 48 dp tall (no 48 dp token in EInkTheme).
 */
@Composable
private fun HelpBackToTopics(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .noRippleClickable { onBack() }
            .padding(horizontal = EInkTheme.Global.padding, vertical = EInkTheme.Global.paddingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = null,
            tint = EInkTheme.Colors.primary,
            modifier = Modifier.size(EInkTheme.Global.iconSize)
        )
        Text(
            text = uiText(R.string.guide_topics),
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
    }
}

/**
 * Help's menu column: 30% of the split, wider only when its longest word (bold, as when selected)
 * wouldn't fit beside the icon (Nov 2026, owner's choice: "Troubleshooting" broke inside the word on
 * the Go 6). Matches the row layout in [NavigationMenu]: side padding, 20 dp icon, gap.
 */
@Composable
private fun helpMenuWidth(sections: List<HelpSection>, splitWidth: Dp): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val style = LocalTextStyle.current.merge(TextStyle(fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold))
    val longestWord = remember(sections, measurer, density, style) {
        sections.flatMap { it.title.split(' ') }.maxOf { measurer.measure(it, style, softWrap = false).size.width }
    }
    val needed = with(density) { longestWord.toDp() } +
        EInkTheme.Global.padding * 2 + 20.dp + EInkTheme.Global.paddingSmall + 2.dp
    return maxOf(splitWidth * 0.30f, needed).coerceAtMost(splitWidth * 0.5f)
}

@Composable
private fun NavigationMenu(
    sections: List<HelpSection>,
    selectedIndex: Int,
    onSectionSelected: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    Box(modifier = modifier.background(EInkTheme.Colors.background)) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(sections) { index, section ->
                val isSelected = index == selectedIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = EInkTheme.Global.touchTarget)
                        .noRippleClickable { onSectionSelected(index) }
                        .background(
                            if (isSelected) EInkTheme.Colors.primary
                            else EInkTheme.Colors.background
                        )
                        .padding(horizontal = EInkTheme.Global.padding, vertical = EInkTheme.Global.paddingMedium),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
                ) {
                    Icon(
                        imageVector = section.icon,
                        contentDescription = null,
                        tint = if (isSelected) EInkTheme.Colors.background
                               else EInkTheme.Colors.darkGray,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = section.title,
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                        color = if (isSelected) EInkTheme.Colors.background
                                else EInkTheme.Colors.primary
                    )
                }

                if (index < sections.lastIndex) {
                    Divider(
                        color = EInkTheme.Colors.lightGray,
                        thickness = EInkTheme.Global.borderWidth
                    )
                }
            }
        }
        ScrollMoreBar(listState)
    }
}

@Composable
private fun HelpContent(
    sectionIndex: Int,
    modifier: Modifier = Modifier
) {
    // E-Ink: use ScrollableWithIndicator for scroll feedback. Each topic opens at its top (Oct 2026:
    // one scroll state for all topics kept the last topic's position)
    ScrollableWithIndicator(
        modifier = modifier,
        scrollState = remember(sectionIndex) { ScrollState(0) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(EInkTheme.Global.padding),
            verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)
        ) {
            when (sectionIndex) {
                0 -> QuickStartContent()
                1 -> TouchGesturesContent()
                2 -> WritingMemosContent()
                3 -> TaskManagementContent()
                4 -> CalendarSyncContent()
                5 -> SearchContent()
                6 -> AiFeaturesContent()
                7 -> SmartLinkContent()
                8 -> VoiceInputContent()
                9 -> EInkOptimizationContent()
                10 -> TroubleshootingContent()
                11 -> KeyLegendsContent()
                12 -> SupportContent()
            }
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 1: QUICK START
// Oct 2026: every Help topic rewritten from the code (plan 4.7); labels are the app's own
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun QuickStartContent() {
    SectionHeader(uiText(R.string.guide_quick_start))

    SectionSubtitle(uiText(R.string.guide_welcome_to_booxday))
    BodyText(uiText(R.string.guide_a_daily_planner_for_your_boox_tablet_the))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_the_screen))
    BulletItem(uiText(R.string.label_calendar), uiText(R.string.guide_tap_a_date_to_open_that_day_long))
    BulletItem(uiText(R.string.label_events_2), uiText(R.string.guide_the_chosen_day_s_events))
    BulletItem(uiText(R.string.label_memos_2), uiText(R.string.guide_pages_for_handwriting_and_drawing))
    BulletItem(uiText(R.string.label_tasks_2), uiText(R.string.guide_rows_for_your_tasks_10_to_a_page))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_getting_around))
    BulletPoint(uiText(R.string.guide_the_today_button_a_calendar_with_today_s))
    BulletPoint(uiText(R.string.guide_the_arrows_in_the_toolbar_turn_the_day))
    BulletPoint(uiText(R.string.guide_the_full_screen_switch_hides_the_calendar_to))
    BulletPoint(uiText(R.string.guide_at_the_end_of_the_toolbar_holds_screen))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_settings))
    BodyText(uiText(R.string.guide_the_settings_menu_has_preferences_calendar_sync_calendar))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 2: TOUCH GESTURES
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun TouchGesturesContent() {
    SectionHeader(uiText(R.string.guide_touch_gestures))

    SectionSubtitle(uiText(R.string.guide_your_pen_writes_your_finger_opens_and_selects))
    BodyText(uiText(R.string.guide_for_a_long_press_hold_your_finger_still))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

    SectionSubheader(uiText(R.string.label_calendar))

    GestureItem(
        gesture = uiText(R.string.guide_tap_a_date),
        action = uiText(R.string.guide_open_that_day)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_a_date),
        action = uiText(R.string.guide_preview_the_day),
        details = uiText(R.string.guide_a_popup_shows_how_many_events_and_tasks)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

    SectionSubheader(uiText(R.string.guide_tasks_tab))

    GestureItem(
        gesture = uiText(R.string.guide_tap_on_a_row),
        action = uiText(R.string.guide_open_the_task),
        details = uiText(R.string.guide_on_an_empty_row_it_opens_type_task)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press),
        action = uiText(R.string.guide_edit_the_text),
        details = uiText(R.string.guide_opens_the_text_editor_straight_away)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_a_checkbox),
        action = uiText(R.string.guide_tick_the_whole_page),
        details = uiText(R.string.guide_ticks_every_task_on_the_page_if_they)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_a_task_row),
        action = uiText(R.string.guide_clear_the_task),
        details = uiText(R.string.guide_removes_the_task_from_its_row)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

    SectionSubheader(uiText(R.string.guide_memos_tab))

    GestureItem(
        gesture = uiText(R.string.guide_long_press_an_image),
        action = uiText(R.string.guide_select_it),
        details = uiText(R.string.guide_image_selected_appears_with_corner_handles_to_resize)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_an_attachment),
        action = uiText(R.string.guide_select_it),
        details = uiText(R.string.guide_attachment_selected_move_it_like_an_image)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_a_text_box),
        action = uiText(R.string.guide_select_it),
        details = uiText(R.string.guide_tap_inside_a_selected_text_box_to_edit)
    )

    GestureItem(
        gesture = uiText(R.string.guide_long_press_an_empty_spot),
        action = uiText(R.string.guide_select_an_area),
        details = uiText(R.string.guide_selection_mode_and_a_target_appear_drag_a)
    )

    GestureItem(
        gesture = uiText(R.string.guide_two_finger_tap),
        action = uiText(R.string.label_paste),
        details = uiText(R.string.guide_pastes_ink_or_an_image_you_copied_in)
    )

    GestureItem(
        gesture = uiText(R.string.guide_slide_two_fingers),
        action = uiText(R.string.guide_move_the_page),
        details = uiText(R.string.guide_move_both_fingers_together_to_see_ink_below)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

    SectionSubheader(uiText(R.string.guide_troubleshooting))

    TroubleshootingItem(
        problem = uiText(R.string.guide_long_press_not_working),
        solution = uiText(R.string.guide_hold_your_finger_still_a_long_press_that)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_in_selection_mode_by_accident),
        solution = uiText(R.string.guide_tap_anywhere_else_to_leave_it)
    )
}

/**
 * A styled gesture item showing the gesture name, action, and optional details.
 */
@Composable
private fun GestureItem(gesture: String, action: String, details: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = EInkTheme.Global.spacingSmall)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.borderStrong, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
            .padding(EInkTheme.Global.paddingMedium)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = gesture,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = action,
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = EInkTheme.Colors.darkGray
            )
        }
        if (details != null) {
            Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
            Text(
                text = details,
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.gray
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 3: WRITING & MEMOS
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun WritingMemosContent() {
    SectionHeader(uiText(R.string.guide_writing_memos))

    SectionSubtitle(uiText(R.string.guide_your_pages_for_the_day))
    BodyText(uiText(R.string.guide_a_day_has_as_many_memo_pages_as))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_toolbar))
    BulletItem(uiText(R.string.guide_pens), uiText(R.string.guide_pen_fountain_pen_marker_pencil_and_brush_tap))
    BulletItem(uiText(R.string.guide_erasers), uiText(R.string.guide_standard_eraser_and_stroke_eraser_with_scribble_to))
    BulletItem(uiText(R.string.label_lasso_select), uiText(R.string.guide_draw_around_ink_to_select_it_then_move))
    BulletItem(uiText(R.string.label_insert), uiText(R.string.guide_image_background_table_link_file_a_pdf_epub))
    BulletItem(uiText(R.string.guide_ai_tools), uiText(R.string.guide_voice_to_text_recognize_handwriting_summarize_translate_and))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_page_actions))
    BulletItem(uiText(R.string.guide_export_pages), uiText(R.string.guide_a_page_a_day_a_week_or_dates))
    BulletItem(uiText(R.string.guide_a_week_in_one_pdf), uiText(R.string.guide_choose_this_week_and_pdf_you_get_a))
    BulletItem(uiText(R.string.guide_notes_for_obsidian), uiText(R.string.guide_choose_markdown_each_day_gets_a_note_with))
    BulletItem(uiText(R.string.guide_clear_this_page), uiText(R.string.guide_empties_the_page_and_keeps_it))
    BulletItem(uiText(R.string.label_delete_page_2), uiText(R.string.guide_removes_the_page))
    BulletItem(uiText(R.string.writing_clear_this_day_s_memos), uiText(R.string.guide_empties_every_memo_page_of_the_day_on))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_full_screen))
    BodyText(uiText(R.string.guide_the_full_screen_switch_hides_the_calendar_so))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    // Cross-device plan phase 3 (Dec 2026); the owner approved the words on 8 Dec 2026
    SectionSubheader(uiText(R.string.guide_pages_from_a_bigger_tablet))
    BodyText(uiText(R.string.guide_a_memo_written_on_a_bigger_tablet_is))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 4: TASK MANAGEMENT
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun TaskManagementContent() {
    SectionHeader(uiText(R.string.label_task_management))

    SectionSubtitle(uiText(R.string.guide_one_row_per_task))
    BodyText(uiText(R.string.guide_a_task_page_has_10_rows_and_a))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_writing_a_task))
    BodyText(uiText(R.string.guide_write_on_a_row_with_the_pen_booxday))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_the_task_card_tap_on_a_task))
    BulletItem(uiText(R.string.guide_edit_text_convert_to_text), uiText(R.string.guide_type_the_text_or_turn_the_handwriting_into))
    BulletItem(uiText(R.string.label_move), uiText(R.string.guide_to_another_date_copy_keeps_it_here_too))
    BulletItem(uiText(R.string.label_repeat), uiText(R.string.guide_makes_it_a_recurring_task))
    BulletItem(uiText(R.string.label_reminder), uiText(R.string.guide_a_time_to_be_reminded))
    BulletItem(uiText(R.string.label_break_down_2), uiText(R.string.guide_splits_it_into_smaller_tasks_ai))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_priorities))
    BodyText(uiText(R.string.guide_tap_a_row_s_priority_button_when_none))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_done_and_streak))
    BulletPoint(uiText(R.string.guide_tick_the_checkbox_the_row_gets_a_line))
    BulletPoint(uiText(R.string.guide_or_cross_the_task_out_as_on_paper))
    BulletPoint(uiText(R.string.guide_the_flame_in_the_calendar_header_counts_the))
    BulletPoint(uiText(R.string.guide_clear_this_day_s_tasks_empties_the_task))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_start_your_day))
    BodyText(uiText(R.string.guide_the_first_time_you_open_today_s_tasks))

    // Task sync (Oct 2026): only in builds that have it (owner decision 36)
    if (TASK_SYNC_AVAILABLE) {
        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

        SectionSubheader(uiText(R.string.guide_task_sync_settings_preferences))
        BodyText(uiText(R.string.guide_keeps_your_tasks_in_step_with_google_tasks))
        BulletPoint(uiText(R.string.guide_what_syncs_a_task_s_words_typed_or))
        BulletPoint(uiText(R.string.guide_with_microsoft_to_do_subtasks_are_steps_only))
        BulletPoint(uiText(R.string.guide_tasks_from_your_phone_come_to_their_due))
        BulletPoint(uiText(R.string.guide_it_syncs_when_you_open_booxday_about_10))
        BulletPoint(uiText(R.string.guide_clearing_or_deleting_a_synced_task_deletes_it))
        BulletPoint(uiText(R.string.guide_icloud_can_t_be_used_apple_doesn_t))
    }
}

/** Where an iCloud or other CalDAV account's password goes (plan step 3.8). */
private val CALDAV_PASSWORD_HELP: String get() = uiText(R.string.guide_the_password_of_an_icloud_or_other_account)

/** Task sync's texts show only in builds that have it (owner decision 36: release builds until Google approves). */
private val TASK_SYNC_AVAILABLE: Boolean get() = com.boox.day.BuildConfig.TASK_SYNC_ENABLED

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 5: CALENDAR & SYNC
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun CalendarSyncContent() {
    SectionHeader(uiText(R.string.label_calendar_sync))

    SectionSubtitle(uiText(R.string.guide_your_calendars_on_the_tablet))
    BodyText(uiText(R.string.guide_your_memos_tasks_and_calendar_are_stored_on))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_meetings))
    BodyText(uiText(R.string.guide_open_an_event_and_take_notes_for_it))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_sharing_to_booxday))
    BodyText(uiText(R.string.guide_in_another_app_tap_share_then_add_to))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_from_handwriting_to_the_calendar))
    BodyText(uiText(R.string.guide_in_memos_lasso_what_you_wrote_such_as))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_week_view))
    BodyText(uiText(R.string.guide_tap_week_in_the_day_header_to_see))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_calendar_mode_settings_calendar_sync))
    BulletItem(uiText(R.string.label_private_mode), uiText(R.string.guide_everything_stays_on_the_tablet_no_account_needed))
    BulletItem(uiText(R.string.label_cloud_sync), uiText(R.string.guide_also_shows_your_google_outlook_icloud_and_other))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_accounts_settings_calendar_accounts))
    BulletPoint(uiText(R.string.guide_add_gmail_account_add_workspace_account_add_outlook))
    BulletPoint(uiText(R.string.guide_on_the_icloud_more_tab_add_icloud_fastmail))
    BulletPoint(uiText(R.string.guide_a_home_server_with_its_own_security_certificate))
    BulletPoint(uiText(R.string.guide_disconnect_removes_an_account_from_booxday))
    BulletPoint(uiText(R.string.guide_a_new_event_goes_to_a_cloud_calendar))
    BulletPoint(uiText(R.string.guide_events_sync_from_two_months_back_to_three))
    BulletPoint(
        uiText(R.string.guide_booxday_asks_google_for_little_access_to_your) +
            if (TASK_SYNC_AVAILABLE) uiText(R.string.guide_task_sync_asks_google_separately_for_google_tasks) else ""
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_sync_status))
    BodyText(
        uiText(R.string.guide_the_cloud_icon_in_the_calendar_header_turns) +
            (if (TASK_SYNC_AVAILABLE) uiText(R.string.guide_tap_it_to_sync_now_calendars_and_tasks) else uiText(R.string.guide_tap_it_to_sync_now)) +
            uiText(R.string.guide_next_to_it_syncing_sync_failed_or_the)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    // What Multi-Device Sync carries (9 Dec 2026): a reader asked whether it includes BOOX Notes,
    // Google or Outlook events and tasks from other apps. Checked against devicesync/ that day.
    SectionSubheader(uiText(R.string.guide_multi_device_sync_what_goes_where))
    BulletItem(uiText(R.string.guide_copied_to_your_other_boox_tablets), uiText(R.string.guide_memo_pages_ink_typed_text_pictures_backgrounds_tasks))
    BulletItem(uiText(R.string.guide_each_tablet_gets_itself), uiText(R.string.guide_google_outlook_icloud_and_other_online_calendars_connect))
    BulletItem(uiText(R.string.guide_stays_on_each_tablet), uiText(R.string.guide_boox_notes_booxday_s_links_to_them_and))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_privacy))
    BodyText(
        if (TASK_SYNC_AVAILABLE) {
            uiText(R.string.guide_calendar_sync_sends_and_receives_events_with_task) +
                CALDAV_PASSWORD_HELP
        } else {
            uiText(R.string.guide_calendar_sync_sends_and_receives_events_only_memos) +
                CALDAV_PASSWORD_HELP
        }
    )
    BodyText(uiText(R.string.guide_the_marks_on_the_calendar_are_in_key))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 6: SEARCH
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun SearchContent() {
    SectionHeader(uiText(R.string.label_search))

    SectionSubtitle(uiText(R.string.guide_find_anything_in_your_planner))
    BodyText(uiText(R.string.guide_tap_the_magnifier_in_the_calendar_header_and))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_what_it_finds))
    BulletItem(uiText(R.string.guide_memos_and_boox_notes), uiText(R.string.guide_the_words_read_from_your_handwriting_once_the))
    BulletItem(uiText(R.string.label_tasks_2), uiText(R.string.guide_typed_text_and_handwriting_read_on_the_tablet))
    BulletItem(uiText(R.string.label_events_2), uiText(R.string.guide_from_your_calendar_accounts_and_the_tablet_s))
    BodyText(uiText(R.string.guide_the_filters_all_memos_tasks_events_and_notes))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_how_it_matches))
    BodyText(uiText(R.string.guide_each_word_you_type_matches_the_start_of))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_results))
    BulletPoint(uiText(R.string.guide_up_to_50_best_matches_first_then_the))
    BulletPoint(uiText(R.string.guide_memo_and_boox_notes_results_show_their_topic))
    BulletPoint(uiText(R.string.guide_tap_a_result_to_go_to_its_day))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 7: AI FEATURES
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun AiFeaturesContent() {
    SectionHeader(uiText(R.string.label_ai_features))

    SectionSubtitle(uiText(R.string.guide_optional_on_your_own_openrouter_account))
    BodyText(uiText(R.string.guide_ai_features_run_on_your_own_openrouter_account))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_setting_up_settings_ai_settings))
    BulletItem(uiText(R.string.label_connect_openrouter), uiText(R.string.guide_booxday_explains_openrouter_then_opens_it_in_the))
    BulletItem(uiText(R.string.guide_paying_for_ai), uiText(R.string.guide_signing_up_is_free_free_models_need_no))
    BulletItem(uiText(R.string.label_ai_features), uiText(R.string.guide_the_switch_for_voice_input_the_ai_tools))
    BulletItem(uiText(R.string.label_ai_models), uiText(R.string.guide_the_model_for_each_job_reading_handwriting_voice))
    BulletItem(uiText(R.string.label_ai_options), uiText(R.string.guide_how_many_smart_suggestions_fewer_normal_or_more))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_ai_tools_in_memos))
    BulletItem(uiText(R.string.writing_voice_to_text), uiText(R.string.guide_dictate_booxday_adds_punctuation_and_capitals_and_lists))
    BulletItem(uiText(R.string.guide_recognize_handwriting), uiText(R.string.guide_reads_the_page_s_ink_copy_the_text))
    BulletItem(uiText(R.string.guide_summarize_and_translate), uiText(R.string.guide_the_current_page_or_all_pages_of_the))
    BulletItem(uiText(R.string.guide_convert_memo_to_tasks), uiText(R.string.guide_finds_tasks_in_your_notes_tick_the_ones))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_task_ai))
    BulletItem(uiText(R.string.writing_optimize_my_day), uiText(R.string.guide_proposes_changes_to_your_day_such_as_moving))
    BulletItem(uiText(R.string.label_smart_suggestions), uiText(R.string.guide_task_ideas_from_your_calendar_recent_tasks_and))
    BulletItem(uiText(R.string.writing_sort_by_priority), uiText(R.string.guide_orders_this_page_or_the_whole_day_by))
    BulletItem(uiText(R.string.writing_break_down_task), uiText(R.string.guide_splits_a_big_task_into_smaller_ones))
    BulletItem(uiText(R.string.label_daily_summary), uiText(R.string.guide_what_you_finished_today_move_unfinished_tasks_to))
    BulletItem(uiText(R.string.label_weekly_summary), uiText(R.string.guide_the_week_s_totals_your_best_and_toughest))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_how_the_ai_works))
    BodyText(uiText(R.string.guide_when_you_use_an_ai_feature_only_what))
    BodyText(uiText(R.string.guide_the_first_time_you_use_optimize_my_day))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 8: SMART LINK
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun SmartLinkContent() {
    SectionHeader(uiText(R.string.guide_smart_link))

    SectionSubtitle(uiText(R.string.guide_your_boox_notes_linked_to_your_events))
    BodyText(uiText(R.string.guide_booxday_reads_the_notes_you_write_in_the))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_setting_up_settings_boox_notes_search))
    BulletPoint(uiText(R.string.guide_boox_notes_setup_has_three_steps_let_booxday))
    BulletPoint(uiText(R.string.guide_the_handwriting_search_tab_in_settings_boox_notes))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_using_it))
    BulletPoint(uiText(R.string.guide_open_boox_notes_with_the_b_in_the))
    BulletPoint(uiText(R.string.guide_tap_a_note_to_see_its_pages_and))
    BulletPoint(uiText(R.string.guide_review_suggestions_shows_each_note_with_its_likely))
    BulletPoint(uiText(R.string.guide_new_notes_may_link_themselves_when_the_match))
    BulletPoint(uiText(R.string.guide_the_more_button_has_check_for_new_notes))
    BulletPoint(uiText(R.string.guide_an_event_s_details_show_its_notes_with))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_tips))
    BulletPoint(uiText(R.string.guide_names_and_topics_in_a_note_s_title))
    BulletPoint(uiText(R.string.guide_a_date_in_the_title_sets_the_note))
    BulletPoint(uiText(R.string.guide_action_items_in_a_calendar_event_s_meeting))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_privacy))
    BodyText(uiText(R.string.guide_finding_topics_and_linking_notes_to_events_run))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 9: VOICE INPUT
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun VoiceInputContent() {
    SectionHeader(uiText(R.string.guide_voice_input))

    SectionSubtitle(uiText(R.string.guide_speak_instead_of_writing))
    BodyText(uiText(R.string.guide_voice_needs_ai_features_turned_on_settings_ai))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_where))
    BulletItem(uiText(R.string.writing_voice_to_text), uiText(R.string.guide_the_ai_button_in_memos_dictate_a_note))
    BulletItem(uiText(R.string.guide_voice_events), uiText(R.string.guide_the_microphone_in_the_calendar_header_or_in))
    BodyText(uiText(R.string.guide_recording_stops_by_itself_a_few_seconds_after))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_two_ways_to_turn_voice_into_text))
    BulletItem(uiText(R.string.guide_google_speech_recognition), uiText(R.string.guide_free_with_no_key_or_credit_used_whenever))
    BulletItem(uiText(R.string.guide_ai_on_openrouter), uiText(R.string.guide_only_for_tablets_without_google_s_speech_recognition))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_troubleshooting))

    TroubleshootingItem(
        problem = uiText(R.string.guide_voice_not_working),
        solution = uiText(R.string.guide_check_the_microphone_permission_in_android_settings_apps)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_ai_voice_not_working),
        solution = uiText(R.string.guide_ai_on_openrouter_needs_an_openrouter_key_and)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_speech_not_recognized),
        solution = uiText(R.string.guide_speak_closer_to_the_microphone_reduce_background_noise)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_privacy_data))
    BulletPoint(uiText(R.string.guide_google_speech_google_s_speech_service_on_the))
    BulletPoint(uiText(R.string.guide_ai_on_openrouter_the_audio_clip_goes_to))
    BodyText(uiText(R.string.guide_booxday_keeps_no_recordings_the_audio_is_held))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 10: E-INK & SLEEP SCREEN
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun EInkOptimizationContent() {
    SectionHeader(uiText(R.string.guide_e_ink_sleep_screen))

    SectionSubtitle(uiText(R.string.guide_built_for_your_boox_tablet))
    BodyText(uiText(R.string.guide_booxday_uses_no_animations_and_shows_meaning_in))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_screen_refresh))
    BodyText(uiText(R.string.guide_if_traces_of_earlier_screens_remain_ghosting_tap))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_my_day_on_your_home_screen))
    BodyText(uiText(R.string.guide_a_widget_with_today_s_events_and_tasks))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_my_day_on_your_sleep_screen))
    BodyText(uiText(R.string.guide_shows_your_day_when_you_press_the_power))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_display_tips))
    BulletPoint(uiText(R.string.guide_use_the_pen_to_write_and_your_finger))
    BulletPoint(uiText(R.string.guide_fewer_quick_gestures_mean_fewer_screen_refreshes))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 11: DATA & TROUBLESHOOTING
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun TroubleshootingContent() {
    SectionHeader(uiText(R.string.guide_data_troubleshooting))

    SectionSubtitle(uiText(R.string.guide_your_data_updates_and_fixes))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_backup_settings_data_backup))
    BodyText(uiText(R.string.guide_your_data_is_kept_in_booxday_s_private))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_daily_notes_markdown))
    BodyText(uiText(R.string.guide_turn_it_on_in_preferences_each_day_s))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_updates))
    BodyText(uiText(R.string.guide_a_while_after_it_starts_booxday_checks_for))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_if_booxday_closes_unexpectedly))
    BodyText(uiText(R.string.guide_at_the_next_start_booxday_closed_unexpectedly_offers))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    TroubleshootingItem(
        problem = uiText(R.string.guide_pen_not_writing),
        solution = uiText(R.string.guide_close_any_open_popup_or_menu_the_pen)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_sync_failed),
        solution = uiText(R.string.guide_check_the_wi_fi_if_it_keeps_failing)
    )

    // BOOX freezing (Nov 2026, owner decision 73)
    TroubleshootingItem(
        problem = uiText(R.string.guide_reminders_missing_or_nothing_syncs_while_booxday_is),
        solution = uiText(R.string.guide_boox_freezes_apps_it_thinks_you_re_done)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_can_t_find_an_export),
        solution = uiText(R.string.guide_look_in_documents_booxday_calendar_in_the_folder)
    )

    TroubleshootingItem(
        problem = uiText(R.string.guide_screen_showing_artifacts),
        solution = uiText(R.string.guide_tap_screen_refresh)
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 13: SUPPORT BOOXDAY
// Buy Me a Coffee (Oct 2026): its own topic after Key Legends (owner, 30 Oct 2026)
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun SupportContent() {
    SectionHeader(uiText(R.string.label_support_booxday))

    SectionSubtitle(uiText(R.string.guide_for_the_price_of_a_cup_of_coffee))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_why_booxday_is_free))
    BodyText(uiText(R.string.guide_booxday_has_no_ads_no_subscription_and_nothing))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_how_a_coffee_helps))
    BulletPoint(uiText(R.string.guide_time_for_new_features_like_the_ones_in))
    BulletPoint(uiText(R.string.guide_fixes_for_new_boox_tablets_and_firmware_updates))
    BulletPoint(uiText(R.string.guide_fixes_for_the_bugs_you_report))
    BulletPoint(uiText(R.string.guide_the_openrouter_credit_used_to_test_booxday_s))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_how_to_buy_me_a_coffee))
    BodyText(uiText(R.string.guide_tap_buy_me_a_coffee_to_open_the))
    WebsiteLink(uiText(R.string.guide_buy_me_a_coffee), ProjectInfo.SUPPORT_URL)
    Image(
        painter = painterResource(id = R.drawable.support_qr),
        contentDescription = uiText(R.string.dialog_qr_code_for, ProjectInfo.SUPPORT_URL),
        modifier = Modifier.size(132.dp)
    )
    BodyText(uiText(R.string.guide_it_s_never_required_booxday_stays_free_for))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_other_ways_to_help))
    BodyText(uiText(R.string.guide_tell_a_friend_with_a_boox_about_booxday))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))
}

// ═══════════════════════════════════════════════════════════════════════════════
// REUSABLE COMPONENTS
// ═══════════════════════════════════════════════════════════════════════════════

private data class HelpSection(
    val title: String,
    val icon: ImageVector
)

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
}

@Composable
private fun SectionSubtitle(text: String) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = EInkTheme.Colors.darkGray
    )
}

@Composable
private fun SectionSubheader(text: String) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Bold,
        color = EInkTheme.Colors.primary
    )
    Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
}

@Composable
private fun BodyText(text: String, isMono: Boolean = false) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyLarge,
        fontWeight = FontWeight.Normal,
        color = EInkTheme.Colors.darkGray,
        fontFamily = if (isMono) androidx.compose.ui.text.font.FontFamily.Monospace else null
    )
}

@Composable
private fun BulletPoint(text: String) {
    Row(
        modifier = Modifier.padding(start = EInkTheme.Global.spacingSmall, top = EInkTheme.Global.spacingSmall),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
    ) {
        Text(
            text = "•",
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        Text(
            text = text,
            fontSize = EInkTheme.Typography.bodyLarge,
            color = EInkTheme.Colors.darkGray
        )
    }
}

@Composable
private fun BulletItem(label: String, description: String) {
    Row(
        modifier = Modifier.padding(start = EInkTheme.Global.spacingSmall, top = EInkTheme.Global.spacingSmall),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
    ) {
        Text(
            text = "•",
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        Column {
            Text(
                text = label,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = description,
                fontSize = EInkTheme.Typography.bodyLarge,
                color = EInkTheme.Colors.darkGray
            )
        }
    }
}

@Composable
private fun TroubleshootingItem(problem: String, solution: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = EInkTheme.Global.spacingSmall)
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.borderStrong, RoundedCornerShape(EInkTheme.ModernDialog.OptionCard.cornerRadius))
            .padding(EInkTheme.Global.paddingMedium)
    ) {
        Text(
            text = problem,
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary
        )
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
        Text(
            text = solution,
            fontSize = EInkTheme.Typography.bodyLarge,
            color = EInkTheme.Colors.darkGray
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// SECTION 12: KEY LEGENDS
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun KeyLegendsContent() {
    SectionHeader(uiText(R.string.guide_key_legends))

    SectionSubtitle(uiText(R.string.guide_what_the_marks_mean))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_calendar))
    LegendItem(uiText(R.string.guide_small_black_mark), uiText(R.string.guide_under_the_number_the_day_has_events))
    LegendItem(uiText(R.string.guide_b_in_a_circle), uiText(R.string.guide_top_corner_the_day_has_boox_notes))
    LegendItem(uiText(R.string.guide_black_ring), uiText(R.string.label_today))
    LegendItem(uiText(R.string.guide_white_on_black), uiText(R.string.guide_the_day_you_picked))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.guide_day_header_above_the_tabs))
    LegendItem(uiText(R.string.guide_note_icon), uiText(R.string.guide_the_day_has_memos))
    LegendItem(uiText(R.string.guide_check_icon), uiText(R.string.guide_the_day_has_tasks))
    LegendItem("B", uiText(R.string.guide_the_day_has_boox_notes_tap_it_to))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_events_2))
    LegendItem(uiText(R.string.guide_b_badge), uiText(R.string.guide_linked_boox_notes_a_number_when_there_are))
    LegendItem(uiText(R.string.guide_dot_on_the_b), uiText(R.string.guide_a_linked_note_may_need_a_look))
    LegendItem(uiText(R.string.guide_camera_icon), uiText(R.string.guide_online_meeting_zoom_teams_meet_and_others))
    LegendItem(uiText(R.string.guide_lock), uiText(R.string.guide_read_only_event))
    LegendItem(uiText(R.string.guide_day_2_3), uiText(R.string.guide_one_day_of_an_event_that_spans_several))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_tasks_2))
    LegendItem(uiText(R.string.guide_filled_checkbox), uiText(R.string.guide_task_done_its_row_gets_a_line_through))
    LegendItem(uiText(R.string.guide_a_b_c_or), uiText(R.string.guide_priority_high_medium_low_or_none))
    LegendItem(uiText(R.string.guide_circular_arrows), uiText(R.string.guide_a_recurring_task))
    LegendItem(uiText(R.string.guide_flame), uiText(R.string.guide_in_the_calendar_header_your_task_streak))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_settings))
    LegendItem(uiText(R.string.guide_number_on_the_gear), uiText(R.string.guide_how_many_things_in_settings_need_you_such))
    LegendItem(uiText(R.string.guide_dot_in_the_menu), uiText(R.string.guide_the_setting_that_needs_you_with_the_reason))

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    SectionSubheader(uiText(R.string.label_boox_notes))
    LegendItem(uiText(R.string.guide_link_icon), uiText(R.string.guide_linked_the_event_s_title_follows))
    LegendItem(uiText(R.string.guide_star), uiText(R.string.guide_a_suggested_link))
    LegendItem(uiText(R.string.label_not_linked_2), uiText(R.string.guide_in_all_notes_shows_notes_without_a_link))
}

@Composable
private fun LegendItem(symbol: String, description: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = EInkTheme.Global.spacingSmall),
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = symbol,
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = EInkTheme.Colors.primary,
            modifier = Modifier.width(EInkTheme.Global.padding * 8)
        )
        Text(
            text = description,
            fontSize = EInkTheme.Typography.bodyLarge,
            color = EInkTheme.Colors.darkGray,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun WebsiteLink(label: String, url: String) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .noRippleClickable {
                // No browser on the tablet: the tap does nothing rather than crash
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
            .padding(vertical = EInkTheme.Global.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = label,
            fontSize = EInkTheme.Typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.Colors.primary,
            textDecoration = TextDecoration.Underline
        )
        Icon(
            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
            contentDescription = uiText(R.string.label_open_link),
            tint = EInkTheme.Colors.gray,
            modifier = Modifier.size(14.dp)
        )
    }
}
