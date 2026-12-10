package io.github.legacylive88.simplepdfs.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import io.github.legacylive88.simplepdfs.pdfcore.MarkupInfo
import io.github.legacylive88.simplepdfs.pdfcore.MarkupKind
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows the pages of a document as one continuous vertical strip that can be scrolled, flung
 * and zoomed, and reports taps in page coordinates.
 *
 * ## Coordinates
 * *Document space* is the strip at zoom 1: every page is as wide as the view (minus a small
 * margin) and pages are stacked with a gap. The screen shows `document * zoom - scroll`.
 * *Page space* is what the engine uses: points from the page's top-left corner.
 *
 * ## Pixels
 * Each visible page has a *base bitmap* rendered at zoom 1. When zoomed in, the visible part of
 * each page is additionally rendered at the exact zoom as a *detail patch* once the gesture
 * settles, so text is sharp at any magnification without ever holding a huge bitmap.
 */
class PdfPagesView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Where pages and their overlays come from. All methods are called on the main thread. */
    interface PageSource {
        val pageCount: Int

        /** Page size in points: width, height. */
        fun pageSize(pageIndex: Int): FloatArray

        /**
         * Renders part of a page into [bitmap] off the main thread and then calls [done] on the
         * main thread. The returned handle cancels delivery.
         */
        fun render(
            pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float,
            done: (Boolean) -> Unit,
        ): Cancellable

        /** Highlights etc. on a page, in engine page space. May be empty until known. */
        fun markups(pageIndex: Int): List<MarkupInfo>

        /**
         * Factor from engine page coordinates (markups, selection) to this view's page
         * coordinates. 1 except for the rare page whose size the engine and the renderer
         * measure in different units.
         */
        fun overlayScale(pageIndex: Int): Float = 1f

        /**
         * What to draw on a page where the document's form has tick boxes that the picture of
         * the page does not show (see [BoxStandIn]). May be empty until known.
         */
        fun boxStandIns(pageIndex: Int): List<BoxStandIn> = emptyList()
    }

    /**
     * A tick box or option button of a form, drawn by this view in place of the renderer:
     * where the box is, in this view's page coordinates, and what there is to see of it.
     *
     * @property checked it is ticked (chosen): a tick is drawn, or a dot for an option
     * @property round it is an option button: round where a tick box is square
     * @property framed the page itself shows no outline for it, so one is drawn
     */
    class BoxStandIn(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        val checked: Boolean, val round: Boolean, val framed: Boolean,
    )

    fun interface Cancellable {
        fun cancel()
    }

    interface Listener {
        fun onTap(pageIndex: Int, x: Float, y: Float) {}
        fun onDoubleTap(pageIndex: Int, x: Float, y: Float) {}
        /** @param currentPage see [PdfPagesView.currentPage] */
        fun onViewportChanged(currentPage: Int, zoom: Float) {}
    }

    var listener: Listener? = null

    /**
     * When true every tap is reported immediately and a double tap counts as two taps. Used
     * while the user is picking the two ends of a selection.
     */
    var immediateTaps: Boolean = false

    /**
     * With [immediateTaps]: the second of two quick taps is not reported at all. Used while
     * a tap puts something on the page, where a slip of the finger must not put it there twice.
     */
    var secondTapIgnored: Boolean = false

    // --- document ---------------------------------------------------------------------------------

    private var source: PageSource? = null
    private var pageCount = 0
    private var pageTop = FloatArray(0)      // document space
    private var pageHeight = FloatArray(0)   // document space
    private var pageScale = FloatArray(0)    // document pixels per point
    private var docHeight = 0f
    private val margin = dp(6f)
    private val gap = dp(8f)

    // --- viewport ---------------------------------------------------------------------------------

    var zoom = 1f
        private set
    private var scrollXf = 0f
    private var scrollYf = 0f
    private var insetTop = 0
    private var insetBottom = 0

    // --- pixels -----------------------------------------------------------------------------------

    private class Tile(val bitmap: Bitmap, val version: Int, val rect: RectF, val zoom: Float)

    /** A render that has been asked for and not yet answered. */
    private class Request {
        var handle: Cancellable? = null
        var finished = false
    }

    private val base = LinkedHashMap<Int, Tile>(16, 0.75f, true)
    private val detail = HashMap<Int, Tile>()
    private val pendingBase = HashMap<Int, Request>()
    private val pendingDetail = HashMap<Int, Request>()
    private var pageVersion = IntArray(0)

    /** Goes up whenever pages come to lie elsewhere: a patch asked for before then is misplaced. */
    private var layoutGeneration = 0
    private var baseBytes = 0L
    private val maxBaseBytes: Long = min(Runtime.getRuntime().maxMemory() / 5, 96L * 1024 * 1024)

    // --- overlays ---------------------------------------------------------------------------------

    private var selectionPage = -1
    private var selectionQuads: List<Quad> = emptyList()
    private var anchorPage = -1
    private var anchorQuads: List<Quad> = emptyList()

    /** The box that is on offer to be ticked or cleared: its page, and where on it (page space). */
    private var chosenBoxPage = -1
    private val chosenBox = RectF()

    /** The reader's place (see [currentPlace]) when the view was last drawn. */
    private val shownPlace = FloatArray(3)
    private var shownPlaceValid = false
    private var shownScrollY = 0f
    private var shownZoom = 1f

    /** Set between a change of size and the next drawing: the place to keep meanwhile. */
    private var placeBeforeResize: FloatArray? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val shadowPaint = Paint().apply { color = 0x30000000 }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x553B82F6
    }
    private val anchorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x333B82F6
    }
    private val anchorStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF1D4ED8.toInt()
    }
    private val standInLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = STAND_IN_COLOUR
    }
    private val standInMark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = STAND_IN_COLOUR
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val standInDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = STAND_IN_COLOUR
    }
    private val path = Path()
    private val tmpRect = RectF()
    private var backgroundColor = 0xFFE7EAEE.toInt()

    // --- gestures ---------------------------------------------------------------------------------

    private val scroller = OverScroller(context)
    private val handler = Handler(Looper.getMainLooper())
    private val detailRunnable = Runnable { requestDetail() }
    private var lastReportedPage = -1
    private var lastReportedZoom = 0f
    private var tapAlreadyReported = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            tapAlreadyReported = false
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            // While pinching, the scale detector moves the content around the focal point.
            if (scaleGestures.isInProgress || e2.pointerCount > 1) return false
            scrollTo(scrollXf + dx, scrollYf + dy)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaleGestures.isInProgress) return false
            scroller.fling(
                scrollXf.roundToInt(), scrollYf.roundToInt(), (-vx).roundToInt(), (-vy).roundToInt(),
                minScrollX().roundToInt(), maxScrollX().roundToInt(),
                minScrollY().roundToInt(), maxScrollY().roundToInt(),
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (immediateTaps) {
                dispatchTap(e, false)
                tapAlreadyReported = true
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            // The detector confirms a tap a moment after the finger lifted. If that same tap
            // was already reported (select mode), it must not be reported a second time: by
            // now select mode may be over, and the "new" tap would clear the fresh selection.
            if (!tapAlreadyReported) dispatchTap(e, false)
            tapAlreadyReported = false
            return true
        }

        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            // Reported at the position of the second tap, when the finger lifts.
            if (e.actionMasked == MotionEvent.ACTION_UP && !(immediateTaps && secondTapIgnored)) dispatchTap(e, !immediateTaps)
            return true
        }
    })

    private val scaleGestures = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply {
        // Double-tap-and-drag zooming would fight with double tap = edit paragraph.
        isQuickScaleEnabled = false
    }

    init {
        isFocusable = true
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    /** Sets (or clears) the document. Resets zoom and scroll position. */
    fun setSource(newSource: PageSource?) {
        cancelAll()
        recycleAll()
        source = newSource
        pageCount = newSource?.pageCount ?: 0
        pageVersion = IntArray(pageCount)
        zoom = 1f
        scrollXf = 0f
        selectionPage = -1
        anchorPage = -1
        chosenBoxPage = -1
        layoutPages()
        scrollYf = minScrollY()
        lastReportedPage = -1
        shownPlaceValid = false
        placeBeforeResize = null
        invalidate()
        reportViewport()
    }

    /**
     * Call when page sizes reported by the source have changed (they are measured lazily;
     * until then a page is taken to be as large as the first).
     *
     * A picture that was made – or is being made – for the size a page was taken to have is
     * not a picture of that page: stretched into the page's real shape it shows the page
     * squeezed and cut off, while highlights and the selection, which follow the real size,
     * lie beside the words. Such pictures are thrown away and asked for again. Pages that
     * only moved keep theirs; sharp patches, which are remembered by where they lie, do not.
     */
    fun onPageSizesChanged() {
        if (source == null) return
        val place = currentPlace()
        val tops = pageTop.copyOf()
        val heights = pageHeight.copyOf()
        val scales = pageScale.copyOf()
        layoutPages()
        var moved = false
        for (i in 0 until pageCount) {
            if (i >= heights.size || heights[i] != pageHeight[i] || scales[i] != pageScale[i]) {
                forgetPictures(i)
                moved = true
            } else if (tops[i] != pageTop[i]) {
                moved = true
            }
        }
        if (moved) {
            layoutGeneration++
            forgetPatches()
        }
        restorePlace(place)
        invalidate()
        if (moved) scheduleDetail(0)
    }

    /** The page's picture, and the one on its way, are no longer of the page as it is laid out. */
    private fun forgetPictures(page: Int) {
        pageVersion[page]++
        pendingBase.remove(page)?.handle?.cancel()
        base.remove(page)?.let {
            baseBytes -= it.bitmap.byteCount
            it.bitmap.recycle()
        }
    }

    /** The sharp patches, and the ones on their way, lie where their pages were. */
    private fun forgetPatches() {
        // Cancelling makes the source report back, which edits the map: iterate over a copy.
        val running = ArrayList(pendingDetail.values)
        pendingDetail.clear()
        for (r in running) r.handle?.cancel()
        for (t in detail.values) t.bitmap.recycle()
        detail.clear()
    }

    /** Call when the pixels of a page have changed (the paragraph on it was edited). */
    fun invalidatePage(pageIndex: Int) {
        if (pageIndex !in 0 until pageCount) return
        pageVersion[pageIndex]++
        pendingBase.remove(pageIndex)?.handle?.cancel()
        pendingDetail.remove(pageIndex)?.handle?.cancel()
        invalidate()
        scheduleDetail(0)
    }

    /** Call when the pixels of any page may have changed (a form field can show on several). */
    fun invalidateAllPages() {
        for (i in 0 until pageCount) pageVersion[i]++
        // Cancelling makes the source report back, which edits the maps: iterate over copies.
        val running = ArrayList(pendingBase.values)
        pendingBase.clear()
        for (r in running) r.handle?.cancel()
        val sharp = ArrayList(pendingDetail.values)
        pendingDetail.clear()
        for (r in sharp) r.handle?.cancel()
        invalidate()
        scheduleDetail(0)
    }

    /** Call when highlights changed, or what is drawn in place of form fields. */
    fun onMarkupsChanged() = invalidate()

    /**
     * Marks a box on a page as the one that is on offer to be ticked or cleared: [left] to
     * [bottom] is its inside, in page space. A page of -1 takes the mark away.
     */
    fun setChosenBox(pageIndex: Int, left: Float, top: Float, right: Float, bottom: Float) {
        if (pageIndex == chosenBoxPage && (pageIndex < 0 || (chosenBox.left == left && chosenBox.top == top && chosenBox.right == right && chosenBox.bottom == bottom))) return
        chosenBoxPage = pageIndex
        chosenBox.set(left, top, right, bottom)
        keepChosenBoxInView()
        invalidate()
    }

    /**
     * Scrolls, if need be, so that the box that is on offer is not under one of the bars.
     *
     * The offer comes with a strip at the bottom of the screen, which is laid over the pages
     * like the tools are. A box that was tapped just above the tools would disappear under
     * it – together with the mark that says which box is meant. Bars that come and go leave
     * the pages where they are otherwise (see [setContentInsets]); this is the one case in
     * which staying put would hide the very thing the bar is about.
     */
    private fun keepChosenBoxInView() {
        val page = chosenBoxPage
        if (page !in 0 until pageCount || height == 0) return
        val ps = pageScale[page]
        // the mark around the box and a little air, in pixels of the screen
        val around = max(dp(3f), CHOSEN_GROW * ps * zoom) + dp(6f)
        val top = (pageTop[page] + chosenBox.top * ps) * zoom - scrollYf - around
        val bottom = (pageTop[page] + chosenBox.bottom * ps) * zoom - scrollYf + around
        val clearFrom = insetTop.toFloat()
        val clearTo = (height - insetBottom).toFloat()
        val by = when {
            // magnified beyond what fits between the bars: there is no better place for it
            bottom - top > clearTo - clearFrom -> 0f
            bottom > clearTo -> bottom - clearTo
            top < clearFrom -> top - clearFrom
            else -> 0f
        }
        if (by == 0f) return
        scroller.forceFinished(true)
        scrollTo(scrollXf, scrollYf + by)
    }

    /**
     * How far from a tap on a page a box to tick may be and still be meant, in points of
     * that page: what a fingertip covers on the screen ([TAP_REACH_DP]), which is a good
     * many points while a whole page is in view and only a few once the reader has zoomed
     * in – but never more than a line and a half of print or so.
     */
    fun tapReach(pageIndex: Int): Float {
        if (pageIndex !in 0 until pageCount) return MIN_TAP_REACH
        val pixelsPerPoint = pageScale[pageIndex] * zoom
        if (!(pixelsPerPoint > 0f)) return MIN_TAP_REACH
        return (dp(TAP_REACH_DP) / pixelsPerPoint).coerceIn(MIN_TAP_REACH, MAX_TAP_REACH)
    }

    fun setSelection(pageIndex: Int, quads: List<Quad>) {
        selectionPage = if (quads.isEmpty()) -1 else pageIndex
        selectionQuads = quads
        invalidate()
    }

    /** Marks the first of the two points of a selection in progress. */
    fun setSelectionAnchor(pageIndex: Int, quads: List<Quad>) {
        anchorPage = if (quads.isEmpty()) -1 else pageIndex
        anchorQuads = quads
        invalidate()
    }

    /** Space at the top and bottom that is covered by toolbars: content can scroll clear of it. */
    fun setContentInsets(top: Int, bottom: Int) {
        if (top == insetTop && bottom == insetBottom) return
        val atTop = scrollYf <= minScrollY() + 1f
        insetTop = top
        insetBottom = bottom
        val place = placeBeforeResize
        when {
            // The bars changed size together with the view (the phone was turned): put the
            // reader's place below the bar as it is now.
            place != null -> restorePlace(place)
            // Otherwise the bars only appeared or went away. The pages stay where they are,
            // so nothing jumps under the reader's eye.
            atTop -> scrollYf = minScrollY()
        }
        clampScroll()
        // (… except for a box that is on offer, which must not end up under a bar)
        keepChosenBoxInView()
        invalidate()
    }

    fun setPageBackgroundColor(color: Int) {
        backgroundColor = color
        invalidate()
    }

    /**
     * Call when pages were added to or removed from the document. Pictures are thrown away,
     * because page numbers have shifted, except those of the first [keepPictures] pages, which
     * the caller knows to be where they were (pages were added or removed after them only):
     * those stay up until their new pictures arrive. The zoom is kept and [showPage] is
     * brought to the top of the visible area; a negative [showPage] keeps the reader where
     * they are.
     */
    fun onDocumentChanged(showPage: Int, keepPictures: Int = 0) {
        val src = source ?: return
        cancelAll()
        // The first [keepPictures] pages are where they were and as large as they were: their
        // old pictures stay up until the new ones arrive, as after an edit of one page. Every
        // other picture belongs to a page that is now elsewhere, or gone.
        val keep = keepPictures.coerceIn(0, min(pageCount, src.pageCount))
        val kept = HashMap<Int, Tile>()
        for (i in 0 until keep) base.remove(i)?.let { kept[i] = it }
        recycleAll()
        for ((i, t) in kept) {
            base[i] = t
            baseBytes += t.bitmap.byteCount
        }
        // A render that is already under way must not be taken for a page of the new
        // arrangement: no page keeps a version number that was in use before.
        val fresh = (pageVersion.maxOrNull() ?: 0) + 1
        pageCount = src.pageCount
        pageVersion = IntArray(pageCount) { fresh }
        selectionPage = -1
        anchorPage = -1
        chosenBoxPage = -1
        scroller.forceFinished(true)
        layoutPages()
        // A negative page number keeps the reader where they are.
        if (showPage >= 0 && pageCount > 0 && pageTop.isNotEmpty()) {
            scrollYf = (pageTop[showPage.coerceIn(0, pageCount - 1)] - gap) * zoom - insetTop
        }
        clampScroll()
        lastReportedPage = -1
        shownPlaceValid = false
        placeBeforeResize = null
        invalidate()
        scheduleDetail(0)
        reportViewport()
    }

    /** True when at least part of the page is in the visible area. */
    fun isPageVisible(pageIndex: Int): Boolean {
        if (pageIndex !in 0 until pageCount || pageTop.isEmpty()) return false
        val top = (scrollYf + insetTop) / zoom
        val bottom = (scrollYf + height - insetBottom) / zoom
        return pageTop[pageIndex] < bottom && pageTop[pageIndex] + pageHeight[pageIndex] > top
    }

    /** Index of the page at the top of the visible area, or -1 without a document. */
    fun firstVisiblePage(): Int {
        if (pageCount == 0) return -1
        // the first page that still has something below the top edge of the visible area
        val y = (scrollYf + insetTop + 1f) / zoom
        for (i in 0 until pageCount) if (pageTop[i] + pageHeight[i] > y) return i
        return pageCount - 1
    }

    /**
     * The page the reader is looking at: the one that takes up most of the visible area, the
     * earlier one if two take up the same. This is the page the title bar names and the page
     * "delete this page" and similar commands apply to. -1 without a document.
     */
    fun currentPage(): Int {
        val first = firstVisiblePage()
        if (first < 0 || pageTop.isEmpty()) return first
        val top = (scrollYf + insetTop) / zoom
        val bottom = (scrollYf + height - insetBottom) / zoom
        var best = first
        var bestVisible = 0f
        for (i in first until pageCount) {
            if (pageTop[i] >= bottom) break
            val visible = min(pageTop[i] + pageHeight[i], bottom) - max(pageTop[i], top)
            if (visible > bestVisible + 0.5f) {
                best = i
                bestVisible = visible
            }
        }
        return best
    }

    /** Scrolls so that the given page is at the top of the visible area. */
    fun scrollToPage(pageIndex: Int) {
        if (pageIndex !in 0 until pageCount) return
        scroller.forceFinished(true)
        // with the usual gap above it, exactly as the first page sits when a document opens
        scrollTo(scrollXf, (pageTop[pageIndex] - gap) * zoom - insetTop)
    }

    /** Position within this view of a point given in page space. */
    fun pageToScreen(pageIndex: Int, x: Float, y: Float): FloatArray {
        val s = pageScale[pageIndex]
        return floatArrayOf((margin + x * s) * zoom - scrollXf, (pageTop[pageIndex] + y * s) * zoom - scrollYf)
    }

    // ---------------------------------------------------------------------------------------------
    // Layout and scrolling
    // ---------------------------------------------------------------------------------------------

    private fun baseWidth(): Float = max(1f, width - 2 * margin)

    private fun layoutPages() {
        val src = source
        val n = pageCount
        if (pageTop.size != n) {
            pageTop = FloatArray(n)
            pageHeight = FloatArray(n)
            pageScale = FloatArray(n)
        }
        var y = gap
        val w = baseWidth()
        for (i in 0 until n) {
            val size = src!!.pageSize(i)
            val pw = max(1f, size[0])
            val ph = max(1f, size[1])
            pageScale[i] = w / pw
            pageHeight[i] = ph * pageScale[i]
            pageTop[i] = y
            y += pageHeight[i] + gap
        }
        docHeight = y
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (source == null || w == 0) return
        // Where the reader was when the view was last drawn. The bars above the pages may be
        // resized in the same layout pass, before or after this view, so the place is taken
        // from the last picture the reader saw rather than from the half-updated state now.
        val place = when {
            oldw <= 0 || pageTop.isEmpty() -> null
            // only if nothing has moved since that picture was drawn
            shownPlaceValid && scrollYf == shownScrollY && zoom == shownZoom -> shownPlace.clone()
            else -> currentPlace()
        }
        // Base bitmaps were rendered for the old width.
        cancelAll()
        recycleAll()
        layoutPages()
        if (place != null) restorePlace(place) else scrollYf = minScrollY()
        placeBeforeResize = place
        clampScroll()
        reportViewport()
    }

    /**
     * The reader's place: what is at the top of the visible area, as
     * (page, how far into the page as a fraction of its height, how far above the page).
     * Inside a page the fraction is used, so the place survives pages changing size. In the
     * gap above a page the distance is used, because gaps do not grow with the pages.
     */
    private fun currentPlace(into: FloatArray = FloatArray(3)): FloatArray {
        into[0] = 0f; into[1] = 0f; into[2] = 0f
        if (pageCount == 0 || pageTop.isEmpty()) return into
        val page = firstVisiblePage().coerceAtLeast(0)
        val below = (scrollYf + insetTop) / zoom - pageTop[page]
        into[0] = page.toFloat()
        if (below < 0f) {
            into[2] = -below
        } else if (pageHeight[page] > 0f) {
            into[1] = below / pageHeight[page]
        }
        return into
    }

    private fun restorePlace(place: FloatArray) {
        if (pageCount == 0) return
        val page = place[0].toInt().coerceIn(0, pageCount - 1)
        scrollYf = (pageTop[page] + place[1] * pageHeight[page] - place[2]) * zoom - insetTop
        clampScroll()
    }

    private fun contentWidth(): Float = width * zoom
    private fun contentHeight(): Float = docHeight * zoom

    private fun minScrollX(): Float = if (contentWidth() <= width) -(width - contentWidth()) / 2f else 0f
    private fun maxScrollX(): Float = if (contentWidth() <= width) minScrollX() else contentWidth() - width
    private fun minScrollY(): Float = -insetTop.toFloat()
    private fun maxScrollY(): Float = max(minScrollY(), contentHeight() - height + insetBottom)

    private fun clampScroll() {
        scrollXf = scrollXf.coerceIn(minScrollX(), maxScrollX())
        scrollYf = scrollYf.coerceIn(minScrollY(), maxScrollY())
    }

    private fun scrollTo(x: Float, y: Float) {
        scrollXf = x
        scrollYf = y
        clampScroll()
        invalidate()
        scheduleDetail(DETAIL_DELAY_MS)
        reportViewport()
    }

    private fun zoomTo(target: Float, focusX: Float, focusY: Float) {
        val z = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (z == zoom) return
        val docX = (scrollXf + focusX) / zoom
        val docY = (scrollYf + focusY) / zoom
        zoom = z
        scrollXf = docX * zoom - focusX
        scrollYf = docY * zoom - focusY
        clampScroll()
        invalidate()
        scheduleDetail(DETAIL_DELAY_MS)
        reportViewport()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXf = scroller.currX.toFloat()
            scrollYf = scroller.currY.toFloat()
            clampScroll()
            postInvalidateOnAnimation()
            scheduleDetail(DETAIL_DELAY_MS)
            reportViewport()
        }
    }

    private fun reportViewport() {
        val page = currentPage()
        if (page != lastReportedPage || zoom != lastReportedZoom) {
            lastReportedPage = page
            lastReportedZoom = zoom
            listener?.onViewportChanged(page, zoom)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Touch
    // ---------------------------------------------------------------------------------------------

    // performClick() is called where a tap is recognised (dispatchTap), which lint cannot see
    // because the gesture detectors sit in between.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (source == null) return false
        // Both detectors always see the whole gesture so neither is left in a half-finished state.
        scaleGestures.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    private fun dispatchTap(e: MotionEvent, double: Boolean) {
        val hit = screenToPage(e.x, e.y) ?: return
        val page = hit[0].toInt()
        if (double) {
            listener?.onDoubleTap(page, hit[1], hit[2])
        } else {
            performClick()
            listener?.onTap(page, hit[1], hit[2])
        }
    }

    /**
     * Taps are reported with their position through [Listener]; this only lets the system and
     * accessibility services know that the view was activated.
     */
    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** Converts a screen position to (page, x, y) in page space; null when not on a page. */
    fun screenToPage(sx: Float, sy: Float): FloatArray? {
        if (pageCount == 0) return null
        val docX = (sx + scrollXf) / zoom
        val docY = (sy + scrollYf) / zoom
        for (i in 0 until pageCount) {
            // The gap between two pages belongs half to each.
            if (docY >= pageTop[i] - gap / 2 && docY < pageTop[i] + pageHeight[i] + gap / 2) {
                val size = source!!.pageSize(i)
                val x = ((docX - margin) / pageScale[i]).coerceIn(0f, size[0])
                val y = ((docY - pageTop[i]) / pageScale[i]).coerceIn(0f, size[1])
                return floatArrayOf(i.toFloat(), x, y)
            }
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(backgroundColor)
        val src = source ?: return
        if (pageCount == 0 || width == 0) return
        // This is what the reader sees from now on; a resize starts from here.
        currentPlace(shownPlace)
        shownScrollY = scrollYf
        shownZoom = zoom
        shownPlaceValid = true
        placeBeforeResize = null

        val top = scrollYf / zoom
        val bottom = (scrollYf + height) / zoom
        canvas.withTranslation(-scrollXf, -scrollYf) {
            canvas.scale(zoom, zoom)

            val w = baseWidth()
            val hairline = 1f / zoom
            for (i in 0 until pageCount) {
                val pt = pageTop[i]
                val pb = pt + pageHeight[i]
                if (pb < top) continue
                if (pt > bottom) break

                tmpRect.set(margin, pt, margin + w, pb)
                canvas.drawRect(tmpRect.left - hairline, tmpRect.top - hairline, tmpRect.right + hairline, tmpRect.bottom + 2 * hairline, shadowPaint)

                val tile = base[i]
                if (tile != null && !tile.bitmap.isRecycled) {
                    canvas.drawBitmap(tile.bitmap, null, tmpRect, bitmapPaint)
                } else {
                    canvas.drawRect(tmpRect, pagePaint)
                }
                if (tile == null || tile.version != pageVersion[i]) requestBase(i)

                val patch = detail[i]
                if (patch != null && !patch.bitmap.isRecycled && patch.version == pageVersion[i] && patch.zoom == zoom) {
                    canvas.drawBitmap(patch.bitmap, null, patch.rect, bitmapPaint)
                }

                drawOverlays(canvas, src, i)
            }
        }

        // Have the pages just outside the screen ready before they scroll into view.
        val first = firstVisiblePage()
        val last = lastVisiblePage()
        for (i in intArrayOf(last + 1, first - 1)) {
            if (i in 0 until pageCount) {
                val tile = base[i]
                if (tile == null || tile.version != pageVersion[i]) requestBase(i)
            }
        }
    }

    private fun drawOverlays(canvas: Canvas, src: PageSource, page: Int) {
        val s = pageScale[page] * src.overlayScale(page)
        val ox = margin
        val oy = pageTop[page]

        for (m in src.markups(page)) {
            when (m.kind) {
                MarkupKind.HIGHLIGHT -> {
                    // One path with one fill, so overlapping line boxes do not show as bands.
                    path.rewind()
                    for (q in m.quads) addQuad(path, q, ox, oy, s)
                    highlightPaint.color = lighten(m.colorRgb, m.opacity)
                    canvas.drawPath(path, highlightPaint)
                }
                else -> {
                    linePaint.color = 0xFF000000.toInt() or m.colorRgb
                    for (q in m.quads) {
                        val thickness = max(0.6f, 0.06f * distance(q.x1, q.y1, q.x4, q.y4)) * s
                        linePaint.strokeWidth = thickness
                        // Along the bottom edge for underlines, through the middle for strike-outs.
                        val t = if (m.kind == MarkupKind.STRIKEOUT) 0.5f else 0.92f
                        val ax = q.x1 + (q.x4 - q.x1) * t
                        val ay = q.y1 + (q.y4 - q.y1) * t
                        val bx = q.x2 + (q.x3 - q.x2) * t
                        val by = q.y2 + (q.y3 - q.y2) * t
                        canvas.drawLine(ox + ax * s, oy + ay * s, ox + bx * s, oy + by * s, linePaint)
                    }
                }
            }
        }

        // What stands in for the form's tick boxes, and the box that is on offer: both are
        // given in this view's own page coordinates, to the fraction of a point.
        val ps = pageScale[page]
        for (box in src.boxStandIns(page)) drawStandIn(canvas, box, ox, oy, ps)
        if (page == chosenBoxPage) {
            // a little outside the box, so that its own lines stay to be seen
            val grow = max(dp(3f) / zoom, CHOSEN_GROW * ps)
            tmpRect.set(
                ox + chosenBox.left * ps - grow, oy + chosenBox.top * ps - grow,
                ox + chosenBox.right * ps + grow, oy + chosenBox.bottom * ps + grow,
            )
            val round = dp(3f) / zoom
            canvas.drawRoundRect(tmpRect, round, round, anchorFill)
            anchorStroke.strokeWidth = dp(2f) / zoom
            canvas.drawRoundRect(tmpRect, round, round, anchorStroke)
        }

        if (page == anchorPage && anchorQuads.isNotEmpty()) {
            path.rewind()
            for (q in anchorQuads) addQuad(path, q, ox, oy, s)
            canvas.drawPath(path, anchorFill)
            anchorStroke.strokeWidth = dp(1.5f) / zoom
            canvas.drawPath(path, anchorStroke)
        }
        if (page == selectionPage && selectionQuads.isNotEmpty()) {
            path.rewind()
            for (q in selectionQuads) addQuad(path, q, ox, oy, s)
            canvas.drawPath(path, selectionPaint)
        }
    }

    /**
     * Draws a tick box of the form as other viewers show it: its outline where the page has
     * none, and a tick – the one the app also draws into boxes that are no form fields – or,
     * for an option, a dot.
     *
     * @param ps pixels of document space for each point of the page
     */
    private fun drawStandIn(canvas: Canvas, box: BoxStandIn, ox: Float, oy: Float, ps: Float) {
        val left = ox + box.left * ps
        val top = oy + box.top * ps
        val right = ox + box.right * ps
        val bottom = oy + box.bottom * ps
        val side = min(right - left, bottom - top)
        if (!(side > 0f)) return
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        if (box.framed) {
            standInLine.strokeWidth = max(FRAME_WIDTH * ps, 1f / zoom)
            val half = standInLine.strokeWidth / 2f
            if (box.round) {
                canvas.drawCircle(cx, cy, side / 2f - half, standInLine)
            } else {
                canvas.drawRect(left + half, top + half, right - half, bottom - half, standInLine)
            }
        }
        if (!box.checked) return
        if (box.round) {
            canvas.drawCircle(cx, cy, DOT_RADIUS * side, standInDot)
            return
        }
        // in the largest square that fits, in the middle
        val x0 = cx - side / 2f
        val y0 = cy - side / 2f
        path.rewind()
        path.moveTo(x0 + TICK[0] * side, y0 + TICK[1] * side)
        path.lineTo(x0 + TICK[2] * side, y0 + TICK[3] * side)
        path.lineTo(x0 + TICK[4] * side, y0 + TICK[5] * side)
        standInMark.strokeWidth = TICK_WIDTH * side
        canvas.drawPath(path, standInMark)
    }

    private fun addQuad(p: Path, q: Quad, ox: Float, oy: Float, s: Float) {
        p.moveTo(ox + q.x1 * s, oy + q.y1 * s)
        p.lineTo(ox + q.x2 * s, oy + q.y2 * s)
        p.lineTo(ox + q.x3 * s, oy + q.y3 * s)
        p.lineTo(ox + q.x4 * s, oy + q.y4 * s)
        p.close()
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /**
     * Colour to multiply the page with. Opacity is folded into the colour (towards white)
     * instead of using alpha, because a multiplying paint with alpha would also multiply the
     * alpha of the pixels underneath.
     */
    private fun lighten(rgb: Int, opacity: Float): Int {
        val o = opacity.coerceIn(0f, 1f)
        fun channel(c: Int) = (255 - o * (255 - c)).roundToInt().coerceIn(0, 255)
        return Color.rgb(channel((rgb shr 16) and 0xFF), channel((rgb shr 8) and 0xFF), channel(rgb and 0xFF))
    }

    // ---------------------------------------------------------------------------------------------
    // Rendering requests
    // ---------------------------------------------------------------------------------------------

    private fun requestBase(page: Int) {
        val src = source ?: return
        if (pendingBase.containsKey(page) || width == 0) return
        val w = baseWidth()
        var bw = w.roundToInt().coerceAtLeast(1)
        var bh = pageHeight[page].roundToInt().coerceAtLeast(1)
        var scale = pageScale[page]
        // Extremely tall pages: stay within a sane bitmap size.
        val pixels = bw.toLong() * bh
        if (pixels > MAX_BASE_PIXELS) {
            val k = kotlin.math.sqrt(MAX_BASE_PIXELS.toDouble() / pixels).toFloat()
            bw = (bw * k).roundToInt().coerceAtLeast(1)
            bh = (bh * k).roundToInt().coerceAtLeast(1)
            scale *= k
        }
        val bitmap = try {
            createBitmap(bw, bh)
        } catch (_: OutOfMemoryError) {
            trimBase(0)
            return
        }
        val version = pageVersion[page]
        val requestedFor = src
        val request = Request()
        request.handle = src.render(page, bitmap, scale, 0f, 0f) { ok ->
            request.finished = true
            // Only forget the request if it is still the current one for this page: a cancelled
            // request reports back too, possibly after its replacement has been registered.
            if (pendingBase[page] === request) pendingBase.remove(page)
            if (!ok || source !== requestedFor || page >= pageCount || version != pageVersion[page]) {
                bitmap.recycle()
                if (ok && source === requestedFor) invalidate()
            } else {
                putBase(page, Tile(bitmap, version, RectF(), 1f))
                invalidate()
            }
        }
        // The source may answer before render() even returns.
        if (!request.finished) pendingBase[page] = request
    }

    private fun putBase(page: Int, tile: Tile) {
        base.remove(page)?.let {
            baseBytes -= it.bitmap.byteCount
            it.bitmap.recycle()
        }
        base[page] = tile
        baseBytes += tile.bitmap.byteCount
        trimBase(maxBaseBytes)
    }

    /** Evicts least recently drawn pages until the cache fits, never the visible ones. */
    private fun trimBase(limit: Long) {
        if (baseBytes <= limit) return
        val first = firstVisiblePage()
        val keepFrom = first - 1
        val keepTo = lastVisiblePage() + 1
        val it = base.entries.iterator()
        while (baseBytes > limit && it.hasNext()) {
            val e = it.next()
            if (e.key in keepFrom..keepTo) continue
            baseBytes -= e.value.bitmap.byteCount
            e.value.bitmap.recycle()
            it.remove()
        }
    }

    private fun lastVisiblePage(): Int {
        if (pageCount == 0) return -1
        val y = (scrollYf + height) / zoom
        var last = 0
        for (i in 0 until pageCount) if (pageTop[i] <= y) last = i else break
        return last
    }

    private fun scheduleDetail(delay: Long) {
        handler.removeCallbacks(detailRunnable)
        handler.postDelayed(detailRunnable, delay)
    }

    /** Renders the visible part of each visible page at the current zoom. */
    private fun requestDetail() {
        val src = source ?: return
        if (width == 0 || pageCount == 0) return
        // Drop patches for pages that scrolled away or were made for another zoom.
        val first = firstVisiblePage()
        val last = lastVisiblePage()
        val it = detail.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in first..last || e.value.zoom != zoom || e.value.version != pageVersion[e.key]) {
                e.value.bitmap.recycle()
                it.remove()
            }
        }
        if (zoom <= DETAIL_FROM_ZOOM) {
            if (detail.isNotEmpty()) invalidate()
            return
        }
        if (!scroller.isFinished || scaleGestures.isInProgress) {
            scheduleDetail(DETAIL_DELAY_MS)
            return
        }

        // Visible area in document space, grown a little so small pans stay sharp.
        val growX = width * 0.25f / zoom
        val growY = height * 0.25f / zoom
        val viewLeft = scrollXf / zoom - growX
        val viewTop = scrollYf / zoom - growY
        val viewRight = (scrollXf + width) / zoom + growX
        val viewBottom = (scrollYf + height) / zoom + growY
        val w = baseWidth()

        for (i in first..last) {
            if (i !in 0 until pageCount) continue
            val left = max(margin, viewLeft)
            val top = max(pageTop[i], viewTop)
            val right = min(margin + w, viewRight)
            val bottom = min(pageTop[i] + pageHeight[i], viewBottom)
            if (right - left < 1f || bottom - top < 1f) continue

            val existing = detail[i]
            if (existing != null && existing.rect.left <= left + 1f && existing.rect.top <= top + 1f &&
                existing.rect.right >= right - 1f && existing.rect.bottom >= bottom - 1f
            ) continue

            pendingDetail.remove(i)?.handle?.cancel()
            val bw = ((right - left) * zoom).roundToInt().coerceAtLeast(1)
            val bh = ((bottom - top) * zoom).roundToInt().coerceAtLeast(1)
            val bitmap = try {
                createBitmap(bw, bh)
            } catch (_: OutOfMemoryError) {
                continue
            }
            val rect = RectF(left, top, left + bw / zoom, top + bh / zoom)
            val z = zoom
            val version = pageVersion[i]
            val generation = layoutGeneration
            val requestedFor = src
            // pixels per point at this zoom, and where the patch starts within the page, in pixels
            val scale = pageScale[i] * z
            val offsetX = (left - margin) * z
            val offsetY = (top - pageTop[i]) * z
            val request = Request()
            request.handle = src.render(i, bitmap, scale, offsetX, offsetY) { ok ->
                request.finished = true
                if (pendingDetail[i] === request) pendingDetail.remove(i)
                if (!ok || source !== requestedFor || i >= pageCount || version != pageVersion[i] || z != zoom ||
                    generation != layoutGeneration
                ) {
                    bitmap.recycle()
                } else {
                    detail.remove(i)?.bitmap?.recycle()
                    detail[i] = Tile(bitmap, version, rect, z)
                    invalidate()
                }
            }
            if (!request.finished) pendingDetail[i] = request
        }
    }

    private fun cancelAll() {
        handler.removeCallbacks(detailRunnable)
        // Cancelling makes the source report back, which edits these maps: iterate over copies.
        val running = ArrayList(pendingBase.values) + ArrayList(pendingDetail.values)
        pendingBase.clear()
        pendingDetail.clear()
        for (r in running) r.handle?.cancel()
    }

    private fun recycleAll() {
        for (t in base.values) t.bitmap.recycle()
        for (t in detail.values) t.bitmap.recycle()
        base.clear()
        detail.clear()
        baseBytes = 0
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAll()
        scroller.forceFinished(true)
    }

    /** Frees every bitmap; call when the hosting screen goes away for good. */
    fun release() {
        cancelAll()
        recycleAll()
        source = null
        pageCount = 0
    }

    companion object {
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 8f

        /** Above this zoom the base bitmap is visibly soft and a detail patch is rendered. */
        private const val DETAIL_FROM_ZOOM = 1.05f
        private const val DETAIL_DELAY_MS = 140L
        private const val MAX_BASE_PIXELS = 12_000_000L

        /** What a fingertip covers around the point a tap is reported at, in dp (see [tapReach]). */
        private const val TAP_REACH_DP = 14f

        /** [tapReach] in points of the page, at the least and at the most. */
        const val MIN_TAP_REACH = 3f
        const val MAX_TAP_REACH = 18f

        /** How far outside a chosen box its mark is drawn, in points of the page (at the least). */
        private const val CHOSEN_GROW = 1.5f

        /** What is drawn in place of a form's tick boxes is black, as the forms' own ticks nearly always are. */
        private const val STAND_IN_COLOUR = 0xFF000000.toInt()

        /** The outline of such a box, in points of the page. */
        private const val FRAME_WIDTH = 0.8f

        /** The dot of an option that is chosen, as a share of the box. */
        private const val DOT_RADIUS = 0.25f

        /**
         * The tick, in a square of side 1 with y running down, and the width of its line: the
         * same tick the engine draws into a box that is no form field (`BoxMark` in pdfcore).
         */
        private val TICK = floatArrayOf(0.20f, 0.54f, 0.40f, 0.75f, 0.81f, 0.24f)
        private const val TICK_WIDTH = 0.115f
    }
}
