package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.contentstream.PDFStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.state.Concatenate
import com.tom_roush.pdfbox.contentstream.operator.state.Restore
import com.tom_roush.pdfbox.contentstream.operator.state.Save
import com.tom_roush.pdfbox.contentstream.operator.state.SetGraphicsStateParameters
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.util.Matrix
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageGeometry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Putting a picture on a page ("Sign").
 *
 * What these tests can show on their own is what the file says: where PDFBox's own
 * interpreter, which shares no code with the code under test, finds the picture drawn, and in
 * which state. That the picture then *looks* right – the right way up, fully opaque, not cut
 * off, and with nothing else on the page changed – is shown by `tools/cross_validate.py`,
 * which draws every file published here with PDFium, MuPDF and Poppler and compares each page
 * with the page as it was and the picture laid over it.
 */
@RunWith(RobolectricTestRunner::class)
class ImagePlacementTest : PdfTestBase() {

    // ---------------------------------------------------------------------------------------------
    // Pictures
    // ---------------------------------------------------------------------------------------------

    /**
     * Something like a signature: a line of dark blue ink with soft edges on nothing at all.
     * A red block in the top left corner and a green one in the bottom right show which way
     * up it is. Where there is no ink the colour is still that of the ink, as the app makes it.
     */
    private fun signature(width: Int = 240, height: Int = 90, ink: Int = 0x1A237E): StampImage {
        val pixels = IntArray(width * height)
        val period = width / 2.5
        for (y in 0 until height) for (x in 0 until width) {
            val wave = height / 2.0 + height / 3.2 * sin(x * 2 * PI / period)
            val slope = height / 3.2 * 2 * PI / period * cos(x * 2 * PI / period)
            val distance = abs(y - wave) / sqrt(1 + slope * slope)
            val coverage = (2.6 - distance).coerceIn(0.0, 1.0)
            var pixel = ((coverage * 255).toInt() shl 24) or ink
            if (x < 14 && y < 14) pixel = 0xFFD32F2F.toInt()
            if (x >= width - 14 && y >= height - 14) pixel = 0xFF2E7D32.toInt()
            pixels[y * width + x] = pixel
        }
        return StampImage(width, height, pixels)
    }

    /** A picture without any transparency: a colour gradient with a dark frame. */
    private fun photo(width: Int = 120, height: Int = 80): StampImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val frame = x < 4 || y < 4 || x >= width - 4 || y >= height - 4
            val r = 255 * x / (width - 1)
            val g = 255 * y / (height - 1)
            pixels[y * width + x] = if (frame) 0xFF202020.toInt() else (0xFF shl 24) or (r shl 16) or (g shl 8) or 0x80
        }
        return StampImage(width, height, pixels)
    }

    /**
     * A signature as a fine pen writes it and as the app hands it over: loops, a flourish
     * under them and an upright stroke, about three pixels wide in a picture of 1200 pixels.
     * Placed on a page it is drawn many times smaller, and its lines are then a fraction of a
     * pixel wide: the hardest case for whoever has to draw it, and to recognise it again.
     */
    private fun finePen(width: Int = 1200, height: Int = 380, ink: Int = 0x10186E): StampImage {
        val cover = FloatArray(width * height)
        fun dot(px: Double, py: Double) {
            for (y in (py - 3).toInt()..(py + 3).toInt()) for (x in (px - 3).toInt()..(px + 3).toInt()) {
                if (x !in 0 until width || y !in 0 until height) continue
                val d = sqrt((x + 0.5 - px) * (x + 0.5 - px) + (y + 0.5 - py) * (y + 0.5 - py))
                val c = (2.0 - d).coerceIn(0.0, 1.0).toFloat()
                if (c > cover[y * width + x]) cover[y * width + x] = c
            }
        }
        val steps = 12000
        for (i in 0..steps) {
            val t = i / steps.toDouble()
            dot(40 + 1100 * t + 50 * sin(t * 60), 190 - 130 * sin(t * 60 + 0.8) * (1 - 0.6 * t))
            dot(20 + 1160 * t, 345.0)
            dot(110.0, 12 + 356 * t)
        }
        return StampImage(width, height, IntArray(width * height) { ((cover[it] * 255).toInt() shl 24) or ink })
    }

    // ---------------------------------------------------------------------------------------------
    // Pages made for the purpose
    // ---------------------------------------------------------------------------------------------

    private fun helvetica(): COSDictionary = COSDictionary().apply {
        setItem(COSName.TYPE, COSName.FONT)
        setItem(COSName.SUBTYPE, COSName.TYPE1)
        setName(COSName.BASE_FONT, "Helvetica")
        setItem(COSName.ENCODING, COSName.WIN_ANSI_ENCODING)
    }

    /**
     * A document of one page whose content is exactly [streams], one content stream each.
     * The page has a font `/F1` and a graphics state `/GS1` that makes what follows faint.
     */
    private fun pageWith(
        vararg streams: String,
        name: String = "made.pdf",
        rotate: Int = 0,
        media: PDRectangle = PDRectangle.LETTER,
        crop: PDRectangle? = null,
        setup: (PDDocument, PDPage) -> Unit = { _, _ -> },
    ): File {
        val file = File(tmp.newFolder(), name)
        PDDocument().use { doc ->
            val page = PDPage(media)
            if (rotate != 0) page.rotation = rotate
            if (crop != null) page.cropBox = crop
            val resources = COSDictionary()
            resources.setItem(COSName.FONT, COSDictionary().apply { setItem(COSName.getPDFName("F1"), helvetica()) })
            resources.setItem(COSName.EXT_G_STATE, COSDictionary().apply {
                setItem(COSName.getPDFName("GS1"), COSDictionary().apply {
                    setItem(COSName.getPDFName("ca"), COSFloat(0.2f))
                    setItem(COSName.getPDFName("CA"), COSFloat(0.2f))
                })
            })
            page.cosObject.setItem(COSName.RESOURCES, resources)
            val list = streams.map { content ->
                PDStream(doc).also { s -> s.createOutputStream().use { it.write(content.toByteArray(Charsets.ISO_8859_1)) } }
            }
            when (list.size) {
                0 -> Unit
                1 -> page.setContents(list[0])
                else -> page.setContents(list)
            }
            doc.addPage(page)
            setup(doc, page)
            doc.save(file)
        }
        return file
    }

    // ---------------------------------------------------------------------------------------------
    // What the file says, read by PDFBox's interpreter
    // ---------------------------------------------------------------------------------------------

    /** One use of a picture or form by the content of a page. */
    private class Drawn(
        val name: String,
        val matrix: Matrix,
        /** marked-content sequences (layers among them) that were open */
        val marks: Int,
        val inText: Boolean,
        val opacity: Double,
        /** number of states put aside with `q` and not yet brought back */
        val saved: Int,
    )

    private class Interpreter : PDFStreamEngine() {
        val drawn = ArrayList<Drawn>()
        private var marks = 0
        private var inText = false
        private var nested = 0

        init {
            addOperator(Concatenate())
            addOperator(Save())
            addOperator(Restore())
            addOperator(SetGraphicsStateParameters())
        }

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>?) {
            if (nested == 0) {
                when (operator.name) {
                    "BMC", "BDC" -> marks++
                    "EMC" -> if (marks > 0) marks--
                    "BT" -> inText = true
                    "ET" -> inText = false
                    "Do" -> drawn.add(
                        Drawn(
                            (operands!![0] as COSName).name,
                            graphicsState.currentTransformationMatrix.clone(),
                            marks, inText,
                            graphicsState.nonStrokeAlphaConstant,
                            graphicsStackSize - 1,
                        ),
                    )
                }
            }
            nested++
            try {
                super.processOperator(operator, operands)
            } finally {
                nested--
            }
        }
    }

    private fun drawnOn(file: File, pageIndex: Int): List<Drawn> = PDDocument.load(file).use { doc ->
        Interpreter().also { it.processPage(doc.getPage(pageIndex)) }.drawn
    }

    /** The content streams of a page, each as text. */
    private fun streamsOf(file: File, pageIndex: Int): List<String> = PDDocument.load(file).use { doc ->
        val contents = doc.getPage(pageIndex).cosObject.getDictionaryObject(COSName.CONTENTS)
        val streams = when (contents) {
            is COSStream -> listOf(contents)
            is COSArray -> (0 until contents.size()).map { contents.getObject(it) as COSStream }
            else -> emptyList()
        }
        streams.map { s -> s.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) } }
    }

    /** The pictures a document holds: width x height of each, and whether it has an opacity mask. */
    private fun picturesIn(file: File): List<String> = PDDocument.load(file).use { doc ->
        val masks = HashSet<COSBase>()
        val all = doc.document.getObjectsByType(COSName.XOBJECT).mapNotNull { it.`object` as? COSStream }
            .filter { it.getDictionaryObject(COSName.SUBTYPE) == COSName.IMAGE }
        for (p in all) p.getDictionaryObject(COSName.SMASK)?.let { masks.add(it) }
        all.filter { it !in masks }.map {
            "${it.getInt(COSName.WIDTH)}x${it.getInt(COSName.HEIGHT)}" + if (it.getDictionaryObject(COSName.SMASK) != null) "+mask" else ""
        }.sorted()
    }

    /**
     * What must hold for a picture that was placed, whatever the page: according to PDFBox's
     * interpreter the last thing the page draws is the picture, exactly onto [box], outside
     * every layer and text object, fully opaque, with exactly its own `q` open.
     */
    private fun assertDrawn(file: File, pageIndex: Int, box: Quad, count: Int = 1) {
        val drawn = drawnOn(file, pageIndex)
        val ours = drawn.filter { it.name.startsWith("LSPIm") }
        assertEquals("pictures drawn on page $pageIndex", count, ours.size)
        val last = drawn.last()
        assertSame("the picture is the last thing drawn", ours.last(), last)
        assertEquals("open layers and other marked content", 0, last.marks)
        assertFalse("inside a text object", last.inText)
        assertEquals("opacity", 1.0, last.opacity, 1e-6)
        assertEquals("states put aside", 1, last.saved)

        PDDocument.load(file).use { doc ->
            val geom = PageGeometry.of(doc.getPage(pageIndex))
            fun shown(x: Float, y: Float): Pair<Double, Double> {
                val p = last.matrix.transformPoint(x, y)
                return geom.userToDisplay.x(p.x.toDouble(), p.y.toDouble()) to geom.userToDisplay.y(p.x.toDouble(), p.y.toDouble())
            }
            // the picture's own corners: bottom left, bottom right, top left, top right
            val expected = listOf(
                shown(0f, 0f) to (box.x4 to box.y4), shown(1f, 0f) to (box.x3 to box.y3),
                shown(0f, 1f) to (box.x1 to box.y1), shown(1f, 1f) to (box.x2 to box.y2),
            )
            for ((actual, wanted) in expected) {
                assertEquals("x of a corner of the picture", wanted.first.toDouble(), actual.first, 0.02)
                assertEquals("y of a corner of the picture", wanted.second.toDouble(), actual.second, 0.02)
            }
        }
        // And what a renderer is told that has to be told how the page is turned (PageFrames,
        // for Android 7) puts the picture in the same place.
        PageFrames.open(file, tmp.newFolder()).use { frames ->
            val frame = frames.frame(pageIndex)!!
            val corners = listOf(
                Triple(0f, 0f, box.x4 to box.y4), Triple(1f, 0f, box.x3 to box.y3),
                Triple(0f, 1f, box.x1 to box.y1), Triple(1f, 1f, box.x2 to box.y2),
            )
            for ((x, y, wanted) in corners) {
                val p = last.matrix.transformPoint(x, y)
                assertEquals("x of a corner, by the page's frame", wanted.first, frame.displayX(p.x, p.y), 0.02f)
                assertEquals("y of a corner, by the page's frame", wanted.second, frame.displayY(p.x, p.y), 0.02f)
            }
        }
    }

    private fun assertUpright(box: Quad) {
        assertTrue("the box is upright", box.x1 == box.x4 && box.x2 == box.x3 && box.y1 == box.y2 && box.y3 == box.y4)
        assertTrue("the box has a size", box.x2 > box.x1 && box.y3 > box.y1)
    }

    private fun area(page: Int, box: Quad) = "$page:${quadBox(box)}"

    private fun middle(s: PdfSession, page: Int): PdfPoint = s.pageSize(page).let { PdfPoint(it.width / 2f, it.height / 2f) }

    // ---------------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aPictureIsDrawnWhereItWasPlacedAndNothingElseChanges() {
        val original = fixture("basic.pdf")
        val s = open(original)
        val textBefore = (0 until s.pageCount).map { s.pageTextContent(it) }
        val wordsBefore = s.wordBoxes(0)
        val streamsBefore = streamsOf(original, 0)
        val image = signature()

        val box = s.placeImage(0, PdfPoint(300f, 400f), 180f, 80f, image)

        // as large as fits into 180 x 80 with its proportions kept, around the point
        assertUpright(box)
        assertEquals(180f, box.right - box.left, 0.01f)
        assertEquals(180f * 90f / 240f, box.bottom - box.top, 0.01f)
        assertEquals(300f, (box.left + box.right) / 2f, 0.01f)
        assertEquals(400f, (box.top + box.bottom) / 2f, 0.01f)

        // the file only grew; the page's own content streams are the ones it had
        assertTrue(sameBytesPrefix(original, s.currentFile))
        assertTrue(s.canUndo)
        val streamsAfter = streamsOf(s.currentFile, 0)
        assertEquals("what the page had, between or before the new streams", streamsBefore, streamsAfter.filter { it in streamsBefore })
        assertTrue(streamsAfter.last().endsWith("Do\nQ\n"))
        assertDrawn(s.currentFile, 0, box)
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))

        // nothing about the text changed, here or on other pages
        assertEquals(textBefore, (0 until s.pageCount).map { s.pageTextContent(it) })
        assertEquals(wordsBefore, s.wordBoxes(0))
        assertFalse("a picture takes nothing out of the document", s.holdsRemovedContent)

        // and it is still there when the file is opened again
        val again = reopen(s.currentFile)
        assertEquals(textBefore, (0 until again.pageCount).map { again.pageTextContent(it) })
        assertDrawn(again.currentFile, 0, box)

        publish(
            "signed", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
            changedAreas = listOf(area(0, box)), pictures = listOf(Shown(0, box, image)),
            unchangedPages = (1 until s.pageCount).toList(),
        )
    }

    @Test
    fun aLargePictureOfFineLinesIsDrawnMuchSmallerInEverySize() {
        // What the app really places: a picture of a thousand pixels and more, drawn a few
        // centimetres wide. Here that is only placed and described; that PDFium, MuPDF and
        // Poppler then show the fine lines where they belong, in every size, is for the
        // cross-check to say.
        val image = finePen()
        // the widths the app offers, as shares of the page's shorter side
        val shares = floatArrayOf(0.10f, 0.125f, 0.155f, 0.195f, 0.24f, 0.30f, 0.375f, 0.47f)
        var n = 0
        for (name in listOf("basic.pdf", "rotated.pdf", "chrome_article.pdf")) {
            val original = fixture(name)
            val s = open(original)
            val shown = ArrayList<Shown>()
            for (page in 0 until minOf(2, s.pageCount)) {
                val size = s.pageSize(page)
                val shorter = minOf(size.width, size.height)
                shares.forEachIndexed { step, share ->
                    // over whatever the page has there: text, mostly
                    val centre = PdfPoint(size.width * (0.2f + 0.08f * step), size.height * (0.12f + 0.11f * step))
                    val box = s.placeImage(page, centre, share * shorter, share * shorter * 0.45f, image)
                    assertUpright(box)
                    // as wide as asked for, or as its height allows
                    val expected = minOf(share * shorter, share * shorter * 0.45f * image.width / image.height)
                    assertEquals("$name page ${page + 1} size $step", expected, box.right - box.left, 0.01f)
                    assertEquals((box.right - box.left) * image.height / image.width, box.bottom - box.top, 0.01f)
                    assertDrawn(s.currentFile, page, box, count = step + 1)
                    shown.add(Shown(page, box, image))
                    n++
                }
            }
            assertEquals("stored once", listOf("1200x380+mask"), picturesIn(s.currentFile).filter { it.startsWith("1200x") })
            publish(
                "fine-pen-${name.removeSuffix(".pdf")}", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
                changedAreas = shown.map { area(it.page, it.box) }, pictures = shown,
                unchangedPages = (minOf(2, s.pageCount) until s.pageCount).toList(),
            )
        }
        assertTrue(n >= 40)

        // The same pen on ruled paper, twelve times. Each time the stroke under the signature
        // is put a little further down across the upper edge of a printed line: above the
        // line it adds to the page, on it it adds nothing. Whoever draws the picture a pixel
        // beside where it belongs then shows something else than was worked out – which the
        // cross-check has to take for what it is.
        val ruled = StampImage(400, 200, IntArray(400 * 200) { i -> if ((i / 400) % 5 == 0) 0xFF202020.toInt() else -1 })
        val original = fixture("basic.pdf")
        val s = open(original)
        val size = s.pageSize(1)
        val sheet = s.placeImage(1, PdfPoint(size.width / 2f, size.height / 2f), size.width * 0.8f, size.width * 0.36f, ruled)
        val shown = arrayListOf(Shown(1, sheet, ruled))
        val between = (sheet.bottom - sheet.top) / 40f // from one printed line to the next: five pixels of two hundred
        val width = 0.195f * minOf(size.width, size.height)
        val height = width * image.height / image.width
        val stroke = height * (345f / image.height - 0.5f) // how far below the middle the stroke under the signature is
        for (i in 0 until 12) {
            val row = i / 3
            val column = i % 3
            val line = Math.round((28f + row * (sheet.bottom - sheet.top - 56f) / 3f + stroke) / between)
            val spot = PdfPoint(
                sheet.left + width * 0.55f + column * (sheet.right - sheet.left - width * 1.1f) / 2f,
                sheet.top + line * between + (i - 5.5f) * 0.06f - stroke,
            )
            val box = s.placeImage(1, spot, width, width * 0.45f, image)
            assertEquals("signature ${i + 1} on ruled paper", spot.y, (box.top + box.bottom) / 2f, 0.01f)
            shown.add(Shown(1, box, image))
        }
        assertDrawn(s.currentFile, 1, shown.last().box, count = 13)
        publish(
            "fine-pen-ruled", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
            changedAreas = shown.map { area(it.page, it.box) }, pictures = shown, unchangedPages = listOf(0),
        )
    }

    @Test
    fun thePictureIsUprightOnPagesThatAreShownTurnedOrCropped() {
        val image = signature()
        // every quarter turn, with and without a crop that does not start at the corner
        var n = 0
        for (rotate in listOf(0, 90, 180, 270)) for (crop in listOf(null, PDRectangle(40f, 60f, 400f, 520f))) {
            val original = pageWith(
                "0.9 0.95 1 rg 0 0 612 792 re f 0 g BT /F1 20 Tf 72 700 Td (Turned by $rotate) Tj ET " +
                    "1 0 0 RG 4 w 60 80 360 480 re S",
                name = "turned-$rotate-${n++}.pdf", rotate = rotate, crop = crop,
            )
            val s = open(original)
            val size = s.pageSize(0)
            val expectedWidth = if (crop == null) 612f else 400f
            val expectedHeight = if (crop == null) 792f else 520f
            if (rotate % 180 == 0) {
                assertEquals(expectedWidth, size.width, 0.01f)
                assertEquals(expectedHeight, size.height, 0.01f)
            } else {
                assertEquals(expectedHeight, size.width, 0.01f)
                assertEquals(expectedWidth, size.height, 0.01f)
            }
            // off-centre, so that a mix-up of the axes cannot go unnoticed
            val at = PdfPoint(size.width * 0.35f, size.height * 0.7f)
            val box = s.placeImage(0, at, 150f, 70f, image)
            assertUpright(box)
            assertEquals(at.x, (box.left + box.right) / 2f, 0.01f)
            assertEquals(at.y, (box.top + box.bottom) / 2f, 0.01f)
            assertDrawn(s.currentFile, 0, box)
            publish(
                "turned-$rotate-${if (crop == null) "whole" else "cropped"}", s.currentFile, pages = 1, untouchedPrefixOf = original,
                changedAreas = listOf(area(0, box)), pictures = listOf(Shown(0, box, image)),
            )
        }

        // Pages whose size is not a whole number of points – which is what A4 is – turned,
        // cropped and with a media box that starts elsewhere. The engine gives their size as
        // it is; a renderer that counts in whole points is the app's to deal with.
        run {
            val s = open(fixture("a4_turned.pdf"))
            val expected = listOf(595.276f to 841.89f, 841.89f to 595.276f, 595.276f to 841.89f, 841.89f to 595.276f, 780.9f to 549.75f, 419.9f to 595.7f)
            assertEquals(expected.size, s.pageCount)
            for ((page, size) in expected.withIndex()) {
                assertEquals("width of page ${page + 1}", size.first, s.pageSize(page).width, 0.005f)
                assertEquals("height of page ${page + 1}", size.second, s.pageSize(page).height, 0.005f)
            }
            s.close()
        }

        // and the fixtures with pages turned by their place in the page tree
        for (name in listOf("rotated.pdf", "page_tree.pdf", "a4_turned.pdf")) {
            val original = fixture(name)
            val s = open(original)
            val shown = ArrayList<Shown>()
            for (page in 0 until s.pageCount) {
                val size = s.pageSize(page)
                val box = s.placeImage(page, PdfPoint(size.width * 0.6f, size.height * 0.3f), size.width * 0.3f, size.width * 0.14f, image)
                assertUpright(box)
                shown.add(Shown(page, box, image))
                if (name == "a4_turned.pdf") {
                    assertDrawn(s.currentFile, page, box)
                    // and small in the far corner, where a fraction of a point lost somewhere shows most
                    val corner = s.placeImage(page, PdfPoint(size.width - 1f, size.height - 1f), 60f, 28f, image)
                    assertUpright(corner)
                    assertEquals("against the right edge", size.width, corner.right, 0.01f)
                    assertEquals("against the bottom edge", size.height, corner.bottom, 0.01f)
                    shown.add(Shown(page, corner, image))
                }
            }
            // what was placed last on each page is the last thing that page draws
            for (page in 0 until s.pageCount) {
                val there = shown.filter { it.page == page }
                assertDrawn(s.currentFile, page, there.last().box, count = there.size)
            }
            assertEquals("one picture for all pages", listOf("240x90+mask"), picturesIn(s.currentFile).filter { it.startsWith("240x90") })
            publish(
                "each-page-of-${name.removeSuffix(".pdf")}", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
                changedAreas = shown.map { area(it.page, it.box) }, pictures = shown,
            )
        }
    }

    /** Pages whose content leaves something in force that would spoil whatever is drawn after it. */
    private val untidy: Map<String, List<String>> = linkedMapOf(
        // a coordinate system at half size that is put aside but never brought back
        "unclosed-save" to listOf(
            "q 0.5 0 0 0.5 100 300 cm 0.8 0.9 1 rg 0 0 400 300 re f " +
                "BT /F1 24 Tf 20 250 Td 0 g (Half size, never closed) Tj ET",
        ),
        // the whole page upside down, as programs do that count from the top
        "flipped" to listOf(
            "1 0 0 -1 0 792 cm BT /F1 18 Tf 1 0 0 -1 72 100 Tm (Counted from the top) Tj ET " +
                "0.9 0.8 0.6 rg 72 150 200 60 re f",
        ),
        // a clipping area that stays in force: what is drawn outside it later is not seen
        "clipped" to listOf(
            "72 500 250 200 re W n 0.85 0.95 0.85 rg 0 0 612 792 re f " +
                "BT /F1 16 Tf 90 650 Td 0 g (Clipped to a box) Tj ET",
        ),
        // everything from here on is to be nearly transparent
        "faint" to listOf(
            "0 0 1 rg 72 600 300 100 re f /GS1 gs 1 0 0 rg 72 450 300 100 re f " +
                "BT /F1 16 Tf 72 400 Td (Faint from here on) Tj ET",
        ),
        // a text object that is never ended
        "open-text" to listOf("BT /F1 16 Tf 72 700 Td (A text object that is never ended) Tj"),
        // a layer that is switched off and never ended
        "hidden-layer" to listOf(
            "0.9 0.9 0.5 rg 72 650 300 60 re f /OC /MC0 BDC " +
                "BT /F1 16 Tf 0 g 72 600 Td (In a layer that is switched off) Tj ET",
        ),
        // three states put aside, each with a coordinate system of its own, none brought back
        "three-deep" to listOf(
            "q 2 0 0 2 0 0 cm q 0 1 -1 0 300 0 cm q 0.5 0 0 0.5 10 10 cm 1 0 0 rg 0 0 50 50 re f",
        ),
        // all of it at once, in several streams
        "everything" to listOf(
            "q 0.5 0 0 0.5 0 0 cm",
            "0 0.5 0 rg 100 100 300 200 re f /GS1 gs 300 900 400 300 re W n",
            "/OC /MC0 BDC BT /F1 20 Tf 320 1000 Td (Three streams) Tj",
        ),
        // more states brought back than were put aside, before anything was set up
        "surplus-first" to listOf(
            "Q Q 0.7 g 72 700 200 40 re f 1 0 0 1 0 -100 cm 72 700 200 40 re f 2 0 0 2 0 0 cm",
        ),
        // … and at the very end, after the whole page was drawn at twice the size
        "surplus-last" to listOf("2 0 0 2 0 0 cm 0 0 1 rg 36 300 100 40 re f BT /F1 9 Tf 36 280 Td (Twice the size) Tj ET Q"),
        // nothing left behind, with a surplus at the end: nothing has to be closed
        "tidy-with-surplus" to listOf("q 0.5 0 0 0.5 0 0 cm 0 0.6 0.6 rg 100 900 300 200 re f Q Q"),
    )

    /** Makes the layer `/MC0` of the page one that is switched off. */
    private fun hideLayer(doc: PDDocument, page: PDPage) {
        val layer = COSDictionary().apply {
            setItem(COSName.TYPE, COSName.OCG)
            setItem(COSName.NAME, COSString("Switched off"))
        }
        val list = COSArray().apply { add(layer) }
        val config = COSDictionary().apply {
            setItem(COSName.OFF, COSArray().apply { add(layer) })
            setItem(COSName.ORDER, COSArray().apply { add(layer) })
        }
        doc.documentCatalog.cosObject.setItem(COSName.OCPROPERTIES, COSDictionary().apply {
            setItem(COSName.OCGS, list)
            setItem(COSName.D, config)
        })
        val resources = page.cosObject.getDictionaryObject(COSName.RESOURCES) as COSDictionary
        resources.setItem(COSName.PROPERTIES, COSDictionary().apply { setItem(COSName.getPDFName("MC0"), layer) })
    }

    @Test
    fun whateverThePageLeftOpenIsClosedBeforeThePictureIsDrawn() {
        val image = signature()
        val second = photo()
        for ((label, streams) in untidy) {
            val original = pageWith(*streams.toTypedArray(), name = "$label.pdf", setup = ::hideLayer)
            val s = open(original)
            val textBefore = s.pageTextContent(0)
            val wordsBefore = s.wordBoxes(0)

            // in the middle of the page: outside the clipped box, far from where a scaled or
            // mirrored coordinate system would put it
            val box = s.placeImage(0, PdfPoint(330f, 380f), 200f, 90f, image)
            assertDrawn(s.currentFile, 0, box)
            assertEquals(label, textBefore, s.pageTextContent(0))
            assertEquals(label, wordsBefore, s.wordBoxes(0))

            val after = streamsOf(s.currentFile, 0)
            if (label == "tidy-with-surplus") {
                assertEquals("nothing is put in front of content that leaves nothing behind", streams.size + 1, after.size)
                assertTrue(after.last().startsWith("q\n"))
            } else {
                assertEquals("$label: one stream in front, two behind", streams.size + 3, after.size)
                assertTrue("$label: the stream in front only puts states aside", after.first().replace("q\n", "").isEmpty())
                // What closes the page's own content is kept apart from what is added, so that
                // what was added can be taken away again and leave the page closed.
                val closing = after[after.size - 2]
                assertTrue(
                    "$label: the first stream behind only closes what was open: $closing",
                    closing.isNotEmpty() && closing.replace("ET\n", "").replace("EMC\n", "").replace("Q\n", "").isEmpty(),
                )
                assertTrue("$label: the last stream draws in a state of its own", after.last().startsWith("q\n") && after.last().endsWith("Q\n"))
            }
            assertEquals(streams, after.filter { it in streams })

            // A second picture finds the page as the first one left it: tidy. Nothing more is
            // put in front, and one more stream is added behind.
            val other = s.placeImage(0, PdfPoint(150f, 120f), 100f, 100f, second)
            assertDrawn(s.currentFile, 0, other, count = 2)
            assertEquals(label, after.size + 1, streamsOf(s.currentFile, 0).size)
            assertEquals(label, after, streamsOf(s.currentFile, 0).dropLast(1))
            assertEquals(label, textBefore, s.pageTextContent(0))

            publish(
                label, s.currentFile, pages = 1, untouchedPrefixOf = original,
                changedAreas = listOf(area(0, box), area(0, other)),
                pictures = listOf(Shown(0, box, image), Shown(0, other, second)),
            )
        }
    }

    @Test
    fun aPageWithoutAnyContentTakesAPicture() {
        val image = photo()
        val blank = pageWith(name = "blank.pdf")
        val emptyList = pageWith(name = "empty-list.pdf") { _, page -> page.cosObject.setItem(COSName.CONTENTS, COSArray()) }
        for ((label, original) in listOf("blank" to blank, "empty-list" to emptyList)) {
            val s = open(original)
            val box = s.placeImage(0, middle(s, 0), 200f, 200f, image)
            assertDrawn(s.currentFile, 0, box)
            assertEquals("only the stream that draws the picture", 1, streamsOf(s.currentFile, 0).size)
            assertEquals(listOf("120x80"), picturesIn(s.currentFile))
            publish(
                label, s.currentFile, pages = 1, untouchedPrefixOf = original,
                changedAreas = listOf(area(0, box)), pictures = listOf(Shown(0, box, image)),
            )
        }
    }

    @Test
    fun aPageThatCannotBeAddedToSafelyIsLeftAsItIs() {
        val damaged = linkedMapOf(
            // Half size, something drawn, then one state too many is brought back – which
            // viewers ignore – and something else is drawn, still at half size. A `q` in front
            // of this content would be closed by that surplus `Q`, and the second drawing
            // would come out at full size.
            "surplus-in-the-middle" to "0.5 0 0 0.5 0 0 cm 0 0 1 rg 100 100 200 100 re f Q 1 0 0 rg 300 300 200 100 re f",
            // content that breaks off in the middle of a string
            "broken-off" to "BT /F1 12 Tf 72 700 Td <48656C6C6F",
        )
        for ((label, content) in damaged) {
            val original = pageWith(content, name = "$label.pdf")
            val bytes = original.readBytes()
            val s = open(original)
            try {
                s.placeImage(0, middle(s, 0), 200f, 90f, signature())
                fail("$label: the picture must be refused")
            } catch (e: PdfEditException) {
                assertEquals(label, PdfEditException.Reason.PAGE_CONTENT_UNREADABLE, e.reason)
            }
            assertFalse(label, s.canUndo)
            assertSame(label, s.originalFile, s.currentFile)
            assertArrayEquals(label, bytes, s.currentFile.readBytes())
            assertEquals(label, 1, s.pageCount)
        }
    }

    @Test
    fun theSamePictureIsStoredOnceHoweverOftenItIsPlaced() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        val image = signature()
        val shown = ArrayList<Shown>()

        val first = s.placeImage(0, PdfPoint(200f, 200f), 150f, 70f, image)
        shown.add(Shown(0, first, image))
        val afterFirst = s.currentFile.length()
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))

        // again on the same page, larger: one more small stream, the same picture
        val second = s.placeImage(0, PdfPoint(300f, 420f), 220f, 100f, image)
        shown.add(Shown(0, second, image))
        val afterSecond = s.currentFile.length()
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))
        assertTrue("a second placement costs next to nothing (${afterSecond - afterFirst} bytes)", afterSecond - afterFirst < 1500)
        assertDrawn(s.currentFile, 0, second, count = 2)

        // on another page
        val third = s.placeImage(2, PdfPoint(120f, 300f), 150f, 70f, image)
        shown.add(Shown(2, third, image))
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))
        assertTrue(s.currentFile.length() - afterSecond < 2500)

        // the same pixels in an array of their own are the same picture
        val copy = StampImage(image.width, image.height, image.pixels.copyOf())
        val fourth = s.placeImage(1, middle(s, 1), 150f, 70f, copy)
        shown.add(Shown(1, fourth, image))
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))

        // … and also in a later session
        val later = reopen(s.currentFile)
        later.placeImage(3, middle(later, 3), 150f, 70f, image)
        assertEquals(listOf("240x90+mask"), picturesIn(later.currentFile))

        // a picture that differs in one pixel is another picture
        val other = image.pixels.copyOf().also { it[it.size / 2] = it[it.size / 2] xor 0x00010000 }
        val fifth = s.placeImage(4, middle(s, 4), 150f, 70f, StampImage(image.width, image.height, other))
        assertEquals(listOf("240x90+mask", "240x90+mask"), picturesIn(s.currentFile))
        // … and so is one of the same size without transparency
        val solid = StampImage(image.width, image.height, IntArray(image.pixels.size) { image.pixels[it] or (0xFF shl 24) })
        val sixth = s.placeImage(5, middle(s, 5), 150f, 70f, solid)
        assertEquals(listOf("240x90", "240x90+mask", "240x90+mask"), picturesIn(s.currentFile))
        shown.add(Shown(4, fifth, StampImage(image.width, image.height, other)))
        shown.add(Shown(5, sixth, solid))

        publish(
            "placed-often", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
            changedAreas = shown.map { area(it.page, it.box) }, pictures = shown,
        )
    }

    @Test
    fun colourAndOpacityAreStoredAsTheyWereGiven() {
        val s = open("basic.pdf")
        val image = signature(60, 30)
        s.placeImage(0, middle(s, 0), 100f, 50f, image)
        PDDocument.load(s.currentFile).use { doc ->
            val picture = doc.document.getObjectsByType(COSName.XOBJECT).map { it.`object` as COSStream }
                .single { it.getDictionaryObject(COSName.SUBTYPE) == COSName.IMAGE && it.getDictionaryObject(COSName.SMASK) != null }
            assertEquals(COSName.DEVICERGB, picture.getDictionaryObject(COSName.COLORSPACE))
            assertEquals(8, picture.getInt(COSName.BITS_PER_COMPONENT))
            val colour = picture.createInputStream().use { it.readBytes() }
            val mask = picture.getDictionaryObject(COSName.SMASK) as COSStream
            assertEquals(COSName.DEVICEGRAY, mask.getDictionaryObject(COSName.COLORSPACE))
            assertEquals(60, mask.getInt(COSName.WIDTH))
            assertEquals(30, mask.getInt(COSName.HEIGHT))
            val opacity = mask.createInputStream().use { it.readBytes() }
            assertEquals(60 * 30 * 3, colour.size)
            assertEquals(60 * 30, opacity.size)
            for (i in image.pixels.indices) {
                val p = image.pixels[i]
                assertEquals(((p shr 16) and 0xFF).toByte(), colour[i * 3])
                assertEquals(((p shr 8) and 0xFF).toByte(), colour[i * 3 + 1])
                assertEquals((p and 0xFF).toByte(), colour[i * 3 + 2])
                assertEquals((p ushr 24).toByte(), opacity[i])
            }
        }
    }

    @Test
    fun aPictureStaysOnThePageWhole() {
        val s = open("basic.pdf")
        val size = s.pageSize(0)
        val image = signature()
        fun inside(box: Quad) {
            assertUpright(box)
            assertTrue("left ${box.left}", box.left >= -0.001f)
            assertTrue("top ${box.top}", box.top >= -0.001f)
            assertTrue("right ${box.right}", box.right <= size.width + 0.001f)
            assertTrue("bottom ${box.bottom}", box.bottom <= size.height + 0.001f)
            assertEquals("proportions", 240f / 90f, (box.right - box.left) / (box.bottom - box.top), 0.01f)
        }
        // tapped in each corner, on each edge and far outside: moved in, not cut off
        val spots = listOf(
            PdfPoint(0f, 0f), PdfPoint(size.width, 0f), PdfPoint(0f, size.height), PdfPoint(size.width, size.height),
            PdfPoint(size.width / 2f, 1f), PdfPoint(3f, size.height / 2f), PdfPoint(-500f, 5000f),
        )
        for (spot in spots) {
            val box = s.placeImage(0, spot, 200f, 90f, image)
            inside(box)
            assertEquals(200f, box.right - box.left, 0.01f)
            s.undo()
        }
        // asked to be larger than the page: as large as the page allows
        val huge = s.placeImage(0, middle(s, 0), 5000f, 5000f, image)
        inside(huge)
        assertEquals(size.width, huge.right - huge.left, 0.01f)
        s.undo()
        // the height can be what limits it
        val low = s.placeImage(0, middle(s, 0), 400f, 30f, image)
        inside(low)
        assertEquals(30f, low.bottom - low.top, 0.01f)
        s.undo()
        // a tall picture in a wide space, and a wide one in a tall space
        val tall = s.placeImage(0, middle(s, 0), 300f, 100f, signature(40, 160))
        assertEquals(100f, tall.bottom - tall.top, 0.01f)
        assertEquals(25f, tall.right - tall.left, 0.01f)
        s.undo()
        assertFalse(s.canUndo)

        for (bad in listOf(0f, -10f, Float.NaN, Float.POSITIVE_INFINITY)) {
            try {
                s.placeImage(0, middle(s, 0), bad, 50f, image)
                fail("a width of $bad is no width")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            s.placeImage(0, PdfPoint(Float.NaN, 10f), 100f, 50f, image)
            fail("a place must be a place")
        } catch (_: IllegalArgumentException) {
        }
        assertFalse(s.canUndo)
    }

    @Test
    fun aPictureMustBeWhatItSaysItIs() {
        for ((w, h, n) in listOf(Triple(0, 10, 0), Triple(10, 0, 0), Triple(10, 10, 99), Triple(5000, 2, 10000), Triple(3000, 3000, 9_000_000))) {
            try {
                StampImage(w, h, IntArray(n))
                fail("$w x $h with $n pixels is no picture")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun undoTakesThePictureAwayAndTheFileIsAsItWas() {
        val original = fixture("columns.pdf")
        val bytes = original.readBytes()
        val s = open(original)
        val image = signature()
        assertEquals(0, s.undoDepth)
        assertNull(s.lastEditKind)

        // where the picture will be can be asked beforehand, and asking changes nothing
        val planned = s.imageBox(0, PdfPoint(200f, 300f), 150f, 70f, image)
        assertFalse(s.canUndo)
        assertSame(s.originalFile, s.currentFile)
        val first = s.placeImage(0, PdfPoint(200f, 300f), 150f, 70f, image)
        assertEquals(planned, first)
        assertEquals(1, s.undoDepth)
        assertEquals(EditKind.IMAGE_PLACED, s.lastEditKind)
        val withOne = s.currentFile.readBytes()
        val second = s.placeImage(0, PdfPoint(350f, 500f), 150f, 70f, image)
        assertDrawn(s.currentFile, 0, second, count = 2)
        assertEquals(2, s.undoDepth)

        var undone = s.undo()!!
        assertEquals(EditKind.IMAGE_PLACED, undone.kind)
        assertEquals(0, undone.pageIndex)
        assertArrayEquals(withOne, s.currentFile.readBytes())
        assertDrawn(s.currentFile, 0, first)
        assertEquals(1, s.undoDepth)

        // what Undo would take back next is always the edit made last
        s.addHighlight(selectWords(s, 0, "left", "column"))
        assertEquals(2, s.undoDepth)
        assertEquals(EditKind.HIGHLIGHT_ADDED, s.lastEditKind)
        assertEquals(EditKind.HIGHLIGHT_ADDED, s.undo()!!.kind)
        assertEquals(EditKind.IMAGE_PLACED, s.lastEditKind)

        undone = s.undo()!!
        assertEquals(EditKind.IMAGE_PLACED, undone.kind)
        assertArrayEquals(bytes, s.currentFile.readBytes())
        assertSame(s.originalFile, s.currentFile)
        assertEquals(emptyList<String>(), picturesIn(s.currentFile))
        assertNull(s.undo())
        assertEquals(0, s.undoDepth)
        assertNull(s.lastEditKind)

        // and it can be placed again afterwards
        val again = s.placeImage(0, PdfPoint(200f, 300f), 150f, 70f, image)
        assertEquals(quadBox(first), quadBox(again))
        assertDrawn(s.currentFile, 0, again)
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))
        assertTrue(sameBytesPrefix(original, s.currentFile))
    }

    // ---------------------------------------------------------------------------------------------
    // What lies on top of a place on the page
    // ---------------------------------------------------------------------------------------------

    /** A box on an upright page of [height] points, given the way annotations give theirs: from the bottom. */
    private fun shownAt(height: Float, left: Float, bottom: Float, right: Float, top: Float) =
        Quad(left, height - top, right, height - top, right, height - bottom, left, height - bottom)

    private fun annotate(page: PDPage, subtype: String, rect: PDRectangle, more: COSDictionary.() -> Unit = {}): COSDictionary {
        val dict = COSDictionary()
        dict.setItem(COSName.TYPE, COSName.ANNOT)
        dict.setName(COSName.SUBTYPE, subtype)
        dict.setItem(COSName.RECT, rect.cosArray)
        dict.setInt(COSName.F, 4)
        dict.more()
        val list = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray
            ?: COSArray().also { page.cosObject.setItem(COSName.ANNOTS, it) }
        list.add(dict)
        return dict
    }

    private fun look(doc: PDDocument, content: String): COSDictionary = COSDictionary().apply {
        setItem(COSName.N, PDStream(doc).also { s -> s.createOutputStream().use { it.write(content.toByteArray(Charsets.ISO_8859_1)) } })
    }

    private fun numbers(vararg values: Float) = COSArray().apply { values.forEach { add(COSFloat(it)) } }

    @Test
    fun whatAStampOrAFilledInFieldWouldCoverIsReported() {
        // page 1: a filled-in field at 72..292 x 420..442, a stamp at 330..500 x 415..447, a note at 520..540 x 640..660
        // page 2: a link at 72..200 x 700..715 and a hidden stamp at 300..400 x 300..330
        val s = open("form_stamp.pdf")
        val none = emptySet<AnnotationKind>()
        assertEquals(setOf(AnnotationKind.FORM_FIELD), s.annotationKindsOver(0, shownAt(792f, 100f, 400f, 250f, 460f)))
        assertEquals(setOf(AnnotationKind.STAMP), s.annotationKindsOver(0, shownAt(792f, 400f, 400f, 560f, 460f)))
        assertEquals(setOf(AnnotationKind.FORM_FIELD, AnnotationKind.STAMP), s.annotationKindsOver(0, shownAt(792f, 250f, 400f, 400f, 460f)))
        assertEquals(setOf(AnnotationKind.NOTE), s.annotationKindsOver(0, shownAt(792f, 500f, 630f, 600f, 700f)))
        assertEquals("between the field and the stamp", none, s.annotationKindsOver(0, shownAt(792f, 295f, 400f, 327f, 460f)))
        assertEquals("elsewhere on the page", none, s.annotationKindsOver(0, shownAt(792f, 72f, 100f, 300f, 200f)))
        assertEquals("a box that only touches the field", none, s.annotationKindsOver(0, shownAt(792f, 72f, 442f, 292f, 500f)))
        assertEquals("half a point of the field", none, s.annotationKindsOver(0, shownAt(792f, 72f, 441.5f, 292f, 500f)))
        assertEquals("two points of the field", setOf(AnnotationKind.FORM_FIELD), s.annotationKindsOver(0, shownAt(792f, 72f, 440f, 292f, 500f)))
        assertEquals("a link draws nothing", none, s.annotationKindsOver(1, shownAt(792f, 72f, 690f, 200f, 720f)))
        assertEquals("a hidden stamp draws nothing", none, s.annotationKindsOver(1, shownAt(792f, 280f, 280f, 420f, 350f)))
        assertEquals("the whole page", setOf(AnnotationKind.FORM_FIELD, AnnotationKind.STAMP, AnnotationKind.NOTE),
            s.annotationKindsOver(0, shownAt(792f, 0f, 0f, 612f, 792f)))

        // the box a picture was given is the box to ask about
        val box = s.placeImage(0, PdfPoint(415f, 792f - 431f), 150f, 60f, signature())
        assertEquals(setOf(AnnotationKind.STAMP), s.annotationKindsOver(0, box))
        val clear = s.placeImage(0, PdfPoint(300f, 600f), 150f, 60f, signature())
        assertEquals(none, s.annotationKindsOver(0, clear))

        // text markup is drawn like the app draws it everywhere, and does not hide what is under it
        val marked = open("annotated.pdf")
        assertEquals(none, marked.annotationKindsOver(0, shownAt(792f, 0f, 0f, 612f, 792f)))
        try {
            marked.annotationKindsOver(marked.pageCount, shownAt(792f, 0f, 0f, 10f, 10f))
            fail("there is no such page")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun aFormFieldThatDrawsNothingCoversNothing() {
        // one field per row; what each is expected to answer is kept with it
        val rows = ArrayList<Triple<String, Boolean, PDRectangle>>()
        val tx = COSName.getPDFName("Tx")
        val btn = COSName.getPDFName("Btn")
        val yes = COSName.getPDFName("Yes")
        val file = pageWith("BT /F1 12 Tf 72 750 Td (A form) Tj ET", name = "fields.pdf") { doc, page ->
            var y = 720f
            fun field(label: String, draws: Boolean, more: COSDictionary.() -> Unit) {
                val rect = PDRectangle(72f, y, 200f, 20f)
                annotate(page, "Widget", rect, more)
                rows.add(Triple(label, draws, rect))
                y -= 40f
            }
            field("an empty field", false) { setItem(COSName.FT, tx) }
            field("an empty field with an appearance that paints nothing", false) {
                setItem(COSName.FT, tx)
                setItem(COSName.AP, look(doc, "/Tx BMC q BT /F1 11 Tf ET Q EMC"))
            }
            field("an emptied field", false) {
                setItem(COSName.FT, tx)
                setItem(COSName.V, COSString(""))
            }
            field("a field with a background", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.MK, COSDictionary().apply { setItem(COSName.BG, numbers(1f, 1f, 0.8f)) })
            }
            field("a field with a frame", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.MK, COSDictionary().apply { setItem(COSName.BC, numbers(0f)) })
            }
            field("a field whose background and frame are given as none", false) {
                setItem(COSName.FT, tx)
                setItem(COSName.MK, COSDictionary().apply {
                    setItem(COSName.BG, COSArray())
                    setItem(COSName.BC, COSArray())
                })
            }
            field("a filled-in field", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.V, COSString("Jane Example"))
            }
            field("a field whose value is kept by its parent", true) {
                setItem(COSName.PARENT, COSDictionary().apply {
                    setItem(COSName.FT, tx)
                    setItem(COSName.V, COSString("Jane Example"))
                })
            }
            field("a field with an appearance that paints", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.AP, look(doc, "0.9 0.93 1 rg 0 0 200 20 re f"))
            }
            // "Off" as PDF spells the state of a box that is not ticked. (The library's
            // COSName.OFF is "OFF" in capitals, the key for layers that are switched off; this
            // test used it for the box until version 1.2.0, and so did the code it tests.)
            val off = COSName.getPDFName("Off")
            fun box(state: COSName) = COSDictionary().apply {
                setItem(COSName.N, COSDictionary().apply {
                    setItem(off, look(doc, "").getItem(COSName.N))
                    setItem(yes, look(doc, "q 0 g 4 4 12 12 re f Q").getItem(COSName.N))
                })
            }.also { check(state == off || state == yes) }
            field("a box that is not ticked", false) {
                setItem(COSName.FT, btn)
                setItem(COSName.V, off)
                setItem(COSName.AS, off)
                setItem(COSName.AP, box(off))
            }
            field("a box that is ticked", true) {
                setItem(COSName.FT, btn)
                setItem(COSName.V, yes)
                setItem(COSName.AS, yes)
                setItem(COSName.AP, box(yes))
            }
            field("a box whose state is not said", true) {
                setItem(COSName.FT, btn)
                setItem(COSName.AP, box(yes))
            }
            field("a hidden field with a background", false) {
                setItem(COSName.FT, tx)
                setInt(COSName.F, 2)
                setItem(COSName.MK, COSDictionary().apply { setItem(COSName.BG, numbers(1f, 1f, 0.8f)) })
            }
            field("a field with an appearance that cannot be read", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.AP, look(doc, "BT <48656C6C6F"))
            }
            field("a field whose appearance is not a stream", true) {
                setItem(COSName.FT, tx)
                setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, COSString("oops")) })
            }
        }
        val s = open(file)
        assertEquals("every field counts as a form field in the document", setOf(AnnotationKind.FORM_FIELD), s.otherAnnotationKinds())
        for ((label, draws, rect) in rows) {
            val box = shownAt(792f, rect.lowerLeftX - 10f, rect.lowerLeftY - 5f, rect.upperRightX + 10f, rect.upperRightY + 5f)
            assertEquals(label, if (draws) setOf(AnnotationKind.FORM_FIELD) else emptySet(), s.annotationKindsOver(0, box))
        }
    }

    @Test
    fun whatLiesOnTopIsFoundOnTurnedPagesAndInDamagedLists() {
        // a page shown turned a quarter clockwise: what is x on the page runs down the screen
        val turned = pageWith("BT /F1 12 Tf 72 720 Td (Turned) Tj ET", name = "turned.pdf", rotate = 90) { _, page ->
            annotate(page, "Stamp", PDRectangle(100f, 200f, 80f, 60f))
            annotate(page, "Ink", PDRectangle(400f, 500f, 60f, 60f))
            annotate(page, "FreeText", PDRectangle(300f, 100f, 60f, 30f))
            annotate(page, "Caret", PDRectangle(500f, 700f, 20f, 20f))
            annotate(page, "Link", PDRectangle(20f, 20f, 60f, 30f))
        }
        val s = open(turned)
        assertEquals(792f, s.pageSize(0).width, 0.01f)
        fun at(left: Float, top: Float, right: Float, bottom: Float) = Quad(left, top, right, top, right, bottom, left, bottom)
        assertEquals(setOf(AnnotationKind.STAMP), s.annotationKindsOver(0, at(210f, 110f, 250f, 170f)))
        assertEquals("where the stamp would be on an upright page", emptySet<AnnotationKind>(), s.annotationKindsOver(0, at(100f, 532f, 180f, 592f)))
        assertEquals(setOf(AnnotationKind.DRAWING), s.annotationKindsOver(0, at(510f, 410f, 550f, 450f)))
        assertEquals(setOf(AnnotationKind.NOTE), s.annotationKindsOver(0, at(105f, 305f, 125f, 355f)))
        assertEquals(setOf(AnnotationKind.OTHER), s.annotationKindsOver(0, at(700f, 500f, 720f, 520f)))
        assertEquals(emptySet<AnnotationKind>(), s.annotationKindsOver(0, at(20f, 20f, 50f, 80f)))

        // a list of annotations with things in it that are no annotations
        val damaged = pageWith("BT /F1 12 Tf 72 720 Td (Damaged) Tj ET", name = "damaged-list.pdf") { _, page ->
            val list = COSArray()
            list.add(com.tom_roush.pdfbox.cos.COSInteger.get(7))
            list.add(COSDictionary())
            list.add(COSDictionary().apply { setName(COSName.SUBTYPE, "Stamp") })
            list.add(COSDictionary().apply {
                setName(COSName.SUBTYPE, "Stamp")
                setItem(COSName.RECT, numbers(100f, 100f))
            })
            page.cosObject.setItem(COSName.ANNOTS, list)
            annotate(page, "Stamp", PDRectangle(300f, 300f, 100f, 40f))
        }
        val d = open(damaged)
        assertEquals("what has no place covers nothing", emptySet<AnnotationKind>(), d.annotationKindsOver(0, shownAt(792f, 0f, 0f, 250f, 792f)))
        assertEquals(setOf(AnnotationKind.STAMP), d.annotationKindsOver(0, shownAt(792f, 0f, 0f, 612f, 792f)))
        val notAList = pageWith("BT /F1 12 Tf 72 720 Td (Damaged) Tj ET", name = "no-list.pdf") { _, page ->
            page.cosObject.setItem(COSName.ANNOTS, COSString("none"))
        }
        assertEquals(emptySet<AnnotationKind>(), open(notAList).annotationKindsOver(0, shownAt(792f, 0f, 0f, 612f, 792f)))
    }

    @Test
    fun aProtectedDocumentAndAPageThatIsNotThereAreRefused() {
        val locked = open("encrypted_owner.pdf")
        try {
            locked.placeImage(0, PdfPoint(100f, 100f), 100f, 50f, signature())
            fail("a protected document must not be changed")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.NOT_ALLOWED, e.reason)
        }
        assertFalse(locked.canUndo)

        val s = open("basic.pdf")
        for (page in listOf(-1, s.pageCount, 99)) {
            try {
                s.placeImage(page, PdfPoint(100f, 100f), 100f, 50f, signature())
                fail("there is no page $page")
            } catch (e: PdfEditException) {
                assertEquals(PdfEditException.Reason.STALE, e.reason)
            }
        }
        assertFalse(s.canUndo)
    }

    @Test
    fun theVerifierIsToldWhereThePictureIsAndCanRefuseIt() {
        val original = fixture("basic.pdf")
        val bytes = original.readBytes()
        var seen: SaveCheck? = null
        var refuse = false
        val s = open(original, SaveVerifier { candidate, previous, check ->
            seen = check
            if (refuse) throw IllegalStateException("the picture does not show")
            reloadVerifier.verify(candidate, previous, check)
        })
        val image = signature()

        refuse = true
        try {
            s.placeImage(0, PdfPoint(300f, 400f), 180f, 80f, image)
            fail("what the verifier refuses is not kept")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.VERIFICATION_FAILED, e.reason)
        }
        assertFalse(s.canUndo)
        assertArrayEquals(bytes, s.currentFile.readBytes())
        assertEquals(emptyList<String>(), picturesIn(s.currentFile))

        refuse = false
        val box = s.placeImage(0, PdfPoint(300f, 400f), 180f, 80f, image)
        val check = seen!!
        assertEquals(s.pageCount, check.expectedPageCount)
        assertTrue(check.unchanged.isEmpty() && check.copied.isEmpty())
        val change = check.changes.single()
        assertEquals(0, change.pageIndex)
        assertTrue("the page's content changed", change.contentChanged)
        assertEquals(listOf(box), change.area)
        assertEquals(s.pageSize(0), change.pageSize)
        val picture = change.picture
        assertNotNull(picture)
        assertEquals(box, picture!!.box)
        assertSame(image, picture.image)
    }

    @Test
    fun everyKindOfDocumentTakesAPicture() {
        val names = listOf(
            "basic.pdf", "xref_stream.pdf", "incremental.pdf", "linearized.pdf", "lo_letter.pdf", "cairo.pdf",
            "chrome_article.pdf", "scan.pdf", "annotated.pdf", "form_shared.pdf", "form_stamp.pdf", "operators.pdf",
            "form_pages.pdf", "layers.pdf", "signed.pdf", "matplotlib_type3.pdf", "fpdf_unicode.pdf", "justified.pdf",
            "tight.pdf", "extras.pdf", "pool.pdf",
        )
        val image = signature()
        var used = 0
        for (name in names) {
            if (!fixtureExists(name)) continue
            used++
            val original = fixture(name)
            val s = open(original)
            val texts = (0 until s.pageCount).map { s.pageTextContent(it) }
            val marks = (0 until s.pageCount).map { s.markups(it).size }
            val shown = ArrayList<Shown>()
            for (page in listOf(0, s.pageCount - 1).distinct()) {
                val size = s.pageSize(page)
                val box = s.placeImage(page, PdfPoint(size.width * 0.55f, size.height * 0.45f), size.width * 0.3f, size.width * 0.14f, image)
                shown.add(Shown(page, box, image))
            }
            for (it in shown) assertDrawn(s.currentFile, it.page, it.box)
            assertEquals(name, texts, (0 until s.pageCount).map { s.pageTextContent(it) })
            assertEquals(name, marks, (0 until s.pageCount).map { s.markups(it).size })
            assertTrue(name, sameBytesPrefix(original, s.currentFile))
            // the engine reads its own file again, and a later session does too
            val again = reopen(s.currentFile)
            assertEquals(name, texts, (0 until again.pageCount).map { again.pageTextContent(it) })
            publish(
                "signed-${name.removeSuffix(".pdf")}", s.currentFile, pages = s.pageCount, untouchedPrefixOf = original,
                changedAreas = shown.map { area(it.page, it.box) }, pictures = shown,
                unchangedPages = (0 until s.pageCount).filter { p -> shown.none { it.page == p } }.take(3),
            )
        }
        assertTrue("fixtures are there", used >= 10)
    }

    @Test
    fun textOnASignedPageCanStillBeEditedHighlightedAndSignedAgain() {
        val original = fixture("basic.pdf")
        val s = open(original)
        val image = signature()
        val first = s.placeImage(0, PdfPoint(420f, 700f), 150f, 70f, image)

        // Replace a paragraph in the room it has: the whole content of the page is rewritten,
        // picture included. (With what is below it moving, the picture would move as well –
        // see FlowOverflowTest.aSignatureGoesDownWithTheTextAndOnToTheNextPage.)
        val paragraph = paragraphWith(s, 0, s.wordBoxes(0).first().first)
        val old = paragraph.text
        val result = s.replaceParagraph(paragraph, "This paragraph was replaced on a page that had been signed.", reflow = false)
        assertTrue(result.changed)
        assertTrue(s.pageTextContent(0).contains("replaced on a page that had been signed"))
        assertFalse(s.pageTextContent(0).contains(old))
        assertEquals("the picture is still drawn, once", 1, drawnOn(s.currentFile, 0).count { it.name.startsWith("LSPIm") })

        // highlight something, and sign again: what the paragraph edit left is closed as well
        s.addHighlight(selectWords(s, 0, "replaced", "had"))
        val second = s.placeImage(0, PdfPoint(150f, 720f), 120f, 60f, image)
        assertDrawn(s.currentFile, 0, second, count = 2)
        assertEquals(1, s.markups(0).size)
        assertEquals(listOf("240x90+mask"), picturesIn(s.currentFile))
        assertTrue(s.pageTextContent(0).contains("replaced on a page that had been signed"))

        // A copy to hand on is written from scratch now (text was replaced). It holds both
        // pictures and not the old wording.
        assertTrue(s.holdsRemovedContent)
        val copy = File(tmp.newFolder(), "copy.pdf")
        val exported = s.exportTo(copy)
        assertFalse(exported.exactCopy)
        assertEquals(2, drawnOn(copy, 0).count { it.name.startsWith("LSPIm") })
        assertEquals(listOf("240x90+mask"), picturesIn(copy))
        publish(
            "copy-of-signed-and-edited", copy, pages = s.pageCount, comparedWith = s.currentFile,
            samePages = (0 until s.pageCount).associateWith { it }, singleRevision = true,
        )

        // everything can be taken back, one step at a time, to the file as it was
        repeat(4) { assertNotNull(s.undo()) }
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
        assertEquals(quadBox(first), quadBox(s.placeImage(0, PdfPoint(420f, 700f), 150f, 70f, image)))
    }

    @Test
    fun aSignedDocumentIsHandedOnAsItIsAndItsPagesKeepThePicture() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        val image = signature()
        val box = s.placeImage(2, middle(s, 2), 150f, 70f, image)

        // nothing was taken out, so the whole document is the file itself
        val whole = File(tmp.newFolder(), "whole.pdf")
        assertTrue(s.exportTo(whole).exactCopy)
        assertArrayEquals(s.currentFile.readBytes(), whole.readBytes())

        // the signed page on its own, written from scratch
        val one = File(tmp.newFolder(), "one.pdf")
        assertFalse(s.exportTo(one, 2..2).exactCopy)
        assertDrawn(one, 0, box)
        assertEquals(listOf("240x90+mask"), picturesIn(one))
        publish("signed-page-alone", one, pages = 1, comparedWith = s.currentFile, samePages = mapOf(0 to 2), singleRevision = true)

        // a page without the picture does not carry it along
        val other = File(tmp.newFolder(), "other.pdf")
        s.exportTo(other, 0..1)
        assertEquals(emptyList<String>(), picturesIn(other))

        // the signed page goes into another document with its picture
        val receiver = open("basic.pdf")
        val before = receiver.pageCount
        assertEquals(1, receiver.insertPages(0, one))
        assertEquals(before + 1, receiver.pageCount)
        assertDrawn(receiver.currentFile, 1, box)

        // deleting the signed page and taking that back
        s.deletePage(2)
        assertEquals(0, (0 until s.pageCount).sumOf { p -> drawnOn(s.currentFile, p).count { it.name.startsWith("LSPIm") } })
        s.undo()
        assertDrawn(s.currentFile, 2, box)
    }
}
