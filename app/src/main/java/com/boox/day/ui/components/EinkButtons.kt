package com.boox.day.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme

/**
 * E-ink optimized button components for BooxDay.
 * High contrast black/white design for optimal readability on e-ink displays.
 * Uses EInkTheme tokens for consistency across the app.
 */

/** A dashed outline drawn inside the bounds (no Compose built-in for it). */
fun Modifier.dashedBorder(
    width: Dp,
    color: Color,
    cornerRadius: Dp,
    dash: Dp = EInkTheme.Button.disabledDash,
    gap: Dp = EInkTheme.Button.disabledGap
): Modifier = drawBehind {
    val strokePx = width.toPx()
    val inset = strokePx / 2f
    drawRoundRect(
        color = color,
        topLeft = Offset(inset, inset),
        size = Size(size.width - strokePx, size.height - strokePx),
        cornerRadius = CornerRadius(cornerRadius.toPx()),
        style = Stroke(
            width = strokePx,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash.toPx(), gap.toPx()), 0f)
        )
    )
}

/**
 * The look of every button that can't be used yet (owner, 8 Dec 2026): white, a dashed dark-grey
 * outline, and dark-grey words ([EInkTheme.Button.disabledTextColor]). No grey fill: it speckles in
 * BOOX's fast refresh. Pair it with [DisabledReason] where the user has something to do.
 */
fun Modifier.disabledButtonLook(
    cornerRadius: Dp = EInkTheme.ModernDialog.PrimaryButton.cornerRadius
): Modifier = this
    .background(EInkTheme.Button.disabledBackground, RoundedCornerShape(cornerRadius))
    .dashedBorder(EInkTheme.Button.disabledBorderWidth, EInkTheme.Button.disabledBorderColor, cornerRadius)

/** Small black line saying why a button can't be used yet ("Add a title to create the event."). */
@Composable
fun DisabledReason(text: String, modifier: Modifier = Modifier, textAlign: TextAlign = TextAlign.End) {
    Text(
        text = text,
        modifier = modifier.fillMaxWidth().padding(bottom = 6.dp),
        fontSize = EInkTheme.Typography.bodySmall,
        color = EInkTheme.Colors.primary,
        textAlign = textAlign
    )
}

/**
 * Primary action button - DarkGray background with white text (ModernDialog style).
 * Use for primary/confirm actions.
 */
@Composable
fun EinkPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    width: Dp = 100.dp,
    height: Dp = EInkTheme.Button.height
) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
    val textColor = if (enabled) EInkTheme.ModernDialog.PrimaryButton.textColor else EInkTheme.Button.disabledTextColor

    Box(
        modifier = modifier
            .height(height)
            .widthIn(min = width)
            .then(
                if (enabled) {
                    Modifier
                        .background(EInkTheme.ModernDialog.PrimaryButton.background, shape)
                        .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.PrimaryButton.background, shape)
                } else {
                    Modifier.disabledButtonLook()
                }
            )
            .noRippleClickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontWeight = FontWeight.Bold,
            fontSize = EInkTheme.Button.fontSize,
            color = textColor
        )
    }
}

/**
 * Secondary action button - White background with light gray border (ModernDialog style).
 * Use for secondary/cancel actions. Black text: grey is the theme's "disabled" colour, and an active
 * button in it reads as switched off.
 */
@Composable
fun EinkSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    width: Dp = 100.dp,
    height: Dp = EInkTheme.Button.height
) {
    val shape = RoundedCornerShape(EInkTheme.ModernDialog.PrimaryButton.cornerRadius)
    val textColor = if (enabled) EInkTheme.Colors.primary else EInkTheme.Button.disabledTextColor

    Box(
        modifier = modifier
            .height(height)
            .widthIn(min = width)
            .then(
                if (enabled) {
                    Modifier
                        .background(EInkTheme.ModernDialog.background, shape)
                        .border(EInkTheme.ModernDialog.borderWidth, EInkTheme.ModernDialog.borderColor, shape)
                } else {
                    Modifier.disabledButtonLook()
                }
            )
            .noRippleClickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            fontWeight = FontWeight.Bold,
            fontSize = EInkTheme.Button.fontSize,
            color = textColor
        )
    }
}
