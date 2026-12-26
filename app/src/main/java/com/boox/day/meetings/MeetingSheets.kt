package com.boox.day.meetings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.dialogs.ActionButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

private val Ink = EInkTheme.Colors.primary

data class RecapActionUi(val text: String, val due: String? = null, val ticked: Boolean = true)

/** The parts of a recap on one page of the sheet; an empty part isn't drawn. */
data class RecapPageUi(
    val summary: String? = null,
    val decisions: List<String> = emptyList(),
    val actions: List<RecapActionUi> = emptyList(),
    val followUps: List<String> = emptyList(),
    val questions: List<String> = emptyList()
)

@Composable
private fun Frame(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .padding(EInkTheme.ModernDialog.padding),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
    ) { content() }
}

@Composable
private fun Title(text: String, line: String?) {
    Text(text = text, fontSize = EInkTheme.Typography.titleLarge, fontWeight = FontWeight.Bold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    line?.let { Text(text = it, fontSize = EInkTheme.Typography.bodyMedium, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun Heading(text: String, button: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text = text, fontSize = EInkTheme.Typography.bodyLarge, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
        button?.invoke()
    }
}

@Composable
private fun Bullet(text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = "•", fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
        Text(text = text, fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
    }
}

@Composable
private fun Tick(text: String, note: String?, ticked: Boolean) {
    Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(24.dp).border(1.dp, Ink), contentAlignment = Alignment.Center) {
            if (ticked) Icon(Icons.Default.Check, contentDescription = uiText(R.string.label_ticked), tint = Ink, modifier = Modifier.size(22.dp))
        }
        Text(text = text, fontSize = EInkTheme.Typography.bodyLarge, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        note?.let { Text(text = it, fontSize = EInkTheme.Typography.bodyMedium, color = Ink, maxLines = 1) }
    }
}

@Composable
private fun Pager(page: Int, pages: Int, onPage: (Int) -> Unit = {}) {
    if (pages <= 1) return
    Row(Modifier.fillMaxWidth().height(44.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).noRippleClickable { onPage(page - 1) }, contentAlignment = Alignment.Center) { Icon(Icons.Default.ChevronLeft, contentDescription = uiText(R.string.label_previous_page), tint = Ink) }
        Text(text = uiText(R.string.label_of, page, pages), fontSize = EInkTheme.Typography.bodyMedium, color = Ink)
        Box(Modifier.size(44.dp).noRippleClickable { onPage(page + 1) }, contentAlignment = Alignment.Center) { Icon(Icons.Default.ChevronRight, contentDescription = uiText(R.string.label_next_page), tint = Ink) }
    }
}

@Composable
private fun Buttons(
    left: String,
    middle: String?,
    right: String?,
    middleWidth: Int = 120,
    rightWidth: Int? = null,
    onLeft: () -> Unit = {},
    onMiddle: () -> Unit = {},
    onRight: () -> Unit = {}
) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing), verticalAlignment = Alignment.CenterVertically) {
        EinkSecondaryButton(text = left, onClick = onLeft)
        Spacer(Modifier.weight(1f))
        middle?.let { EinkSecondaryButton(text = it, onClick = onMiddle, width = middleWidth.dp) }
        right?.let { ActionButton(text = it, modifier = rightWidth?.let { w -> Modifier.width(w.dp) } ?: Modifier, onClick = onRight) }
    }
}

/** The recap: what the notes say, to check, keep or send. */
@Composable
fun MeetingRecapCard(
    title: String,
    line: String,
    content: RecapPageUi,
    page: Int,
    pages: Int,
    modifier: Modifier = Modifier,
    changedNotes: Boolean = false,
    saved: Boolean = false,
    onClose: () -> Unit = {},
    onPage: (Int) -> Unit = {},
    onUpdate: () -> Unit = {},
    onAddTasks: () -> Unit = {},
    onShare: () -> Unit = {},
    onSave: () -> Unit = {}
) {
    Frame(modifier) {
        Title(uiText(R.string.label_recap_2, title), line)
        if (changedNotes) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(text = uiText(R.string.writing_your_notes_changed_since_this_recap), fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
                EinkSecondaryButton(text = uiText(R.string.label_update_recap_2), onClick = onUpdate, width = 140.dp)
            }
        }
        content.summary?.let {
            Heading(uiText(R.string.label_summary))
            Text(text = it, fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
        }
        if (content.decisions.isNotEmpty()) {
            Heading(uiText(R.string.label_decisions_2))
            content.decisions.forEach { Bullet(it) }
        }
        if (content.actions.isNotEmpty()) {
            val count = content.actions.count { it.ticked }
            Heading(uiText(R.string.label_action_items)) { EinkSecondaryButton(text = uiText(R.string.label_add, count, if (count == 1) uiText(R.string.label_task_3) else uiText(R.string.label_tasks_2)), onClick = onAddTasks, width = 130.dp) }
            content.actions.forEach { Tick(it.text, it.due, it.ticked) }
        }
        if (content.followUps.isNotEmpty()) {
            Heading(uiText(R.string.label_follow_ups_2))
            content.followUps.forEach { Bullet(it) }
        }
        if (content.questions.isNotEmpty()) {
            Heading(uiText(R.string.label_open_questions))
            content.questions.forEach { Bullet(it) }
        }
        Pager(page, pages, onPage)
        Buttons(uiText(R.string.label_close), uiText(R.string.label_share_pdf), if (saved) null else uiText(R.string.writing_save_to_notes), rightWidth = 140, onLeft = onClose, onMiddle = onShare, onRight = onSave)
    }
}

/** Recap can't run: the notes are never stuck. */
@Composable
fun MeetingRecapBlockedCard(title: String, message: String, modifier: Modifier = Modifier, onClose: () -> Unit = {}, onExport: () -> Unit = {}, onActionItems: () -> Unit = {}) {
    Frame(modifier) {
        Title(uiText(R.string.label_recap_2, title), null)
        Text(text = message, fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
        Buttons(uiText(R.string.label_close), uiText(R.string.label_export), uiText(R.string.label_action_items_2), rightWidth = 130, onLeft = onClose, onMiddle = onExport, onRight = onActionItems)
    }
}

/** Asks before something that replaces the user's work. */
@Composable
fun MeetingAskCard(title: String, message: String, modifier: Modifier = Modifier, onCancel: () -> Unit = {}, onUpdate: () -> Unit = {}) {
    Frame(modifier) {
        Title(title, null)
        Text(text = message, fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
        Buttons(uiText(R.string.label_cancel), null, uiText(R.string.label_update_recap_2), rightWidth = 150, onLeft = onCancel, onRight = onUpdate)
    }
}

@Composable
fun MeetingReadingCard(title: String, message: String, modifier: Modifier = Modifier, onCancel: () -> Unit = {}) {
    Frame(modifier) {
        Title(title, null)
        Text(text = message, fontSize = EInkTheme.Typography.bodyLarge, color = Ink)
        Buttons(uiText(R.string.label_cancel), null, null, onLeft = onCancel)
    }
}

data class PrepUi(
    val title: String,
    val line: String,
    val people: String? = null,
    val lastTime: String? = null,
    val lastPoints: List<String> = emptyList(),
    val lastPicture: ImageBitmap? = null,
    val tasks: List<String> = emptyList(),
    val tasksHeading: String = uiText(R.string.writing_may_be_related),
    val notes: List<String> = emptyList(),
    val brief: List<String> = emptyList(),
    val worthAsking: List<String> = emptyList(),
    /** "Getting your brief ready…" while Brief Me works, or why it couldn't; null: the usual note */
    val briefStatus: String? = null,
    val briefing: Boolean = false
)

/** Everything here but Brief Me is read on the tablet, with no AI. */
@Composable
fun MeetingPrepCard(
    data: PrepUi,
    page: Int,
    pages: Int,
    modifier: Modifier = Modifier,
    onClose: () -> Unit = {},
    onOpenLast: () -> Unit = {},
    onOpenNote: (Int) -> Unit = {},
    onPage: (Int) -> Unit = {},
    onBrief: () -> Unit = {},
    onTakeNotes: () -> Unit = {}
) {
    Frame(modifier) {
        Title(uiText(R.string.label_prepare_2, data.title), data.line)
        data.people?.let { Text(text = it, fontSize = EInkTheme.Typography.bodyMedium, color = Ink) }
        if (data.brief.isNotEmpty()) {
            Heading(uiText(R.string.label_brief))
            data.brief.forEach { Bullet(it) }
            if (data.worthAsking.isNotEmpty()) {
                Heading(uiText(R.string.label_worth_asking))
                data.worthAsking.forEach { Bullet(it) }
            }
        } else {
            data.lastTime?.let {
                Heading(uiText(R.string.label_last_time, it)) { EinkSecondaryButton(text = uiText(R.string.label_open), onClick = onOpenLast, width = 80.dp) }
                data.lastPoints.forEach { point -> Bullet(point) }
                data.lastPicture?.let { picture ->
                    Image(bitmap = picture, contentDescription = uiText(R.string.writing_top_of_the_last_notes), modifier = Modifier.fillMaxWidth().border(1.dp, Ink))
                }
            }
            if (data.lastTime == null && data.tasks.isEmpty() && data.notes.isEmpty() && pages == 1) {
                Text(text = uiText(R.string.writing_no_earlier_notes_for_this_meeting), fontSize = EInkTheme.Typography.bodyLarge, color = Ink, modifier = Modifier.padding(vertical = 8.dp))
            }
            if (data.tasks.isNotEmpty()) {
                Heading(data.tasksHeading)
                data.tasks.forEach { Tick(it, null, false) }
            }
            if (data.notes.isNotEmpty()) {
                Heading(uiText(R.string.label_related_notes))
                data.notes.forEachIndexed { index, note ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(text = note, fontSize = EInkTheme.Typography.bodyLarge, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        EinkSecondaryButton(text = uiText(R.string.label_open), onClick = { onOpenNote(index) }, width = 80.dp)
                    }
                }
            }
        }
        Pager(page, pages, onPage)
        if (data.brief.isEmpty()) {
            Text(
                text = data.briefStatus ?: uiText(R.string.writing_brief_me_uses_your_ai),
                fontSize = if (data.briefStatus != null) EInkTheme.Typography.bodyMedium else EInkTheme.Typography.bodySmall,
                color = Ink,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
        // No Brief Me while it works (a second tap would start it again)
        val middle = if (data.brief.isEmpty() && !data.briefing) uiText(R.string.label_brief_me) else null
        Buttons(uiText(R.string.label_close), middle, uiText(R.string.label_take_notes), rightWidth = 130, onLeft = onClose, onMiddle = onBrief, onRight = onTakeNotes)
    }
}

/** What arrived from another app. AI only runs on the user's tap, and the line says so. */
@Composable
fun ShareCard(
    preview: String,
    modifier: Modifier = Modifier,
    picture: (@Composable () -> Unit)? = null,
    findLabel: String = uiText(R.string.writing_find_events_and_tasks),
    onCancel: () -> Unit = {},
    onSave: () -> Unit = {},
    onFind: () -> Unit = {}
) {
    Frame(modifier) {
        Title(uiText(R.string.writing_add_to_booxday), null)
        Box(Modifier.fillMaxWidth().border(1.dp, Ink, RoundedCornerShape(4.dp)).padding(12.dp)) {
            if (picture != null) picture() else Text(text = preview, fontSize = EInkTheme.Typography.bodyLarge, color = Ink, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
        Text(text = uiText(R.string.writing_uses_your_ai, findLabel), fontSize = EInkTheme.Typography.bodyMedium, color = Ink, modifier = Modifier.padding(top = 4.dp))
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing), verticalAlignment = Alignment.CenterVertically) {
            EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onCancel, width = 90.dp)
            Spacer(Modifier.weight(1f))
            EinkSecondaryButton(text = uiText(R.string.writing_save_as_note), onClick = onSave, width = 130.dp)
            ActionButton(text = findLabel, modifier = Modifier.width(if (findLabel.length > 12) 210.dp else 130.dp), onClick = onFind)
        }
    }
}
