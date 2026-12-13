package com.boox.day.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.ui.theme.EInkTheme

/** Keep the dots steady on e-ink. The surrounding status and page counts show progress. */
@Composable
fun EinkLoadingDots(
    modifier: Modifier = Modifier,
    fontSize: TextUnit = EInkTheme.AiProcessingFeedback.dotsFontSize,
    spacing: Dp = EInkTheme.AiProcessingFeedback.dotsSpacing,
    activeColor: Color = EInkTheme.AiProcessingFeedback.dotsActiveColor
) {
    Row(
        modifier = modifier.clearAndSetSemantics {
            progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
        },
        horizontalArrangement = Arrangement.spacedBy(spacing)
    ) {
        repeat(3) {
            Text(
                text = ".",
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
                color = activeColor
            )
        }
    }
}

/**
 * Compact version of EinkLoadingDots for inline use (next to text, in buttons).
 * Uses smaller font size and spacing suitable for inline display.
 */
@Composable
fun EinkLoadingDotsInline(
    modifier: Modifier = Modifier,
    color: Color = Color.Black
) {
    EinkLoadingDots(
        modifier = modifier,
        fontSize = 16.sp,
        spacing = 2.dp,
        activeColor = color
    )
}
