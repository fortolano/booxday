package com.boox.day.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.BitmapShader
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.SCREEN_HEIGHT
import com.boox.day.SCREEN_WIDTH
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.model.BackgroundType
import com.boox.day.editor.PageView
import com.boox.day.editor.utils.scaleRect
import com.boox.day.io.getPdfPageCount
import com.boox.day.io.loadBackgroundBitmap
import com.boox.day.utils.logCallStack
import com.onyx.android.sdk.extension.copy
import com.onyx.android.sdk.extension.isNotNull
import com.boox.day.utils.TaggedLog
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private val backgroundsLog = TaggedLog("BackgroundsLog")

const val padding = 0
const val lineHeight = 80
const val dotSize = 6f
const val hexVerticalCount = 26


// Default paint for lines, dots, etc
private val defaultPaint = Paint().apply {
    this.color = Color.GRAY
    this.strokeWidth = 1f
}

// For drawing Hexagons
private val defaultPaintStroke = defaultPaint.copy().apply { this.style = Paint.Style.STROKE }
private val paginationLinePaint = Paint().apply {
    color = Color.RED
    strokeWidth = 4f
    pathEffect = DashPathEffect(floatArrayOf(10f, 5f), 0f)
}

/**
 * Page patterns on the e-ink canvas (9 Dec 2026): black pixels only, nothing grey.
 *
 * The canvas is shown in BOOX's black-and-white handwriting mode (onSurfaceInit), and the print
 * patterns below are thin mid-grey lines. A reader with a BOOX Gen 2 tablet found that only Dotted
 * worked after 1.1.0: a 1-pixel grey line drops to white, or to a few scattered pixels where the
 * screen dithers, while a 6-pixel grey dot keeps some black. Marker ink had the same trouble
 * (useMarkerDots). These are made of whole black pixels, so every refresh mode and every tablet
 * shows them alike: a line is every other pixel along it (it reads as a fine grey line and stays
 * lighter than ink), a dot is 3 x 3 pixels. They sit where the print patterns do, every [lineHeight]
 * page pixels, with no line along the page's top or left edge, so ink written on a line stays on it.
 * Exports keep the print patterns.
 */
internal const val SCREEN_DOT_SIZE = 3

/**
 * Lines and dots start this far into the page, as before: the first line is at [lineHeight], none runs
 * along the top or left edge. Lines still run edge to edge along their own length.
 */
internal const val SCREEN_PATTERN_START = lineHeight / 2

/** The parts patterns are made of, each one [lineHeight]-square tile. */
private enum class PatternPart { ROWS, COLUMNS, DOTS }

private fun patternParts(background: String): List<PatternPart>? = when (background) {
    "lined" -> listOf(PatternPart.ROWS)
    "squared" -> listOf(PatternPart.ROWS, PatternPart.COLUMNS)
    "dotted" -> listOf(PatternPart.DOTS)
    else -> null
}

private val patternShaders = HashMap<PatternPart, BitmapShader>()

private fun patternTile(part: PatternPart): Bitmap {
    val tile = Bitmap.createBitmap(lineHeight, lineHeight, Bitmap.Config.ARGB_8888)
    when (part) {
        PatternPart.ROWS -> for (x in 0 until lineHeight step 2) tile.setPixel(x, 0, Color.BLACK)
        PatternPart.COLUMNS -> for (y in 0 until lineHeight step 2) tile.setPixel(0, y, Color.BLACK)
        PatternPart.DOTS -> {
            val reach = SCREEN_DOT_SIZE / 2
            for (dy in -reach..reach) for (dx in -reach..reach) {
                tile.setPixel(Math.floorMod(dx, lineHeight), Math.floorMod(dy, lineHeight), Color.BLACK)
            }
        }
    }
    return tile
}

private fun patternShader(part: PatternPart): BitmapShader = synchronized(patternShaders) {
    patternShaders.getOrPut(part) { BitmapShader(patternTile(part), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
}

/**
 * Draws [background] for the e-ink canvas (white, then its pattern). False, with nothing drawn, for a
 * background without a screen pattern (Blank): the caller draws it the print way.
 */
internal fun drawScreenPattern(canvas: Canvas, background: String, scroll: Offset, scale: Float): Boolean {
    val parts = patternParts(background) ?: return false
    canvas.drawColor(Color.WHITE)
    // Whole pixels, so the pattern lands on the same pixels every time the page is drawn
    val sx = scroll.x.roundToInt()
    val sy = scroll.y.roundToInt()
    val right = sx + canvas.width / scale
    val bottom = sy + canvas.height / scale
    val fromLeft = max(SCREEN_PATTERN_START, sx).toFloat()
    val fromTop = max(SCREEN_PATTERN_START, sy).toFloat()
    canvas.save()
    canvas.translate(-sx.toFloat(), -sy.toFloat())  // page coordinates: the tiles start at the page's corner
    for (part in parts) {
        val paint = Paint().apply {
            shader = patternShader(part)
            isAntiAlias = false
            isFilterBitmap = false
        }
        when (part) {
            PatternPart.ROWS -> canvas.drawRect(sx.toFloat(), fromTop, right, bottom, paint)
            PatternPart.COLUMNS -> canvas.drawRect(fromLeft, sy.toFloat(), right, bottom, paint)
            PatternPart.DOTS -> canvas.drawRect(fromLeft, fromTop, right, bottom, paint)
        }
    }
    canvas.restore()
    return true
}

fun drawLinedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()

    // white bg
    canvas.drawColor(Color.WHITE)


    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        canvas.drawLine(
            padding.toFloat(),
            y.toFloat() + offset.y,
            (width - padding).toFloat(),
            y.toFloat() + offset.y,
            defaultPaint
        )
    }
}

fun drawDottedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()
    // white bg
    canvas.drawColor(Color.WHITE)


    // dots
    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        for (x in padding..width - padding step lineHeight) {
            canvas.drawOval(
                x.toFloat() + offset.x - dotSize / 2,
                y.toFloat() + offset.y - dotSize / 2,
                x.toFloat() + offset.x + dotSize / 2,
                y.toFloat() + offset.y + dotSize / 2,
                defaultPaint
            )
        }
    }

}

fun drawSquaredBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()

    // white bg
    canvas.drawColor(Color.WHITE)

    // paint

    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        canvas.drawLine(
            padding.toFloat(),
            y.toFloat() + offset.y,
            (width - padding).toFloat(),
            y.toFloat() + offset.y,
            defaultPaint
        )
    }

    for (x in padding..width - padding step lineHeight) {
        canvas.drawLine(
            x.toFloat() + offset.x,
            padding.toFloat(),
            x.toFloat() + offset.x,
            height.toFloat(),
            defaultPaint
        )
    }
}

fun drawHexedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale)
    val width = (canvas.width / scale)

    // background
    canvas.drawColor(Color.WHITE)


    // https://www.redblobgames.com/grids/hexagons/#spacing
    val r = max(width, height) / (hexVerticalCount * 1.5f) * scale
    val hexHeight = r * 2
    val hexWidth = r * sqrt(3f)

    val rows = (height / hexVerticalCount).toInt()
    val cols = (width / hexWidth).toInt() + 1

    for (row in 0..rows) {
        val offsetX = if (row % 2 == 0) 0f else hexWidth / 2
        for (col in 0..cols) {
            val x = col * hexWidth + offsetX - scroll.x.mod(hexWidth) - hexWidth
            val y = row * hexHeight * 0.75f - scroll.y.mod(hexHeight * 1.5f)
            drawHexagon(canvas, x, y, r)
        }
    }
}

fun drawHexagon(canvas: Canvas, centerX: Float, centerY: Float, r: Float) {
    val path = Path()
    for (i in 0..5) {
        val angle = Math.toRadians((30 + 60 * i).toDouble())
        val x = (centerX + r * cos(angle)).toFloat()
        val y = (centerY + r * sin(angle)).toFloat()
        if (i == 0) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
    }
    path.close()
    canvas.drawPath(path, defaultPaintStroke)
}

fun drawBackgroundImages(
    context: Context,
    canvas: Canvas,
    backgroundImage: String,
    scroll: Offset,
    page: PageView? = null,
    scale: Float = 1.0F,
    repeat: Boolean = false,
    authorCanvasWidth: Int? = null,
) {
    try {
        val imageBitmap = when (backgroundImage) {
            "iris" -> {
                val resId = R.drawable.iris
                ImageBitmap.imageResource(context.resources, resId).asAndroidBitmap()
            }

            else -> {
                if (page != null) {
                    page.getOrLoadBackground(backgroundImage, -1, scale)
                } else {
                    loadBackgroundBitmap(backgroundImage, -1, scale)
                }
            }
        }

        if (imageBitmap != null) {
            drawBitmapToCanvas(canvas, imageBitmap, scroll, scale, repeat, authorCanvasWidth)
        } else {
            backgroundsLog.e("Failed to load image from $backgroundImage")
        }
    } catch (e: Exception) {
        backgroundsLog.e("Error loading background image: ${e.message}", e)
    }
}

fun drawTitleBox(canvas: Canvas) {

    // Draw label-like area in center
    val paint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    val borderPaint = Paint().apply {
        color = Color.DKGRAY
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    // This might not be actual width in some situations
    // investigate it, in case of problems
    val canvasHeight = max(SCREEN_WIDTH, SCREEN_HEIGHT)
    val canvasWidth = min(SCREEN_WIDTH, SCREEN_HEIGHT)

    // Dimensions for the label box
    val labelWidth = canvasWidth * 0.8f
    val labelHeight = canvasHeight * 0.25f
    val left = (canvasWidth - labelWidth) / 2
    val top = (canvasHeight - labelHeight) / 2
    val right = left + labelWidth
    val bottom = top + labelHeight

    val rectF = RectF(left, top, right, bottom)
    val cornerRadius = 64f

    canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, paint)
    canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, borderPaint)
}


fun drawPdfPage(
    canvas: Canvas,
    pdfUriString: String,
    pageNumber: Int,
    scroll: Offset,
    page: PageView? = null,
    scale: Float = 1.0f,
    authorCanvasWidth: Int? = null,
) {
    if (pageNumber < 0) {
        backgroundsLog.e("Page number should not be ${pageNumber}, uri: $pdfUriString")
        logCallStack("DrawPdfPage")
        return
    }
    try {
        val imageBitmap = if (page != null) {
            page.getOrLoadBackground(pdfUriString, pageNumber, scale)
        } else {
            // here, if we don't have page, we assume are doing export,
            // so background have to be in better quality
            // (it is scaled down, but still takes whole screen, not like when we render it)
            loadBackgroundBitmap(pdfUriString, pageNumber, 1f)
        }
        if (imageBitmap.isNotNull()) {
            drawBitmapToCanvas(canvas, imageBitmap, scroll, scale, false, authorCanvasWidth)
        }

    } catch (e: Exception) {
        backgroundsLog.e("drawPdfPage: Failed to render PDF", e)
    }
}

/**
 * Target canvas width (px) for image/PDF backgrounds: preserves the authoring page's width so
 * synced 1:1 handwriting stays aligned with templates across different BOOX screen sizes.
 */
internal fun resolveBackgroundWidthPx(
    authorCanvasWidth: Int?,
    fallbackScreenWidth: Int = SCREEN_WIDTH,
    fallbackScreenHeight: Int = SCREEN_HEIGHT
): Int = authorCanvasWidth?.takeIf { it > 0 } ?: min(fallbackScreenWidth, fallbackScreenHeight)

fun drawBitmapToCanvas(
    canvas: Canvas,
    imageBitmap: Bitmap,
    scroll: Offset,
    scale: Float,
    repeat: Boolean,
    authorCanvasWidth: Int? = null,
) {
    canvas.drawColor(Color.WHITE)
    val imageWidth = imageBitmap.width
    val imageHeight = imageBitmap.height


//    val canvasWidth = canvas.width
    val canvasHeight = canvas.height
    val widthOnCanvas = resolveBackgroundWidthPx(authorCanvasWidth)

    val scaleFactor = widthOnCanvas.toFloat() / imageWidth
    val scaledHeight = (imageHeight * scaleFactor).toInt()

    // TODO: It's working, but its not nice -- do it in better style.
    // Draw the first image, considering the scroll offset
    val srcTop = Offset(
        (scroll.x / scaleFactor).coerceAtLeast(0f),
        ((scroll.y / scaleFactor) % imageHeight).coerceAtLeast(0f)
    )
    val rectOnImage = Rect(0, srcTop.y.toInt(), imageWidth, imageHeight)
    val rectOnCanvas = Rect(
        -scroll.x.toInt(),
        0,
        widthOnCanvas - scroll.x.toInt(),
        ((imageHeight - srcTop.y) * scaleFactor).toInt()
    )

    var filledHeight = 0
    if (repeat || scroll.y < canvasHeight) {
        canvas.drawBitmap(imageBitmap, rectOnImage, rectOnCanvas, null)
        filledHeight = rectOnCanvas.bottom
    }
    // TODO: Should we also repeat horizontally?

    if (repeat) {
        var currentTop = filledHeight
        val srcRect = Rect(0, 0, imageWidth, imageHeight)
        while (currentTop < canvasHeight / scale) {

            val dstRect = Rect(
                -scroll.x.toInt(),
                currentTop,
                widthOnCanvas - scroll.x.toInt(),
                currentTop + scaledHeight
            )
            canvas.drawBitmap(imageBitmap, srcRect, dstRect, null)
            currentTop += scaledHeight
        }
    }
}

fun drawBg(
    context: Context,
    canvas: Canvas,
    backgroundType: BackgroundType,
    background: String,
    scroll: Offset = Offset.Zero,
    scale: Float = 1f, // When exporting, we change scale of canvas. therefore canvas.width/height is scaled
    page: PageView? = null,
    clipRect: Rect? = null, // before the scaling
    authorCanvasWidth: Int? = null,
    forScreen: Boolean = false // the e-ink canvas: patterns of black pixels (drawScreenPattern)
) {
    clipRect?.let {
        canvas.save()
        canvas.clipRect(scaleRect(it, scale))
    }
    val effectiveAuthorWidth = authorCanvasWidth ?: page?.pageFromDb?.authorCanvasWidth
    when (backgroundType) {
        is BackgroundType.Image -> {
            drawBackgroundImages(context, canvas, background, scroll, page, scale, authorCanvasWidth = effectiveAuthorWidth)
        }

        is BackgroundType.ImageRepeating -> {
            drawBackgroundImages(context, canvas, background, scroll, page, scale, true, authorCanvasWidth = effectiveAuthorWidth)
        }

        is BackgroundType.CoverImage -> {
            drawBackgroundImages(context, canvas, background, Offset.Zero, page, scale, authorCanvasWidth = effectiveAuthorWidth)
            drawTitleBox(canvas)
        }

        is BackgroundType.AutoPdf -> {
            if (page == null) return
            val pageNumber = page.currentPageNumber
            if (0 <= pageNumber && pageNumber < getPdfPageCount(background)) drawPdfPage(
                canvas, background, pageNumber, scroll, page, scale, authorCanvasWidth = effectiveAuthorWidth
            )
            else {
                backgroundsLog.w("Page number $pageNumber is out of bounds")
                canvas.drawColor(Color.WHITE)
            }
        }

        is BackgroundType.Pdf -> {
            drawPdfPage(canvas, background, backgroundType.page, scroll, page, scale, authorCanvasWidth = effectiveAuthorWidth)
        }

        is BackgroundType.Native -> {
            if (!forScreen || !drawScreenPattern(canvas, background, scroll, scale)) when (background) {
                "blank" -> canvas.drawColor(Color.WHITE)
                "dotted" -> drawDottedBg(canvas, scroll, scale)
                "lined" -> drawLinedBg(canvas, scroll, scale)
                "squared" -> drawSquaredBg(canvas, scroll, scale)
                "hexed" -> drawHexedBg(canvas, scroll, scale)
                else -> {
                    throw IllegalArgumentException("Unknown background type: $background")
                }
            }
        }
    }
    if (GlobalAppSettings.current.visualizePdfPagination) {
        drawPaginationLine(canvas, scroll, scale)
    }
    if (clipRect != null) {
        canvas.restore()
    }
}

fun drawPaginationLine(canvas: Canvas, scroll: Offset, scale: Float) {
    val textPaint = Paint().apply {
        color = Color.BLACK
        textSize = 24f
        isAntiAlias = true
    }

    // A4 paper ratio (height/width in portrait)
    val a4Ratio = 297f / 210f
    val screenWidth = min(SCREEN_HEIGHT, SCREEN_WIDTH)
    val pageHeight = screenWidth * a4Ratio

    // Convert scroll position to canvas coordinates
    // Calculate current page number (1-based)
    val currentPage = floor(scroll.y / pageHeight).toInt() + 1

    // Calculate position of first page break
    var yPos = (currentPage * pageHeight) - scroll.y

    var pageNum = currentPage
    while (yPos < canvas.height / scale) {
        if (yPos >= 0) { // Only draw visible lines
            val yPosScaled = yPos
            canvas.drawLine(
                0f, yPosScaled, screenWidth.toFloat(), yPosScaled, paginationLinePaint
            )

            // Draw page number label (offset slightly below the line)
            canvas.drawText(
                uiText(R.string.label_subpage, pageNum + 1), 20f - scroll.x, yPosScaled + 30f, textPaint
            )
        } else {
            backgroundsLog.d("Skipping line at $yPos (above visible area)")
        }
        yPos += pageHeight
        pageNum++
    }
}