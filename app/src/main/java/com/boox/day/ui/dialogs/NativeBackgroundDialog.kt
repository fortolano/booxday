package com.boox.day.ui.dialogs

import com.boox.day.R
import com.boox.day.i18n.uiText
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.KvProxy
import com.boox.day.data.model.PageBackgrounds
import com.boox.day.editor.drawing.SCREEN_PATTERN_START
import com.boox.day.editor.drawing.drawScreenPattern
import com.boox.day.editor.drawing.lineHeight
import com.boox.day.ui.ScreenCentre
import com.boox.day.ui.components.DialogCloseButton
import com.boox.day.ui.noRippleClickable
import com.boox.day.ui.theme.EInkTheme
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Page background (Insert → Background), redesigned 9 Dec 2026.
 *
 * Each swatch is the page's own pattern at real size, drawn by the canvas's code (drawScreenPattern),
 * with a few loops of ink on it, so what you pick is what the page shows. The selected one has a heavy
 * black frame, a check badge and a bold name: all solid black, so it reads in every refresh mode.
 * A tap sets this page and closes; with "Also use for new pages" on (the default) it is also what
 * new memo pages start with.
 */
@Composable
fun NativeBackgroundDialog(
    currentBackground: String,
    onBackgroundSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var applyToNew by remember { mutableStateOf(PageBackgrounds.appliesToNewPages(context)) }
    var newPageBackground by remember { mutableStateOf(PageBackgrounds.forNewPage()) }

    fun useForNewPages(key: String) {
        newPageBackground = key
        if (GlobalAppSettings.current.defaultNativeTemplate != key) {
            KvProxy(context).setAppSettings(GlobalAppSettings.current.copy(defaultNativeTemplate = key))
        }
    }

    Popup(
        popupPositionProvider = ScreenCentre,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true)
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            PageBackgroundCard(
                currentBackground = currentBackground,
                applyToNew = applyToNew,
                newPageBackground = newPageBackground,
                onPick = { key ->
                    if (applyToNew) useForNewPages(key)
                    onBackgroundSelected(key)
                },
                onToggleNewPages = {
                    applyToNew = !applyToNew
                    PageBackgrounds.setAppliesToNewPages(context, applyToNew)
                    // Ticking it takes this page's background for new pages at once: closing with
                    // the X must not lose it
                    if (applyToNew && PageBackgrounds.choices.any { it.key == currentBackground }) {
                        useForNewPages(currentBackground)
                    }
                },
                onClose = onDismiss
            )
        }
    }
}

/** The window's card: title, the four swatches, and "Also use for new pages". */
@Composable
internal fun PageBackgroundCard(
    currentBackground: String,
    applyToNew: Boolean,
    newPageBackground: String,
    onPick: (String) -> Unit,
    onToggleNewPages: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth(EInkTheme.ModernDialog.widthFraction)
            .widthIn(max = 640.dp)
            .background(EInkTheme.Colors.white, RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius))
            .border(
                EInkTheme.ModernDialog.borderWidth,
                EInkTheme.Colors.primary,
                RoundedCornerShape(EInkTheme.ModernDialog.cornerRadius)
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = EInkTheme.ModernDialog.padding, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                uiText(R.string.label_page_background),
                fontWeight = FontWeight.Bold,
                fontSize = EInkTheme.ModernDialog.titleFontSize,
                color = EInkTheme.Colors.primary,
                modifier = Modifier.weight(1f)
            )
            DialogCloseButton(onClose = onClose)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(EInkTheme.Colors.primary))

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = EInkTheme.ModernDialog.padding,
                    end = EInkTheme.ModernDialog.padding,
                    top = EInkTheme.ModernDialog.padding,
                    bottom = 8.dp
                ),
            contentAlignment = Alignment.Center
        ) {
            val grid = swatchGrid(maxWidth)
            Column(verticalArrangement = Arrangement.spacedBy(SWATCH_GAP)) {
                PageBackgrounds.choices.chunked(grid.perRow).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(SWATCH_GAP)) {
                        row.forEach { choice ->
                            BackgroundSwatch(
                                choice = choice,
                                selected = currentBackground == choice.key,
                                width = grid.width,
                                onClick = { onPick(choice.key) }
                            )
                        }
                    }
                }
            }
        }

        NewPagesRow(checked = applyToNew, newPageBackground = newPageBackground, onToggle = onToggleNewPages)
    }
}

private val SWATCH_GAP = 12.dp
private val SWATCH_MAX_WIDTH = 132.dp
/** Narrower than this and the four go in two rows: a swatch must show a few lines of its pattern. */
private val SWATCH_MIN_WIDTH_IN_ROW_OF_FOUR = 96.dp

private class SwatchGrid(val perRow: Int, val width: Dp)

private fun swatchGrid(available: Dp): SwatchGrid {
    val count = PageBackgrounds.choices.size
    val inOneRow = (available - SWATCH_GAP * (count - 1)) / count
    val perRow = if (inOneRow >= SWATCH_MIN_WIDTH_IN_ROW_OF_FOUR) count else 2
    val width = (available - SWATCH_GAP * (perRow - 1)) / perRow
    return SwatchGrid(perRow, if (width < SWATCH_MAX_WIDTH) width else SWATCH_MAX_WIDTH)
}

@Composable
private fun BackgroundSwatch(
    choice: PageBackgrounds.Choice,
    selected: Boolean,
    width: Dp,
    onClick: () -> Unit
) {
    val height = width * 4 / 3  // a page, upright
    val density = LocalDensity.current
    val widthPx = with(density) { width.roundToPx() }
    val heightPx = with(density) { height.roundToPx() }
    // One pixel of the bitmap to one pixel of the screen: the pattern exactly as the page draws it
    val image = remember(choice.key, widthPx, heightPx) { swatchBitmap(choice.key, widthPx, heightPx).asImageBitmap() }
    val shape = RoundedCornerShape(6.dp)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(width)
            .noRippleClickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                role = Role.RadioButton
                this.selected = selected
                contentDescription = choice.name
                if (selected) stateDescription = uiText(R.string.label_selected_3)
            }
    ) {
        Box(modifier = Modifier.size(width, height)) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.None,
                modifier = Modifier.matchParentSize().clip(shape)
            )
            Box(
                Modifier
                    .matchParentSize()
                    .border(if (selected) 3.dp else 1.dp, EInkTheme.Colors.primary, shape)
            )
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .size(26.dp)
                        .background(EInkTheme.Colors.primary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = EInkTheme.Colors.white,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Text(
            text = choice.name,
            fontSize = EInkTheme.Typography.bodyLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = EInkTheme.Colors.primary,
            modifier = Modifier.padding(top = 8.dp)
        )
    }
}

@Composable
private fun NewPagesRow(checked: Boolean, newPageBackground: String, onToggle: () -> Unit) {
    val note = if (newPageBackground == "blank") uiText(R.string.dialog_new_memo_pages_start_blank)
    else uiText(R.string.dialog_new_memo_pages_start_with, PageBackgrounds.nameOf(newPageBackground))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = EInkTheme.Global.touchTarget)
            .noRippleClickable(onClick = onToggle)
            .semantics(mergeDescendants = true) {
                role = Role.Checkbox
                stateDescription = if (checked) uiText(R.string.label_on_4) else uiText(R.string.label_off_2)
            }
            .padding(
                start = EInkTheme.ModernDialog.padding,
                end = EInkTheme.ModernDialog.padding,
                top = 4.dp,
                bottom = EInkTheme.ModernDialog.padding
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .background(if (checked) EInkTheme.Colors.primary else EInkTheme.Colors.white, RoundedCornerShape(4.dp))
                .border(2.dp, EInkTheme.Colors.primary, RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = EInkTheme.Colors.white,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column {
            Text(
                text = uiText(R.string.dialog_also_use_for_new_pages),
                fontSize = EInkTheme.Typography.bodyLarge,
                color = EInkTheme.Colors.primary
            )
            Text(
                text = note,
                fontSize = EInkTheme.Typography.bodySmall,
                color = EInkTheme.Colors.primary
            )
        }
    }
}

/**
 * A swatch: white, the page's own pattern at its real size (the first line half a step from the top,
 * like everywhere on the page), and a short line of ink loops sitting on the second line.
 */
internal fun swatchBitmap(background: String, widthPx: Int, heightPx: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(widthPx.coerceAtLeast(1), heightPx.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.WHITE)
    val start = SCREEN_PATTERN_START.toFloat()
    drawScreenPattern(canvas, background, Offset(start, start), 1f)
    drawInkSample(canvas, widthPx, baseline = start + lineHeight)
    return bitmap
}

/** A few loops of handwriting ("lele…"), as wide as the swatch allows. */
private fun drawInkSample(canvas: Canvas, widthPx: Int, baseline: Float) {
    val margin = SCREEN_PATTERN_START * 0.5f
    val step = 6.5f            // forward travel per radian: one loop is about 41 px, 3.5 mm at 300 ppi
    val swing = 11f            // more than step, so each stroke loops back at its top
    val loopWidth = (2 * PI * step).toFloat()
    val loops = ((widthPx - 2 * margin - 16f) / loopWidth).toInt().coerceIn(2, 4)
    val heights = floatArrayOf(52f, 26f)  // tall and short loops in turn
    val path = Path()
    val x0 = margin + 8f
    path.moveTo(x0 - 8f, baseline + 3f)
    path.lineTo(x0, baseline)
    var t = 0.0
    val end = 2 * PI * loops
    while (t <= end) {
        val loopHeight = heights[min((t / (2 * PI)).toInt(), loops - 1) % heights.size]
        val x = x0 + step * t + swing * sin(t)
        val y = baseline - loopHeight * (1 - cos(t)) / 2
        path.lineTo(x.toFloat(), y.toFloat())
        t += 0.05
    }
    path.lineTo((x0 + step * end + 10).toFloat(), baseline - 6f)
    val ink = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isAntiAlias = true
    }
    canvas.drawPath(path, ink)
}
