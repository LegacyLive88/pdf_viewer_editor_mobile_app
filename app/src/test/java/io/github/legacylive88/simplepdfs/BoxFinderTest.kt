package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.render.BoxFinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * What the app takes for a box to tick when it looks at the picture of a page.
 *
 * The first half looks at pictures PDFium made of `boxes.pdf` (see `tools/render_boxes.py`):
 * the engine Android's renderer is built on, drawing the document the device tests use. The
 * second half draws its own pictures, to go through sizes, lines, colours and slopes one by
 * one. Places are in points of the page as it is displayed, from its top left corner.
 */
class BoxFinderTest {

    private val page1 by lazy { PagePicture.load("boxes-page1") }
    private val none by lazy { PagePicture.load("boxes-none") }
    private val corner by lazy { PagePicture.load("boxes-corner") }
    private val turned by lazy { PagePicture.load("boxes-turned") }
    private val scan by lazy { PagePicture.load("boxes-scan") }

    /** The page is A4; the fixture gives places from the bottom of the page, as PDF does. */
    private fun fromTop(y: Float) = 841.89f - y

    /**
     * @param give how far each side may be from where it is expected, in points
     * @param within what is reported must not reach into the box's lines at all (it is the
     *   area a patch covers when the box is cleared)
     */
    private fun assertInside(
        what: String, box: PagePicture.Box?, left: Float, top: Float, right: Float, bottom: Float,
        give: Float = 0.3f, within: Boolean = true,
    ) {
        assertNotNull("$what was not found", box)
        box!!
        assertTrue(
            "$what: expected the inside ($left, $top – $right, $bottom), found $box",
            abs(box.left - left) <= give && abs(box.top - top) <= give && abs(box.right - right) <= give && abs(box.bottom - bottom) <= give,
        )
        if (within) {
            assertTrue("$what: $box reaches into its own lines", box.left >= left && box.top >= top && box.right <= right && box.bottom <= bottom)
        }
    }

    /** The inside of a square box whose outline of the given line width has its lower left corner at ([x], [y]) from the bottom. */
    private fun PagePicture.squareAt(x: Float, y: Float, side: Float, line: Float, what: String, give: Float = 0.3f): PagePicture.Box {
        val top = fromTop(y + side)
        val box = boxAt(x + side / 2, top + side / 2)
        assertInside(what, box, x + line / 2, top + line / 2, x + side - line / 2, top + side - line / 2, give)
        return box!!
    }

    // ---------------------------------------------------------------------------------------------
    // Pictures PDFium made of the fixture
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aBoxOfFourLinesIsFoundWithItsInsideToAFractionOfAPoint() {
        val box = page1.squareAt(72f, 738f, 12f, 0.8f, "the plain box")
        assertFalse("an empty box is not marked", box.marked)
        assertEquals("its paper is white", 0xFFFFFF, box.paper)
    }

    @Test
    fun aBoxOfFourThinBarsIsFound() {
        // bars of 0.6 inside a square of 10: the inside is what they leave free
        val top = fromTop(712f)
        val box = page1.boxAt(77f, top + 5f)
        assertInside("the box of four bars", box, 72.6f, top + 0.6f, 81.4f, top + 9.4f)
        assertFalse(box!!.marked)
    }

    @Test
    fun aBoxTheSenderTickedOrCrossedLooksMarked() {
        assertTrue("a tick is a mark", page1.squareAt(72f, 666f, 12f, 0.8f, "the ticked box").marked)
        assertTrue("a cross is a mark", page1.squareAt(72f, 630f, 12f, 0.8f, "the crossed box").marked)
    }

    @Test
    fun aBoxThatIsACharacterOfASymbolFontIsFound() {
        // where exactly its lines are is the font's business: it is somewhere above its baseline
        val box = page1.boxAt(77.5f, fromTop(595f) - 5f, reach = 4f)
        assertNotNull("the box character was not found", box)
        box!!
        assertTrue("it is about as large as the character: $box", box.right - box.left in 6f..12f && box.bottom - box.top in 6f..12f)
        assertTrue("it is where the character is: $box", box.left in 70f..76f && box.bottom in fromTop(599f)..fromTop(591f))
        assertFalse("and it is empty", box.marked)
    }

    @Test
    fun aBoxWithRoundedCornersIsFoundAndItsCornersAreNotAMark() {
        val top = fromTop(571f)
        val box = page1.boxAt(78f, top + 7f)
        assertInside("the rounded box", box, 71.4f, top + 0.4f, 84.6f, top + 13.6f)
        assertFalse("rounded corners are no mark", box!!.marked)
    }

    @Test
    fun aBoxDrawnFaintlyIsFound() {
        assertFalse(page1.squareAt(72f, 522f, 12f, 0.5f, "the faint box").marked)
    }

    @Test
    fun aWhiteBoxOnATintedBandHasWhitePaperNotTheColourAroundIt() {
        val box = page1.squareAt(72f, 486f, 12f, 0.8f, "the box on the band")
        assertFalse(box.marked)
        assertEquals("the patch that clears it has to be white", 0xFFFFFF, box.paper)
        // (and the band around it is not white, or this would say nothing)
        assertTrue(page1.colourAt(66f, fromTop(492f)) != 0xFFFFFF)
    }

    @Test
    fun everyCellOfATableIsABoxOfItsOwn() {
        val top = fromTop(450f)
        for ((i, name) in listOf("first", "second", "third").withIndex()) {
            val left = 72f + 18f * i
            val box = page1.boxAt(left + 9f, top + 9f)
            assertInside("the $name cell", box, left + 0.3f, top + 0.3f, left + 17.7f, top + 17.7f)
            assertFalse(box!!.marked)
        }
        // a tap on the line between two cells means the nearer one
        val nearSecond = page1.boxAt(90.4f, top + 9f, reach = 3f)
        assertInside("the cell next to the line", nearSecond, 90.3f, top + 0.3f, 107.7f, top + 17.7f)
    }

    @Test
    fun thingsThatAreNoBoxesAreNotTakenForOne() {
        // a letter O, a solid square, a circle and a field to write a line into
        assertNull("the letter O", none.boxAt(81f, fromTop(392.5f), reach = 3f))
        assertNull("the solid square", none.boxAt(114.5f, fromTop(390.5f), reach = 3f))
        assertNull("the circle", none.boxAt(150f, fromTop(391f), reach = 3f))
        assertNull("the field", none.boxAt(275f, fromTop(392f), reach = 3f))
        // a frame that is too large, and a box that is too small
        assertNull("the frame", page1.boxAt(102f, fromTop(320f), reach = 3f))
        assertNull("the tiny box", page1.boxAt(74f, fromTop(264f), reach = 3f))
        // and print
        assertNull("a paragraph", page1.boxAt(120f, fromTop(212f), reach = 6f))
        assertNull("a label", page1.boxAt(140f, fromTop(742f), reach = 6f))
        assertNull("the heading", page1.boxAt(110f, fromTop(795f), reach = 6f))
    }

    @Test
    fun aTapBesideABoxMeansTheBoxIfItIsWithinReach() {
        val top = fromTop(750f)
        // on the label, 14 points to the right of the box
        assertNull("out of reach", page1.boxAt(98f, top + 6f, reach = 10f))
        assertInside("within reach", page1.boxAt(98f, top + 6f, reach = 16f), 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        // between two boxes that are 24 points apart, the nearer one
        val upper = page1.boxAt(78f, top + 12f + 10f, reach = 20f)
        assertInside("the nearer box above", upper, 72.4f, top + 0.4f, 83.6f, top + 11.6f)
        val lower = page1.boxAt(78f, top + 12f + 16f, reach = 20f)
        assertInside("the nearer box below", lower, 72.6f, fromTop(712f) + 0.6f, 81.4f, fromTop(712f) + 9.4f)
    }

    @Test
    fun theBoxInTheFarCornerOfThePageIsFound() {
        assertFalse(corner.squareAt(540f, 40f, 12f, 0.8f, "the box in the corner").marked)
    }

    @Test
    fun onAPageThatIsDisplayedTurnedBoxesAreFoundAsDisplayed() {
        val empty = turned.boxAt(106f, 106f)
        assertInside("the empty box", empty, 100.4f, 100.4f, 111.6f, 111.6f)
        assertFalse(empty!!.marked)
        val ticked = turned.boxAt(106f, 146f)
        assertInside("the ticked box", ticked, 100.4f, 140.4f, 111.6f, 151.6f)
        assertTrue(ticked!!.marked)
    }

    @Test
    fun boxesOnAScanAreFoundThroughItsGrain() {
        // 18 pixels of the scan each, 0.72 points a pixel, their lines two pixels wide
        val pixel = 0.72f
        for ((i, ticked) in listOf(false, true, false).withIndex()) {
            val left = 100 * pixel
            val top = (150 + 60 * i) * pixel
            val box = scan.boxAt(left + 9 * pixel, top + 9 * pixel)
            // a scan is drawn smoothed, so its lines are less sharp than drawn ones
            assertInside("box ${i + 1} of the scan", box, left + 2 * pixel, top + 2 * pixel, left + 16 * pixel, top + 16 * pixel, give = 0.6f, within = false)
            assertEquals("box ${i + 1} of the scan, marked", ticked, box!!.marked)
            // the paper of a scan is not white
            val grey = box.paper and 0xFF
            assertTrue("the paper is the scan's light grey: ${Integer.toHexString(box.paper)}", grey in 236..252)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pictures drawn here
    // ---------------------------------------------------------------------------------------------

    /** A sheet of 80 x 80 points with one box in it, its inside from (30, 30). */
    private fun sheetWithBox(
        side: Float, line: Float, shift: Float = 0f, radius: Float = 0f, degrees: Float = 0f, paper: Int = 0xFFFFFF, colour: Int = 0,
        height: Float = side, draw: Sheet.() -> Unit = {},
    ): PagePicture {
        val sheet = Sheet(100f, 100f, paper = paper)
        sheet.frame(30f + shift, 30f + shift, 30f + shift + side, 30f + shift + height, line, colour, radius, degrees)
        sheet.draw()
        return sheet.picture()
    }

    @Test
    fun boxesOfEverySizeAndLineAreFoundWhereverTheyFallOnThePixels() {
        for (side in floatArrayOf(5f, 6f, 8f, 10f, 12f, 16f, 24f, 32f, 40f)) {
            for (line in floatArrayOf(0.25f, 0.5f, 1f, 2f)) {
                // (a pixel is a sixth of a point: these put the lines on, beside and between pixels)
                for (shift in floatArrayOf(0f, 0.06f, 0.11f)) {
                    val what = "a box of $side points with lines of $line, shifted by $shift"
                    val box = sheetWithBox(side, line, shift).boxAt(30f + shift + side / 2, 30f + shift + side / 2)
                    assertInside(what, box, 30f + shift, 30f + shift, 30f + shift + side, 30f + shift + side)
                    assertFalse("$what is empty", box!!.marked)
                    assertEquals("$what: paper", 0xFFFFFF, box.paper)
                }
            }
        }
    }

    @Test
    fun whatIsTooSmallTooLargeOrTooLongIsNoBox() {
        assertNull("4 points", sheetWithBox(4f, 0.5f).boxAt(32f, 32f, reach = 2f))
        assertNull("44 points", sheetWithBox(44f, 0.8f).boxAt(52f, 52f, reach = 2f))
        // a box may be somewhat longer than high …
        val oblong = sheetWithBox(18f, 0.8f, height = 12f).boxAt(39f, 36f)
        assertInside("an oblong box", oblong, 30f, 30f, 48f, 42f)
        val tall = sheetWithBox(12f, 0.8f, height = 18f).boxAt(36f, 39f)
        assertInside("a tall box", tall, 30f, 30f, 42f, 48f)
        // … but a field to write into is none
        assertNull("twice as long as high", sheetWithBox(26f, 0.8f, height = 12f).boxAt(43f, 36f, reach = 2f))
        assertNull("twice as high as long", sheetWithBox(12f, 0.8f, height = 26f).boxAt(36f, 43f, reach = 2f))
    }

    @Test
    fun circlesAndOvalsOfAnySizeAreNoBoxes() {
        for (diameter in floatArrayOf(5f, 6f, 7f, 8f, 10f, 12f, 16f, 20f, 28f, 40f)) {
            for (line in floatArrayOf(0.4f, 0.8f, 1.6f)) {
                for (shift in floatArrayOf(0f, 0.08f)) {
                    val sheet = Sheet(100f, 100f)
                    sheet.ring(50f + shift, 50f + shift, diameter / 2, line)
                    assertNull("a circle of $diameter points, line $line, shifted $shift", sheet.picture().boxAt(50f, 50f, reach = 2f))
                }
            }
        }
        // the letters of print: ovals a little higher than wide, with a heavier line
        for (height in floatArrayOf(7f, 9f, 12f, 17f)) {
            val sheet = Sheet(100f, 100f)
            sheet.ring(50f, 50f, height * 0.42f, height * 0.11f, radiusY = height / 2)
            assertNull("an O that is $height points high", sheet.picture().boxAt(50f, 50f, reach = 2f))
        }
    }

    @Test
    fun cornersMayBeRoundedButNotIntoACircle() {
        for (side in floatArrayOf(6f, 9f, 12f, 16f, 24f, 40f)) {
            for (share in floatArrayOf(0.08f, 0.15f, 0.2f)) {
                val what = "a box of $side points, corners rounded by ${share * side}"
                val box = sheetWithBox(side, 0.8f, radius = share * side).boxAt(30f + side / 2, 30f + side / 2)
                assertInside(what, box, 30f, 30f, 30f + side, 30f + side)
                assertFalse("$what: the corners are no mark", box!!.marked)
            }
            // and with a tick in it, it is marked
            val ticked = sheetWithBox(side, 0.8f, radius = 0.15f * side) { tick(30f, 30f, 30f + side, 30f + side, pen = side / 10) }
                .boxAt(30f + side / 2, 30f + side / 2)
            assertTrue("a rounded box of $side with a tick in it is marked", ticked!!.marked)
        }
        // from eight points on, a quarter of the side
        for (side in floatArrayOf(8f, 12f, 20f, 32f)) {
            val box = sheetWithBox(side, 0.8f, radius = 0.25f * side).boxAt(30f + side / 2, 30f + side / 2)
            assertInside("a box of $side points, corners rounded by a quarter of that", box, 30f, 30f, 30f + side, 30f + side)
        }
        // rounded by half the side it is a circle
        for (side in floatArrayOf(6f, 12f, 24f)) {
            assertNull("a box of $side points rounded into a circle", sheetWithBox(side, 0.8f, radius = 0.5f * side).boxAt(30f + side / 2, 30f + side / 2, reach = 2f))
        }
    }

    @Test
    fun howFarTheCornersAreRoundedIsReported() {
        // (so that the patch that clears a box is rounded the same and does not cover its outline)
        for (side in floatArrayOf(8f, 12f, 16f, 24f)) {
            for (line in floatArrayOf(0.5f, 0.8f, 1.5f)) {
                val square = sheetWithBox(side, line).boxAt(30f + side / 2, 30f + side / 2)!!
                assertEquals("a square box of $side points with lines of $line has square corners", 0f, square.corner, 0f)
                for (radius in floatArrayOf(1.5f, 2.5f, 0.25f * side)) {
                    if (radius > 0.25f * side) continue
                    val what = "a box of $side points with lines of $line, corners rounded by $radius"
                    val found = sheetWithBox(side, line, radius = radius).boxAt(30f + side / 2, 30f + side / 2)
                    assertNotNull("$what was not found", found)
                    // A patch may be rounded a third of a point less than the box (it stays a
                    // tenth of a point inside the lines) and any amount more.
                    assertTrue("$what: reported as ${found!!.corner}", found.corner > radius - 0.34f && found.corner < radius + 0.5f)
                }
            }
        }
        // a mark in the corners does not make them round …
        for (pen in floatArrayOf(0.6f, 1f, 1.6f)) {
            val crossed = sheetWithBox(12f, 0.8f) { cross(30f, 30f, 42f, 42f, pen) }.boxAt(36f, 36f)!!
            assertTrue("a cross with a pen of $pen is a mark", crossed.marked)
            assertEquals("a crossed box with a pen of $pen has square corners", 0f, crossed.corner, 0f)
        }
        val filled = sheetWithBox(12f, 0.8f) { block(30.6f, 30.6f, 41.4f, 41.4f) }.boxAt(36f, 36f)!!
        assertEquals("a box filled to the brim has square corners", 0f, filled.corner, 0f)
        // … and in a rounded box it leaves them as round as they are
        val roundAndCrossed = sheetWithBox(14f, 0.8f, radius = 2.5f) { cross(31f, 31f, 43f, 43f, 1f) }.boxAt(37f, 37f)!!
        assertTrue("a rounded box with a cross in it: reported as ${roundAndCrossed.corner}", roundAndCrossed.corner > 2.16f && roundAndCrossed.corner < 3f)
        // a box that is a patch of white on a tint has no outline to go by; its paper tells
        val patch = Sheet(100f, 100f, paper = 0xD9EBFF)
        patch.paint(28f, 28f, 46f, 46f, 0xFFFFFF) { x, y ->
            val qx = abs(x - 37f) - 7f + 2.5f
            val qy = abs(y - 37f) - 7f + 2.5f
            kotlin.math.sqrt(maxOf(qx, 0f) * maxOf(qx, 0f) + maxOf(qy, 0f) * maxOf(qy, 0f)) + minOf(maxOf(qx, qy), 0f) <= 2.5f
        }
        val onTint = patch.picture().boxAt(37f, 37f)
        assertInside("a rounded white patch on a tint", onTint, 30f, 30f, 44f, 44f, give = 0.4f, within = false)
        assertTrue("a rounded white patch on a tint: reported as ${onTint!!.corner}", onTint.corner > 2.16f && onTint.corner < 3f)
        // The rounded box of the fixture: its line leaves the sides 2.5 points from the corners,
        // on a curve that is squarer than a circle – it passes each corner as a circle of 1.3
        // points would, and that circle is what stays clear of it.
        val fixture = page1.boxAt(78f, fromTop(564f))!!
        assertTrue("the rounded box of the fixture: reported as ${fixture.corner}", fixture.corner > 1f && fixture.corner < 1.7f)
        // and the plain ones are square
        assertEquals(0f, page1.boxAt(78f, fromTop(744f))!!.corner, 0f)
        assertEquals(0f, page1.boxAt(77f, fromTop(671f))!!.corner, 0f)
    }

    @Test
    fun shapesThatAreRoundOnOneSideOrAllRoundAreNoBoxes() {
        // a D: straight on the left, a half circle on the right
        for (line in floatArrayOf(0.5f, 1.2f)) {
            val sheet = Sheet(100f, 100f)
            fun inD(x: Float, y: Float, grown: Float): Boolean =
                (x >= 30f - grown && x <= 36f && y >= 30f - grown && y <= 42f + grown) ||
                    (x > 36f && (x - 36f) * (x - 36f) + (y - 36f) * (y - 36f) <= (6f + grown) * (6f + grown))
            sheet.paint(28f, 28f, 46f, 46f, 0) { x, y -> inD(x, y, line) && !inD(x, y, 0f) }
            assertNull("a D with a line of $line", sheet.picture().boxAt(36f, 36f, reach = 2f))
        }
        // a button with round ends
        val pill = sheetWithBox(18f, 0.8f, radius = 6f, height = 12f)
        assertNull("a shape with round ends", pill.boxAt(39f, 36f, reach = 2f))
        // an option that is chosen: a ring with a dot in it
        val chosen = Sheet(100f, 100f)
        chosen.ring(50f, 50f, 5f, 0.8f)
        chosen.dot(50f, 50f, 2.5f)
        assertNull("a ring with a dot in it", chosen.picture().boxAt(50f, 50f, reach = 2f))
        // … and one filled so far that no paper is left in its middle
        val full = Sheet(100f, 100f)
        full.ring(50f, 50f, 5f, 0.8f)
        full.dot(50f, 50f, 4.2f)
        assertNull("a ring all but filled", full.picture().boxAt(50f, 50f, reach = 2f))
        // a white disc on a tinted form, with and without a line around it
        for (line in floatArrayOf(0f, 0.8f)) {
            val form = Sheet(100f, 100f, paper = 0xDDEBC8)
            form.dot(50f, 50f, 6f, 0xFFFFFF)
            if (line > 0f) form.ring(50f, 50f, 6f, line)
            assertNull("a white disc on a tinted form, line $line", form.picture().boxAt(50f, 50f, reach = 2f))
        }
    }

    @Test
    fun aMarkThatHidesCornersOrASideOfABoxDoesNotHideTheBox() {
        fun found(what: String, side: Float = 12f, line: Float = 0.8f, give: Float = 0.3f, draw: Sheet.() -> Unit) {
            val box = sheetWithBox(side, line, draw = draw).boxAt(30f + side / 2, 30f + side / 2)
            assertInside("the box with $what", box, 30f, 30f, 30f + side, 30f + side, give)
            assertTrue("the box with $what is marked", box!!.marked)
        }
        // a heavy cross takes all four corners of a small box
        found("a heavy cross", side = 8f) { cross(30f, 30f, 38f, 38f, pen = 1.5f) }
        found("a heavy cross that runs out of it", side = 8f) { cross(29f, 29f, 39f, 39f, pen = 1.8f) }
        // a tick that ends on the right side close to the top: the inner edge of that side is broken there
        found("a tick into its side") {
            stroke(32.5f, 36f, 35f, 39.5f, 1.2f)
            stroke(35f, 39.5f, 42.4f, 32f, 1.2f)
        }
        // half of it filled in, in grey and in the black of its lines (then nothing tells the line from the mark)
        found("its left half filled in grey") { block(30f, 30f, 36f, 42f, 0x303030) }
        found("its left half filled in black") { block(30f, 30f, 36f, 42f, 0) }
        found("its lower half filled in black") { block(30f, 36f, 42f, 42f, 0) }
        found("its top right quarter filled in black") { block(36f, 30f, 42f, 36f, 0) }
        // a blob that leaves only the corners free, and one that leaves only a rim
        found("a large blob") { dot(36f, 36f, 5.6f) }
        found("a square in it that leaves a rim") { block(31.2f, 31.2f, 40.8f, 40.8f, 0) }
        // scribbled over in a zigzag, out to the corners
        found("a scribble") {
            val turns = floatArrayOf(31f, 33f, 35.5f, 37.5f, 40f, 41.5f)
            for (i in 0 until turns.size - 1) {
                val fromLeft = i % 2 == 0
                stroke(if (fromLeft) 30.5f else 41.5f, turns[i], if (fromLeft) 41.5f else 30.5f, turns[i + 1], 0.9f)
            }
            stroke(30.5f, 41.5f, 41.5f, 30.5f, 0.9f)
        }
    }

    @Test
    fun aStrokeOfThePenInABoxDoesNotCutTheBoxInTwo() {
        fun whole(what: String, tapX: Float, tapY: Float, draw: Sheet.() -> Unit) {
            val box = sheetWithBox(12f, 0.8f, draw = draw).boxAt(tapX, tapY)
            assertInside("the box with $what, tapped at ($tapX, $tapY)", box, 30f, 30f, 42f, 42f)
            assertTrue("the box with $what is marked", box!!.marked)
        }
        // a dash low in the box: above it there is room enough for a box, but it is the same box
        whole("a dash near its bottom", 36f, 33f) { stroke(32.5f, 38.5f, 39.5f, 38.5f, 0.8f) }
        whole("a dash near its bottom", 36f, 40.5f) { stroke(32.5f, 38.5f, 39.5f, 38.5f, 0.8f) }
        // a bar down its right part, and an L in its corner
        whole("an upright bar", 33f, 36f) { stroke(38.2f, 32f, 38.2f, 40f, 0.9f) }
        whole("an L", 34f, 34f) {
            stroke(38.5f, 31.5f, 38.5f, 38.5f, 0.8f)
            stroke(31.5f, 38.5f, 38.5f, 38.5f, 0.8f)
        }
        // a stroke from side to side that slopes: no line of a form does that
        whole("a sloping stroke", 36f, 33f) { stroke(30.2f, 37.6f, 41.8f, 39f, 0.9f) }
        whole("a sloping stroke", 36f, 41f) { stroke(30.2f, 37.6f, 41.8f, 39f, 0.9f) }
        // but a straight line from side to side parts two boxes, as in a table
        val parted = sheetWithBox(12f, 0.8f, height = 20f) { block(30f, 39.7f, 42f, 40.3f) }
        assertInside("the upper of two boxes", parted.boxAt(36f, 35f), 30f, 30f, 42f, 39.7f)
        assertInside("the lower of two boxes", parted.boxAt(36f, 45f), 30f, 40.3f, 42f, 50f)
    }

    @Test
    fun aBoxOnAPageThatWasScannedAskewIsStillFound() {
        for (side in floatArrayOf(8f, 12f, 20f)) {
            for (degrees in floatArrayOf(-3f, -1.5f, 0.7f, 2f, 3f)) {
                val what = "a box of $side points turned by $degrees degrees"
                val empty = sheetWithBox(side, 1.2f, degrees = degrees) { grain(5) }.boxAt(30f + side / 2, 30f + side / 2)
                // its sides are not where an upright box has them: at their middles, to within the slope
                assertInside(what, empty, 30f, 30f, 30f + side, 30f + side, give = 0.25f + side * 0.03f, within = false)
                assertFalse("$what is empty", empty!!.marked)
                val ticked = sheetWithBox(side, 1.2f, degrees = degrees) {
                    tick(30f, 30f, 30f + side, 30f + side, pen = side / 10)
                    grain(5)
                }.boxAt(30f + side / 2, 30f + side / 2)
                assertTrue("$what with a tick in it is marked", ticked != null && ticked.marked)
            }
        }
    }

    @Test
    fun whateverIsInABoxMakesItMarkedAndSpecksDoNot() {
        val side = 12f
        fun marked(what: String, draw: Sheet.() -> Unit): Boolean {
            val box = sheetWithBox(side, 0.8f, draw = draw).boxAt(36f, 36f)
            assertNotNull("the box with $what was not found", box)
            return box!!.marked
        }
        assertTrue("a tick", marked("a tick") { tick(30f, 30f, 42f, 42f) })
        assertTrue("a thin tick in blue", marked("a thin blue tick") { tick(30f, 30f, 42f, 42f, pen = 0.4f, colour = 0x2040C0) })
        assertTrue("a cross", marked("a cross") { cross(30f, 30f, 42f, 42f) })
        assertTrue("a hairline cross", marked("a hairline cross") { cross(30f, 30f, 42f, 42f, pen = 0.25f) })
        assertTrue("a dot", marked("a dot") { dot(36f, 36f, 2.5f) })
        assertTrue("a small x in the middle", marked("a small x") { cross(34f, 34f, 38f, 38f, pen = 0.6f) })
        assertTrue("a dash", marked("a dash") { stroke(32.5f, 36f, 39.5f, 36f, 0.8f) })
        assertTrue("a tick that reaches out of the box", marked("a long tick") {
            stroke(32f, 36f, 35f, 40f, 1f)
            stroke(35f, 40f, 47f, 25f, 1f)
        })
        assertTrue("a pencil tick", marked("a pencil tick") { tick(30f, 30f, 42f, 42f, pen = 0.7f, colour = 0x8A8A8A) })
        assertTrue("a filled half", marked("a filled half") { block(30f, 30f, 36f, 42f, 0x303030) })
        // not marks: the grain of a scan, a few specks of dust, a hint of a shadow
        assertFalse("grain", marked("grain") { grain(8) })
        assertFalse("specks", marked("specks") {
            dot(33f, 33f, 0.25f)
            dot(38.5f, 34f, 0.2f)
            dot(35f, 39.5f, 0.3f)
        })
        assertFalse("a light fill", marked("a light fill") { block(30f, 30f, 42f, 42f, 0xF2F2F2) })
    }

    @Test
    fun aBoxNeedsNoLinesIfItsPaperDiffersFromWhatIsAroundIt() {
        // white boxes on a tinted form, as many printed forms have them
        val form = Sheet(100f, 100f, paper = 0xDDEBC8)
        form.block(30f, 30f, 42f, 42f, 0xFFFFFF)
        form.block(46f, 30f, 58f, 42f, 0xFFFFFF)
        form.tick(46f, 30f, 58f, 42f)
        val picture = form.picture()
        val empty = picture.boxAt(36f, 36f)
        assertInside("the white box", empty, 30f, 30f, 42f, 42f)
        assertFalse(empty!!.marked)
        assertEquals("its paper is white, not the form's green", 0xFFFFFF, empty.paper)
        val ticked = picture.boxAt(52f, 36f)
        assertInside("the white box with a tick", ticked, 46f, 30f, 58f, 42f)
        assertTrue(ticked!!.marked)

        // a box that is a shaded patch on white paper
        val shaded = Sheet(100f, 100f)
        shaded.block(30f, 30f, 42f, 42f, 0xD8D8D8)
        val patch = shaded.picture().boxAt(36f, 36f)
        assertInside("the shaded patch", patch, 30f, 30f, 42f, 42f)
        assertEquals("the patch that clears it has its grey", 0xD8D8D8, patch!!.paper)

        // a tinted box with a dark outline
        val tinted = sheetWithBox(12f, 0.8f) { block(30f, 30f, 42f, 42f, 0xFFF3B0) }.boxAt(36f, 36f)
        assertEquals("the paper of a tinted box is its tint", 0xFFF3B0, tinted!!.paper)
        assertFalse(tinted.marked)
    }

    @Test
    fun aSolidBlockOrADarkPatchIsNoBox() {
        val block = Sheet(100f, 100f)
        block.block(30f, 30f, 42f, 42f, 0)
        assertNull("a black square", block.picture().boxAt(36f, 36f, reach = 2f))
        val dark = Sheet(100f, 100f)
        dark.block(30f, 30f, 42f, 42f, 0x404878)
        assertNull("a dark blue square", dark.picture().boxAt(36f, 36f, reach = 2f))
        // white lines on a dark page: a black tick would not show in it
        val night = sheetWithBox(12f, 0.8f, paper = 0x101418, colour = 0xFFFFFF)
        assertNull("a box on a dark page", night.boxAt(36f, 36f, reach = 2f))
        // white print on a dark block: a little light in it does not make it a box that was filled in
        val badge = Sheet(100f, 100f)
        badge.block(30f, 30f, 42f, 42f, 0x202020)
        badge.block(35.2f, 32.5f, 36.8f, 39.5f, 0xFFFFFF)
        badge.block(33.5f, 32.5f, 36f, 33.8f, 0xFFFFFF)
        assertNull("a dark badge with a white figure", badge.picture().boxAt(36f, 36f, reach = 2f))
    }

    @Test
    fun aBoxThatWasFilledInIsStillABoxWhilePaperShowsAlongItsLines() {
        // filled to the brim: half a point of paper is left around the filling
        val full = sheetWithBox(12f, 0.8f) { block(30.5f, 30.5f, 41.5f, 41.5f, 0) }.boxAt(36f, 36f)
        assertInside("a box filled to the brim", full, 30f, 30f, 42f, 42f)
        assertTrue("it is marked", full!!.marked)
        assertEquals("its paper is what shows around the filling", 0xFFFFFF, full.paper)
        // the filled square some programs draw for a box that is ticked
        val square = sheetWithBox(10f, 0.6f) { block(32f, 32f, 38f, 38f, 0) }.boxAt(35f, 35f)
        assertInside("a box with a square in it", square, 30f, 30f, 40f, 40f)
        assertTrue(square!!.marked)
        // filled with no paper left at all, it cannot be told from a block
        val solid = sheetWithBox(12f, 0.8f) { block(30f, 30f, 42f, 42f, 0) }
        assertNull("a box filled solid", solid.boxAt(36f, 36f, reach = 2f))
    }

    @Test
    fun ofABoxInsideAnotherTheInnerOneIsMeant() {
        // a tick box in the cell of a table, the tap in the cell beside the box
        val sheet = Sheet(120f, 120f)
        sheet.frame(30f, 30f, 66f, 62f, 0.6f)
        sheet.frame(42f, 40f, 54f, 52f, 0.8f)
        val picture = sheet.picture()
        assertInside("the box in the cell, tapped itself", picture.boxAt(48f, 46f), 42f, 40f, 54f, 52f)
        assertInside("the box in the cell, tapped beside", picture.boxAt(34f, 34f), 42f, 40f, 54f, 52f)
        assertInside("the box in the cell, tapped in the far corner", picture.boxAt(64f, 60f, reach = 1f), 42f, 40f, 54f, 52f)
        // a thick line has two edges: the inside begins at the inner one
        val thick = sheetWithBox(14f, 2.5f).boxAt(37f, 37f)
        assertInside("a box with thick lines", thick, 30f, 30f, 44f, 44f)
        // … also when the tap is on the line itself
        val onLine = sheetWithBox(14f, 2.5f).boxAt(28.6f, 37f, reach = 3f)
        assertInside("a box with thick lines, tapped on its line", onLine, 30f, 30f, 44f, 44f)
        // a box drawn with a double line
        val double = Sheet(100f, 100f)
        double.frame(30f, 30f, 44f, 44f, 0.5f)
        double.frame(28.5f, 28.5f, 45.5f, 45.5f, 0.5f)
        assertInside("a box with a double line", double.picture().boxAt(37f, 37f), 30f, 30f, 44f, 44f)
    }

    @Test
    fun aGridOfSquaresGivesTheSquareThatWasTapped() {
        // five by five squares of ten points, as in a crossword
        val sheet = Sheet(120f, 120f)
        for (i in 0..5) {
            sheet.block(30f + 10f * i - 0.2f, 29.8f, 30f + 10f * i + 0.2f, 80.2f)
            sheet.block(29.8f, 30f + 10f * i - 0.2f, 80.2f, 30f + 10f * i + 0.2f)
        }
        sheet.tick(50.2f, 40.2f, 59.8f, 49.8f)
        val picture = sheet.picture()
        for (row in 0 until 5) for (column in 0 until 5) {
            val left = 30f + 10f * column
            val top = 30f + 10f * row
            val box = picture.boxAt(left + 3f, top + 6f, reach = 8f)
            assertInside("the square in row $row, column $column", box, left + 0.2f, top + 0.2f, left + 9.8f, top + 9.8f)
            assertEquals("row $row, column $column: marked", row == 1 && column == 2, box!!.marked)
        }
    }

    @Test
    fun printAroundABoxDoesNotConfuseIt() {
        // lines of print as bars of grey, right up to the box on both sides
        val sheet = Sheet(160f, 100f)
        var seed = 7
        fun next(range: Int): Int {
            seed = seed * 1103515245 + 12345
            return ((seed ushr 16) and 0x7FFF) % range
        }
        for (line in 0 until 6) {
            var x = 8f
            val y = 12f + 14f * line
            while (x < 150f) {
                val w = 3f + next(9)
                // (letters: upright strokes of a letter's height, and a few crossbars)
                if (!(line == 2 && x + w > 58f && x < 76f)) {
                    sheet.block(x, y, x + 0.9f, y + 7f)
                    sheet.block(x, y + 3f, x + w * 0.6f, y + 3.7f)
                    sheet.block(x + w * 0.6f, y + 1f, x + w * 0.6f + 0.9f, y + 7f)
                }
                x += w + 1.5f
            }
        }
        sheet.frame(61f, 38f, 73f, 50f, 0.8f)
        val picture = sheet.picture()
        val started = System.nanoTime()
        val box = picture.boxAt(67f, 44f, reach = 20f)
        val took = (System.nanoTime() - started) / 1_000_000
        assertInside("the box among print", box, 61f, 38f, 73f, 50f)
        assertFalse(box!!.marked)
        // from a place in the print that is out of reach of it, nothing is found
        assertNull("print alone", picture.boxAt(120f, 72f, reach = 8f))
        assertTrue("looking took $took ms", took < 2000)
    }

    @Test
    fun aPictureWithNothingInItOrNoSizeGivesNothing() {
        val blank = Sheet(60f, 60f).picture()
        assertNull(blank.boxAt(30f, 30f, reach = 20f))
        assertNull(BoxFinder.find(IntArray(16), 4, 4, 6f, 2f, 2f, 10f))
        assertNull(BoxFinder.find(IntArray(100 * 100) { -1 }, 100, 100, 0f, 50f, 50f, 10f))
        // the picture has to be as large as it is said to be
        try {
            BoxFinder.find(IntArray(10), 100, 100, 6f, 50f, 50f, 10f)
            throw AssertionError("a picture of the wrong size was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun aBoxAtTheEdgeOfThePictureIsFoundIfItIsAllThere() {
        // the page ends two points beyond the box: the picture has no more than that
        val sheet = Sheet(46f, 46f)
        sheet.frame(30f, 30f, 42f, 42f, 0.8f)
        assertInside("a box near the corner of the page", sheet.picture().boxAt(36f, 36f, reach = 10f), 30f, 30f, 42f, 42f)
        // cut off, it is not a box
        val cut = Sheet(40f, 40f)
        cut.frame(30f, 30f, 42f, 42f, 0.8f)
        assertNull("a box that is cut off", cut.picture().boxAt(36f, 36f, reach = 10f))
    }
}
