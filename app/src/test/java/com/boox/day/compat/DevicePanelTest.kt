package com.boox.day.compat

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.SCREEN_HEIGHT
import com.boox.day.SCREEN_WIDTH
import com.boox.day.compat.DevicePanel.Size
import com.boox.day.data.db.Page
import com.boox.day.data.db.writtenPpi
import com.boox.day.devicesync.LocalDeviceGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The tablets as physical screens (Dec 2026), and the ppi saved with a page: the panel's own 300,
 * not the app's layout density (385 on 10.3-inch screens, which older builds saved).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DevicePanelTest {

    @Test fun `the six tablets are 300 ppi, each in its size class, held either way`() {
        val expected = listOf(
            Triple(1860, 2480, Size.LARGE_TABLET),   // Go 10.3, Note Air6 C
            Triple(1536, 2048, Size.MEDIUM_TABLET),  // Note Mini C
            Triple(1264, 1680, Size.SMALL_TABLET),   // Go 7
            Triple(1072, 1448, Size.SMALL_TABLET),   // Go 6
            Triple(824, 1648, Size.HANDHELD),        // Palma 3
        )
        for ((w, h, size) in expected) {
            val panel = DevicePanel.of(w, h)
            assertEquals(300, panel.ppi)
            assertEquals(size, panel.size)
            assertEquals(w, panel.shortSidePx)
            assertEquals(panel, DevicePanel.of(h, w))
            assertEquals(true, panel.name != null)
        }
    }

    @Test fun `an unknown screen is taken as 300 ppi and sized by its short side`() {
        val bigger = DevicePanel.of(2200, 2880)
        assertNull(bigger.name)
        assertEquals(300, bigger.ppi)
        assertEquals(Size.LARGE_TABLET, bigger.size)
        assertEquals(Size.MEDIUM_TABLET, DevicePanel.of(1404, 1872).size)
        assertEquals(Size.SMALL_TABLET, DevicePanel.of(1000, 1400).size)
        assertEquals(Size.HANDHELD, DevicePanel.of(720, 1440).size)
    }

    @Test fun `a page that says 385 was written at 300`() {
        assertEquals(300, DevicePanel.writtenPpi(385))
        assertEquals(300, DevicePanel.writtenPpi(300))
        assertEquals(320, DevicePanel.writtenPpi(320))
        assertNull(DevicePanel.writtenPpi(null))
        assertEquals(300, Page(authorDpi = 385).writtenPpi)
        assertNull(Page().writtenPpi)
    }

    @Test fun `a 10 inch tablet records its panel's 300 ppi, not the app's 385`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val metrics = context.resources.displayMetrics
        val before = Triple(SCREEN_WIDTH, SCREEN_HEIGHT, metrics.densityDpi)
        try {
            SCREEN_WIDTH = 1860
            SCREEN_HEIGHT = 2480
            metrics.densityDpi = 385
            assertEquals(300, LocalDeviceGeometry.fromDevice(context).physicalDpi)
        } finally {
            SCREEN_WIDTH = before.first
            SCREEN_HEIGHT = before.second
            metrics.densityDpi = before.third
        }
    }
}
