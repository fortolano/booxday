package com.boox.day.editor.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.editor.MemoNavigator
import kotlin.math.abs

/** A finger or pen that travels this far up or down steps one part; less is a tap. */
private const val STEP_SWIPE_DP = 40f

/** Movement under this is a tap. */
private const val TAP_SLOP_DP = 8f

/**
 * What the whole page view shows (Dec 2026, cross-device plan phase 3). MemoNavigator sets it;
 * [MemoWholePageView] draws it. View state only: never saved, never synced.
 */
object WholePageState {
    var visible by mutableStateOf(false)
        private set

    /** The part shown (from 0) and how many the page has at this scale. */
    var part by mutableStateOf(0)
        private set
    var parts by mutableStateOf(1)
        private set

    var picture by mutableStateOf<ImageBitmap?>(null)

    fun show(part: Int, parts: Int) {
        if (!visible || this.part != part) picture = null
        this.part = part
        this.parts = parts
        visible = true
    }

    fun hide() {
        visible = false
        picture = null
    }
}

/**
 * The whole page view over the Memos canvas: a page written on a wider tablet, shrunk to this
 * screen's width. Read-only (the pen layer is off). A tap goes to real size at that spot; a swipe
 * up or down steps to the next or previous part of a long page.
 */
@Composable
fun MemoWholePageView() {
    val state = WholePageState
    if (!state.visible) return
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.White)
            .pointerInput(Unit) {
                val stepPx = STEP_SWIPE_DP * density
                val slopPx = TAP_SLOP_DP * density
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var last = down.position
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        last = change.position
                        if (!change.pressed) break
                    }
                    val navigator = MemoNavigator.current ?: return@awaitEachGesture
                    val travel = last - down.position
                    when {
                        // Finger up = further down the page, as when a page is pushed up
                        abs(travel.y) >= stepPx && abs(travel.y) > abs(travel.x) -> navigator.wholePageStep(if (travel.y < 0) 1 else -1)
                        travel.getDistance() <= slopPx -> navigator.wholePageTap(down.position)
                    }
                }
            }
    ) {
        state.picture?.let {
            Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        if (state.parts > 1) {
            Text(
                text = "Part ${state.part + 1} of ${state.parts}",
                color = Color.Black,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp)
                    .background(Color.White)
                    .border(1.dp, Color.Black)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}
