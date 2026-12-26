package com.boox.day.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.ui.theme.EInkTheme
import androidx.core.graphics.toRect
import androidx.core.graphics.withClip
import androidx.core.net.toUri
import com.boox.day.data.datastore.GlobalAppSettings
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.boox.day.data.db.Attachment
import com.boox.day.data.db.Image
import com.boox.day.data.db.TextAnnotation
import com.boox.day.data.db.getBackgroundType
import com.boox.day.data.model.BackgroundType
import com.boox.day.editor.PageView
import com.boox.day.editor.utils.boundsIntersect
import com.boox.day.editor.utils.getDominantRowIndex
import com.boox.day.editor.utils.imageBounds
import com.boox.day.editor.utils.plus
import com.boox.day.io.uriToBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.boox.day.ui.showHint
import com.boox.day.utils.TaggedLog

private val pageDrawingLog = TaggedLog("PageDrawingLog")

// Width and height are zero for the original decode. The editor can keep several
// smaller placements of the same photo without reusing one for a larger output.
private data class ImageKey(val uri: String, val revision: Long, val width: Int = 0, val height: Int = 0)

private val imageBitmapCache = object : LruCache<ImageKey, Bitmap>(
    (Runtime.getRuntime().maxMemory() / 8).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
) {
    override fun sizeOf(key: ImageKey, bitmap: Bitmap): Int = bitmap.allocationByteCount
}

internal fun imageCacheBytes(): Int = imageBitmapCache.size()

// Drop references only. An export, selection or redraw may still hold these pixels.
fun clearImageCache() {
    imageBitmapCache.evictAll()
    pageDrawingLog.d("Image bitmap cache cleared")
}

/**
 * Removes a specific image from the cache (e.g., when image is deleted).
 */
fun removeImageFromCache(uri: String) {
    imageBitmapCache.snapshot().keys.filter { it.uri == uri }.forEach { imageBitmapCache.remove(it) }
}

// Selection and zoom need reusable source pixels. A one-time output must not
// evict the smaller copy a user is currently writing on.
enum class ImageTarget { PAGE_SIZE, ORIGINAL, EXPORT }

private val imageLoader = Dispatchers.IO.limitedParallelism(1)

/** Prepare the same pixels the editor will use, outside the page bitmap lock. */
internal suspend fun primeVisibleImages(
    context: Context, images: List<Image>, pageArea: Rect, target: ImageTarget
) {
    withContext(imageLoader) {
        for (image in images) {
            ensureActive()
            if (imageBounds(image).toRect().intersect(pageArea)) imageBitmap(context, image, target)
        }
    }
}

private fun imageBitmap(context: Context, image: Image, target: ImageTarget): Bitmap? {
    val atPageSize = target == ImageTarget.PAGE_SIZE
    val uri = image.uri?.takeIf { it.isNotEmpty() } ?: return null
    val source = ImageKey(uri, image.updatedAt.time)
    val placement = source.copy(width = image.width, height = image.height)
    if (atPageSize) imageBitmapCache.get(placement)?.let { return it }

    val cached = imageBitmapCache.get(source)
    val bitmap = cached ?: decodeSoftwareImage(context, uri) ?: return null
    // Scale once so partial redraws sample the same pixels. Never upscale for the cache,
    // pre-scale wide-gamut pixels, or allocate from unchecked imported dimensions.
    if (atPageSize && image.width in 1..bitmap.width && image.height in 1..bitmap.height &&
        image.width.toLong() * image.height * 2 <= bitmap.width.toLong() * bitmap.height &&
        bitmap.colorSpace?.isSrgb == true) {
        val fitted = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        Canvas(fitted).drawBitmap(bitmap, null, Rect(0, 0, image.width, image.height), null)
        // Only a private decode can be recycled. A cached source can have other readers.
        if (cached == null) bitmap.recycle() else imageBitmapCache.remove(source)
        if (fitted.allocationByteCount <= imageBitmapCache.maxSize()) imageBitmapCache.put(placement, fitted)
        return fitted
    }

    // A high-resolution export shouldn't replace the page's small working copies.
    if (cached == null && bitmap.allocationByteCount <= imageBitmapCache.maxSize() &&
        (target != ImageTarget.EXPORT || imageBitmapCache.get(placement) == null)) {
        imageBitmapCache.put(source, bitmap)
    }
    return bitmap
}

private fun decodeSoftwareImage(context: Context, uri: String): Bitmap? {
    val decoded = uriToBitmap(context, uri.toUri()) ?: return null
    if (decoded.config == Bitmap.Config.ARGB_8888 && decoded.isMutable) return decoded
    return decoded.copy(Bitmap.Config.ARGB_8888, true).also { decoded.recycle() }
}

/** Only the unscaled editor can use a fitted image. Selection, zoom and exports use source pixels. */
fun drawImage(
    context: Context, canvas: Canvas, image: Image, offset: Offset, target: ImageTarget = ImageTarget.ORIGINAL
): Boolean {
    val softwareBitmap = imageBitmap(context, image, target) ?: return false

    val rectOnImage = Rect(0, 0, softwareBitmap.width, softwareBitmap.height)
    val rectOnCanvas =
        Rect(image.x, image.y, image.x + image.width, image.y + image.height) + offset
    // Draw the bitmap on the canvas
    canvas.drawBitmap(softwareBitmap, rectOnImage, rectOnCanvas, null)

    pageDrawingLog.i("Image drawn successfully!")
    return true
}


/**
 * Gets the drawable resource ID for a given file type.
 */
private fun getFileIconResourceId(fileType: String): Int {
    return when (fileType.lowercase()) {
        // Documents
        "pdf" -> com.boox.day.R.drawable.ic_file_pdf
        "doc", "docx", "odt", "rtf" -> com.boox.day.R.drawable.ic_file_document
        "txt", "md", "log", "json", "xml", "html", "css", "js", "kt", "java", "py" -> com.boox.day.R.drawable.ic_file_text

        // Audio
        "mp3", "wav", "flac", "aac", "ogg", "m4a", "wma" -> com.boox.day.R.drawable.ic_file_audio

        // Ebooks
        "epub", "mobi", "azw3", "djvu", "cbz", "cbr" -> com.boox.day.R.drawable.ic_file_text

        // Default fallback
        else -> com.boox.day.R.drawable.ic_file_generic
    }
}

/**
 * Draws an attachment chip onto the canvas.
 * Attachments are rendered as clickable chips with a file-type icon and display name.
 *
 * @param canvas The Canvas object where the attachment will be drawn.
 * @param attachment The Attachment object containing details (position, display name, file type).
 * @param offset The offset used to adjust the drawing position relative to scroll.
 */
fun drawAttachment(canvas: Canvas, attachment: Attachment, offset: Offset, context: Context? = null) {
    val chipX = attachment.x + offset.x
    val chipY = attachment.y + offset.y
    val chipWidth = attachment.width.toFloat()
    val chipHeight = attachment.height.toFloat()

    // Colors
    val bgColor = Color.WHITE
    val borderColor = Color.parseColor("#999999") // Medium gray border
    val iconBgColor = Color.parseColor("#F5F5F5") // Light gray icon background
    val textColor = Color.parseColor("#333333") // Dark gray text
    val badgeColor = Color.parseColor("#666666") // Medium gray for badge

    // Background paint (white fill)
    val bgPaint = Paint().apply {
        color = bgColor
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    // Border paint (subtle gray stroke)
    val borderPaint = Paint().apply {
        color = borderColor
        style = Paint.Style.STROKE
        strokeWidth = 2f
        isAntiAlias = true
    }

    // Icon background paint
    val iconBgPaint = Paint().apply {
        color = iconBgColor
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    // Text paint for display name
    val textPaint = Paint().apply {
        color = textColor
        textSize = 32f
        isAntiAlias = true
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }

    // Badge text paint (file extension)
    val badgePaint = Paint().apply {
        color = badgeColor
        textSize = 22f
        isAntiAlias = true
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    val rect = RectF(chipX, chipY, chipX + chipWidth, chipY + chipHeight)
    val cornerRadius = 16f

    // Draw chip background and border
    canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
    canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

    // Draw icon area background (left side)
    val iconAreaWidth = 85f
    val iconAreaRect = RectF(chipX, chipY, chipX + iconAreaWidth, chipY + chipHeight)
    val iconAreaPath = android.graphics.Path().apply {
        addRoundRect(iconAreaRect, floatArrayOf(cornerRadius, cornerRadius, 0f, 0f, 0f, 0f, cornerRadius, cornerRadius), android.graphics.Path.Direction.CW)
    }
    canvas.drawPath(iconAreaPath, iconBgPaint)

    // Draw vertical separator line
    val separatorPaint = Paint().apply {
        color = borderColor
        strokeWidth = 1f
    }
    canvas.drawLine(chipX + iconAreaWidth, chipY + 8f, chipX + iconAreaWidth, chipY + chipHeight - 8f, separatorPaint)

    // Draw file type icon
    val iconSize = 50
    val iconLeft = (chipX + (iconAreaWidth - iconSize) / 2f).toInt()
    val iconTop = (chipY + (chipHeight - iconSize) / 2f).toInt()

    if (context != null) {
        try {
            val iconResId = getFileIconResourceId(attachment.fileType)
            val drawable = androidx.core.content.ContextCompat.getDrawable(context, iconResId)
            drawable?.let {
                it.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                it.setTint(Color.parseColor("#444444"))
                it.draw(canvas)
            }
        } catch (e: Exception) {
            // Fallback to generic icon
            try {
                val drawable = androidx.core.content.ContextCompat.getDrawable(context, com.boox.day.R.drawable.ic_file_generic)
                drawable?.let {
                    it.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                    it.setTint(Color.parseColor("#444444"))
                    it.draw(canvas)
                }
            } catch (e2: Exception) {
                // Final fallback - draw nothing
            }
        }
    }

    // Text area calculations
    val textStartX = chipX + iconAreaWidth + 14f
    val textAreaWidth = (chipWidth - iconAreaWidth - 28f) * 1.1f

    // Draw display name (truncated if needed)
    val displayText = truncateTextForWidth(attachment.displayName, textPaint, textAreaWidth)
    val textY = chipY + (chipHeight / 2f) + (textPaint.textSize / 3f) - 6f
    canvas.drawText(displayText, textStartX, textY, textPaint)

    // Draw file type badge in top-right corner
    val fileExt = attachment.fileType.uppercase()
    if (fileExt.isNotEmpty() && fileExt != "FILE") {
        val badgeText = if (fileExt.length > 4) fileExt.take(4) else fileExt
        val badgeWidth = badgePaint.measureText(badgeText) + 16f
        val badgeHeight = 24f
        val badgeX = chipX + chipWidth - badgeWidth - 10f
        val badgeY = chipY + 8f

        // Badge background
        val badgeBgPaint = Paint().apply {
            color = Color.parseColor("#E8E8E8")
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        val badgeRect = RectF(badgeX, badgeY, badgeX + badgeWidth, badgeY + badgeHeight)
        canvas.drawRoundRect(badgeRect, 6f, 6f, badgeBgPaint)

        // Badge text
        val badgeTextX = badgeX + 8f
        val badgeTextY = badgeY + badgeHeight - 6f
        canvas.drawText(badgeText, badgeTextX, badgeTextY, badgePaint)
    }
}

/**
 * Truncates text to fit within a specified width, adding ellipsis if needed.
 */
private fun truncateTextForWidth(text: String, paint: Paint, maxWidth: Float): String {
    if (paint.measureText(text) <= maxWidth) {
        return text
    }

    val ellipsis = "..."
    val ellipsisWidth = paint.measureText(ellipsis)
    val availableWidth = maxWidth - ellipsisWidth

    var truncated = text
    while (truncated.isNotEmpty() && paint.measureText(truncated) > availableWidth) {
        truncated = truncated.dropLast(1)
    }

    return truncated + ellipsis
}

/**
 * Returns the bounds of an attachment as a RectF.
 */
fun attachmentBounds(attachment: Attachment): RectF {
    return RectF(
        attachment.x.toFloat(),
        attachment.y.toFloat(),
        (attachment.x + attachment.width).toFloat(),
        (attachment.y + attachment.height).toFloat()
    )
}


fun drawDebugRectWithLabels(
    canvas: Canvas,
    rect: RectF,
    rectColor: Int = Color.RED,
    labelColor: Int = Color.BLUE
) {
    val rectPaint = Paint().apply {
        color = rectColor
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    pageDrawingLog.w("Drawing debug rect $rect")
    // Draw rectangle outline
    canvas.drawRect(rect, rectPaint)

    // Setup label paint
    val labelPaint = Paint().apply {
        color = labelColor
        textAlign = Paint.Align.LEFT
        textSize = 40f
        isAntiAlias = true
    }

    // Helper to format text
    fun format(x: Float, y: Float) = "(${x.toInt()}, ${y.toInt()})"

    val topLeftLabel = format(rect.left, rect.top)
    val topRightLabel = format(rect.right, rect.top)
    val bottomLeftLabel = format(rect.left, rect.bottom)
    val bottomRightLabel = format(rect.right, rect.bottom)

    val topRightTextWidth = labelPaint.measureText(topRightLabel)
    val bottomRightTextWidth = labelPaint.measureText(bottomRightLabel)

    // Draw coordinate labels at corners
    canvas.drawText(topLeftLabel, rect.left + 8f, rect.top + labelPaint.textSize, labelPaint)
    canvas.drawText(
        topRightLabel,
        rect.right - topRightTextWidth - 8f,
        rect.top + labelPaint.textSize,
        labelPaint
    )
    canvas.drawText(bottomLeftLabel, rect.left + 8f, rect.bottom - 8f, labelPaint)
    canvas.drawText(
        bottomRightLabel,
        rect.right - bottomRightTextWidth - 8f,
        rect.bottom - 8f,
        labelPaint
    )
}


/**
 * Draw a single text annotation on the canvas.
 * Rendering priority:
 * 1. If spans field is not null -> use RichTextConverter.toSpanned()
 * 2. Else if sourceFormat is markdown -> use MarkdownHelper (legacy)
 * 3. Else -> plain text
 */
fun drawTextAnnotation(canvas: Canvas, annotation: TextAnnotation, scroll: Offset) {
    val textPaint = TextPaint().apply {
        isAntiAlias = true
        textSize = annotation.fontSize
        color = annotation.textColor
        typeface = getTypeface(annotation.fontFamily, annotation.fontWeight, annotation.fontStyle)
    }

    val screenX = annotation.x - scroll.x
    val screenY = annotation.y - scroll.y
    val textWidth = (annotation.width - annotation.padding * 2).toInt()

    if (textWidth <= 0 || annotation.content.isEmpty()) return

    // Draw background if not transparent
    if (annotation.backgroundColor != Color.TRANSPARENT && annotation.backgroundColor != 0) {
        val bgPaint = Paint().apply {
            color = annotation.backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawRect(
            screenX, screenY,
            screenX + annotation.width, screenY + annotation.height,
            bgPaint
        )
    }

    // Draw text with appropriate formatting
    val alignment = when (annotation.textAlign) {
        "center" -> Layout.Alignment.ALIGN_CENTER
        "right" -> Layout.Alignment.ALIGN_OPPOSITE
        else -> Layout.Alignment.ALIGN_NORMAL
    }

    // Rendering priority:
    // 1. Use stored spans if available (new rich text system)
    // 2. Fall back to Markwon for markdown sourceFormat (legacy)
    // 3. Plain text otherwise
    val textContent: CharSequence = when {
        !annotation.spans.isNullOrEmpty() -> {
            // New rich text system - use stored spans
            RichTextConverter.jsonToSpanned(annotation.content, annotation.spans, annotation.fontSize)
        }
        annotation.sourceFormat == "markdown" && MarkdownHelper.isInitialized() -> {
            // Legacy markdown rendering
            MarkdownHelper.toSpanned(annotation.content)
        }
        else -> {
            // Plain text
            annotation.content
        }
    }

    val staticLayout = StaticLayout.Builder
        .obtain(textContent, 0, textContent.length, textPaint, textWidth)
        .setAlignment(alignment)
        .setIncludePad(true)
        .build()

    canvas.save()
    canvas.translate(screenX + annotation.padding, screenY + annotation.padding)
    staticLayout.draw(canvas)
    canvas.restore()
}

private fun getTypeface(family: String, weight: Int, style: String): Typeface {
    val baseTypeface = when (family.lowercase()) {
        "serif" -> Typeface.SERIF
        "monospace" -> Typeface.MONOSPACE
        else -> Typeface.SANS_SERIF
    }

    val typefaceStyle = when {
        weight >= 700 && style == "italic" -> Typeface.BOLD_ITALIC
        weight >= 700 -> Typeface.BOLD
        style == "italic" -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }

    return Typeface.create(baseTypeface, typefaceStyle)
}

/**
 * Geometry and style for Tasks horizontal ruled lines rendered directly into [PageView.windowedBitmap].
 *
 * Drawing Tasks ruled lines on the canvas surface (just like Memos' lined background) instead of
 * in a separate Compose overlay above the SurfaceView eliminates SurfaceFlinger layer blending
 * and Speed-mode gray re-dithering over live pen strokes, and keeps handwritten ink cleanly on
 * top of the ruled lines. Null for Memos pages (zero overhead).
 */
data class TasksRuledLinesSpec(
    val rowCount: Int,
    val rowsHeightPx: Float,
    val topOffsetPx: Float,
    val leftInsetPx: Float,
    val lineColorArgb: Int,
    val strokeWidthPx: Float
)

/**
 * Where the Tasks row lines go, in whole pixels. The canvas and the control column (checkbox, priority,
 * card) both draw from these numbers, so each line runs straight across both. Before, the column put
 * its line inside the bottom of each row and the canvas centred its own on the row edge, each rounding
 * its own way, and the two were 1 to 3 px apart on every tablet (owner, 8 Dec 2026).
 */
object TaskRuleLines {
    /** Line thickness in whole pixels, at least one. */
    fun thickness(strokePx: Float): Int = kotlin.math.round(strokePx).toInt().coerceAtLeast(1)

    /** Top pixel of the line under each row, the line centred on the row edge and kept inside [maxBottomPx]. */
    fun tops(rowCount: Int, rowsHeightPx: Float, topOffsetPx: Float, strokePx: Float, maxBottomPx: Float): IntArray {
        if (rowCount <= 0 || rowsHeightPx <= topOffsetPx) return IntArray(0)
        val t = thickness(strokePx)
        val rowHeight = (rowsHeightPx - topOffsetPx) / rowCount
        val lastTop = kotlin.math.floor(maxBottomPx).toInt() - t
        return IntArray(rowCount) { i ->
            val edge = topOffsetPx + (i + 1) * rowHeight
            kotlin.math.round(edge - t / 2f).toInt().coerceAtMost(lastTop)
        }
    }

    fun tops(spec: TasksRuledLinesSpec, maxBottomPx: Float): IntArray =
        tops(spec.rowCount, spec.rowsHeightPx, spec.topOffsetPx, spec.strokeWidthPx, maxBottomPx)
}

/**
 * Draws the horizontal Tasks row separator lines directly onto [canvas] in page coordinates, as whole
 * pixel rows ([TaskRuleLines]) so they meet the control column's lines exactly.
 */
fun drawTasksRuledLines(
    canvas: Canvas,
    spec: TasksRuledLinesSpec?,
    zoomLevel: Float = 1f
) {
    if (spec == null || spec.rowCount <= 0 || spec.rowsHeightPx <= spec.topOffsetPx) return
    val safeZoom = zoomLevel.takeIf { it > 0f } ?: 1f
    val paint = Paint().apply {
        color = spec.lineColorArgb
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    val right = (canvas.width / safeZoom).coerceAtLeast(spec.leftInsetPx)
    val t = TaskRuleLines.thickness(spec.strokeWidthPx)
    // The same bottom limit as the control column (the rows), unless the canvas ends first
    for (top in TaskRuleLines.tops(spec, minOf(spec.rowsHeightPx, canvas.height / safeZoom))) {
        canvas.drawRect(spec.leftInsetPx, top.toFloat(), right, (top + t).toFloat(), paint)
    }
}

/**
 * A ticked task's strike-through, through the middle of its handwriting, in the same light grey as
 * the handwriting (the owner, 8 Dec 2026). Drawn here with the ink and over it, not as a line in a
 * Compose layer above the canvas: on the Go 6 such a thin grey line came out black whatever its
 * colour, while ink drawn into the page keeps its grey. Rows with no ink get no line here.
 */
fun drawCompletedStrikes(canvas: Canvas, page: PageView, zoomLevel: Float = 1f) {
    val spec = page.tasksRuledLines ?: return
    val rows = page.completedRowIndices
    if (rows.isEmpty()) return
    // The rows the ticked ink is greyed by, just above
    val rowsHeight = com.boox.day.tasks.TaskPagination.screenRowsHeight(page.viewHeight.toFloat())
    val rowCount = com.boox.day.tasks.TaskPagination.screenRowCount
    val topOffset = com.boox.day.editor.utils.tasksTopOffset()
    if (rowCount <= 0 || rowsHeight <= topOffset) return
    val rowHeight = (rowsHeight - topOffset) / rowCount
    val density = page.context.resources.displayMetrics.density
    val paint = Paint().apply {
        color = EInkTheme.TasksTab.completedStrikethroughColor.toArgb()
        strokeWidth = kotlin.math.round(density).coerceAtLeast(1f)
        style = Paint.Style.STROKE
        isAntiAlias = false
    }
    val safeZoom = zoomLevel.takeIf { it > 0f } ?: 1f
    val left = spec.leftInsetPx + 8f * density
    val right = canvas.width / safeZoom - 8f * density
    if (right <= left) return
    // The line stays within its row. When writing elsewhere, skip measuring all the ink
    // on the page. Include the full pen width and a device pixel at either edge of the clip.
    val clip = canvas.clipBounds
    val margin = paint.strokeWidth + 1f / safeZoom
    val scrollY = page.scroll.y
    val touchesCompletedRow = rows.any { row ->
        val top = topOffset + row * rowHeight - scrollY
        top <= clip.bottom + margin && top + rowHeight >= clip.top - margin
    }
    if (!touchesCompletedRow) return

    // A line crossing the clip still depends on handwriting outside it.
    val middles = com.boox.day.editor.utils.TaskStrikeLine.middles(page.strokes, rowsHeight, rowCount, topOffset)
    for (row in rows) {
        val at = middles[row] ?: continue
        val y = topOffset + (row + at) * rowHeight - scrollY
        canvas.drawLine(left, y, right, y, paint)
    }
}

fun drawOnCanvasFromPage(
    page: PageView,
    canvas: Canvas,
    canvasClipBounds: Rect,
    pageArea: Rect,
    ignoredStrokeIds: List<String> = listOf(),
    ignoredImageIds: List<String> = listOf(),
    ignoredTextAnnotationIds: List<String> = listOf(),
    ignoredAttachmentIds: List<String> = listOf(),
) {
    val zoomLevel = page.zoomLevel.value
    val backgroundType = page.pageFromDb?.getBackgroundType() ?: BackgroundType.Native
    val background = page.pageFromDb?.background ?: "blank"
    pageDrawingLog.d("drawOnCanvasFromPage, zoom: $zoomLevel, background: $background, type: $backgroundType")

    // Canvas is scaled, it will scale page area.
    canvas.withClip(canvasClipBounds) {
        drawColor(Color.WHITE)

        drawBg(page.context, this, backgroundType, background, page.scroll, zoomLevel, page, forScreen = true)
        drawTasksRuledLines(this, page.tasksRuledLines, zoomLevel)
        if (GlobalAppSettings.current.debugMode) {
            drawDebugRectWithLabels(canvas, RectF(canvasClipBounds), Color.BLACK)
        }
        try {
            page.images.forEach { image ->
                if (ignoredImageIds.contains(image.id)) return@forEach
                pageDrawingLog.i("PageView.kt: drawing image!")
                val bounds = imageBounds(image)
                // if stroke is not inside page section
                if (!bounds.toRect().intersect(pageArea)) return@forEach
                val target = if (zoomLevel == 1f && canvas === page.windowedCanvas) {
                    ImageTarget.PAGE_SIZE
                } else ImageTarget.ORIGINAL
                drawImage(page.context, this, image, -page.scroll, target)

            }
        } catch (e: Exception) {
            pageDrawingLog.e("PageView.kt(${page.currentPageId}): Drawing images failed: ${e.message}", e)

            val errorMessage = if (e.message?.contains("does not have permission") == true) {
                uiText(R.string.writing_permission_error_unable_to_access_image)
            } else {
                uiText(R.string.writing_failed_to_load_images)
            }
            showHint(errorMessage, page.coroutineScope)
        }

        // Draw attachments (file link chips)
        try {
            page.attachments.forEach { attachment ->
                if (ignoredAttachmentIds.contains(attachment.id)) return@forEach
                val bounds = attachmentBounds(attachment)
                // if attachment is not inside page section
                if (!bounds.toRect().intersect(pageArea)) return@forEach
                drawAttachment(this, attachment, -page.scroll, page.context)
            }
        } catch (e: Exception) {
            pageDrawingLog.e("PageView.kt: Drawing attachments failed: ${e.message}", e)
        }

        try {
            val completedRows = page.completedRowIndices
            val completedColor: Int? = if (completedRows.isNotEmpty()) {
                EInkTheme.TasksTab.completedStrokeColor.toArgb()
            } else null

            // Against integer clip edges this is equivalent to rounding each stroke outwards
            // before intersecting. Keep the page snapshot and its original paint order.
            val inkArea = RectF(pageArea)
            page.strokes.forEach { stroke ->
                if (!stroke.boundsIntersect(inkArea) || ignoredStrokeIds.contains(stroke.id)) return@forEach

                val override = if (completedColor != null) {
                    // Rows on screen (more in full screen, Oct 2026): the canvas height ÷ 10 in the normal view
                    val rowIdx = getDominantRowIndex(
                        stroke,
                        com.boox.day.tasks.TaskPagination.screenRowsHeight(page.viewHeight.toFloat()),
                        com.boox.day.tasks.TaskPagination.screenRowCount
                    )
                    if (rowIdx in completedRows) completedColor else null
                } else null

                drawStroke(this, stroke, -page.scroll, override, markerDots = true)
            }
        } catch (e: Exception) {
            pageDrawingLog.e("PageView.kt: Drawing strokes failed: ${e.message}", e)
            showHint(uiText(R.string.writing_error_drawing_strokes), page.coroutineScope)
        }

        runCatching { drawCompletedStrikes(this, page, zoomLevel) }
            .onFailure { pageDrawingLog.e("PageView.kt: Drawing strike-throughs failed: ${it.message}", it) }

        // Draw text annotations
        try {
            page.textAnnotations.forEach { annotation ->
                if (ignoredTextAnnotationIds.contains(annotation.id)) return@forEach
                val bounds = RectF(annotation.x, annotation.y, annotation.x + annotation.width, annotation.y + annotation.height)
                // Check if annotation is in visible page area
                if (!bounds.toRect().intersect(pageArea)) return@forEach
                drawTextAnnotation(this, annotation, page.scroll)
            }
        } catch (e: Exception) {
            pageDrawingLog.e("PageView.kt: Drawing text annotations failed: ${e.message}", e)
        }
    }
}
