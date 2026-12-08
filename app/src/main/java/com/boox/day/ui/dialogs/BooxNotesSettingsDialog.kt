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
                            text = "BOOX Notes & Search",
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
                                text = "Close",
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
                                text = "Boox Notes",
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
                                text = "Handwriting Search",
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
        SetupPlaceStep(number = 1, done = hasPermission, title = "Let BooxDay see your notes") {
            if (hasPermission) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(EInkTheme.Global.paddingSmall)
                ) {
                    SetupStepText(
                        text = when {
                            scanning -> "Checking for notes…"
                            noteCount == null -> ""
                            !notesReady -> "Ready. Tap Check Now to load your notes."
                            else -> "${plural(noteCount, "note")} found."
                        },
                        modifier = Modifier.weight(1f)
                    )
                    EinkSecondaryButton(text = "Check Now", onClick = onCheckNow, enabled = !scanning)
                }
            } else {
                SetupStepText(
                    if (BooxNotesAccess.usesRuntimePermission) {
                        "BooxDay reads your Boox notes from the tablet's storage, so they show on the days you wrote them. Allow storage access when Android asks."
                    } else {
                        "BooxDay reads your Boox notes from the tablet's storage, so they show on the days you wrote them. On the next screen, turn on Allow access to manage all files, then come back."
                    }
                )
                ActionButton(
                    text = if (BooxNotesAccess.usesRuntimePermission) "Allow Access" else "Open Android Settings",
                    onClick = onRequestAccess,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        val calendarReady = calendarState == SmartLinkPreflightState.READY || calendarState == SmartLinkPreflightState.LOCAL_ONLY_READY
        SetupPlaceStep(number = 2, done = calendarReady, title = "Connect a calendar") {
            SetupStepText(
                when (calendarState) {
                    null -> ""
                    SmartLinkPreflightState.READY, SmartLinkPreflightState.LOCAL_ONLY_READY ->
                        "Your events are ready to match. New notes may link themselves when the match is strong."
                    SmartLinkPreflightState.ACCOUNTS_CONNECTED_BUT_NO_SYNCED_EVENTS -> "Your account is connected, but no events have synced yet."
                    SmartLinkPreflightState.NO_ELIGIBLE_TIMED_EVENTS -> "Every event is all-day. Notes are matched to events with a start time."
                    else -> "Notes are matched to calendar events. You can still read your notes without one."
                }
            )
            if (calendarState != null && !calendarReady) {
                EinkSecondaryButton(
                    text = "Open Calendar Accounts",
                    onClick = onOpenCalendarAccounts,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        SetupPlaceStep(number = 3, done = ocrOn, title = "Read my handwriting (optional)") {
            SetupStepText(
                when {
                    ocrOn && !aiOn -> "On, paused: AI Features is off."
                    ocrOn && !hasKey -> "On, waiting for a key."
                    ocrOn -> "On. Pages are read while the tablet is idle."
                    else -> "Search the words in your notes and get better suggestions. Pages are read by AI on your OpenRouter account."
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(EInkTheme.Button.spacing)
            ) {
                EinkSecondaryButton(
                    text = "Details",
                    onClick = { BooxNotesPlaces.settingsPage = BooxNotesPlaces.SettingsPage.HANDWRITING },
                    modifier = Modifier.weight(1f)
                )
                if (!ocrOn) {
                    EinkSecondaryButton(
                        text = "Turn On…",
                        onClick = { com.boox.day.ui.AiKeyGate.withKey(onTurnOnReading) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        ActionButton(
            text = "See My Notes",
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
                    Icon(Icons.Default.Check, contentDescription = "Done", tint = EInkTheme.Colors.background, modifier = Modifier.size(20.dp))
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
        text = "BooxDay reads your handwritten pages with AI, so you can search them and notes can be matched to events by what they say.",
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
                        contentDescription = "OCR unavailable",
                        modifier = Modifier.size(20.dp),
                        tint = EInkTheme.Colors.darkGray
                    )
                    Text(
                        text = "OpenRouter Key Needed",
                        fontSize = EInkTheme.Typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = EInkTheme.Colors.darkGray
                    )
                }
                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingSmall))
                Text(
                    text = "Pages are read by AI on your own OpenRouter key. Add one in AI Settings to read new pages. Pages already read stay searchable, and suggestions still work.",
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
            "Turn this on to search your memos, tasks and Boox Notes."
        } else {
            "Turn this on to search your memos and tasks. Boox Notes pages are included once file access is allowed."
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
                    contentDescription = "Setup incomplete",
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
        title = "Read my handwriting",
        description = if (isStandaloneWithoutOcrKey) {
            "Reads pages with AI on your OpenRouter key, while AI Features is on: add a key in AI Settings"
        } else {
            "Reads notes, memos and tasks while the tablet is idle"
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
                    ocrSettings.enabled && !GlobalAppSettings.current.aiEnabled -> "On, paused: AI Features is off"
                    isStandaloneWithoutOcrKey && ocrSettings.enabled -> "On, waiting for a key"
                    isStandaloneWithoutOcrKey -> "Off, needs a key"
                    ocrSettings.enabled -> "On"
                    else -> "Off"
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
                text = "Loading stats...",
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
                        contentDescription = "Notes",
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
                        text = "Note pages read",
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                // Monthly Memos pages
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Memos",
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
                        text = "Memo pages read",
                        fontSize = EInkTheme.Preferences.subLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }

                // Monthly Tasks pages
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Default.CheckBox,
                        contentDescription = "Tasks",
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
                        text = "Task pages read",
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
                        text = "Pages read",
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
                        text = "Waiting",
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
                        text = "Failed",
                        fontSize = EInkTheme.Preferences.infoLabelFontSize,
                        color = EInkTheme.Colors.gray
                    )
                }
            }

            // AI page reads on the user's OpenRouter credit (Oct 2026): about $0.0005 a page
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "AI page reads this month: $aiReadsUsed of ${OcrQuotaManager.MONTHLY_AI_READ_LIMIT}, " +
                    "about \$" + String.format(java.util.Locale.US, "%.2f", aiReadsUsed * 0.0005) +
                    " of your OpenRouter credit",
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
                    text = if (isProcessing) "Reading…" else "Read Now",
                    onClick = { if (!isProcessing) onIndexNow() },
                    enabled = !isProcessing && indexingControlsEnabled,
                    modifier = Modifier.weight(1f)
                )
            }

            // Clear Index button (asks first)
            if (onClearIndex != null) {
                EinkSecondaryButton(
                    text = "Clear Read Text",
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
                    val source = processingState!!.currentSource ?: "Processing"
                    "$source • Page ${processingState.currentPage}/${processingState.totalPages}"
                }
                ocrStats != null && ocrStats!!.totalPending == 0 && ocrStats!!.totalIndexed > 0 -> {
                    // Index is complete - show friendly message
                    "All pages read • New pages are read while the tablet is idle"
                }
                indexingWaitsFor != null && ocrStats != null && ocrStats!!.totalPending > 0 -> {
                    // Pages wait for internet, OpenRouter, a key or credit (Oct 2026)
                    "Waiting: ${indexingWaitsFor!!.shortText} • ${ocrStats!!.totalPending} items will be read later"
                }
                ocrStats != null && ocrStats!!.totalPending > 0 -> {
                    // Items pending
                    "${ocrStats!!.totalPending} items waiting • Read while the tablet is idle"
                }
                else -> "Pages are read while the tablet is idle"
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
                    text = "Clear Read Text?",
                    fontSize = EInkTheme.Typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.spacingLarge))

                Text(
                    text = "This removes what BooxDay has read from your handwritten pages:\n\n" +
                            "• Recognized text from your handwriting\n" +
                            "• Discovered keywords and topics\n" +
                            "• Smart summaries and insights",
                    fontSize = EInkTheme.Typography.bodyMedium,
                    color = EInkTheme.Colors.primary,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(EInkTheme.Global.paddingMedium))

                Text(
                    text = "Your notes and drawings are safe. Only the read text is cleared, and you can read the pages again with Read Now.",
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
                    EinkSecondaryButton(text = "Cancel", onClick = onDismiss, modifier = Modifier.weight(1f))
                    // The confirmation's only action, so it may sit on the right (DIALOG_RULEBOOK rule 5)
                    ActionButton(text = "Clear Read Text", onClick = onConfirm, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}


