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
import com.boox.day.editor.ui.EdgeMarksState
import com.boox.day.editor.ui.OverlapOfferState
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
import kotlin.math.min

/**
 * The one place that moves the Memos view (Oct 2026, memo canvas navigation plan, Phase 0 spike).
 * Two-finger drags, page map taps and page map drags all come through here: the same page area and
 * limits (MemoViewport), the same move (PageView.panBy / jumpTo), the same frame (DrawCanvas
 * .showViewportFrame) and the same finish (DrawCanvas.endViewportMove / endMapSession). The page map
 * only shows this state ([PageMapState]); it keeps no position of its own. Main thread.
 */
class MemoNavigator(
    private val scope: CoroutineScope,
    private val page: PageView,
    /** Puts a change made from here on the toolbar's Undo. */
    private val registerUndo: (List<com.boox.day.editor.state.Operation>) -> Unit = {}
) {
    private val log = TaggedLog("MemoNavigator")

    private enum class Session { Drag, Map, WholePage }

    private var session: Session? = null

    /** The whole page view was open when a full screen change began (it closes before the canvas changes). */
    private var reopenAfterResize = false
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

    // The whole page view: its scale, the page row at its top, and how far that row can go
    private var wholeFit = 1f
    private var wholeTop = 0f
    private var wholeTops = 0f..0f
    private var wholeLeft = 0f
    private var wholeDrawing: Job? = null
    private var wholeWatch: Job? = null
    private var opening: Job? = null
    private var pageWatch: Job? = null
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
        refreshEdgeMarks()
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
        refreshEdgeMarks()  // on screen before the pen comes back: the pen copies the screen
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
        refreshEdgeMarks()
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
        refreshEdgeMarks()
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

    /**
     * The page is wider than this screen and is shown at real size: the toolbar menu then offers
     * Show whole page, the way back after a tap.
     */
    val canShowWholePage: Boolean
        get() = session != Session.WholePage && MemoView.opening(
            MemoView.fit(PageDataManager.contentBounds(page.currentPageId), page.viewWidth)
        ) != MemoView.Opening.REAL_SIZE

    /** The toolbar menu's Show whole page: opens it once the menu has closed. */
    fun showWholePageFromMenu() {
        if (session == Session.WholePage) return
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
        EdgeMarksState.edges = MemoOffscreenInk.Edges.NONE  // the last page's
        OverlapOfferState.pageId = null
        opening = scope.launch(Dispatchers.Main) {
            val pageId = page.currentPageId
            // The content comes from the database first; a page never loaded has no width yet
            withTimeoutOrNull(5_000L) { while (!PageDataManager.isPageLoaded(pageId)) delay(50) } ?: return@launch
            if (page.currentPageId != pageId) return@launch
            openWholePage(byItself = true)
            refreshEdgeMarks()
            refreshOverlapOffer()
            watchPage()
        }
    }

    /** The page on screen changed under the view (a sync, Undo): the marks and the offer follow. */
    private fun watchPage() {
        if (pageWatch?.isActive == true) return
        pageWatch = scope.launch(Dispatchers.Main) {
            DrawCanvas.forceUpdate.collect {
                delay(300)  // the canvas's own redraw, and the page's new content, first
                refreshEdgeMarks()
                refreshOverlapOffer()
            }
        }
    }

    // ── Notes that landed on top of each other (Dec 2026, cross-device plan phase 4) ─────────────

    private val overlapStore by lazy { MemoOverlapStore.get(page.context) }

    /**
     * The offer is for the whole memo, every page of the day at once (the owner, 8 Dec 2026: page
     * by page is too much to ask): it shows on whichever of the day's pages is on screen while any
     * of them still has two notes on top of each other, and the answer is carried out on all.
     */
    private fun refreshOverlapOffer() {
        val pageId = page.currentPageId
        scope.launch(Dispatchers.IO) {
            val any = runCatching { overlappingPages(pageId).isNotEmpty() }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                if (page.currentPageId == pageId) OverlapOfferState.pageId = if (any) pageId else null
            }
        }
    }

    private val db by lazy { com.boox.day.data.db.AppDatabase.getDatabase(page.context) }

    /** The pages of the day [pageId] belongs to (itself, for a page with no day). Off the main thread. */
    private fun pagesOfDay(pageId: String): List<String> {
        val day = db.dayPageDao().getDateByPageId(pageId)?.let { db.dayPageDao().getByDate(it) }
        return day?.pageIds?.takeIf { pageId in it } ?: listOf(pageId)
    }

    /** A page's ink as it is now: from memory when the page is loaded (it may hold ink not saved yet). */
    private fun strokesOf(pageId: String): List<com.boox.day.data.db.Stroke> =
        if (PageDataManager.isPageLoaded(pageId)) PageDataManager.getStrokes(pageId) else db.strokeDao().getAllForPage(pageId)

    private fun ink(strokes: List<com.boox.day.data.db.Stroke>, ids: List<String>) =
        ids.toSet().let { wanted -> strokes.filter { it.id in wanted } }
            .map { MemoOverlap.Ink(it.id, RectF(it.left, it.top, it.right, it.bottom)) }

    /**
     * The day's pages whose two notes still lie on top of each other. An offer that no longer
     * holds (the other tablet moved the note, or it was moved by hand) is dropped without a word;
     * one whose ink is not here (yet) is kept and not shown. Off the main thread.
     */
    private fun overlappingPages(pageId: String): List<String> = pagesOfDay(pageId).filter { id ->
        val offer = overlapStore.offer(id) ?: return@filter false
        val strokes = strokesOf(id)
        val note = ink(strokes, offer.moveIds)
        val other = ink(strokes, offer.otherIds)
        if (note.isEmpty() || other.isEmpty()) return@filter false
        val still = MemoOverlap.otherNote(note, other).isNotEmpty()
        if (!still) overlapStore.clearOffer(id)
        still
    }

    /** "Leave It": the memo's pages stay as they are, and the offer is not made again. */
    fun leaveOverlap() {
        val pageId = page.currentPageId
        OverlapOfferState.pageId = null
        scope.launch(Dispatchers.IO) { runCatching { pagesOfDay(pageId).forEach { overlapStore.clearOffer(it) } } }
    }

    /**
     * "Move It Below", on every page of the memo that has the overlap: the other tablet's note goes
     * to the first free space under the two, each stroke with its id, so sync carries it as a move.
     * On the page on screen Undo on the toolbar puts it back.
     */
    fun moveOverlapBelow() {
        val pageId = page.currentPageId
        OverlapOfferState.pageId = null
        scope.launch(Dispatchers.IO) {
            runCatching {
                for (id in overlappingPages(pageId)) {
                    val offer = overlapStore.offer(id) ?: continue
                    overlapStore.clearOffer(id)
                    val (note, moved) = movedNote(id, offer) ?: continue
                    val onScreen = withContext(Dispatchers.Main) {
                        if (page.currentPageId != id) return@withContext false
                        page.replaceStrokes(note.map { it.id }, moved)
                        registerUndo(listOf(com.boox.day.editor.state.Operation.ReplaceStrokes(id, remove = moved, add = note)))
                        true
                    }
                    if (!onScreen) moveOnPageNotOnScreen(id, note, moved)
                    log.i("OVERLAP: moved ${note.size} strokes down on $id (on screen=$onScreen)")
                }
            }.onFailure { log.w("OVERLAP: move failed: ${it.javaClass.simpleName}") }
            withContext(Dispatchers.Main) { DrawCanvas.forceUpdate.tryEmit(null) }
        }
    }

    /** The other tablet's note on [pageId] that is still on top, and the same strokes where they go. */
    private fun movedNote(
        pageId: String, offer: MemoOverlapStore.Offer
    ): Pair<List<com.boox.day.data.db.Stroke>, List<com.boox.day.data.db.Stroke>>? {
        val strokes = strokesOf(pageId)
        // Only what is still on top of the other note, with the rest of that note: ink that was
        // moved clear since (by the other tablet, or by hand) stays where it is
        val other = ink(strokes, offer.otherIds)
        val noteInk = MemoOverlap.otherNote(ink(strokes, offer.moveIds), other)
        val noteIds = noteInk.map { it.id }.toSet()
        val note = strokes.filter { it.id in noteIds }
        if (note.isEmpty()) return null
        // Everything else on the page: the note goes to the first free space under the two
        val otherIds = offer.otherIds.toSet()
        val loaded = PageDataManager.isPageLoaded(pageId)
        val images = if (loaded) PageDataManager.getImages(pageId) else db.ImageDao().getAllImages().filter { it.pageId == pageId }
        val attachments = if (loaded) PageDataManager.getAttachments(pageId) else db.attachmentDao().getByPageId(pageId)
        val texts = if (loaded) PageDataManager.getTextAnnotations(pageId) else db.textAnnotationDao().getForPageNow(pageId)
        val obstacles = strokes.filter { it.id !in noteIds && it.id !in otherIds }.map { RectF(it.left, it.top, it.right, it.bottom) } +
            images.map { RectF(it.x.toFloat(), it.y.toFloat(), (it.x + it.width).toFloat(), (it.y + it.height).toFloat()) } +
            attachments.map { RectF(it.x.toFloat(), it.y.toFloat(), (it.x + it.width).toFloat(), (it.y + it.height).toFloat()) } +
            texts.map { RectF(it.x, it.y, it.x + it.width, it.y + it.height) }
        val dy = MemoOverlap.moveDownBy(noteInk, other, obstacles)
        if (dy <= 0f) return null
        return note to note.map { com.boox.day.editor.utils.offsetStroke(it, Offset(0f, dy)) }
    }

    /**
     * The same move on a page of the memo that is not on screen: one database transaction in the
     * page writer's queue (so it never runs inside a sync that is being applied, and sync picks it
     * up as a move), then the page's cache and previews.
     */
    private suspend fun moveOnPageNotOnScreen(
        pageId: String, note: List<com.boox.day.data.db.Stroke>, moved: List<com.boox.day.data.db.Stroke>
    ) {
        if (com.boox.day.data.PagePersistenceGate.isDeleting(pageId)) return
        val ids = note.map { it.id }
        com.boox.day.data.PagePersistenceWriter.submit("move overlapping note on $pageId") {
            com.boox.day.data.PagePersistenceGate.withWrite(pageId) {
                if (db.pageDao().getById(pageId) != null) db.strokeDao().replaceOnPage(pageId, ids, moved)
            }
        }.join()
        if (PageDataManager.isPageLoaded(pageId)) PageDataManager.replaceStrokes(pageId, ids, moved)
        PageDataManager.invalidatePreviewCache(pageId)
        com.boox.day.data.ensurePreviewsFullFolder(page.context).listFiles { file -> file.name.startsWith(pageId) }?.forEach { it.delete() }
        db.pageDao().updateUpdatedAt(pageId)
    }

    /**
     * The marks at the screen edge (owner, 8 Dec 2026): at real size on a page wider than this
     * screen, each side with content beyond it has one. None on a page that fits, in the whole
     * page view, on the page map or during a drag.
     */
    private fun refreshEdgeMarks() {
        val content = PageDataManager.contentBounds(page.currentPageId)
        val wide = MemoView.opening(MemoView.fit(content, page.viewWidth)) != MemoView.Opening.REAL_SIZE
        EdgeMarksState.edges =
            if (session == null && wide) MemoOffscreenInk.edges(content, page.scroll, page.viewWidth, page.viewHeight)
            else MemoOffscreenInk.Edges.NONE
    }

    /** A full screen change is about to rebuild the canvas: the view closes; [onCanvasResized] brings it back. */
    fun beforeCanvasResize() {
        reopenAfterResize = session == Session.WholePage
        closeMap()
    }

    /** A full screen change rebuilds the canvas: the view closes, and comes back if it was open. */
    fun onCanvasResized() {
        val wasOpen = reopenAfterResize || session == Session.WholePage
        reopenAfterResize = false
        closeMap()
        if (wasOpen) onPageShown()
        else scope.launch(Dispatchers.Main) {
            delay(400)  // the canvas takes its new size first
            refreshEdgeMarks()
        }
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
        if (MemoView.opening(fit) == MemoView.Opening.REAL_SIZE) return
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
        refreshEdgeMarks()
        startedAtMs = SystemClock.uptimeMillis()
        wholeTop = page.scroll.y  // it opens where the real-size view was looking
        layOutWholePage(content, fit)
        log.i("WHOLE_PAGE: open: fit=$fit top=$wholeTop tops=$wholeTops scroll=${page.scroll}")
        if (byItself) showShrunkPageTipOnce()
        // The page can change under the view (a sync from another tablet, Undo on the toolbar):
        // the canvas is told to redraw, and the view draws the same place on the page again
        wholeWatch?.cancel()
        wholeWatch = scope.launch(Dispatchers.Main) {
            DrawCanvas.forceUpdate.collect {
                delay(50)  // the canvas's own redraw first
                onWholePageChanged()
            }
        }
    }

    /** The first page that opens shrunk on this tablet says why, once (words approved by the owner, 8 Dec 2026). */
    private fun showShrunkPageTipOnce() {
        val prefs = page.context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_SHRUNK_TIP_SHOWN, false)) return
        prefs.edit().putBoolean(KEY_SHRUNK_TIP_SHOWN, true).apply()
        SnackState.globalSnackFlow.tryEmit(
            SnackConf(text = "A memo from a bigger tablet opens shrunk. Tap a spot to write there at real size.", duration = SnackConf.DURATION_STANDARD)
        )
    }

    /** Scale and range for [content], the top kept at the same place on the page, and the picture. */
    private fun layOutWholePage(content: RectF?, fit: Float) {
        wholeFit = fit
        wholeLeft = min(0f, content?.left ?: 0f)
        wholeTops = MemoView.wholePageTops(content, page.viewHeight, fit)
        wholeTop = wholeTop.coerceIn(wholeTops.start, wholeTops.endInclusive)
        WholePageState.show(canMove = wholeTops.endInclusive > wholeTops.start)
        wholeDrawing?.cancel()  // a picture still being drawn of the page as it was
        showWholePage()
    }

    private fun onWholePageChanged() {
        if (session != Session.WholePage) return
        val content = PageDataManager.contentBounds(page.currentPageId)
        val fit = MemoView.fit(content, page.viewWidth)
        if (MemoView.opening(fit) == MemoView.Opening.REAL_SIZE) {  // what was too wide is gone
            closeWholePage()
            return
        }
        measure()
        MemoWholePageRenderer.forget()
        layOutWholePage(content, fit)
        log.i("WHOLE_PAGE: page changed: fit=$fit top=$wholeTop tops=$wholeTops")
    }

    /** The screenful shown now. */
    private fun wholeFrame() = WholePageFrame(
        RectF(wholeLeft, wholeTop, wholeLeft + page.viewWidth / wholeFit, wholeTop + page.viewHeight / wholeFit),
        wholeFit, page.viewWidth, page.viewHeight
    )

    /**
     * Two fingers moved [viewDy] pixels down the screen (up is negative): the shrunk page follows
     * them, as the real-size page does. It only moves when it is longer than the screen.
     */
    fun wholePageDragBy(viewDy: Float) {
        if (session != Session.WholePage) return
        val to = (wholeTop - viewDy / wholeFit).coerceIn(wholeTops.start, wholeTops.endInclusive)
        if (to == wholeTop) return
        wholeTop = to
        WholePageState.moved()
        showWholePage()
    }

    /** A tap at [viewPoint]: back to real size with that spot in the middle of the view. */
    fun wholePageTap(viewPoint: Offset) {
        if (session != Session.WholePage) return
        val frame = wholeFrame()
        val target = frame.toPage(viewPoint) - Offset(page.viewWidth / 2f, page.viewHeight / 2f)
        page.jumpTo(target, limits)  // endMapSession draws and posts it
        log.i("WHOLE_PAGE: tap at $viewPoint, real size at scroll=${page.scroll}")
        closeWholePage()
    }

    /** Back to real size where the view was: the picture leaves, then the pen comes back. */
    fun closeWholePage() {
        if (session != Session.WholePage) return
        session = null
        wholeWatch?.cancel()
        refreshEdgeMarks()  // on screen before the pen comes back: the pen copies the screen
        WholePageState.hide()
        closing = scope.launch(Dispatchers.Main) {
            awaitFrame()
            awaitFrame()
            DrawCanvas.active()?.endMapSession()
        }
    }

    /**
     * Draws the screenful shown now, off the main thread. While two fingers move the page one
     * picture is drawn at a time, each at least [WHOLE_FRAME_GAP_MS] after the last (every picture
     * is a screen update), and the last one drawn is where the fingers stopped.
     */
    private fun showWholePage() {
        if (wholeDrawing?.isActive == true) return  // the running loop picks up the new top
        val pageId = page.currentPageId
        wholeDrawing = scope.launch(Dispatchers.Main) {
            while (session == Session.WholePage && page.currentPageId == pageId) {
                val frame = wholeFrame()
                val start = SystemClock.uptimeMillis()
                val picture = MemoWholePageRenderer.cached(pageId, frame)
                    ?: withContext(Dispatchers.Default) { MemoWholePageRenderer.render(page.context, pageId, frame) }
                if (session != Session.WholePage || page.currentPageId != pageId) break
                WholePageState.picture = picture.asImageBitmap()
                if (wholeFrame() == frame) break
                delay((WHOLE_FRAME_GAP_MS - (SystemClock.uptimeMillis() - start)).coerceAtLeast(0L))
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
        /** The least time between two pictures of the whole page view while it is dragged. */
        private const val WHOLE_FRAME_GAP_MS = 100L

        /** Room past the page's content the view may move into. */
        private const val MARGIN_DP = 48f

        /** Most of the canvas the map may take: its width and its height. */
        private const val MAP_WIDTH_SHARE = 0.22f
        private const val MAP_HEIGHT_SHARE = 0.6f

        private const val PREFS = "memo_viewport"
        private const val KEY_SHRUNK_TIP_SHOWN = "shrunk_page_tip_shown"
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
