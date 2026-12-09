package io.github.legacylive88.simplepdfs.sign

import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turns a picture someone chose – typically a photo of their signature on a sheet of paper –
 * into a picture that can be placed on a page: the ink, and nothing where the paper was.
 *
 * Everything here works on plain arrays of pixels (`0xAARRGGBB`, not premultiplied, top-left
 * first), so it runs and is tested without a device.
 */
object SignaturePicture {

    /** The longer side of a finished signature, in pixels: enough for print at any size offered. */
    const val MAX_SIDE = 1200

    /**
     * The longer side a chosen picture is read at. A signature seldom fills more than half of
     * its photo, so this still leaves it as many pixels as [MAX_SIDE] keeps – while a photo
     * read at its full size would take more memory to work on than an older phone gives an app.
     */
    const val DECODE_SIDE = 1600

    /**
     * How much darker than the paper something must be to count as ink at all, as a share of
     * the paper's brightness; more in a grainy photo, where the paper itself varies that much.
     */
    private const val FAINTEST = 0.12f
    private const val FAINTEST_AT_MOST = 0.30f

    /** How much darker than the faintest ink something must be to count in full. */
    private const val FAINT_TO_FULL = 0.12f

    /** Surroundings darker than this (of 255) are no paper that ink could be told from. */
    private const val DARKEST_PAPER = 32

    /** Opacity (of 255) from which a pixel belongs to the signature when its edges are looked for. */
    private const val VISIBLE = 31

    /** Whether a picture brings transparency of its own, like a signature saved as a PNG without a background. */
    fun hasTransparency(picture: StampImage): Boolean {
        var seeThrough = 0
        for (pixel in picture.pixels) if ((pixel ushr 24) < 250) seeThrough++
        return seeThrough > picture.pixels.size / 100
    }

    /**
     * The signature in [picture].
     *
     * With [removePaper], whatever is about as light as its surroundings becomes transparent
     * and the rest keeps its colour, corrected for the colour of the light the photo was taken
     * in. Without it the picture is used as it is. Either way it is cut down to where
     * something can be seen, and made no larger than [MAX_SIDE].
     *
     * @return null when nothing is left to see
     */
    fun make(picture: StampImage, removePaper: Boolean): StampImage? {
        val w = picture.width
        val h = picture.height
        val pixels = if (removePaper) withoutPaper(picture) else picture.pixels

        // where there is something to see
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        var solid = 0
        val visible = if (removePaper) VISIBLE else 8
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val a = pixels[row + x] ushr 24
                if (a >= visible) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                    if (a >= 128) solid++
                }
            }
        }
        // a few stray dots are no signature
        if (right < left || solid < max(12, w * h / 20000)) return null
        if (removePaper) {
            // a little air around the ink, so that the soft ends of strokes are not cut off
            val margin = max(4, max(right - left, bottom - top) * 3 / 100)
            left = max(0, left - margin)
            top = max(0, top - margin)
            right = min(w - 1, right + margin)
            bottom = min(h - 1, bottom + margin)
        }
        var cw = right - left + 1
        var ch = bottom - top + 1
        var cut = IntArray(cw * ch)
        for (y in 0 until ch) System.arraycopy(pixels, (top + y) * w + left, cut, y * cw, cw)

        val longer = max(cw, ch)
        val smaller = longer > MAX_SIDE
        if (smaller) {
            val nw = max(1, (cw.toLong() * MAX_SIDE / longer).toInt())
            val nh = max(1, (ch.toLong() * MAX_SIDE / longer).toInt())
            cut = shrink(cut, cw, ch, nw, nh)
            cw = nw
            ch = nh
        }
        // What cannot be seen at all has no colour of its own (taking the paper away has
        // seen to that already, unless the picture was then made smaller).
        if (!removePaper || smaller) fillColours(cut, cw, ch, BooleanArray(cut.size) { (cut[it] ushr 24) > 0 })
        return StampImage(cw, ch, cut)
    }

    // ---------------------------------------------------------------------------------------------
    // Paper
    // ---------------------------------------------------------------------------------------------

    /**
     * The picture with its paper taken away.
     *
     * What the paper looks like at each place is found per colour channel by *closing* the
     * picture: every pixel takes the brightest value near it, then the darkest of those.
     * Anything dark and narrower than the neighbourhood – a pen stroke – disappears from the
     * result, while shadows and the edge of the sheet stay exactly where they are. Dividing
     * the picture by that gives ink on evenly white paper, whatever the light was like.
     *
     * For this the picture is taken to go on beyond its edges the way it ends there. A shadow
     * or the table that only just comes into the photo is then as wide as it would be in a
     * larger photo, and not mistaken for a stroke along the edge. (A stroke that does run
     * along the very edge is lost that way: the price of it.) Where the surroundings are as
     * good as black, nothing can be told apart, and nothing is taken for ink.
     *
     * One thing this cannot get right: where a stroke crosses the sharp edge of a shadow that
     * runs diagonally, the only paper near a few pixels of the stroke is, in one direction,
     * all in shadow. Those pixels are taken to lie in the shadow, and their ink comes out
     * lighter – by no more than the shadow is dark, and over an area about as wide as the
     * stroke. Shadows in photos have soft edges, where the same effect is too small to see.
     *
     * How much darker than white a pixel then is says how much of it the ink covers: as much
     * as the ink's own darkness is reached. That is its opacity, and its colour is the one
     * that, seen through that opacity on white, gives the pixel back. The soft edge of a
     * stroke is thus ink that covers half – not grey that covers all – and a lightly drawn
     * line is the same ink, thinly spread.
     *
     * Paper is never quite even – grain, the camera's noise – and nothing of that may remain.
     * How uneven it is in this picture is read off the picture itself: at least half of any
     * signature's picture is paper, so the pixel in the middle of all of them, ordered by
     * darkness, is paper and shows how dark paper gets here. What is hardly darker than that
     * is faded out, and has no colour that could be trusted; it takes its neighbours'.
     */
    private fun withoutPaper(picture: StampImage): IntArray {
        val w = picture.width
        val h = picture.height
        val n = w * h
        val source = picture.pixels
        // strokes are thin compared to the picture; a marker on a small picture is the widest
        val reach = (max(w, h) / 20).coerceIn(10, 60)

        val flat = Array(3) { ByteArray(n) }
        // the picture with its edges drawn out, as far as anything inside can depend on
        val around = 2 * reach
        val wide = w + 2 * around
        val high = h + 2 * around
        val one = ByteArray(wide * high)
        val other = ByteArray(wide * high)
        for (channel in 0 until 3) {
            val shift = 16 - 8 * channel
            val value = flat[channel]
            for (i in 0 until n) {
                val p = source[i]
                val a = p ushr 24
                val c = (p ushr shift) and 0xFF
                // what is transparent already is seen on white
                value[i] = (if (a == 255) c else (c * a + 255 * (255 - a) + 127) / 255).toByte()
            }
            for (y in 0 until high) {
                val from = (y - around).coerceIn(0, h - 1) * w
                val to = y * wide
                java.util.Arrays.fill(one, to, to + around, value[from])
                System.arraycopy(value, from, one, to + around, w)
                java.util.Arrays.fill(one, to + around + w, to + wide, value[from + w - 1])
            }
            // single bright pixels must not pass for paper
            calm(one, other, wide, high)
            slide(other, one, wide, high, reach, horizontal = true, brightest = true)
            slide(one, other, wide, high, reach, horizontal = false, brightest = true)
            slide(other, one, wide, high, reach, horizontal = true, brightest = false)
            slide(one, other, wide, high, reach, horizontal = false, brightest = false)
            for (y in 0 until h) {
                val row = y * w
                val padded = (y + around) * wide + around
                for (x in 0 until w) {
                    val paper = other[padded + x].toInt() and 0xFF
                    val c = value[row + x].toInt() and 0xFF
                    value[row + x] = (if (paper < DARKEST_PAPER) 255 else min(255, (c * 255 + paper / 2) / paper)).toByte()
                }
            }
        }

        // how dark the paper gets: the darkness of the pixel in the middle
        val counts = IntArray(256)
        for (i in 0 until n) counts[255 - brightness(flat, i)]++
        var middle = 0
        var below = 0
        while (middle < 255 && below + counts[middle] <= n / 2) below += counts[middle++]
        val faintest = (2.5f * middle / 255f + 0.03f).coerceIn(FAINTEST, FAINTEST_AT_MOST)
        val counted = faintest + FAINT_TO_FULL

        // how dark the ink is: only the darkest fifth of what is clearly ink is darker than
        // this, and what comes close to it counts as covered in full
        val clearly = ceil(2f * faintest * 255f).toInt().coerceAtMost(255)
        var ink = 0
        for (level in clearly..255) ink += counts[level]
        if (ink == 0) return IntArray(n)
        var level = clearly
        var seen = 0
        while (level < 255 && (seen + counts[level]) * 5 <= ink * 4) seen += counts[level++]
        val full = max(counted, 0.95f * level / 255f)

        val out = IntArray(n)
        val trusted = BooleanArray(n)
        for (i in 0 until n) {
            val darker = 1f - brightness(flat, i) / 255f
            if (darker <= faintest) continue
            val t = ((darker - faintest) / FAINT_TO_FULL).coerceAtMost(1f)
            val opacity = min(1f, darker / full) * (t * t * (3f - 2f * t))
            val a = (opacity * 255f + 0.5f).toInt()
            if (a == 0) continue
            val through = (1f - opacity) * 255f
            val r = (((flat[0][i].toInt() and 0xFF) - through) / opacity + 0.5f).toInt().coerceIn(0, 255)
            val g = (((flat[1][i].toInt() and 0xFF) - through) / opacity + 0.5f).toInt().coerceIn(0, 255)
            val b = (((flat[2][i].toInt() and 0xFF) - through) / opacity + 0.5f).toInt().coerceIn(0, 255)
            out[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            trusted[i] = darker >= counted
        }
        fillColours(out, w, h, trusted)
        return out
    }

    /** How bright a pixel of the picture on even paper is to the eye, 0 to 255. */
    private fun brightness(flat: Array<ByteArray>, i: Int): Int =
        ((flat[0][i].toInt() and 0xFF) * 299 + (flat[1][i].toInt() and 0xFF) * 587 + (flat[2][i].toInt() and 0xFF) * 114 + 500) / 1000

    /**
     * Takes the grain out of [values] without moving any edge: every pixel becomes the middle
     * one of three in its row, then of three in its column. (Averaging would do for the grain,
     * but it also smears the edge of a shadow, and the smear would be taken for ink.)
     * The result is in both arrays.
     */
    private fun calm(values: ByteArray, scratch: ByteArray, w: Int, h: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val a = values[row + max(0, x - 1)].toInt() and 0xFF
                val b = values[row + x].toInt() and 0xFF
                val c = values[row + min(w - 1, x + 1)].toInt() and 0xFF
                scratch[row + x] = max(min(a, b), min(max(a, b), c)).toByte()
            }
        }
        for (y in 0 until h) {
            val above = max(0, y - 1) * w
            val row = y * w
            val under = min(h - 1, y + 1) * w
            for (x in 0 until w) {
                val a = scratch[above + x].toInt() and 0xFF
                val b = scratch[row + x].toInt() and 0xFF
                val c = scratch[under + x].toInt() and 0xFF
                values[row + x] = max(min(a, b), min(max(a, b), c)).toByte()
            }
        }
        System.arraycopy(values, 0, scratch, 0, values.size)
    }

    /**
     * Every pixel of [to] becomes the brightest (or darkest) of [from] within [reach] pixels
     * along its row or column. One pass over each line, whatever the reach: the candidates
     * that can still become the answer are kept in a queue, best first.
     */
    private fun slide(from: ByteArray, to: ByteArray, w: Int, h: Int, reach: Int, horizontal: Boolean, brightest: Boolean) {
        val length = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val step = if (horizontal) 1 else w
        val queue = IntArray(length)
        for (line in 0 until lines) {
            val start = if (horizontal) line * w else line
            var head = 0
            var tail = 0
            var next = 0
            for (i in 0 until length) {
                val last = min(length - 1, i + reach)
                while (next <= last) {
                    val v = from[start + next * step].toInt() and 0xFF
                    while (tail > head) {
                        val q = from[start + queue[tail - 1] * step].toInt() and 0xFF
                        if (if (brightest) q <= v else q >= v) tail-- else break
                    }
                    queue[tail++] = next
                    next++
                }
                while (queue[head] < i - reach) head++
                to[start + i * step] = from[start + queue[head] * step]
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Size and colour
    // ---------------------------------------------------------------------------------------------

    /**
     * The picture made smaller. Every new pixel is the average of the part of the picture
     * that falls on it; colours are weighted by their opacity, so that what cannot be seen
     * does not tint what can.
     */
    private fun shrink(pixels: IntArray, w: Int, h: Int, nw: Int, nh: Int): IntArray {
        val out = IntArray(nw * nh)
        val sx = w.toDouble() / nw
        val sy = h.toDouble() / nh
        val line = DoubleArray(nw * 4)
        val sum = DoubleArray(nw * 4)
        for (j in 0 until nh) {
            java.util.Arrays.fill(sum, 0.0)
            val y0 = j * sy
            val y1 = min(h.toDouble(), (j + 1) * sy)
            var y = floor(y0).toInt()
            while (y < h && y < ceil(y1)) {
                val weight = min(y + 1.0, y1) - max(y.toDouble(), y0)
                if (weight > 0.0) {
                    java.util.Arrays.fill(line, 0.0)
                    val row = y * w
                    for (i in 0 until nw) {
                        val x0 = i * sx
                        val x1 = min(w.toDouble(), (i + 1) * sx)
                        var x = floor(x0).toInt()
                        while (x < w && x < ceil(x1)) {
                            val part = min(x + 1.0, x1) - max(x.toDouble(), x0)
                            if (part > 0.0) {
                                val p = pixels[row + x]
                                val a = (p ushr 24) * part
                                line[i * 4] += ((p ushr 16) and 0xFF) * a
                                line[i * 4 + 1] += ((p ushr 8) and 0xFF) * a
                                line[i * 4 + 2] += (p and 0xFF) * a
                                line[i * 4 + 3] += a
                            }
                            x++
                        }
                    }
                    for (k in sum.indices) sum[k] += line[k] * weight
                }
                y++
            }
            val area = sx * sy
            for (i in 0 until nw) {
                val covered = sum[i * 4 + 3]
                if (covered <= 0.0) continue
                val a = (covered / area).roundToInt().coerceIn(0, 255)
                val r = (sum[i * 4] / covered).roundToInt().coerceIn(0, 255)
                val g = (sum[i * 4 + 1] / covered).roundToInt().coerceIn(0, 255)
                val b = (sum[i * 4 + 2] / covered).roundToInt().coerceIn(0, 255)
                out[j * nw + i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Gives pixels that cannot be seen, or hardly, the colour of the ink next to them.
     *
     * A PDF keeps colour and opacity as two pictures, and a viewer that draws the signature
     * smaller or larger blends each on its own. Whatever colour sits beside a stroke is
     * blended into the stroke's edge; if that were white or black, the edge would get a light
     * or dark rim. The colour spreads a few pixels out from the ink; further away, where no
     * blending reaches, pixels take the ink's average colour.
     *
     * @param settled the pixels whose own colour is kept; changed by this
     */
    private fun fillColours(pixels: IntArray, w: Int, h: Int, settled: BooleanArray) {
        val n = w * h
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        var weight = 0.0
        var frontier = IntArray(256)
        var count = 0
        for (i in 0 until n) {
            if (settled[i]) {
                val p = pixels[i]
                val a = p ushr 24
                red += ((p ushr 16) and 0xFF) * a.toDouble()
                green += ((p ushr 8) and 0xFF) * a.toDouble()
                blue += (p and 0xFF) * a.toDouble()
                weight += a
            }
        }
        if (weight <= 0.0) return
        val average = ((red / weight).roundToInt() shl 16) or ((green / weight).roundToInt() shl 8) or (blue / weight).roundToInt()

        fun push(i: Int) {
            if (count == frontier.size) frontier = frontier.copyOf(count * 2)
            frontier[count++] = i
        }
        // the pixels to colour first: those that touch a pixel whose colour is known
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            if (settled[i]) continue
            if ((x > 0 && settled[i - 1]) || (x < w - 1 && settled[i + 1]) || (y > 0 && settled[i - w]) || (y < h - 1 && settled[i + w])) push(i)
        }
        val colours = IntArray(n)
        repeat(SPREAD) {
            if (count == 0) return@repeat
            val ring = frontier.copyOf(count)
            for (i in ring) {
                val x = i % w
                val y = i / w
                var r = 0
                var g = 0
                var b = 0
                var c = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val k = yy * w + xx
                    if (!settled[k]) continue
                    val p = pixels[k]
                    r += (p ushr 16) and 0xFF
                    g += (p ushr 8) and 0xFF
                    b += p and 0xFF
                    c++
                }
                colours[i] = if (c == 0) average else ((r / c) shl 16) or ((g / c) shl 8) or (b / c)
            }
            count = 0
            for (i in ring) {
                pixels[i] = (pixels[i] and 0xFF000000.toInt()) or colours[i]
                settled[i] = true
            }
            for (i in ring) {
                val x = i % w
                val y = i / w
                if (x > 0 && !settled[i - 1] && colours[i - 1] != QUEUED) {
                    colours[i - 1] = QUEUED
                    push(i - 1)
                }
                if (x < w - 1 && !settled[i + 1] && colours[i + 1] != QUEUED) {
                    colours[i + 1] = QUEUED
                    push(i + 1)
                }
                if (y > 0 && !settled[i - w] && colours[i - w] != QUEUED) {
                    colours[i - w] = QUEUED
                    push(i - w)
                }
                if (y < h - 1 && !settled[i + w] && colours[i + w] != QUEUED) {
                    colours[i + w] = QUEUED
                    push(i + w)
                }
            }
        }
        for (i in 0 until n) if (!settled[i]) pixels[i] = (pixels[i] and 0xFF000000.toInt()) or average
    }

    /** How many pixels out from the ink its colour is spread. */
    private const val SPREAD = 6

    /** Marks a pixel that is already waiting to be coloured; no colour has this value. */
    private const val QUEUED = -1
}
