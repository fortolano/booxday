package com.boox.day.editor

import android.content.Context

/**
 * How the screen is driven while two fingers move the Memos view. The Oct 2026 spike compared two
 * screen modes and three frame gaps from the debug toolbar menu; these are the ones that were
 * released (1.0.44). The menu switches were removed on 8 Dec 2026 (owner), so every tablet uses them.
 */
object PanSpikeSettings {
    /** Fast e-ink mode while the view moves: ANIMATION_QUALITY (true) or ANIMATION_X (false). */
    const val qualityMode = false

    /** Least time between two frames of a two-finger drag. */
    const val frameGapMs = 100L

    /** Nothing to read any more; kept for the canvas's call. */
    @Suppress("UNUSED_PARAMETER")
    fun load(context: Context) = Unit

    fun modeName(): String = if (qualityMode) "Quality" else "Fast (X)"
}
