package com.boox.day.startup

import com.boox.day.data.datastore.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Phase 1 H11 / Decision D7:
 * - Room read/decode failure returns Outcome.Failed instead of falling back to defaults.
 * - OpenRouter key read failures never fail settings loading.
 * - Missing settings row on a fresh install returns Outcome.Loaded(fromStorage = false).
 */
class StartupSettingsLoaderTest {

    @Test
    fun roomDecodeFailureReturnsFailedInsteadOfDefaults() {
        val outcome = StartupSettingsLoader.loadWith(
            initialSettings = AppSettings(version = 1),
            readApiKey = { "sk-or-test" },
            readStoredJson = { "{invalid" },
        )
        assertTrue(outcome is StartupSettingsLoader.Outcome.Failed)
    }

    @Test
    fun keyReadFailureDoesNotBlockStoredSettingsLoad() {
        val saved = AppSettings(version = 1, showWelcome = false, tasksFeedEnabled = true)
        val outcome = StartupSettingsLoader.loadWith(
            initialSettings = AppSettings(version = 1, showWelcome = true),
            readApiKey = { throw SecurityException("keystore locked") },
            readStoredJson = { """{"version":1,"showWelcome":false,"tasksFeedEnabled":true}""" },
        )
        assertTrue(outcome is StartupSettingsLoader.Outcome.Loaded)
        val loaded = outcome as StartupSettingsLoader.Outcome.Loaded
        assertTrue(loaded.fromStorage)
        assertEquals(saved, loaded.settings)
    }

    @Test
    fun legacyKeyDetectionUsesTheSameReadAndKeepsTheKeyOutOfTheResult() {
        var reads = 0
        val result = StartupSettingsLoader.loadWith(
            initialSettings = AppSettings(version = 1),
            readApiKey = { null },
            readStoredJson = {
                reads++
                """{"version":1,"showWelcome":false,"userOpenRouterApiKey":"obsolete","unknown":true}"""
            },
        ) as StartupSettingsLoader.Outcome.Loaded

        assertEquals(1, reads)
        assertTrue(result.hasLegacyKey)
        assertFalse(result.settings.showWelcome)
        assertEquals(null, result.settings.userOpenRouterApiKey)
    }

    @Test
    fun missingRowOnFreshInstallUsesInitialDefaultsAndMergesKey() {
        val outcome = StartupSettingsLoader.loadWith(
            initialSettings = AppSettings(version = 1, showWelcome = true),
            readApiKey = { "sk-or-fresh" },
            readStoredJson = { null },
        )
        assertTrue(outcome is StartupSettingsLoader.Outcome.Loaded)
        val loaded = outcome as StartupSettingsLoader.Outcome.Loaded
        assertFalse(loaded.fromStorage)
        assertFalse(loaded.hasLegacyKey)
        assertEquals("sk-or-fresh", loaded.settings.userOpenRouterApiKey)
    }
}
