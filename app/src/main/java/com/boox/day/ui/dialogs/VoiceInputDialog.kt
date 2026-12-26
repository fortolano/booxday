package com.boox.day.ui.dialogs

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.permissions.AskState
import com.boox.day.ui.permissions.rememberPermissionAsk
import android.Manifest
import android.content.pm.PackageManager
import com.boox.day.diagnostics.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import com.boox.day.ui.noRippleClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import com.boox.day.ai.MarkdownToSpansConverter
import com.boox.day.ai.VoiceTextParser
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.datastore.VoiceTextMode
import com.boox.day.speech.AudioRecorder
import com.boox.day.speech.StartResult
import com.boox.day.speech.TranscriptionResult
import com.boox.day.speech.TranscriptionService
import com.boox.day.speech.TranscriptionSource
import com.boox.day.speech.TranscriptionState
import com.boox.day.speech.VoiceInputState
import com.boox.day.ui.components.EinkLoadingDotsInline
import com.boox.day.ui.components.EinkSecondaryButton
import com.boox.day.ui.components.RotatingFunMessage
import com.boox.day.ui.components.WaveformCanvas
import com.boox.day.ui.messages.AiFeedbackMessages
import com.boox.day.ui.theme.EInkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Voice Input Dialog - Voice-to-text for memos and notes.
 *
 * This dialog provides AI-powered voice-to-text using the unified TranscriptionService:
 *
 * 1. TranscriptionService handles voice-to-text:
 *    - SpeechRecognizer (free, unlimited) when Google Search app is installed
 *    - Gemini 2.0 Flash Lite (daily limit per voice feature) as fallback
 * 2. Shows animated waveform while recording
 * 3. Smart silence detection auto-triggers processing
 * 4. TextFormattingService enhances formatting (punctuation, structure, grammar)
 * 5. Returns both plain text and Markdown-formatted text with spans
 *
 * The result includes:
 * - plainText: Clean text for searchability
 * - markdownText: Formatted text with headers, lists, emphasis
 * - spans: RichTextSpan JSON for canvas rendering
 */
@Composable
fun VoiceInputDialog(
    onTextReceived: (String) -> Unit,
    onFormattedTextReceived: ((plainText: String, markdownText: String, spansJson: String) -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Permission handling
    // Oct 2026: asks Android, or opens Android settings once Android stopped asking (the button did
    // nothing then); checked again when the app comes back
    val micAsk = rememberPermissionAsk(Manifest.permission.RECORD_AUDIO)
    val hasPermission = micAsk.granted

    // ═══════════════════════════════════════════════════════════════════════════
    // TRANSCRIPTION SERVICE (THE unified voice-to-text service)
    // ═══════════════════════════════════════════════════════════════════════════

    val audioRecorder = remember { AudioRecorder(context) }
    val transcriptionService = remember { TranscriptionService(context, audioRecorder) }

    // TranscriptionService state
    val transcriptionState by transcriptionService.state.collectAsState()
    val activeSource by transcriptionService.activeSource.collectAsState()

    // AudioRecorder state (for waveform visualization in Gemini mode)
    val recorderState by audioRecorder.state.collectAsState()
    val rmsLevel by audioRecorder.rmsLevel.collectAsState()

    // SpeechRecognizer state (for waveform visualization in SpeechRecognizer mode)
    val speechRecognizerState by transcriptionService.speechRecognizerState.collectAsState()
    val speechRecognizerRmsLevel by transcriptionService.speechRecognizerRmsLevel.collectAsState()

    // Effective state based on active source (use correct service's state)
    val effectiveRmsLevel = when (activeSource) {
        TranscriptionSource.SPEECH_RECOGNIZER -> speechRecognizerRmsLevel
        else -> rmsLevel
    }

    // DEBUG: Log state changes during recomposition
    LaunchedEffect(recorderState, activeSource, rmsLevel) {
        Log.d("VoiceInputDialog", "████ UI STATE CHANGE: recorderState=$recorderState, activeSource=$activeSource, rmsLevel=$rmsLevel")
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // DIALOG STATES
    // ═══════════════════════════════════════════════════════════════════════════

    var showSettingsDialog by remember { mutableStateOf(false) }

    // AI processing state
    var isAiProcessing by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var processingMessage by remember { mutableStateOf("") }

    // Status message - use correct state based on activeSource (technical message only)
    val statusMessage = when {
        !hasPermission -> if (micAsk.state == AskState.OPEN_SETTINGS) uiText(R.string.dialog_microphone_is_off_for_booxday_tap_to_open) else uiText(R.string.dialog_tap_to_grant_microphone_permission)
        isAiProcessing -> processingMessage.ifEmpty { uiText(R.string.label_processing) }
        aiError != null -> aiError!!
        transcriptionState == TranscriptionState.PROCESSING -> uiText(R.string.label_processing_transcription_2)
        activeSource == TranscriptionSource.SPEECH_RECOGNIZER -> when (speechRecognizerState) {
            VoiceInputState.Idle -> uiText(R.string.writing_getting_microphone_ready)
            VoiceInputState.Listening -> uiText(R.string.dialog_listening_speak_now)
            VoiceInputState.Speaking -> uiText(R.string.dialog_hearing_you_clearly)
            VoiceInputState.SilenceDetected -> uiText(R.string.label_finishing_up)
            VoiceInputState.Processing -> uiText(R.string.label_processing)
            VoiceInputState.Paused -> uiText(R.string.label_paused_2)
            VoiceInputState.AutoComplete -> uiText(R.string.label_almost_done)
            is VoiceInputState.Error -> (speechRecognizerState as VoiceInputState.Error).message
        }
        else -> when (recorderState) {
            is AudioRecorder.State.Idle -> uiText(R.string.writing_getting_microphone_ready)
            is AudioRecorder.State.Recording -> uiText(R.string.dialog_listening_speak_now)
            is AudioRecorder.State.Speaking -> uiText(R.string.dialog_hearing_you_clearly)
            is AudioRecorder.State.SilenceDetected -> uiText(R.string.label_finishing_up)
            is AudioRecorder.State.Processing -> uiText(R.string.label_preparing_audio)
            is AudioRecorder.State.Error -> (recorderState as AudioRecorder.State.Error).message
        }
    }

    // Effective recording state based on active source (for button states)
    val isEffectivelyRecording = when (activeSource) {
        TranscriptionSource.SPEECH_RECOGNIZER ->
            speechRecognizerState is VoiceInputState.Listening ||
            speechRecognizerState is VoiceInputState.Speaking ||
            speechRecognizerState is VoiceInputState.SilenceDetected
        else ->
            recorderState is AudioRecorder.State.Recording ||
            recorderState is AudioRecorder.State.Speaking ||
            recorderState is AudioRecorder.State.SilenceDetected
    }

    val isEffectivelyPaused = when (activeSource) {
        TranscriptionSource.SPEECH_RECOGNIZER ->
            speechRecognizerState is VoiceInputState.Paused ||
            (speechRecognizerState is VoiceInputState.Idle && !isAiProcessing)
        else ->
            recorderState is AudioRecorder.State.Idle && !isAiProcessing
    }

    val hasEffectiveError = when (activeSource) {
        TranscriptionSource.SPEECH_RECOGNIZER ->
            aiError != null || speechRecognizerState is VoiceInputState.Error
        else ->
            aiError != null || recorderState is AudioRecorder.State.Error
    }

    val isEffectivelyProcessing = when (activeSource) {
        TranscriptionSource.SPEECH_RECOGNIZER ->
            isAiProcessing || speechRecognizerState is VoiceInputState.Processing
        else ->
            isAiProcessing || recorderState is AudioRecorder.State.Processing
    }

    // Show fun messages during AI processing OR transcription processing
    val showFunMessage = isAiProcessing || transcriptionState == TranscriptionState.PROCESSING

    // ═══════════════════════════════════════════════════════════════════════════
    // TRANSCRIPTION CONTROL
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * Start transcription using TranscriptionService.
     * Handles all StartResult cases (Started, NeedsConfiguration, NeedsApiKey).
     */
    fun startRecording() {
        Log.d("VoiceInputDialog", "████ startRecording() called")
        scope.launch {
            Log.d("VoiceInputDialog", "████ Inside coroutine, about to call transcriptionService.startTranscribing()")
            aiError = null
            when (val result = transcriptionService.startTranscribing()) {
                StartResult.Started -> {
                    Log.d("VoiceInputDialog", "████ startTranscribing() returned StartResult.Started")
                    // Recording in progress - UI shows waveform
                }
                StartResult.NeedsConfiguration -> {
                    Log.d("VoiceInputDialog", "████ startTranscribing() returned StartResult.NeedsConfiguration")
                    showSettingsDialog = true
                }
                StartResult.NeedsApiKey -> {
                    // AI voice mode needs the user's OpenRouter key: the key popup is open instead
                    onDismiss()
                }
                is StartResult.RecordingFailed -> {
                    aiError = result.message
                }
            }
            Log.d("VoiceInputDialog", "████ After startTranscribing(), activeSource=${activeSource}, recorderState=${recorderState}")
        }
    }

    /**
     * Stop transcription and process the result.
     * Handles all TranscriptionResult cases.
     *
     * @param preCapturedAudio Optional pre-captured audio from auto-complete callback.
     *                         Pass this to avoid double-consumption of audio buffer.
     */
    fun onComplete(preCapturedAudio: String? = null) {
        scope.launch {
            isAiProcessing = true
            aiError = null
            processingMessage = uiText(R.string.dialog_formatting_your_text)

            when (val result = transcriptionService.stopAndGetResult(preCapturedAudio)) {
                is TranscriptionResult.Success -> {
                    // Format the transcribed text
                    val parsed = VoiceTextParser.formatTranscribedText(result.text)

                    if (parsed.success) {
                        processingMessage = uiText(R.string.dialog_converting_to_rich_text)

                        // Convert Markdown to spans
                        val conversionResult = MarkdownToSpansConverter.convert(parsed.markdownText)

                        isAiProcessing = false

                        // Call the appropriate callback
                        if (onFormattedTextReceived != null) {
                            onFormattedTextReceived(
                                conversionResult.plainText,
                                parsed.markdownText,
                                conversionResult.spansAsJson()
                            )
                        } else {
                            // Fallback to plain text callback
                            onTextReceived(conversionResult.plainText)
                        }
                        onDismiss()
                    } else {
                        isAiProcessing = false
                        aiError = parsed.errorMessage ?: uiText(R.string.dialog_could_not_process_audio)
                    }
                }

                is TranscriptionResult.Error -> {
                    isAiProcessing = false
                    aiError = result.message
                }
            }
        }
    }

    // Set up UNIFIED auto-complete callback (works for both SpeechRecognizer and Gemini modes)
    LaunchedEffect(Unit) {
        Log.d("VoiceInputDialog", "████ LaunchedEffect(Unit) - Setting up auto-complete listener")
        transcriptionService.setOnAutoCompleteListener { base64 ->
            Log.d("VoiceInputDialog", "████ Auto-complete callback triggered, base64 length=${base64?.length ?: 0}")
            // Auto-complete triggered:
            // - SpeechRecognizer mode: base64 is null (text already in VoiceInputService)
            // - Gemini mode: base64 has the audio data
            onComplete(preCapturedAudio = base64)
        }
    }

    // Cleanup
    DisposableEffect(Unit) {
        onDispose {
            Log.d("VoiceInputDialog", "████ DisposableEffect - releasing transcriptionService")
            transcriptionService.release()  // This clears listeners internally
        }
    }

    // Auto-start recording after dialog opens
    LaunchedEffect(hasPermission) {
        Log.d("VoiceInputDialog", "████ LaunchedEffect(hasPermission=$hasPermission) triggered")
        Log.d("VoiceInputDialog", "████ AudioRecorder.isAvailable=${AudioRecorder.isAvailable(context)}")
        if (hasPermission && AudioRecorder.isAvailable(context)) {
            Log.d("VoiceInputDialog", "████ Conditions met, waiting 500ms before startRecording()")
            delay(500)
            Log.d("VoiceInputDialog", "████ 500ms delay complete, calling startRecording()")
            startRecording()
        } else {
            Log.d("VoiceInputDialog", "████ Conditions NOT met - hasPermission=$hasPermission, isAvailable=${AudioRecorder.isAvailable(context)}")
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // UI
    // ═══════════════════════════════════════════════════════════════════════════

    // Only show main popup when not showing nested dialogs (prevents visual overlap)
    if (!showSettingsDialog) {
        // E-Ink: Use Popup instead of Dialog to avoid system scrim/dimming
        Popup(
        alignment = Alignment.Center,
        onDismissRequest = {
            transcriptionService.cancel()
            onDismiss()
        },
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = false // Don't dismiss on outside click during recording
        )
    ) {
        Box(
            modifier = Modifier
                .width(EInkTheme.PopupOverlay.wideWidth)
                .background(EInkTheme.PopupOverlay.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                .border(EInkTheme.PopupOverlay.borderWidth, EInkTheme.PopupOverlay.borderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(EInkTheme.PopupOverlay.padding),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header
                Text(
                    text = uiText(R.string.writing_voice_to_text),
                    fontSize = EInkTheme.PopupOverlay.titleFontSize,
                    fontWeight = FontWeight.Bold,
                    color = EInkTheme.PopupOverlay.titleColor
                )

                Spacer(Modifier.height(8.dp))

                Text(
                    text = uiText(R.string.dialog_speak_naturally_ai_adds_formatting_automatically),
                    fontSize = EInkTheme.Typography.bodySmall,
                    color = EInkTheme.Colors.gray,
                    textAlign = TextAlign.Center
                )

                Spacer(Modifier.height(24.dp))

                // Main voice input UI with waveform
                // Permission state handled inside via "Tap to Allow Microphone" button
                VoiceRecordingContent(
                    rmsLevel = effectiveRmsLevel,
                    statusMessage = statusMessage,
                    isRecording = isEffectivelyRecording,
                    isPaused = isEffectivelyPaused,
                    isProcessing = isEffectivelyProcessing,
                    hasError = hasEffectiveError,
                    showFunMessage = showFunMessage,
                    hasPermission = hasPermission,
                    voiceInputState = if (activeSource == TranscriptionSource.SPEECH_RECOGNIZER) speechRecognizerState else null,
                    recorderState = if (activeSource != TranscriptionSource.SPEECH_RECOGNIZER) recorderState else null,
                    onRequestPermission = {
                        micAsk.request()
                    },
                    onStart = { startRecording() },
                    onPause = { transcriptionService.pause() },
                    onRestart = {
                        aiError = null
                        transcriptionService.cancel()
                        audioRecorder.clearData()
                        startRecording()
                    },
                    onManualDone = { onComplete() }
                )

                Spacer(Modifier.height(24.dp))

                // Cancel button
                EinkSecondaryButton(
                    text = uiText(R.string.label_cancel),
                    onClick = {
                        transcriptionService.cancel()
                        onDismiss()
                    },
                    width = 120.dp
                )
            }
        }
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // NESTED DIALOGS
    // ═══════════════════════════════════════════════════════════════════════════

    if (showSettingsDialog) {
        val settings = GlobalAppSettings.current
        VoiceSettingsDialog(
            hasGoogleSearchApp = transcriptionService.isSpeechRecognitionAvailable(),
            currentMode = settings.voiceTextMode,
            onSelectMode = { mode ->
                GlobalAppSettings.update(settings.copy(voiceTextMode = mode))
                showSettingsDialog = false
                // Retry after configuration
                startRecording()
            },
            onInstallGoogleSearch = {
                // User went to Play Store - keep dialog open
            },
            onDismiss = {
                showSettingsDialog = false
                // Can't proceed without config - dismiss main dialog
                onDismiss()
            }
        )
    }

}

@Composable
private fun NotAvailableContent() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Warning,
            contentDescription = uiText(R.string.label_warning),
            modifier = Modifier.size(48.dp),
            tint = EInkTheme.Colors.gray
        )

        Text(
            text = uiText(R.string.writing_speech_recognition_is_not_available_on_this_device),
            fontSize = EInkTheme.Typography.bodyMedium,
            color = EInkTheme.Colors.gray,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * Main voice recording UI with waveform visualization.
 * Styled to match VoiceToTaskDialog (EInkTheme).
 *
 * This composable now supports both SpeechRecognizer (VoiceInputState) and
 * AudioRecorder (AudioRecorder.State) modes. The caller passes the effective
 * state values pre-computed based on which transcription source is active.
 */
@Composable
private fun VoiceRecordingContent(
    rmsLevel: Float,
    statusMessage: String,
    isRecording: Boolean,
    isPaused: Boolean,
    isProcessing: Boolean,
    hasError: Boolean,
    showFunMessage: Boolean,
    hasPermission: Boolean,
    voiceInputState: VoiceInputState?,  // Non-null when using SpeechRecognizer
    recorderState: AudioRecorder.State?, // Non-null when using AudioRecorder/Gemini
    onRequestPermission: () -> Unit,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onRestart: () -> Unit,
    onManualDone: () -> Unit
) {
    // DEBUG: Log every recomposition of VoiceRecordingContent
    LaunchedEffect(rmsLevel, recorderState, isRecording, showFunMessage) {
        Log.d("VoiceRecordingContent", "████ RECOMPOSE: rmsLevel=$rmsLevel, recorderState=$recorderState, isRecording=$isRecording, showFunMessage=$showFunMessage")
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Waveform visualization (matches Voice to Task)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(EInkTheme.Colors.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.gray, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                .padding(8.dp),
            contentAlignment = Alignment.Center
        ) {
            // Map state to VoiceInputState for WaveformCanvas
            // Use VoiceInputState directly if available, otherwise map from AudioRecorder.State
            val mappedState = if (voiceInputState != null) {
                // SpeechRecognizer mode - use state directly
                voiceInputState
            } else {
                // AudioRecorder/Gemini mode - map to VoiceInputState
                when {
                    isProcessing -> VoiceInputState.Processing
                    recorderState is AudioRecorder.State.Speaking -> VoiceInputState.Speaking
                    recorderState is AudioRecorder.State.Recording -> VoiceInputState.Listening
                    recorderState is AudioRecorder.State.SilenceDetected -> VoiceInputState.SilenceDetected
                    recorderState is AudioRecorder.State.Error -> VoiceInputState.Error(
                        (recorderState as AudioRecorder.State.Error).message
                    )
                    else -> VoiceInputState.Idle
                }
            }

            // DEBUG: Log mapped state
            LaunchedEffect(mappedState) {
                Log.d("VoiceRecordingContent", "████ MAPPED STATE: $mappedState")
            }

            WaveformCanvas(
                rmsLevel = rmsLevel,
                state = mappedState,
                modifier = Modifier.fillMaxSize()
            )
        }

        Spacer(Modifier.height(12.dp))

        // Fun message during processing (shown above technical status)
        if (showFunMessage) {
            RotatingFunMessage(
                messageProvider = { AiFeedbackMessages.getRandomAudioMessage() }
            )
            Spacer(Modifier.height(8.dp))
        }

        // Status indicator (technical message)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Status dot
            Surface(
                modifier = Modifier.size(8.dp),
                shape = CircleShape,
                color = when {
                    hasError -> EInkTheme.Colors.darkGray
                    isProcessing -> EInkTheme.Colors.gray
                    isRecording -> EInkTheme.Colors.primary
                    isPaused -> EInkTheme.Colors.gray
                    else -> EInkTheme.Colors.lightGray
                }
            ) {}

            Text(
                text = statusMessage,
                fontSize = EInkTheme.Typography.bodyLarge,
                color = if (hasError) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray
            )

            if (isProcessing) {
                EinkLoadingDotsInline(color = EInkTheme.Colors.primary)
            }
        }

        Spacer(Modifier.height(20.dp))

        // Control buttons (EInkTheme styled Box buttons)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)
        ) {
            if (!isProcessing) {
                if (!hasPermission) {
                    // Large "Tap to Allow Microphone" button (matches AI Preferences style)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .background(EInkTheme.Colors.darkGray, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .noRippleClickable { onRequestPermission() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                                tint = EInkTheme.Colors.white
                            )
                            Text(
                                uiText(R.string.dialog_tap_to_allow_microphone),
                                color = EInkTheme.Colors.white,
                                fontSize = EInkTheme.Typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                } else if (isRecording) {
                    // Pause button
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height)
                            .background(EInkTheme.Button.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .border(EInkTheme.Button.borderWidth, EInkTheme.Button.borderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .noRippleClickable { onPause() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = EInkTheme.Button.textColor
                            )
                            Text(uiText(R.string.label_pause), color = EInkTheme.Button.textColor, fontSize = EInkTheme.Typography.bodyMedium)
                        }
                    }

                    // Done button (manual completion - unique to Voice to Text)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height)
                            .background(EInkTheme.Button.primaryBackground, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .noRippleClickable { onManualDone() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = EInkTheme.Button.primaryTextColor
                            )
                            Text(uiText(R.string.label_finish), color = EInkTheme.Button.primaryTextColor, fontSize = EInkTheme.Typography.bodyMedium)
                        }
                    }
                } else if (isPaused || hasError) {
                    // Resume/Try Again button
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height)
                            .background(EInkTheme.Button.primaryBackground, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .noRippleClickable { if (hasError) onRestart() else onStart() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = EInkTheme.Button.primaryTextColor
                            )
                            Text(
                                if (hasError) uiText(R.string.label_try_again) else uiText(R.string.label_resume),
                                color = EInkTheme.Button.primaryTextColor,
                                fontSize = EInkTheme.Typography.bodyMedium
                            )
                        }
                    }

                    // Restart button
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(EInkTheme.Button.height)
                            .background(EInkTheme.Button.background, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .border(EInkTheme.Button.borderWidth, EInkTheme.Colors.gray, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                            .noRippleClickable { onRestart() },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = EInkTheme.Button.textColor
                            )
                            Text(uiText(R.string.label_restart), color = EInkTheme.Button.textColor, fontSize = EInkTheme.Typography.bodyMedium)
                        }
                    }
                }
            } else {
                // Processing - disabled button
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(EInkTheme.Button.height)
                        .background(EInkTheme.Button.disabledBackground, RoundedCornerShape(EInkTheme.Global.cornerRadius))
                        .border(EInkTheme.Button.borderWidth, EInkTheme.Button.disabledBorderColor, RoundedCornerShape(EInkTheme.Global.cornerRadius)),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        EinkLoadingDotsInline(color = EInkTheme.Button.disabledTextColor)
                        Text(uiText(R.string.label_processing), color = EInkTheme.Button.disabledTextColor, fontSize = EInkTheme.Typography.bodyMedium)
                    }
                }
            }
        }
    }
}
