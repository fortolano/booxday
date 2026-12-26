package com.boox.day.ui.dialogs

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Card
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.BooxNoteRepository
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.SmartLinkEventRepository
import com.boox.day.data.db.SmartLinkPreflightState
import com.boox.day.data.db.SmartLinkPreflightStatus
import com.boox.day.data.db.UnifiedOcrRepository
import com.boox.day.data.db.UnifiedOcrStatistics
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.datastore.OcrSettings
import com.boox.day.data.datastore.SetupChecklistStore
import com.boox.day.booxnotes.BooxNotesAccess
import com.boox.day.ocr.IndexingStatus
import com.boox.day.ocr.OcrQuotaManager
import com.boox.day.ocr.UnifiedOcrIdleProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.boox.day.ui.components.EInkToggle
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.components.SettingCard
import com.boox.day.ui.components.ScrollMoreBar
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.delay

/**
 * Boox Notes Setup and Handwriting Search (Nov 2026): one panel, two pages. Setup is three steps, none
 * locked behind another. Handwriting Search has its own Settings row because it reads memos and tasks
 * too, so it never depends on file access.
 *
 * E-Ink optimized: Uses Popup (standard) now that DrawCanvas lifecycle issue is fixed.
 */
@Composable
fun BooxNotesSettingsDialog(
    onDismiss: () -> Unit,
    booxNoteRepository: BooxNoteRepository,
    eventRepository: CalendarEventRepository,
    onScanNeeded: (() -> Unit)? = null,  // Callback when scan should be triggered
    onOpenCalendarAccounts: () -> Unit = {},
    onIndexNow: (() -> Unit)? = null,    // Callback to trigger immediate OCR indexing
    onClearIndex: (() -> Unit)? = null,  // Callback to clear all OCR data
    onOcrSettingsChanged: ((OcrSettings) -> Unit)? = null,  // Callback to persist OCR settings changes
    ocrProcessingState: UnifiedOcrIdleProcessor.ProcessingState? = null,  // Full processing state for progress display
    ocrRepository: UnifiedOcrRepository? = null  // Repository for loading OCR stats
) {
    val localContext = LocalContext.current
    val startedOn = remember { BooxNotesPlaces.settingsPage }
    val settingsPage = BooxNotesPlaces.settingsPage

    // Pages are read by AI on the user's own OpenRouter key (Oct 2026); without one indexing waits
    val isStandaloneWithoutOcrKey = !com.boox.day.security.UserOpenRouterKey.hasKey

    // Check current permission status
    var hasPermission by remember {
        mutableStateOf(BooxNotesAccess.has(localContext))
    }
    // Goes up when BooxDay comes back from Android settings or Calendar Accounts
    var resumeCount by remember { mutableIntStateOf(0) }

    // Oct 2026: the Settings-menu dot clears once file access is given, from Settings or the
    // toolbar (it used to clear on any close, even with nothing set up)
    LaunchedEffect(hasPermission) {
        if (hasPermission) SetupChecklistStore.mark(localContext) { it.copy(booxNotesConfigured = true) }
    }

    // ActivityResult launcher for storage permission settings
    val allFilesAccessLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val granted = BooxNotesAccess.has(localContext)
        if (granted != hasPermission) {
            hasPermission = granted
            if (granted) {
                if (!GlobalAppSettings.isBooxNotesReady) {
                    onScanNeeded?.invoke()
                }
            }
        }
    }

    // Android 10 (Oct 2026): storage is a runtime permission there. Nothing asked for it, so Boox
    // Notes never scanned; an instant refusal (Android stopped asking) opens App info instead
    var legacyAskedAt by remember { mutableStateOf(0L) }
    val legacyStorageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.all { it }
        if (granted) {
            hasPermission = true
            if (!GlobalAppSettings.isBooxNotesReady) onScanNeeded?.invoke()
        } else if (android.os.SystemClock.elapsedRealtime() - legacyAskedAt < 350) {
            com.boox.day.notifications.NotificationPermissionHelper.openAppSettings(localContext)
        }
    }
    val askLegacyStorage: () -> Unit = {
        legacyAskedAt = android.os.SystemClock.elapsedRealtime()
        legacyStorageLauncher.launch(BooxNotesAccess.LEGACY_PERMISSIONS)
    }

    // Oct 2026 (plan B2): read again when BooxDay comes back from Android settings, instead of polling
    // every 3 seconds while access was missing
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val granted = BooxNotesAccess.has(localContext)
                if (granted && !hasPermission && !GlobalAppSettings.isBooxNotesReady) onScanNeeded?.invoke()
                hasPermission = granted
                resumeCount++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // The one way to ask for access: Android 10's permission prompt, or the All files access screen
    val requestAccess: () -> Unit = {
        if (BooxNotesAccess.usesRuntimePermission) {
            askLegacyStorage()
        } else {
            com.boox.day.ui.permissions.FileAccess.openAllFilesSettings(localContext) { allFilesAccessLauncher.launch(it) }
        }
    }

    // Use Popup as intended by design system
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .noRippleClickable { onDismiss() },
            contentAlignment = Alignment.Center
        ) {
            val settingsScroll = rememberScrollState()
            Box(modifier = Modifier
                // Oct 2026: panel size, capped and scrolling (it had no height limit and ran off
                // a small screen); the "Scroll for more" bar sits inside the border
                .fillMaxWidth(EInkTheme.PanelDialog.widthFraction)
                .heightIn(max = EInkTheme.PanelDialog.maxHeight)
                .noRippleClickable { /* consume clicks */ }
                .background(
                    EInkTheme.PopupOverlay.background,
                    RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                )
                .border(
                    EInkTheme.PopupOverlay.borderWidth,
                    EInkTheme.PopupOverlay.borderColor,
                    RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                )) {
                Column(
                    modifier = Modifier
                        .verticalScroll(settingsScroll)
                        .padding(EInkTheme.PopupOverlay.padding)
                ) {
                    // Header with the outlined "Close" button the other settings windows use
                    // (Preferences, Calendar Settings, AI Settings, Data & Backup, Help) instead of an X;
                    // the title gives way with "…" so the header never overflows a Palma 3
                    // (8 Dec 2026, owner's Palma 3 audit)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = EInkTheme.Global.touchTarget),
                        horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = uiText(R.string.planner_boox_notes_search),
                            fontSize = EInkTheme.BooxNotes.titleFontSize,
                            fontWeight = FontWeight.Bold,
                            color = EInkTheme.Colors.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.height(EInkTheme.Button.height),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = EInkTheme.Button.textColor
                            ),
                            border = BorderStroke(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor),
                            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
                        ) {
                            Text(
                                text = uiText(R.string.label_close),
                                fontSize = EInkTheme.Typography.button,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingSmall))
                    // Unified 2-tab switcher so Setup & Handwriting Search are 1 tap apart (P4-A)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.Global.cornerRadius)),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val isSetup = settingsPage == BooxNotesPlaces.SettingsPage.SETUP
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(EInkTheme.Button.height)
                                .background(
                                    if (isSetup) EInkTheme.Selection.background else EInkTheme.Colors.background,
                                    RoundedCornerShape(
                                        topStart = EInkTheme.Global.cornerRadius,
                                        bottomStart = EInkTheme.Global.cornerRadius
                                    )
                                )
                                .noRippleClickable { BooxNotesPlaces.settingsPage = BooxNotesPlaces.SettingsPage.SETUP },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = uiText(R.string.label_boox_notes),
                                fontSize = EInkTheme.Typography.bodyMedium,
                                fontWeight = if (isSetup) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSetup) EInkTheme.Selection.foreground else EInkTheme.Colors.primary
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(EInkTheme.Button.height)
                                .background(
                                    if (!isSetup) EInkTheme.Selection.background else EInkTheme.Colors.background,
                                    RoundedCornerShape(
                                        topEnd = EInkTheme.Global.cornerRadius,
                                        bottomEnd = EInkTheme.Global.cornerRadius
                                    )
                                )
                                .noRippleClickable { BooxNotesPlaces.settingsPage = BooxNotesPlaces.SettingsPage.HANDWRITING },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = uiText(R.string.label_handwriting_search),
                                fontSize = EInkTheme.Typography.bodyMedium,
                                fontWeight = if (!isSetup) FontWeight.Bold else FontWeight.Medium,
                                color = if (!isSetup) EInkTheme.Selection.foreground else EInkTheme.Colors.primary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                    if (settingsPage == BooxNotesPlaces.SettingsPage.SETUP) {
                        BooxNotesSetupSteps(
                            hasPermission = hasPermission,
                            resumeCount = resumeCount,
                            booxNoteRepository = booxNoteRepository,
                            eventRepository = eventRepository,
                            onRequestAccess = requestAccess,
                            onCheckNow = { onScanNeeded?.invoke() },
                            onOpenCalendarAccounts = onOpenCalendarAccounts,
                            onTurnOnReading = {
                                val current = GlobalAppSettings.current
                                val newOcrSettings = current.ocrSettings.copy(enabled = true)
                                GlobalAppSettings.update(current.copy(ocrSettings = newOcrSettings))
                                onOcrSettingsChanged?.invoke(newOcrSettings)
                            },
                            onSeeNotes = {
                                onDismiss()
                                if (!BooxNotesPlaces.notesOpen) BooxNotesPlaces.openNotes()
                            }
                        )
                    } else {
                        OcrSettingsSection(
                            onIndexNow = onIndexNow,
                            onClearIndex = onClearIndex,
                            onOcrSettingsChanged = onOcrSettingsChanged,
                            processingState = ocrProcessingState,
                            ocrRepository = ocrRepository,
                            // Oct 2026: memos and tasks are read without Boox file access, so indexing
                            // is never locked behind it (only Boox Notes pages need it)
                            indexingControlsEnabled = true,
                            hasBooxAccess = hasPermission,
                            isStandaloneWithoutOcrKey = isStandaloneWithoutOcrKey
                        )
                    }
                }
                ScrollMoreBar(settingsScroll)
            }
        }
    }
}

/** Three steps with their real state. Each works on its own; only See My Notes needs the first. */
@Composable
private fun BooxNotesSetupSteps(
    hasPermission: Boolean,
    resumeCount: Int,
    booxNoteRepository: BooxNoteRepository,
    eventRepository: CalendarEventRepository,
    onRequestAccess: () -> Unit,
    onCheckNow: () -> Unit,
    onOpenCalendarAccounts: () -> Unit,
    onTurnOnReading: () -> Unit,
    onSeeNotes: () -> Unit
) {
    val context = LocalContext.current
    val settings = GlobalAppSettings.current
    val scanning = GlobalAppSettings.isBooxNotesScanning
    val checkCount = BooxNotesPlaces.checkCount

    var noteCount by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(hasPermission, scanning, checkCount) {
        if (hasPermission) noteCount = withContext(Dispatchers.IO) { booxNoteRepository.getAllNotes().count { it.pageCount > 0 } }
    }
    var calendar by remember { mutableStateOf<SmartLinkPreflightStatus?>(null) }
    LaunchedEffect(resumeCount) {
        calendar = withContext(Dispatchers.IO) {
            SmartLinkEventRepository(context, eventRepository).getPreflightStatus()
        }
    }

    BooxNotesSetupContent(
        hasPermission = hasPermission,
        scanning = scanning,
        notesReady = GlobalAppSettings.isBooxNotesReady,
        noteCount = noteCount,
        calendarState = calendar?.state,
        ocrOn = settings.ocrSettings.enabled,
        aiOn = settings.aiEnabled,
        hasKey = com.boox.day.security.UserOpenRouterKey.hasKey,
        onRequestAccess = onRequestAccess,
        onCheckNow = onCheckNow,
        onOpenCalendarAccounts = onOpenCalendarAccounts,
        onTurnOnReading = onTurnOnReading,
        onSeeNotes = onSeeNotes
    )
}

@Composable
internal fun BooxNotesSetupContent(
    hasPermission: Boolean,
    scanning: Boolean,
    notesReady: Boolean,
    noteCount: Int?,
    calendarState: SmartLinkPreflightState?,
    ocrOn: Boolean,
    aiOn: Boolean,
    hasKey: Boolean,
    onRequestAccess: () -> Unit,
    onCheckNow: () -> Unit,
    onOpenCalendarAccounts: () -> Unit,
    onTurnOnReading: () -> Unit,
    onSeeNotes: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingMedium)) {
        SetupPlaceStep(number = 1, done = hasPermission, title = uiText(R.string.dialog_let_booxday_see_your_notes)) {
            if (hasPermission) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
                ) {
                    SetupStepText(
                        text = when {
                            scanning -> uiText(R.string.dialog_checking_for_notes)
                            noteCount == null -> ""
                            !notesReady -> uiText(R.string.dialog_ready_tap_check_now_to_load_your_notes)
                            else -> uiText(R.string.label_found_2, plural(noteCount, uiText(R.string.label_note_2)))
                        },
                        modifier = Modifier.weight(1f)
                    )
                    EinkSecondaryButton(text = uiText(R.string.label_check_now), onClick = onCheckNow, enabled = !scanning)
                }
            } else {
                SetupStepText(
                    if (BooxNotesAccess.usesRuntimePermission) {
                        uiText(R.string.dialog_booxday_reads_your_boox_notes_from_the_tablet)
                    } else {
                        uiText(R.string.dialog_booxday_reads_your_boox_notes_from_the_tablet_2)
                    }
                )
                ActionButton(
                    text = if (BooxNotesAccess.usesRuntimePermission) uiText(R.string.label_allow_access) else uiText(R.string.dialog_open_android_settings),
                    onClick = onRequestAccess,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        val calendarReady = calendarState == SmartLinkPreflightState.READY || calendarState == SmartLinkPreflightState.LOCAL_ONLY_READY
        SetupPlaceStep(number = 2, done = calendarReady, title = uiText(R.string.dialog_connect_a_calendar)) {
            SetupStepText(
                when (calendarState) {
                    null -> ""
                    SmartLinkPreflightState.READY, SmartLinkPreflightState.LOCAL_ONLY_READY ->
                        uiText(R.string.dialog_your_events_are_ready_to_match_new_notes)
                    SmartLinkPreflightState.ACCOUNTS_CONNECTED_BUT_NO_SYNCED_EVENTS -> uiText(R.string.dialog_your_account_is_connected_but_no_events_have)
                    SmartLinkPreflightState.NO_ELIGIBLE_TIMED_EVENTS -> uiText(R.string.dialog_every_event_is_all_day_notes_are_matched)
                    else -> uiText(R.string.dialog_notes_are_matched_to_calendar_events_you_can)
                }
            )
            if (calendarState != null && !calendarReady) {
                EinkSecondaryButton(
                    text = uiText(R.string.dialog_open_calendar_accounts),
                    onClick = onOpenCalendarAccounts,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        SetupPlaceStep(number = 3, done = ocrOn, title = uiText(R.string.dialog_read_my_handwriting_optional)) {
            SetupStepText(
                when {
                    ocrOn && !aiOn -> uiText(R.string.dialog_on_paused_ai_features_is_off)
                    ocrOn && !hasKey -> uiText(R.string.dialog_on_waiting_for_a_key)
                    ocrOn -> uiText(R.string.dialog_on_pages_are_read_while_the_tablet_is)
                    else -> uiText(R.string.dialog_search_the_words_in_your_notes_and_get)
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Button.spacing)
            ) {
                EinkSecondaryButton(
                    text = uiText(R.string.label_details),
                    onClick = { BooxNotesPlaces.settingsPage = BooxNotesPlaces.SettingsPage.HANDWRITING },
                    modifier = Modifier.weight(1f)
                )
                if (!ocrOn) {
                    EinkSecondaryButton(
                        text = uiText(R.string.label_turn_on),
                        onClick = { com.boox.day.ui.AiKeyGate.withKey(onTurnOnReading) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        ActionButton(
            text = uiText(R.string.dialog_see_my_notes),
            onClick = onSeeNotes,
            enabled = hasPermission,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SetupPlaceStep(
    number: Int,
    done: Boolean,
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .padding(EInkTheme.Global.paddingMedium),
        verticalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(if (done) EInkTheme.Colors.primary else EInkTheme.Colors.background, CircleShape)
                    .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                if (done) {
                    Icon(Icons.Default.Check, contentDescription = uiText(R.string.label_done), tint = EInkTheme.Colors.background, modifier = Modifier.size(20.dp))
                } else {
                    Text(text = "$number", fontSize = EInkTheme.Typography.bodyMedium, fontWeight = FontWeight.Bold, color = EInkTheme.Colors.primary)
                }
            }
            Text(
                text = title,
                fontSize = EInkTheme.Typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                color = EInkTheme.Colors.primary
            )
        }
        content()
    }
}

@Composable
private fun SetupStepText(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = EInkTheme.Typography.bodyMedium,
        color = EInkTheme.Colors.primary,
        modifier = modifier
    )
}

/**
 * OCR Settings section for full-text search indexing.
 * Pages are read by AI on the user's own OpenRouter key (Oct 2026; was Cloud Vision).
 */
@Composable
internal fun OcrSettingsSection(
    onIndexNow: (() -> Unit)? = null,
    onClearIndex: (() -> Unit)? = null,
    onOcrSettingsChanged: ((OcrSettings) -> Unit)? = null,  // Callback to persist OCR settings changes
    processingState: UnifiedOcrIdleProcessor.ProcessingState? = null,
    ocrRepository: UnifiedOcrRepository? = null,
    indexingControlsEnabled: Boolean = true,
    hasBooxAccess: Boolean = true,
    isStandaloneWithoutOcrKey: Boolean = false
) {
    val localContext = LocalContext.current
    val settings = GlobalAppSettings.current
    val ocrSettings = settings.ocrSettings
    val isProcessing = processingState?.isProcessing == true
    // Why reading is waiting (no internet, OpenRouter down, ...), Oct 2026
    val indexingWaitsFor by IndexingStatus.waitingFor.collectAsState()

    // Confirmation dialog state
    var showClearIndexConfirmation by remember { mutableStateOf(false) }

    // OCR stats loading
    var ocrStats by remember { mutableStateOf<UnifiedOcrStatistics?>(null) }

    // Pages read by AI on the user's OpenRouter key this month (Oct 2026)
    var aiReadsUsed by remember { mutableStateOf(0) }

    // Load stats when OCR is enabled and repository is available
    LaunchedEffect(ocrSettings.enabled, isProcessing) {
        if (ocrSettings.enabled && ocrRepository != null) {
            do {
                val loadedStats = withContext(Dispatchers.IO) {
                    ocrRepository.getStatistics()
                }

                val quotaManager = OcrQuotaManager(localContext)
                ocrStats = loadedStats
                aiReadsUsed = quotaManager.getAiReadsThisMonth()

                if (isProcessing) {
                    delay(2_000L)
                }
            } while (isProcessing)
        } else {
            ocrStats = null
        }
    }

    Text(
        text = uiText(R.string.dialog_booxday_reads_your_handwritten_pages_with_ai_so),
        fontSize = EInkTheme.Preferences.explanationFontSize,
        color = EInkTheme.Colors.darkGray
    )

    Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

    // No OpenRouter key: indexing waits for one
    if (isStandaloneWithoutOcrKey) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            backgroundColor = EInkTheme.Colors.offWhite,
            border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.darkGray),
            elevation = 0.dp,
            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
        ) {
            Column(
                modifier = Modifier.padding(EInkTheme.Global.paddingMedium)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = uiText(R.string.label_ocr_unavailable),
                        modifier = Modifier.size(20.dp),
                        tint = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.dialog_openrouter_key_needed),
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
                Text(
                    text = uiText(R.string.dialog_pages_are_read_by_ai_on_your_own),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.gray
                )
            }
        }
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
    }

    // FIX 4: Visual indicator for incomplete setup
    // Show warning when indexing is disabled (safety net for edge cases)
    if (!ocrSettings.enabled) {
        val warningText = if (hasBooxAccess) {
            uiText(R.string.dialog_turn_this_on_to_search_your_memos_tasks)
        } else {
            uiText(R.string.dialog_turn_this_on_to_search_your_memos_and)
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            backgroundColor = EInkTheme.Colors.background,
            border = BorderStroke(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary),
            elevation = 0.dp,
            shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
        ) {
            Row(
                modifier = Modifier.padding(EInkTheme.Global.paddingMedium),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacingSmall)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = uiText(R.string.label_setup_incomplete),
                    modifier = Modifier.size(20.dp),
                    tint = EInkTheme.Colors.primary
                )
                Text(
                    text = warningText,
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.primary
                )
            }
        }
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
    }

    // OCR Enable toggle
    SettingCard(
        title = uiText(R.string.dialog_read_my_handwriting),
        description = if (isStandaloneWithoutOcrKey) {
            uiText(R.string.dialog_reads_pages_with_ai_on_your_openrouter_key)
        } else {
            uiText(R.string.dialog_reads_notes_memos_and_tasks_while_the_tablet)
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = when {
                    // Oct 2026: AI Features off pauses page reading (UnifiedOcrPipeline.aiReadWaitReason)
                    ocrSettings.enabled && !GlobalAppSettings.current.aiEnabled -> uiText(R.string.dialog_on_paused_ai_features_is_off_2)
                    isStandaloneWithoutOcrKey && ocrSettings.enabled -> uiText(R.string.dialog_on_waiting_for_a_key_2)
                    isStandaloneWithoutOcrKey -> uiText(R.string.dialog_off_needs_a_key)
                    ocrSettings.enabled -> uiText(R.string.label_on_4)
                    else -> uiText(R.string.label_off_2)
                },
                fontSize = EInkTheme.Typography.bodyMedium,
                color = EInkTheme.Colors.darkGray
            )
            EInkToggle(
                checked = ocrSettings.enabled,
                onCheckedChange = { enabled ->
                    val newOcrSettings = ocrSettings.copy(enabled = enabled)
                    GlobalAppSettings.update(settings.copy(ocrSettings = newOcrSettings))
                    onOcrSettingsChanged?.invoke(newOcrSettings)  // Persist the change
                },
                enabled = indexingControlsEnabled
            )
        }
    }

    if (ocrSettings.enabled && ocrStats == null && ocrRepository != null) {
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.Colors.offWhite, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = uiText(R.string.label_loading_stats),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.gray
            )
        }
    }

    // OCR Stats display (when enabled, has access, and stats available)
    val loadedOcrStats = ocrStats
    if (ocrSettings.enabled && loadedOcrStats != null) {
        Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(EInkTheme.Colors.offWhite, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            // Pages indexed per source
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                // Monthly Notes pages
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = uiText(R.string.label_notes_2),
                        modifier = Modifier.size(20.dp),
                        tint = EInkTheme.Colors.darkGray
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${loadedOcrStats.booxNotesScanned}",
                        fontSize = EInkTheme.Preferences.cardTitleFontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.dialog_note_pages_read),
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                // Monthly Memos pages
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = uiText(R.string.label_memos_2),
                        modifier = Modifier.size(20.dp),
                        tint = EInkTheme.Colors.darkGray
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${loadedOcrStats.memosScanned}",
                        fontSize = EInkTheme.Preferences.cardTitleFontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.dialog_memo_pages_read),
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                // Monthly Tasks pages
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.CheckBox,
                        contentDescription = uiText(R.string.label_tasks_2),
                        modifier = Modifier.size(20.dp),
                        tint = EInkTheme.Colors.darkGray
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${loadedOcrStats.tasksScanned}",
                        fontSize = EInkTheme.Preferences.cardTitleFontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.dialog_task_pages_read),
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
            }

            // Totals: indexed, queued, failed
            Spacer(modifier = Modifier.height(8.dp))
            Divider(color = EInkTheme.Colors.dividerHairline, thickness = 1.dp)
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "${loadedOcrStats.totalIndexed}",
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.label_pages_read),
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "${loadedOcrStats.totalPending}",
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.label_waiting),
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "${loadedOcrStats.totalFailed}",
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = uiText(R.string.label_failed),
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
            }

            // AI page reads on the user's OpenRouter credit (Oct 2026): about $0.0005 a page
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = uiText(R.string.dialog_ai_page_reads_this_month_of, aiReadsUsed, OcrQuotaManager.MONTHLY_AI_READ_LIMIT) +
                    uiText(R.string.label_about_3) + String.format(java.util.Locale.US, "%.2f", aiReadsUsed * 0.0005) +
                    uiText(R.string.dialog_of_your_openrouter_credit),
                fontSize = EInkTheme.Preferences.explanationFontSize,
                color = EInkTheme.Colors.darkGray
            )
        }
    }

    // Index Now and Clear Index buttons (only when OCR is enabled AND user has access)
    if (ocrSettings.enabled) {
        Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Index Now button
            if (onIndexNow != null) {
                EinkSecondaryButton(
                    text = if (isProcessing) uiText(R.string.label_reading_2) else uiText(R.string.label_read_now),
                    onClick = { if (!isProcessing) onIndexNow() },
                    enabled = !isProcessing && indexingControlsEnabled,
                    modifier = Modifier.weight(1f)
                )
            }

            // Clear Index button (asks first)
            if (onClearIndex != null) {
                EinkSecondaryButton(
                    text = uiText(R.string.dialog_clear_read_text),
                    onClick = { if (!isProcessing) showClearIndexConfirmation = true },
                    enabled = !isProcessing && indexingControlsEnabled,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // Status message
    Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = Icons.Default.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = EInkTheme.Colors.primary
        )
        Text(
            text = when {
                isProcessing -> {
                    // processingState is guaranteed non-null when isProcessing is true
                    val source = processingState!!.currentSource ?: uiText(R.string.label_processing_2)
                    uiText(R.string.label_page_4, source, processingState.currentPage, processingState.totalPages)
                }
                ocrStats != null && ocrStats!!.totalPending == 0 && ocrStats!!.totalIndexed > 0 -> {
                    // Index is complete - show friendly message
                    uiText(R.string.dialog_all_pages_read_new_pages_are_read_while)
                }
                indexingWaitsFor != null && ocrStats != null && ocrStats!!.totalPending > 0 -> {
                    // Pages wait for internet, OpenRouter, a key or credit (Oct 2026)
                    uiText(R.string.dialog_waiting_items_will_be_read_later, indexingWaitsFor!!.shortText, ocrStats!!.totalPending)
                }
                ocrStats != null && ocrStats!!.totalPending > 0 -> {
                    // Items pending
                    uiText(R.string.dialog_items_waiting_read_while_the_tablet_is_idle, ocrStats!!.totalPending)
                }
                else -> uiText(R.string.dialog_pages_are_read_while_the_tablet_is_idle)
            },
            fontSize = EInkTheme.Preferences.infoLabelFontSize,
            color = EInkTheme.Colors.gray
        )
    }

    // Clear Index confirmation popup
    if (showClearIndexConfirmation && onClearIndex != null) {
        ClearIndexConfirmationPopup(
            onDismiss = { showClearIndexConfirmation = false },
            onConfirm = {
                showClearIndexConfirmation = false
                onClearIndex()
            }
        )
    }
}

/**
 * Confirmation popup for clearing the search index.
 * Explains what will be lost in user-friendly terms.
 */
@Composable
private fun ClearIndexConfirmationPopup(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.85f)
                    .background(EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
                    .padding(EInkTheme.Global.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    tint = EInkTheme.Colors.primary
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = uiText(R.string.dialog_clear_read_text_2),
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                Text(
                    text = uiText(R.string.dialog_this_removes_what_booxday_has_read_from_your) +
                            uiText(R.string.dialog_recognized_text_from_your_handwriting_n) +
                            uiText(R.string.dialog_discovered_keywords_and_topics_n) +
                            uiText(R.string.dialog_smart_summaries_and_insights),
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = uiText(R.string.dialog_your_notes_and_drawings_are_safe_only_the),
                    fontSize = EInkTheme.Preferences.explanationFontSize,
                    color = EInkTheme.Colors.darkGray,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingLarge))

                // Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.spacing)
                ) {
                    EinkSecondaryButton(text = uiText(R.string.label_cancel), onClick = onDismiss, modifier = Modifier.weight(1f))
                    // The confirmation's only action, so it may sit on the right (DIALOG_RULEBOOK rule 5)
                    ActionButton(text = uiText(R.string.dialog_clear_read_text), onClick = onConfirm, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}


