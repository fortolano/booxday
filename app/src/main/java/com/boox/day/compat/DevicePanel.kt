package com.boox.day.compat

/**
 * A tablet's screen as a physical thing (Dec 2026): its pixels, how many of them make an inch, and
 * how big that makes it. For questions about real size ("does this page fit this screen").
 * Layout choices stay with `LayoutProfiles`, and dp sizes with `AppDensity`.
 *
 * Android's reported density is no help here: BOOX tablets report their own figure (the Note Mini C
 * says 320) and the app sets its layout density itself (385 on 10.3-inch screens). So the panel's
 * true figure comes from this table, checked against the makers' numbers and, for the Note Mini C,
 * a traced line (7 Dec 2026). All six are 300.
 */
data class DevicePanel(
    /** The model(s) with this panel; null for a screen that is not in the table. */
    val name: String?,
    val shortSidePx: Int,
    val longSidePx: Int,
    /** Pixels per inch of the panel itself. */
    val ppi: Int,
    val size: Size,
) {
    enum class Size { LARGE_TABLET, MEDIUM_TABLET, SMALL_TABLET, HANDHELD }

    companion object {
        /** A sheet unit is 1/300 inch: one pixel on every tablet in the table. */
        const val SHEET_PPI = 300

        /** The layout density the app uses on 10.3-inch screens, which older builds saved as a page's ppi. */
        private const val LARGE_SCREEN_LAYOUT_DPI = 385

        private val known = listOf(
            DevicePanel("Go 10.3 / Note Air6 C", 1860, 2480, 300, Size.LARGE_TABLET),
            DevicePanel("Note Mini C", 1536, 2048, 300, Size.MEDIUM_TABLET),
            DevicePanel("Go 7", 1264, 1680, 300, Size.SMALL_TABLET),
            DevicePanel("Go 6", 1072, 1448, 300, Size.SMALL_TABLET),
            DevicePanel("Palma 3", 824, 1648, 300, Size.HANDHELD),
        )

        /**
         * The panel with these pixels, held either way. A screen that is not in the table is taken
         * as 300 ppi, the safe guess for a BOOX e-ink panel, and sized by its short side.
         */
        fun of(widthPx: Int, heightPx: Int): DevicePanel {
            val short = minOf(widthPx, heightPx)
            val long = maxOf(widthPx, heightPx)
            known.firstOrNull { it.shortSidePx == short && it.longSidePx == long }?.let { return it }
            val size = when {
                short >= 1700 -> Size.LARGE_TABLET    // 144 mm and wider at 300 ppi
                short >= 1400 -> Size.MEDIUM_TABLET   // 119 mm
                short >= 950 -> Size.SMALL_TABLET     // 80 mm
                else -> Size.HANDHELD
            }
            return DevicePanel(null, short, long, SHEET_PPI, size)
        }

        /**
         * The ppi a page was written at, from the figure saved with it. Builds before Dec 2026 saved
         * the app's layout density, so a page from a 10.3-inch tablet says 385 on a 300 ppi panel.
         */
        fun writtenPpi(saved: Int?): Int? = if (saved == LARGE_SCREEN_LAYOUT_DPI) SHEET_PPI else saved
    }
}
