package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.Graphic
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What a page draws besides text – lines, shapes, pictures, shadings – is read with the text:
 * where each thing is on the page, and which operator of the content draws it. Moving the
 * text below an edited paragraph depends on it: the line under a heading, the picture above
 * a caption and the rules of a table have to move with their text.
 */
@RunWith(RobolectricTestRunner::class)
class GraphicsTest : PdfTestBase() {

    private fun read(name: String, page: Int): PageText {
        // the library reads its font tables through the app, which a session sets up
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(fixture(name)).use { PageText.extract(it.getPage(page), page, 0) }
    }

    private fun describe(list: List<Graphic>): String = list.joinToString("\n") {
        "kind ${it.kind} ctx ${it.ctx} op ${it.firstOp}..${it.op} box ${it.left},${it.top} – ${it.right},${it.bottom} slanted ${it.slanted?.toList()}"
    }

    private fun assertBox(what: String, g: Graphic, left: Float, top: Float, right: Float, bottom: Float, tolerance: Float = 0.05f) {
        val got = "$what is at ${g.left},${g.top} – ${g.right},${g.bottom}"
        assertEquals(got, left, g.left, tolerance)
        assertEquals(got, top, g.top, tolerance)
        assertEquals(got, right, g.right, tolerance)
        assertEquals(got, bottom, g.bottom, tolerance)
    }

    @Test
    fun theLinesAndShapesOfATableAreReadWhereTheyAreDrawn() {
        val pt = read("flow_table.pdf", 0)
        val g = pt.graphics
        assertEquals(describe(g), 15, g.size)
        assertTrue(g.all { it.kind == Graphic.PATH && it.ctx == 0 })
        // the tinted band behind the head of the table: filled, so exactly as large as written
        assertBox("the band", g[0], 72f, 152f, 523f, 172f)
        // five lines under the rows, half a point wide: a quarter of a point to either side
        val rules = g.subList(1, 6)
        val under = floatArrayOf(648f, 613f, 591f, 569f, 547f)
        for (i in 0 until 5) assertBox("rule $i", rules[i], 71.75f, 842f - under[i] - 0.25f, 523.25f, 842f - under[i] + 0.25f)
        // five lines down the whole height of the table
        val down = floatArrayOf(72f, 330f, 400f, 470f, 523f)
        for (i in 0 until 5) assertBox("line down $i", g[6 + i], down[i] - 0.25f, 151.75f, down[i] + 0.25f, 295.25f)
        // the panel is filled and outlined: the outline adds half its width
        assertBox("the panel", g[12], 72f - 0.375f, 363f - 0.375f, 523f + 0.375f, 421f + 0.375f)
        assertBox("the box to tick", g[13], 72f - 0.4f, 441.5f - 0.4f, 83f + 0.4f, 452.5f + 0.4f)
        assertBox("the line to sign on", g[14], 71.75f, 500.75f, 250.25f, 501.25f)
        // everything here runs along or across the page
        assertTrue(g.all { it.slanted == null })
        assertTrue(g[8].straightAt(200f))
        // each is known by the operator that paints it and the first one that builds it
        assertTrue(describe(g), g.all { it.op > it.firstOp })
        assertEquals("a line is built by two operators and painted by a third", 2, g[14].op - g[14].firstOp)
        assertEquals("a rectangle by one", 1, g[13].op - g[13].firstOp)
        assertNull(pt.immovable)
        assertTrue(pt.flows.isEmpty())
    }

    @Test
    fun whatIsDrawnIsOrderedWithTheTextAroundIt() {
        val pt = read("flow_table.pdf", 0)
        val band = pt.graphics[0]
        val description = pt.glyphs.first { it.text == "D" && it.size > 10.5f && it.oy > 160f && it.oy < 172f }
        val invoice = pt.glyphs.first { it.text == "I" }
        assertTrue("the title is written before the band is drawn", invoice.streamIndex < band.streamIndex)
        assertTrue("the band is drawn before the words on it", band.streamIndex < description.streamIndex)
        // no two things share a place in the order
        val all = pt.glyphs.map { it.streamIndex } + pt.graphics.map { it.streamIndex }
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun aPictureIsReadWithItsFrameAndTheLinesAroundIt() {
        val pt = read("flow.pdf", 0)
        val g = pt.graphics
        assertEquals(describe(g), 4, g.size)
        // the line under the running head
        assertBox("the head rule", g[0], 71.75f, 43.75f, 523.25f, 44.25f)
        val picture = g[1]
        assertEquals(Graphic.IMAGE, picture.kind)
        assertEquals(120f, picture.right - picture.left, 0.01f)
        assertEquals(60f, picture.bottom - picture.top, 0.01f)
        assertEquals(72f, picture.left, 0.01f)
        assertEquals("a picture is one operator", picture.op, picture.firstOp)
        val frame = g[2]
        assertEquals(Graphic.PATH, frame.kind)
        assertTrue("the frame is around the picture", frame.left < picture.left && frame.top < picture.top &&
            frame.right > picture.right && frame.bottom > picture.bottom)
        // the line under "Membership" is just below that word's baseline
        val heading = pt.glyphs.first { it.text == "M" && it.size > 11.5f && it.size < 12.5f }
        assertEquals(heading.oy + 2.5f, (g[3].top + g[3].bottom) / 2f, 0.05f)
    }

    @Test
    fun aFormIsReadEveryTimeItIsDrawnAndInItsOwnContent() {
        val pt = read("flow_odd.pdf", 0)
        val inForms = pt.graphics.filter { it.ctx != 0 }
        assertEquals(describe(pt.graphics), 4, inForms.size)
        val first = inForms.filter { it.ctx == inForms[0].ctx }
        val second = inForms.filter { it.ctx != inForms[0].ctx }
        assertEquals(2, first.size)
        assertEquals(2, second.size)
        // the same two things, 231 points further right the second time
        for (i in 0 until 2) {
            assertEquals(first[i].op, second[i].op)
            assertEquals(first[i].left + 231f, second[i].left, 0.01f)
            assertEquals(first[i].top, second[i].top, 0.01f)
            assertEquals(first[i].bottom, second[i].bottom, 0.01f)
        }
        // the tinted ground of the stamp is 220 by 34 points, upright although the page is written upside down
        assertEquals(220f, first[0].right - first[0].left, 0.01f)
        assertEquals(34f, first[0].bottom - first[0].top, 0.01f)
        assertEquals(72f, first[0].left, 0.01f)
        // both forms are known as drawn from the page, by the operators that draw them
        val contexts = pt.contexts.filter { it.id != 0 }
        assertEquals(2, contexts.size)
        assertTrue(contexts.all { it.parent == 0 && it.layer == 0 })
        assertTrue(contexts[0].parentOp < contexts[1].parentOp)
    }

    @Test
    fun aPictureInTheContentAndAShadingAreRead() {
        val pt = read("flow_odd.pdf", 0)
        val inline = pt.graphics.single { it.kind == Graphic.INLINE_IMAGE }
        assertEquals(36f, inline.right - inline.left, 0.01f)
        assertEquals(36f, inline.bottom - inline.top, 0.01f)
        assertEquals(72f, inline.left, 0.01f)
        // a shading fills what it is clipped to: the strip of 120 by 36 points beside the picture
        val shading = pt.graphics.single { it.kind == Graphic.SHADING }
        assertBox("the shading", shading, 130f, inline.top, 250f, inline.bottom, 0.01f)
        // the clipping rectangle around a paragraph is no drawing of its own
        assertEquals(describe(pt.graphics), 6, pt.graphics.size)
        assertNull(pt.immovable)
    }

    @Test
    fun onATurnedPageThingsAreReadAsTheyAreDisplayed() {
        val pt = read("flow_odd.pdf", 1)
        val rule = pt.graphics.single()
        // written as a line up the sheet, displayed as a line across the page
        assertBox("the rule", rule, 71.75f, 195.75f, 692.25f, 196.25f)
        assertTrue(rule.straightAt(196f))
    }

    @Test
    fun curvesAndSlantedLinesAreKnownByTheHeightsTheyCover() {
        // page 1 of boxes.pdf has a box with rounded corners, a cross in a box and circles
        val pt = read("boxes.pdf", 0)
        val paths = pt.graphics.filter { it.kind == Graphic.PATH }
        val rounded = paths.filter { p -> p.slanted != null && p.slanted!!.size == 4 && p.right - p.left in 9f..16f && p.bottom - p.top in 9f..16f }
        assertTrue("a box with rounded corners is straight between its corners:\n" + describe(paths), rounded.any { p ->
            val middle = (p.top + p.bottom) / 2f
            p.straightAt(middle) && !p.straightAt(p.top + 0.5f) && !p.straightAt(p.bottom - 0.5f)
        })
        val round = paths.filter { p -> p.slanted != null && p.slanted!!.size == 2 }
        assertTrue("a circle or a cross is straight nowhere", round.any { p -> !p.straightAt((p.top + p.bottom) / 2f) })
        // a plain rectangle is straight everywhere, and nothing is straight outside a path's kind
        assertTrue(paths.any { it.slanted == null && it.straightAt((it.top + it.bottom) / 2f) })
    }

    @Test
    fun whatLiesOutsideThePageOrItsClipIsNotCountedAsSeen() {
        // form_shared.pdf draws a form through a box that cuts part of it off
        val pt = read("flow_odd.pdf", 0)
        val w = pt.geom.displayWidth.toFloat()
        val h = pt.geom.displayHeight.toFloat()
        for (g in pt.graphics) {
            assertTrue(g.left >= 0f && g.top >= 0f && g.right <= w && g.bottom <= h)
            assertTrue(g.left <= g.right && g.top <= g.bottom)
        }
        // the scan is one picture as large as the page
        val scan = read("boxes.pdf", 2)
        val picture = scan.graphics.single { it.kind == Graphic.IMAGE }
        assertBox("the scan", picture, 0f, 0f, scan.geom.displayWidth.toFloat(), scan.geom.displayHeight.toFloat(), 0.5f)
    }

    @Test
    fun textThatIsAlsoAClippingPathMakesAPageImmovable() {
        val pt = read("flow_odd.pdf", 2)
        assertNotNull(pt.immovable)
        assertFalse(pt.graphics.isEmpty())
        assertNull(read("flow_odd.pdf", 1).immovable)
        assertNull(read("basic.pdf", 0).immovable)
    }
}
