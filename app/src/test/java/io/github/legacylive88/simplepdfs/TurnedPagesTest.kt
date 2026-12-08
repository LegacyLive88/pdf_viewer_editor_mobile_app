package io.github.legacylive88.simplepdfs

import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.PageFrame
import io.github.legacylive88.simplepdfs.pdfcore.PageFrames
import io.github.legacylive88.simplepdfs.render.TurnedPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * What the app tells a renderer that forgets how a page is turned and where it begins
 * (Android 7, see [TurnedPages]).
 *
 * The renderer itself is not here; its defect is, as arithmetic: it puts a point (x, y) of a
 * page's own coordinates at (x, H − y), H being the height of the page as displayed, and
 * applies the transform it was handed to that. Told what the app tells it, it must put every
 * point where the engine says the point is displayed. That the real renderer behaves like
 * this arithmetic, and draws pages right once told, is measured on the device
 * (`ViewerDeviceTest.everyPageIsDrawnAsThePlatformDrawsAWholePage`).
 */
@RunWith(RobolectricTestRunner::class)
class TurnedPagesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun fixture(name: String): File {
        val f = File(tmp.newFolder(), name)
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        return f
    }

    /** Where the forgetful renderer draws a point of the page, handed [transform]. */
    private fun forgetful(frame: PageFrame, transform: android.graphics.Matrix, x: Float, y: Float): FloatArray =
        floatArrayOf(x, frame.height - y).also { transform.mapPoints(it) }

    @Test
    fun aPageDisplayedAsItIsWrittenNeedsNothing() {
        assertNull(TurnedPages.correction(PageFrame(1f, 0f, 0f, -1f, 0f, 792f, 612f, 792f)))
        // and the transform handed over is what it always was: so many pixels per point, and a shift
        val transform = TurnedPages.transform(null, 2f, 30f, 50f)
        val point = floatArrayOf(100f, 200f).also { transform.mapPoints(it) }
        assertEquals(170f, point[0], 0f)
        assertEquals(350f, point[1], 0f)
    }

    @Test
    fun toldTheRendererPutsEveryPointOfATurnedOrCutPageWhereItIsDisplayed() {
        var corrected = 0
        for (name in listOf("rotated.pdf", "a4_turned.pdf", "page_tree.pdf", "basic.pdf")) {
            val file = fixture(name)
            PageFrames.open(file, file.parentFile!!).use { frames ->
                PDDocument.load(file).use { doc ->
                    for (page in 0 until frames.pageCount) {
                        val frame = frames.frame(page)!!
                        val correction = TurnedPages.correction(frame)
                        assertEquals("$name page ${page + 1}: only a plain page needs nothing", frame.isPlain, correction == null)
                        if (correction != null) corrected++
                        val box = doc.getPage(page).mediaBox
                        // as the app asks for a page in a list, and for a part of one zoomed in
                        for ((scale, offsetX, offsetY) in listOf(Triple(1f, 0f, 0f), Triple(0.657f, 0f, 0f), Triple(8f, 1234.5f, 678.25f))) {
                            val transform = TurnedPages.transform(correction, scale, offsetX, offsetY)
                            // the corners of the paper, and points all over it and beyond
                            for (i in 0..4) for (j in 0..4) {
                                val x = box.lowerLeftX + box.width * (i - 0.5f) / 3f
                                val y = box.lowerLeftY + box.height * (j - 0.5f) / 3f
                                val drawn = forgetful(frame, transform, x, y)
                                val where = "$name page ${page + 1} at $scale: ($x, $y)"
                                assertEquals("$where x", frame.displayX(x, y) * scale - offsetX, drawn[0], 0.01f)
                                assertEquals("$where y", frame.displayY(x, y) * scale - offsetY, drawn[1], 0.01f)
                            }
                        }
                    }
                }
            }
        }
        // quarter turns of every kind, crop boxes, and boxes that begin away from the origin
        assertTrue("pages that need telling: $corrected", corrected >= 12)
    }

    @Test
    fun withoutBeingToldThatRendererDrawsATurnedPageElsewhere() {
        // The defect itself, so that the test above is known to test something: page 2 of
        // rotated.pdf is shown turned by a quarter, and a point at the bottom left of its
        // paper belongs top left on the display.
        val file = fixture("rotated.pdf")
        PageFrames.open(file, file.parentFile!!).use { frames ->
            val frame = frames.frame(1)!!
            assertEquals(792f, frame.width, 0f)
            assertEquals(612f, frame.height, 0f)
            assertEquals("20 from the left", 20f, frame.displayX(10f, 20f), 0f)
            assertEquals("and 10 from the top", 10f, frame.displayY(10f, 20f), 0f)
            val left = forgetful(frame, TurnedPages.transform(null, 1f, 0f, 0f), 10f, 20f)
            assertEquals(10f, left[0], 0f)
            assertEquals("left to itself: near the bottom", 592f, left[1], 0f)
        }
    }

    @Test
    fun theProbeIsAStrictlyWellFormedPdfOfOneTurnedPageThatBeginsAwayFromTheOrigin() {
        val bytes = TurnedPages.document()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("%PDF-1.4\n"))
        assertTrue(text.endsWith("%%EOF\n"))
        // the cross-reference table points exactly at every object and at itself
        val xref = Regex("startxref\n(\\d+)\n%%EOF\n$").find(text)!!.groupValues[1].toInt()
        assertTrue(text.startsWith("xref\n0 5\n0000000000 65535 f \n", xref))
        val entries = text.substring(xref).lines().drop(3).take(4)
        for ((i, entry) in entries.withIndex()) {
            assertEquals("each entry is 20 bytes long", 19, entry.length) // plus the line feed
            assertTrue("object ${i + 1}", text.startsWith("${i + 1} 0 obj\n", entry.take(10).toInt()))
        }
        assertTrue(text.contains("trailer\n<< /Size 5 /Root 1 0 R >>"))
        for (m in Regex("/Length (\\d+) >>\nstream\n").findAll(text)) {
            val start = m.range.last + 1
            assertTrue(text.startsWith("\nendstream", start + m.groupValues[1].toInt()))
        }
        PDDocument.load(bytes).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val page = doc.getPage(0)
            assertEquals(90, page.rotation)
            assertEquals(listOf(10f, 10f, 50f, 30f), page.mediaBox.let { listOf(it.lowerLeftX, it.lowerLeftY, it.upperRightX, it.upperRightY) })
            assertEquals("0 g 10 10 10 10 re f", String(page.contents.use { it.readBytes() }, Charsets.ISO_8859_1))
        }
        // keep a copy for the independent check (tools/cross_validate.py)
        File("build/probe").mkdirs()
        File("build/probe/turned-page-probe.pdf").writeBytes(bytes)
    }

    @Test
    fun theProbeLooksForItsSquareWhereTheEngineAndTheDefectPutIt() {
        // What the probe takes for granted about its own page is what the engine reads from it.
        val file = File(tmp.newFolder(), "probe.pdf").apply { writeBytes(TurnedPages.document()) }
        val frame = PageFrames.open(file, file.parentFile!!).use { it.frame(0) }
        assertNotNull(frame)
        val assumed = TurnedPages.PROBE_FRAME
        assertEquals(
            listOf(assumed.a, assumed.b, assumed.c, assumed.d, assumed.e, assumed.f, assumed.width, assumed.height),
            listOf(frame!!.a, frame.b, frame.c, frame.d, frame.e, frame.f, frame.width, frame.height),
        )
        assertEquals(20f, frame.width, 0f)
        assertEquals(40f, frame.height, 0f)
        // The square covers (10..20, 10..20) of the page's own coordinates. Displayed, that is
        // the top left corner, where the probe looks for it at (5, 5) …
        assertEquals(5f, frame.displayX(15f, 15f), 0f)
        assertEquals(5f, frame.displayY(15f, 15f), 0f)
        // … a renderer that forgets the frame draws it around (15, 25), the probe's other spot …
        val left = forgetful(frame, TurnedPages.transform(null, 1f, 0f, 0f), 15f, 15f)
        assertEquals(15f, left[0], 0f)
        assertEquals(25f, left[1], 0f)
        // … and, told, back where it belongs. Neither spot is inside the other square.
        val told = forgetful(frame, TurnedPages.transform(TurnedPages.correction(frame), 1f, 0f, 0f), 15f, 15f)
        assertEquals(5f, told[0], 0.001f)
        assertEquals(5f, told[1], 0.001f)
    }
}
