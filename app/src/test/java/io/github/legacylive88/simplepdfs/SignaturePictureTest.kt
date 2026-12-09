package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.sign.SignaturePicture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Making a signature out of a picture.
 *
 * The pictures are made here, so that what is paper and what is ink in them is known exactly:
 * a pen stroke on a sheet that is lit unevenly, in warm light, partly in shadow and grainy,
 * the way a phone photographs a sheet of paper on a table.
 */
class SignaturePictureTest {

    private val ink = 0x1A237E

    /** How much of a pixel the stroke covers: a wave across the middle of the picture. */
    private class Stroke(val from: Int, val to: Int, val middle: Double, val swing: Double, val halfWidth: Double) {
        private val period = (to - from) / 2.5

        fun cover(x: Int, y: Int): Double {
            if (x < from - halfWidth - 2 || x > to + halfWidth + 2) return 0.0
            val phase = (x - from) * 2 * PI / period
            val wave = middle + swing * sin(phase)
            val slope = swing * 2 * PI / period * cos(phase)
            var distance = abs(y - wave) / sqrt(1 + slope * slope)
            // round ends
            if (x < from) distance = max(distance, (from - x).toDouble())
            if (x > to) distance = max(distance, (x - to).toDouble())
            return (halfWidth + 0.5 - distance).coerceIn(0.0, 1.0)
        }

        val left: Int get() = (from - halfWidth).toInt()
        val right: Int get() = (to + halfWidth).toInt()
        val top: Int get() = (middle - swing - halfWidth).toInt()
        val bottom: Int get() = (middle + swing + halfWidth).toInt()
    }

    /** The same numbers every time, spread evenly over -1..1. */
    private class Grain(seed: Long) {
        private var state = seed
        fun next(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33).toInt() % 20001) / 10000.0 - 1.0
        }
    }

    /**
     * A photo of [stroke] in [inkColour] on white paper.
     *
     * @param light how bright each of red, green and blue is at a place, 0 to 1
     * @param grain how much each pixel is off, in levels of 255
     */
    private fun photo(
        width: Int, height: Int, stroke: Stroke?, inkColour: Int = ink, grain: Double = 3.0,
        light: (x: Int, y: Int) -> DoubleArray = { _, _ -> doubleArrayOf(0.92, 0.92, 0.92) },
    ): StampImage {
        val noise = Grain(7)
        val pixels = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val cover = stroke?.cover(x, y) ?: 0.0
            val l = light(x, y)
            var pixel = 0xFF shl 24
            for (c in 0 until 3) {
                val shift = 16 - 8 * c
                val surface = 255.0 * (1 - cover) + ((inkColour shr shift) and 0xFF) * cover
                val value = (surface * l[c] + noise.next() * grain).toInt().coerceIn(0, 255)
                pixel = pixel or (value shl shift)
            }
            pixels[y * width + x] = pixel
        }
        return StampImage(width, height, pixels)
    }

    private fun alpha(image: StampImage, x: Int, y: Int) = image.pixels[y * image.width + x] ushr 24

    /**
     * Where in the photo the cut-out [made] lies: the place, near the middle of what the
     * stroke and the size of the cut-out suggest, at which its opacity fits the stroke best.
     * Returns how far its top-left corner is from the photo's, across and down.
     */
    private fun whereCut(made: StampImage, stroke: Stroke): IntArray {
        val guessX = stroke.left - (made.width - (stroke.right - stroke.left + 1)) / 2
        val guessY = stroke.top - (made.height - (stroke.bottom - stroke.top + 1)) / 2
        var best = Double.MAX_VALUE
        val at = intArrayOf(guessX, guessY)
        for (oy in -6..6) for (ox in -6..6) {
            var off = 0.0
            var y = 0
            while (y < made.height) {
                var x = 0
                while (x < made.width) {
                    off += abs(alpha(made, x, y) / 255.0 - stroke.cover(x + guessX + ox, y + guessY + oy))
                    x += 3
                }
                y += 3
            }
            if (off < best) {
                best = off
                at[0] = guessX + ox
                at[1] = guessY + oy
            }
        }
        return at
    }

    private fun channels(pixel: Int) = intArrayOf((pixel shr 16) and 0xFF, (pixel shr 8) and 0xFF, pixel and 0xFF)

    private fun assertColour(what: String, expected: Int, actual: Int, tolerance: Int) {
        val e = channels(expected)
        val a = channels(actual)
        for (c in 0 until 3) {
            assertTrue("$what: expected #%06X but was #%06X".format(expected and 0xFFFFFF, actual and 0xFFFFFF), abs(e[c] - a[c]) <= tolerance)
        }
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    fun thePaperGoesAndTheInkStaysWhateverTheLight() {
        val stroke = Stroke(from = 200, to = 700, middle = 300.0, swing = 80.0, halfWidth = 4.0)
        // warm light that fades to the right, and the shadow of a hand across the lower right
        val source = photo(900, 600, stroke, grain = 4.0) { x, y ->
            val fade = 0.95 - 0.25 * x / 900.0
            val shadow = if (x + y > 900) 0.7 else 1.0
            doubleArrayOf(fade * shadow, fade * shadow * 0.97, fade * shadow * 0.86)
        }
        val before = source.pixels.copyOf()
        val made = SignaturePicture.make(source, removePaper = true)!!
        assertArrayEquals("the chosen picture itself is left alone", before, source.pixels)

        // cut down to the ink, with a little air around it
        val margin = 15
        assertEquals((stroke.right - stroke.left + 1 + 2 * margin).toDouble(), made.width.toDouble(), 8.0)
        assertEquals((stroke.bottom - stroke.top + 1 + 2 * margin).toDouble(), made.height.toDouble(), 8.0)
        val (dx, dy) = whereCut(made, stroke)

        var paper = 0
        var paperLeft = 0
        var inkPixels = 0
        var inkSolid = 0
        var lighter = 0
        for (y in 0 until made.height) for (x in 0 until made.width) {
            // the most the stroke covers of any pixel a few pixels around this one
            var near = 0.0
            for (oy in -4..4) for (ox in -4..4) near = max(near, stroke.cover(x + dx + ox, y + dy + oy))
            val a = alpha(made, x, y)
            if (near == 0.0) {
                paper++
                if (a > 12) paperLeft++
            } else if (stroke.cover(x + dx - 1, y + dy) == 1.0 && stroke.cover(x + dx + 1, y + dy) == 1.0 &&
                stroke.cover(x + dx, y + dy - 1) == 1.0 && stroke.cover(x + dx, y + dy + 1) == 1.0
            ) {
                inkPixels++
                if (a >= 225) inkSolid++
                // and it has the colour of the ink, not the colour the light gave it
                val pixel = made.pixels[y * made.width + x]
                // how far into the light this is from the edge of the shadow, across plus down
                val lit = 900 - (x + dx + y + dy)
                if (lit in 0..8) {
                    // Where the stroke crosses the sharp edge of the shadow, the nearest paper
                    // on one side of these few pixels is all in shadow, and they are taken to
                    // lie in it: their ink comes out lighter, by no more than the shadow is
                    // dark. A known limit (FEATURES, section 11); it must stay this small.
                    val got = channels(pixel)
                    val want = channels(ink)
                    var off = false
                    for (c in 0 until 3) {
                        assertTrue(
                            "ink at $x,$y, where the stroke leaves the shadow: #%06X".format(pixel and 0xFFFFFF),
                            got[c] >= want[c] - 30 && got[c] <= want[c] / 0.7 + 30,
                        )
                        if (abs(got[c] - want[c]) > 30) off = true
                    }
                    if (off) lighter++
                } else {
                    assertColour("ink at $x,$y", ink, pixel, 30)
                }
            }
        }
        assertTrue("there is paper around the ink ($paper pixels)", paper > made.width * made.height / 2)
        assertEquals("paper that is still to be seen, in light and in shadow", 0, paperLeft)
        assertTrue("the stroke was found ($inkPixels pixels)", inkPixels > 1500)
        assertEquals("ink that is not solid", inkPixels, inkSolid)
        assertTrue("ink that is lighter where the stroke leaves the shadow: $lighter pixels", lighter <= 30)
    }

    @Test
    fun whatIsMadeLooksLikeThePhotoOnEvenPaper() {
        val stroke = Stroke(from = 120, to = 520, middle = 160.0, swing = 60.0, halfWidth = 3.0)
        for ((name, colour) in listOf("blue ink" to 0x1A237E, "black ink" to 0x101010, "red ink" to 0xC62828, "pencil" to 0x8A8A8A)) {
            val source = photo(640, 320, stroke, inkColour = colour, grain = 0.0) { x, _ ->
                val fade = 0.9 - 0.2 * x / 640.0
                doubleArrayOf(fade, fade, fade)
            }
            val made = SignaturePicture.make(source, removePaper = true)!!
            val (dx, dy) = whereCut(made, stroke)
            // laid on white, every pixel is what the photo shows there once the light is taken out
            var worst = 0
            var sum = 0L
            for (y in 0 until made.height) for (x in 0 until made.width) {
                val cover = stroke.cover(x + dx, y + dy)
                val p = made.pixels[y * made.width + x]
                val a = (p ushr 24) / 255.0
                val shown = channels(p)
                for (c in 0 until 3) {
                    val want = 255.0 * (1 - cover) + ((colour shr (16 - 8 * c)) and 0xFF) * cover
                    val got = shown[c] * a + 255.0 * (1 - a)
                    val off = abs(want - got).toInt()
                    sum += off
                    // only what is all but paper may be dropped: the faintest edge of a stroke
                    if (off > worst) worst = off
                }
            }
            val average = sum.toDouble() / (made.width * made.height * 3)
            assertTrue("$name: on average ${"%.2f".format(average)} levels off", average < 1.0)
            // What is dropped is what the ink covers so thinly that it is no darker than
            // paper can be (an eighth darker than white): the outermost fringe of a stroke.
            val parts = channels(colour)
            val darkness = 1 - (0.299 * parts[0] + 0.587 * parts[1] + 0.114 * parts[2]) / 255
            val fringe = 0.12 / darkness * (255 - parts.min()) + 8
            assertTrue("$name: at worst $worst levels off, where a fringe may be off by ${fringe.toInt()}", worst <= fringe)
        }
    }

    @Test
    fun aGrainyPhotoLeavesNoSpecks() {
        val stroke = Stroke(from = 150, to = 650, middle = 250.0, swing = 70.0, halfWidth = 4.0)
        for (grain in listOf(0.0, 4.0, 9.0, 14.0)) {
            val source = photo(800, 500, stroke, grain = grain) { _, _ -> doubleArrayOf(0.8, 0.8, 0.8) }
            val made = SignaturePicture.make(source, removePaper = true)
            assertNotNull("grain of $grain", made)
            made!!
            val (dx, dy) = whereCut(made, stroke)
            assertEquals("grain of $grain: the cut-out is the stroke", (stroke.right - stroke.left + 31).toDouble(), made.width.toDouble(), 10.0)
            var specks = 0
            var solid = 0
            var core = 0
            for (y in 0 until made.height) for (x in 0 until made.width) {
                var near = 0.0
                for (oy in -3..3) for (ox in -3..3) near = max(near, stroke.cover(x + dx + ox, y + dy + oy))
                val a = alpha(made, x, y)
                if (near == 0.0 && a > 40) specks++
                if (stroke.cover(x + dx, y + dy) == 1.0) {
                    core++
                    if (a >= 200) solid++
                }
            }
            assertEquals("grain of $grain: specks on the paper", 0, specks)
            assertTrue("grain of $grain: the stroke is still solid ($solid of $core)", solid >= core * 98 / 100)
        }
    }

    @Test
    fun aThickMarkerOnASmallPictureHasNoHoles() {
        val stroke = Stroke(from = 40, to = 260, middle = 60.0, swing = 28.0, halfWidth = 8.0)
        val source = photo(300, 120, stroke, inkColour = 0x101010, grain = 2.0)
        val made = SignaturePicture.make(source, removePaper = true)!!
        val (dx, dy) = whereCut(made, stroke)
        var core = 0
        for (y in 0 until made.height) for (x in 0 until made.width) {
            if (stroke.cover(x + dx, y + dy) == 1.0 && stroke.cover(x + dx + 2, y + dy) == 1.0 && stroke.cover(x + dx - 2, y + dy) == 1.0) {
                core++
                assertTrue("the middle of the stroke is solid at $x,$y (${alpha(made, x, y)})", alpha(made, x, y) >= 225)
            }
        }
        assertTrue(core > 1000)
    }

    @Test
    fun whatCannotBeSeenTakesTheColourOfTheInkBesideIt() {
        val stroke = Stroke(from = 100, to = 500, middle = 150.0, swing = 50.0, halfWidth = 3.0)
        val made = SignaturePicture.make(photo(600, 300, stroke, grain = 2.0), removePaper = true)!!
        // A viewer that scales the signature blends colours without looking at opacity. Were
        // the paper's pixels white or black underneath, the strokes would get a rim.
        for (i in made.pixels.indices) {
            val p = made.pixels[i]
            assertColour("pixel $i (opacity ${p ushr 24})", ink, p, 40)
        }
        // and the same picture always gives the same signature, pixel for pixel
        val again = SignaturePicture.make(photo(600, 300, stroke, grain = 2.0), removePaper = true)!!
        assertEquals(made.width, again.width)
        assertArrayEquals(made.pixels, again.pixels)
    }

    @Test
    fun aPictureThatIsSeeThroughAlreadyIsUsedAsItIs() {
        // a signature saved without a background: black where nothing is, as such files often are
        val stroke = Stroke(from = 60, to = 340, middle = 80.0, swing = 30.0, halfWidth = 3.0)
        val w = 400
        val h = 160
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val a = (stroke.cover(x, y) * 255).toInt()
            pixels[y * w + x] = if (a == 0) 0 else (a shl 24) or 0x7B1FA2
        }
        val source = StampImage(w, h, pixels)
        assertTrue(SignaturePicture.hasTransparency(source))
        assertFalse(SignaturePicture.hasTransparency(photo(200, 100, null)))

        val made = SignaturePicture.make(source, removePaper = false)!!
        // cut to what can be seen, exactly
        var left = w
        var right = -1
        var top = h
        var bottom = -1
        for (y in 0 until h) for (x in 0 until w) if ((pixels[y * w + x] ushr 24) >= 8) {
            left = min(left, x); right = max(right, x); top = min(top, y); bottom = max(bottom, y)
        }
        assertEquals(right - left + 1, made.width)
        assertEquals(bottom - top + 1, made.height)
        for (y in 0 until made.height) for (x in 0 until made.width) {
            val was = pixels[(y + top) * w + x + left]
            val now = made.pixels[y * made.width + x]
            assertEquals("opacity at $x,$y", was ushr 24, now ushr 24)
            // what could be seen is untouched; what could not has the ink's colour now
            assertEquals("colour at $x,$y", 0x7B1FA2, now and 0xFFFFFF)
        }
    }

    @Test
    fun aPhotoCanAlsoBeUsedWithItsPaper() {
        val source = photo(300, 200, Stroke(60, 240, 100.0, 40.0, 3.0), grain = 0.0)
        val made = SignaturePicture.make(source, removePaper = false)!!
        assertEquals(300, made.width)
        assertEquals(200, made.height)
        assertArrayEquals(source.pixels, made.pixels)
    }

    @Test
    fun aPictureWithoutASignatureGivesNone() {
        val uneven: (Int, Int) -> DoubleArray = { x, y -> val f = 0.95 - 0.3 * (x + y) / 1400.0; doubleArrayOf(f, f, f * 0.9) }
        assertNull("blank paper", SignaturePicture.make(photo(800, 600, null, grain = 5.0, light = uneven), removePaper = true))
        assertNull("blank paper, in the dark", SignaturePicture.make(photo(400, 300, null, grain = 2.0) { _, _ -> doubleArrayOf(0.2, 0.2, 0.2) }, true))
        // a dot is not a signature
        val dot = photo(800, 600, null, grain = 0.0)
        for (y in 300..302) for (x in 400..402) dot.pixels[y * 800 + x] = 0xFF000000.toInt()
        assertNull("a speck", SignaturePicture.make(dot, removePaper = true))
        // nothing to be seen at all
        assertNull(SignaturePicture.make(StampImage(50, 40, IntArray(2000)), removePaper = false))
        assertNull(SignaturePicture.make(StampImage(50, 40, IntArray(2000)), removePaper = true))
        // chalk on a blackboard has no paper to take away; as it is, it can be used
        val board = photo(400, 200, Stroke(60, 340, 100.0, 40.0, 4.0), inkColour = 0x000000, grain = 0.0) { _, _ -> doubleArrayOf(1.0, 1.0, 1.0) }
        for (i in board.pixels.indices) board.pixels[i] = board.pixels[i] xor 0x00FFFFFF
        assertEquals(400, SignaturePicture.make(board, removePaper = false)!!.width)
        // Taking "the paper" away from it gives nothing of use, and must give it without fuss.
        SignaturePicture.make(board, removePaper = true)
    }

    @Test
    fun aLargePictureIsMadeSmallerAndKeepsItsShape() {
        val stroke = Stroke(from = 60, to = 1940, middle = 450.0, swing = 300.0, halfWidth = 9.0)
        val made = SignaturePicture.make(photo(2000, 900, stroke, grain = 2.0), removePaper = true)!!
        assertEquals(SignaturePicture.MAX_SIDE, made.width)
        // the air around the ink ends where the photo ends
        val air = 56
        val cutWidth = (min(1999, stroke.right + air) - max(0, stroke.left - air) + 1).toDouble()
        val cutHeight = (min(899, stroke.bottom + air) - max(0, stroke.top - air) + 1).toDouble()
        assertEquals(cutHeight / cutWidth, made.height.toDouble() / made.width, 0.02)
        // the stroke is all there: about the same share of the picture is ink as before
        var solid = 0
        for (p in made.pixels) if ((p ushr 24) >= 128) solid++
        var expected = 0
        for (y in 0 until 900) for (x in 0 until 2000) if (stroke.cover(x, y) >= 0.5) expected++
        val scale = made.width / cutWidth
        assertEquals(expected * scale * scale, solid.toDouble(), expected * scale * scale * 0.06)
        // and it has the ink's colour throughout, also where pixels were mixed
        for (p in made.pixels) if ((p ushr 24) >= 128) assertColour("ink", ink, p, 30)

        // a picture that is see-through already is made smaller the same way
        val w = 1500
        val h = 300
        val pixels = IntArray(w * h)
        val line = Stroke(from = 20, to = 1480, middle = 150.0, swing = 100.0, halfWidth = 6.0)
        for (y in 0 until h) for (x in 0 until w) {
            val a = (line.cover(x, y) * 255).toInt()
            // white where nothing is to be seen
            pixels[y * w + x] = if (a == 0) 0x00FFFFFF else (a shl 24) or 0x004D40
        }
        val small = SignaturePicture.make(StampImage(w, h, pixels), removePaper = false)!!
        assertEquals(SignaturePicture.MAX_SIDE, small.width)
        for (p in small.pixels) assertColour("ink of the smaller picture (opacity ${p ushr 24})", 0x004D40, p, 2)
    }
}
