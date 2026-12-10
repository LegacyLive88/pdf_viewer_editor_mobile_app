package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import io.github.legacylive88.simplepdfs.pdfcore.internal.BoxMark
import io.github.legacylive88.simplepdfs.pdfcore.internal.ContentEnd
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageGeometry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.math.abs

/**
 * Boxes to tick: those that are only drawn on a page ([PdfSession.tickBox],
 * [PdfSession.clearBox]) and those that are form fields ([PdfSession.setFormBox]).
 *
 * Where a box is, is the app's business (it looks at the picture of the page). These tests
 * tell the engine where the boxes of the fixtures are.
 */
@RunWith(RobolectricTestRunner::class)
class BoxTest : PdfTestBase() {

    /**
     * The inside of a box on page 1 of boxes.pdf, from the lower left corner of its outline
     * in the page's own coordinates: what the app would find by looking.
     */
    private fun inside(x: Float, y: Float, side: Float = 12f, line: Float = 0.8f): Quad {
        val left = x + line / 2
        val right = x + side - line / 2
        val top = A4_HEIGHT - (y + side - line / 2)
        val bottom = A4_HEIGHT - (y + line / 2)
        return Quad(left, top, right, top, right, bottom, left, bottom)
    }

    private val empty get() = inside(72f, 738f)
    /** The square the lines of a box run along – its lower left corner at ([x], [y]) in the page's own coordinates – as displayed. */
    private fun outlineOf(x: Float, y: Float, side: Float = 12f): Quad {
        val top = A4_HEIGHT - (y + side)
        return Quad(x, top, x + side, top, x + side, top + side, x, top + side)
    }

    private val tickedBySender get() = inside(72f, 666f)
    private val farCorner get() = inside(540f, 40f)

    private fun streamsOf(file: File, pageIndex: Int): List<String> = PDDocument.load(file).use { doc ->
        val contents = doc.getPage(pageIndex).cosObject.getDictionaryObject(COSName.CONTENTS)
        val streams = when (contents) {
            is COSStream -> listOf(contents)
            is COSArray -> (0 until contents.size()).map { contents.getObject(it) as COSStream }
            else -> emptyList()
        }
        streams.map { s -> s.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) } }
    }

    private fun ownTick(file: File, pageIndex: Int, box: Quad): Quad? = PDDocument.load(file).use { doc ->
        val page = doc.getPage(pageIndex)
        BoxMark.ownTick(page, PageGeometry.of(page), box)?.square
    }

    private fun area(page: Int, box: Quad) = "$page:${quadBox(box)}"

    private fun refused(reason: PdfEditException.Reason, block: () -> Unit) {
        try {
            block()
            fail("expected to be refused: $reason")
        } catch (e: PdfEditException) {
            assertEquals(reason, e.reason)
        }
    }

    /** A one-page document with the given content streams, as untidy as they like. */
    private fun pageWith(vararg streams: String, rotate: Int = 0, crop: PDRectangle? = null): File {
        val file = File(tmp.newFolder(), "page.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            if (rotate != 0) page.rotation = rotate
            if (crop != null) page.cropBox = crop
            doc.addPage(page)
            val list = COSArray()
            for (content in streams) {
                val stream = doc.document.createCOSStream()
                stream.createOutputStream().use { it.write(content.toByteArray(Charsets.ISO_8859_1)) }
                list.add(stream)
            }
            page.cosObject.setItem(COSName.CONTENTS, list)
            val font = COSDictionary().apply {
                setItem(COSName.TYPE, COSName.FONT)
                setItem(COSName.SUBTYPE, COSName.TYPE1)
                setItem(COSName.BASE_FONT, COSName.getPDFName("Helvetica"))
                setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING)
            }
            page.cosObject.setItem(COSName.RESOURCES, COSDictionary().apply {
                setItem(COSName.FONT, COSDictionary().apply { setItem(COSName.getPDFName("F1"), font) })
            })
            doc.save(file)
        }
        return file
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes that are drawn on the page
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aTickIsDrawnIntoTheBoxAndNothingElseChanges() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        val text = s.pageTextContent(0)
        val words = s.wordBoxes(0)
        val before = streamsOf(s.currentFile, 0)

        val square = s.tickBox(0, empty)

        assertEquals("the tick fills the box", quadBox(empty), quadBox(square))
        val after = streamsOf(s.currentFile, 0)
        assertEquals("what the page had is all still there, in order", before, after.filter { it in before })
        assertTrue("the last thing drawn is the tick: ${after.last()}", after.last().startsWith("/LSPTick BMC\nq\n") && after.last().endsWith("S\nQ\nEMC\n"))
        assertEquals("the tick is found again where it was drawn", quadBox(square), quadBox(ownTick(s.currentFile, 0, empty)!!))
        assertNull("and only there", ownTick(s.currentFile, 0, tickedBySender))
        assertEquals(text, s.pageTextContent(0))
        assertEquals(words, s.wordBoxes(0))
        assertTrue("the file as it was is untouched", sameBytesPrefix(original, s.currentFile))
        assertTrue(s.canUndo)
        PDDocument.load(s.currentFile).use { assertTrue(ContentEnd.of(it.getPage(0)).clean) }

        // in the far corner of an A4 page, where rounding shows most
        val corner = s.tickBox(0, farCorner)
        publish(
            "ticked", s.currentFile, pages = 3, untouchedPrefixOf = original,
            changedAreas = listOf(area(0, empty), area(0, farCorner)), unchangedPages = listOf(1, 2),
            pictures = listOf(Shown(0, square, BoxMark.tickPicture()), Shown(0, corner, BoxMark.tickPicture())),
        )
    }

    @Test
    fun aBoxThatIsWiderThanHighGetsATickAsHighAsItIs() {
        val s = open("boxes.pdf")
        // a cell of the table: 18 points wide, here taken as 18 x 10
        val cell = Quad(72.5f, 395f, 89.5f, 395f, 89.5f, 405f, 72.5f, 405f)
        val square = s.tickBox(0, cell)
        assertEquals(10f, square.right - square.left, 0.001f)
        assertEquals(10f, square.bottom - square.top, 0.001f)
        assertEquals("in the middle", (cell.left + cell.right) / 2f, (square.left + square.right) / 2f, 0.001f)
        assertEquals(cell.top, square.top, 0.001f)
    }

    @Test
    fun aTickOfThisAppIsTakenOffAgainAndThePageIsAsItWas() {
        val s = open("boxes.pdf")
        s.tickBox(0, empty)
        val ticked = streamsOf(s.currentFile, 0)

        // the app finds the box again by looking, and never to the hundredth of a point
        val foundAgain = Quad(empty.x1 + 0.2f, empty.y1 - 0.15f, empty.x2 + 0.1f, empty.y2 - 0.15f, empty.x3 + 0.1f, empty.y3 + 0.2f, empty.x4 + 0.2f, empty.y4 + 0.2f)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, foundAgain, 0xFFFFFF))

        val cleared = streamsOf(s.currentFile, 0)
        assertEquals("the tick is gone and nothing was put in its place", ticked.dropLast(1), cleared)
        assertNull(ownTick(s.currentFile, 0, empty))
        assertFalse("nothing covers anything", cleared.any { it.contains("LSPCover") })
        PDDocument.load(s.currentFile).use { assertTrue(ContentEnd.of(it.getPage(0)).clean) }
        // A copy to hand on is written afresh, without the tick that was taken off.
        val copy = File(tmp.newFolder(), "copy.pdf")
        assertFalse(s.exportTo(copy).exactCopy)
        assertAbsent(copy, "LSPTick")
    }

    @Test
    fun aMarkThatCameWithTheDocumentIsCovered() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        val text = s.pageTextContent(0)
        assertEquals(BoxCleared.COVERED, s.clearBox(0, tickedBySender, 0xFFFFFF))

        val after = streamsOf(s.currentFile, 0)
        val patch = after.last()
        assertTrue("a white patch is the last thing drawn: $patch", patch.startsWith("/LSPCover BMC\nq\n1 1 1 rg\n") && patch.endsWith("h\nf\nQ\nEMC\n"))
        assertEquals(text, s.pageTextContent(0))
        assertTrue(sameBytesPrefix(original, s.currentFile))

        // The patch is the inside of the box and nothing else …
        val points = patch.lines().filter { it.endsWith(" m") || it.endsWith(" l") }.map { line -> line.split(' ').dropLast(1).map { it.toFloat() } }
        val xs = points.map { it[0] }
        val ys = points.map { A4_HEIGHT - it[1] }
        assertEquals(tickedBySender.left, xs.min(), 0.01f)
        assertEquals(tickedBySender.right, xs.max(), 0.01f)
        assertEquals(tickedBySender.top, ys.min(), 0.01f)
        assertEquals(tickedBySender.bottom, ys.max(), 0.01f)
        assertTrue("every point of it is on the edge of the box", points.indices.all { i ->
            abs(xs[i] - tickedBySender.left) < 0.01f || abs(xs[i] - tickedBySender.right) < 0.01f ||
                abs(ys[i] - tickedBySender.top) < 0.01f || abs(ys[i] - tickedBySender.bottom) < 0.01f
        })
        // … and it is not written the way a rectangle is: four corners (or `re`) make
        // PDFium and Poppler draw the patch on whole pixels, up to a pixel larger than it
        // is, and that pixel is the inner edge of the line of the box.
        val operators = patch.lines().map { it.substringAfterLast(' ') }
        assertEquals("one start, seven lines, closed, filled: $patch", listOf(1, 7, 0, 0, 1, 1), listOf("m", "l", "c", "re", "h", "f").map { op -> operators.count { it == op } })
        assertEquals(BoxMark.COVER_POINTS, points.size)
        assertEquals("no point is said twice", points.size, points.distinct().size)
        assertTrue("more points than any way of saying a rectangle has", points.size > 5)
        publish(
            "covered", s.currentFile, pages = 3, untouchedPrefixOf = original,
            changedAreas = listOf(area(0, tickedBySender)), unchangedPages = listOf(1, 2),
            pictures = listOf(Shown(0, tickedBySender, BoxMark.coverPicture(0xFFFFFF))),
            outlines = listOf(Outline(0, outlineOf(72f, 666f), 0.8f)),
        )
    }

    @Test
    fun aPatchLeavesTheLinesOfTheBoxAlone() {
        // Boxes with lines of every usual width, each a little further along the pixels of a
        // screen than the one before, with a cross in them from corner to corner. What three
        // renderers make of their lines once the crosses are covered is for the cross check
        // to measure; here the file is made, and the patches are checked to be what was asked.
        val height = 792f // pageWith makes a page of Letter size
        fun along(x: Float, y: Float) = Quad(x, height - y - 12f, x + 12f, height - y - 12f, x + 12f, height - y, x, height - y)
        // what the app hands over: the inside of the box, two tenths of a point clear of its
        // lines (BoxFinder.INSET and DocumentViewModel.PATCH_CLEAR in the app: keep in step)
        val apart = 0.2f
        fun within(x: Float, y: Float, line: Float): Quad {
            val clear = line / 2f + apart
            return Quad(
                x + clear, height - y - 12f + clear, x + 12f - clear, height - y - 12f + clear,
                x + 12f - clear, height - y - clear, x + clear, height - y - clear,
            )
        }
        val lines = listOf(1f, 0.8f, 0.5f, 0.35f)
        val places = ArrayList<Triple<Float, Float, Float>>()
        val content = StringBuilder("0 G\n")
        for ((row, line) in lines.withIndex()) {
            for (k in 0 until 6) {
                val x = 72f + 40f * k + 0.137f * k
                val y = 700f - 40f * row + 0.211f * k
                places.add(Triple(x, y, line))
                content.append("$line w $x $y 12 12 re S\n")
                content.append("q 1 w $x $y m ${x + 12f} ${y + 12f} l $x ${y + 12f} m ${x + 12f} $y l S Q\n")
            }
        }
        val original = pageWith(content.toString())
        val s = open(original)
        val shown = ArrayList<Shown>()
        for ((x, y, line) in places) {
            val box = within(x, y, line)
            assertEquals(BoxCleared.COVERED, s.clearBox(0, box, 0xFFFFFF))
            shown.add(Shown(0, box, BoxMark.coverPicture(0xFFFFFF)))
        }
        val patches = streamsOf(s.currentFile, 0).filter { it.startsWith("/LSPCover BMC") }
        assertEquals(places.size, patches.size)
        for ((i, patch) in patches.withIndex()) {
            val (x, y, line) = places[i]
            val numbers = patch.lines().filter { it.endsWith(" m") || it.endsWith(" l") }.flatMap { l -> l.split(' ').dropLast(1).map { it.toFloat() } }
            val xs = numbers.filterIndexed { n, _ -> n % 2 == 0 }
            val ys = numbers.filterIndexed { n, _ -> n % 2 == 1 }
            // in the page's own coordinates: between the lines, and that far clear of them
            assertEquals(x + line / 2f + apart, xs.min(), 0.01f)
            assertEquals(x + 12f - line / 2f - apart, xs.max(), 0.01f)
            assertEquals(y + line / 2f + apart, ys.min(), 0.01f)
            assertEquals(y + 12f - line / 2f - apart, ys.max(), 0.01f)
        }
        publish(
            "covered-lines", s.currentFile, pages = 1, untouchedPrefixOf = original,
            changedAreas = places.map { (x, y, line) -> area(0, within(x, y, line)) },
            pictures = shown,
            outlines = places.map { (x, y, line) -> Outline(0, along(x, y), line) },
        )
    }

    @Test
    fun aBoxWithRoundedCornersIsCoveredWithAPatchRoundedTheSame() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        // the rounded box: its line runs along a square of 14 points
        val box = inside(71f, 557f, side = 14f)
        assertEquals(BoxCleared.COVERED, s.clearBox(0, box, 0xFFFFFF, cornerRadius = 1.4f))

        val patch = streamsOf(s.currentFile, 0).last()
        assertTrue(patch, patch.startsWith("/LSPCover BMC\nq\n1 1 1 rg\n") && patch.endsWith("h\nf\nQ\nEMC\n"))
        val operators = patch.lines().map { it.substringAfterLast(' ') }
        assertEquals("four sides and four corners: $patch", listOf(1, 4, 4), listOf("m", "l", "c").map { op -> operators.count { it == op } })
        // nothing of it is outside the box, and its corners are cut
        val numbers = patch.lines().filter { it.endsWith(" m") || it.endsWith(" l") || it.endsWith(" c") }
            .flatMap { line -> line.split(' ').dropLast(1).map { it.toFloat() } }
        val xs = numbers.filterIndexed { i, _ -> i % 2 == 0 }
        val ys = numbers.filterIndexed { i, _ -> i % 2 == 1 }.map { A4_HEIGHT - it }
        assertEquals(box.left, xs.min(), 0.01f)
        assertEquals(box.right, xs.max(), 0.01f)
        assertEquals(box.top, ys.min(), 0.01f)
        assertEquals(box.bottom, ys.max(), 0.01f)
        val firstLine = patch.lines().first { it.endsWith(" m") }.split(' ')
        assertEquals("the path starts where the top left corner ends", box.left + 1.4f, firstLine[0].toFloat(), 0.01f)
        publish(
            "covered-rounded", s.currentFile, pages = 3, untouchedPrefixOf = original,
            changedAreas = listOf(area(0, box)), unchangedPages = listOf(1, 2),
            pictures = listOf(Shown(0, box, BoxMark.coverPicture(0xFFFFFF, box, 1.4f))),
            outlines = listOf(Outline(0, outlineOf(71f, 557f, side = 14f), 0.8f)),
        )

        // a rounding too slight to matter gives the plain patch …
        s.undo()
        s.clearBox(0, box, 0xFFFFFF, cornerRadius = 0.2f)
        assertFalse(streamsOf(s.currentFile, 0).last().contains(" c\n"))
        // … and no rounding goes further than into a circle
        s.undo()
        s.clearBox(0, box, 0xFFFFFF, cornerRadius = 50f)
        val circle = streamsOf(s.currentFile, 0).last()
        val start = circle.lines().first { it.endsWith(" m") }.split(' ')
        assertEquals((box.left + box.right) / 2, start[0].toFloat(), 0.01f)
    }

    @Test
    fun thePictureOfARoundedPatchIsClearInItsCorners() {
        val box = Quad(10f, 20f, 24f, 20f, 24f, 32f, 10f, 32f)
        val picture = BoxMark.coverPicture(0xD9EBFF, box, 3f)
        assertEquals("as wide for its height as the patch", 14f / 12f, picture.width.toFloat() / picture.height, 0.02f)
        fun alpha(x: Int, y: Int) = picture.pixels[y * picture.width + x] ushr 24
        fun colour(x: Int, y: Int) = picture.pixels[y * picture.width + x] and 0xFFFFFF
        val w = picture.width
        val h = picture.height
        for ((x, y) in listOf(0 to 0, w - 1 to 0, 0 to h - 1, w - 1 to h - 1)) assertEquals("the corner ($x, $y) is clear", 0, alpha(x, y))
        for ((x, y) in listOf(w / 2 to h / 2, w / 2 to 0, w / 2 to h - 1, 0 to h / 2, w - 1 to h / 2)) {
            assertEquals("($x, $y) is covered", 255, alpha(x, y))
            assertEquals(0xD9EBFF, colour(x, y))
        }
        // The rounding is as far in as it should be: 3 of 14 points along the top edge, and
        // through the middle of the first row of pixels, half a pixel further down, less.
        val rx = 3f / 14f * w
        val ry = 3f / 12f * h
        val down = (ry - 0.5f) / ry
        val along = (0 until w).first { alpha(it, 0) > 127 }
        assertEquals(rx * (1f - kotlin.math.sqrt(1f - down * down)), along.toFloat(), 1.5f)
        assertEquals("the left side is covered from where the rounding ends", 255, alpha(0, (ry + 2).toInt()))
        assertTrue("and not before", alpha(0, (ry / 3).toInt()) < 128)
        // without a rounding, and without a shape, it is the plain patch
        assertEquals(4, BoxMark.coverPicture(0xD9EBFF, box, 0f).pixels.size)
        assertEquals(4, BoxMark.coverPicture(0xD9EBFF).pixels.size)
    }

    @Test
    fun thePatchHasTheColourOfThePaper() {
        val s = open("boxes.pdf")
        // the white box on the tinted band, covered as if it were tinted itself
        s.clearBox(0, inside(72f, 486f), 0xD9EBFF)
        val last = streamsOf(s.currentFile, 0).last()
        assertTrue(last, last.contains("\n0.85098 0.92157 1 rg\n"))
    }

    @Test
    fun aCoveredBoxCanBeTickedAndThatTickTakenOffAgain() {
        val s = open("boxes.pdf")
        s.clearBox(0, tickedBySender, 0xFFFFFF)
        val covered = streamsOf(s.currentFile, 0)
        s.tickBox(0, tickedBySender)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, tickedBySender, 0xFFFFFF))
        assertEquals("the patch stays, the tick goes", covered, streamsOf(s.currentFile, 0))
    }

    @Test
    fun tickingAndClearingAgainAndAgainLeavesNothingBehind() {
        val s = open("boxes.pdf")
        s.tickBox(0, empty)
        val ticked = streamsOf(s.currentFile, 0)
        repeat(3) {
            assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, empty, 0xFFFFFF))
            s.tickBox(0, empty)
            assertEquals(ticked, streamsOf(s.currentFile, 0))
        }
    }

    @Test
    fun ofTwoTicksOnlyTheOneInTheBoxIsTakenOff() {
        val s = open("boxes.pdf")
        val other = inside(72f, 702f, side = 10f, line = 1.2f)
        s.tickBox(0, empty)
        s.tickBox(0, other)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, empty, 0xFFFFFF))
        assertNull(ownTick(s.currentFile, 0, empty))
        assertNotNull("the other tick is still there", ownTick(s.currentFile, 0, other))
    }

    @Test
    fun onATurnedPageTheTickIsUprightAsDisplayed() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        // page 2 is displayed turned by 90 degrees: 792 x 612, the box at 100…112 both ways
        assertEquals(792f, s.pageSize(1).width, 0.01f)
        val box = Quad(100.4f, 100.4f, 111.6f, 100.4f, 111.6f, 111.6f, 100.4f, 111.6f)
        val square = s.tickBox(1, box)
        assertEquals(quadBox(box), quadBox(square))
        assertEquals(quadBox(box), quadBox(ownTick(s.currentFile, 1, box)!!))

        // In the page's own coordinates "down the screen" is "to the right": the corner of the
        // tick, its lowest point as displayed, is its rightmost point as written.
        val numbers = Regex("(-?[0-9.]+) (-?[0-9.]+) [ml]\n").findAll(streamsOf(s.currentFile, 1).last()).map { it.groupValues[1].toFloat() to it.groupValues[2].toFloat() }.toList()
        assertEquals(3, numbers.size)
        assertTrue("the corner is written furthest right: $numbers", numbers[1].first > numbers[0].first && numbers[1].first > numbers[2].first)
        assertTrue("and the long stroke ends furthest up the page as written: $numbers", numbers[2].second > numbers[1].second)

        val ticked = Quad(100.4f, 140.4f, 111.6f, 140.4f, 111.6f, 151.6f, 100.4f, 151.6f)
        assertEquals(BoxCleared.COVERED, s.clearBox(1, ticked, 0xFFFFFF))
        publish(
            "turned", s.currentFile, pages = 3, untouchedPrefixOf = original,
            changedAreas = listOf(area(1, box), area(1, ticked)), unchangedPages = listOf(0, 2),
            pictures = listOf(Shown(1, square, BoxMark.tickPicture()), Shown(1, ticked, BoxMark.coverPicture(0xFFFFFF))),
        )
    }

    @Test
    fun onEveryQuarterTurnCroppedOrNotTheTickIsUprightInItsBox() {
        // Where the box is to be seen: 150…162 across and 200…212 down, on whatever part of the
        // page is shown and whichever way up. Off-centre, so that no mix-up of the axes or of
        // the edges the page is measured from can go unnoticed.
        val across = 150f
        val down = 200f
        val side = 12f
        for (rotate in listOf(0, 90, 180, 270)) for (crop in listOf(null, PDRectangle(40f, 60f, 400f, 520f))) {
            val shown = crop ?: PDRectangle.LETTER
            val left = shown.lowerLeftX
            val low = shown.lowerLeftY
            val right = left + shown.width
            val high = low + shown.height
            // From what is seen to the page's own coordinates and back, written out for each
            // turn: this is the arithmetic the engine has to get right, done a second time.
            fun written(x: Float, y: Float): Pair<Float, Float> = when (rotate) {
                0 -> (left + x) to (high - y)
                90 -> (left + y) to (low + x)
                180 -> (right - x) to (low + y)
                else -> (right - y) to (high - x)
            }
            fun seen(x: Float, y: Float): Pair<Float, Float> = when (rotate) {
                0 -> (x - left) to (high - y)
                90 -> (y - low) to (x - left)
                180 -> (right - x) to (y - low)
                else -> (high - y) to (right - x)
            }
            val a = written(across, down)
            val b = written(across + side, down + side)
            val outline = "0.8 w ${minOf(a.first, b.first)} ${minOf(a.second, b.second)} $side $side re S\n"
            val label = "turned by $rotate, ${if (crop == null) "whole" else "cropped"}"
            // (the word is on the part of the page that is shown, cropped or not)
            val original = pageWith("BT /F1 12 Tf 100 300 Td (Turned) Tj ET\n", outline, rotate = rotate, crop = crop)
            val s = open(original)
            assertEquals(label, if (rotate % 180 == 0) shown.width else shown.height, s.pageSize(0).width, 0.01f)

            val box = Quad(across + 0.4f, down + 0.4f, across + side - 0.4f, down + 0.4f, across + side - 0.4f, down + side - 0.4f, across + 0.4f, down + side - 0.4f)
            val square = s.tickBox(0, box)
            assertEquals(label, quadBox(box), quadBox(square))
            assertEquals(label, quadBox(box), quadBox(ownTick(s.currentFile, 0, box)!!))

            val points = Regex("(-?[0-9.]+) (-?[0-9.]+) [ml]\n").findAll(streamsOf(s.currentFile, 0).last())
                .map { seen(it.groupValues[1].toFloat(), it.groupValues[2].toFloat()) }.toList()
            assertEquals(label, 3, points.size)
            for ((x, y) in points) {
                assertTrue("$label: the tick is inside its box, $points", x > box.left && x < box.right && y > box.top && y < box.bottom)
            }
            val (start, corner, end) = points
            assertTrue("$label: it runs from left to right, $points", start.first < corner.first && corner.first < end.first)
            assertTrue("$label: down to its corner, $points", corner.second > start.second)
            assertTrue("$label: and from there up, further than it came down, $points", end.second < start.second)
            assertTrue("$label: the long stroke is the second one, $points", end.first - corner.first > corner.first - start.first)

            // What three other renderers make of it is for the cross-check to say.
            publish(
                "tick-turned-$rotate-${if (crop == null) "whole" else "cropped"}", s.currentFile, pages = 1, untouchedPrefixOf = original,
                mustContain = mapOf(0 to listOf("Turned")), changedAreas = listOf(area(0, box)),
                pictures = listOf(Shown(0, square, BoxMark.tickPicture())),
            )

            assertEquals(label, BoxCleared.TICK_REMOVED, s.clearBox(0, box, 0xFFFFFF))
            assertNull(label, ownTick(s.currentFile, 0, box))
        }
    }

    @Test
    fun aTickOnAScanGoesOnTopOfThePicture() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        // the first box of the scan: 18 pixels of 0.72 points from (100, 150), lines 2 pixels wide
        val box = Quad(73.44f, 109.44f, 83.52f, 109.44f, 83.52f, 119.52f, 73.44f, 119.52f)
        val square = s.tickBox(2, box)
        // and the second one, which was ticked on paper, is covered in the grey of the scan
        val second = Quad(73.44f, 152.64f, 83.52f, 152.64f, 83.52f, 162.72f, 73.44f, 162.72f)
        assertEquals(BoxCleared.COVERED, s.clearBox(2, second, 0xF6F6F6))
        publish(
            "scan", s.currentFile, pages = 3, untouchedPrefixOf = original,
            changedAreas = listOf(area(2, box), area(2, second)), unchangedPages = listOf(0, 1),
            pictures = listOf(Shown(2, square, BoxMark.tickPicture()), Shown(2, second, BoxMark.coverPicture(0xF6F6F6))),
        )
    }

    @Test
    fun theTickIsWhereItShouldBeHoweverThePageLeftItsState() {
        // The page scales and mirrors its coordinates, starts a text and a layer, and closes nothing.
        val original = pageWith(
            "q 0.5 0 0 -0.5 100 700 cm /Span BMC BT /F1 24 Tf 10 20 Td (Untidy) Tj\n",
            "0.2 w 1 0 0 RG 40 40 24 24 re S\n",
        )
        val s = open(original)
        val text = s.pageTextContent(0)
        val box = Quad(300f, 300f, 312f, 300f, 312f, 312f, 300f, 312f)
        val square = s.tickBox(0, box)
        val after = streamsOf(s.currentFile, 0)
        assertEquals("one stream in front, what the page had, one that closes it, and the tick", 5, after.size)
        assertEquals("ET\nEMC\nQ\nQ\n", after[3])
        assertEquals(text, s.pageTextContent(0))
        PDDocument.load(s.currentFile).use { assertTrue(ContentEnd.of(it.getPage(0)).clean) }

        // Taking the tick off again leaves the page closed.
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, box, 0xFFFFFF))
        assertEquals(after.dropLast(1), streamsOf(s.currentFile, 0))
        PDDocument.load(s.currentFile).use { assertTrue(ContentEnd.of(it.getPage(0)).clean) }

        s.tickBox(0, box)
        publish(
            "untidy", s.currentFile, pages = 1, mustContain = mapOf(0 to listOf("Untidy")),
            changedAreas = listOf(area(0, box)),
        )
        assertEquals(quadBox(box), quadBox(square))
    }

    @Test
    fun aStreamThatOnlyLooksLikeATickIsNotTakenOff() {
        val tick = "/LSPTick BMC\nq\n0 G\n1.38 w\n1 J\n1 j\n[] 0 d\n302.4 485.52 m\n304.8 483 l\n309.72 489.12 l\nS\n"
        val variants = mapOf(
            "draws something else as well" to tick + "0 0 50 50 re f\nQ\nEMC\n",
            "sets a colour" to tick.replace("0 G\n", "1 0 0 RG\n") + "Q\nEMC\n",
            "another tag" to tick.replace("LSPTick", "Span") + "Q\nEMC\n",
            "not closed" to tick + "EMC\n",
        )
        val box = Quad(300f, 300f, 312f, 300f, 312f, 312f, 300f, 312f)
        for ((label, stream) in variants) {
            val s = open(pageWith("BT /F1 12 Tf 72 700 Td (Text) Tj ET\n", stream))
            // (a stream that leaves a state open is closed first, like any other content)
            assertEquals(label, BoxCleared.COVERED, s.clearBox(0, box, 0xFFFFFF))
            assertTrue(label, streamsOf(s.currentFile, 0).any { it == stream })
        }
        // … whereas exactly what this app writes is taken off, also from a file made elsewhere
        val s = open(pageWith("BT /F1 12 Tf 72 700 Td (Text) Tj ET\n", tick + "Q\nEMC\n"))
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, box, 0xFFFFFF))
    }

    @Test
    fun undoTakesATickAndAPatchBackByteForByte() {
        val original = fixture("boxes.pdf")
        val s = open(original)
        s.tickBox(0, empty)
        val ticked = s.currentFile.readBytes()
        s.clearBox(0, tickedBySender, 0xFFFFFF)

        val patch = s.undo()!!
        assertEquals(EditKind.BOX_CLEARED, patch.kind)
        assertEquals(0, patch.pageIndex)
        assertArrayEquals(ticked, s.currentFile.readBytes())
        val tick = s.undo()!!
        assertEquals(EditKind.BOX_TICKED, tick.kind)
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
        assertFalse(s.canUndo)
    }

    @Test
    fun aBoxHasToBeOnThePageAndHaveASize() {
        val s = open("boxes.pdf")
        val length = s.currentFile.length()
        val bad = listOf(
            Quad(700f, 100f, 712f, 100f, 712f, 112f, 700f, 112f), // beside the page
            Quad(100f, 100f, 101f, 100f, 101f, 112f, 100f, 112f), // a sliver
            Quad(Float.NaN, 100f, 112f, 100f, 112f, 112f, 100f, 112f),
        )
        for (box in bad) {
            try {
                s.tickBox(0, box)
                fail("$box should not be ticked")
            } catch (_: IllegalArgumentException) {
            }
            try {
                s.clearBox(0, box, 0xFFFFFF)
                fail("$box should not be cleared")
            } catch (_: IllegalArgumentException) {
            }
        }
        refused(PdfEditException.Reason.STALE) { s.tickBox(9, empty) }
        assertEquals(length, s.currentFile.length())
        assertFalse(s.canUndo)
    }

    @Test
    fun aPageThatCannotBeAddedToSafelyTakesNeitherTickNorPatch() {
        val damaged = linkedMapOf(
            // Half size, something drawn, then one state too many is brought back – which
            // viewers ignore – and something else is drawn, still at half size. Whatever were
            // put around this content would change what the second drawing comes out as.
            "a state brought back that was never put aside" to "0.5 0 0 0.5 0 0 cm 0 0 1 rg 100 100 200 100 re f Q 1 0 0 rg 300 300 200 100 re f",
            "content that breaks off in the middle of a string" to "BT /F1 12 Tf 72 700 Td <48656C6C6F",
        )
        val box = Quad(300f, 300f, 312f, 300f, 312f, 312f, 300f, 312f)
        for ((label, content) in damaged) {
            val original = pageWith(content)
            val bytes = original.readBytes()
            val s = open(original)
            refused(PdfEditException.Reason.PAGE_CONTENT_UNREADABLE) { s.tickBox(0, box) }
            refused(PdfEditException.Reason.PAGE_CONTENT_UNREADABLE) { s.clearBox(0, box, 0xFFFFFF) }
            assertFalse(label, s.canUndo)
            assertArrayEquals(label, bytes, s.currentFile.readBytes())
        }
    }

    @Test
    fun aProtectedDocumentTakesNoTick() {
        val s = open("encrypted_owner.pdf")
        val box = Quad(100f, 100f, 112f, 100f, 112f, 112f, 100f, 112f)
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.tickBox(0, box) }
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.clearBox(0, box, 0xFFFFFF) }
    }

    @Test
    fun aParagraphNextToATickedBoxCanStillBeEdited() {
        val s = open("boxes.pdf")
        s.tickBox(0, empty)
        val paragraph = paragraphWith(s, 0, "drawn")
        assertTrue(s.replaceParagraph(paragraph, "The boxes above are drawn with lines. One of them is ticked now.").changed)
        assertNotNull("the tick outlives an edit of the page's text", ownTick(s.currentFile, 0, empty))
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, empty, 0xFFFFFF))
        assertTrue(s.pageTextContent(0).contains("One of them is ticked now."))
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes that are form fields
    // ---------------------------------------------------------------------------------------------

    /** Name, value and the state of each widget of every button field, read with PDFBox. */
    private fun formState(file: File): Map<String, String> = PDDocument.load(file).use { doc ->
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

    private fun PdfSession.box(page: Int, left: Float, top: Float): FormBox =
        formBoxes(page).single { kotlin.math.abs(it.box.left - left) < 0.5f && kotlin.math.abs(it.box.top - top) < 0.5f }

    // tops of the rows of form_boxes.pdf, as displayed (792 minus the upper edge of each field)
    private val agreeTop = 79f
    private val newsletterTop = 109f
    private val colourTop = 139f
    private val sizeTop = 169f
    private val lockedTop = 199f
    private val bareTop = 229f
    private val bothTop = 259f

    @Test
    fun theBoxesOfAFormAreListedWithTheirState() {
        val s = open("form_boxes.pdf")
        val boxes = s.formBoxes(0)
        val seen = boxes.map {
            "${it.box.left.toInt()},${it.box.top.toInt()} " + listOf(
                if (it.checked) "on" else "off", if (it.radio) "option" else "box",
                if (it.locked) "locked" else "free", if (it.canBeCleared) "clearable" else "stays", if (it.framed) "framed" else "bare",
            ).joinToString(" ")
        }
        assertEquals(
            listOf(
                "72,79 off box free clearable framed",
                "72,109 on box free clearable framed",
                "72,139 off option free stays framed",
                "142,139 on option free stays framed",
                "212,139 off option free stays framed",
                "72,169 off option free clearable framed",
                "142,169 off option free clearable framed",
                "212,169 off option free clearable framed",
                "72,199 off box locked clearable framed",
                "72,229 off box free clearable bare",
                "72,259 off box free clearable framed",
            ),
            seen,
        )
        assertEquals("the push button and the text field are no boxes", 11, boxes.size)
        assertEquals(13f, boxes[0].box.right - boxes[0].box.left, 0.01f)
        assertEquals(listOf("72,79 off"), s.formBoxes(1).map { "${it.box.left.toInt()},${it.box.top.toInt()} " + if (it.checked) "on" else "off" })

        // found by a point in it, or near it
        assertEquals(agreeTop, s.formBoxAt(0, PdfPoint(78f, 85f), 0f)!!.box.top, 0.01f)
        assertNull(s.formBoxAt(0, PdfPoint(95f, 85f), 5f))
        assertEquals(agreeTop, s.formBoxAt(0, PdfPoint(95f, 85f), 12f)!!.box.top, 0.01f)
        assertEquals("of two that are within reach, the nearer one", 142f, s.formBoxAt(0, PdfPoint(120f, 145f), 40f)!!.box.left, 0.01f)
        assertTrue(open("boxes.pdf").formBoxes(0).isEmpty())
    }

    @Test
    fun tickingAFormBoxChangesTheFormItself() {
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        val before = formState(original)
        assertEquals("Off Off", before["agree"])
        val text = s.pageTextContent(0)

        assertTrue(s.setFormBox(s.box(0, 72f, agreeTop), true))

        val after = formState(s.currentFile)
        assertEquals("Yes Yes", after["agree"])
        assertEquals("nothing else in the form changed", before - "agree", after - "agree")
        assertTrue(s.box(0, 72f, agreeTop).checked)
        assertEquals(text, s.pageTextContent(0))
        assertTrue(sameBytesPrefix(original, s.currentFile))
        assertEquals("the page's content is not touched", 1, streamsOf(s.currentFile, 0).size)
        publish("form-ticked", s.currentFile, pages = 2, untouchedPrefixOf = original, formValues = mapOf("agree" to "Yes", "newsletter" to "Checked", "colour" to "Green"))

        assertEquals(EditKind.BOX_TICKED, s.undo()!!.kind)
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
    }

    @Test
    fun clearingAFormBoxSwitchesItOff() {
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        assertEquals("Checked Checked", formState(original)["newsletter"])
        assertTrue(s.setFormBox(s.box(0, 72f, newsletterTop), false))
        assertEquals("Off Off", formState(s.currentFile)["newsletter"])
        assertFalse(s.box(0, 72f, newsletterTop).checked)
        assertEquals(EditKind.BOX_CLEARED, s.undo()!!.kind)
    }

    @Test
    fun settingABoxToWhatItIsWritesNothing() {
        val s = open("form_boxes.pdf")
        val length = s.currentFile.length()
        assertFalse(s.setFormBox(s.box(0, 72f, agreeTop), false))
        assertFalse(s.setFormBox(s.box(0, 72f, newsletterTop), true))
        assertEquals(length, s.currentFile.length())
        assertFalse(s.canUndo)
    }

    @Test
    fun choosingAnOptionSwitchesTheOthersOfItsGroupOff() {
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        assertEquals("Green Off,Green,Off", formState(original)["colour"])

        assertTrue(s.setFormBox(s.box(0, 72f, colourTop), true))
        assertEquals("Red Red,Off,Off", formState(s.currentFile)["colour"])
        assertEquals(listOf(true, false, false), listOf(72f, 142f, 212f).map { s.box(0, it, colourTop).checked })
        assertEquals("the other group is left alone", "Off Off,Off,Off", formState(s.currentFile)["size"])

        // One of these has to stay chosen: the chosen one cannot be cleared, only replaced.
        val length = s.currentFile.length()
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.setFormBox(s.box(0, 72f, colourTop), false) }
        assertEquals(length, s.currentFile.length())
        assertTrue(s.setFormBox(s.box(0, 212f, colourTop), true))
        assertEquals("Blue Off,Off,Blue", formState(s.currentFile)["colour"])

        // A group that allows it can be left without a choice again.
        assertTrue(s.setFormBox(s.box(0, 142f, sizeTop), true))
        assertEquals("M Off,M,Off", formState(s.currentFile)["size"])
        assertTrue(s.setFormBox(s.box(0, 142f, sizeTop), false))
        assertEquals("Off Off,Off,Off", formState(s.currentFile)["size"])
        publish("form-options", s.currentFile, pages = 2, untouchedPrefixOf = original, formValues = mapOf("colour" to "Blue", "size" to "Off"))
    }

    @Test
    fun aBoxTheFormLocksIsNotChanged() {
        val s = open("form_boxes.pdf")
        val length = s.currentFile.length()
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.setFormBox(s.box(0, 72f, lockedTop), true) }
        assertEquals(length, s.currentFile.length())
        assertEquals("Off Off", formState(s.currentFile)["locked"])
    }

    @Test
    fun aBoxTheFormHidesIsNotOffered() {
        // The same form with two of its boxes switched out of sight, the two ways a form has
        // for that: "hidden" (not shown, not printed) and "not on the screen" (printed only).
        val hiding = File(tmp.newFolder(), "hiding.pdf")
        PDDocument.load(fixture("form_boxes.pdf")).use { doc ->
            val annotations = doc.getPage(0).cosObject.getDictionaryObject(COSName.ANNOTS) as COSArray
            val byName = (0 until annotations.size()).map { annotations.getObject(it) as COSDictionary }.associateBy { it.getString(COSName.T) }
            byName.getValue("agree").setInt(COSName.F, 4 or 2)
            byName.getValue("newsletter").setInt(COSName.F, 4 or 32)
            doc.save(hiding)
        }
        val s = open(hiding)
        val tops = s.formBoxes(0).map { it.box.top.toInt() }
        assertEquals("nine of the eleven are left", 9, tops.size)
        assertFalse("neither of the two that are out of sight: $tops", agreeTop.toInt() in tops || newsletterTop.toInt() in tops)
        assertNull("a tap where one of them would be finds nothing", s.formBoxAt(0, PdfPoint(78f, 85f), 0f))
        assertNull(s.formBoxAt(0, PdfPoint(78f, 115f), 3f))
        assertEquals("the boxes around them are found as before", colourTop, s.formBoxAt(0, PdfPoint(78f, 145f), 0f)!!.box.top, 0.01f)
        // … and what the form hides keeps its state when another box is changed
        assertTrue(s.setFormBox(s.box(0, 72f, bothTop), true))
        val state = formState(s.currentFile)
        assertEquals("Off Off", state["agree"])
        assertEquals("Checked Checked", state["newsletter"])
    }

    @Test
    fun aBoxWithoutPicturesOfItsStatesIsGivenOne() {
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        assertTrue(s.setFormBox(s.box(0, 72f, bareTop), true))
        assertEquals("Yes Yes", formState(s.currentFile)["bare"])
        PDDocument.load(s.currentFile).use { doc ->
            val widgets = doc.getPage(0).cosObject.getDictionaryObject(COSName.ANNOTS) as COSArray
            val bare = (0 until widgets.size()).map { widgets.getObject(it) as COSDictionary }.single { it.getString(COSName.T) == "bare" }
            val states = (bare.getDictionaryObject(COSName.AP) as COSDictionary).getDictionaryObject(COSName.N) as COSDictionary
            val yes = states.getDictionaryObject(COSName.getPDFName("Yes")) as COSStream
            val drawn = yes.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) }
            assertTrue("a tick is drawn: $drawn", drawn.contains(" m\n") && drawn.trim().endsWith("S\nQ"))
            assertTrue(states.getDictionaryObject(COSName.getPDFName("Off")) is COSStream)
        }
        assertTrue(s.box(0, 72f, bareTop).checked)
        assertTrue(s.setFormBox(s.box(0, 72f, bareTop), false))
        assertEquals("Off Off", formState(s.currentFile)["bare"])
        publish("form-bare", s.currentFile, pages = 2, untouchedPrefixOf = original, formValues = mapOf("bare" to "Off"))
    }

    @Test
    fun aBoxThatIsShownTwiceChangesInBothPlaces() {
        val s = open("form_boxes.pdf")
        assertTrue(s.setFormBox(s.box(0, 72f, bothTop), true))
        assertEquals("On On,On", formState(s.currentFile)["both"])
        assertTrue("also on the other page", s.formBoxes(1).single().checked)
        // … and from the other page back
        assertTrue(s.setFormBox(s.formBoxes(1).single(), false))
        assertEquals("Off Off,Off", formState(s.currentFile)["both"])
        assertFalse(s.box(0, 72f, bothTop).checked)
    }

    @Test
    fun aSecondDescriptionOfTheFormIsTakenOutWhenABoxChanges() {
        val original = fixture("form_xfa.pdf")
        fun hasXfa(file: File) = PDDocument.load(file).use { doc ->
            (doc.documentCatalog.cosObject.getDictionaryObject(COSName.getPDFName("AcroForm")) as COSDictionary).containsKey(COSName.getPDFName("XFA"))
        }
        assertTrue(hasXfa(original))
        val s = open(original)
        assertTrue(s.setFormBox(s.box(0, 72f, agreeTop), true))
        assertFalse("other programs would go on showing the box as it was", hasXfa(s.currentFile))
        assertEquals("Yes Yes", formState(s.currentFile)["agree"])
        s.undo()
        assertTrue(hasXfa(s.currentFile))
    }

    @Test
    fun aBoxFoundBeforeThePagesChangedPlacesIsNotChanged() {
        val s = open("form_boxes.pdf")
        val onSecondPage = s.formBoxes(1).single()
        val agree = s.box(0, 72f, agreeTop)
        s.deletePage(0)
        // What was page 2 is page 1 now, and has a box exactly where "agree" was on the old
        // page 1. A box that was found before must not turn into that one.
        val length = s.currentFile.length()
        refused(PdfEditException.Reason.STALE) { s.setFormBox(onSecondPage, true) }
        refused(PdfEditException.Reason.STALE) { s.setFormBox(agree, true) }
        assertEquals(length, s.currentFile.length())
        // found afresh, it is changed
        assertTrue(s.setFormBox(s.formBoxes(0).single(), true))
        assertTrue(s.formBoxes(0).single().checked)
        assertTrue(formState(s.currentFile)["both"]!!.startsWith("On "))
    }

    @Test
    fun aProtectedFormIsNotFilledIn() {
        val s = open("encrypted_owner.pdf")
        assertTrue(s.formBoxes(0).isEmpty())
    }

    @Test
    fun tickBoxesCanBeLeftOutOfWhatAViewerDoesNotShow() {
        // The form as it is: boxes, a button to press and a field with something typed into it.
        val s = open("form_boxes.pdf")
        assertEquals(setOf(AnnotationKind.FORM_FIELD), s.otherAnnotationKinds())
        assertEquals(
            "the button and the field with a name in it are form fields still",
            setOf(AnnotationKind.FORM_FIELD), s.otherAnnotationKinds(withoutTickBoxes = true),
        )

        // The same form with nothing in it but its boxes.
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
        val t = open(onlyBoxes)
        assertEquals(11, t.formBoxes(0).size)
        assertEquals("they are form fields", setOf(AnnotationKind.FORM_FIELD), t.otherAnnotationKinds())
        assertTrue("and nothing else is", t.otherAnnotationKinds(withoutTickBoxes = true).isEmpty())
        // other documents are not affected
        val stamps = open("form_stamp.pdf")
        assertEquals(stamps.otherAnnotationKinds(), stamps.otherAnnotationKinds(withoutTickBoxes = true))
    }

    private companion object {
        const val A4_HEIGHT = 841.89f
    }
}
