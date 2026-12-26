package com.boox.day.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.noRippleClickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.ui.components.DisabledReason
import com.boox.day.ui.components.disabledButtonLook
import com.boox.day.ui.theme.EInkTheme

private const val MAX_ROWS = 6
private const val MAX_COLS = 6
private val CELL_SIZE = 32.dp

// Below this width the options go under the grid instead of beside it
private val TWO_COLUMN_MIN_WIDTH = 500.dp

// E-Ink grayscale border colors
private val BORDER_COLORS = listOf(
    Color.Black,
    Color(0xFF444444),
    Color(0xFF888888),
    Color(0xFFBBBBBB),
)

// E-Ink grayscale cell background colors
private val CELL_COLORS = listOf(
    Color.White,
    Color(0xFFF0F0F0),
    Color(0xFFDDDDDD),
    Color(0xFFBBBBBB),
)

// Border thickness options in pixels
private val THICKNESS_OPTIONS = listOf(1f, 2f, 4f, 6f)

/**
 * Dialog for creating a table with visual grid picker.
 * Horizontal layout: Grid on left, options on right.
 */
@Composable
fun TableCreationDialog(
    onTableCreated: (rows: Int, cols: Int, borderColor: Int, borderThickness: Float, cellColor: Int) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedRows by remember { mutableStateOf(0) }
    var selectedCols by remember { mutableStateOf(0) }
    var selectedBorderColor by remember { mutableStateOf(Color.Black) }
    var selectedCellColor by remember { mutableStateOf(Color.White) }
    var selectedThickness by remember { mutableStateOf(2f) }
    val density = LocalDensity.current
    val cellSizePx = with(density) { CELL_SIZE.toPx() }

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
                    .background(
                        EInkTheme.ModernDialog.background,
                        RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                    )
                    .border(
                        EInkTheme.ModernDialog.borderWidth,
                        EInkTheme.ModernDialog.borderColor,
                        RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                    )
            ) {
                // Header row with close button
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = EInkTheme.ModernDialog.padding),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Spacer(modifier = Modifier.width(44.dp))
                    Text(
                        uiText(R.string.label_insert_table),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = EInkTheme.ModernDialog.titleFontSize,
                        color = EInkTheme.ModernDialog.titleColor
                    )
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .noRippleClickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = uiText(R.string.label_close),
                            modifier = Modifier.size(24.dp),
                            tint = EInkTheme.Colors.darkGray
                        )
                    }
                }

                // Subtle divider
                Box(
                    Modifier
                        .height(EInkTheme.ModernDialog.borderWidth)
                        .fillMaxWidth()
                        .background(EInkTheme.ModernDialog.borderColor)
                )

                val canInsert = selectedRows > 0 && selectedCols > 0

                // Grid picker and the size it shows
                val gridPicker: @Composable () -> Unit = {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Grid picker
                        Box(
                            modifier = Modifier
                                .pointerInput(Unit) {
                                    detectTapGestures { offset ->
                                        val col = (offset.x / cellSizePx).toInt().coerceIn(0, MAX_COLS - 1) + 1
                                        val row = (offset.y / cellSizePx).toInt().coerceIn(0, MAX_ROWS - 1) + 1
                                        selectedCols = col
                                        selectedRows = row
                                    }
                                }
                                .pointerInput(Unit) {
                                    detectDragGestures { change, _ ->
                                        change.consume()
                                        val col = (change.position.x / cellSizePx).toInt().coerceIn(0, MAX_COLS - 1) + 1
                                        val row = (change.position.y / cellSizePx).toInt().coerceIn(0, MAX_ROWS - 1) + 1
                                        selectedCols = col
                                        selectedRows = row
                                    }
                                }
                        ) {
                            Column {
                                for (row in 0 until MAX_ROWS) {
                                    Row {
                                        for (col in 0 until MAX_COLS) {
                                            val isSelected = row < selectedRows && col < selectedCols
                                            Box(
                                                modifier = Modifier
                                                    .size(CELL_SIZE)
                                                    .background(
                                                        if (isSelected) EInkTheme.Colors.darkGray else EInkTheme.Colors.background
                                                    )
                                                    .border(
                                                        EInkTheme.ModernDialog.borderWidth,
                                                        EInkTheme.ModernDialog.borderColor
                                                    )
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Size indicator
                        Text(
                            text = if (canInsert) "$selectedRows × $selectedCols" else uiText(R.string.label_select_size),
                            fontSize = EInkTheme.Typography.bodyMedium,
                            fontWeight = if (selectedRows > 0) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (canInsert) EInkTheme.Colors.darkGray else EInkTheme.Colors.gray
                        )
                    }
                }

                // Border colour, cell colour and thickness
                val options: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        TableOptionRow(uiText(R.string.label_border_color)) {
                            BORDER_COLORS.forEach { color ->
                                ColorChoice(color, selectedBorderColor == color) { selectedBorderColor = color }
                            }
                        }
                        TableOptionRow(uiText(R.string.label_cell_color)) {
                            CELL_COLORS.forEach { color ->
                                ColorChoice(color, selectedCellColor == color) { selectedCellColor = color }
                            }
                        }
                        TableOptionRow(uiText(R.string.label_border_thickness)) {
                            THICKNESS_OPTIONS.forEach { thickness ->
                                val isThicknessSelected = selectedThickness == thickness
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .background(
                                            if (isThicknessSelected) EInkTheme.Colors.darkGray else EInkTheme.Colors.background
                                        )
                                        .border(
                                            EInkTheme.ModernDialog.borderWidth,
                                            if (isThicknessSelected) EInkTheme.Colors.darkGray else EInkTheme.ModernDialog.borderColor
                                        )
                                        .noRippleClickable { selectedThickness = thickness },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "${thickness.toInt()}",
                                        fontSize = EInkTheme.Typography.bodySmall,
                                        fontWeight = if (isThicknessSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isThicknessSelected) EInkTheme.Colors.white else EInkTheme.Colors.darkGray
                                    )
                                }
                            }
                        }
                    }
                }

                // Live 3x3 preview
                val preview: @Composable () -> Unit = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = uiText(R.string.label_preview),
                            fontSize = EInkTheme.Typography.bodySmall,
                            color = EInkTheme.Colors.gray
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .border(
                                    selectedThickness.dp,
                                    selectedBorderColor,
                                    RoundedCornerShape(2.dp)
                                )
                        ) {
                            Column {
                                repeat(3) {
                                    Row(modifier = Modifier.weight(1f)) {
                                        repeat(3) {
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .fillMaxHeight()
                                                    .background(selectedCellColor)
                                                    .border(
                                                        (selectedThickness / 2).dp,
                                                        selectedBorderColor
                                                    )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Insert button: the app's disabled look and the reason until a size is picked
                val insert: @Composable () -> Unit = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (!canInsert) DisabledReason(uiText(R.string.dialog_pick_a_size_in_the_grid_first))
                        val shape = RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(EInkTheme.Button.height)
                                .then(
                                    if (canInsert) Modifier.background(EInkTheme.ModernDialog.PrimaryButton.background, shape)
                                    else Modifier.disabledButtonLook(EInkTheme.ModernDialog.cornerRadius)
                                )
                                .noRippleClickable(enabled = canInsert) {
                                    onTableCreated(
                                        selectedRows,
                                        selectedCols,
                                        selectedBorderColor.toArgb(),
                                        selectedThickness,
                                        selectedCellColor.toArgb()
                                    )
                                    onDismiss()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                uiText(R.string.label_insert_table),
                                fontSize = EInkTheme.Typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (canInsert) EInkTheme.Colors.white else EInkTheme.Button.disabledInk
                            )
                        }
                    }
                }

                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    if (maxWidth < TWO_COLUMN_MIN_WIDTH) {
                        // Narrow screens (Palma 3): grid on top, options beside the preview, button below
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(EInkTheme.ModernDialog.padding),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            gridPicker()
                            Spacer(modifier = Modifier.height(16.dp))
                            Box(
                                Modifier
                                    .height(EInkTheme.ModernDialog.borderWidth)
                                    .fillMaxWidth()
                                    .background(EInkTheme.ModernDialog.borderColor)
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                options()
                                preview()
                            }
                            Spacer(modifier = Modifier.height(20.dp))
                            insert()
                        }
                    } else {
                        // Main content - horizontal layout
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(EInkTheme.ModernDialog.padding),
                            horizontalArrangement = Arrangement.spacedBy(24.dp)
                        ) {
                            gridPicker()

                            // Vertical divider
                            Box(
                                Modifier
                                    .width(EInkTheme.ModernDialog.borderWidth)
                                    .height(190.dp)
                                    .background(EInkTheme.ModernDialog.borderColor)
                            )

                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                options()
                                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) { preview() }
                                Spacer(modifier = Modifier.height(12.dp))
                                insert()
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A label with its row of choices. */
@Composable
private fun TableOptionRow(label: String, choices: @Composable RowScope.() -> Unit) {
    Column {
        Text(
            text = label,
            fontSize = EInkTheme.Typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = EInkTheme.ModernDialog.titleColor
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), content = choices)
    }
}

/** One colour circle; the chosen one has a heavier ring. */
@Composable
private fun ColorChoice(color: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(color)
            .border(
                width = if (selected) 2.dp else EInkTheme.ModernDialog.borderWidth,
                color = if (selected) EInkTheme.Colors.darkGray else EInkTheme.ModernDialog.borderColor,
                shape = CircleShape
            )
            .noRippleClickable(onClick = onClick)
    )
}
