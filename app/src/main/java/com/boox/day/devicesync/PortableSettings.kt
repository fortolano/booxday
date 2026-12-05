package com.boox.day.devicesync

import com.boox.day.data.ai.AiPreferences
import com.boox.day.data.datastore.AiModelChoices
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.VoiceTextMode
import com.boox.day.io.ExportChoices
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Strictly portable user-intent subset of [AppSettings] (§5.4).
 *
 * Strictly EXCLUDES hardware/OS/account/geometry fields:
 * `tasksInkCanvasHeight`, `tasksInkTopOffset`, `syncMode`, `defaultSyncEnabled`, `showSyncBadges`,
 * `offlineChangesWarning`, `driveBackupEnabled`, `lastLocalBackupTime`, `showWelcome`,
 * `onboardingDismissedAt`, `setupChecklist`, `lastActiveTab`, `lastStartDayReviewDay`,
 * `taskNotificationsEnabled`, `eventNotificationsEnabled`, `sleepScreenAgendaEnabled`,
 * `sleepScreenContent`, `dailyNotesEnabled`, `tasksFeedEnabled`, `ocrSettings`, `booxNotesEnabled`,
 * `debugMode`, `monochromeMode`, `simpleRendering`, `muPdfRendering`, `neoTools`, `toolbarPosition`,
 * gestures, and `userOpenRouterApiKey`.
 */
@Serializable
data class PortableAppSettings(
    val firstDayOfWeek: AppSettings.FirstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
    val dateFormat: AppSettings.DateFormat = AppSettings.DateFormat.MDY,
    val timeFormat: AppSettings.TimeFormat = AppSettings.TimeFormat.TwelveHour,
    val showWeekNumbers: Boolean = false,
    val startTab: AppSettings.StartTab = AppSettings.StartTab.Memos,
    val defaultNativeTemplate: String = "blank",
    val scribbleToEraseEnabled: Boolean = false,
    val taskCrossOutEnabled: Boolean = true,
    val tipsEnabled: Boolean = true,
    val tipInterval: AppSettings.TipInterval = AppSettings.TipInterval.EVERY_HOUR,
    val defaultTaskReminderHour: Int = 9,
    val defaultTaskReminderMinute: Int = 0,
    val defaultEventReminderMinutes: Int = 15,
    val aiEnabled: Boolean = true,
    val aiModels: AiModelChoices = AiModelChoices(),
    val handwritingLanguage: String = "en-US",
    val voiceTextMode: VoiceTextMode = VoiceTextMode.AUTO,
    val exportChoices: ExportChoices = ExportChoices(),
    val quickNavPages: List<String> = emptyList()
)

/** Per-field portable settings patch for deterministic HLC merging. */
object PortableSettingsCodec {
    const val KEY_APP_SETTINGS = "APP_SETTINGS"
    const val KEY_AI_PREFERENCES = "AI_PREFERENCES"
    const val KEY_MEMO_ACTION_ITEMS = "memo_action_items"

    val PORTABLE_APP_SETTINGS_FIELDS: Set<String> = setOf(
        "firstDayOfWeek",
        "dateFormat",
        "timeFormat",
        "showWeekNumbers",
        "startTab",
        "defaultNativeTemplate",
        "scribbleToEraseEnabled",
        "taskCrossOutEnabled",
        "tipsEnabled",
        "tipInterval",
        "defaultTaskReminderHour",
        "defaultTaskReminderMinute",
        "defaultEventReminderMinutes",
        "aiEnabled",
        "aiModels",
        "handwritingLanguage",
        "voiceTextMode",
        "exportChoices",
        "quickNavPages"
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun extractPortable(settings: AppSettings): PortableAppSettings = PortableAppSettings(
        firstDayOfWeek = settings.firstDayOfWeek,
        dateFormat = settings.dateFormat,
        timeFormat = settings.timeFormat,
        showWeekNumbers = settings.showWeekNumbers,
        startTab = settings.startTab,
        defaultNativeTemplate = settings.defaultNativeTemplate,
        scribbleToEraseEnabled = settings.scribbleToEraseEnabled,
        taskCrossOutEnabled = settings.taskCrossOutEnabled,
        tipsEnabled = settings.tipsEnabled,
        tipInterval = settings.tipInterval,
        defaultTaskReminderHour = settings.defaultTaskReminderHour,
        defaultTaskReminderMinute = settings.defaultTaskReminderMinute,
        defaultEventReminderMinutes = settings.defaultEventReminderMinutes,
        aiEnabled = settings.aiEnabled,
        aiModels = settings.aiModels,
        handwritingLanguage = settings.handwritingLanguage,
        voiceTextMode = settings.voiceTextMode,
        exportChoices = settings.exportChoices,
        quickNavPages = settings.quickNavPages
    )

    fun applyPortable(local: AppSettings, portable: PortableAppSettings): AppSettings = local.copy(
        firstDayOfWeek = portable.firstDayOfWeek,
        dateFormat = portable.dateFormat,
        timeFormat = portable.timeFormat,
        showWeekNumbers = portable.showWeekNumbers,
        startTab = portable.startTab,
        defaultNativeTemplate = portable.defaultNativeTemplate,
        scribbleToEraseEnabled = portable.scribbleToEraseEnabled,
        taskCrossOutEnabled = portable.taskCrossOutEnabled,
        tipsEnabled = portable.tipsEnabled,
        tipInterval = portable.tipInterval,
        defaultTaskReminderHour = portable.defaultTaskReminderHour,
        defaultTaskReminderMinute = portable.defaultTaskReminderMinute,
        defaultEventReminderMinutes = portable.defaultEventReminderMinutes,
        aiEnabled = portable.aiEnabled,
        aiModels = portable.aiModels,
        handwritingLanguage = portable.handwritingLanguage,
        voiceTextMode = portable.voiceTextMode,
        exportChoices = portable.exportChoices,
        quickNavPages = portable.quickNavPages
    )

    fun toFieldMap(settings: AppSettings): Map<String, JsonElement> {
        val portable = extractPortable(settings)
        return mapOf(
            "firstDayOfWeek" to json.encodeToJsonElement(portable.firstDayOfWeek),
            "dateFormat" to json.encodeToJsonElement(portable.dateFormat),
            "timeFormat" to json.encodeToJsonElement(portable.timeFormat),
            "showWeekNumbers" to json.encodeToJsonElement(portable.showWeekNumbers),
            "startTab" to json.encodeToJsonElement(portable.startTab),
            "defaultNativeTemplate" to json.encodeToJsonElement(portable.defaultNativeTemplate),
            "scribbleToEraseEnabled" to json.encodeToJsonElement(portable.scribbleToEraseEnabled),
            "taskCrossOutEnabled" to json.encodeToJsonElement(portable.taskCrossOutEnabled),
            "tipsEnabled" to json.encodeToJsonElement(portable.tipsEnabled),
            "tipInterval" to json.encodeToJsonElement(portable.tipInterval),
            "defaultTaskReminderHour" to json.encodeToJsonElement(portable.defaultTaskReminderHour),
            "defaultTaskReminderMinute" to json.encodeToJsonElement(portable.defaultTaskReminderMinute),
            "defaultEventReminderMinutes" to json.encodeToJsonElement(portable.defaultEventReminderMinutes),
            "aiEnabled" to json.encodeToJsonElement(portable.aiEnabled),
            "aiModels" to json.encodeToJsonElement(portable.aiModels),
            "handwritingLanguage" to json.encodeToJsonElement(portable.handwritingLanguage),
            "voiceTextMode" to json.encodeToJsonElement(portable.voiceTextMode),
            "exportChoices" to json.encodeToJsonElement(portable.exportChoices),
            "quickNavPages" to json.encodeToJsonElement(portable.quickNavPages)
        )
    }

    /**
     * Merges [remoteFields] (with [remoteFieldHlcs]) into [localSettings] (tracked by [localFieldHlcs]),
     * updating only portable fields whose remote HLC beats the local HLC. Strictly leaves every
     * device-local field untouched.
     */
    fun mergeAppSettings(
        localSettings: AppSettings,
        localFieldHlcs: Map<String, String>,
        remoteFields: Map<String, JsonElement>,
        remoteFieldHlcs: Map<String, String>,
        fallbackRemoteHlc: String
    ): Pair<AppSettings, Map<String, String>> {
        val mergedHlcs = localFieldHlcs.toMutableMap()
        var current = extractPortable(localSettings)

        for ((field, elem) in remoteFields) {
            if (field !in PORTABLE_APP_SETTINGS_FIELDS) continue
            val remoteHlc = remoteFieldHlcs[field] ?: fallbackRemoteHlc
            val localHlc = localFieldHlcs[field]
            if (HlcTimestamp.compareRaw(remoteHlc, localHlc) <= 0) continue

            val updated = runCatching {
                when (field) {
                    "firstDayOfWeek" -> current.copy(firstDayOfWeek = json.decodeFromJsonElement(elem))
                    "dateFormat" -> current.copy(dateFormat = json.decodeFromJsonElement(elem))
                    "timeFormat" -> current.copy(timeFormat = json.decodeFromJsonElement(elem))
                    "showWeekNumbers" -> current.copy(showWeekNumbers = json.decodeFromJsonElement(elem))
                    "startTab" -> current.copy(startTab = json.decodeFromJsonElement(elem))
                    "defaultNativeTemplate" -> current.copy(defaultNativeTemplate = json.decodeFromJsonElement(elem))
                    "scribbleToEraseEnabled" -> current.copy(scribbleToEraseEnabled = json.decodeFromJsonElement(elem))
                    "taskCrossOutEnabled" -> current.copy(taskCrossOutEnabled = json.decodeFromJsonElement(elem))
                    "tipsEnabled" -> current.copy(tipsEnabled = json.decodeFromJsonElement(elem))
                    "tipInterval" -> current.copy(tipInterval = json.decodeFromJsonElement(elem))
                    "defaultTaskReminderHour" -> current.copy(defaultTaskReminderHour = json.decodeFromJsonElement(elem))
                    "defaultTaskReminderMinute" -> current.copy(defaultTaskReminderMinute = json.decodeFromJsonElement(elem))
                    "defaultEventReminderMinutes" -> current.copy(defaultEventReminderMinutes = json.decodeFromJsonElement(elem))
                    "aiEnabled" -> current.copy(aiEnabled = json.decodeFromJsonElement(elem))
                    "aiModels" -> current.copy(aiModels = json.decodeFromJsonElement(elem))
                    "handwritingLanguage" -> current.copy(handwritingLanguage = json.decodeFromJsonElement(elem))
                    "voiceTextMode" -> current.copy(voiceTextMode = json.decodeFromJsonElement(elem))
                    "exportChoices" -> current.copy(exportChoices = json.decodeFromJsonElement(elem))
                    "quickNavPages" -> current.copy(quickNavPages = json.decodeFromJsonElement(elem))
                    else -> current
                }
            }.getOrNull() ?: continue

            current = updated
            mergedHlcs[field] = remoteHlc
        }

        return applyPortable(localSettings, current) to mergedHlcs
    }

    /** Extract only the kept AI options (never deprecated questionnaire fields). */
    fun sanitizeAiPreferences(rawJson: String): String? = runCatching {
        val parsed = json.decodeFromString(AiPreferences.serializer(), rawJson)
        val kept = with(AiPreferences) { parsed.keptOptions() }
        json.encodeToString(AiPreferences.serializer(), kept)
    }.getOrNull()

    /** Set-union merge per day for `Kv["memo_action_items"]`. */
    fun mergeMemoActionItems(localJson: String?, remoteJson: String?): String {
        val local = localJson?.let { runCatching { json.decodeFromString<Map<String, Map<String, String>>>(it) }.getOrNull() }.orEmpty()
        val remote = remoteJson?.let { runCatching { json.decodeFromString<Map<String, Map<String, String>>>(it) }.getOrNull() }.orEmpty()
        val merged = linkedMapOf<String, Map<String, String>>()
        for (day in (local.keys + remote.keys).sorted()) {
            val dayMap = linkedMapOf<String, String>()
            local[day]?.let { dayMap.putAll(it) }
            remote[day]?.let { dayMap.putAll(it) }
            if (dayMap.isNotEmpty()) merged[day] = dayMap
        }
        return json.encodeToString(merged)
    }
}
