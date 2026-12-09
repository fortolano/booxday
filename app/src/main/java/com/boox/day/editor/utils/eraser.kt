package com.boox.day.editor.utils

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.model.SimplePointF
import com.boox.day.editor.PageView
import com.boox.day.editor.state.History
import com.boox.day.editor.state.Operation
import com.boox.day.diagnostics.Log

enum class Eraser(val _name: String) {
    PEN("PEN"), SELECT("SELECT"),
}

/** Standard Eraser width in screen pixels: its trail on screen and the strip it cuts are the same. */
const val ERASER_WIDTH = 30f

/**
 * Whether the Standard Eraser leaves BOOX's soft trail and finishes at pen-up (owner's choice, Nov 2026:
 * the hardware display controller only, Go tablets keep the white line). The Android pen backend draws
 * its own trail. Why: DrawCanvas.showErasedPage.
 */
fun usesSoftEraserTrail(hardwareDisplayController: Boolean, androidPen: Boolean): Boolean =
    hardwareDisplayController && !androidPen

const val SCRIBBLE_TO_ERASE_GRACE_PERIOD_MS = 150L
const val SCRIBBLE_INTERSECTION_THRESHOLD = 0.20f

const val MINIMUM_SCRIBBLE_POINTS = 15


// Calculates total stroke length using Manhattan distance
private fun calculateStrokeLength(points: List<StrokePoint>): Float {
    var totalDistance = 0.0f
    for (i in 1 until points.size) {
        val dx = points[i].x - points[i - 1].x
        val dy = points[i].y - points[i - 1].y
        totalDistance += kotlin.math.abs(dx) + kotlin.math.abs(dy)
    }
    return totalDistance
}

// Counts the number of direction changes (sharp reversals) in a stroke
private fun calculateNumReversals(
    points: List<StrokePoint>, stepSize: Int = 10
): Int {
    var numReversals = 0
    for (i in 0 until points.size - 2 * stepSize step stepSize) {
        val p1 = points[i]
        val p2 = points[i + stepSize]
        val p3 = points[i + 2 * stepSize]
        val segment1 = SimplePointF(p2.x - p1.x, p2.y - p1.y)
        val segment2 = SimplePointF(p3.x - p2.x, p3.y - p2.y)
        val dotProduct = segment1.x * segment2.x + segment1.y * segment2.y
        // Reversal is detected when angle between segments > 90 degrees
        if (dotProduct < 0) {
            numReversals++
        }
    }
    return numReversals
}


// Filters strokes that significantly intersect with a given bounding box
private fun filterStrokesByIntersection(
    candidateStrokes: List<Stroke>,
    boundingBox: RectF,
    threshold: Float = SCRIBBLE_INTERSECTION_THRESHOLD
): List<Stroke> {
    return candidateStrokes.filter { stroke ->
        val strokeRect = strokeBounds(stroke)
        val intersection = RectF()

        if (intersection.setIntersect(strokeRect, boundingBox)) {
            val strokeArea = strokeRect.width() * strokeRect.height()
            val intersectionArea = intersection.width() * intersection.height()
            val intersectionRatio = if (strokeArea > 0) intersectionArea / strokeArea else 0f

            intersectionRatio >= threshold
        } else {
            false
        }
    }
}

/**
 * Filters out strokes whose dominant task row belongs to [protectedRows] (completed tasks).
 */
internal fun filterErasableStrokes(
    strokes: List<Stroke>,
    protectedRows: Set<Int>,
    canvasHeight: Float,
    rowCount: Int,
    topOffset: Float = 1f
): List<Stroke> {
    if (protectedRows.isEmpty() || canvasHeight <= topOffset || rowCount <= 0) return strokes
    return strokes.filter { stroke ->
        getDominantRowIndex(stroke, canvasHeight, rowCount, topOffset) !in protectedRows
    }
}

// Erases strokes if touchPoints are "scribble", returns true if erased.
// returns null if not erased, dirty rectangle otherwise
fun handleScribbleToErase(
    page: PageView,
    touchPoints: List<StrokePoint>,
    history: History,
    pen: Pen,
    currentLastStrokeEndTime: Long,
    firstPointTime: Long,
    strokeAllowed: (Stroke) -> Boolean = { true }
): Rect? {
    if (pen == Pen.MARKER) return null // do not erase with highlighter
    if (!GlobalAppSettings.current.scribbleToEraseEnabled) return null // scribble to erase is disabled
    if (touchPoints.size < MINIMUM_SCRIBBLE_POINTS) return null
    if (firstPointTime < currentLastStrokeEndTime + SCRIBBLE_TO_ERASE_GRACE_PERIOD_MS) return null // not enough time has passed since last stroke
    if (calculateNumReversals(touchPoints) < 2) return null

    val strokeLength = calculateStrokeLength(touchPoints)
    val boundingBox = calculateBoundingBox(touchPoints) { Pair(it.x, it.y) }
    val width = boundingBox.width()
    val height = boundingBox.height()
    if (width == 0f || height == 0f) return null

    // Require scribble to be long enough relative to bounding box
    val minLengthForScribble = (width + height) * 3
    if (strokeLength < minLengthForScribble) {
        Log.d("ScribbleToErase", "Stroke is too short, $strokeLength < $minLengthForScribble")
        return null
    }

    // calculate stroke width based on bounding box
    // bigger swinging in scribble = bigger bounding box => larger stroke size
    val minDim = kotlin.math.min(boundingBox.width(), boundingBox.height())
    val maxDim = kotlin.math.max(boundingBox.width(), boundingBox.height())
    val aspectRatio = if (minDim > 0) maxDim / minDim else 1f
    val scaleFactor = kotlin.math.min(1f + (aspectRatio - 1f) / 2f, 2f)
    val strokeSizeForDetection = minDim * 0.15f * scaleFactor


    // Get strokes that might intersect with the scribble path (skipping protected completed rows)
    val path = pointsToPath(touchPoints.map { SimplePointF(it.x, it.y) })
    val outPath = Path()
    Paint().apply { this.strokeWidth = strokeSizeForDetection }.getFillPath(path, outPath)
    val candidateStrokes = selectStrokesFromPath(page.strokes.filter(strokeAllowed), outPath)


    // Filter intersecting strokes based on intersection ratio
    val expandedBoundingBox = boundingBox.expandBy(strokeSizeForDetection / 2)
    val deletedStrokes = filterStrokesByIntersection(candidateStrokes, expandedBoundingBox)

    // If strokes were found, remove them and update history
    if (deletedStrokes.isNotEmpty()) {
        val deletedStrokeIds = deletedStrokes.map { it.id }
        page.removeStrokes(deletedStrokeIds)
        history.addOperationsToHistory(listOf(Operation.AddStroke(deletedStrokes)))
        val dirtyRect = strokeBounds(deletedStrokes)
        page.drawAreaPageCoordinates(dirtyRect)
        return dirtyRect
    }
    return null
}


// points is in page coordinates, returns effected area.
fun handleErase(
    page: PageView,
    history: History,
    points: List<SimplePointF>,
    eraser: Eraser,
    strokeAllowed: (Stroke) -> Boolean = { true }
): Rect? {
    if (points.isEmpty()) return null
    if (eraser == Eraser.PEN) {
        // The raw trail is ERASER_WIDTH screen pixels wide; clipping operates in page coordinates.
        val cutter = PreciseEraser(points, ERASER_WIDTH / 2 / page.zoomLevel.value)
        val originals = mutableListOf<Stroke>()
        val fragments = mutableListOf<Stroke>()
        page.strokes.forEach { stroke ->
            if (!strokeAllowed(stroke)) return@forEach
            cutter.cut(stroke)?.let { remaining ->
                originals.add(stroke)
                fragments.addAll(remaining)
            }
        }
        if (originals.isEmpty()) return null
        page.replaceStrokes(originals.map { it.id }, fragments)
        history.addOperationsToHistory(listOf(
            Operation.ReplaceStrokes(page.currentPageId, fragments, originals)
        ))
        val affectedArea = page.toScreenCoordinates(strokeBounds(originals))
        page.drawAreaScreenCoordinates(screenArea = affectedArea)
        return affectedArea
    }
    // The separate Stroke Eraser keeps its existing enclosed-stroke selection behavior.
    val path = pointsToPath(points).apply { close() }
    val deletedStrokes = selectStrokesFromPath(page.strokes.filter(strokeAllowed), path)

    val deletedStrokeIds = deletedStrokes.map { it.id }
    if (deletedStrokes.isEmpty()) return null
    page.removeStrokes(deletedStrokeIds)

    history.addOperationsToHistory(listOf(Operation.AddStroke(deletedStrokes)))

    val effectedArea = page.toScreenCoordinates(strokeBounds(deletedStrokes))
    page.drawAreaScreenCoordinates(screenArea = effectedArea)
    return effectedArea
}