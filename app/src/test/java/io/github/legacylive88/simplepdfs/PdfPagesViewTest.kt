package io.github.legacylive88.simplepdfs

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.legacylive88.simplepdfs.pdfcore.MarkupInfo
import io.github.legacylive88.simplepdfs.view.PdfPagesView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** Layout, scrolling, pinch zooming (feature 4) and tap reporting of the page view. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h640dp-mdpi") // density 1: one dp is one pixel, which keeps the numbers readable
class PdfPagesViewTest {

    private class Source(initial: List<FloatArray>) : PdfPagesView.PageSource {
        val sizes = ArrayList(initial)
        val requests = ArrayList<String>()
        val pending = ArrayList<Pair<Bitmap, (Boolean) -> Unit>>()
        override val pageCount: Int get() = sizes.size
        override fun pageSize(pageIndex: Int): FloatArray = sizes[pageIndex]
        override fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float, done: (Boolean) -> Unit): PdfPagesView.Cancellable {
            requests.add("page=$pageIndex ${bitmap.width}x${bitmap.height} scale=%.3f off=%.0f,%.0f".format(scale, offsetX, offsetY))
            // white paper, as a renderer delivers it
            bitmap.eraseColor(android.graphics.Color.WHITE)
            val entry = Pair(bitmap, done)
            pending.add(entry)
            return PdfPagesView.Cancellable { pending.remove(entry) }
        }
        override fun markups(pageIndex: Int): List<MarkupInfo> = emptyList()
        var standIns: Map<Int, List<PdfPagesView.BoxStandIn>> = emptyMap()
        override fun boxStandIns(pageIndex: Int): List<PdfPagesView.BoxStandIn> = standIns[pageIndex] ?: emptyList()
        fun deliver() {
            val copy = ArrayList(pending)
            pending.clear()
            for ((_, done) in copy) done(true)
        }
    }

    private class Taps : PdfPagesView.Listener {
        val log = ArrayList<String>()
        var viewport = ""
        override fun onTap(pageIndex: Int, x: Float, y: Float) { log.add("tap $pageIndex %.0f,%.0f".format(x, y)) }
        override fun onDoubleTap(pageIndex: Int, x: Float, y: Float) { log.add("double $pageIndex %.0f,%.0f".format(x, y)) }
        override fun onViewportChanged(currentPage: Int, zoom: Float) { viewport = "$currentPage@%.2f".format(zoom) }
    }

    private lateinit var view: PdfPagesView
    private lateinit var source: Source
    private val taps = Taps()

    // 360 px wide view, 6 px margins: pages are 348 px wide. A 612 x 792 pt page is 348 x 450.35 px.
    private val pageW = 348f
    private val scale = 348f / 612f
    private val pageH = 792f * scale

    @Before
    fun setUp() {
        view = PdfPagesView(ApplicationProvider.getApplicationContext())
        view.listener = taps
        source = Source(List(5) { floatArrayOf(612f, 792f) })
        view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 360, 640)
        view.setSource(source)
    }

    private fun draw() {
        picture()
    }

    /** What the view shows, pixel for pixel. */
    private fun picture(): Bitmap {
        val bitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        return bitmap
    }

    private fun idle(ms: Long = 0) {
        if (ms > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) else shadowOf(Looper.getMainLooper()).idle()
    }

    private var clock = 1000L

    private fun tapAt(x: Float, y: Float, gapBefore: Long = 1000) {
        clock += gapBefore
        val down = MotionEvent.obtain(clock, clock, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(clock, clock + 30, MotionEvent.ACTION_UP, x, y, 0)
        clock += 30
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    @Test
    fun pagesAreStackedAtFullWidthAndTheFirstOneIsVisible() {
        assertEquals(0, view.firstVisiblePage())
        assertEquals("0@1.00", taps.viewport)
        // top-left of page 0 is at the left margin, one gap (8) from the top
        val origin = view.pageToScreen(0, 0f, 0f)
        assertEquals(6f, origin[0], 0.01f)
        assertEquals(8f, origin[1], 0.01f)
        val second = view.pageToScreen(1, 0f, 0f)
        assertEquals(8f + pageH + 8f, second[1], 0.01f)
        // the bottom-right corner of the page maps to the right margin
        val corner = view.pageToScreen(0, 612f, 792f)
        assertEquals(354f, corner[0], 0.01f)
    }

    @Test
    fun visiblePagesAndTheNextOneAreRenderedAtTheWidthOfTheView() {
        draw()
        // 640 px of height show page 0 and the top of page 1; page 2 is prepared ahead so it
        // is ready when it scrolls into view. Pages 3 and 4 are not touched.
        assertEquals(
            listOf("page=0 348x450 scale=0.569 off=0,0", "page=1 348x450 scale=0.569 off=0,0", "page=2 348x450 scale=0.569 off=0,0"),
            source.requests,
        )
        draw()
        assertEquals("no duplicate requests while one is pending", 3, source.requests.size)
        source.deliver()
        draw()
        assertEquals("nor once the pictures have arrived", 3, source.requests.size)
    }

    @Test
    fun aRequestThatIsCancelledAndReplacedIsNotMistakenForItsReplacement() {
        draw()
        val firstRound = ArrayList(source.pending)
        view.invalidatePage(0) // cancels the pending request for page 0 ...
        draw()                 // ... and asks again
        assertEquals(4, source.requests.size)
        // the cancelled request reports back late, as a real renderer does
        firstRound.first { it.first.width == 348 }.second(false)
        draw()
        assertEquals("the replacement is still known to be on its way", 4, source.requests.size)
    }

    @Test
    fun screenPositionsMapBackToPagePositions() {
        val p = view.pageToScreen(1, 100f, 200f)
        val back = view.screenToPage(p[0], p[1])!!
        assertEquals(1, back[0].toInt())
        assertEquals(100f, back[1], 0.05f)
        assertEquals(200f, back[2], 0.05f)
        pinch(180f, 320f, 180f, 300f)
        assertTrue(view.zoom > 1.2f)
        val q = view.pageToScreen(1, 100f, 200f)
        val again = view.screenToPage(q[0], q[1])!!
        assertEquals(1, again[0].toInt())
        assertEquals(100f, again[1], 0.05f)
        assertEquals(200f, again[2], 0.05f)
    }

    /**
     * Two fingers on a horizontal line around a centre that move apart (or together): the
     * pinch gesture. The fingers start far enough apart for the system to take them for one.
     */
    private fun pinch(centreX: Float, centreY: Float, fromSpan: Float, toSpan: Float, steps: Int = 12) {
        clock += 1000
        val start = clock
        fun send(action: Int, span: Float, pointers: Int) {
            val properties = Array(pointers) { i ->
                MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
            }
            val coordinates = Array(pointers) { i ->
                MotionEvent.PointerCoords().apply {
                    x = centreX + (if (i == 0) -span / 2 else span / 2)
                    y = centreY
                    pressure = 1f
                    size = 1f
                }
            }
            val e = MotionEvent.obtain(start, clock, action, pointers, properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.dispatchTouchEvent(e)
            e.recycle()
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, fromSpan, 1)
        clock += 20
        send(MotionEvent.ACTION_POINTER_DOWN or second, fromSpan, 2)
        for (i in 1..steps) {
            clock += 20
            send(MotionEvent.ACTION_MOVE, fromSpan + (toSpan - fromSpan) * i / steps, 2)
        }
        clock += 300 // the fingers rest before they lift, so nothing flings
        send(MotionEvent.ACTION_MOVE, toSpan, 2)
        clock += 20
        send(MotionEvent.ACTION_POINTER_UP or second, toSpan, 2)
        clock += 20
        send(MotionEvent.ACTION_UP, toSpan, 1)
        idle(500)
    }

    @Test
    fun pinchingZoomsWithinLimitsAndKeepsTheSpotBetweenTheFingersInPlace() {
        assertEquals(1f, view.zoom, 0.0001f)
        val spotBefore = view.screenToPage(180f, 320f)!!
        pinch(180f, 320f, 180f, 320f)
        assertTrue("spreading the fingers magnifies: ${view.zoom}", view.zoom > 1.4f && view.zoom < 1.8f)
        assertEquals("0@%.2f".format(view.zoom), taps.viewport)
        val spotAfter = view.screenToPage(180f, 320f)!!
        assertEquals("what was between the fingers still is", spotBefore[1], spotAfter[1], 1.5f)
        assertEquals(spotBefore[2], spotAfter[2], 1.5f)

        val magnified = view.zoom
        pinch(180f, 320f, 320f, 200f)
        assertTrue("bringing the fingers together reduces again: ${view.zoom}", view.zoom < magnified - 0.3f)

        repeat(12) { pinch(180f, 320f, 180f, 340f) }
        assertEquals(PdfPagesView.MAX_ZOOM, view.zoom, 0.001f)
        repeat(20) { pinch(180f, 320f, 340f, 180f) }
        assertEquals(PdfPagesView.MIN_ZOOM, view.zoom, 0.001f)
        // zoomed out, the narrower strip is centred
        assertEquals((360f - 360f * 0.5f) / 2f + 6f * 0.5f, view.pageToScreen(0, 0f, 0f)[0], 0.01f)
    }

    @Test
    fun aPinchIsNotATapAndDoesNotScrollAway() {
        view.scrollToPage(2)
        pinch(180f, 320f, 180f, 300f)
        idle(600)
        assertTrue("no tap is reported for a pinch: ${taps.log}", taps.log.isEmpty())
        assertEquals(2, view.currentPage())
    }

    @Test
    fun whenZoomedInTheVisiblePartIsRenderedSharply() {
        draw(); source.deliver(); source.requests.clear()
        pinch(180f, 320f, 180f, 340f)
        assertTrue(view.zoom > 1.5f)
        idle(400) // the detail patch is requested once things settle
        val exact = "scale=%.3f".format(scale * view.zoom)
        val detail = source.requests.filter { it.contains(exact) }
        assertTrue("a patch at the exact zoom ($exact) was requested: ${source.requests}", detail.isNotEmpty())
        // it is about the size of the screen, not the size of the whole magnified page
        val size = Regex("(\\d+)x(\\d+)").find(detail[0])!!
        assertTrue(size.groupValues[1].toInt() <= 360 * 3 / 2 + 2)
        assertTrue(size.groupValues[2].toInt() <= 640 * 3 / 2 + 2)
    }

    @Test
    fun aTapIsReportedInPageCoordinatesAfterTheDoubleTapWindow() {
        val p = view.pageToScreen(0, 300f, 400f)
        tapAt(p[0], p[1])
        assertTrue("not yet: it could become a double tap", taps.log.isEmpty())
        idle(400)
        assertEquals(listOf("tap 0 300,400"), taps.log)
    }

    @Test
    fun aDoubleTapIsReportedOnceAndNotAsTaps() {
        val p = view.pageToScreen(0, 300f, 400f)
        tapAt(p[0], p[1])
        tapAt(p[0], p[1], gapBefore = 100)
        idle(400)
        assertEquals(listOf("double 0 300,400"), taps.log)
    }

    @Test
    fun whileSelectingEveryTapCountsImmediatelyAndOnlyOnce() {
        view.immediateTaps = true
        val a = view.pageToScreen(0, 100f, 150f)
        tapAt(a[0], a[1])
        assertEquals("no waiting in select mode", listOf("tap 0 100,150"), taps.log)

        // The second tap ends select mode. The detector's late confirmation of that same tap
        // must not arrive as one more tap (it would clear the selection that was just made).
        val b = view.pageToScreen(0, 300f, 400f)
        tapAt(b[0], b[1])
        view.immediateTaps = false
        idle(400)
        assertEquals(listOf("tap 0 100,150", "tap 0 300,400"), taps.log)
    }

    @Test
    fun aDoubleTapWhileSelectingIsTwoTaps() {
        view.immediateTaps = true
        val p = view.pageToScreen(0, 300f, 400f)
        tapAt(p[0], p[1])
        tapAt(p[0], p[1], gapBefore = 100)
        idle(400)
        assertEquals(listOf("tap 0 300,400", "tap 0 300,400"), taps.log)
    }

    @Test
    fun whileSigningATapCountsAtOnceAndASecondQuickTapNotAtAll() {
        view.immediateTaps = true
        view.secondTapIgnored = true
        val p = view.pageToScreen(0, 300f, 400f)
        tapAt(p[0], p[1])
        assertEquals("no waiting while signing", listOf("tap 0 300,400"), taps.log)
        tapAt(p[0] + 3f, p[1] + 2f, gapBefore = 100)
        idle(400)
        assertEquals("a slip of the finger is not a second signature", listOf("tap 0 300,400"), taps.log)

        // a tap that is not part of a double tap counts again, wherever it is
        tapAt(p[0], p[1])
        val q = view.pageToScreen(0, 100f, 150f)
        tapAt(q[0], q[1], gapBefore = 500)
        idle(400)
        assertEquals(listOf("tap 0 300,400", "tap 0 300,400", "tap 0 100,150"), taps.log)

        // and once signing is over, two quick taps are a double tap as always
        view.immediateTaps = false
        view.secondTapIgnored = false
        taps.log.clear()
        tapAt(p[0], p[1], gapBefore = 500)
        tapAt(p[0], p[1], gapBefore = 100)
        idle(400)
        assertEquals(listOf("double 0 300,400"), taps.log)
    }

    @Test
    fun tapsBetweenPagesGoToTheNearerPageAndTapsBesideAPageAreClamped() {
        val bottomOfFirst = view.pageToScreen(0, 300f, 792f)
        tapAt(bottomOfFirst[0], bottomOfFirst[1] + 3f) // in the gap, nearer page 0
        idle(400)
        tapAt(2f, view.pageToScreen(1, 0f, 50f)[1]) // in the left margin
        idle(400)
        assertEquals(listOf("tap 0 300,792", "tap 1 0,50"), taps.log)
    }

    @Test
    fun scrollingStopsAtTheEndsAndReportsThePage() {
        view.scrollToPage(3)
        assertEquals(3, view.firstVisiblePage())
        assertEquals("3@1.00", taps.viewport)
        view.scrollToPage(4)
        // the last page cannot scroll past the end of the document
        val lastBottom = view.pageToScreen(4, 0f, 792f)[1]
        assertEquals("the document ends one gap above the bottom edge", 640f - 8f, lastBottom, 0.5f)
        view.scrollToPage(0)
        assertEquals(0, view.firstVisiblePage())
        assertEquals(8f, view.pageToScreen(0, 0f, 0f)[1], 0.01f)
    }

    @Test
    fun toolbarsThatCoverThePagesMoveTheContentClearOfThem() {
        view.setContentInsets(100, 60)
        assertEquals("the first page starts below the top bar", 108f, view.pageToScreen(0, 0f, 0f)[1], 0.01f)
        view.scrollToPage(4)
        assertEquals("and the last page ends above the bottom bar", 640f - 60f - 8f, view.pageToScreen(4, 0f, 792f)[1], 0.5f)
        view.setContentInsets(0, 0)
        assertEquals(640f - 8f, view.pageToScreen(4, 0f, 792f)[1], 0.5f)
    }

    @Test
    fun whenEveryPageMayHaveChangedEveryPageInViewIsRenderedAgain() {
        draw(); source.deliver(); source.requests.clear()
        draw()
        assertTrue(source.requests.isEmpty())
        // (a box of a form that shows on several pages was ticked)
        view.invalidateAllPages()
        draw()
        assertEquals(
            listOf("page=0 348x450 scale=0.569 off=0,0", "page=1 348x450 scale=0.569 off=0,0", "page=2 348x450 scale=0.569 off=0,0"),
            source.requests,
        )
        // also while pictures are still being made: those are given up and asked for again
        view.invalidateAllPages()
        draw()
        assertEquals(6, source.requests.size)
        assertEquals("only the newest three are still wanted", 3, source.pending.size)
        source.deliver()
        draw()
        assertEquals(6, source.requests.size)
        // pages that come into view later are fresh as well
        view.scrollToPage(4)
        draw()
        assertTrue(source.requests.any { it.startsWith("page=4 ") })
    }

    @Test
    fun howFarAFingerReachesOnThePageDependsOnHowLargeThePageIsOnTheScreen() {
        // 612 points across 348 pixels: a fingertip of 14 pixels covers 24 points – more than is ever taken to be meant
        assertEquals(PdfPagesView.MAX_TAP_REACH, view.tapReach(0), 0.001f)
        // magnified, it covers less of the page
        repeat(3) { pinch(180f, 320f, 180f, 340f) }
        assertTrue(view.zoom > 3f)
        assertEquals(14f / (scale * view.zoom), view.tapReach(0), 0.01f)
        assertTrue(view.tapReach(0) < 9f)
        // and never so little that a box has to be hit to the point
        repeat(12) { pinch(180f, 320f, 180f, 340f) }
        assertEquals(PdfPagesView.MAX_ZOOM, view.zoom, 0.001f)
        assertEquals(14f / (scale * 8f), view.tapReach(0), 0.01f)
        source.sizes[1] = floatArrayOf(100f, 140f)
        view.onPageSizesChanged()
        assertEquals("a small page, magnified", PdfPagesView.MIN_TAP_REACH, view.tapReach(1), 0.001f)
        // pages that are not there
        assertEquals(PdfPagesView.MIN_TAP_REACH, view.tapReach(-1), 0.001f)
        assertEquals(PdfPagesView.MIN_TAP_REACH, view.tapReach(5), 0.001f)
    }

    /** A view with one small page, so that a box of 13 points is 45 pixels on the screen. */
    private fun smallPage(): Float {
        source = Source(listOf(floatArrayOf(100f, 140f)))
        view.setSource(source)
        draw(); source.deliver()
        return 348f / 100f
    }

    /** Whether something black is drawn at a place of the screen (a place nothing is drawn at is not dark, it is not there). */
    private fun dark(bitmap: Bitmap, x: Float, y: Float): Boolean {
        val p = bitmap.getPixel(x.toInt(), y.toInt())
        return (p ushr 24) == 0xFF && ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF) < 3 * 100
    }

    private fun white(bitmap: Bitmap, x: Float, y: Float): Boolean = bitmap.getPixel(x.toInt(), y.toInt()) == 0xFFFFFFFF.toInt()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // really draws, so that the picture can be looked at
    fun whatStandsInForTheBoxesOfAFormIsDrawnOnThePage() {
        val k = smallPage()
        // a ticked box with its outline, a chosen option, an empty box with its outline, and a ticked box whose outline the page has
        source.standIns = mapOf(
            0 to listOf(
                PdfPagesView.BoxStandIn(20f, 20f, 33f, 33f, checked = true, round = false, framed = true),
                PdfPagesView.BoxStandIn(50f, 20f, 63f, 33f, checked = true, round = true, framed = true),
                PdfPagesView.BoxStandIn(20f, 50f, 33f, 63f, checked = false, round = false, framed = true),
                PdfPagesView.BoxStandIn(50f, 50f, 63f, 63f, checked = true, round = false, framed = false),
            ),
        )
        view.onMarkupsChanged()
        val shown = picture()
        fun at(x: Float, y: Float) = view.pageToScreen(0, x, y)

        // the ticked box: its outline, and the tick where its two strokes meet (0.40, 0.75 of the square)
        at(26.5f, 20.4f).let { assertTrue("the outline at the top", dark(shown, it[0], it[1])) }
        at(20.4f, 26.5f).let { assertTrue("the outline at the left", dark(shown, it[0], it[1])) }
        at(20f + 0.40f * 13f, 20f + 0.75f * 13f).let { assertTrue("the tick", dark(shown, it[0], it[1])) }
        at(20f + 0.81f * 13f, 20f + 0.24f * 13f).let { assertTrue("the end of its long stroke", dark(shown, it[0], it[1])) }
        at(30.5f, 30.5f).let { assertTrue("paper beside the tick", white(shown, it[0], it[1])) }
        at(17f, 26.5f).let { assertTrue("paper outside the box", white(shown, it[0], it[1])) }

        // the option: a ring with a dot in it, and nothing in the corners of its square
        at(56.5f, 26.5f).let { assertTrue("the dot", dark(shown, it[0], it[1])) }
        at(56.5f, 20.4f).let { assertTrue("the ring at the top", dark(shown, it[0], it[1])) }
        at(50.6f, 20.6f).let { assertTrue("no corner: it is round", white(shown, it[0], it[1])) }
        at(56.5f, 23f).let { assertTrue("paper between ring and dot", white(shown, it[0], it[1])) }

        // the empty box: its outline and nothing in it
        at(26.5f, 50.4f).let { assertTrue("the outline of the empty box", dark(shown, it[0], it[1])) }
        at(20f + 0.40f * 13f, 50f + 0.75f * 13f).let { assertTrue("no tick in it", white(shown, it[0], it[1])) }

        // the box whose outline is on the page: a tick and no outline
        at(50f + 0.40f * 13f, 50f + 0.75f * 13f).let { assertTrue("the tick", dark(shown, it[0], it[1])) }
        at(56.5f, 50.4f).let { assertTrue("no outline is added", white(shown, it[0], it[1])) }

        // when the form says otherwise, that is what is drawn
        source.standIns = emptyMap()
        view.onMarkupsChanged()
        val cleared = picture()
        at(20f + 0.40f * 13f, 20f + 0.75f * 13f).let { assertTrue(white(cleared, it[0], it[1])) }
        at(26.5f, 20.4f).let { assertTrue(white(cleared, it[0], it[1])) }
        assertTrue(k > 3f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // really draws, so that the picture can be looked at
    fun theBoxThatIsOnOfferIsMarkedAndTheMarkGoesWithIt() {
        val k = smallPage()
        val before = picture()
        // the inside of a box at 20…32 points: the mark goes around it, a little outside
        view.setChosenBox(0, 20f, 20f, 32f, 32f)
        val marked = picture()
        val grow = maxOf(3f, 1.5f * k)
        val top = view.pageToScreen(0, 26f, 20f)
        val middle = view.pageToScreen(0, 26f, 26f)
        val far = view.pageToScreen(0, 60f, 60f)
        fun colour(b: Bitmap, x: Float, y: Float) = b.getPixel(x.toInt(), y.toInt()).also { assertEquals("something is drawn there", 0xFF, it ushr 24) } and 0xFFFFFF
        assertEquals("paper before", 0xFFFFFF, colour(before, top[0], top[1] - grow))
        assertTrue("a line around the box", colour(marked, top[0], top[1] - grow) != 0xFFFFFF)
        assertTrue("the box itself is tinted, not hidden", colour(marked, middle[0], middle[1]) != 0xFFFFFF && !dark(marked, middle[0], middle[1]))
        assertEquals("nothing elsewhere", 0xFFFFFF, colour(marked, far[0], far[1]))

        // another box is offered: the mark moves
        view.setChosenBox(0, 54f, 54f, 66f, 66f)
        val moved = picture()
        assertEquals(0xFFFFFF, colour(moved, middle[0], middle[1]))
        assertTrue(colour(moved, far[0], far[1]) != 0xFFFFFF)
        // the offer is over
        view.setChosenBox(-1, 0f, 0f, 0f, 0f)
        val gone = picture()
        assertEquals(0xFFFFFF, colour(gone, far[0], far[1]))
        // a mark does not outlive its document
        view.setChosenBox(0, 20f, 20f, 32f, 32f)
        view.setSource(source)
        draw(); source.deliver()
        assertEquals(0xFFFFFF, colour(picture(), middle[0], middle[1]))
    }

    @Test
    fun aBoxOnOfferIsNotLeftUnderTheStripThatOffersIt() {
        // Page 2 begins 466 pixels down. A box on it 250 to 262 points down its page is on
        // the screen at about 608 to 615: in view, just above the lower edge (640).
        val before = view.pageToScreen(1, 100f, 262f)[1]
        assertTrue(before > 600f && before < 640f)
        view.setChosenBox(1, 100f, 250f, 112f, 262f)
        assertEquals("it is in view: nothing moves", before, view.pageToScreen(1, 100f, 262f)[1], 0.01f)

        // The strip with the offer comes up over the lowest 90 pixels.
        view.setContentInsets(0, 90)
        val bottom = view.pageToScreen(1, 100f, 262f)[1]
        assertTrue("the box is above the strip, with its mark and a little air: $bottom", bottom <= 640f - 90f - 9f + 0.01f)
        assertTrue("and no further up than that takes: $bottom", bottom >= 640f - 90f - 12f)
        val left = view.pageToScreen(1, 100f, 262f)[0]
        assertEquals("sideways nothing moves", view.pageToScreen(1, 100f, 250f)[0], left, 0.01f)

        // The offer is taken up or put away and the strip goes: the pages stay where they are.
        view.setChosenBox(-1, 0f, 0f, 0f, 0f)
        view.setContentInsets(0, 0)
        assertEquals(bottom, view.pageToScreen(1, 100f, 262f)[1], 0.01f)

        // A box that the strip does not reach stays put when the strip comes.
        val high = view.pageToScreen(0, 100f, 300f)[1]
        view.setChosenBox(0, 100f, 288f, 112f, 300f)
        view.setContentInsets(0, 90)
        assertEquals(high, view.pageToScreen(0, 100f, 300f)[1], 0.01f)
        view.setContentInsets(0, 0)

        // A box under a bar at the top is brought down below it.
        view.setChosenBox(-1, 0f, 0f, 0f, 0f)
        view.setContentInsets(120, 0)
        val under = view.pageToScreen(0, 100f, 150f)[1]
        assertTrue("it is under the bar: $under", under < 120f)
        view.setChosenBox(0, 100f, 150f, 112f, 162f)
        assertTrue("now it is below it", view.pageToScreen(0, 100f, 150f)[1] >= 120f + 9f - 0.01f)

        // Magnified until it does not fit between the bars, it is left where it is.
        view.setChosenBox(-1, 0f, 0f, 0f, 0f)
        view.setContentInsets(0, 0)
        repeat(12) { pinch(180f, 320f, 180f, 340f) }
        val placed = view.pageToScreen(0, 0f, 0f)[1]
        view.setChosenBox(0, 10f, 10f, 400f, 600f)
        assertEquals(placed, view.pageToScreen(0, 0f, 0f)[1], 0.01f)
    }

    @Test
    fun anEditedPageIsRenderedAgainWhileTheOldPictureStaysUp() {
        draw(); source.deliver(); source.requests.clear()
        draw()
        assertTrue(source.requests.isEmpty())
        view.invalidatePage(0)
        draw()
        assertEquals(listOf("page=0 348x450 scale=0.569 off=0,0"), source.requests)
    }

    @Test
    fun newPageSizesKeepTheReaderOnTheSamePage() {
        view.scrollToPage(2)
        val mixed = Source(listOf(floatArrayOf(612f, 792f), floatArrayOf(792f, 612f), floatArrayOf(612f, 792f), floatArrayOf(612f, 792f), floatArrayOf(612f, 792f)))
        // same source object is required for a relayout; emulate lazily measured sizes instead
        val sizes = ArrayList(List(5) { floatArrayOf(612f, 792f) })
        val lazy = object : PdfPagesView.PageSource {
            override val pageCount = 5
            override fun pageSize(pageIndex: Int) = sizes[pageIndex]
            override fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float, done: (Boolean) -> Unit) = PdfPagesView.Cancellable { }
            override fun markups(pageIndex: Int) = emptyList<MarkupInfo>()
        }
        assertNotNull(mixed)
        view.setSource(lazy)
        view.scrollToPage(2)
        assertEquals(2, view.firstVisiblePage())
        sizes[1] = floatArrayOf(792f, 612f) // page 2 of the document turns out to be landscape
        view.onPageSizesChanged()
        assertEquals("still on the same page although the one above it shrank", 2, view.firstVisiblePage())
    }

    @Test
    fun aPictureMadeForTheSizeAPageWasTakenToHaveGoesWhenItsRealSizeIsKnown() {
        // The regression test for a page shown squeezed and cut off, with its highlights
        // beside the words. Until a page has been measured it is taken to be as large as the
        // first, and pictures are asked for at once. Page 1 turns out to lie on its side.
        val landscape = "page=1 348x269 scale=0.439 off=0,0" // 792 x 612 pt at the width of the view
        draw()
        assertTrue("${source.requests}", source.requests.contains("page=1 348x450 scale=0.569 off=0,0"))
        val made = source.pending.map { it.first }
        source.deliver()
        draw()
        assertTrue("three pictures, in use", made.size == 3 && made.none { it.isRecycled })
        source.sizes[1] = floatArrayOf(792f, 612f)
        source.requests.clear()
        view.onPageSizesChanged()
        assertTrue("the picture made for the wrong size is thrown away", made[1].isRecycled)
        assertFalse("the pictures of the other pages are kept", made[0].isRecycled || made[2].isRecycled)
        draw()
        assertEquals("and the page is asked for as it is", listOf(landscape), source.requests)
        draw()
        assertEquals("once", 1, source.requests.size)
        source.deliver()
        draw()
        assertEquals(1, source.requests.size)

        // When nothing turned out different, nothing is thrown away.
        view.onPageSizesChanged()
        draw()
        idle(400)
        assertEquals(1, source.requests.size)

        // The same while the picture is still being made: what arrives afterwards was made
        // for the wrong size, and is not kept either.
        source = Source(List(5) { floatArrayOf(612f, 792f) })
        view.setSource(source)
        draw()
        val onTheWay = ArrayList(source.pending)
        assertEquals(3, onTheWay.size)
        source.sizes[1] = floatArrayOf(792f, 612f)
        source.requests.clear()
        view.onPageSizesChanged()
        assertFalse("it is no longer waited for", source.pending.contains(onTheWay[1]))
        assertTrue("the others are", source.pending.contains(onTheWay[0]) && source.pending.contains(onTheWay[2]))
        // … and reports back as done all the same, as a render that had just finished would
        onTheWay[1].second(true)
        assertTrue("what it made is thrown away", onTheWay[1].first.isRecycled)
        draw()
        assertEquals(listOf(landscape), source.requests)
        source.deliver()
        draw()
        assertEquals(1, source.requests.size)
        assertFalse(onTheWay[0].first.isRecycled || onTheWay[2].first.isRecycled)
    }

    @Test
    fun sharpPatchesAreMadeAgainWhenTheirPageComesToLieElsewhere() {
        // A sharp patch is remembered by where it lies in the document. When a page above
        // turns out to have another size, that is no longer where its page is.
        view.scrollToPage(1)
        draw(); source.deliver(); source.requests.clear()
        pinch(180f, 320f, 180f, 340f)
        assertTrue(view.zoom > 1.5f)
        idle(400)
        val exact = "scale=%.3f".format(scale * view.zoom)
        assertTrue("patches at the exact zoom were asked for: ${source.requests}", source.requests.any { it.contains(exact) })
        // some are still being made when the page above changes
        val onTheWay = ArrayList(source.pending)
        assertTrue(onTheWay.isNotEmpty())
        source.sizes[0] = floatArrayOf(792f, 612f)
        source.requests.clear()
        view.onPageSizesChanged()
        assertTrue("they are no longer waited for", source.pending.none { it in onTheWay })
        for ((_, done) in onTheWay) done(true)
        assertTrue("and what they made is thrown away", onTheWay.all { it.first.isRecycled })
        idle(400)
        val again = source.requests.filter { it.contains(exact) }
        assertTrue("patches are asked for again: ${source.requests}", again.isNotEmpty())

        // and the ones that had arrived go as well
        val arrived = source.pending.map { it.first }
        source.deliver()
        draw()
        assertTrue(arrived.isNotEmpty() && arrived.none { it.isRecycled })
        val patches = arrived.filter { it.width != 348 }
        assertTrue("there are patches among them", patches.isNotEmpty())
        source.sizes[0] = floatArrayOf(612f, 792f)
        source.requests.clear()
        view.onPageSizesChanged()
        assertTrue("the patches are thrown away", patches.all { it.isRecycled })
        idle(400)
        assertTrue("and asked for again: ${source.requests}", source.requests.any { it.contains(exact) })
    }

    @Test
    fun theCurrentPageIsTheOneThatFillsMostOfTheScreen() {
        view.scrollToPage(1)
        assertEquals(1, view.currentPage())
        assertEquals("1@1.00", taps.viewport)
        assertTrue(view.isPageVisible(1) && view.isPageVisible(2))
        assertFalse(view.isPageVisible(0) || view.isPageVisible(3))
        // page 2 starts 458 px down a 640 px screen; move it up until it covers more than page 1 does
        dragBy(-100f)
        assertEquals("page 1 still covers more of the screen", 1, view.currentPage())
        dragBy(-140f)
        assertEquals("the page at the top is still page 1", 1, view.firstVisiblePage())
        assertEquals("but most of the screen now shows page 2", 2, view.currentPage())
        assertEquals("2@1.00", taps.viewport)
    }

    @Test
    fun whenPagesAreRemovedTheRestIsLaidOutAgainAndOldPicturesAreNotReused() {
        view.scrollToPage(3)
        draw()
        val inFlight = ArrayList(source.pending)
        assertTrue(inFlight.isNotEmpty())
        pinch(180f, 320f, 180f, 280f)
        val zoom = view.zoom

        // page 3 (a tall one, to tell them apart) is all that is left behind page 1
        source.sizes.clear()
        source.sizes.addAll(listOf(floatArrayOf(612f, 792f), floatArrayOf(612f, 792f), floatArrayOf(612f, 1224f)))
        source.requests.clear()
        view.onDocumentChanged(showPage = 2)

        assertEquals("the magnification is kept", zoom, view.zoom, 0.0001f)
        assertEquals(2, view.currentPage())
        assertEquals("2@%.2f".format(zoom), taps.viewport)
        assertEquals("the page to show is at the top, one gap down", 8f * zoom, view.pageToScreen(2, 0f, 0f)[1], 0.5f)
        assertNull("there is no fourth page any more", view.screenToPage(180f, 5000f)?.takeIf { it[0].toInt() > 2 })
        assertFalse(view.isPageVisible(3))

        // renders that were under way when the pages changed are for other pages now: they
        // are cancelled, and an answer that still arrives is not shown as the new page
        assertTrue("old requests were cancelled", source.pending.none { it in inFlight })
        for ((_, done) in inFlight) done(true)
        draw()
        assertTrue("the visible page is requested afresh: ${source.requests}", source.requests.any { it.startsWith("page=2 348x696") })
    }

    @Test
    fun whenPagesAreAddedTheyAppearAndTheViewShowsTheFirstOfThem() {
        draw(); source.deliver()
        source.sizes.addAll(1, listOf(floatArrayOf(400f, 600f), floatArrayOf(400f, 600f)))
        source.requests.clear()
        view.onDocumentChanged(showPage = 1)
        assertEquals(1, view.currentPage())
        assertEquals(8f, view.pageToScreen(1, 0f, 0f)[1], 0.5f)
        draw()
        // 400 x 600 pt at the width of the view is 348 x 522 px
        assertTrue("${source.requests}", source.requests.any { it.startsWith("page=1 348x522") })
        // the last page of seven can be reached
        view.scrollToPage(6)
        assertEquals(6, view.currentPage())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // really draws, so that a picture can be told from empty paper
    fun whenAPageIsPutInBehindThePageBeingEditedTheReaderStaysAndThePicturesBeforeItStayUpUntilTheNewOnesArrive() {
        // the reader is part way down page 2: its lower half and the upper part of page 3 are in view
        view.scrollToPage(1)
        dragBy(-150f)
        draw()
        // the pictures arrive in a colour that tells them from empty paper
        for ((bitmap, _) in source.pending) bitmap.eraseColor(0xFFFF0000.toInt())
        source.deliver()
        draw()
        val onTwo = view.screenToPage(180f, 200f)!!
        val onThree = view.screenToPage(180f, 450f)!!
        assertEquals(1, onTwo[0].toInt())
        assertEquals(2, onThree[0].toInt())
        fun red(b: Bitmap, y: Float) = b.getPixel(180, y.toInt()) == 0xFFFF0000.toInt()
        assertTrue(red(picture(), 200f) && red(picture(), 450f))
        val top = view.pageToScreen(1, 0f, 0f)[1]
        val zoom = view.zoom

        // An edit of page 2 put a new page in behind it, as page 3. Pages 1 and 2 are where
        // they were; from page 3 on, every page is another one now.
        source.sizes.add(2, floatArrayOf(612f, 792f))
        source.requests.clear()
        view.onDocumentChanged(showPage = -1, keepPictures = 2)

        assertEquals("the reader has not moved", top, view.pageToScreen(1, 0f, 0f)[1], 0.01f)
        assertEquals(zoom, view.zoom, 0.0001f)
        assertEquals(1, view.firstVisiblePage())
        var shown = picture()
        assertTrue("page 2 shows its old picture while the new one is drawn", red(shown, 200f))
        assertTrue("the new page 3 is empty paper until its picture arrives", white(shown, 180f, 450f))
        assertTrue("both are drawn afresh: ${source.requests}", source.requests.any { it.startsWith("page=1 ") } && source.requests.any { it.startsWith("page=2 ") })
        source.deliver()
        shown = picture()
        assertTrue("the new pictures replace the old", white(shown, 180f, 200f) && white(shown, 180f, 450f))
        view.scrollToPage(5)
        assertEquals("the sixth page can be reached", 5, view.currentPage())

        // Without pages to keep, every picture goes at once, as when a page is deleted.
        view.scrollToPage(1)
        dragBy(-150f)
        view.invalidateAllPages()
        draw()
        for ((bitmap, _) in source.pending) bitmap.eraseColor(0xFFFF0000.toInt())
        source.deliver()
        assertTrue(red(picture(), 200f))
        view.onDocumentChanged(showPage = -1)
        assertEquals(top, view.pageToScreen(1, 0f, 0f)[1], 0.01f)
        assertTrue(white(picture(), 180f, 200f))
    }

    /** Drags a finger vertically by [dy] pixels (negative: the pages move up), slowly, so nothing flings. */
    private fun dragBy(dy: Float) {
        clock += 1000
        val start = clock
        fun send(action: Int, y: Float) {
            val e = MotionEvent.obtain(start, clock, action, 180f, y, 0)
            view.dispatchTouchEvent(e)
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, 500f)
        for (i in 1..10) {
            clock += 40
            send(MotionEvent.ACTION_MOVE, 500f + dy * i / 10)
        }
        clock += 500 // the finger rests before it lifts
        send(MotionEvent.ACTION_MOVE, 500f + dy)
        clock += 20
        send(MotionEvent.ACTION_UP, 500f + dy)
        idle(500)
    }

    /** Lays the view out again at a new size, as turning the phone does. */
    private fun resize(width: Int, height: Int) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
    }

    @Test
    fun turningThePhoneKeepsTheTopOfThePageExactlyWhereItWas() {
        // The bars cover 100 px at the top in portrait and 80 px in landscape.
        view.setContentInsets(100, 60)
        view.scrollToPage(2)
        draw()
        assertEquals("page 3 sits one gap below the top bar", 108f, view.pageToScreen(2, 0f, 0f)[1], 0.01f)

        // The system lays out the page view and the bars in one pass; either may come first.
        resize(640, 360)
        view.setContentInsets(80, 50)
        assertEquals(2, view.firstVisiblePage())
        assertEquals("still one gap below the (now lower) bar", 88f, view.pageToScreen(2, 0f, 0f)[1], 0.01f)
        draw()

        // and back, this time with the bars resized before the page view
        view.setContentInsets(100, 60)
        resize(360, 640)
        assertEquals(2, view.firstVisiblePage())
        assertEquals(108f, view.pageToScreen(2, 0f, 0f)[1], 0.01f)
    }

    @Test
    fun turningThePhoneInTheMiddleOfAPageKeepsTheSameLineAtTheTop() {
        view.setContentInsets(100, 60)
        view.scrollToPage(1)
        // read on: a quarter of the way into page 2
        val quarter = 792f / 4f
        val down = view.pageToScreen(1, 0f, quarter)[1] - 100f
        dragBy(-down)
        draw()
        assertEquals(100f, view.pageToScreen(1, 0f, quarter)[1], 1f)

        resize(640, 360)
        view.setContentInsets(80, 50)
        assertEquals(1, view.firstVisiblePage())
        assertEquals("the same line is at the top, under the new bar", 80f, view.pageToScreen(1, 0f, quarter)[1], 1f)
    }

    @Test
    fun barsThatOnlyHideOrShowDoNotMoveThePages() {
        view.setContentInsets(100, 60)
        view.scrollToPage(2)
        draw()
        val before = view.pageToScreen(2, 0f, 0f)[1]
        view.setContentInsets(24, 0) // tools hidden: only the status bar is left
        assertEquals("nothing jumps under the reader's eye", before, view.pageToScreen(2, 0f, 0f)[1], 0.01f)
        view.setContentInsets(100, 60)
        assertEquals(before, view.pageToScreen(2, 0f, 0f)[1], 0.01f)
    }

    @Test
    fun withoutADocumentNothingHappens() {
        view.setSource(null)
        assertEquals(-1, view.firstVisiblePage())
        assertEquals(-1, view.currentPage())
        assertFalse(view.isPageVisible(0))
        view.onDocumentChanged(0)
        assertNull(view.screenToPage(100f, 100f))
        draw()
        tapAt(100f, 100f); idle(400)
        assertTrue(taps.log.isEmpty())
        assertEquals(SystemClock.uptimeMillis() >= 0, true)
    }
}
