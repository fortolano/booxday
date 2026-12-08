package com.boox.day.editor.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.unit.dp
import com.boox.day.editor.MemoNavigator

/** Movement under this is a tap. */
private const val TAP_SLOP_DP = 8f

/**
 * What the whole page view shows (Dec 2026, cross-device plan phase 3). MemoNavigator sets it;
 * [MemoWholePageView] draws it. View state only: never saved, never synced.
 */
object WholePageState {
    var visible by mutableStateOf(false)
        private set

    /** The hint that a page longer than the screen moves with two fingers: until it is moved once. */
    var hint by mutableStateOf(false)
        private set

    var picture by mutableStateOf<ImageBitmap?>(null)

    /** [canMove]: the shrunk page is still longer than the screen. */
    fun show(canMove: Boolean) {
        // Shown again for a page that changed under it: no second hint once it was moved
        hint = if (visible) hint && canMove else canMove
        if (!visible) picture = null
        visible = true
    }

    /** The page was moved: the hint has done its job. */
    fun moved() {
        hint = false
    }

    fun hide() {
        visible = false
        hint = false
        picture = null
    }
}

/**
 * The whole page view over the Memos canvas: a page written on a wider tablet, shrunk to this
 * screen's width. Read-only (the pen layer is off). A tap goes to real size at that spot. A page
 * still longer than the screen moves up and down with two fingers, as the real-size page does
 * (the owner's choice, 8 Dec 2026), and says so at the bottom until it is moved.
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
                val slopPx = TAP_SLOP_DP * density
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var travel = 0f          // the first finger's, for the tap
                    var twoFingers = false
                    var lastMiddleY: Float? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            twoFingers = true
                            val middleY = pressed.map { it.position.y }.average().toFloat()
                            lastMiddleY?.let { MemoNavigator.current?.wholePageDragBy(middleY - it) }
                            lastMiddleY = middleY
                        } else {
                            lastMiddleY = null  // one finger lifted: the other alone moves nothing
                            pressed.firstOrNull { it.id == down.id }?.let {
                                travel = maxOf(travel, (it.position - down.position).getDistance())
                            }
                        }
                    }
                    if (!twoFingers && travel <= slopPx) MemoNavigator.current?.wholePageTap(down.position)
                }
            }
    ) {
        state.picture?.let {
            Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        if (state.hint) {
            // The look of the app's own toast (ui/SnackBar.kt), but it stays until the page is moved
            Text(
                text = "Drag with two fingers to see more",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp)
                    .background(Color.Black)
                    .padding(15.dp, 5.dp)
            )
        }
    }
}
