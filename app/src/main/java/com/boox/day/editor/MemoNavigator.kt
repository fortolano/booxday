package com.boox.day.editor

import android.content.Context
import android.graphics.RectF
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import com.boox.day.data.PageDataManager
import com.boox.day.editor.state.PanAxis
import com.boox.day.editor.state.constrain
import com.boox.day.editor.state.panAxis
import com.boox.day.editor.ui.PageMapState
import com.boox.day.editor.ui.WholePageState
import com.boox.day.ui.SnackConf
import com.boox.day.ui.SnackState
import com.boox.day.utils.TaggedLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one place that moves the Memos view (Oct 2026, memo canvas navigation plan, Phase 0 spike).
 * Two-finger drags, page map taps and page map drags all come through here: the same page area and
 * limits (MemoViewport), the same move (PageView.panBy / jumpTo), the same frame (DrawCanvas
 * .showViewportFrame) and the same finish (DrawCanvas.endViewportMove / endMapSession). The page map
 * only shows this state ([PageMapState]); it keeps no position of its own. Main thread.
 */
class MemoNavigator(private val scope: CoroutineScope, private val page: PageView) {
    private val log = TaggedLog("MemoNavigator")

    private enum class Session { Drag, Map, WholePage }

    private var session: Session? = null
    private var limits = RectF()
    private var map: PageMapGeometry? = null
    private var axis = PanAxis.Free
    private var startedAtMs = 0L
    private var frames = 0
    private var shiftMsTotal = 0L
    private var postMsTotal = 0L

    // Finger movement not yet shown, in screen pixels: a burst of touch events becomes one frame
    private val pending = MutableStateFlow(Offset.Zero)
    private var consumer: Job? = null

    val isMapOpen: Boolean get() = session == Session.Map

    // The whole page view: the page's screenfuls at fit-to-width scale, and the one shown
    private var wholeFrames: List<WholePageFrame> = emptyList()
    private var wholeIndex = 0
    private var opening: Job? = null
    private var closing: Job? = null

    val isWholePageOpen: Boolean get() = session == Session.WholePage

    // ── Two-finger drag ───────────────────────────────────────────────────────────────────────────

    /**
     * Fingers that have moved [travel] together start a drag. False when there's nowhere to go (the
     * page fits the view) or the canvas can't move now.
     */
    fun beginDrag(travel: Offset): Boolean {
        if (session != null) return false
        if (!measure()) {
            log.i("PAN_SPIKE: two-finger drag, but the page fits the view (scroll=${page.scroll})")
            return false
        }
        val canvas = DrawCanvas.active() ?: return false
        if (!canvas.beginViewportMove()) {
            log.i("PAN_SPIKE: two-finger drag refused by the canvas")
            return false
        }
        session = Session.Drag
        axis = panAxis(travel)
        startedAtMs = SystemClock.uptimeMillis()
        frames = 0
        shiftMsTotal = 0
        postMsTotal = 0
        pending.value = Offset.Zero
        consumer = scope.launch(Dispatchers.Main) {
            pending.collect {
                val delta = pending.getAndUpdate { Offset.Zero }
                if (delta == Offset.Zero) return@collect
                val start = SystemClock.uptimeMillis()
                // The page follows the fingers: fingers up = view corner down the page
                val moved = page.panBy(-axis.constrain(delta), limits)
                val shifted = SystemClock.uptimeMillis()
                if (moved) {
                    DrawCanvas.active()?.showViewportFrame()
                    showFrame()
                    frames++
                }
                val posted = SystemClock.uptimeMillis()
                shiftMsTotal += shifted - start
                postMsTotal += posted - shifted
                log.d("PAN_SPIKE: frame $frames: shift ${shifted - start} ms, post ${posted - shifted} ms, scroll=${page.scroll}")
                val wait = PanSpikeSettings.frameGapMs - (SystemClock.uptimeMillis() - start)
                if (wait > 0) delay(wait)
            }
        }
        showMap(interactive = false)
        log.i("PAN_SPIKE: drag begins: axis=$axis limits=$limits scroll=${page.scroll} gap=${PanSpikeSettings.frameGapMs} ms")
        return true
    }

    /** The fingers moved [fingerDelta] screen pixels. */
    fun moveBy(fingerDelta: Offset) {
        if (session != Session.Drag) return
        pending.value = pending.value + fingerDelta
    }

    /** The last finger lifted (or the gesture was cut short): the view stays, the pen comes back. */
    fun endDrag() {
        if (session != Session.Drag) return
        consumer?.cancel()
        consumer = null
        val rest = pending.getAndUpdate { Offset.Zero }
        if (rest != Offset.Zero) page.panBy(-axis.constrain(rest), limits)  // the finish draws it
        session = null
        hideMap()
        val took = SystemClock.uptimeMillis() - startedAtMs
        log.i(
            "PAN_SPIKE: drag ends: $frames frames in $took ms" +
                (if (frames > 0) ", shift avg ${shiftMsTotal / frames} ms, post avg ${postMsTotal / frames} ms" else "") +
                ", scroll=${page.scroll}"
        )
        scope.launch(Dispatchers.Main) {
            // The map leaves the screen before the pen comes back (the pen copies the screen)
            awaitFrame()
            awaitFrame()
            DrawCanvas.active()?.endViewportMove()
        }
    }

    // ── Page map ──────────────────────────────────────────────────────────────────────────────────

    /** The toolbar menu's Page map: opens it once the menu has closed, or closes it. */
    fun toggleMapFromMenu() {
        if (session == Session.Map) {
            closeMap()
            return
        }
        scope.launch(Dispatchers.Main) {
            // The menu is a popup until its own state says it closed
            withTimeoutOrNull(1_500L) { DrawCanvas.toolbarModalVisible.first { !it } }
            openMap()
        }
    }

    private suspend fun openMap() {
        if (session != null) return
        if (!measure()) {
            SnackState.globalSnackFlow.tryEmit(SnackConf(text = "The whole page is on the screen.", duration = SnackConf.DURATION_QUICK))
            return
        }
        if (!beginMapSessionWhenReady()) {
            log.i("PAN_SPIKE: page map refused by the canvas")
            return
        }
        session = Session.Map
        startedAtMs = SystemClock.uptimeMillis()
        showMap(interactive = true)
        log.i("PAN_SPIKE: page map open: limits=$limits scroll=${page.scroll}")
    }

    /** Back to writing: the map (or the whole page view) closes, then the pen comes back. */
    fun closeMap() {
        if (session == Session.WholePage) {
            closeWholePage()
            return
        }
        if (session != Session.Map) return
        session = null
        hideMap()
        closing = scope.launch(Dispatchers.Main) {
            awaitFrame()
            awaitFrame()
            DrawCanvas.active()?.endMapSession()
        }
    }

    /** A tap on the map at [mapPoint]: the view centres there. */
    fun mapTap(mapPoint: Offset) {
        val map = map ?: return
        if (session != Session.Map) return
        jump(map.scrollCentredOn(mapPoint, page.viewWidth, page.viewHeight, limits), "tap")
    }

    /** Where the frame goes for a drag that puts its corner at [mapCorner] (map pixels), inside the limits. */
    fun frameForCorner(mapCorner: Offset): RectF? {
        val map = map ?: return null
        return map.viewFrame(MemoViewport.clamp(map.toPage(mapCorner), limits), page.viewWidth, page.viewHeight)
    }

    /** A map drag stopped (paused or lifted) with the frame's corner at [mapCorner]: the canvas catches up. */
    fun mapDragTo(mapCorner: Offset) {
        val map = map ?: return
        if (session != Session.Map) return
        jump(MemoViewport.clamp(map.toPage(mapCorner), limits), "drag")
    }

    private fun jump(target: Offset, why: String) {
        val start = SystemClock.uptimeMillis()
        if (page.jumpTo(target, limits)) {
            val drawn = SystemClock.uptimeMillis()
            DrawCanvas.active()?.showViewportFrame()
            log.i("PAN_SPIKE: map $why: draw ${drawn - start} ms, post ${SystemClock.uptimeMillis() - drawn} ms, scroll=${page.scroll}")
        }
        showFrame()
    }

    // ── Whole page view (Dec 2026, cross-device plan phase 3) ─────────────────────────────────────

    /** The toolbar menu's Whole page: opens it once the menu has closed, or closes it. */
    fun toggleWholePageFromMenu() {
        if (session == Session.WholePage) {
            closeWholePage()
            return
        }
        scope.launch(Dispatchers.Main) {
            withTimeoutOrNull(1_500L) { DrawCanvas.toolbarModalVisible.first { !it } }
            openWholePage(byItself = false)
        }
    }

    /**
     * The opening rule (cross-device plan 3.2): the Memos page that has just come on screen opens
     * in the whole page view when its content is wider than this screen. A page that fits is left
     * exactly as it is: nothing here touches its canvas.
     */
    fun onPageShown() {
        opening?.cancel()
        opening = scope.launch(Dispatchers.Main) {
            val pageId = page.currentPageId
            // The content comes from the database first; a page never loaded has no width yet
            withTimeoutOrNull(5_000L) { while (!PageDataManager.isPageLoaded(pageId)) delay(50) } ?: return@launch
            if (page.currentPageId != pageId) return@launch
            openWholePage(byItself = true)
        }
    }

    /** A full screen change rebuilds the canvas: the view closes, and comes back if it was open. */
    fun onCanvasResized() {
        val wasOpen = session == Session.WholePage
        closeMap()
        if (wasOpen) onPageShown()
    }

    /**
     * The page shrunk to the screen's width, read-only, on the part that holds what the view shows
     * now. Only for a page wider than the view; the pen layer goes off as for the page map.
     */
    private suspend fun openWholePage(byItself: Boolean) {
        closing?.join()  // the last session's finish must not end this one
        if (session != null) return
        val pageId = page.currentPageId
        val content = PageDataManager.contentBounds(pageId)
        val fit = MemoView.fit(content, page.viewWidth)
        if (MemoView.opening(fit) == MemoView.Opening.REAL_SIZE) {
            if (!byItself) SnackState.globalSnackFlow.tryEmit(SnackConf(text = "The whole page is on the screen.", duration = SnackConf.DURATION_QUICK))
            return
        }
        measure()  // the limits for the jump back to real size
        // At a page change or at the start the canvas takes longer to be ready than after a menu
        if (!beginMapSessionWhenReady(tries = if (byItself) 100 else 30)) {
            log.i("WHOLE_PAGE: refused by the canvas")
            return
        }
        if (page.currentPageId != pageId) {  // another page came on screen while this one waited
            DrawCanvas.active()?.endMapSession()
            return
        }
        session = Session.WholePage
        startedAtMs = SystemClock.uptimeMillis()
        val rows = SheetGeometry.blankRows(
            PageDataManager.getStrokes(pageId), PageDataManager.getImages(pageId),
            PageDataManager.getAttachments(pageId), PageDataManager.getTextAnnotations(pageId),
        )
        wholeFrames = MemoView.parts(content, rows, page.viewWidth, page.viewHeight, fit)
            .map { WholePageFrame(it, fit, page.viewWidth, page.viewHeight) }
        val middle = page.scroll.y + page.viewHeight / 2f
        wholeIndex = wholeFrames.indexOfLast { it.part.top <= middle }.coerceAtLeast(0)
        log.i("WHOLE_PAGE: open: fit=$fit parts=${wholeFrames.size} part=${wholeIndex + 1} scroll=${page.scroll}")
        showWholePage()
    }

    /** One part down (+1) or up (-1). False at the first or last part. */
    fun wholePageStep(by: Int): Boolean {
        if (session != Session.WholePage) return false
        val to = (wholeIndex + by).coerceIn(0, wholeFrames.lastIndex)
        if (to == wholeIndex) return false
        wholeIndex = to
        showWholePage()
        return true
    }

    /** A tap at [viewPoint]: back to real size with that spot in the middle of the view. */
    fun wholePageTap(viewPoint: Offset) {
        if (session != Session.WholePage) return
        val frame = wholeFrames.getOrNull(wholeIndex) ?: return
        val target = frame.toPage(viewPoint) - Offset(page.viewWidth / 2f, page.viewHeight / 2f)
        page.jumpTo(target, limits)  // endMapSession draws and posts it
        log.i("WHOLE_PAGE: tap at $viewPoint, real size at scroll=${page.scroll}")
        closeWholePage()
    }

    /** Back to real size where the view was: the picture leaves, then the pen comes back. */
    fun closeWholePage() {
        if (session != Session.WholePage) return
        session = null
        WholePageState.hide()
        closing = scope.launch(Dispatchers.Main) {
            awaitFrame()
            awaitFrame()
            DrawCanvas.active()?.endMapSession()
        }
    }

    private fun showWholePage() {
        val frame = wholeFrames.getOrNull(wholeIndex) ?: return
        val pageId = page.currentPageId
        WholePageState.show(wholeIndex, wholeFrames.size)
        val cached = MemoWholePageRenderer.cached(pageId, frame)
        if (cached != null) {
            WholePageState.picture = cached.asImageBitmap()
            return
        }
        scope.launch(Dispatchers.Default) {
            val start = SystemClock.uptimeMillis()
            val picture = MemoWholePageRenderer.render(page.context, pageId, frame)
            val took = SystemClock.uptimeMillis() - start
            withContext(Dispatchers.Main) {
                log.i("WHOLE_PAGE: picture ${picture.width}x${picture.height} drawn in $took ms")
                if (session == Session.WholePage && page.currentPageId == pageId && wholeFrames.getOrNull(wholeIndex) == frame) {
                    WholePageState.picture = picture.asImageBitmap()
                }
            }
        }
    }

    // ── Shared ───────────────────────────────────────────────────────────────────────────────────

    /**
     * Starts the canvas's map session, waiting for the pen layer when it is still coming back: on
     * the Palma 3 the toolbar menu's own closing turns it on about a third of a second after the
     * menu has gone, and a session asked for in between was refused (7 Dec 2026).
     */
    private suspend fun beginMapSessionWhenReady(tries: Int = 30): Boolean {
        repeat(tries) {
            if (session != null) return false
            if (DrawCanvas.active()?.beginMapSession() == true) return true
            delay(50)
        }
        return false
    }

    /** Page area, limits and map size for the page shown now. True when the view can move. */
    private fun measure(): Boolean {
        load(page.context)
        val pageId = page.currentPageId
        val sheetHeight = MemoViewport.sheetHeight(
            fullScreenHeight, page.viewHeight, fullScreenExtra, com.boox.day.ui.FullScreenState.isOn
        )
        val area = MemoViewport.pageArea(
            page.viewWidth, page.viewHeight, sheetHeight, PageDataManager.contentBounds(pageId),
            margin = MARGIN_DP * page.context.resources.displayMetrics.density
        )
        limits = MemoViewport.scrollLimits(area, page.viewWidth, page.viewHeight)
        map = PageMapGeometry(area, page.viewWidth * MAP_WIDTH_SHARE, page.viewHeight * MAP_HEIGHT_SHARE)
        return MemoViewport.canMove(limits)
    }

    private fun showMap(interactive: Boolean) {
        val map = map ?: return
        val pageId = page.currentPageId
        PageMapState.show(map, interactive, map.viewFrame(page.scroll, page.viewWidth, page.viewHeight))
        val cached = MemoMapRenderer.cached(pageId, map)
        if (cached != null) {
            PageMapState.picture = cached.asImageBitmap()
            return
        }
        PageMapState.picture = null
        scope.launch(Dispatchers.Default) {
            val start = SystemClock.uptimeMillis()
            val picture = MemoMapRenderer.render(pageId, map)
            val took = SystemClock.uptimeMillis() - start
            withContext(Dispatchers.Main) {
                log.i("PAN_SPIKE: map picture ${picture.width}x${picture.height} drawn in $took ms (${PageDataManager.getStrokes(pageId).size} strokes)")
                if (PageMapState.visible && page.currentPageId == pageId) PageMapState.picture = picture.asImageBitmap()
            }
        }
    }

    private fun showFrame() {
        val map = map ?: return
        PageMapState.frame = map.viewFrame(page.scroll, page.viewWidth, page.viewHeight)
    }

    private fun hideMap() = PageMapState.hide()

    companion object {
        /** Room past the page's content the view may move into. */
        private const val MARGIN_DP = 48f

        /** Most of the canvas the map may take: its width and its height. */
        private const val MAP_WIDTH_SHARE = 0.22f
        private const val MAP_HEIGHT_SHARE = 0.6f

        private const val PREFS = "memo_viewport"
        private const val KEY_FULL_SCREEN_HEIGHT = "full_screen_canvas_height"

        /** The navigator of the Memos page shown now (set by the canvas host). */
        @Volatile var current: MemoNavigator? = null

        /** The Memos canvas height in full screen on this tablet: the full screen page (0 until first seen). */
        @Volatile var fullScreenHeight = 0
            private set

        // The normal view's place per page while full screen shows it from the top
        private val normalViewScroll = HashMap<String, Offset>()

        fun load(context: Context) {
            if (fullScreenHeight == 0) {
                fullScreenHeight = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getInt(KEY_FULL_SCREEN_HEIGHT, 0)
            }
        }

        /**
         * How much taller the canvas is in full screen, measured from the normal layout (window height
         * minus the canvas area, minus the full screen date line). Used until full screen is opened once.
         */
        @Volatile var fullScreenExtra = 0
            private set

        fun recordFullScreenExtra(extra: Int) {
            if (extra <= 0 || extra == fullScreenExtra) return
            fullScreenExtra = extra
            TaggedLog("MemoNavigator").i("PAN_SPIKE: full screen adds $extra px (measured, saved height $fullScreenHeight)")
        }

        /** Full screen showed the canvas at [height] px: that is this tablet's full screen page. */
        fun recordFullScreenHeight(context: Context, height: Int) {
            if (height <= 0 || height == fullScreenHeight) return
            fullScreenHeight = height
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_FULL_SCREEN_HEIGHT, height).apply()
        }

    }

    /**
     * Full screen goes on or off: full screen shows the page from the top, and the normal view comes
     * back where it was. Called before the canvas is redrawn at its new size.
     */
    fun onFullScreenChange(on: Boolean) {
        val pageId = page.currentPageId
        if (on) {
            normalViewScroll[pageId] = page.scroll
            page.scroll = Offset.Zero
        } else {
            page.scroll = normalViewScroll.remove(pageId) ?: Offset.Zero
        }
        log.i("PAN_SPIKE: full screen ${if (on) "on" else "off"}, view at ${page.scroll}")
    }
}
