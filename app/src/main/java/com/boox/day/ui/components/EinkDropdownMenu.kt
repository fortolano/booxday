package com.boox.day.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.boox.day.ui.theme.EInkTheme

/**
 * A drop-down list for e-ink (8 Dec 2026, Palma 3 audit): Material's DropdownMenu always draws an
 * 8 dp shadow, which shows as a grey smear on the panel and can't be turned off. This one is a white
 * list with a black border, below its anchor (above it when there is no room), kept inside the window.
 * Use it like DropdownMenu, inside the Box that holds the button it belongs to; DropdownMenuItem rows
 * work inside it.
 */
@Composable
fun EinkDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    maxHeight: Dp = 320.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    if (!expanded) return
    val gapPx = with(LocalDensity.current) { 4.dp.roundToPx() }
    val position = remember(gapPx) { BelowAnchor(gapPx) }
    Popup(
        popupPositionProvider = position,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true)
    ) {
        Column(
            modifier = modifier
                .width(IntrinsicSize.Max)
                .widthIn(min = 112.dp)
                .heightIn(max = maxHeight)
                .background(EInkTheme.Colors.background)
                .border(EInkTheme.Global.borderWidth, EInkTheme.Colors.primary)
                .verticalScroll(scrollState)
                .padding(vertical = 4.dp),
            content = content
        )
    }
}

private class BelowAnchor(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        // Starts at the anchor's left; when that runs past the window, it ends at the anchor's right
        // instead (a list under a button at the right edge stays under its button)
        val startAligned = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - popupContentSize.width
        val endAligned = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val x = (if (startAligned >= 0 && startAligned + popupContentSize.width <= windowSize.width) startAligned else endAligned)
            .coerceIn(0, maxOf(0, windowSize.width - popupContentSize.width))
        val below = anchorBounds.bottom + gapPx
        val y = if (below + popupContentSize.height <= windowSize.height) {
            below
        } else {
            maxOf(0, anchorBounds.top - gapPx - popupContentSize.height)
        }
        return IntOffset(x, y)
    }
}
