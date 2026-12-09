package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.pdfcore.PageChange
import io.github.legacylive88.simplepdfs.pdfcore.PageMove
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.render.RenderComparison
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The picture comparison behind "an edit must not change anything else on the page".
 * Plain arithmetic on pixel arrays, so it runs anywhere.
 */
class RenderComparisonTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    private fun page(width: Int, height: Int) = IntArray(width * height) { white }

    private fun fill(pixels: IntArray, width: Int, l: Int, t: Int, r: Int, b: Int, colour: Int) {
        for (y in t until b) for (x in l until r) pixels[y * width + x] = colour
    }

    @Test
    fun identicalPicturesHaveNoDifferences() {
        val a = page(100, 80)
        fill(a, 100, 10, 10, 60, 14, black)
        assertEquals(0, RenderComparison.differingPixels(a, a.clone(), 100, 80, emptyList()))
    }

    @Test
    fun changesInsideTheEditedAreaAreExpectedAndIgnored() {
        val before = page(100, 80)
        val after = page(100, 80)
        fill(before, 100, 10, 10, 60, 14, black) // the old paragraph
        fill(after, 100, 10, 10, 45, 14, black)  // the new, shorter one
        assertEquals(15 * 4, RenderComparison.differingPixels(before, after, 100, 80, emptyList()))
        assertEquals(0, RenderComparison.differingPixels(before, after, 100, 80, listOf(intArrayOf(8, 8, 62, 16))))
    }

    @Test
    fun aChangeAnywhereElseIsCounted() {
        val before = page(100, 80)
        val after = page(100, 80)
        fill(before, 100, 10, 10, 60, 14, black)
        fill(after, 100, 10, 10, 45, 14, black)
        fill(before, 100, 20, 50, 80, 54, black) // another line of the page…
        fill(after, 100, 20, 51, 80, 55, black)  // …has moved down by one pixel
        val different = RenderComparison.differingPixels(before, after, 100, 80, listOf(intArrayOf(8, 8, 62, 16)))
        assertEquals("one row disappeared and one appeared", 60 * 2, different)
        assertTrue(different > RenderComparison.tolerated(100, 80))
    }

    @Test
    fun faintDifferencesFromAntiAliasingAreNotDifferences() {
        val before = page(10, 10)
        val after = page(10, 10)
        after[5] = 0xFFE8E8E8.toInt()  // 23 levels darker: rounding noise
        after[6] = 0xFFC0C0C0.toInt()  // 63 levels darker: visible
        after[7] = 0xFFFFFFD0.toInt()  // only blue differs, by 47: visible
        assertEquals(2, RenderComparison.differingPixels(before, after, 10, 10, emptyList()))
    }

    @Test
    fun aFewStrayPixelsAreToleratedButNotMany() {
        assertEquals(24, RenderComparison.tolerated(100, 80))
        // a 520 x 735 picture of an A4 page tolerates about 95 pixels: a few glyph edges
        assertEquals(95, RenderComparison.tolerated(520, 735))
    }

    @Test
    fun theMaskCoversTheChangedTextWithAMarginAndIsClampedToThePicture() {
        val change = PageChange(0, PageSize(612f, 792f), true, listOf(Quad(72f, 140f, 410f, 140f, 410f, 200f, 72f, 200f)))
        val mask = RenderComparison.mask(change, scale = 0.5f, unitScale = 1f)
        // 6 points of margin are 3 pixels at this scale
        assertArrayEquals(intArrayOf(33, 67, 208, 103), mask[0])
        // coordinates in another unit are converted first, and the margin with them
        assertArrayEquals(intArrayOf(66, 134, 416, 206), RenderComparison.mask(change, 0.5f, 2f)[0])

        // large type overhangs further, so its margin is wider – up to a limit
        assertEquals(6f, PageChange.overhangFor(11f), 0f)
        assertEquals(16.8f, PageChange.overhangFor(48f), 0.001f)
        assertEquals(24f, PageChange.overhangFor(200f), 0f)
        val headline = PageChange(0, PageSize(612f, 792f), true, change.area, PageChange.overhangFor(48f))
        assertArrayEquals(intArrayOf(27, 61, 214, 109), RenderComparison.mask(headline, 0.5f, 1f)[0])

        // a mask that sticks out of the picture is simply cut off
        val before = page(20, 20)
        val after = page(20, 20)
        fill(after, 20, 0, 0, 20, 5, black)
        assertEquals(0, RenderComparison.differingPixels(before, after, 20, 20, listOf(intArrayOf(-50, -50, 500, 5))))
    }

    // ---------------------------------------------------------------------------------------------
    // A picture that was put on the page
    // ---------------------------------------------------------------------------------------------

    /**
     * A picture that is different in every corner, so that turning or mirroring it shows:
     * dark blue strokes with soft edges on nothing, a solid red block top left and a solid
     * green one bottom right.
     */
    private fun stamp(width: Int = 120, height: Int = 60): StampImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val distance = kotlin.math.abs(y - (height * 0.2 + x * 0.6 * height / width))
            val cover = (3.0 - distance).coerceIn(0.0, 1.0)
            var pixel = ((cover * 255).toInt() shl 24) or 0x1A237E
            if (x < width / 5 && y < height / 3) pixel = 0xFFD32F2F.toInt()
            if (x >= width - width / 5 && y >= height - height / 3) pixel = 0xFF2E7D32.toInt()
            pixels[y * width + x] = pixel
        }
        return StampImage(width, height, pixels)
    }

    /**
     * What a signature is: the thin lines of a pen – loops, an upright stroke and a long
     * stroke underneath – in a picture much larger than it will be drawn.
     */
    private fun pen(width: Int = 1200, height: Int = 380, turns: Float = 60f): StampImage {
        val cover = FloatArray(width * height)
        fun dot(cx: Float, cy: Float) {
            for (y in (cy - 3).toInt()..(cy + 3).toInt()) for (x in (cx - 3).toInt()..(cx + 3).toInt()) {
                if (x !in 0 until width || y !in 0 until height) continue
                val c = (2f - kotlin.math.hypot(x + 0.5f - cx, y + 0.5f - cy)).coerceIn(0f, 1f)
                if (c > cover[y * width + x]) cover[y * width + x] = c
            }
        }
        var x = 20f
        while (x <= width - 20f) {
            dot(x, height * 0.9f)
            x += 0.5f
        }
        var y = 12f
        while (y <= height - 12f) {
            dot(width * 0.09f, y)
            y += 0.5f
        }
        for (i in 0..8000) {
            val t = i / 8000f
            dot(
                40f + (width - 100f) * t + 50f * kotlin.math.sin(t * turns),
                height * 0.5f - height * 0.34f * kotlin.math.sin(t * turns + 0.8f) * (1f - 0.6f * t),
            )
        }
        return StampImage(width, height, IntArray(width * height) { ((cover[it] * 255).toInt() shl 24) or 0x10186E })
    }

    /** A page with some text-like lines on it, so that the picture is laid over something. */
    private fun printed(width: Int, height: Int): IntArray {
        val pixels = page(width, height)
        var y = 6
        while (y < height - 4) {
            fill(pixels, width, 5, y, width - 9, y + 2, 0xFF303030.toInt())
            y += 11
        }
        return pixels
    }

    /** The picture drawn into the box the quick way: every pixel takes the one picture pixel under its middle. */
    private fun drawnRoughly(base: IntArray, width: Int, picture: StampImage, l: Int, t: Int, r: Int, b: Int): IntArray {
        val out = base.clone()
        for (y in t until b) for (x in l until r) {
            val px = ((x - l + 0.5) * picture.width / (r - l)).toInt().coerceIn(0, picture.width - 1)
            val py = ((y - t + 0.5) * picture.height / (b - t)).toInt().coerceIn(0, picture.height - 1)
            val p = picture.pixels[py * picture.width + px]
            val a = (p ushr 24) / 255.0
            var pixel = 0xFF shl 24
            for (shift in intArrayOf(16, 8, 0)) {
                val value = ((p shr shift) and 0xFF) * a + ((out[y * width + x] shr shift) and 0xFF) * (1 - a)
                pixel = pixel or ((value + 0.5).toInt() shl shift)
            }
            out[y * width + x] = pixel
        }
        return out
    }

    private fun turned(picture: StampImage, mirror: Boolean, upsideDown: Boolean): StampImage {
        val w = picture.width
        val h = picture.height
        return StampImage(w, h, IntArray(w * h) { i ->
            val x = if (mirror) w - 1 - i % w else i % w
            val y = if (upsideDown) h - 1 - i / w else i / w
            picture.pixels[y * w + x]
        })
    }

    // --- what was moved (feature 13) ---------------------------------------------------------------

    private fun box(l: Float, t: Float, r: Float, b: Float) = Quad(l, t, r, t, r, b, l, b)

    @Test
    fun whatWasMovedIsLookedAtAPixelInsideItsEdgesAtTheScaleOfThePictures() {
        // 20 pt down, at 2 pixels per point
        val moves = listOf(PageMove(box(72f, 100.2f, 300f, 114f), fromPage = 0, dx = 0f, dy = 20f))
        assertArrayEquals(intArrayOf(145, 202, 599, 227), RenderComparison.movedRects(moves, 2f, 1f)[0])
        // a page whose renderer counts points larger (UserUnit 2): twice as many pixels again
        assertArrayEquals(intArrayOf(289, 402, 1199, 455), RenderComparison.movedRects(moves, 2f, 2f)[0])
        // something too thin to have an inside is not looked at
        assertEquals(0, RenderComparison.movedRects(listOf(PageMove(box(72f, 100f, 300f, 100.5f), 0, 0f, 20f)), 2f, 1f).size)
    }

    @Test
    fun thePageAThingCameFromIsDrawnShiftedBackByTheDistance() {
        // moved 20.25 pt down and 3 pt to the left: the old page is drawn from 6 px further right
        // and 40.5 px further down, so that what stood there lands where it went
        val offset = RenderComparison.offsetFor(PageMove(box(0f, 0f, 1f, 1f), 0, dx = -3f, dy = 20.25f), 2f, 1f)
        assertEquals(6f, offset[0], 0.0001f)
        assertEquals(-40.5f, offset[1], 0.0001f)
        // on to the next page: from near the foot of one page to near the head of the next
        val across = RenderComparison.offsetFor(PageMove(box(0f, 0f, 1f, 1f), 0, dx = 0f, dy = 64.1f - 750.1f), 1.5f, 1f)
        assertEquals(1029f, across[1], 0.001f)
    }

    @Test
    fun whatWasMovedMustLookExactlyAsItDidWhereItWas() {
        val w = 100
        val h = 80
        val rects = listOf(intArrayOf(10, 40, 60, 50))
        // the line as the old page drawn shifted shows it, and as the new page shows it
        val there = page(w, h)
        fill(there, w, 12, 42, 58, 46, black)
        val same = there.clone()
        assertEquals(0, RenderComparison.differingPixelsInside(there, same, w, h, rects))
        // a line that came out a pixel lower than it should is caught
        val lower = page(w, h)
        fill(lower, w, 12, 43, 58, 47, black)
        assertEquals(46 * 2, RenderComparison.differingPixelsInside(there, lower, w, h, rects))
        // what differs outside the moved area is not this check's business
        val elsewhere = there.clone()
        fill(elsewhere, w, 70, 10, 90, 20, black)
        assertEquals(0, RenderComparison.differingPixelsInside(there, elsewhere, w, h, rects))
        // faint differences of anti-aliasing are not differences
        val faint = there.clone()
        fill(faint, w, 11, 41, 12, 47, 0xFFF4F4F4.toInt())
        assertEquals(0, RenderComparison.differingPixelsInside(there, faint, w, h, rects))
        // where moved areas overlap, a pixel is counted once; areas that reach past the picture are cut off
        assertEquals(46 * 2, RenderComparison.differingPixelsInside(there, lower, w, h, rects + listOf(intArrayOf(10, 40, 60, 50), intArrayOf(-5, 46, 200, 300))))
        // pictures of another size are a mistake of the caller
        assertTrue(runCatching { RenderComparison.differingPixelsInside(there, page(w, h - 1), w, h, rects) }.isFailure)
    }

    @Test
    fun aPictureLaidOverAPageMixesWithWhatWasThere() {
        // two by two pixels into a box of four by four: every pixel of the picture becomes four
        val picture = StampImage(2, 2, intArrayOf(0xFFFF0000.toInt(), 0x8000FF00.toInt(), 0x000000FF, 0xFF000000.toInt()))
        val base = page(8, 6)
        val out = RenderComparison.layOver(base, 8, 6, picture, 2f, 1f, 6f, 5f)
        for (y in 0 until 6) for (x in 0 until 8) {
            val expected = when {
                x !in 2..5 || y !in 1..4 -> white
                x < 4 && y < 3 -> 0xFFFF0000.toInt()
                x >= 4 && y < 3 -> 0xFF7FFF7F.toInt()   // half green over white
                x < 4 -> white                           // nothing to see, whatever its colour
                else -> black
            }
            assertEquals("pixel $x,$y", "%08X".format(expected), "%08X".format(out[y * 8 + x]))
        }
        assertArrayEquals("the page that was given is left alone", page(8, 6), base)

        // a box that begins and ends in the middle of pixels covers those pixels in part
        val solid = StampImage(1, 1, intArrayOf(black))
        val half = RenderComparison.layOver(page(4, 3), 4, 3, solid, 0.5f, 1f, 2.5f, 2f)
        assertEquals(listOf("FF808080", "FF000000", "FF808080", "FFFFFFFF"), (0 until 4).map { "%08X".format(half[4 + it]) })
        assertEquals("the rows above and below are untouched", white, half[1])
        assertEquals(white, half[9])

        // over something dark the same picture gives something else: it is mixed, not copied
        val dark = IntArray(8 * 6) { 0xFF404040.toInt() }
        val over = RenderComparison.layOver(dark, 8, 6, picture, 2f, 1f, 6f, 5f)
        assertEquals("FF20A020", "%08X".format(over[1 * 8 + 4]))
        assertEquals("FF404040", "%08X".format(over[3 * 8 + 2]))

        // a box outside the drawing, or without a size, changes nothing
        assertArrayEquals(base, RenderComparison.layOver(base, 8, 6, picture, 20f, 20f, 30f, 30f))
        assertArrayEquals(base, RenderComparison.layOver(base, 8, 6, picture, 3f, 3f, 3f, 5f))
    }

    @Test
    fun aPictureDrawnWhereItWasPlacedIsRecognisedHoweverTheRendererScalesIt() {
        val w = 200
        val h = 120
        val picture = stamp()
        for (base in listOf(page(w, h), printed(w, h))) {
            // exactly as expected
            val exact = RenderComparison.layOver(base, w, h, picture, 30f, 20f, 170f, 90f)
            assertEquals(0f, RenderComparison.pictureError(base, exact, w, h, picture, 30f, 20f, 170f, 90f), 0f)
            // drawn the quick way, enlarged and made smaller: single pixels differ, the picture is the same
            val rough = drawnRoughly(base, w, picture, 30, 20, 170, 90)
            val roughly = RenderComparison.pictureError(base, rough, w, h, picture, 30f, 20f, 170f, 90f)
            assertTrue("enlarged, drawn roughly: off by $roughly", roughly < 0.1f)
            val small = drawnRoughly(base, w, picture, 60, 40, 110, 65)
            val smaller = RenderComparison.pictureError(base, small, w, h, picture, 60f, 40f, 110f, 65f)
            assertTrue("made smaller, drawn roughly: off by $smaller", smaller < RenderComparison.PICTURE_TOLERANCE * 0.7f)
            // half a pixel beside where it was asked for is still there
            val beside = RenderComparison.layOver(base, w, h, picture, 30.5f, 20.5f, 170.5f, 90.5f)
            val nearly = RenderComparison.pictureError(base, beside, w, h, picture, 30f, 20f, 170f, 90f)
            assertTrue("half a pixel off: $nearly", nearly < 0.1f)
        }
    }

    @Test
    fun aPictureThatIsMissingMisplacedTurnedOrCoveredIsNot() {
        val w = 200
        val h = 120
        val picture = stamp()
        val limit = RenderComparison.PICTURE_TOLERANCE
        for (base in listOf(page(w, h), printed(w, h))) {
            fun off(after: IntArray) = RenderComparison.pictureError(base, after, w, h, picture, 30f, 20f, 170f, 90f)

            assertEquals("not drawn at all", 1f, off(base.clone()), 0.001f)
            val elsewhere = off(RenderComparison.layOver(base, w, h, picture, 60f, 35f, 200f, 105f))
            assertTrue("drawn somewhere else: $elsewhere", elsewhere > 0.8f)
            val mirrored = off(RenderComparison.layOver(base, w, h, turned(picture, mirror = true, upsideDown = false), 30f, 20f, 170f, 90f))
            assertTrue("mirrored: $mirrored", mirrored > 0.8f)
            val upsideDown = off(RenderComparison.layOver(base, w, h, turned(picture, mirror = false, upsideDown = true), 30f, 20f, 170f, 90f))
            assertTrue("upside down: $upsideDown", upsideDown > 0.8f)
            val halfSize = off(RenderComparison.layOver(base, w, h, picture, 30f, 20f, 100f, 55f))
            assertTrue("half the size: $halfSize", halfSize > 0.8f)

            // a form field drawn over the left half of it
            val covered = RenderComparison.layOver(base, w, h, picture, 30f, 20f, 170f, 90f)
            for (y in 15 until 95) for (x in 25 until 100) covered[y * w + x] = base[y * w + x]
            val half = off(covered)
            assertTrue("half of it hidden: $half", half > limit && half < 0.7f)

            // drawn, but so faintly that it is half gone
            val faint = RenderComparison.layOver(base, w, h, picture, 30f, 20f, 170f, 90f)
            for (i in faint.indices) {
                var pixel = 0xFF shl 24
                for (shift in intArrayOf(16, 8, 0)) {
                    pixel = pixel or ((((faint[i] shr shift) and 0xFF) + ((base[i] shr shift) and 0xFF)) / 2 shl shift)
                }
                faint[i] = pixel
            }
            val faintly = off(faint)
            assertTrue("half as strong: $faintly", faintly > limit && faintly < 0.6f)

            // something else entirely where the picture should be
            val blot = base.clone()
            fill(blot, w, 30, 20, 170, 90, black)
            assertTrue("a black box instead", off(blot) > 1f)
        }
    }

    /** The sizes in pixels a signature is looked at in: the smallest the app places, and the largest. */
    private val checkedWidths = listOf(476f, 791.3f)

    @Test
    fun aSignatureOfThinLinesIsRecognisedWhereverItFallsOnThePixels() {
        // A renderer puts a picture on whole pixels. The same signature, placed a fraction of
        // a pixel further on each time, is drawn half a pixel off in one place and exactly
        // right in the next – and must be the same signature in all of them.
        val picture = pen()
        val limit = RenderComparison.PICTURE_TOLERANCE
        for (boxWidth in checkedWidths) {
            val boxHeight = boxWidth * picture.height / picture.width
            val w = boxWidth.toInt() + 70
            val h = boxHeight.toInt() + 70
            for ((ground, base) in listOf("plain paper" to page(w, h), "print" to printed(w, h))) {
                for (step in 0 until 4) {
                    val left = 32f + step * 1.125f
                    val top = 32.3f + step * 0.625f
                    val right = left + boxWidth
                    val bottom = top + boxHeight
                    val what = "${boxWidth.toInt()} pixels wide on $ground, at $left, $top"
                    fun whole(v: Float) = Math.round(v).toFloat()
                    val snapped = RenderComparison.layOver(base, w, h, picture, whole(left), whole(top), whole(right), whole(bottom))
                    val off = RenderComparison.pictureError(base, snapped, w, h, picture, left, top, right, bottom)
                    if (ground == "plain paper") {
                        // nothing to look around for: half the limit is not reached
                        assertTrue("$what, on whole pixels: $off", off < limit * 0.5f)
                    } else {
                        val nearby = RenderComparison.pictureErrorNearby(base, snapped, w, h, picture, left, top, right, bottom)
                        assertTrue("$what, on whole pixels: off by $off, looking around $nearby", nearby <= limit)
                    }
                    if (boxWidth > 500f || step > 1) continue

                    // A pixel further right and down, whatever is printed there: it counts as
                    // shown, and looking around finds it, all of it.
                    val beside = RenderComparison.layOver(base, w, h, picture, left + 1f, top + 1f, right + 1f, bottom + 1f)
                    assertTrue("$what, a pixel beside", RenderComparison.pictureErrorNearby(base, beside, w, h, picture, left, top, right, bottom) <= limit)
                    val found = RenderComparison.pictureErrorNearby(base, beside, w, h, picture, left, top, right, bottom, enough = 0f)
                    assertTrue("$what, a pixel beside, looked for: $found", found < 0.02f)
                    // and nearly all of one that is three quarters of a pixel off one way and a quarter the other
                    val between = RenderComparison.layOver(base, w, h, picture, left - 0.75f, top + 0.25f, right - 0.75f, bottom + 0.25f)
                    val nearly = RenderComparison.pictureErrorNearby(base, between, w, h, picture, left, top, right, bottom, enough = 0f)
                    assertTrue("$what, between two places looked at: $nearly", nearly < limit * 0.5f)
                }
            }
        }
    }

    @Test
    fun aSignatureIsAsCloseInOneSizeAsInTheNext() {
        // The regression test for comparing in the cells of a grid, as this was first done.
        // Where the long stroke under a signature fell on the border between two rows of
        // cells – which depends on nothing but how large the signature is drawn – half a
        // pixel was enough to move the whole stroke from one row to the next: off by a
        // quarter, in one size out of ten. Real renderers showed it; the app's limit is 30 %.
        // So: the same signature in sixty sizes half a pixel apart, drawn on whole pixels and
        // drawn half a pixel beside its place. No size may stand out.
        val picture = pen()
        var worst = 0f
        var worstAt = ""
        for (step in 0 until 60) {
            val boxWidth = 470f + step * 0.5f
            val boxHeight = boxWidth * picture.height / picture.width
            val w = boxWidth.toInt() + 90
            val h = boxHeight.toInt() + 90
            val base = page(w, h)
            val left = 32.3f
            val top = 32.6f
            val right = left + boxWidth
            val bottom = top + boxHeight
            fun whole(v: Float) = Math.round(v).toFloat()
            val drawings = listOf(
                "on whole pixels" to RenderComparison.layOver(base, w, h, picture, whole(left), whole(top), whole(right), whole(bottom)),
                "half a pixel beside" to RenderComparison.layOver(base, w, h, picture, left + 0.5f, top + 0.5f, right + 0.5f, bottom + 0.5f),
            )
            for ((how, drawn) in drawings) {
                val off = RenderComparison.pictureError(base, drawn, w, h, picture, left, top, right, bottom)
                if (off > worst) {
                    worst = off
                    worstAt = "$boxWidth pixels wide, $how"
                }
            }
        }
        // (with the grid: 0.28, at 495.5 pixels)
        assertTrue("furthest off: $worst at $worstAt", worst < 0.1f)
    }

    @Test
    fun aLineBesideAPrintedLineIsFoundAPixelFurtherOn() {
        // What looking around is for. The stroke under a signature lies just above a printed
        // line; the renderer draws the signature one pixel lower, and most of the stroke is
        // now on the printed line, where dark ink adds nothing. Compared in place, that
        // stroke has all but vanished. It is the same signature, one pixel down.
        val picture = pen()
        val boxWidth = 738f
        val boxHeight = boxWidth * picture.height / picture.width
        val w = boxWidth.toInt() + 70
        val h = boxHeight.toInt() + 70
        val left = 32f
        val top = 32f
        val right = left + boxWidth
        val bottom = top + boxHeight
        // the stroke is drawn about two pixels thick around this row; the printed line begins right under its middle
        val stroke = Math.round(top + boxHeight * 0.9f)
        val base = page(w, h)
        fill(base, w, 10, stroke + 1, w - 10, stroke + 5, 0xFF10186E.toInt())
        val exact = RenderComparison.layOver(base, w, h, picture, left, top, right, bottom)
        val lower = RenderComparison.layOver(base, w, h, picture, left, top + 1f, right, bottom + 1f)
        val inPlace = RenderComparison.pictureError(base, lower, w, h, picture, left, top, right, bottom)
        // the same shift where nothing is printed costs far less
        val plain = page(w, h)
        val onPlain = RenderComparison.pictureError(
            plain, RenderComparison.layOver(plain, w, h, picture, left, top + 1f, right, bottom + 1f), w, h, picture, left, top, right, bottom,
        )
        assertTrue("a pixel lower on plain paper: $onPlain", onPlain < 0.12f)
        assertTrue("a pixel lower onto a printed line: $inPlace, on plain paper $onPlain", inPlace > onPlain * 1.5f)
        assertEquals(0f, RenderComparison.pictureError(base, exact, w, h, picture, left, top, right, bottom), 0f)
        val nearby = RenderComparison.pictureErrorNearby(base, lower, w, h, picture, left, top, right, bottom, enough = 0f)
        assertTrue("a pixel further down it is all there ($nearby)", nearby < 0.02f)
        // looking around is only done when it can change the answer
        assertEquals(inPlace, RenderComparison.pictureErrorNearby(base, lower, w, h, picture, left, top, right, bottom, enough = 0.9f), 0f)
        // and it reaches one pixel, not three
        val far = RenderComparison.layOver(base, w, h, picture, left + 3f, top + 3f, right + 3f, bottom + 3f)
        val inPlaceFar = RenderComparison.pictureError(base, far, w, h, picture, left, top, right, bottom)
        val notFound = RenderComparison.pictureErrorNearby(base, far, w, h, picture, left, top, right, bottom, enough = 0f)
        assertTrue("three pixels off is two pixels off after looking: $notFound of $inPlaceFar", notFound > 0.15f && notFound < inPlaceFar)
    }

    @Test
    fun aPageThatIsNotWholePointsIsLookedAtBothWaysARendererMayDrawIt() {
        // A4 is 595.276 x 841.89 points; Android's renderer calls it 595 x 841.
        val a4 = RenderComparison.placesAsDrawn(480f, 760f, 580f, 800f, 595.276f, 841.89f, 595f, 841f, 1f)
        assertEquals(2, a4.size)
        // first as fitted into what the renderer reports: everything nearer the top left corner, most where it is furthest from it
        assertEquals(480f * 595f / 595.276f, a4[0][0], 0.001f)
        assertEquals(760f * 841f / 841.89f, a4[0][1], 0.001f)
        assertEquals(580f * 595f / 595.276f, a4[0][2], 0.001f)
        assertEquals(800f * 841f / 841.89f, a4[0][3], 0.001f)
        assertTrue("most of a point at the bottom of the page: ${a4[0][3]}", a4[0][3] < 799.2f)
        // then true to size, where the file says
        assertArrayEquals(floatArrayOf(480f, 760f, 580f, 800f), a4[1], 0f)

        // a page of whole points: one place, where the file says
        val letter = RenderComparison.placesAsDrawn(480f, 700f, 580f, 740f, 612f, 792f, 612f, 792f, 1f)
        assertEquals(1, letter.size)
        assertArrayEquals(floatArrayOf(480f, 700f, 580f, 740f), letter[0], 0f)

        // a page with a unit of its own, two points to the unit, that comes out in whole points: one place again
        val unit = RenderComparison.placesAsDrawn(100f, 200f, 150f, 220f, 300f, 400f, 600f, 800f, 2f)
        assertEquals(1, unit.size)
        assertArrayEquals(floatArrayOf(200f, 400f, 300f, 440f), unit[0], 0f)
        // and one that does not
        val unitA4 = RenderComparison.placesAsDrawn(100f, 200f, 150f, 220f, 297.638f, 420.945f, 595f, 841f, 2f)
        assertEquals(2, unitA4.size)
        assertEquals(220f * 841f / 420.945f, unitA4[0][3], 0.001f)
        assertArrayEquals(floatArrayOf(200f, 400f, 300f, 440f), unitA4[1], 0f)

        // nothing sensible known about the page: where the file says
        for (odd in listOf(0f, -5f, Float.NaN)) {
            val places = RenderComparison.placesAsDrawn(1f, 2f, 3f, 4f, odd, 841.89f, 595f, 841f, 1f)
            assertEquals(1, places.size)
            assertArrayEquals(floatArrayOf(1f, 2f, 3f, 4f), places[0], 0f)
            assertEquals(1, RenderComparison.placesAsDrawn(1f, 2f, 3f, 4f, 595.276f, 841.89f, 595f, odd, 1f).size)
        }
    }

    @Test
    fun aSignatureInTheCornerOfAnA4PageIsFoundWhicheverWayTheRendererDrawsThePage() {
        // The regression test for a signature that was looked for where the file says and
        // nowhere else. A small signature in the bottom right corner of an A4 page – where
        // signatures go – drawn 8 pixels to the point, as the check draws it: a renderer that
        // fits the page into 595 x 841 points puts it seven pixels higher and two further
        // left than one that draws the page true to size. Looking a pixel around does not
        // reach that far.
        val picture = pen()
        val limit = RenderComparison.PICTURE_TOLERANCE
        val scale = 8f
        val places = RenderComparison.placesAsDrawn(516f, 812f, 580f, 812f + 64f * picture.height / picture.width, 595.276f, 841.89f, 595f, 841f, 1f)
        val fromX = places.minOf { it[0] } - 4f
        val fromY = places.minOf { it[1] } - 4f
        val w = kotlin.math.ceil((places.maxOf { it[2] } + 4f - fromX) * scale).toInt()
        val h = kotlin.math.ceil((places.maxOf { it[3] } + 4f - fromY) * scale).toInt()
        fun pixels(place: FloatArray) = floatArrayOf((place[0] - fromX) * scale, (place[1] - fromY) * scale, (place[2] - fromX) * scale, (place[3] - fromY) * scale)
        val apart = (places[1][3] - places[0][3]) * scale
        assertTrue("the two places are $apart pixels apart", apart > 6.5f && apart < 7.5f)
        fun whole(v: Float) = Math.round(v).toFloat()
        for ((ground, base) in listOf("plain paper" to page(w, h), "print" to printed(w, h))) {
            for ((how, drawnAt) in listOf("fitted into whole points" to 0, "true to size" to 1)) {
                val at = pixels(places[drawnAt])
                val drawn = RenderComparison.layOver(base, w, h, picture, whole(at[0]), whole(at[1]), whole(at[2]), whole(at[3]))
                val seen = places.map { place ->
                    val p = pixels(place)
                    RenderComparison.pictureErrorNearby(base, drawn, w, h, picture, p[0], p[1], p[2], p[3])
                }
                assertTrue("on $ground, drawn $how: found there (${seen[drawnAt]})", seen[drawnAt] <= limit)
                assertTrue("on $ground, drawn $how: and only there (${seen[1 - drawnAt]})", seen[1 - drawnAt] > limit * 1.5f)
            }
            // a signature that is in neither place – as far again beyond the first – is not shown
            val first = pixels(places[0])
            val beyondX = first[0] - pixels(places[1])[0]
            val beyondY = first[1] - pixels(places[1])[1]
            val lost = RenderComparison.layOver(base, w, h, picture, first[0] + beyondX, first[1] + beyondY, first[2] + beyondX, first[3] + beyondY)
            for (place in places) {
                val p = pixels(place)
                val off = RenderComparison.pictureErrorNearby(base, lost, w, h, picture, p[0], p[1], p[2], p[3])
                assertTrue("on $ground, drawn in neither place: $off", off > limit * 1.5f)
            }
        }
    }

    @Test
    fun aPictureIsMeasuredWhereItFitsBestAndNotInTheFirstPlaceThatWillDo() {
        // The regression test for taking the first place in which a picture was close enough.
        // A fine pen in the upper half of an A4 page, drawn 8 pixels to the point as the check
        // draws it. Up here the two places a renderer may draw it are not seven pixels apart,
        // as in the far corner, but two – near enough for the picture to pass where it is not.
        val picture = pen()
        val limit = RenderComparison.PICTURE_TOLERANCE
        val scale = 8f
        val places = RenderComparison.placesAsDrawn(121f, 230f, 213f, 230f + 92f * picture.height / picture.width, 595.276f, 841.89f, 595f, 841f, 1f)
        assertEquals(2, places.size)
        val fromX = places.minOf { it[0] } - 4f
        val fromY = places.minOf { it[1] } - 4f
        val w = kotlin.math.ceil((places.maxOf { it[2] } + 4f - fromX) * scale).toInt()
        val h = kotlin.math.ceil((places.maxOf { it[3] } + 4f - fromY) * scale).toInt()
        val inPixels = places.map { floatArrayOf((it[0] - fromX) * scale, (it[1] - fromY) * scale, (it[2] - fromX) * scale, (it[3] - fromY) * scale) }
        val apart = inPixels[1][1] - inPixels[0][1]
        assertTrue("the two places are $apart pixels apart", apart > 1.5f && apart < 2.5f)
        fun whole(v: Float) = Math.round(v).toFloat()
        val base = page(w, h)
        for ((how, drawnAt) in listOf("fitted into whole points" to 0, "true to size" to 1)) {
            val at = inPixels[drawnAt]
            val drawn = RenderComparison.layOver(base, w, h, picture, whole(at[0]), whole(at[1]), whole(at[2]), whole(at[3]))
            val each = inPixels.map { p -> RenderComparison.pictureError(base, drawn, w, h, picture, p[0], p[1], p[2], p[3]) }
            // the trap: in the other place it would pass as well – several times as far off
            assertTrue("drawn $how, looked for in the other place: ${each[1 - drawnAt]}", each[1 - drawnAt] <= limit)
            assertTrue("drawn $how: $each", each[1 - drawnAt] > each[drawnAt] * 3f)
            val seen = RenderComparison.lookForPicture(base, drawn, w, h, picture, inPixels)
            assertEquals("drawn $how: found there", drawnAt, seen.place)
            assertEquals("and measured there", each[drawnAt], seen.off, 0f)
            assertTrue("with room to spare: ${seen.off}", seen.off < limit * 0.25f)
            assertEquals("without looking around", seen.off, seen.offWherePlaced, 0f)
            // whichever of the two places is named first
            val turnedAround = RenderComparison.lookForPicture(base, drawn, w, h, picture, inPixels.reversed())
            assertEquals(1 - drawnAt, turnedAround.place)
            assertEquals(seen.off, turnedAround.off, 0f)
        }

        // In no place close enough: a pixel around each is looked at, and what is found there
        // counts. The signature of aLineBesideAPrintedLineIsFoundAPixelFurtherOn, a pixel
        // below the second of two places that are seven pixels apart.
        val boxWidth = 738f
        val boxHeight = boxWidth * picture.height / picture.width
        val w2 = boxWidth.toInt() + 70
        val h2 = boxHeight.toInt() + 70
        val there = floatArrayOf(32f, 39f, 32f + boxWidth, 39f + boxHeight)
        val notThere = floatArrayOf(30f, 32f, 30f + boxWidth, 32f + boxHeight)
        val stroke = Math.round(there[1] + boxHeight * 0.9f)
        val lined = page(w2, h2)
        fill(lined, w2, 10, stroke + 1, w2 - 10, stroke + 5, 0xFF10186E.toInt())
        val lower = RenderComparison.layOver(lined, w2, h2, picture, there[0], there[1] + 1f, there[2], there[3] + 1f)
        val inPlace = RenderComparison.pictureError(lined, lower, w2, h2, picture, there[0], there[1], there[2], there[3])
        val elsewhere = RenderComparison.pictureError(lined, lower, w2, h2, picture, notThere[0], notThere[1], notThere[2], notThere[3])
        assertTrue("a pixel lower onto a printed line: $inPlace; seven pixels away: $elsewhere", inPlace > 0.1f && elsewhere > limit * 2f)
        for (both in listOf(listOf(notThere, there), listOf(there, notThere))) {
            // (asked to find it exactly, so that it does not stop at the first step that is near enough)
            val found = RenderComparison.lookForPicture(lined, lower, w2, h2, picture, both, enough = 0f)
            assertSame("found a pixel from where it is", there, both[found.place])
            assertTrue("all of it: ${found.off}", found.off < 0.02f)
            assertEquals("where it was placed it was this far off", inPlace, found.offWherePlaced, 0f)
            // asked for less, it stops as soon as it has that
            val nearEnough = RenderComparison.lookForPicture(lined, lower, w2, h2, picture, both, enough = 0.08f)
            assertSame(there, both[nearEnough.place])
            assertTrue("near enough: ${nearEnough.off}", nearEnough.off <= 0.08f && nearEnough.off >= found.off)
            assertEquals(inPlace, nearEnough.offWherePlaced, 0f)
            // and when that is close enough, nothing more is looked at
            val taken = RenderComparison.lookForPicture(lined, lower, w2, h2, picture, both, enough = 0.9f)
            assertSame(there, both[taken.place])
            assertEquals(inPlace, taken.off, 0f)
            assertEquals(inPlace, taken.offWherePlaced, 0f)
        }

        // In neither place, nor within a pixel of one: not shown – and the figure is that of
        // the place where it came nearest, as looking around each on its own gives it.
        val lost = RenderComparison.layOver(lined, w2, h2, picture, there[0] + 4f, there[1] + 4f, there[2] + 4f, there[3] + 4f)
        val each = listOf(notThere, there).map { RenderComparison.pictureErrorNearby(lined, lost, w2, h2, picture, it[0], it[1], it[2], it[3]) }
        val missed = RenderComparison.lookForPicture(lined, lost, w2, h2, picture, listOf(notThere, there))
        assertTrue("four pixels from the nearer place: $each", each[1] > limit * 1.25f && each[0] > each[1])
        assertEquals(1, missed.place)
        assertEquals(each[1], missed.off, 0f)
        assertEquals(
            RenderComparison.pictureError(lined, lost, w2, h2, picture, there[0], there[1], there[2], there[3]), missed.offWherePlaced, 0f,
        )
        assertTrue("looking around brought it nearer, not near: $missed", missed.off < missed.offWherePlaced)

        // One place is looked at as it always was; of two in which the picture fits equally
        // well the first is named; and there has to be a place.
        val one = RenderComparison.lookForPicture(lined, lower, w2, h2, picture, listOf(there))
        assertEquals(0, one.place)
        assertEquals(RenderComparison.pictureErrorNearby(lined, lower, w2, h2, picture, there[0], there[1], there[2], there[3]), one.off, 0f)
        assertEquals(inPlace, one.offWherePlaced, 0f)
        assertEquals(0, RenderComparison.lookForPicture(lined, lower, w2, h2, picture, listOf(there, there.clone())).place)
        assertEquals(0, RenderComparison.lookForPicture(lined, lost, w2, h2, picture, listOf(notThere, notThere.clone())).place)
        try {
            RenderComparison.lookForPicture(lined, lower, w2, h2, picture, emptyList())
            org.junit.Assert.fail("nowhere to look")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun aSignatureThatIsTurnedMovedResizedOrPartlyHiddenIsNotThatSignature() {
        val picture = pen()
        val limit = RenderComparison.PICTURE_TOLERANCE
        for (boxWidth in checkedWidths) {
            val boxHeight = boxWidth * picture.height / picture.width
            val w = boxWidth.toInt() + 70
            val h = boxHeight.toInt() + 70
            for ((ground, base) in listOf("plain paper" to page(w, h), "print" to printed(w, h))) {
                val left = 32.4f
                val top = 32.7f
                val right = left + boxWidth
                val bottom = top + boxHeight
                fun off(after: IntArray) = RenderComparison.pictureError(base, after, w, h, picture, left, top, right, bottom)
                fun drawn(image: StampImage, l: Float = left, t: Float = top, r: Float = right, b: Float = bottom) =
                    RenderComparison.layOver(base, w, h, image, l, t, r, b)
                val exact = drawn(picture)
                assertEquals(0f, off(exact), 0f)
                val cx = (left + right) / 2f
                val cy = (top + bottom) / 2f
                val third = exact.clone()
                for (y in 0 until h) for (x in 0 until (left + boxWidth / 3f).toInt()) third[y * w + x] = base[y * w + x]
                val wrong = linkedMapOf(
                    "not drawn" to base.clone(),
                    "mirrored" to drawn(turned(picture, mirror = true, upsideDown = false)),
                    "upside down" to drawn(turned(picture, mirror = false, upsideDown = true)),
                    "a thirtieth of its width further right" to drawn(picture, left + boxWidth / 30f, top, right + boxWidth / 30f, bottom),
                    "a tenth of its height further down" to drawn(picture, left, top + boxHeight / 10f, right, bottom + boxHeight / 10f),
                    "a fifth larger" to drawn(picture, cx - boxWidth * 0.6f, cy - boxHeight * 0.6f, cx + boxWidth * 0.6f, cy + boxHeight * 0.6f),
                    "a fifth smaller" to drawn(picture, cx - boxWidth * 0.4f, cy - boxHeight * 0.4f, cx + boxWidth * 0.4f, cy + boxHeight * 0.4f),
                    "somebody else's signature" to drawn(pen(turns = 47f)),
                    "a third of it hidden" to third,
                )
                for ((what, after) in wrong) {
                    val value = off(after)
                    assertTrue("${boxWidth.toInt()} pixels wide on $ground, $what: $value", value > limit * 1.25f)
                    // however kindly a pixel around is looked at (tried where it is closest, and not everywhere: it takes time)
                    if (boxWidth < 500f && ground == "print" && what in setOf("mirrored", "a thirtieth of its width further right", "a third of it hidden")) {
                        val nearby = RenderComparison.pictureErrorNearby(base, after, w, h, picture, left, top, right, bottom)
                        assertTrue("$what, looked for a pixel around: $nearby", nearby > limit * 1.2f && nearby <= value)
                    }
                }
                assertEquals(1f, off(wrong["not drawn"]!!), 0.001f)
            }
        }
    }

    @Test
    fun whereNothingCanBeToldNothingIsClaimed() {
        val w = 100
        val h = 60
        val base = printed(w, h)
        val picture = stamp(60, 30)
        // a box without a size, or outside the drawing: the picture is not there
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, picture, 10f, 10f, 10f, 40f), 0f)
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, picture, 10f, 40f, 70f, 40f), 0f)
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, picture, 300f, 300f, 360f, 330f), 0f)
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, picture, Float.NaN, 10f, 70f, 40f), 0f)

        // A picture with nothing to see in it adds nothing to the page. Whether it is there
        // cannot be read off a drawing, and nobody would miss it: this counts as shown.
        val nothing = StampImage(60, 30, IntArray(60 * 30) { 0x001A237E })
        assertEquals(0f, RenderComparison.pictureError(base, base.clone(), w, h, nothing, 20f, 15f, 80f, 45f), 0f)
        // a faint one is still a picture, and is missed when it is not drawn
        val faint = StampImage(60, 30, IntArray(60 * 30) { 0x281A237E })
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, faint, 20f, 15f, 80f, 45f), 0.001f)
        val shown = RenderComparison.layOver(base, w, h, faint, 20f, 15f, 80f, 45f)
        assertEquals(0f, RenderComparison.pictureError(base, shown, w, h, faint, 20f, 15f, 80f, 45f), 0f)

        // a picture partly beyond the edge of the drawing is judged by the part that is in it
        val edge = RenderComparison.layOver(base, w, h, picture, 70f, 40f, 130f, 70f)
        assertEquals(0f, RenderComparison.pictureError(base, edge, w, h, picture, 70f, 40f, 130f, 70f), 0f)
        assertEquals(1f, RenderComparison.pictureError(base, base.clone(), w, h, picture, 70f, 40f, 130f, 70f), 0.001f)

        try {
            RenderComparison.pictureError(base, IntArray(10), w, h, picture, 0f, 0f, 10f, 10f)
            org.junit.Assert.fail("drawings of different sizes cannot be compared")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }
}
