package com.boox.day.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Checkbox
import androidx.compose.material.CheckboxDefaults
import androidx.compose.material.DropdownMenu
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.runtime.Composable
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
import com.boox.day.ui.dialogs.ActionButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * The Task Sync card in Preferences (task sync plan step 2.6, Oct 2026; owner decision 8): off by
 * default; once on, the service and account, the lists to sync, "New tasks go to", what happened
 * last and what needs the user. Design approved by the owner from render images (30 Oct 2026): every
 * line in a section with a heading, lists in two columns, "New tasks go to" as one picker line.
 * CalDAV task lists (plan step 4.6, Nov 2026): the service is chosen while off, one at a time.
 */
internal data class TaskSyncCardState(
    val on: Boolean,
    /** Why it can't be turned on (Private Mode, no account that has tasks), or null. */
    val cantTurnOn: String? = null,
    val chosen: TaskSyncChoice? = null,
    /** The accounts tasks can sync with; with more than one, it is chosen while off (decision 32). */
    val choices: List<TaskSyncChoice> = emptyList(),
    /** Why a connected account isn't among them (iCloud), or null. */
    val notListed: String? = null,
    val lists: List<TaskSyncCardList> = emptyList(),
    val newTasksListId: String? = null,
    /** "Last synced today at 10:42", "Syncing…", "Waiting for a connection". */
    val status: String? = null,
    val needsReconnect: Boolean = false,
    /** The account was removed in Calendar Accounts: Reconnect can't help (owner decision 41). */
    val accountGone: Boolean = false,
    /** Deletes waiting for the user's OK (more than 20 at once). */
    val deletesWaiting: Int = 0,
    /** Days a new task from Google waits on (all 10 pages full), as shown ("Mon 3 Nov"). */
    val fullDays: List<String> = emptyList(),
    /** Tasks deleted in Google but changed here since, now on the tablet only. */
    val keptChangedHere: Int = 0
)

internal data class TaskSyncCardList(val id: String, val title: String, val ticked: Boolean)

/** A service tasks can sync with: a Google account, an Outlook account's To Do, or a CalDAV account from Calendar Accounts. */
internal data class TaskSyncChoice(
    /** "google:<email>", "microsoft:<account id>" or "caldav:<account id>". */
    val key: String,
    /** "Google Tasks", "Microsoft To Do", "Nextcloud", "Fastmail", or the server for Other ("dav.example.com"). */
    val service: String,
    /** The account's address or sign-in name. */
    val account: String,
    val isGoogle: Boolean,
    /** Microsoft To Do (owner decisions 79-84): signed in like Google, so Reconnect works here. */
    val isMicrosoft: Boolean = false
) {
    /** In sentences: "Google", "Microsoft To Do", "Nextcloud", the server. */
    val shortName: String get() = if (isGoogle) "Google" else service
    val label: String get() = "$service · $account"
}

internal class TaskSyncCardActions(
    val turnOn: (Boolean) -> Unit = {},
    val choose: (String) -> Unit = {},
    val tickList: (String, Boolean) -> Unit = { _, _ -> },
    val newTasksTo: (String) -> Unit = {},
    val syncNow: () -> Unit = {},
    val reconnect: () -> Unit = {},
    val keepInService: () -> Unit = {},
    val deleteInService: () -> Unit = {}
)

@Composable
internal fun TaskSyncCardContent(state: TaskSyncCardState, actions: TaskSyncCardActions = TaskSyncCardActions()) {
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = state.chosen?.let { uiText(R.string.label_sync_with, it.service) } ?: uiText(R.string.label_sync_tasks),
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
            EInkToggle(checked = state.on, onCheckedChange = actions.turnOn, enabled = state.on || state.cantTurnOn == null)
        }

        if (!state.on) {
            state.cantTurnOn?.let { Section(uiText(R.string.planner_before_you_can_turn_it_on)) { Note(it) } }
            if (state.cantTurnOn == null && state.choices.size > 1) {
                Section(uiText(R.string.label_sync_with_2)) {
                    Column {
                        for (choice in state.choices) {
                            RadioOption(label = choice.label, isSelected = choice.key == state.chosen?.key, onClick = { actions.choose(choice.key) })
                        }
                    }
                    state.notListed?.let { Note(it) }
                }
            }
            state.status?.let { status -> Section(uiText(R.string.label_sync_status_2)) { Note(status) } }
            val service = state.chosen?.service ?: uiText(R.string.planner_your_task_service)
            Section(uiText(R.string.planner_when_you_turn_it_on)) {
                Note(
                    uiText(R.string.planner_your_unfinished_tasks_from_today_on_go_to, service) +
                        uiText(R.string.planner_come_to_their_days_here_ticked_tasks_and)
                )
            }
            return@Column
        }

        // Each part in its own section, what needs the user first
        val chosen = state.chosen
        val name = chosen?.shortName ?: uiText(R.string.label_the_service)
        val noList = state.lists.isNotEmpty() && state.lists.none { it.ticked }
        val needsYou = state.needsReconnect || state.accountGone || state.deletesWaiting > 0 || state.fullDays.isNotEmpty() || noList
        if (needsYou) {
            Section(uiText(R.string.planner_needs_your_attention)) {
                if (noList) Attention(uiText(R.string.planner_tick_at_least_one_list_below_until_then)) {}
                if (state.accountGone) {
                    Attention(
                        uiText(R.string.planner_the_account_task_sync_uses_isn_t_connected, chosen?.label.orEmpty()) +
                            uiText(R.string.planner_connect_it_again_in_calendar_accounts_or_turn)
                    ) {}
                } else if (state.needsReconnect && chosen?.isGoogle != false) {
                    Attention(uiText(R.string.planner_google_needs_you_to_sign_in_again_before)) {
                        ActionButton(text = uiText(R.string.label_reconnect), onClick = actions.reconnect)
                    }
                } else if (state.needsReconnect && chosen?.isMicrosoft == true) {
                    Attention(uiText(R.string.planner_microsoft_needs_you_to_sign_in_again_before)) {
                        ActionButton(text = uiText(R.string.label_reconnect), onClick = actions.reconnect)
                    }
                } else if (state.needsReconnect) {
                    // The password is the calendar account's: fixed once there, for both
                    Attention(uiText(R.string.message_refused_the_password_sign_in_again_in_settings_2, name)) {}
                }
                if (state.deletesWaiting > 0) {
                    Attention(
                        uiText(R.string.planner_tasks_you_cleared_on_the_tablet_would_be, state.deletesWaiting, chosen?.service ?: name) +
                            uiText(R.string.planner_sync_waits_until_you_choose)
                    ) {
                        val where = when {
                            chosen?.isGoogle != false -> uiText(R.string.label_in_google)
                            chosen?.isMicrosoft == true -> uiText(R.string.planner_in_to_do)
                            else -> uiText(R.string.label_on_server)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
                            EinkSecondaryButton(text = uiText(R.string.label_keep_2, where), onClick = actions.keepInService, width = 180.dp)
                            ActionButton(text = uiText(R.string.label_delete_3, where), onClick = actions.deleteInService, modifier = Modifier.width(180.dp))
                        }
                    }
                }
                for (day in state.fullDays) {
                    Attention(uiText(R.string.planner_a_task_from_is_waiting_is_full_10, name, day)) {}
                }
            }
        }

        Section(uiText(R.string.label_synced_with)) {
            Text(chosen?.label.orEmpty(), fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
            Note(
                when {
                    chosen?.isGoogle != false -> uiText(R.string.planner_words_ticked_due_date_and_subtasks)
                    // Owner decisions 79-81: subtasks as steps, priority A as the star
                    chosen?.isMicrosoft == true -> uiText(R.string.planner_words_ticked_due_date_reminder_priority_a_as)
                    else -> uiText(R.string.planner_words_ticked_due_date_reminder_priority_and_subtasks)
                }
            )
        }

        Section(uiText(R.string.planner_lists_to_sync)) {
            // Two columns: people keep many lists (the owner has 8), in Google's own order
            Column {
                for (pair in state.lists.chunked(2)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
                        for (list in pair) ListTick(list, actions, Modifier.weight(1f))
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        Section(uiText(R.string.planner_new_tasks_go_to)) {
            Note(uiText(R.string.planner_tasks_you_write_in_booxday_tasks_from_stay, name))
            NewTasksToPicker(state, actions)
        }

        Section(uiText(R.string.label_sync_status_2)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.status.orEmpty(),
                    modifier = Modifier.weight(1f),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary
                )
                EinkSecondaryButton(text = uiText(R.string.label_sync_now_2), onClick = actions.syncNow, width = 120.dp)
            }
        }

        if (state.keptChangedHere > 0) {
            Section(uiText(R.string.planner_kept_on_the_tablet)) {
                Note(
                    if (state.keptChangedHere == 1) uiText(R.string.planner_1_task_deleted_in_stays_on_the_tablet, name)
                    else uiText(R.string.planner_tasks_deleted_in_stay_on_the_tablet_only, state.keptChangedHere, name)
                )
            }
        }
    }
}

/** One part of the card: a line above it, its heading, then its content. */
@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(EInkTheme.Global.borderWidth)
                .background(EInkTheme.Colors.borderStrong)
        )
        Heading(title)
        content()
    }
}

@Composable
private fun ListTick(list: TaskSyncCardList, actions: TaskSyncCardActions, modifier: Modifier) {
    Row(
        modifier = modifier
            .sizeIn(minHeight = 40.dp)
            .noRippleClickable { actions.tickList(list.id, !list.ticked) },
        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = list.ticked,
            onCheckedChange = { actions.tickList(list.id, it) },
            colors = CheckboxDefaults.colors(
                checkedColor = EInkTheme.Colors.primary,
                uncheckedColor = EInkTheme.Colors.darkGray,
                checkmarkColor = EInkTheme.Colors.white
            )
        )
        Text(
            list.title,
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** The chosen list on one line; tapped, the ticked lists to choose from (one line, however many lists). */
@Composable
private fun NewTasksToPicker(state: TaskSyncCardState, actions: TaskSyncCardActions) {
    var open by remember { mutableStateOf(false) }
    val ticked = state.lists.filter { it.ticked }
    val chosen = ticked.firstOrNull { it.id == state.newTasksListId }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = EInkTheme.Global.touchTarget)
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                .noRippleClickable(enabled = ticked.isNotEmpty()) { open = true }
                .padding(horizontal = EInkTheme.Global.paddingMedium),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = chosen?.title ?: uiText(R.string.planner_choose_a_list),
                modifier = Modifier.weight(1f),
                fontSize = EInkTheme.Typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(Icons.Default.ArrowDropDown, contentDescription = uiText(R.string.label_choose), tint = EInkTheme.Colors.primary)
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier
                .background(EInkTheme.Colors.background)
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary)
                .heightIn(max = 360.dp)
        ) {
            NewTasksToChoices(ticked, state.newTasksListId) { id ->
                actions.newTasksTo(id)
                open = false
            }
        }
    }
}

/** The choices inside the picker; its own composable for the render test (a menu is a popup). */
@Composable
internal fun NewTasksToChoices(lists: List<TaskSyncCardList>, chosenId: String?, choose: (String) -> Unit) {
    Column {
        for (list in lists) {
            RadioOption(label = list.title, isSelected = list.id == chosenId, onClick = { choose(list.id) })
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
}

@Composable
private fun Note(text: String) {
    Text(text, fontSize = EInkTheme.Preferences.explanationFontSize, color = EInkTheme.Colors.darkGray)
}

/** A boxed message with what to do about it. */
@Composable
private fun Attention(text: String, buttons: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.Global.cornerRadius))
            .padding(EInkTheme.Global.paddingMedium),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
    ) {
        Text(text, fontSize = EInkTheme.Typography.bodyMedium, color = EInkTheme.Colors.primary)
        buttons()
    }
}
