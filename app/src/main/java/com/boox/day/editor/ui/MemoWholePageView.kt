package com.boox.day.editor.ui

import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.SnackState
import com.boox.day.editor.DrawCanvas
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.editor.MemoNavigator
import com.boox.day.editor.MemoOffscreenInk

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

    /**
     * The toolbar's ≡ menu, or a window it opened (Export, the Clear/Delete questions), is up: the hint
     * waits under it like under any other window (8 Dec 2026). Those aren't in the canvas's own flags.
     */
    var coveredByMenu by mutableStateOf(false)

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

/** The marks at the screen edge now. MemoNavigator sets it. View state only. */
object EdgeMarksState {
    var edges by mutableStateOf(MemoOffscreenInk.Edges.NONE)
}

/**
 * At real size on a page wider than this screen: a small black arrow at each side that has content
 * beyond it (the owner's pick, 8 Dec 2026). It takes no touches: pen and fingers go to the canvas.
 */
@Composable
private fun MemoEdgeMarks() {
    val edges = EdgeMarksState.edges
    if (!edges.any) return
    Canvas(Modifier.fillMaxSize()) {
        val half = 18.dp.toPx()    // half the arrow's base
        val depth = 16.dp.toPx()
        val gap = 3.dp.toPx()      // from the screen edge
        val pad = 5.dp.toPx()      // white around it, so it reads over writing
        fun arrow(tip: Offset, along: Offset, inward: Offset) {
            val base = tip + inward * depth
            val a = base - along * half
            val b = base + along * half
            val backA = tip - inward * gap - along * (half + pad)
            val backB = base + inward * pad + along * (half + pad)
            drawRect(
                Color.White,
                topLeft = Offset(minOf(backA.x, backB.x), minOf(backA.y, backB.y)),
                size = Size(kotlin.math.abs(backB.x - backA.x), kotlin.math.abs(backB.y - backA.y))
            )
            drawPath(Path().apply { moveTo(tip.x, tip.y); lineTo(a.x, a.y); lineTo(b.x, b.y); close() }, Color.Black)
        }
        val down = Offset(0f, 1f)
        val across = Offset(1f, 0f)
        if (edges.left) arrow(Offset(gap, size.height / 2), down, across)
        if (edges.right) arrow(Offset(size.width - gap, size.height / 2), down, -across)
        if (edges.top) arrow(Offset(size.width / 2, gap), across, down)
        if (edges.bottom) arrow(Offset(size.width / 2, size.height - gap), across, -down)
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
    if (!state.visible) {
        MemoEdgeMarks()
        MemoOverlapOffer(aboveHint = false)
        return
    }
    WholePagePicture()
    MemoOverlapOffer(aboveHint = state.hint)
}

/** A page of the memo on screen (the day's pages) has two notes on top of each other. MemoNavigator sets it. View state only. */
object OverlapOfferState {
    var pageId by mutableStateOf<String?>(null)
}

/**
 * The offer on a page where two tablets wrote in the same place while apart (phase 4; the owner
 * approved the words on 8 Dec 2026). The look of the app's toast with its two actions; it stays
 * until one is picked.
 */
@Composable
private fun MemoOverlapOffer(aboveHint: Boolean) {
    if (OverlapOfferState.pageId == null) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val bar = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 6.dp, end = 6.dp, bottom = if (aboveHint) 52.dp else 6.dp)
            .background(Color.Black)
            .padding(15.dp, 5.dp)
        val words = uiText(R.string.writing_notes_from_two_tablets_overlap_in_this_memo)
        if (maxWidth >= ONE_LINE_OFFER_MIN_WIDTH) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = bar) {
                Text(text = words, color = Color.White, modifier = Modifier.weight(1f, fill = false))
                OfferActions()
            }
        } else {
            // A narrow screen (Palma): the words on one line, the two actions on the next
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = bar) {
                Text(text = words, color = Color.White, maxLines = 1)
                Row(verticalAlignment = Alignment.CenterVertically) { OfferActions() }
            }
        }
    }
}

/** Under this width the words and the two actions do not fit on one line. */
private val ONE_LINE_OFFER_MIN_WIDTH = 540.dp

@Composable
private fun OfferActions() {
    OfferAction(uiText(R.string.label_leave_it)) { MemoNavigator.current?.leaveOverlap() }
    OfferAction(uiText(R.string.writing_move_it_below)) { MemoNavigator.current?.moveOverlapBelow() }
}

@Composable
private fun OfferAction(label: String, onClick: () -> Unit) {
    Spacer(Modifier.width(16.dp))
    Box(
        modifier = Modifier.heightIn(min = EInkTheme.Global.touchTarget).noRippleClickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text = label, color = Color.White, fontWeight = FontWeight.Bold, textDecoration = TextDecoration.Underline)
    }
}

@Composable
private fun WholePagePicture() {
    val state = WholePageState
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.White)
            .pointerInput(Unit) {
                val slopPx = TAP_SLOP_DP * density
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    if (down.type == PointerType.Stylus || down.type == PointerType.Eraser) {
                        // The pen means "write here" (phase 4): real size at once, and this touch
                        // draws nothing, since the pen layer is still off until the view has gone
                        MemoNavigator.current?.wholePageTap(down.position)
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                        return@awaitEachGesture
                    }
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
        // Hidden while anything covers the page (owner, 8 Dec 2026): a window such as New Event, the
        // Settings windows, a toolbar menu or the expanded events panel. It comes back when they close,
        // and still stays until the page is moved. A message at the bottom ("Tap inside to add text")
        // takes its place while it shows: the two sat on top of each other.
        val windowOpen = DrawCanvas.mainScreenModalVisible.collectAsState().value
        val toolbarOpen = DrawCanvas.toolbarModalVisible.collectAsState().value
        val hostOpen = DrawCanvas.canvasHostModalVisible.collectAsState().value
        val eventsOpen = DrawCanvas.eventsOverlayExpanded.collectAsState().value
        val messageShowing = SnackState.anyShowing
        if (state.hint && !windowOpen && !toolbarOpen && !hostOpen && !eventsOpen && !state.coveredByMenu && !messageShowing) {
            // The look of the app's own toast (ui/SnackBar.kt), but it stays until the page is moved
            Text(
                text = uiText(R.string.writing_drag_with_two_fingers_to_see_more),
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
