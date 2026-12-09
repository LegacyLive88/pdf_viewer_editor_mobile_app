package io.github.legacylive88.simplepdfs

import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.render.PageFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Where a renderer puts a page that does not measure whole points: the arithmetic
 * ([PageFit.scale]), the reading of the probe's picture ([PageFit.judge]) and the probe
 * document itself. What the renderer of a real device does with the probe is tested on
 * devices.
 */
@RunWith(RobolectricTestRunner::class)
class PageFitTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aFittedPageIsScaledByWhatWasCutOffItsSizeAndATrueOneNotAtAll() {
        // A4: 595.276 x 841.89 points, reported as 595 x 841
        val fitted = PageFit.scale(595f, 841f, 595.276f, 841.89f, fitted = true)
        assertEquals(595f / 595.276f, fitted.across, 1e-6f)
        assertEquals(841f / 841.89f, fitted.down, 1e-6f)
        assertTrue("the two directions differ", fitted.across != fitted.down)
        // near the far corner that is most of a point
        assertEquals(0.89f, 841.89f - 841.89f * fitted.down, 0.01f)

        val trueToSize = PageFit.scale(595f, 841f, 595.276f, 841.89f, fitted = false)
        assertEquals(1f, trueToSize.across, 0f)
        assertEquals(1f, trueToSize.down, 0f)

        // a page of whole points is the same either way
        for (how in listOf(true, false)) {
            val letter = PageFit.scale(612f, 792f, 612f, 792f, how)
            assertEquals(1f, letter.across, 0f)
            assertEquals(1f, letter.down, 0f)
        }
    }

    @Test
    fun aPageCountedInAnotherUnitIsScaledByThatUnitEitherWay() {
        // a page with a unit of its own: every point of it is two for the renderer
        val fitted = PageFit.scale(1224f, 1584f, 612f, 792f, fitted = true)
        assertEquals(2f, fitted.across, 0f)
        assertEquals(2f, fitted.down, 0f)
        val trueToSize = PageFit.scale(1224f, 1584f, 612f, 792f, fitted = false)
        assertEquals(2f, trueToSize.across, 0f)
        assertEquals(2f, trueToSize.down, 0f)
        // and with a fraction on top of it, the unit is what counts for a true-to-size renderer
        val both = PageFit.scale(1190f, 1683f, 595.276f, 841.89f, fitted = false)
        assertEquals(1190f / 595.276f, both.across, 1e-6f)
        assertEquals("one unit for both directions", both.across, both.down, 0f)
    }

    @Test
    fun sizesThatMakeNoSenseScaleNothing() {
        for (sizes in listOf(floatArrayOf(0f, 841f, 595f, 841f), floatArrayOf(595f, 841f, 0f, 841f), floatArrayOf(595f, Float.NaN, 595f, 841f), floatArrayOf(595f, 841f, 595f, -1f))) {
            for (how in listOf(true, false)) {
                val k = PageFit.scale(sizes[0], sizes[1], sizes[2], sizes[3], how)
                assertEquals(1f, k.across, 0f)
                assertEquals(1f, k.down, 0f)
            }
        }
    }

    /**
     * The probe page as a renderer draws it: 20.8 points wide and high, a black square from
     * 4 to 16 points across and from 4.8 to 16.8 down, with [across] and [down] pixels for
     * each point.
     */
    private fun probe(across: Float, down: Float, soft: Boolean = false): Pair<IntArray, Int> {
        val side = ((PageFit.SIDE + 2f) * PageFit.PIXELS).toInt()
        val sheet = Sheet.part(side, side, across, down, 0f, 0f)
        if (soft) {
            sheet.block(4f, PageFit.SIDE - 16f, 16f, PageFit.SIDE - 4f)
        } else {
            for (y in 0 until side) for (x in 0 until side) {
                val px = sheet.pointX(x)
                val py = sheet.pointY(y)
                if (px >= 4f && px < 16f && py >= PageFit.SIDE - 16f && py < PageFit.SIDE - 4f) sheet.put(x, y, 0)
            }
        }
        return Pair(sheet.pixels(), side)
    }

    @Test
    fun thePictureOfTheProbeTellsTheTwoWaysOfDrawingApart() {
        val pixels = PageFit.PIXELS
        // the renderer reports the page as 20 x 20 points
        val squeezed = pixels * 20f / PageFit.SIDE
        for (soft in listOf(false, true)) {
            val fitted = probe(squeezed, squeezed, soft)
            assertEquals("fitted (soft edges: $soft)", true, PageFit.judge(fitted.first, fitted.second, 20f, 20f))
            val trueToSize = probe(pixels, pixels, soft)
            assertEquals("true to size (soft edges: $soft)", false, PageFit.judge(trueToSize.first, trueToSize.second, 20f, 20f))
        }
    }

    @Test
    fun aPictureThatFitsNeitherWayOrBothIsNotTakenForEither() {
        val pixels = PageFit.PIXELS
        val squeezed = pixels * 20f / PageFit.SIDE
        // nothing was drawn
        val blank = IntArray(182 * 182) { 0xFFFFFFFF.toInt() }
        assertNull(PageFit.judge(blank, 182, 20f, 20f))
        // drawn at another size altogether
        val large = probe(pixels * 1.3f, pixels * 1.3f)
        assertNull(PageFit.judge(large.first, large.second, 20f, 20f))
        // fitted across and true to size down: no renderer that is known does that
        val mixed = probe(squeezed, pixels)
        assertNull(PageFit.judge(mixed.first, mixed.second, 20f, 20f))
        // a renderer that reports the page as large as it is leaves nothing to tell apart
        val exact = probe(pixels, pixels)
        assertNull(PageFit.judge(exact.first, exact.second, PageFit.SIDE, PageFit.SIDE))
        // a picture too small to hold the square
        assertNull(PageFit.judge(IntArray(16) { 0 }, 4, 20f, 20f))
    }

    @Test
    fun theProbeDocumentIsAPdfWithTheSquareWhereTheJudgeExpectsIt() {
        val file = File(tmp.newFolder(), "probe.pdf")
        file.writeBytes(PageFit.document())
        PDDocument.load(file).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val page = doc.getPage(0)
            assertEquals(PageFit.SIDE, page.mediaBox.width, 0.001f)
            assertEquals(PageFit.SIDE, page.mediaBox.height, 0.001f)
            assertTrue("its size is no whole number of points", page.mediaBox.width != page.mediaBox.width.toInt().toFloat())
            // read by something that is not the app, as the page is displayed
            val square = DrawnShapes.of(page).single()
            assertTrue(square.filled)
            assertEquals(0, square.colour)
            assertEquals(4f, square.left, 0.001f)
            assertEquals(PageFit.RIGHT, square.right, 0.001f)
            assertEquals(PageFit.BOTTOM, square.bottom, 0.001f)
            assertEquals(PageFit.SIDE - 16f, square.top, 0.001f)
        }
    }

    @Test
    fun whereTheRendererCannotBeTriedItIsTakenToFit() {
        // No renderer here to draw the probe: the measurement fails, and the answer is the
        // one that holds for the renderers of the last years. It does not change after that.
        val first = PageFit.drawsFitted(tmp.newFolder())
        assertTrue(first || PageFit.lastMeasured == false)
        assertEquals(first, PageFit.drawsFitted(tmp.newFolder()))
        assertFalse("the probe's file is not left behind", tmp.root.walkTopDown().any { it.isFile && it.name.startsWith("probe") })
    }
}
