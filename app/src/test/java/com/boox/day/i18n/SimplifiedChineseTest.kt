package com.boox.day.i18n

import com.boox.day.R
import org.junit.Assert.assertEquals
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimplifiedChineseTest {
    @Test
    fun scriptTakesPrecedenceOverRegion() {
        for (tag in listOf("zh-CN", "zh-SG", "zh-Hans", "zh-Hans-HK")) {
            assertTrue(tag, isSimplifiedChinese(Locale.forLanguageTag(tag)))
        }
        for (tag in listOf("en-US", "pl-PL", "zh-TW", "zh-HK", "zh-MO", "zh-Hant-CN")) {
            assertFalse(tag, isSimplifiedChinese(Locale.forLanguageTag(tag)))
        }
    }

    @Test
    fun translatedArgumentsExistInOriginalTemplate() {
        val defaults = DefaultUiTextSource.readCatalog("values")
        val chinese = DefaultUiTextSource.readCatalog("values-b+zh+Hans")
        val argument = Regex("""%\d+\$[a-zA-Z]""")
        for ((key, label) in chinese) {
            val original = defaults.getValue(key)
            // English plurals sometimes supply a separate suffix that Chinese does not use.
            argument.findAll(label).forEach { match ->
                assertTrue("$key refers to an unknown argument: $match", original.contains(match.value))
            }
        }
        assertEquals("今天", chinese["label_today"])
        assertEquals("保存", chinese["label_save"])
        assertEquals("2026年12月", chinese.getValue("label_month_year").format("12月", 2026))
    }

    @Test
    fun defaultTextAlsoWorksWithoutAnAndroidApplication() {
        assertEquals("Save", uiText(R.string.label_save))
        assertEquals("December 2026", uiText(R.string.label_month_year, "December", 2026))
    }
}
