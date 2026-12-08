package com.boox.day.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import com.boox.day.ai.MemoPageContent
import com.boox.day.data.PageDataManager
import com.boox.day.data.db.isUndecodableStrokePoints
import com.boox.day.editor.drawing.drawAttachment
import com.boox.day.editor.drawing.drawImage
import com.boox.day.editor.drawing.drawStroke
import com.boox.day.editor.drawing.drawTextAnnotation
import com.boox.day.editor.utils.Pen
import kotlin.math.max
import kotlin.math.min

/**
 * One screenful of the whole page view (Dec 2026, cross-device plan phase 3): [part] of the page,
 * shown from its top left corner at [scale] in a view of [viewWidth] × [viewHeight] pixels.
 */
data class WholePageFrame(val part: RectF, val scale: Float, val viewWidth: Int, val viewHeight: Int) {
    /** The page point under [viewPoint]. */
    fun toPage(viewPoint: Offset): Offset = Offset(part.left + viewPoint.x / scale, part.top + viewPoint.y / scale)
}

/**
 * The whole page view's picture: the page shrunk to the screen's width, drawn from the loaded page
 * into a bitmap the size of the view, never larger. Read-only: nothing is saved, the page is not
 * touched. The last picture is kept and used again while the page and the part are the same.
 * Call [render] off the main thread.
 */
object MemoWholePageRenderer {

    private data class Key(val pageId: String, val version: Int, val frame: WholePageFrame)

    @Volatile private var last: Pair<Key, Bitmap>? = null

    private fun keyOf(pageId: String, frame: WholePageFrame) =
        Key(pageId, PageDataManager.contentVersion(pageId), frame.copy(part = RectF(frame.part)))

    /** The picture for this page and part, if the page hasn't changed since it was drawn. */
    fun cached(pageId: String, frame: WholePageFrame): Bitmap? =
        last?.takeIf { it.first == keyOf(pageId, frame) && !it.second.isRecycled }?.second

    /** The page was changed under the view: the kept picture is not used again. */
    fun forget() {
        last = null
    }

    fun render(context: Context, pageId: String, frame: WholePageFrame): Bitmap {
        cached(pageId, frame)?.let { return it }
        val key = keyOf(pageId, frame)
        val bitmap = createBitmap(frame.viewWidth.coerceAtLeast(1), frame.viewHeight.coerceAtLeast(1))
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val page = MemoPageContent.Page(
            pageId, PageDataManager.getStrokes(pageId), PageDataManager.getImages(pageId),
            PageDataManager.getTextAnnotations(pageId), PageDataManager.getAttachments(pageId),
        )
        val corner = Offset(frame.part.left, frame.part.top)
        // A part ends where the next one begins, so nothing of the next part shows under it
        canvas.clipRect(0f, 0f, frame.viewWidth.toFloat(), min(frame.viewHeight.toFloat(), frame.part.height() * frame.scale))
        canvas.scale(frame.scale, frame.scale)
        drawPlain(context, canvas, page, corner, frame.scale)
        last = key to bitmap
        return bitmap
    }

    /**
     * Ink as plain black lines at least a pixel wide, unsmoothed: nothing grey for a fast screen
     * mode to break up, so the view needs no screen flash (the owner's pick, decision I, 8 Dec 2026).
     */
    private fun drawPlain(context: Context, canvas: Canvas, page: MemoPageContent.Page, corner: Offset, scale: Float) {
        page.images.forEach { drawImage(context, canvas, it, -corner) }
        page.attachments.forEach { drawAttachment(canvas, it, -corner, context) }
        val ink = Paint().apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = false
        }
        val path = Path()
        val onePixel = 1f / scale
        for (stroke in page.strokes) {
            val points = stroke.points
            if (points.isEmpty() || points.isUndecodableStrokePoints()) continue
            if (stroke.pen == Pen.MARKER) {
                // A marker is a wide band over the writing: as a black line it would hide it
                drawStroke(canvas, stroke, -corner, markerDots = true)
                continue
            }
            ink.color = Color.BLACK
            ink.strokeWidth = max(onePixel, stroke.size)
            path.rewind()
            var lastX = points[0].x - corner.x
            var lastY = points[0].y - corner.y
            path.moveTo(lastX, lastY)
            var segments = 0
            for (i in 1 until points.size) {
                val x = points[i].x - corner.x
                val y = points[i].y - corner.y
                // Points closer than a screen pixel add nothing but time
                if (kotlin.math.abs(x - lastX) < onePixel && kotlin.math.abs(y - lastY) < onePixel && i != points.size - 1) continue
                path.lineTo(x, y)
                lastX = x
                lastY = y
                segments++
            }
            if (segments == 0) path.lineTo(lastX + onePixel / 2f, lastY)  // a dot
            canvas.drawPath(path, ink)
        }
        page.textAnnotations.forEach { drawTextAnnotation(canvas, it, corner) }  // takes the view's corner
    }
}
