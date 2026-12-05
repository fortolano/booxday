@file:OptIn(
    androidx.compose.animation.ExperimentalAnimationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class
)

package com.boox.day.ui.theme

import android.content.res.Resources
import com.boox.day.AppDensity

/**
 * Screen size metrics and device breakpoints.
 *
 * Every device uses the same layout (calendar month grid + events panel above the page);
 * narrow/small screens adapt sizes only via [LayoutProfiles.isNarrowScreen] and
 * [LayoutProfiles.isSmallTablet].
 *
 * Fixed per device: the app is portrait-locked and runs at the fixed [AppDensity.dpi], so
 * nothing here changes at runtime. That matters because the Tasks rows (canvas height ÷ 10) and the
 * control-column boundary must never move under existing ink.
 */
object LayoutProfiles {
    /** Screens narrower than this (in dp at the app density) are narrow screens. */
    private const val NARROW_MAX_WIDTH_DP = 600f

    /** BOOX Palma 3 (6.13", 824x1648 @ 300 ppi -> 439.5x878.9 dp, 1:2 portrait) breakpoint. */
    private const val PALMA_MAX_WIDTH_DP = 500f
    private const val PALMA_MIN_ASPECT_RATIO = 1.65f

    /**
     * Pure geometric check for phone-aspect 1:2 Palma displays. Keeps the BOOX Go 6 (572x772 dp,
     * ratio 1.35) and all larger tablets strictly false.
     */
    internal fun isPalmaDimensions(widthDp: Float, heightDp: Float): Boolean =
        widthDp > 0f && heightDp > 0f &&
            widthDp < PALMA_MAX_WIDTH_DP &&
            (heightDp / widthDp) >= PALMA_MIN_ASPECT_RATIO

    @Volatile
    internal var palmaOverrideForTest: Boolean? = null

    private val detectedPalmaScreen: Boolean by lazy { isPalmaDimensions(screenWidthDp, screenHeightDp) }

    /**
     * Narrow 1:2 portrait handheld (BOOX Palma 3). Distinct from narrow tablets like Go 6.
     */
    val isPalmaScreen: Boolean
        get() = palmaOverrideForTest ?: detectedPalmaScreen

    /**
     * Narrow screens such as the BOOX Go 6 (572 dp wide at 300 dpi): same layout, adapted sizes
     * (smaller popups, the 116 dp Tasks control column, the toolbar that moves what doesn't fit into
     * the toolbar menu). The Go 10.3 is 773 dp wide at 385 dpi.
     */
    val isNarrowScreen: Boolean by lazy { screenWidthDp < NARROW_MAX_WIDTH_DP }

    /**
     * Tablets smaller than 10.3 inches (Go 6, Go 7: [AppDensity.isSmallScreen]). Not the same as
     * [isNarrowScreen]: the Go 7 is 674 dp wide, but its calendar area is as short as the Go 6's.
     */
    val isSmallTablet: Boolean
        get() = AppDensity.isSmallScreen

    /**
     * Portrait screen size in dp at the app density (Go 6: 572 x 772, Go 10.3: 773 x 1031); fixed per
     * device. Popup size tokens in EInkTheme follow it (Oct 2026).
     */
    val screenWidthDp: Float by lazy { screenSidePx(short = true) / (AppDensity.dpi / 160f) }
    val screenHeightDp: Float by lazy { screenSidePx(short = false) / (AppDensity.dpi / 160f) }

    private fun screenSidePx(short: Boolean): Int {
        // System metrics are the physical display (the app overrides only its own density).
        // The short side is the portrait width even if the device was held in landscape at launch.
        val metrics = Resources.getSystem().displayMetrics
        return if (short) minOf(metrics.widthPixels, metrics.heightPixels) else maxOf(metrics.widthPixels, metrics.heightPixels)
    }
}
