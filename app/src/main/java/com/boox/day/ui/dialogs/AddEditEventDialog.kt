package com.boox.day.ui.dialogs

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.ui.res.painterResource
import com.boox.day.i18n.DisplayDates
import com.boox.day.i18n.uiText
import com.boox.day.R
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.editor.ui.leadingDays
import com.boox.day.editor.ui.weekdayInitials
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.LocalCalendar
import com.boox.day.data.model.ProviderId
import com.boox.day.data.model.WritableCalendar
import com.boox.day.data.model.AccountServiceNames
import com.boox.day.data.model.accountDetail
import com.boox.day.data.model.serviceName
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.LocalCalendarDropdown
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.components.DisabledReason
import com.boox.day.ui.components.EinkDropdownMenu
import com.boox.day.ui.theme.EInkTheme
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Calendar
import java.util.Locale

/**
 * Dialog for creating or editing calendar events.
 * Supports local-only events and cloud sync to Google/Outlook.
 * Optimized for e-ink display.
 *
 * Now includes voice input option - tap the mic icon to speak your event.
 *
 * ## Sync Behavior
 * - **Sync OFF**: Event saved to local calendar (from localCalendars list)
 * - **Sync ON**: Event synced to selected cloud provider's calendar
 * - **Edit synced event**: Provider shown read-only, cannot change provider
 */
/**
 * Saveable draft state for [AddEditEventDialog] so unsaved user edits survive Activity recreation (H10).
 */
internal class EventDraftFormState(
    val selectedCalendarIdState: MutableState<String>,
    val titleState: MutableState<String>,
    val dateState: MutableState<String>,
    val isAllDayState: MutableState<Boolean>,
    val startHourState: MutableState<Int>,
    val startMinuteState: MutableState<Int>,
    val endHourState: MutableState<Int>,
    val endMinuteState: MutableState<Int>,
    val durationMinutesState: MutableState<Int>,
    val locationState: MutableState<String>,
    val descriptionState: MutableState<String>,
    val attendeesState: MutableState<String>,
    val syncEnabledState: MutableState<Boolean>,
    val selectedTargetKeyState: MutableState<String?>,
    val selectedLocalCalendarIdState: MutableState<String?>
)

@Composable
internal fun rememberEventDraftFormState(
    initialDate: String,
    existingEvent: CalendarEvent? = null,
    prefillTitle: String? = null,
    prefillDate: String? = null,
    prefillStartHour: Int? = null,
    prefillStartMinute: Int? = null,
    prefillEndHour: Int? = null,
    prefillEndMinute: Int? = null,
    prefillIsAllDay: Boolean? = null,
    prefillLocation: String? = null,
    prefillDescription: String? = null,
    prefillAttendees: List<String>? = null,
    initialSyncEnabled: Boolean = false,
    initialTargetKey: String? = null,
    initialLocalCalendarId: String? = null
): EventDraftFormState {
    val defaultTime = remember {
        LocalTime.now().let { LocalTime.of((it.hour + 1) % 24, 0) }
    }
    val initialStartHour = prefillStartHour ?: if (existingEvent != null && !existingEvent.isAllDay) {
        java.time.Instant.ofEpochMilli(existingEvent.startTime)
            .atZone(ZoneId.systemDefault())
            .toLocalTime().hour
    } else {
        defaultTime.hour
    }
    val initialStartMinute = prefillStartMinute ?: if (existingEvent != null && !existingEvent.isAllDay) {
        java.time.Instant.ofEpochMilli(existingEvent.startTime)
            .atZone(ZoneId.systemDefault())
            .toLocalTime().minute
    } else {
        0
    }
    val initialEndHour = prefillEndHour ?: if (existingEvent != null && existingEvent.endTime != null && !existingEvent.isAllDay) {
        java.time.Instant.ofEpochMilli(existingEvent.endTime)
            .atZone(ZoneId.systemDefault())
            .toLocalTime().hour
    } else {
        (initialStartHour + 1) % 24
    }
    val initialEndMinute = prefillEndMinute ?: if (existingEvent != null && existingEvent.endTime != null && !existingEvent.isAllDay) {
        java.time.Instant.ofEpochMilli(existingEvent.endTime)
            .atZone(ZoneId.systemDefault())
            .toLocalTime().minute
    } else {
        0
    }
    val initialDuration = ((initialEndHour * 60 + initialEndMinute) - (initialStartHour * 60 + initialStartMinute)).let {
        if (it <= 0) it + 24 * 60 else it
    }

    val selectedCalendarIdState = rememberSaveable { mutableStateOf(existingEvent?.calendarId ?: "") }
    val titleState = rememberSaveable { mutableStateOf(prefillTitle ?: existingEvent?.title ?: "") }
    val dateState = rememberSaveable { mutableStateOf(prefillDate ?: existingEvent?.dayId ?: initialDate) }
    val isAllDayState = rememberSaveable { mutableStateOf(prefillIsAllDay ?: existingEvent?.isAllDay ?: false) }
    val startHourState = rememberSaveable { mutableStateOf(initialStartHour) }
    val startMinuteState = rememberSaveable { mutableStateOf(initialStartMinute) }
    val endHourState = rememberSaveable { mutableStateOf(initialEndHour) }
    val endMinuteState = rememberSaveable { mutableStateOf(initialEndMinute) }
    val durationMinutesState = rememberSaveable { mutableStateOf(initialDuration) }
    val locationState = rememberSaveable { mutableStateOf(prefillLocation ?: existingEvent?.location ?: "") }
    val descriptionState = rememberSaveable { mutableStateOf(prefillDescription ?: existingEvent?.description ?: "") }
    val attendeesState = rememberSaveable {
        mutableStateOf(prefillAttendees?.joinToString(", ") ?: existingEvent?.attendees ?: "")
    }
    val syncEnabledState = rememberSaveable { mutableStateOf(initialSyncEnabled) }
    val selectedTargetKeyState = rememberSaveable { mutableStateOf(initialTargetKey) }
    val selectedLocalCalendarIdState = rememberSaveable { mutableStateOf(initialLocalCalendarId) }

    return remember {
        EventDraftFormState(
            selectedCalendarIdState = selectedCalendarIdState,
            titleState = titleState,
            dateState = dateState,
            isAllDayState = isAllDayState,
            startHourState = startHourState,
            startMinuteState = startMinuteState,
            endHourState = endHourState,
            endMinuteState = endMinuteState,
            durationMinutesState = durationMinutesState,
            locationState = locationState,
            descriptionState = descriptionState,
            attendeesState = attendeesState,
            syncEnabledState = syncEnabledState,
            selectedTargetKeyState = selectedTargetKeyState,
            selectedLocalCalendarIdState = selectedLocalCalendarIdState
        )
    }
}

@Composable
fun AddEditEventDialog(
    onDismiss: () -> Unit,
    onSave: (
        calendarId: String,       // Cloud Calendar ID (empty if local-only)
        title: String,
        date: String,
        startHour: Int,
        startMinute: Int,
        endHour: Int?,
        endMinute: Int?,
        isAllDay: Boolean,
        location: String?,
        description: String?,
        attendees: String?,       // Comma-separated emails (for cloud sync)
        syncEnabled: Boolean,     // Whether to sync to cloud
        localCalendarId: String?, // Local calendar ID (when sync OFF)
        syncProviderId: ProviderId?, // Which cloud provider to sync to (when sync ON)
        syncAccountId: String?    // Which account, when the choice was one account (CalDAV); null = the service's
    ) -> Unit,
    onDelete: (() -> Unit)? = null,  // Only for edit mode
    onMoveToLocal: ((CalendarEvent) -> Unit)? = null,
    onVoiceInput: (() -> Unit)? = null,  // Voice input callback
    writableCalendars: List<WritableCalendar>,
    initialDate: String,  // "yyyy-MM-dd"
    existingEvent: CalendarEvent? = null,  // Null for create mode
    isLoading: Boolean = false,
    // Pre-fill data from voice input
    prefillTitle: String? = null,
    prefillDate: String? = null,
    prefillStartHour: Int? = null,
    prefillStartMinute: Int? = null,
    prefillEndHour: Int? = null,
    prefillEndMinute: Int? = null,
    prefillIsAllDay: Boolean? = null,
    prefillLocation: String? = null,
    prefillDescription: String? = null,
    prefillAttendees: List<String>? = null,  // Attendee names from voice input
    prefillConfidenceLow: Boolean = false,  // Show warning if AI confidence was low
    prefillFromHandwriting: Boolean = false,  // Write It, Schedule It: the same warning, in its own words
    // Sync mode settings (Standalone/Hybrid)
    syncMode: AppSettings.SyncMode = AppSettings.SyncMode.STANDALONE,  // Current sync mode
    isSignedIn: Boolean = false,                // Is user signed into any cloud account
    defaultSyncEnabled: Boolean = false,        // Default sync toggle value for new events
    existingSyncEnabled: Boolean? = null,       // Current sync state for existing event (null = use default)
    // Local calendars (for local-only events)
    localCalendars: List<LocalCalendar> = emptyList(),
    existingLocalCalendarId: String? = null,    // Local calendar ID for existing event
    // Connected cloud accounts
    hasGoogleAccount: Boolean = false,          // Is there a connected Google account?
    hasOutlookAccount: Boolean = false,         // Is there a connected Outlook account?
    hasCalDavAccount: Boolean = false,          // Is there a connected iCloud or other CalDAV account?
    existingProviderId: ProviderId? = null      // Provider of existing synced event (read-only in edit mode)
) {
    val isEditMode = existingEvent != null
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current

    // Determine which mode we're in
    val isStandaloneMode = syncMode == AppSettings.SyncMode.STANDALONE
    val isHybridMode = syncMode == AppSettings.SyncMode.HYBRID

    // Check if editing an existing synced event (provider cannot be changed)
    val isEditingSyncedEvent = isEditMode && existingProviderId != null

    // Where a synced event can go: Google and Outlook by service, each CalDAV account on its own line
    val saveTargets = remember(writableCalendars, hasGoogleAccount, hasOutlookAccount) {
        eventSaveTargets(writableCalendars, hasGoogleAccount, hasOutlookAccount)
    }
    val hasMultipleProviders = saveTargets.size >= 2
    val hasAnyCloudAccount = hasGoogleAccount || hasOutlookAccount || hasCalDavAccount

    // Whether sync toggle will be shown (affects dialog height)
    // Don't show for editing synced events - they stay synced to their provider
    val showSyncToggle = isHybridMode && hasAnyCloudAccount && !isEditingSyncedEvent

    val draft = rememberEventDraftFormState(
        initialDate = initialDate,
        existingEvent = existingEvent,
        prefillTitle = prefillTitle,
        prefillDate = prefillDate,
        prefillStartHour = prefillStartHour,
        prefillStartMinute = prefillStartMinute,
        prefillEndHour = prefillEndHour,
        prefillEndMinute = prefillEndMinute,
        prefillIsAllDay = prefillIsAllDay,
        prefillLocation = prefillLocation,
        prefillDescription = prefillDescription,
        prefillAttendees = prefillAttendees,
        initialSyncEnabled = when {
            isEditingSyncedEvent -> true
            existingSyncEnabled != null -> existingSyncEnabled
            isHybridMode && hasAnyCloudAccount -> true
            else -> false
        },
        initialTargetKey = existingProviderId?.let { eventSaveTargetKey(it, existingEvent?.accountId) }
            ?: saveTargets.firstOrNull()?.key,
        initialLocalCalendarId = existingLocalCalendarId
            ?: com.boox.day.events.DefaultEventTarget.localCalendar(localCalendars)
    )

    var selectedCalendarId by draft.selectedCalendarIdState
    var title by draft.titleState
    var date by draft.dateState
    var isAllDay by draft.isAllDayState
    var startHour by draft.startHourState
    var startMinute by draft.startMinuteState
    var endHour by draft.endHourState
    var endMinute by draft.endMinuteState
    var durationMinutes by draft.durationMinutesState
    var location by draft.locationState
    var description by draft.descriptionState
    var attendees by draft.attendeesState
    var syncEnabled by draft.syncEnabledState
    var selectedTargetKey by draft.selectedTargetKeyState
    var selectedLocalCalendarId by draft.selectedLocalCalendarIdState

    // CalDAV accounts appear once their calendars have loaded; never wipe a saved selection while empty
    LaunchedEffect(saveTargets) {
        if (!isEditingSyncedEvent && saveTargets.isNotEmpty() && saveTargets.none { it.key == selectedTargetKey }) {
            selectedTargetKey = saveTargets.firstOrNull()?.key
        }
    }
    val selectedTarget = saveTargets.firstOrNull { it.key == selectedTargetKey }
    val selectedProviderId = selectedTarget?.providerId ?: existingProviderId
    val selectedAccountId = selectedTarget?.accountId ?: existingEvent?.accountId?.takeIf { existingProviderId == ProviderId.CALDAV }

    val calendarsForSelectedProvider = remember(writableCalendars, selectedProviderId, selectedAccountId) {
        selectedProviderId?.let { provider ->
            writableCalendars.filter { it.providerId == provider && (selectedAccountId == null || it.accountId == selectedAccountId) }
        } ?: emptyList()
    }

    LaunchedEffect(selectedProviderId, selectedAccountId, writableCalendars, isEditingSyncedEvent) {
        if (isEditingSyncedEvent) return@LaunchedEffect
        if (selectedProviderId == null) {
            if (writableCalendars.isNotEmpty()) selectedCalendarId = ""
            return@LaunchedEffect
        }
        val currentProviderCalendars = calendarsForSelectedProvider
        if (currentProviderCalendars.isEmpty()) return@LaunchedEffect
        if (currentProviderCalendars.none { it.id == selectedCalendarId }) {
            selectedCalendarId = calendarForNewEvent(currentProviderCalendars)?.id ?: ""
        }
    }

    // Time validation - check if end time is before start time (same day)
    val endBeforeStart = !isAllDay && run {
        val startMinutes = startHour * 60 + startMinute
        val endMinutes = endHour * 60 + endMinute
        endMinutes <= startMinutes
    }

    // Validation
    // Need local calendar when sync is OFF, or cloud calendar that belongs to selected provider when sync is ON
    // The calendar validation prevents race condition: when switching providers, selectedCalendarId
    // may still have the old provider's calendar ID until LaunchedEffect updates it
    val isValid = title.isNotBlank() && !endBeforeStart && when {
        syncEnabled -> selectedProviderId != null &&
            calendarsForSelectedProvider.any { it.id == selectedCalendarId }
        else -> selectedLocalCalendarId != null || localCalendars.isEmpty()  // Need local calendar (or allow empty if no calendars)
    }

    // Dropdown and picker states
    var showCalendarDropdown by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showMoveToLocalConfirm by remember { mutableStateOf(false) }

    // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        // While the on-screen keyboard is open (Oct 2026, plan 3.1), the dialog fits in the space
        // above it, so Cancel and Save stay visible; the form scrolls inside
        val keyboard = com.boox.day.ui.components.keyboardHeight()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = keyboard),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                    // Extra height when sync section visible; narrow screens (Go 6, Oct 2026) use the panel
                    // height so the form needs less scrolling
                    .fillMaxHeight(
                        if (keyboard > 0.dp) 0.96f
                        else if (com.boox.day.ui.theme.LayoutProfiles.isNarrowScreen) EInkTheme.PanelDialog.heightFraction
                        else if (showSyncToggle || isEditingSyncedEvent) 0.81f else 0.78f
                    )
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = EInkTheme.ModernDialog.padding, vertical = EInkTheme.Global.spacing)
                ) {
                    // Header (compact)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isEditMode) uiText(R.string.label_edit_event) else uiText(R.string.label_new_event),
                            fontSize = EInkTheme.Typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.ModernDialog.titleColor
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Voice input button (only for new events) - respects AI enabled setting
                            // Uses same icon as CalendarView toolbar for consistency
                            if (!isEditMode && onVoiceInput != null) {
                                val aiEnabled = GlobalAppSettings.current.aiEnabled
                                IconButton(
                                    onClick = {
                                        if (aiEnabled) onVoiceInput()
                                        else com.boox.day.ui.AiKeyGate.requireKey()
                                    },
                                    modifier = Modifier.size(EInkTheme.Global.touchTarget)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_voice_input),
                                        contentDescription = if (aiEnabled) uiText(R.string.label_voice_input) else uiText(R.string.planner_voice_input_ai_is_off),
                                        tint = if (aiEnabled) EInkTheme.Colors.primary else EInkTheme.Disabled.foreground,
                                        modifier = Modifier.size(EInkTheme.CalendarToolbar.iconSizeStandard)
                                    )
                                }
                            }
                        }
                    }

                    // Low confidence warning from voice input
                    if (prefillConfidenceLow && prefillTitle != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Card(
                            backgroundColor = EInkTheme.Warning.background,
                            elevation = 0.dp,
                            border = BorderStroke(EInkTheme.Warning.borderWidth, EInkTheme.Warning.borderColor)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.info_40px),
                                    contentDescription = uiText(R.string.label_info_2),
                                    tint = EInkTheme.Warning.iconColor,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (prefillFromHandwriting) uiText(R.string.dialog_read_from_your_handwriting_check_the_details)
                                        else uiText(R.string.dialog_please_verify_the_details_some_were_inferred_from),
                                    fontSize = 12.sp,
                                    color = EInkTheme.Warning.textColor
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Scrollable content with tighter spacing
                    val scrollState = rememberScrollState()
                    val showScrollHint = scrollState.value == 0 && scrollState.maxValue > 0

                    Box(modifier = Modifier.weight(1f)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                        // Calendar + Date row - combined for space efficiency
                        // Shows local calendar dropdown when sync is OFF
                        // When sync is ON, cloud provider's primary calendar is used (no dropdown needed)
                        val showLocalCalendarSelector = !syncEnabled && localCalendars.isNotEmpty()

                        if (showLocalCalendarSelector) {
                            // Combined row: Local Calendar (left) + Date (right)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                // Local calendar selector column (60% width)
                                Column(modifier = Modifier.weight(0.6f)) {
                                    Text(
                                        text = uiText(R.string.label_calendar),
                                        fontSize = EInkTheme.TextField.labelFontSize,
                                        fontWeight = FontWeight.Medium,
                                        color = EInkTheme.TextField.labelColor
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    LocalCalendarDropdown(
                                        calendars = localCalendars,
                                        selectedCalendarId = selectedLocalCalendarId,
                                        onCalendarSelected = { selectedLocalCalendarId = it },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                // Date selector column (40% width)
                                Column(modifier = Modifier.weight(0.4f)) {
                                    Text(
                                        text = uiText(R.string.label_date),
                                        fontSize = EInkTheme.TextField.labelFontSize,
                                        fontWeight = FontWeight.Medium,
                                        color = EInkTheme.TextField.labelColor
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Card(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .noRippleClickable { showDatePicker = true },
                                        backgroundColor = EInkTheme.Colors.background,
                                        elevation = 0.dp,
                                        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.TextField.borderColor)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.calendar_today_40px),
                                                contentDescription = uiText(R.string.label_date),
                                                modifier = Modifier.size(18.dp),
                                                tint = EInkTheme.Colors.secondary
                                            )
                                            Text(
                                                text = formatDateCompact(date),
                                                fontSize = 14.sp,
                                                color = EInkTheme.Colors.primary
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            // No local calendar selector needed - either:
                            // - syncEnabled = true (cloud provider selection is in sync section below)
                            // - or no local calendars exist
                            // Just show date selector (full width)
                            Text(
                                text = uiText(R.string.label_date),
                                fontSize = EInkTheme.TextField.labelFontSize,
                                fontWeight = FontWeight.Medium,
                                color = EInkTheme.TextField.labelColor
                            )
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .noRippleClickable { showDatePicker = true },
                                backgroundColor = EInkTheme.Colors.background,
                                elevation = 0.dp,
                                border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.TextField.borderColor)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.calendar_today_40px),
                                            contentDescription = uiText(R.string.label_date),
                                            modifier = Modifier.size(20.dp),
                                            tint = EInkTheme.Colors.secondary
                                        )
                                        Text(
                                            text = formatDateDisplay(date),
                                            fontSize = EInkTheme.Typography.bodyMedium,
                                            color = EInkTheme.Colors.primary
                                        )
                                    }
                                    Icon(
                                        painter = painterResource(R.drawable.edit_square_40px),
                                        contentDescription = uiText(R.string.label_change_date),
                                        tint = EInkTheme.Colors.disabled,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        // Title input
                        Text(
                            text = uiText(R.string.label_title),
                            fontSize = EInkTheme.TextField.labelFontSize,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.TextField.labelColor
                        )
                        OutlinedTextField(
                            value = title,
                            onValueChange = { title = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text(uiText(R.string.label_event_title), color = EInkTheme.TextField.hintColor) },
                            singleLine = true,
                            colors = TextFieldDefaults.outlinedTextFieldColors(
                                textColor = EInkTheme.TextField.textColor,
                                cursorColor = EInkTheme.Colors.primary,
                                focusedBorderColor = EInkTheme.TextField.focusedBorderColor,
                                unfocusedBorderColor = EInkTheme.TextField.borderColor
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                        )

                        // All-day toggle
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = uiText(R.string.dialog_all_day_event),
                                fontSize = EInkTheme.Typography.bodyLarge,
                                color = EInkTheme.Colors.primary
                            )
                            EInkToggle(
                                checked = isAllDay,
                                onCheckedChange = { isAllDay = it }
                            )
                        }

                        // Time selectors (only if not all-day) - compact single row
                        if (!isAllDay) {
                            // Duration dropdown state
                            var showDurationDropdown by remember { mutableStateOf(false) }
                            val durationOptions = listOf(
                                15 to uiText(R.string.label_15m_2),
                                30 to uiText(R.string.label_30m_2),
                                45 to uiText(R.string.label_45m),
                                60 to uiText(R.string.label_1h_2),
                                90 to uiText(R.string.label_1_5h),
                                120 to uiText(R.string.label_2h),
                                180 to uiText(R.string.label_3h),
                                240 to uiText(R.string.label_4h_2)
                            )
                            val selectedDurationLabel = durationOptions.find { it.first == durationMinutes }?.second
                                ?: uiText(R.string.label_m, durationMinutes)

                            // Start, End and Duration on one line need about 520 dp with the 12-hour clock (three
                            // buttons of at least 64 dp per time). Narrower, the AM/PM button was pushed out and not
                            // drawn at all (Palma 3 audit, 8 Dec 2026: "2 : 00 - 3 : 00", no way to tell 2 AM from
                            // 2 PM). Then Start goes on one line, End and Duration on the next.
                            val startTime: @Composable (Modifier) -> Unit = {
                                    // Start time - compact
                                    Column(modifier = it) {
                                        Text(
                                            text = uiText(R.string.label_start),
                                            fontSize = EInkTheme.Typography.labelSmall,
                                            color = EInkTheme.TextField.labelColor
                                        )
                                        TimeSelector(
                                            hour = startHour,
                                            minute = startMinute,
                                            onHourChange = { newStartHour ->
                                                val newStartMinutes = newStartHour * 60 + startMinute
                                                startHour = newStartHour
                                                // Smart end time: maintain duration
                                                val newEndMinutes = newStartMinutes + durationMinutes
                                                endHour = (newEndMinutes / 60) % 24
                                                endMinute = newEndMinutes % 60
                                            },
                                            onMinuteChange = { newStartMinute ->
                                                val newStartMinutes = startHour * 60 + newStartMinute
                                                startMinute = newStartMinute
                                                // Smart end time: maintain duration
                                                val newEndMinutes = newStartMinutes + durationMinutes
                                                endHour = (newEndMinutes / 60) % 24
                                                endMinute = newEndMinutes % 60
                                            },
                                            compact = true
                                        )
                                    }
                            }
                            val endTime: @Composable (Modifier) -> Unit = {
                                    // End time - compact
                                    Column(modifier = it) {
                                        Text(
                                            text = uiText(R.string.label_end),
                                            fontSize = EInkTheme.Typography.labelSmall,
                                            color = EInkTheme.TextField.labelColor
                                        )
                                        TimeSelector(
                                            hour = endHour,
                                            minute = endMinute,
                                            onHourChange = { newEndHour ->
                                                endHour = newEndHour
                                                // Update tracked duration
                                                val startMinutes = startHour * 60 + startMinute
                                                val endMinutes = newEndHour * 60 + endMinute
                                                durationMinutes = if (endMinutes > startMinutes) {
                                                    endMinutes - startMinutes
                                                } else {
                                                    (endMinutes + 24 * 60) - startMinutes
                                                }
                                            },
                                            onMinuteChange = { newEndMinute ->
                                                endMinute = newEndMinute
                                                // Update tracked duration
                                                val startMinutes = startHour * 60 + startMinute
                                                val endMinutes = endHour * 60 + newEndMinute
                                                durationMinutes = if (endMinutes > startMinutes) {
                                                    endMinutes - startMinutes
                                                } else {
                                                    (endMinutes + 24 * 60) - startMinutes
                                                }
                                            },
                                            compact = true
                                        )
                                    }
                            }
                            val durationPicker: @Composable () -> Unit = {
                                    // Duration dropdown - compact
                                    Box {
                                        Column {
                                            Text(
                                                text = uiText(R.string.label_duration),
                                                fontSize = EInkTheme.Typography.labelSmall,
                                                color = EInkTheme.TextField.labelColor
                                            )
                                            OutlinedButton(
                                                onClick = { showDurationDropdown = true },
                                                modifier = Modifier.height(42.dp),
                                                colors = ButtonDefaults.outlinedButtonColors(
                                                    contentColor = EInkTheme.Colors.primary
                                                ),
                                                border = BorderStroke(1.dp, EInkTheme.TextField.borderColor),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                            ) {
                                                Text(
                                                    text = selectedDurationLabel,
                                                    fontSize = EInkTheme.Typography.bodyMedium
                                                )
                                                Icon(
                                                    painter = painterResource(R.drawable.expand_circle_down_40px),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }

                                        // Duration dropdown menu (no shadow on e-ink, 8 Dec 2026)
                                        EinkDropdownMenu(
                                            expanded = showDurationDropdown,
                                            onDismissRequest = { showDurationDropdown = false }
                                        ) {
                                            durationOptions.forEach { (mins, label) ->
                                                DropdownMenuItem(
                                                    onClick = {
                                                        durationMinutes = mins
                                                        val startMinutes = startHour * 60 + startMinute
                                                        val newEndMinutes = startMinutes + mins
                                                        endHour = (newEndMinutes / 60) % 24
                                                        endMinute = newEndMinutes % 60
                                                        showDurationDropdown = false
                                                    }
                                                ) {
                                                    Text(
                                                        text = label,
                                                        fontWeight = if (mins == durationMinutes) FontWeight.Bold else FontWeight.Normal
                                                    )
                                                }
                                            }
                                        }
                                    }
                            }
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val oneLineWidth = if (com.boox.day.utils.DateTimeFormatUtils.is24HourFormat()) 380.dp else 520.dp
                                if (maxWidth < oneLineWidth) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        startTime(Modifier.fillMaxWidth())
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.Bottom
                                        ) {
                                            endTime(Modifier.weight(1f))
                                            durationPicker()
                                        }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        startTime(Modifier.weight(1f))
                                        endTime(Modifier.weight(1f))
                                        durationPicker()
                                    }
                                }
                            }

                            // Time validation warning
                            if (endBeforeStart) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.warning_40px),
                                        contentDescription = uiText(R.string.label_warning),
                                        tint = EInkTheme.Error.iconColor,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = uiText(R.string.dialog_end_time_must_be_after_start_time),
                                        fontSize = 12.sp,
                                        color = EInkTheme.Error.textColor
                                    )
                                }
                            }
                        }

                        // Attendees input (only visible when syncing to Google Calendar)
                        // Google Calendar requires email addresses for attendees
                        // Placed above Location for logical grouping (who, where, what)
                        if (showSyncToggle && syncEnabled) {
                            Text(
                                text = uiText(R.string.label_attendees),
                                fontSize = EInkTheme.TextField.labelFontSize,
                                fontWeight = FontWeight.Medium,
                                color = EInkTheme.TextField.labelColor
                            )
                            OutlinedTextField(
                                value = attendees,
                                onValueChange = { attendees = it },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = {
                                    Text(
                                        uiText(R.string.dialog_names_or_emails_comma_separated),
                                        color = EInkTheme.TextField.hintColor,
                                        fontSize = 14.sp
                                    )
                                },
                                singleLine = true,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.person_40px),
                                        contentDescription = uiText(R.string.label_attendees),
                                        tint = EInkTheme.Colors.disabled,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                colors = TextFieldDefaults.outlinedTextFieldColors(
                                    textColor = EInkTheme.TextField.textColor,
                                    cursorColor = EInkTheme.Colors.primary,
                                    focusedBorderColor = EInkTheme.TextField.focusedBorderColor,
                                    unfocusedBorderColor = EInkTheme.TextField.borderColor
                                )
                            )
                            // Helper text for attendees
                            Text(
                                text = uiText(R.string.dialog_for_calendar_invites_use_email_addresses),
                                fontSize = EInkTheme.Typography.labelSmall,
                                color = EInkTheme.Colors.secondary
                            )
                        }

                        // Location input - compact row with inline buttons
                        Text(
                            text = uiText(R.string.label_location),
                            fontSize = EInkTheme.TextField.labelFontSize,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.TextField.labelColor
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EInkTheme.TextField.InlineAction.spacing),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = location,
                                onValueChange = { location = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text(uiText(R.string.dialog_location_or_link), color = EInkTheme.TextField.hintColor, fontSize = 14.sp) },
                                singleLine = true,
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.location_on_40px),
                                        contentDescription = uiText(R.string.label_location),
                                        tint = EInkTheme.Colors.disabled,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                colors = TextFieldDefaults.outlinedTextFieldColors(
                                    textColor = EInkTheme.TextField.textColor,
                                    cursorColor = EInkTheme.Colors.primary,
                                    focusedBorderColor = EInkTheme.TextField.focusedBorderColor,
                                    unfocusedBorderColor = EInkTheme.TextField.borderColor
                                )
                            )
                            // Paste button - icon only (themed)
                            IconButton(
                                onClick = {
                                    val clipText = clipboardManager.getText()?.text
                                    if (!clipText.isNullOrBlank()) {
                                        location = clipText
                                        Toast.makeText(context, uiText(R.string.label_pasted), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, uiText(R.string.label_clipboard_empty), Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.size(EInkTheme.TextField.InlineAction.buttonSize)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.content_paste_40px),
                                    contentDescription = uiText(R.string.label_paste),
                                    modifier = Modifier.size(EInkTheme.TextField.InlineAction.iconSize),
                                    tint = EInkTheme.TextField.InlineAction.iconColor
                                )
                            }
                            // Meet button - icon only (themed)
                            IconButton(
                                onClick = { location = uiText(R.string.dialog_google_meet_link_will_be_added) },
                                modifier = Modifier.size(EInkTheme.TextField.InlineAction.buttonSize)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.videocam_40px),
                                    contentDescription = uiText(R.string.label_add_meet),
                                    modifier = Modifier.size(EInkTheme.TextField.InlineAction.iconSize),
                                    tint = EInkTheme.TextField.InlineAction.iconColor
                                )
                            }
                        }

                        // Description input - compact row with inline paste button
                        Text(
                            text = uiText(R.string.label_description),
                            fontSize = EInkTheme.TextField.labelFontSize,
                            fontWeight = FontWeight.Medium,
                            color = EInkTheme.TextField.labelColor
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(EInkTheme.TextField.InlineAction.spacing),
                            verticalAlignment = Alignment.Top
                        ) {
                            OutlinedTextField(
                                value = description,
                                onValueChange = { description = it },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(72.dp),  // 3 lines
                                placeholder = { Text(uiText(R.string.label_notes_2), color = EInkTheme.TextField.hintColor, fontSize = 14.sp) },
                                maxLines = 3,
                                colors = TextFieldDefaults.outlinedTextFieldColors(
                                    textColor = EInkTheme.TextField.textColor,
                                    cursorColor = EInkTheme.Colors.primary,
                                    focusedBorderColor = EInkTheme.TextField.focusedBorderColor,
                                    unfocusedBorderColor = EInkTheme.TextField.borderColor
                                )
                            )
                            // Paste button - icon only (themed)
                            IconButton(
                                onClick = {
                                    val clipText = clipboardManager.getText()?.text
                                    if (!clipText.isNullOrBlank()) {
                                        description = if (description.isBlank()) clipText else "$description\n$clipText"
                                        Toast.makeText(context, uiText(R.string.label_pasted), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, uiText(R.string.label_clipboard_empty), Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.size(EInkTheme.TextField.InlineAction.buttonSize)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.content_paste_40px),
                                    contentDescription = uiText(R.string.label_paste),
                                    modifier = Modifier.size(EInkTheme.TextField.InlineAction.iconSize),
                                    tint = EInkTheme.TextField.InlineAction.iconColor
                                )
                            }
                        }

                        // Sync section - shows either:
                        // 1. Toggle (new/local events in Hybrid mode)
                        // 2. Read-only provider info (editing synced events)
                        // 3. Nothing (Standalone mode or no cloud accounts)

                        // Case 1: Editing a synced event - show current sync state and move-to-local option
                        if (isEditingSyncedEvent && existingProviderId != null) {
                            Divider(color = EInkTheme.Divider.subtleColor, thickness = EInkTheme.Divider.thickness)

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // Current sync state - clear indicator
                                Text(
                                    text = uiText(R.string.label_event_location),
                                    fontSize = EInkTheme.TextField.labelFontSize,
                                    fontWeight = FontWeight.Medium,
                                    color = EInkTheme.TextField.labelColor
                                )

                                // Current state card - shows where event is synced
                                Card(
                                    modifier = Modifier.fillMaxWidth(),
                                    backgroundColor = EInkTheme.Colors.lightGray.copy(alpha = 0.3f),
                                    elevation = 0.dp,
                                    border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.lightGray)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.cloud_40px),
                                            contentDescription = null,
                                            modifier = Modifier.size(24.dp),
                                            tint = EInkTheme.Colors.primary
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = uiText(R.string.label_synced_to, AccountServiceNames.of(existingProviderId, existingEvent?.accountId)),
                                                fontSize = EInkTheme.Typography.bodyLarge,
                                                fontWeight = FontWeight.Medium,
                                                color = EInkTheme.Colors.primary
                                            )
                                            Text(
                                                text = uiText(R.string.dialog_changes_sync_across_all_your_devices),
                                                fontSize = EInkTheme.Typography.bodySmall,
                                                color = EInkTheme.Colors.secondary
                                            )
                                        }
                                    }
                                }

                                // Move to local option - clear actionable card
                                if (onMoveToLocal != null && existingEvent != null) {
                                    Card(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .noRippleClickable { showMoveToLocalConfirm = true },
                                        backgroundColor = EInkTheme.Colors.background,
                                        elevation = 0.dp,
                                        border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.TextField.borderColor)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.PhoneAndroid,
                                                contentDescription = null,
                                                modifier = Modifier.size(24.dp),
                                                tint = EInkTheme.Colors.primary
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = uiText(R.string.dialog_move_to_this_device_only),
                                                    fontSize = EInkTheme.Typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium,
                                                    color = EInkTheme.Colors.primary
                                                )
                                                Text(
                                                    text = uiText(R.string.dialog_remove_from_keep_only_here, AccountServiceNames.of(existingProviderId, existingEvent?.accountId)),
                                                    fontSize = EInkTheme.Typography.bodySmall,
                                                    color = EInkTheme.Colors.secondary
                                                )
                                            }
                                            Icon(
                                                painter = painterResource(R.drawable.expand_circle_right_40px),
                                                contentDescription = uiText(R.string.dialog_move_to_local),
                                                modifier = Modifier.size(20.dp),
                                                tint = EInkTheme.Colors.secondary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        // Case 2: New/local event with sync selection available (card-based UI)
                        else if (showSyncToggle) {
                            Divider(color = EInkTheme.Divider.subtleColor, thickness = EInkTheme.Divider.thickness)

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // Section header
                                Text(
                                    text = uiText(R.string.label_save_to),
                                    fontSize = EInkTheme.TextField.labelFontSize,
                                    fontWeight = FontWeight.Medium,
                                    color = EInkTheme.TextField.labelColor
                                )

                                // Card 1: This device only (local)
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .noRippleClickable { syncEnabled = false },
                                    // Chosen = thick black border and the tick, no grey tint (8 Dec 2026: grey speckles on e-ink)
                                    backgroundColor = EInkTheme.Colors.background,
                                    elevation = 0.dp,
                                    border = BorderStroke(
                                        if (!syncEnabled) 2.dp else EInkTheme.Global.borderWidth,
                                        if (!syncEnabled) EInkTheme.Colors.primary else EInkTheme.TextField.borderColor
                                    )
                                ) {
                                    Column {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.PhoneAndroid,
                                                contentDescription = null,
                                                modifier = Modifier.size(24.dp),
                                                tint = EInkTheme.Colors.primary
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = uiText(R.string.dialog_this_device_only),
                                                    fontSize = EInkTheme.Typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium,
                                                    color = EInkTheme.Colors.primary
                                                )
                                                Text(
                                                    text = uiText(R.string.dialog_private_won_t_sync_to_cloud_calendars),
                                                    fontSize = EInkTheme.Typography.bodySmall,
                                                    color = EInkTheme.Colors.secondary
                                                )
                                            }
                                            if (!syncEnabled) {
                                                Icon(
                                                    imageVector = Icons.Default.CheckCircle,
                                                    contentDescription = uiText(R.string.label_selected_3),
                                                    modifier = Modifier.size(20.dp),
                                                    tint = EInkTheme.Colors.primary
                                                )
                                            }
                                        }

                                        // Local calendar selection (only when local is selected and there are calendars)
                                        if (!syncEnabled && localCalendars.isNotEmpty()) {
                                            Divider(
                                                color = EInkTheme.Divider.subtleColor,
                                                thickness = EInkTheme.Divider.thickness,
                                                modifier = Modifier.padding(horizontal = 12.dp)
                                            )

                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Text(
                                                    text = uiText(R.string.label_calendar_4),
                                                    fontSize = EInkTheme.TextField.labelFontSize,
                                                    fontWeight = FontWeight.Medium,
                                                    color = EInkTheme.TextField.labelColor
                                                )

                                                LocalCalendarDropdown(
                                                    calendars = localCalendars,
                                                    selectedCalendarId = selectedLocalCalendarId,
                                                    onCalendarSelected = { selectedLocalCalendarId = it },
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                            }
                                        }
                                    }
                                }

                                // Card 2: Cloud Calendar (sync enabled)
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .noRippleClickable { syncEnabled = true },
                                    // Chosen = thick black border and the tick, no grey tint (8 Dec 2026: grey speckles on e-ink)
                                    backgroundColor = EInkTheme.Colors.background,
                                    elevation = 0.dp,
                                    border = BorderStroke(
                                        if (syncEnabled) 2.dp else EInkTheme.Global.borderWidth,
                                        if (syncEnabled) EInkTheme.Colors.primary else EInkTheme.TextField.borderColor
                                    )
                                ) {
                                    Column {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.cloud_40px),
                                                contentDescription = null,
                                                modifier = Modifier.size(24.dp),
                                                tint = EInkTheme.Colors.primary
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = uiText(R.string.label_cloud_calendar),
                                                    fontSize = EInkTheme.Typography.bodyLarge,
                                                    fontWeight = FontWeight.Medium,
                                                    color = EInkTheme.Colors.primary
                                                )
                                                Text(
                                                    text = uiText(R.string.dialog_available_on_phone_computer_other_devices),
                                                    fontSize = EInkTheme.Typography.bodySmall,
                                                    color = EInkTheme.Colors.secondary
                                                )
                                            }
                                            if (syncEnabled) {
                                                Icon(
                                                    imageVector = Icons.Default.CheckCircle,
                                                    contentDescription = uiText(R.string.label_selected_3),
                                                    modifier = Modifier.size(20.dp),
                                                    tint = EInkTheme.Colors.primary
                                                )
                                            }
                                        }

                                        // Provider and calendar selection (only when cloud selected)
                                        if (syncEnabled) {
                                            Divider(
                                                color = EInkTheme.Divider.subtleColor,
                                                thickness = EInkTheme.Divider.thickness,
                                                modifier = Modifier.padding(horizontal = 12.dp)
                                            )

                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                // Account selection (if more than one)
                                                if (hasMultipleProviders) {
                                                    Text(
                                                        text = uiText(R.string.label_account_2),
                                                        fontSize = EInkTheme.TextField.labelFontSize,
                                                        fontWeight = FontWeight.Medium,
                                                        color = EInkTheme.TextField.labelColor
                                                    )

                                                    saveTargets.forEach { target ->
                                                        Row(
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .noRippleClickable { selectedTargetKey = target.key },
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                        ) {
                                                            RadioButton(
                                                                selected = selectedTargetKey == target.key,
                                                                onClick = { selectedTargetKey = target.key },
                                                                colors = RadioButtonDefaults.colors(
                                                                    selectedColor = EInkTheme.Colors.primary,
                                                                    unselectedColor = EInkTheme.Colors.secondary
                                                                ),
                                                                modifier = Modifier.size(20.dp)
                                                            )
                                                            Text(
                                                                text = target.name,
                                                                fontSize = EInkTheme.Typography.bodyMedium,
                                                                fontWeight = FontWeight.Medium,
                                                                color = EInkTheme.Colors.primary
                                                            )
                                                            if (target.detail != null) {
                                                                Text(
                                                                    text = target.detail,
                                                                    fontSize = EInkTheme.Typography.bodySmall,
                                                                    color = EInkTheme.Colors.secondary,
                                                                    maxLines = 1
                                                                )
                                                            }
                                                        }
                                                    }

                                                    Spacer(modifier = Modifier.height(4.dp))
                                                }
                                                // Single provider - show which one
                                                else if (selectedProviderId != null) {
                                                    val accountEmail = selectedTarget?.detail ?: writableCalendars
                                                        .firstOrNull { it.providerId == selectedProviderId }?.accountEmail
                                                    val serviceName = selectedTarget?.name ?: selectedProviderId.displayName
                                                    Text(
                                                        text = if (accountEmail != null)
                                                            uiText(R.string.label_syncs_to, serviceName, accountEmail)
                                                        else
                                                            uiText(R.string.label_syncs_to_2, serviceName),
                                                        fontSize = EInkTheme.Typography.bodySmall,
                                                        color = EInkTheme.Colors.secondary
                                                    )
                                                }

                                                // Calendar selection dropdown
                                                if (selectedProviderId != null) {
                                                    Text(
                                                        text = uiText(R.string.label_calendar_4),
                                                        fontSize = EInkTheme.TextField.labelFontSize,
                                                        fontWeight = FontWeight.Medium,
                                                        color = EInkTheme.TextField.labelColor
                                                    )

                                                    val selectedCalendar = calendarsForSelectedProvider
                                                        .firstOrNull { it.id == selectedCalendarId }
                                                    val selectedCalendarName = when {
                                                        selectedCalendar == null -> uiText(R.string.label_select_calendar)
                                                        selectedCalendar.isPrimary && selectedCalendar.providerId != ProviderId.CALDAV -> uiText(R.string.label_primary, selectedCalendar.name)
                                                        else -> selectedCalendar.name
                                                    }

                                                    Box {
                                                        Card(
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .noRippleClickable { showCalendarDropdown = true },
                                                            backgroundColor = EInkTheme.Colors.background,
                                                            elevation = 0.dp,
                                                            border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.TextField.borderColor)
                                                        ) {
                                                            Row(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                                                verticalAlignment = Alignment.CenterVertically,
                                                                horizontalArrangement = Arrangement.SpaceBetween
                                                            ) {
                                                                Text(
                                                                    text = selectedCalendarName,
                                                                    fontSize = EInkTheme.Typography.bodyMedium,
                                                                    color = EInkTheme.Colors.primary
                                                                )
                                                                Icon(
                                                                    painter = painterResource(R.drawable.expand_circle_down_40px),
                                                                    contentDescription = null,
                                                                    tint = EInkTheme.Colors.secondary,
                                                                    modifier = Modifier.size(16.dp)
                                                                )
                                                            }
                                                        }
                                                        EinkDropdownMenu(
                                                            expanded = showCalendarDropdown,
                                                            onDismissRequest = { showCalendarDropdown = false }
                                                        ) {
                                                            calendarsForSelectedProvider.forEach { calendar ->
                                                                // CalDAV has no main calendar: BooxDay's pick isn't one
                                                                val displayName = if (calendar.isPrimary && calendar.providerId != ProviderId.CALDAV) {
                                                                    uiText(R.string.label_primary, calendar.name)
                                                                } else {
                                                                    calendar.name
                                                                }
                                                                DropdownMenuItem(
                                                                    onClick = {
                                                                        selectedCalendarId = calendar.id
                                                                        showCalendarDropdown = false
                                                                    }
                                                                ) {
                                                                    Text(
                                                                        text = displayName,
                                                                        fontSize = EInkTheme.Typography.bodyMedium,
                                                                        fontWeight = if (calendar.isPrimary) FontWeight.Medium else FontWeight.Normal
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        }

                        if (showMoveToLocalConfirm && existingEvent != null && existingProviderId != null) {
                            MoveToLocalConfirmDialog(
                                providerName = AccountServiceNames.of(existingProviderId, existingEvent.accountId),
                                eventTitle = title,
                                onConfirm = {
                                    showMoveToLocalConfirm = false
                                    onMoveToLocal?.invoke(existingEvent)
                                },
                                onCancel = { showMoveToLocalConfirm = false }
                            )
                        }

                    }

                    // Scroll hint in its own strip above the buttons (8 Dec 2026): drawn over the form it covered
                    // "won't sync to cloud calendars" on the Palma 3.
                    // A fixed-height strip, so the form doesn't jump when the hint goes away.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                    if (showScrollHint) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.expand_circle_down_40px),
                                contentDescription = uiText(R.string.dialog_scroll_for_more),
                                modifier = Modifier.size(16.dp),
                                tint = EInkTheme.Colors.darkGray
                            )
                            Text(
                                text = uiText(R.string.dialog_scroll_for_more),
                                fontSize = EInkTheme.Typography.labelSmall,
                                color = EInkTheme.Colors.darkGray
                            )
                        }
                    }
                    }

                    // Why the main button can't be used yet (owner, 8 Dec 2026: small black words)
                    if (!isValid && !isLoading) {
                        DisabledReason(
                            text = when {
                                title.isBlank() -> if (isEditMode) uiText(R.string.dialog_add_a_title_to_save_the_event) else uiText(R.string.dialog_add_a_title_to_create_the_event)
                                endBeforeStart -> uiText(R.string.dialog_set_an_end_time_after_the_start_time)
                                else -> uiText(R.string.dialog_choose_a_calendar_to_save_it_in)
                            }
                        )
                    }

                    // Action buttons - Dialog Rulebook compliant
                    // 2-button: [Cancel (40%)] [gap (20%)] [Save (40%)]
                    // 3-button: [Cancel] [Delete] [Save] with equal weights + spacing
                    if (isEditMode && onDelete != null) {
                        // 3-button layout: Cancel | Delete | Save
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Cancel button (leftmost - escape action)
                            EinkSecondaryButton(
                                text = uiText(R.string.label_cancel),
                                onClick = onDismiss,
                                modifier = Modifier.weight(1f),
                                enabled = !isLoading
                            )

                            // Delete button (middle - destructive action)
                            EinkSecondaryButton(
                                text = uiText(R.string.label_delete),
                                onClick = { showDeleteConfirm = true },
                                modifier = Modifier.weight(1f),
                                enabled = !isLoading
                            )

                            // Save button (rightmost - primary constructive action)
                            ActionButton(
                                text = uiText(R.string.label_save),
                                modifier = Modifier.weight(1f),
                                enabled = isValid && !isLoading,
                                isLoading = isLoading,
                                onClick = {
                                    val cloudCalendarId = if (syncEnabled) selectedCalendarId else ""
                                    val providerId = if (syncEnabled) selectedProviderId else null
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "=== SAVE CLICKED ===")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "syncEnabled: $syncEnabled")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "selectedProviderId: $selectedProviderId")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "providerId (passed): $providerId")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "selectedCalendarId: $selectedCalendarId")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "cloudCalendarId (passed): $cloudCalendarId")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "title: ${title.trim()}")
                                    com.boox.day.diagnostics.Log.d("AddEditEventDialog", "isValid: $isValid")
                                    onSave(
                                        cloudCalendarId,
                                        title.trim(),
                                        date,
                                        startHour,
                                        startMinute,
                                        if (isAllDay) null else endHour,
                                        if (isAllDay) null else endMinute,
                                        isAllDay,
                                        location.trim().ifBlank { null },
                                        description.trim().ifBlank { null },
                                        attendees.trim().ifBlank { null },
                                        syncEnabled,
                                        selectedLocalCalendarId,
                                        providerId,
                                        if (syncEnabled) selectedAccountId else null
                                    )
                                }
                            )
                        }
                    } else {
                        // 2-button layout: Cancel | gap | Create/Update Event
                        Row(modifier = Modifier.fillMaxWidth()) {
                            // Cancel button (leftmost - escape action)
                            EinkSecondaryButton(
                                text = uiText(R.string.label_cancel),
                                onClick = onDismiss,
                                modifier = Modifier.weight(0.4f),
                                enabled = !isLoading
                            )

                            Spacer(modifier = Modifier.weight(0.2f))

                            // Create/Update button (rightmost - primary constructive action)
                            ActionButton(
                                text = if (isEditMode) uiText(R.string.label_update_event) else uiText(R.string.label_create_event),
                                modifier = Modifier.weight(0.4f),
                                enabled = isValid && !isLoading,
                                isLoading = isLoading,
                                onClick = {
                                    val cloudCalendarId = if (syncEnabled) selectedCalendarId else ""
                                    onSave(
                                        cloudCalendarId,
                                        title.trim(),
                                        date,
                                        startHour,
                                        startMinute,
                                        if (isAllDay) null else endHour,
                                        if (isAllDay) null else endMinute,
                                        isAllDay,
                                        location.trim().ifBlank { null },
                                        description.trim().ifBlank { null },
                                        attendees.trim().ifBlank { null },
                                        syncEnabled,
                                        selectedLocalCalendarId,
                                        if (syncEnabled) selectedProviderId else null,
                                        if (syncEnabled) selectedAccountId else null
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    // Delete confirmation dialog - E-Ink styled
    if (showDeleteConfirm && onDelete != null) {
        Popup(
            alignment = Alignment.Center,
            onDismissRequest = { showDeleteConfirm = false },
            properties = PopupProperties(focusable = true)
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                        .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                        .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                        .padding(EInkTheme.ModernDialog.padding),
                    verticalArrangement = Arrangement.spacedBy(EInkTheme.ModernDialog.contentSpacing)
                ) {
                    Text(
                        text = uiText(R.string.label_delete_event),
                        fontWeight = FontWeight.Bold,
                        fontSize = EInkTheme.ModernDialog.titleFontSize,
                        color = EInkTheme.ModernDialog.titleColor
                    )
                    Text(
                        text = uiText(R.string.dialog_are_you_sure_you_want_to_delete_this),
                        fontSize = EInkTheme.Typography.bodyLarge,
                        color = EInkTheme.Colors.primary
                    )
                    // 2-button layout per Dialog Rulebook: Cancel (left) | Delete (right)
                    // Destructive action on right is acceptable for pure deletion confirmation
                    Row(modifier = Modifier.fillMaxWidth()) {
                        EinkSecondaryButton(
                            text = uiText(R.string.label_cancel),
                            onClick = { showDeleteConfirm = false },
                            modifier = Modifier.weight(0.4f)
                        )
                        Spacer(modifier = Modifier.weight(0.2f))
                        ActionButton(
                            text = uiText(R.string.label_delete_event),
                            onClick = {
                                showDeleteConfirm = false
                                onDelete()
                            },
                            modifier = Modifier.weight(0.4f)
                        )
                    }
                }
            }
        }
    }

    // Date picker popup - E-Ink styled
    if (showDatePicker) {
        Popup(
            alignment = Alignment.Center,
            onDismissRequest = { showDatePicker = false },
            properties = PopupProperties(focusable = true)
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.6f)
                        .wrapContentHeight()
                        .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                        .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                        .padding(EInkTheme.ModernDialog.padding),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Header
                    Text(
                        text = uiText(R.string.label_select_date_2),
                        fontSize = EInkTheme.Typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = EInkTheme.ModernDialog.titleColor
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    // Simple month/day picker
                    val currentDate = try {
                        LocalDate.parse(date)
                    } catch (e: Exception) {
                        LocalDate.now()
                    }

                    var pickerYear by remember { mutableStateOf(currentDate.year) }
                    var pickerMonth by remember { mutableStateOf(currentDate.monthValue) }
                    var pickerDay by remember { mutableStateOf(currentDate.dayOfMonth) }

                    // Month/Year navigation
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = {
                            if (pickerMonth == 1) {
                                pickerMonth = 12
                                pickerYear--
                            } else {
                                pickerMonth--
                            }
                            // Adjust day if needed
                            val maxDays = LocalDate.of(pickerYear, pickerMonth, 1).lengthOfMonth()
                            if (pickerDay > maxDays) pickerDay = maxDays
                        }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, uiText(R.string.label_previous_month))
                        }

                        Text(
                            text = if (DisplayDates.chinese) "${pickerYear}年${pickerMonth}月"
                            else "${java.time.Month.of(pickerMonth).name.lowercase()
                                .replaceFirstChar { it.uppercase() }} $pickerYear",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )

                        IconButton(onClick = {
                            if (pickerMonth == 12) {
                                pickerMonth = 1
                                pickerYear++
                            } else {
                                pickerMonth++
                            }
                            // Adjust day if needed
                            val maxDays = LocalDate.of(pickerYear, pickerMonth, 1).lengthOfMonth()
                            if (pickerDay > maxDays) pickerDay = maxDays
                        }) {
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, uiText(R.string.label_next_month))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Day of week headers, from the week start setting like the main calendar (Oct 2026)
                    val firstDayOfWeek = GlobalAppSettings.current.firstDayOfWeek
                    Row(modifier = Modifier.fillMaxWidth()) {
                        weekdayInitials(firstDayOfWeek).forEach { day ->
                            Text(
                                text = day,
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.Center,
                                fontSize = EInkTheme.DatePicker.weekdayFontSize,
                                color = EInkTheme.DatePicker.weekdayColor
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // Calendar grid
                    val firstDayOfMonth = LocalDate.of(pickerYear, pickerMonth, 1)
                    val daysInMonth = firstDayOfMonth.lengthOfMonth()
                    val startDayOfWeek = leadingDays(firstDayOfMonth, firstDayOfWeek)

                    // Six rows of fixed-height cells, so every week of every month shows (Oct 2026): square
                    // cells followed the popup's width, about 59 dp on the Go 10.3, and the 200 dp grid,
                    // which can't scroll, showed only the first 3 weeks. Same cell height as the task picker.
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(7),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(EInkTheme.DatePicker.cellSize * 6),
                        userScrollEnabled = false
                    ) {
                        // Empty cells before first day
                        items(startDayOfWeek) {
                            Box(modifier = Modifier.height(EInkTheme.DatePicker.cellSize))
                        }

                        // Days of month
                        items(daysInMonth) { index ->
                            val day = index + 1
                            val isSelected = day == pickerDay
                            Box(
                                modifier = Modifier
                                    .height(EInkTheme.DatePicker.cellSize)
                                    .padding(2.dp)
                                    .background(
                                        if (isSelected) EInkTheme.DatePicker.selectedBackground else EInkTheme.Colors.background,
                                        RoundedCornerShape(4.dp)
                                    )
                                    .noRippleClickable { pickerDay = day },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = day.toString(),
                                    fontSize = EInkTheme.DatePicker.cellFontSize,
                                    color = if (isSelected) EInkTheme.DatePicker.selectedForeground else EInkTheme.DatePicker.cellColor
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Action buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Button.spacing, Alignment.End)
                    ) {
                        OutlinedButton(
                            onClick = { showDatePicker = false },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = EInkTheme.Button.textColor),
                            border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor)
                        ) {
                            Text(uiText(R.string.label_cancel), fontSize = EInkTheme.Typography.button)
                        }
                        Button(
                            onClick = {
                                date = String.format("%04d-%02d-%02d", pickerYear, pickerMonth, pickerDay)
                                showDatePicker = false
                            },
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = EInkTheme.ModernDialog.PrimaryButton.background,
                                contentColor = EInkTheme.ModernDialog.PrimaryButton.textColor
                            ),
                            // No drop shadow on e-ink (8 Dec 2026): Material's 2 dp default drew a grey smear
                            elevation = ButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp)
                        ) {
                            Text(uiText(R.string.label_select), fontSize = EInkTheme.Typography.button)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Time selector that respects user's time format preference (12h/24h).
 * Internal values are always 24-hour (0-23), but display adapts to preference.
 * @param compact When true, uses smaller buttons for inline row layout
 */
// Height of one hour in the list: DropdownMenuItem's minimum (the menu's own padding is outside its scroll)
private val HOUR_ITEM_HEIGHT = 48.dp

@Composable
internal fun TimeSelector(
    hour: Int,
    minute: Int,
    onHourChange: (Int) -> Unit,
    onMinuteChange: (Int) -> Unit,
    compact: Boolean = false
) {
    var showHourDropdown by remember { mutableStateOf(false) }
    var showMinuteDropdown by remember { mutableStateOf(false) }
    var showAmPmDropdown by remember { mutableStateOf(false) }

    val is24Hour = com.boox.day.utils.DateTimeFormatUtils.is24HourFormat()
    val isAm = hour < 12

    // Format hour for display
    val displayHour = if (is24Hour) {
        String.format("%02d", hour)
    } else {
        val h = com.boox.day.utils.DateTimeFormatUtils.getDisplayHour(hour)
        h.toString()
    }

    Row(
        modifier = if (compact) Modifier else Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Hour selector
        Box(modifier = if (compact) Modifier else Modifier.weight(1f)) {
            OutlinedButton(
                onClick = { showHourDropdown = true },
                modifier = if (compact) Modifier.height(42.dp) else Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EInkTheme.Button.textColor),
                border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.TextField.borderColor),
                contentPadding = PaddingValues(horizontal = if (compact) 8.dp else 8.dp, vertical = if (compact) 4.dp else 8.dp)
            ) {
                Text(text = displayHour, fontSize = if (compact) 14.sp else EInkTheme.TimePicker.fontSize)
            }
            // Opens at the chosen hour (Oct 2026): after an 11:00 start, the end list began at 00 again.
            // A new state per opening, already in place, so there is no scroll animation on e-ink.
            val density = LocalDensity.current
            val selectedHourIndex = if (is24Hour) hour else com.boox.day.utils.DateTimeFormatUtils.getDisplayHour(hour) - 1
            val hourScrollState = remember(showHourDropdown) {
                ScrollState(with(density) { (HOUR_ITEM_HEIGHT * selectedHourIndex).roundToPx() })
            }
            // No shadow on e-ink (8 Dec 2026): Material's DropdownMenu always draws one.
            EinkDropdownMenu(
                expanded = showHourDropdown,
                onDismissRequest = { showHourDropdown = false },
                maxHeight = 200.dp,
                scrollState = hourScrollState
            ) {
                if (is24Hour) {
                    // 24-hour format: show 00-23
                    (0..23).forEach { h ->
                        DropdownMenuItem(onClick = {
                            onHourChange(h)
                            showHourDropdown = false
                        }) {
                            Text(String.format("%02d", h), fontSize = 16.sp)
                        }
                    }
                } else {
                    // 12-hour format: show 1-12
                    (1..12).forEach { displayH ->
                        DropdownMenuItem(onClick = {
                            // Convert display hour to 24-hour format
                            val newHour = when {
                                displayH == 12 && isAm -> 0   // 12 AM = 00
                                displayH == 12 && !isAm -> 12 // 12 PM = 12
                                isAm -> displayH              // AM: 1-11 stays same
                                else -> displayH + 12         // PM: 1-11 + 12
                            }
                            onHourChange(newHour)
                            showHourDropdown = false
                        }) {
                            Text(displayH.toString(), fontSize = 16.sp)
                        }
                    }
                }
            }
        }

        Text(text = ":", fontSize = if (compact) 16.sp else 20.sp, fontWeight = FontWeight.Bold)

        // Minute selector
        Box(modifier = if (compact) Modifier else Modifier.weight(1f)) {
            OutlinedButton(
                onClick = { showMinuteDropdown = true },
                modifier = if (compact) Modifier.height(42.dp) else Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = EInkTheme.Colors.primary),
                border = BorderStroke(1.dp, EInkTheme.Colors.disabled),
                contentPadding = PaddingValues(horizontal = if (compact) 8.dp else 8.dp, vertical = if (compact) 4.dp else 8.dp)
            ) {
                Text(text = String.format("%02d", minute), fontSize = if (compact) 14.sp else 18.sp)
            }
            EinkDropdownMenu(
                expanded = showMinuteDropdown,
                onDismissRequest = { showMinuteDropdown = false },
                maxHeight = 200.dp
            ) {
                listOf(0, 15, 30, 45).forEach { m ->
                    DropdownMenuItem(onClick = {
                        onMinuteChange(m)
                        showMinuteDropdown = false
                    }) {
                        Text(String.format("%02d", m), fontSize = 16.sp)
                    }
                }
            }
        }

        // AM/PM selector (only for 12-hour format)
        if (!is24Hour) {
            Spacer(modifier = Modifier.width(if (compact) 2.dp else 4.dp))
            Box {
                OutlinedButton(
                    onClick = { showAmPmDropdown = true },
                    modifier = if (compact) Modifier.height(42.dp) else Modifier,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = EInkTheme.Colors.primary),
                    border = BorderStroke(1.dp, EInkTheme.Colors.disabled),
                    contentPadding = PaddingValues(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 4.dp else 8.dp)
                ) {
                    Text(text = if (isAm) uiText(R.string.label_am) else uiText(R.string.label_pm), fontSize = if (compact) 12.sp else 14.sp)
                }
                EinkDropdownMenu(
                    expanded = showAmPmDropdown,
                    onDismissRequest = { showAmPmDropdown = false }
                ) {
                    DropdownMenuItem(onClick = {
                        // Switch to AM: if currently PM, subtract 12
                        if (!isAm) {
                            onHourChange(if (hour == 12) 0 else hour - 12)
                        }
                        showAmPmDropdown = false
                    }) {
                        Text(uiText(R.string.label_am), fontSize = 16.sp)
                    }
                    DropdownMenuItem(onClick = {
                        // Switch to PM: if currently AM, add 12
                        if (isAm) {
                            onHourChange(if (hour == 0) 12 else hour + 12)
                        }
                        showAmPmDropdown = false
                    }) {
                        Text(uiText(R.string.label_pm), fontSize = 16.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MoveToLocalConfirmDialog(
    providerName: String,
    eventTitle: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onCancel,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                    .background(EInkTheme.ModernDialog.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(
                        EInkTheme.ModernDialog.borderWidth,
                        EInkTheme.ModernDialog.borderColor,
                        RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                    )
                    .padding(EInkTheme.ModernDialog.padding),
                verticalArrangement = Arrangement.spacedBy(EInkTheme.ModernDialog.contentSpacing)
            ) {
                Text(
                    text = uiText(R.string.dialog_move_to_local_only),
                    fontWeight = FontWeight.Bold,
                    fontSize = EInkTheme.ModernDialog.titleFontSize,
                    color = EInkTheme.ModernDialog.titleColor
                )
                Text(
                    text = uiText(R.string.dialog_this_will_permanently_remove_from, eventTitle, providerName),
                    fontWeight = FontWeight.Bold,
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Colors.primary
                )
                Text(
                    text = uiText(R.string.dialog_the_event_will_only_exist_on_this_device),
                    fontSize = EInkTheme.Typography.bodyLarge,
                    color = EInkTheme.Error.textColor
                )
                // 2-button layout per Dialog Rulebook: Cancel (left) | Move to Local (right)
                Row(modifier = Modifier.fillMaxWidth()) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_cancel),
                        onClick = onCancel,
                        modifier = Modifier.weight(0.4f)
                    )
                    Spacer(modifier = Modifier.weight(0.2f))
                    ActionButton(
                        text = uiText(R.string.dialog_move_to_local_2),
                        onClick = onConfirm,
                        modifier = Modifier.weight(0.4f)
                    )
                }
            }
        }
    }
}

/**
 * Format date for display in dialog. Respects user's date format preference.
 */
private fun formatDateDisplay(date: String): String {
    return com.boox.day.utils.DateTimeFormatUtils.formatDateFullFromString(date)
}

/**
 * Format date in compact form for inline display (e.g., "Dec 11" or "11 Dec")
 */
private fun formatDateCompact(date: String): String {
    return try {
        val localDate = LocalDate.parse(date)
        val formatter = DisplayDates.dateTime("MMM d", Locale.getDefault())
        localDate.format(formatter)
    } catch (e: Exception) {
        date
    }
}

/**
 * One line in Add Event's account list (plan step 3.6): Google and Outlook by service (as before:
 * their calendars from the connected account), each CalDAV account on its own, since two of them
 * can't be told apart by service and may even have calendars with the same address.
 */
internal data class EventSaveTarget(val key: String, val providerId: ProviderId, val accountId: String?, val name: String, val detail: String?)

internal fun eventSaveTargetKey(providerId: ProviderId, accountId: String?): String =
    if (providerId == ProviderId.CALDAV) accountId.orEmpty() else providerId.key

internal fun eventSaveTargets(calendars: List<WritableCalendar>, hasGoogle: Boolean, hasOutlook: Boolean): List<EventSaveTarget> {
    fun service(providerId: ProviderId, name: String) =
        EventSaveTarget(providerId.key, providerId, null, name, calendars.firstOrNull { it.providerId == providerId }?.accountEmail)
    return listOfNotNull(
        service(ProviderId.GOOGLE, "Google").takeIf { hasGoogle },
        service(ProviderId.OUTLOOK, "Outlook").takeIf { hasOutlook }
    ) + calendars.filter { it.providerId == ProviderId.CALDAV }.distinctBy { it.accountId }.map {
        EventSaveTarget(
            key = eventSaveTargetKey(ProviderId.CALDAV, it.accountId),
            providerId = ProviderId.CALDAV,
            accountId = it.accountId,
            name = serviceName(ProviderId.CALDAV, it.accountType, it.serverUrl),
            detail = accountDetail(it.accountType, it.accountEmail, it.serverUrl)
        )
    }
}

/**
 * The calendar Add Event saved to: [calendarId] of the chosen service, and of the chosen account
 * when the choice was one account (two CalDAV accounts can have calendars with the same address).
 */
internal fun chosenCalendar(calendars: List<WritableCalendar>, providerId: ProviderId?, accountId: String?, calendarId: String): WritableCalendar? =
    calendars.firstOrNull { providerId != null && it.providerId == providerId && it.id == calendarId && (accountId == null || it.accountId == accountId) }

/**
 * The calendar a new event starts in: the account's "Default calendar for new events" (set in
 * Calendar Accounts; Add Event ignored it before Nov 2026), else the main calendar, else the first.
 */
internal fun calendarForNewEvent(calendars: List<WritableCalendar>): WritableCalendar? =
    calendars.firstOrNull { it.isDefault } ?: calendars.firstOrNull { it.isPrimary } ?: calendars.firstOrNull()
