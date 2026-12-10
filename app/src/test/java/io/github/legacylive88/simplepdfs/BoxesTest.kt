package io.github.legacylive88.simplepdfs

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import io.github.legacylive88.simplepdfs.sign.PictureReader
import io.github.legacylive88.simplepdfs.sign.SignatureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.min

/**
 * Ticking and clearing boxes with a tap, tested without a device: the real engine, the real
 * finder of boxes and the real file handling. Only the renderer is replaced – by pictures a
 * real renderer made of the fixture beforehand, with whatever the app has drawn on the page
 * since on top of them (see [PagePainter]). So the app is shown its own tick when it looks at
 * the page again, and what these tests see is the whole way round: tap, offer, button, file,
 * page, tap.
 *
 * What the user's file contains afterwards is read from it with PDFBox, by code that shares
 * nothing with the app ([DrawnShapes]).
 */
@RunWith(RobolectricTestRunner::class)
class BoxesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var vm: DocumentViewModel
    private lateinit var rasterizers: FakeRasterizer.Factory
    private lateinit var painter: PagePainter
    private val events = ArrayList<UiEvent>()
    private var collector: Job? = null
    private lateinit var file: File

    @Before
    fun setUp() {
        rasterizers = FakeRasterizer.Factory()
        // a device on which the app has not been used yet
        SignatureStore(app).clear()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        start()
    }

    @After
    fun tearDown() {
        DocumentViewModel.holdMeasuring = false
        collector?.cancel()
        vm.closeDocument()
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun start(verifier: SaveVerifier = reloadVerifier) {
        collector?.cancel()
        if (::vm.isInitialized) vm.closeDocument()
        events.clear()
        vm = DocumentViewModel(app, rasterizers, verifier, Dispatchers.IO, PictureReader { signaturePhoto() })
        collector = CoroutineScope(Dispatchers.Main.immediate).launch { vm.events.collect { events.add(it) } }
    }

    /**
     * What the renderer of the device is like.
     *
     * @param fitted it squeezes a page that does not measure whole points into them (Android
     *   14 and 16); otherwise it draws the page true to size and cuts the rest off (Android 7)
     * @param drawsForm it draws form fields (Android 15 and newer)
     */
    private fun device(pictures: Map<Int, List<PagePicture>> = emptyMap(), fitted: Boolean = false, drawsForm: Boolean = false): PagePainter {
        painter = PagePainter(pictures)
        painter.fitted = fitted
        painter.drawsForm = drawsForm
        rasterizers.painter = painter
        rasterizers.drawsPagesFitted = fitted
        rasterizers.drawnAnnotationKinds = if (drawsForm) setOf(AnnotationKind.FORM_FIELD) else emptySet()
        return painter
    }

    /** The pictures PDFium made of boxes.pdf (see tools/render_boxes.py). */
    private fun picturesOfBoxes() = mapOf(
        0 to listOf(PagePicture.load("boxes-page1"), PagePicture.load("boxes-none"), PagePicture.load("boxes-corner")),
        1 to listOf(PagePicture.load("boxes-turned")),
        2 to listOf(PagePicture.load("boxes-scan")),
    )

    private fun fixture(name: String): File {
        val f = File(tmp.newFolder(), name)
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        return f
    }

    /** Opens a document and waits until every page is known in its real size, as on a screen that has been looked at for a moment. */
    private fun open(source: File): File {
        file = source
        vm.open(Uri.fromFile(source), persist = false)
        awaitMain("document ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        if (!DocumentViewModel.holdMeasuring) {
            val sizes = PDDocument.load(source).use { doc ->
                (0 until doc.numberOfPages).map { i -> DisplayedPage(doc.getPage(i)).let { floatArrayOf(it.width.toInt().toFloat(), it.height.toInt().toFloat()) } }
            }
            awaitMain("pages measured") { sizes.indices.all { vm.pageSize(it).contentEquals(sizes[it]) } }
        }
        return source
    }

    private fun open(name: String): File = open(fixture(name))

    /** boxes.pdf as a device shows it. */
    private fun openBoxes(fitted: Boolean = false): File {
        device(picturesOfBoxes(), fitted = fitted)
        return open("boxes.pdf")
    }

    private fun idle() = awaitMain("idle") { !vm.lookingForBox && !vm.state.value.working && !vm.state.value.textBusy }

    /** A tap on a page with neither Select nor Sign switched on; returns what is on offer once the tap has been looked into. */
    private fun tap(page: Int, x: Float, y: Float, reach: Float = 3f): BoxChoice? {
        vm.onTap(page, x, y, reach)
        idle()
        return vm.state.value.box
    }

    /** The button of the offer. */
    private fun press() {
        assertNotNull("a box is on offer", vm.state.value.box)
        vm.applyBox()
        idle()
    }

    private fun undo() {
        vm.undo()
        idle()
    }

    private fun messages(): List<UiEvent.Message> = events.filterIsInstance<UiEvent.Message>()

    private fun lastMessage(): UiEvent.Message = messages().last()

    /** What the app has drawn on a page of the user's file, in the order it is drawn. */
    private fun marks(page: Int, f: File = file): List<DrawnShape> =
        DrawnShapes.of(f, page).filter { it.tag == "LSPTick" || it.tag == "LSPCover" }

    /** The page of boxes.pdf is A4; the fixture gives places from the bottom of the page, as PDF does. */
    private fun fromTop(y: Float) = 841.89f - y

    private fun assertOffer(what: String, offer: BoxChoice?, left: Float, top: Float, right: Float, bottom: Float, give: Float = 0.3f) {
        assertNotNull("$what is not on offer", offer)
        offer!!
        assertTrue(
            "$what: expected ($left, $top – $right, $bottom), on offer is (${offer.left}, ${offer.top} – ${offer.right}, ${offer.bottom})",
            abs(offer.left - left) <= give && abs(offer.top - top) <= give && abs(offer.right - right) <= give && abs(offer.bottom - bottom) <= give,
        )
    }

    /** [shape] is a tick, drawn into the middle of the box whose inside is given, and of a size that suits it. */
    private fun assertTick(shape: DrawnShape, left: Float, top: Float, right: Float, bottom: Float) {
        assertEquals("LSPTick", shape.tag)
        assertFalse("a tick is drawn with lines", shape.filled)
        assertEquals("in black", 0, shape.colour)
        assertEquals("two strokes: three points", 6, shape.outlines.single().size)
        val side = min(right - left, bottom - top)
        assertTrue("$shape lies inside ($left, $top – $right, $bottom)", shape.left > left && shape.top > top && shape.right < right && shape.bottom < bottom)
        val offX = (shape.left + shape.right) / 2 - (left + right) / 2
        val offY = (shape.top + shape.bottom) / 2 - (top + bottom) / 2
        assertTrue("$shape is in the middle of ($left, $top – $right, $bottom): off by $offX, $offY", abs(offX) <= 0.3f && abs(offY) <= 0.3f)
        val width = shape.right - shape.left
        assertTrue("the tick is about half as wide as the box: $width of $side", width > 0.45f * side && width < 0.75f * side)
        assertTrue("its line suits its size: ${shape.pen} for $side", shape.pen > 0.07f * side && shape.pen < 0.16f * side)
    }

    /** [shape] is a patch over the inside of a box, in one colour. */
    /**
     * [shape] is a patch over the inside of a box ([left], [top] – [right], [bottom]): inside
     * it on every side, [clear] of its lines at the least – the edge of a patch that shares a
     * pixel with a line takes ink off the line – and no further from them than [give]. (The
     * app aims at two tenths of a point: a tenth from the finder, a tenth for the patch.)
     */
    private fun assertCover(shape: DrawnShape, left: Float, top: Float, right: Float, bottom: Float, give: Float = 0.3f, clear: Float = 0.15f) {
        assertEquals("LSPCover", shape.tag)
        assertTrue("a patch is a filled shape", shape.filled)
        val apart = floatArrayOf(shape.left - left, shape.top - top, right - shape.right, bottom - shape.bottom)
        assertTrue(
            "$shape covers the inside ($left, $top – $right, $bottom) and stays clear of the lines: ${apart.toList()}",
            apart.all { it in clear..give },
        )
    }

    /** Name → value and the state of each of its boxes, for every button of the form, read with PDFBox. */
    private fun formState(f: File = file): Map<String, String> = PDDocument.load(f).use { doc ->
        val form = doc.documentCatalog.cosObject.getDictionaryObject(COSName.getPDFName("AcroForm")) as COSDictionary
        val fields = form.getDictionaryObject(COSName.FIELDS) as COSArray
        val result = LinkedHashMap<String, String>()
        for (i in 0 until fields.size()) {
            val field = fields.getObject(i) as COSDictionary
            if (field.getNameAsString(COSName.getPDFName("FT")) != "Btn") continue
            val kids = field.getDictionaryObject(COSName.KIDS) as? COSArray
            val widgets = if (kids != null) (0 until kids.size()).map { kids.getObject(it) as COSDictionary } else listOf(field)
            result[field.getString(COSName.T)] = (field.getNameAsString(COSName.V) ?: "-") + " " +
                widgets.joinToString(",") { it.getNameAsString(COSName.AS) ?: "-" }
        }
        result
    }

    /** A page made here: [content] is what it draws, in PDF's own words (y running up from the bottom). */
    private fun pageOf(content: String, width: Float = 300f, height: Float = 400f): File {
        val f = File(tmp.newFolder(), "made.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(width, height))
            doc.addPage(page)
            val stream = PDStream(doc)
            stream.createOutputStream().use { it.write(content.toByteArray(Charsets.ISO_8859_1)) }
            page.setContents(stream)
            doc.save(f)
        }
        return f
    }

    /** The outline of a box with rounded corners, as a path. */
    private fun rounded(x: Float, y: Float, w: Float, h: Float, r: Float): String {
        val k = 0.5523f * r
        return "${x + r} $y m ${x + w - r} $y l ${x + w - r + k} $y ${x + w} ${y + r - k} ${x + w} ${y + r} c " +
            "${x + w} ${y + h - r} l ${x + w} ${y + h - r + k} ${x + w - r + k} ${y + h} ${x + w - r} ${y + h} c " +
            "${x + r} ${y + h} l ${x + r - k} ${y + h} $x ${y + h - r + k} $x ${y + h - r} c " +
            "$x ${y + r} l $x ${y + r - k} ${x + r - k} $y ${x + r} $y c h S\n"
    }

    // tops of the rows of form_boxes.pdf as displayed (792 minus the upper edge of each field); every box is 13 points
    private val agreeTop = 79f
    private val newsletterTop = 109f
    private val colourTop = 139f
    private val sizeTop = 169f
    private val lockedTop = 199f
    private val bareTop = 229f
    private val bothTop = 259f

    private fun openForm(drawsForm: Boolean = false): File {
        device(drawsForm = drawsForm)
        val source = open("form_boxes.pdf")
        // The form has a field with something typed into it as well. A renderer that leaves
        // form fields out does not show that, which is said once the document is open.
        if (!drawsForm) awaitNotice()
        return source
    }

    /** Waits for what is said once a document is open that holds things the renderer leaves out. */
    private fun awaitNotice() = awaitMain("told what is not shown") { messages().any { it.text == R.string.msg_annotations_not_shown } }

    /** What the app draws in place of the form's boxes on a page, once it knows them. */
    private fun standIns(page: Int): List<String> {
        // the first time a page is asked about, the form is read in the background
        vm.boxStandIns(page)
        if (!painter.drawsForm) awaitMain("the form was read") { vm.formBoxesKnown(page) }
        return vm.boxStandIns(page).map {
            "${it.left.toInt()},${it.top.toInt()} " + (if (it.checked) "on" else "off") + (if (it.round) " round" else "") + (if (it.framed) " framed" else "")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes that are drawn on the page
    // ---------------------------------------------------------------------------------------------

    @Test
    fun anEmptyBoxIsOfferedForTickingAndTheTickGoesIntoTheFile() {
        val source = openBoxes()
        val original = source.readBytes()
        val top = fromTop(750f)

        val offer = tap(0, 78f, top + 6f)
        assertOffer("the plain box", offer, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        offer!!
        assertEquals(0, offer.pageIndex)
        assertFalse("it is empty", offer.marked)
        assertFalse("and only drawn", offer.form)
        assertEquals(BoxAction.TICK, offer.action)
        assertTrue("looking writes nothing", source.readBytes().contentEquals(original))
        assertTrue("and says nothing", messages().isEmpty())
        assertFalse(vm.state.value.canUndo)

        press()
        assertNull("the offer has been taken up", vm.state.value.box)
        assertTick(marks(0).single(), 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        assertEquals(UiEvent.Message(R.string.msg_box_ticked, undoable = true), lastMessage())
        assertTrue(vm.state.value.canUndo)
        assertEquals("the page is drawn again", UiEvent.PageChanged(0), events.last { it is UiEvent.PageChanged })
        assertTrue("from the file with the tick in it", DrawnShapes.of(rasterizers.lastOpened!!, 0).any { it.tag == "LSPTick" })
        assertTrue("the user's file grew; nothing in it was rewritten", source.readBytes().copyOf(original.size).contentEquals(original))

        // The app sees its own tick: the same box is now one that has something in it.
        val again = tap(0, 78f, top + 6f)
        assertOffer("the box, ticked", again, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        assertTrue(again!!.marked)
        assertEquals(BoxAction.CLEAR, again.action)
        press()
        assertEquals(UiEvent.Message(R.string.msg_box_cleared, undoable = true), lastMessage())
        assertTrue("the tick is taken off the page again: nothing is drawn over it", marks(0).isEmpty())
        assertFalse("and the box looks empty again", tap(0, 78f, top + 6f)!!.marked)
    }

    @Test
    fun undoTakesTheTickBackAndThePageIsAsItWas() {
        val source = openBoxes()
        val original = source.readBytes()
        val top = fromTop(750f)
        tap(0, 78f, top + 6f)
        press()
        assertEquals(1, marks(0).size)

        events.clear()
        undo()
        assertEquals(R.string.msg_undone_box, lastMessage().text)
        assertTrue(marks(0).isEmpty())
        assertArrayEquals("the user's file is what it was, byte for byte", original, source.readBytes())
        assertEquals("the page is drawn again, and brought into view", UiEvent.PageChanged(0, reveal = true), events.last { it is UiEvent.PageChanged })
        assertFalse(vm.state.value.canUndo)
        assertFalse("the box looks empty", tap(0, 78f, top + 6f)!!.marked)
    }

    @Test
    fun whatCameWithTheDocumentIsCoveredWithPaperAndTheBoxCanBeTickedAfterThat() {
        val source = openBoxes()
        val original = source.readBytes()
        // the box the sender ticked
        val top = fromTop(678f)
        val offer = tap(0, 78f, top + 6f)
        assertOffer("the box the sender ticked", offer, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        assertTrue("it has something in it", offer!!.marked)
        assertEquals(BoxAction.CLEAR, offer.action)

        press()
        val patch = marks(0).single()
        assertCover(patch, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        assertEquals("white, like the paper in the box", 0xFFFFFF, patch.colour)
        assertEquals("the box is square, and so is the patch", 0, patch.curves)
        assertTrue(
            "the patch does not reach into the lines of the box",
            patch.left >= 72.4f && patch.top >= top + 0.4f && patch.right <= 83.6f && patch.bottom <= top + 11.6f,
        )
        assertEquals(
            "it is said that the mark is still in the file",
            UiEvent.Message(R.string.msg_box_covered, long = true, undoable = true), lastMessage(),
        )

        // Now it is an empty box like any other ...
        val empty = tap(0, 78f, top + 6f)
        assertFalse("the box looks empty", empty!!.marked)
        press()
        assertEquals("the tick goes on top of the patch", listOf("LSPCover", "LSPTick"), marks(0).map { it.tag })
        assertTick(marks(0)[1], 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        // ... and the app's own tick comes off again while the patch stays.
        assertTrue(tap(0, 78f, top + 6f)!!.marked)
        press()
        assertEquals(listOf("LSPCover"), marks(0).map { it.tag })
        assertEquals(R.string.msg_box_cleared, lastMessage().text)
        assertFalse(tap(0, 78f, top + 6f)!!.marked)

        // Step by step back to what the sender sent.
        undo()
        assertEquals(listOf("LSPCover", "LSPTick"), marks(0).map { it.tag })
        undo()
        assertEquals(listOf("LSPCover"), marks(0).map { it.tag })
        undo()
        assertTrue(marks(0).isEmpty())
        assertArrayEquals(original, source.readBytes())
        assertTrue("and the sender's tick shows again", tap(0, 78f, top + 6f)!!.marked)
    }

    @Test
    fun aCrossIsClearedLikeATick() {
        openBoxes()
        val top = fromTop(642f)
        assertTrue(tap(0, 78f, top + 6f)!!.marked)
        press()
        assertCover(marks(0).single(), 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        assertFalse(tap(0, 78f, top + 6f)!!.marked)
    }

    @Test
    fun everyKindOfEmptyBoxOnThePageTakesATick() {
        openBoxes()
        // where each is, and how exactly its inside is known: lower left corner of its outline, its side, the width of its line
        val boxes = listOf(
            "the box of four bars" to floatArrayOf(72f, 702f, 10f, 1.2f),
            "the box with rounded corners" to floatArrayOf(71f, 557f, 14f, 0.8f),
            "the faint box" to floatArrayOf(72f, 522f, 12f, 0.5f),
            "the white box on the tinted band" to floatArrayOf(72f, 486f, 12f, 0.8f),
            "the first cell of the table" to floatArrayOf(72f, 432f, 18f, 0.6f),
            "the last cell of the table" to floatArrayOf(108f, 432f, 18f, 0.6f),
        )
        for ((i, entry) in boxes.withIndex()) {
            val (name, at) = entry
            val left = at[0] + at[3] / 2
            val top = fromTop(at[1] + at[2]) + at[3] / 2
            val right = at[0] + at[2] - at[3] / 2
            val bottom = fromTop(at[1]) - at[3] / 2
            val offer = tap(0, (left + right) / 2, (top + bottom) / 2)
            assertOffer(name, offer, left, top, right, bottom)
            assertFalse("$name is empty", offer!!.marked)
            press()
            val all = marks(0)
            assertEquals("$name: one tick more", i + 1, all.size)
            assertTick(all.last(), left, top, right, bottom)
            assertTrue("$name looks ticked now", tap(0, (left + right) / 2, (top + bottom) / 2)!!.marked)
            vm.dismissBox()
        }
        // each can be cleared again, in any order: the tick that is taken off is the one in the box
        val third = boxes[2].second
        tap(0, third[0] + 6f, fromTop(third[1] + 6f))
        press()
        val left = marks(0)
        assertEquals(boxes.size - 1, left.size)
        assertTrue("the tick in the faint box is the one that is gone", left.none { abs((it.top + it.bottom) / 2 - fromTop(third[1] + 6f)) < 3f })
    }

    @Test
    fun aBoxWithRoundedCornersIsClearedWithAPatchRoundedTheSame() {
        // A box of 14 points whose outline (0.8 wide) has corners of radius 3, with a cross in
        // it; next to it the same on a tinted band, square, to see what colour its patch gets.
        device()
        val source = open(
            pageOf(
                "0.85 0.92 1 rg 0 0 300 150 re f\n" +
                    "0 G 0.8 w\n" + rounded(100f, 286f, 14f, 14f, 3f) +
                    "103.5 289.5 m 110.5 296.5 l S 103.5 296.5 m 110.5 289.5 l S\n" +
                    "100 88 12 12 re S 103 91 m 109 97 l S 103 97 m 109 91 l S\n",
            ),
        )

        val offer = tap(0, 107f, 107f)
        assertOffer("the rounded box", offer, 100.4f, 100.4f, 113.6f, 113.6f)
        assertTrue(offer!!.marked)
        press()
        val patch = marks(0).single()
        assertCover(patch, 100.4f, 100.4f, 113.6f, 113.6f)
        assertEquals("each corner of the patch is a curve", 4, patch.curves)
        // (the inside of the outline is rounded by 3 less half the line: 2.6)
        val radius = patch.outlines.single()[0] - patch.left
        assertTrue("the patch is rounded as the inside of the box is: $radius", radius > 2.2f && radius < 3.1f)
        assertFalse("the outline is whole and the box empty", tap(0, 107f, 107f)!!.marked)

        // the box on the band: at 100…112 across, 300…312 down
        val tinted = tap(0, 106f, 306f)
        assertOffer("the box on the band", tinted, 100.4f, 300.4f, 111.6f, 311.6f)
        assertTrue(tinted!!.marked)
        press()
        val second = marks(0).last()
        assertCover(second, 100.4f, 300.4f, 111.6f, 311.6f)
        assertEquals("a square box gets a square patch", 0, second.curves)
        val colour = second.colour
        assertTrue(
            "the patch has the colour of the band, not white: #%06X".format(colour),
            abs(((colour shr 16) and 0xFF) - 217) <= 1 && abs(((colour shr 8) and 0xFF) - 235) <= 1 && abs((colour and 0xFF) - 255) <= 1,
        )
        assertFalse(tap(0, 106f, 306f)!!.marked)
        assertTrue("the user's file can still be read", PDDocument.load(source).use { it.numberOfPages } == 1)
    }

    @Test
    fun onAPageThatIsDisplayedTurnedTheTickIsWhereTheBoxIsSeen() {
        openBoxes()
        // page 2 lies on its side: its boxes are displayed at 100…112 across, 100…112 and 140…152 down
        val offer = tap(1, 106f, 106f)
        assertOffer("the empty box", offer, 100.4f, 100.4f, 111.6f, 111.6f)
        assertEquals(1, offer!!.pageIndex)
        assertFalse(offer.marked)
        press()
        // (read from the file in the page's own coordinates and turned the way the file says)
        assertTick(marks(1).single(), 100.4f, 100.4f, 111.6f, 111.6f)
        assertEquals("only that page is drawn again", UiEvent.PageChanged(1), events.last { it is UiEvent.PageChanged })
        assertTrue(marks(0).isEmpty())

        val ticked = tap(1, 106f, 146f)
        assertOffer("the ticked box", ticked, 100.4f, 140.4f, 111.6f, 151.6f)
        assertTrue(ticked!!.marked)
        press()
        assertCover(marks(1).last(), 100.4f, 140.4f, 111.6f, 151.6f)
        assertFalse(tap(1, 106f, 146f)!!.marked)
    }

    @Test
    fun onAScanTheTickGoesOnTopAndThePatchHasTheGreyOfTheScan() {
        openBoxes()
        // page 3 is a scan, 0.72 points a pixel: frames of 18 pixels at 100 across and 150, 210 and 270 down, the second ticked
        val pixel = 0.72f
        val left = 100 * pixel
        fun top(i: Int) = (150 + 60 * i) * pixel

        val empty = tap(2, left + 9 * pixel, top(0) + 9 * pixel)
        assertOffer("the first box of the scan", empty, left + 2 * pixel, top(0) + 2 * pixel, left + 16 * pixel, top(0) + 16 * pixel, give = 0.6f)
        assertFalse(empty!!.marked)
        press()
        assertTick(marks(2).single(), left + 1.2f * pixel, top(0) + 1.2f * pixel, left + 16.8f * pixel, top(0) + 16.8f * pixel)
        assertTrue(tap(2, left + 9 * pixel, top(0) + 9 * pixel)!!.marked)
        vm.dismissBox()

        val ticked = tap(2, left + 9 * pixel, top(1) + 9 * pixel)
        assertTrue("the box that was ticked on paper", ticked!!.marked)
        press()
        val patch = marks(2).last()
        assertCover(patch, left + 2 * pixel, top(1) + 2 * pixel, left + 16 * pixel, top(1) + 16 * pixel, give = 0.6f)
        val grey = patch.colour and 0xFF
        assertTrue("the paper of a scan is not white: #%06X".format(patch.colour), grey in 236..252)
        assertTrue("it is a grey", abs(((patch.colour shr 16) and 0xFF) - grey) <= 3 && abs(((patch.colour shr 8) and 0xFF) - grey) <= 3)
        assertEquals(R.string.msg_box_covered, lastMessage().text)
        assertFalse("under the patch the box looks empty", tap(2, left + 9 * pixel, top(1) + 9 * pixel)!!.marked)
    }

    /**
     * The first page of boxes.pdf measures 595.276 × 841.89 points, and the renderer counts
     * in whole points: 595 × 841. Where it puts the page in them depends on the Android
     * version (see `PageFit`), and near the far corner of the page the two ways are most of a
     * point apart – a twelfth of the box there.
     */
    private fun tickTheBoxInTheFarCorner(fitted: Boolean) {
        openBoxes(fitted = fitted)
        val across = if (fitted) 595f / 595.276f else 1f
        val down = if (fitted) 841f / 841.89f else 1f
        val top = fromTop(52f)
        // the box is on the screen where the renderer draws it, and that is where the finger comes down
        val offer = tap(0, 546f * across, (top + 6f) * down)
        assertOffer("the box in the corner, on the screen", offer, 540.4f * across, (top + 0.4f) * down, 551.6f * across, (top + 11.6f) * down, give = 0.2f)
        if (fitted) assertTrue("(squeezed, it is drawn most of a point higher)", (top + 0.4f) - offer!!.top > 0.6f)
        press()
        // the tick is in the file where the box is on the page
        assertTick(marks(0).single(), 540.4f, top + 0.4f, 551.6f, top + 11.6f)
        assertTrue(tap(0, 546f * across, (top + 6f) * down)!!.marked)
    }

    @Test
    fun whereTheRendererSqueezesThePageIntoWholePointsTheTickIsStillInTheMiddleOfTheBox() = tickTheBoxInTheFarCorner(fitted = true)

    @Test
    fun whereTheRendererDrawsThePageTrueToSizeTheTickIsInTheMiddleOfTheBox() = tickTheBoxInTheFarCorner(fitted = false)

    @Test
    fun aTapOnAnythingThatIsNotABoxDoesNothingAtAll() {
        val source = openBoxes()
        val original = source.readBytes()
        events.clear()
        val places = listOf(
            // a letter O, a solid square, a circle and a line to write on
            Triple("the letter O", 81f, fromTop(392.5f)),
            Triple("the solid square", 114.5f, fromTop(390.5f)),
            Triple("the circle", 150f, fromTop(391f)),
            Triple("the field", 275f, fromTop(392f)),
            // a frame that is too large, a box that is too small, and print
            Triple("the frame", 102f, fromTop(320f)),
            Triple("the tiny box", 74f, fromTop(264f)),
            Triple("a paragraph", 120f, fromTop(212f)),
            Triple("a label", 140f, fromTop(742f)),
            Triple("the heading", 110f, fromTop(795f)),
            // paper, and the very edge of the page
            Triple("empty paper", 400f, 300f),
            Triple("the corner of the page", 0f, 0f),
            Triple("the far corner of the page", 594.9f, 840.9f),
        )
        for ((name, x, y) in places) {
            val looked = painter.painted
            assertNull("$name is on offer", tap(0, x, y))
            assertEquals("$name: the page is looked at once", looked + 1, painter.painted)
        }
        assertTrue("nothing is said: $events", events.isEmpty())
        assertFalse(vm.state.value.working)
        assertFalse(vm.state.value.canUndo)
        assertTrue(source.readBytes().contentEquals(original))

        // a tap that is not on any page, and one whose reach is nonsense, are not even looked into
        val looked = painter.painted
        vm.onTap(7, 10f, 10f)
        vm.onTap(-1, 10f, 10f)
        vm.onTap(0, 78f, fromTop(744f), Float.NaN)
        vm.onTap(0, 78f, fromTop(744f), -1f)
        idle()
        assertNull(vm.state.value.box)
        assertEquals(looked, painter.painted)
    }

    @Test
    fun aTapBesideABoxMeansTheBoxWhenItIsWithinReachOfTheFinger() {
        openBoxes()
        val top = fromTop(750f)
        // on the label, 14 points to the right of the box
        assertNull("out of reach", tap(0, 98f, top + 6f, reach = 10f))
        val offer = tap(0, 98f, top + 6f, reach = 16f)
        assertOffer("the box within reach", offer, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        press()
        assertTick(marks(0).single(), 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        // between two boxes, the nearer one
        val lower = tap(0, 78f, top + 12f + 16f, reach = 20f)
        assertOffer("the nearer box below", lower, 72.6f, fromTop(712f) + 0.6f, 81.4f, fromTop(712f) + 9.4f)

        // However far the screen says a finger reaches, the app looks no further than a
        // finger's width: the picture it has drawn for a tap stays small.
        vm.dismissBox()
        assertNull(tap(0, 300f, 300f, reach = 5000f))
        assertTrue("the part of the page that was drawn: ${painter.largest} pixels", painter.largest <= 6 * 2 * (DocumentViewModel.MAX_REACH + 50f))
    }

    @Test
    fun theOfferIsPutAwayByWhateverMakesItStale() {
        openBoxes()
        val top = fromTop(750f)
        fun offer() = assertNotNull(tap(0, 78f, top + 6f))
        fun gone(why: String) = assertNull("the offer stays after $why", vm.state.value.box)

        offer()
        tap(0, 400f, 300f)
        gone("a tap elsewhere")

        offer()
        vm.dismissBox()
        gone("the button that leaves the box as it is")

        offer()
        vm.toggleSelectMode()
        gone("Select")
        vm.toggleSelectMode()

        offer()
        vm.onDoubleTap(0, 120f, fromTop(212f))
        gone("a double tap")
        idle()

        offer()
        undo()
        gone("Undo")

        offer()
        vm.toggleSignMode()
        awaitMain("asked for a signature") { vm.signatureDraft.value != null }
        assertNotNull("while the signature is being made the offer waits", vm.state.value.box)
        vm.choosePicture(Uri.parse("content://pictures/signature.jpg"))
        awaitMain("the picture was worked on") { vm.signatureDraft.value?.busy == false }
        vm.useSignature()
        awaitMain("signing") { vm.state.value.signMode }
        gone("Sign")
        vm.stopSigning()

        offer()
        vm.closeDocument()
        gone("closing the document")
        assertTrue("and none of it wrote anything", marks(0).isEmpty())
    }

    @Test
    fun whileSelectingOrSigningATapIsNotAboutBoxes() {
        openBoxes()
        val top = fromTop(750f)
        vm.toggleSelectMode()
        val looked = painter.painted
        vm.onTap(0, 78f, top + 6f)
        idle()
        assertNull(vm.state.value.box)
        assertEquals("the page is not even looked at", looked, painter.painted)
        vm.toggleSelectMode()

        // a selection is put away by a tap; that tap is not about a box either
        vm.toggleSelectMode()
        vm.onTap(0, 120f, fromTop(212f))
        vm.onTap(0, 160f, fromTop(212f))
        awaitMain("selection") { vm.state.value.selection != null }
        assertEquals(SelectMode.OFF, vm.state.value.selectMode)
        vm.onTap(0, 78f, top + 6f)
        idle()
        assertNull(vm.state.value.selection)
        assertNull(vm.state.value.box)
        assertEquals(looked, painter.painted)
        // the next one is
        assertNotNull(tap(0, 78f, top + 6f))
    }

    @Test
    fun aTapWhileABoxIsBeingSavedIsLookedIntoOnceThePageIsUpToDate() {
        openBoxes()
        val top = fromTop(750f)
        tap(0, 78f, top + 6f)
        vm.applyBox()
        assertTrue("it is being saved", vm.state.value.working)
        // a second press of the button and a tap on the same box, both before the tick is saved
        vm.applyBox()
        vm.onTap(0, 78f, top + 6f, 3f)
        idle()
        assertEquals("one tick, not two", 1, marks(0).size)
        val offer = vm.state.value.box
        assertNotNull("the tap was not lost", offer)
        assertTrue("and the box was looked at as it is now: ticked", offer!!.marked)
        // while the next change is being saved, the button does nothing either
        vm.applyBox()
        vm.applyBox()
        idle()
        assertTrue(marks(0).isEmpty())
        assertEquals(listOf(R.string.msg_box_ticked, R.string.msg_box_cleared), messages().map { it.text })
    }

    @Test
    fun aDocumentThatMayNotBeChangedTakesNoTickAndSaysSo() {
        // a box drawn where the page of the fixture is empty
        device().extra = { page, sheet -> if (page == 0) sheet.frame(300f, 500f, 312f, 512f, 0.8f) }
        val source = open("encrypted_owner.pdf")
        val original = source.readBytes()
        events.clear()
        assertNull(tap(0, 306f, 506f))
        assertEquals(listOf(UiEvent.Message(R.string.msg_protected, long = true)), messages())
        assertTrue(source.readBytes().contentEquals(original))
        assertFalse(vm.state.value.canUndo)
    }

    @Test
    fun aPageThatCannotBeAddedToSafelyIsLeftAsItIsAndTheReasonIsGiven() {
        // A page whose content brings back a state it never put aside: what it draws after
        // that would change if anything were put in front of or behind it. On the screen it
        // has two boxes, an empty one and one with a cross in it.
        device().extra = { page, sheet ->
            if (page == 0) {
                sheet.frame(300f, 500f, 312f, 512f, 0.8f)
                sheet.frame(300f, 540f, 312f, 552f, 0.8f)
                sheet.cross(301f, 541f, 311f, 551f)
            }
        }
        val made = File(tmp.newFolder(), "made.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            val stream = PDStream(doc)
            stream.createOutputStream().use {
                it.write("0.5 0 0 0.5 0 0 cm 0 0 1 rg 100 100 200 100 re f Q 1 0 0 rg 300 300 200 100 re f".toByteArray(Charsets.ISO_8859_1))
            }
            page.setContents(stream)
            doc.addPage(page)
            doc.save(made)
        }
        val source = open(made)
        val original = source.readBytes()

        // The boxes are seen, and offered: that the page cannot be added to shows when it is tried.
        for ((y, marked) in listOf(506f to false, 546f to true)) {
            events.clear()
            val offer = tap(0, 306f, y)
            assertNotNull("the box at $y is seen", offer)
            assertEquals(marked, offer!!.marked)
            press()
            assertEquals(listOf(UiEvent.Message(R.string.msg_box_page_unreadable, long = true)), messages())
            assertNull("the offer is not left standing for something that cannot be done", vm.state.value.box)
            assertTrue("the file is as it was", source.readBytes().contentEquals(original))
            assertFalse(vm.state.value.canUndo)
            assertTrue("nothing was drawn", marks(0).isEmpty())
        }
    }

    @Test
    fun aTickUnderSomethingThisDeviceDoesNotShowComesWithAWarning() {
        // form_stamp.pdf has a stamp at 330…500 across, 345…377 down; the renderer does not draw it. A box is drawn under it.
        device().extra = { page, sheet -> if (page == 0) sheet.frame(400f, 355f, 412f, 367f, 0.8f) }
        open("form_stamp.pdf")
        awaitNotice()
        events.clear()
        assertNotNull(tap(0, 406f, 361f))
        press()
        assertEquals(1, marks(0).size)
        assertEquals(UiEvent.Message(R.string.msg_box_under, "a stamp", long = true, undoable = true), lastMessage())
    }

    @Test
    fun whereTheTickWouldNotShowNothingIsDrawnAndTheReasonIsGiven() {
        // a device that draws form fields, and a check of the result that finds the tick hidden:
        // the box is drawn where form_stamp.pdf has a filled-in field (72…292 across, 350…372 down)
        device(drawsForm = true).extra = { page, sheet -> if (page == 0) sheet.frame(150f, 355f, 162f, 367f, 0.8f) }
        start(SaveVerifier { candidate, previous, check ->
            if (check.changes.any { it.picture != null }) throw IOException("The picture would not show")
            reloadVerifier.verify(candidate, previous, check)
        })
        val source = open("form_stamp.pdf")
        val original = source.readBytes()
        awaitNotice()
        events.clear()
        assertNotNull(tap(0, 156f, 361f))
        press()
        assertEquals(listOf(UiEvent.Message(R.string.msg_box_hidden, "a form field", long = true)), messages())
        assertTrue(source.readBytes().contentEquals(original))
        assertFalse(vm.state.value.canUndo)
    }

    @Test
    fun aTapOnAPageThatHasNotBeenMeasuredYetIsNotLost() {
        // Pages are measured in the background; until then a page is laid out as large as the first.
        DocumentViewModel.holdMeasuring = true
        device()
        open("form_boxes.pdf")
        // page 2 is as large as page 1: the tap is where it seems to be, and the box there is found
        val offer = tap(1, 78.5f, agreeTop + 6.5f)
        assertOffer("the box on page 2", offer, 72f, agreeTop, 85f, agreeTop + 13f, give = 0.01f)
        vm.closeDocument()

        // Page 2 of boxes.pdf lies on its side, and that is not known yet: it is on the screen
        // upright, in the size of page 1, and where on it a tap falls cannot be told.
        device(picturesOfBoxes())
        open("boxes.pdf")
        assertNull(tap(1, 106f, 106f))
        DocumentViewModel.holdMeasuring = false
        awaitMain("measured") { vm.pageSize(1)[0] == 792f }
        assertNotNull(tap(1, 106f, 106f))
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes that are fields of a form
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aTickBoxOfTheFormIsSwitchedInTheFormAndNothingIsDrawnOnThePage() {
        val source = openForm()
        val before = formState()
        assertEquals("Off Off", before["agree"])
        events.clear()

        val offer = tap(0, 78.5f, agreeTop + 6.5f)
        assertOffer("the box of the form", offer, 72f, agreeTop, 85f, agreeTop + 13f, give = 0.01f)
        offer!!
        assertTrue("it is a field of the form", offer.form)
        assertFalse(offer.marked)
        assertFalse(offer.option)
        assertEquals(BoxAction.TICK, offer.action)
        assertEquals("the form says what it is: the page need not be looked at", 0, painter.painted)

        val version = vm.state.value.markupVersion
        press()
        val after = formState()
        assertEquals("Yes Yes", after["agree"])
        assertEquals("nothing else in the form changed", before - "agree", after - "agree")
        assertTrue("nothing is drawn on the page", marks(0).isEmpty())
        assertEquals(listOf(UiEvent.Message(R.string.msg_box_ticked, undoable = true)), messages())
        // This renderer leaves form fields out: its picture of the page is as it was, and
        // the tick is drawn by the app.
        assertTrue("no page is drawn again: $events", events.none { it is UiEvent.PageChanged || it is UiEvent.AllPagesChanged })
        assertTrue("what the app draws on the page is", vm.state.value.markupVersion > version)
        assertTrue(standIns(0).contains("72,79 on framed"))
        assertTrue(source.length() > 0 && vm.state.value.canUndo)

        val again = tap(0, 78.5f, agreeTop + 6.5f)
        assertTrue("the form says it is ticked", again!!.marked && again.form)
        assertEquals(BoxAction.CLEAR, again.action)
        press()
        assertEquals("Off Off", formState()["agree"])
        assertEquals(R.string.msg_box_cleared, lastMessage().text)
        assertTrue(standIns(0).contains("72,79 off framed"))

        // a box that came ticked
        val newsletter = tap(0, 78.5f, newsletterTop + 6.5f)
        assertTrue(newsletter!!.marked)
        press()
        assertEquals("Off Off", formState()["newsletter"])
    }

    @Test
    fun theAppDrawsWhatTheFormSaysWhereTheRendererLeavesFormFieldsOut() {
        openForm()
        assertEquals(
            listOf(
                "72,79 off framed", "72,109 on framed",
                "72,139 off round framed", "142,139 on round framed", "212,139 off round framed",
                "72,169 off round framed", "142,169 off round framed", "212,169 off round framed",
                "72,199 off framed",
                // (the box without a picture of its own has its outline on the page, and is not ticked: nothing to draw)
                "72,259 off framed",
            ),
            standIns(0),
        )
        assertEquals(listOf("72,79 off framed"), standIns(1))
        val first = vm.boxStandIns(0)[0]
        assertEquals(85f, first.right, 0.01f)
        assertEquals(92f, first.bottom, 0.01f)
        assertTrue("a page without a form has none", run { vm.closeDocument(); openBoxes(); standIns(0).isEmpty() })
    }

    @Test
    fun tickBoxesTheAppDrawsItselfAreNotAnnouncedAsMissing() {
        // form_boxes.pdf without its button and its text field: nothing but boxes
        val onlyBoxes = File(tmp.newFolder(), "only_boxes.pdf")
        PDDocument.load(fixture("form_boxes.pdf")).use { doc ->
            val gone = setOf("send", "name")
            val annotations = doc.getPage(0).cosObject.getDictionaryObject(COSName.ANNOTS) as COSArray
            for (i in annotations.size() - 1 downTo 0) {
                if ((annotations.getObject(i) as COSDictionary).getString(COSName.T) in gone) annotations.remove(i)
            }
            val form = doc.documentCatalog.cosObject.getDictionaryObject(COSName.getPDFName("AcroForm")) as COSDictionary
            val fields = form.getDictionaryObject(COSName.FIELDS) as COSArray
            for (i in fields.size() - 1 downTo 0) {
                if ((fields.getObject(i) as COSDictionary).getString(COSName.T) in gone) fields.remove(i)
            }
            doc.save(onlyBoxes)
        }
        device()
        open(onlyBoxes)
        // (the form is read after the check of what is not shown: that check is over by now)
        assertEquals(10, standIns(0).size)
        idle()
        assertTrue("nothing is missing from the screen: $events", messages().none { it.text == R.string.msg_annotations_not_shown })

        // with a field that has something typed into it, something is
        vm.closeDocument()
        events.clear()
        open("form_boxes.pdf")
        awaitNotice()
        assertEquals("filled-in form fields", messages().single { it.text == R.string.msg_annotations_not_shown }.argument)
    }

    @Test
    fun whereTheRendererDrawsFormFieldsItIsLeftToTheRendererAndEveryPageIsDrawnAgain() {
        openForm(drawsForm = true)
        assertTrue("the app draws nothing in their place", standIns(0).isEmpty() && standIns(1).isEmpty())
        events.clear()

        // "both" is one field shown on two pages
        val offer = tap(0, 78.5f, bothTop + 6.5f)
        assertTrue(offer!!.form && !offer.marked)
        val file = rasterizers.lastOpened
        press()
        assertEquals("On On,On", formState()["both"])
        val changed = events.filter { it is UiEvent.AllPagesChanged || it is UiEvent.PageChanged }
        assertEquals("all pages, since the box shows on more than one", listOf(UiEvent.AllPagesChanged, UiEvent.PageChanged(0)), changed)
        assertTrue("and from the new file", rasterizers.lastOpened != file)
        assertTrue(standIns(0).isEmpty())

        // What is drawn there now is a ticked box. Tapped beside it, it is the picture the app
        // sees first – and it is still the form's box, with the state the form gives it.
        val beside = tap(0, 70.5f, bothTop + 6.5f, reach = 6f)
        assertOffer("the form's box", beside, 72f, bothTop, 85f, bothTop + 13f, give = 0.01f)
        assertTrue(beside!!.form && beside.marked)
        assertTrue("the page was looked at", painter.painted > 0)
        // on the other page it is the same box
        val other = tap(1, 78.5f, agreeTop + 6.5f)
        assertTrue(other!!.form && other.marked)
        assertEquals(1, other.pageIndex)

        events.clear()
        undo()
        assertEquals("Off Off,Off", formState()["both"])
        assertEquals(R.string.msg_undone_box, lastMessage().text)
        assertEquals(
            listOf(UiEvent.AllPagesChanged, UiEvent.PageChanged(0, reveal = true)),
            events.filter { it is UiEvent.AllPagesChanged || it is UiEvent.PageChanged },
        )
    }

    @Test
    fun aBoxThatIsShownOnTwoPagesChangesOnBoth() {
        openForm()
        assertEquals(listOf("72,79 off framed"), standIns(1))
        tap(0, 78.5f, bothTop + 6.5f)
        press()
        assertEquals("On On,On", formState()["both"])
        assertEquals("the other page shows it too", listOf("72,79 on framed"), standIns(1))
        assertTrue(standIns(0).contains("72,259 on framed"))

        // cleared on the second page, it is cleared on the first
        val there = tap(1, 78.5f, agreeTop + 6.5f)
        assertTrue(there!!.marked)
        assertEquals(1, there.pageIndex)
        press()
        assertEquals("Off Off,Off", formState()["both"])
        assertTrue(standIns(0).contains("72,259 off framed"))

        undo()
        assertEquals("On On,On", formState()["both"])
        assertEquals("Undo is shown on every page as well", listOf("72,79 on framed"), standIns(1))
        assertTrue(standIns(0).contains("72,259 on framed"))
    }

    @Test
    fun ofAGroupOfOptionsOneIsChosenAndTheOthersGoOut() {
        openForm()
        assertEquals("Green Off,Green,Off", formState()["colour"])
        events.clear()

        val red = tap(0, 78.5f, colourTop + 6.5f)
        assertTrue("an option of the form", red!!.form && red.option && !red.marked)
        assertEquals(BoxAction.CHOOSE, red.action)
        press()
        assertEquals("Red Red,Off,Off", formState()["colour"])
        assertEquals(listOf(UiEvent.Message(R.string.msg_option_chosen, undoable = true)), messages())
        assertTrue(standIns(0).containsAll(listOf("72,139 on round framed", "142,139 off round framed")))

        // In this group one option has to stay chosen: the chosen one cannot be switched off.
        events.clear()
        assertNull(tap(0, 78.5f, colourTop + 6.5f))
        assertEquals(listOf(UiEvent.Message(R.string.msg_option_stays, long = true)), messages())
        assertEquals("Red Red,Off,Off", formState()["colour"])

        // In the other group it can.
        val medium = tap(0, 148.5f, sizeTop + 6.5f)
        assertEquals(BoxAction.CHOOSE, medium!!.action)
        press()
        assertEquals("M Off,M,Off", formState()["size"])
        val chosen = tap(0, 148.5f, sizeTop + 6.5f)
        assertTrue(chosen!!.marked && chosen.option)
        assertEquals("a chosen option that may be given up again is cleared like a box", BoxAction.CLEAR, chosen.action)
        press()
        assertEquals("Off Off,Off,Off", formState()["size"])
        assertEquals(R.string.msg_box_cleared, lastMessage().text)
    }

    @Test
    fun aBoxTheFormLocksIsNotOnOfferAndTheReasonIsGiven() {
        val source = openForm()
        val original = source.readBytes()
        events.clear()
        assertNull(tap(0, 78.5f, lockedTop + 6.5f))
        assertEquals(listOf(UiEvent.Message(R.string.msg_box_locked, long = true)), messages())
        assertTrue(source.readBytes().contentEquals(original))
    }

    @Test
    fun aFieldWhoseOutlineIsDrawnOnThePageIsTheFormsBoxNotADrawing() {
        openForm()
        // "bare" has no picture of its own; the page draws its outline. Tapped beside it, the
        // app looks at the page and sees a box there – the form's.
        val beside = tap(0, 70f, bareTop + 6.5f, reach = 6f)
        assertOffer("the form's box", beside, 72f, bareTop, 85f, bareTop + 13f, give = 0.01f)
        assertTrue(beside!!.form)
        assertTrue("the page was looked at", painter.painted > 0)
        press()
        assertEquals("Yes Yes", formState()["bare"])
        assertTrue("no tick is drawn under the field", marks(0).isEmpty())
        assertTrue("the app draws it, ticked", standIns(0).contains("72,229 on"))

        // An outline that is drawn around a field, larger than the field: tapped between the
        // two, it is still the form's box that is meant, not a drawing to put a tick on.
        vm.closeDocument()
        device().extra = { page, sheet -> if (page == 0) sheet.frame(69f, agreeTop - 3f, 88f, agreeTop + 16f, 0.8f) }
        open("form_boxes.pdf")
        val between = tap(0, 70.5f, agreeTop + 6.5f, reach = 6f)
        assertOffer("the form's box", between, 72f, agreeTop, 85f, agreeTop + 13f, give = 0.01f)
        assertTrue(between!!.form)
    }

    @Test
    fun ofADrawnBoxAndABoxOfTheFormTheOneThatWasTappedIsMeant() {
        // a box drawn 15 points to the right of the form's "agree", at 100…112 across
        device().extra = { page, sheet -> if (page == 0) sheet.frame(100f, agreeTop, 112f, agreeTop + 12f, 0.8f) }
        open("form_boxes.pdf")
        // in the drawn one: the form's is within reach, but this is the one under the finger
        val drawn = tap(0, 106f, agreeTop + 6f, reach = 24f)
        assertOffer("the drawn box", drawn, 100f, agreeTop, 112f, agreeTop + 12f)
        assertFalse(drawn!!.form)
        // between the two, nearer to the form's
        val form = tap(0, 91f, agreeTop + 6f, reach = 12f)
        assertTrue("the nearer one is the form's", form!!.form)
        // between the two, nearer to the drawn one
        val nearer = tap(0, 95f, agreeTop + 6f, reach = 12f)
        assertFalse("the nearer one is the drawn one", nearer!!.form)
        press()
        assertTick(marks(0).single(), 100f, agreeTop, 112f, agreeTop + 12f)
        assertEquals("the form is not touched", "Off Off", formState()["agree"])
    }

    @Test
    fun aButtonToPressAndAFieldToWriteInAreNoBoxes() {
        openForm()
        events.clear()
        // "send" is a push button at 72…132 across, 296…312 down; "name" a text field at 72…300, 330…352
        assertNull(tap(0, 100f, 304f, reach = 6f))
        assertNull(tap(0, 150f, 341f, reach = 6f))
        assertTrue(events.isEmpty())
    }

    @Test
    fun undoGivesTheFormItsOldStateBack() {
        val source = openForm()
        val original = source.readBytes()
        tap(0, 78.5f, colourTop + 6.5f)
        press()
        tap(0, 78.5f, agreeTop + 6.5f)
        press()
        assertEquals("Yes Yes", formState()["agree"])

        events.clear()
        undo()
        assertEquals("Off Off", formState()["agree"])
        assertEquals("Red Red,Off,Off", formState()["colour"])
        assertEquals(R.string.msg_undone_box, lastMessage().text)
        assertTrue(standIns(0).containsAll(listOf("72,79 off framed", "72,139 on round framed")))
        undo()
        assertEquals("Green Off,Green,Off", formState()["colour"])
        assertTrue(standIns(0).containsAll(listOf("72,139 off round framed", "142,139 on round framed")))
        assertArrayEquals(original, source.readBytes())
        assertFalse(vm.state.value.canUndo)
    }
}
