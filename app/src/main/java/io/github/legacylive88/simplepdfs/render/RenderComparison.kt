package io.github.legacylive88.simplepdfs.render

import io.github.legacylive88.simplepdfs.pdfcore.PageChange
import io.github.legacylive88.simplepdfs.pdfcore.PageMove
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Compares two pictures of the same page, before and after an edit.
 *
 * Editing a paragraph rewrites the page's content. Whatever the engine did, the page must look
 * exactly as before everywhere except where the paragraph was and where its new text is. This
 * is the last line of defence against an edit damaging some other part of a document: it does
 * not rely on the engine being right, only on the pictures.
 */
object RenderComparison {

    /** Two colours further apart than this (in any channel) count as different. */
    private const val COLOUR_TOLERANCE = 40

    /**
     * Least space around the edited text that is not compared, in points of the picture's
     * page: glyphs overhang their boxes. A change may ask for more ([PageChange.overhang]).
     */
    const val MARGIN_POINTS = 6f

    /**
     * Number of pixels that visibly differ outside the masked rectangles.
     *
     * @param masked rectangles as left, top, right, bottom in pixels (right/bottom exclusive)
     */
    fun differingPixels(before: IntArray, after: IntArray, width: Int, height: Int, masked: List<IntArray>): Int {
        require(before.size == width * height && after.size == before.size) { "pictures must have the same size" }
        val skip = BooleanArray(width * height)
        for (m in masked) {
            val l = m[0].coerceIn(0, width)
            val t = m[1].coerceIn(0, height)
            val r = m[2].coerceIn(0, width)
            val b = m[3].coerceIn(0, height)
            for (y in t until b) java.util.Arrays.fill(skip, y * width + l, y * width + r, true)
        }
        var count = 0
        for (i in before.indices) {
            if (skip[i]) continue
            val a = before[i]
            val c = after[i]
            if (a == c) continue
            if (abs(((a shr 16) and 0xFF) - ((c shr 16) and 0xFF)) > COLOUR_TOLERANCE ||
                abs(((a shr 8) and 0xFF) - ((c shr 8) and 0xFF)) > COLOUR_TOLERANCE ||
                abs((a and 0xFF) - (c and 0xFF)) > COLOUR_TOLERANCE
            ) count++
        }
        return count
    }

    /**
     * How many differing pixels are tolerated: a handful, for rounding at the edges of
     * anti-aliased glyphs that share an operator with removed text. Real damage – a lost
     * picture, shifted lines – changes thousands.
     */
    fun tolerated(width: Int, height: Int): Int = max(24, width * height / 4000)

    /**
     * The area of a change as pixel rectangles to exclude from the comparison.
     *
     * @param scale pixels per point of the pictures
     * @param unitScale factor from the change's coordinates to the renderer's points (1 unless
     *   the two measure the page in different units)
     */
    fun mask(change: PageChange, scale: Float, unitScale: Float): List<IntArray> = change.area.map { q ->
        val k = scale * unitScale
        val margin = max(MARGIN_POINTS * scale, change.overhang * k)
        intArrayOf(
            floor(q.left * k - margin).toInt(),
            floor(q.top * k - margin).toInt(),
            ceil(q.right * k + margin).toInt(),
            ceil(q.bottom * k + margin).toInt(),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // What was moved
    // ---------------------------------------------------------------------------------------------

    /**
     * Where to look at what was moved to a new place ([PageMove.area]), as pixel rectangles
     * (left, top, right, bottom; right and bottom exclusive): each area a pixel inside its
     * edges. Right at the edge, the soft border of something next to it that did not move
     * may reach in; inside, everything is what was moved.
     *
     * @param scale pixels per point of the pictures
     * @param unitScale as for [mask]
     */
    fun movedRects(moves: List<PageMove>, scale: Float, unitScale: Float): List<IntArray> {
        val k = scale * unitScale
        val out = ArrayList<IntArray>(moves.size)
        for (m in moves) {
            val q = m.area
            val r = intArrayOf(
                ceil(q.left * k).toInt() + 1,
                ceil(q.top * k).toInt() + 1,
                floor(q.right * k).toInt() - 1,
                floor(q.bottom * k).toInt() - 1,
            )
            if (r[2] > r[0] && r[3] > r[1]) out.add(r)
        }
        return out
    }

    /**
     * Where the page that something was moved from has to be drawn so that it comes to lie
     * where it was moved to: the offset, in pixels, to give the renderer (page pixel x, y
     * lands on the top left of the picture). Drawn that way – a fraction of a pixel as much
     * as whole ones – the renderer puts every line and letter that moved on the same pixels,
     * with the same soft edges, as it does on the page that was written.
     */
    fun offsetFor(move: PageMove, scale: Float, unitScale: Float): FloatArray {
        val k = scale * unitScale
        return floatArrayOf(-move.dx * k, -move.dy * k)
    }

    /**
     * Number of pixels that visibly differ inside [rects] (pixels that are in several of them
     * are counted once): what was moved, drawn at its new place in [after] and, in [before],
     * on the page it came from, drawn shifted by the distance (see [offsetFor]).
     */
    fun differingPixelsInside(before: IntArray, after: IntArray, width: Int, height: Int, rects: List<IntArray>): Int {
        require(before.size == width * height && after.size == before.size) { "pictures must have the same size" }
        val seen = BooleanArray(width * height)
        var count = 0
        for (m in rects) {
            val l = m[0].coerceIn(0, width)
            val t = m[1].coerceIn(0, height)
            val r = m[2].coerceIn(0, width)
            val b = m[3].coerceIn(0, height)
            for (y in t until b) {
                for (i in y * width + l until y * width + r) {
                    if (seen[i]) continue
                    seen[i] = true
                    val a = before[i]
                    val c = after[i]
                    if (a == c) continue
                    if (abs(((a shr 16) and 0xFF) - ((c shr 16) and 0xFF)) > COLOUR_TOLERANCE ||
                        abs(((a shr 8) and 0xFF) - ((c shr 8) and 0xFF)) > COLOUR_TOLERANCE ||
                        abs((a and 0xFF) - (c and 0xFF)) > COLOUR_TOLERANCE
                    ) count++
                }
            }
        }
        return count
    }

    // ---------------------------------------------------------------------------------------------
    // A picture that was put on the page
    // ---------------------------------------------------------------------------------------------

    /**
     * How far a drawing of a page is from showing a picture where it was placed.
     *
     * [before] and [after] are drawings of the same part of the page, before and after the
     * picture was placed, and [left]…[bottom] is where in them the picture should be (pixels,
     * fractions allowed). What should be there is worked out from [before] and the picture
     * alone; the result says how much of what the picture should add to the page is missing
     * or wrong: 0 when the drawing is exactly as expected, 1 when the picture is not there at
     * all, more when it is somewhere else, upside down or mirrored.
     *
     * Renderers differ in how they scale a picture, and they put it on whole pixels, which
     * moves it by up to a pixel. So single pixels are not compared. Nor are the cells of a
     * grid: a long thin line – the stroke under a signature – that lies on the border between
     * two cells is in one cell for one renderer and in the next for another, and counts as
     * missing here and surplus there. What is compared are the sums over *every* square of
     * [PICTURE_WINDOW] pixels, wherever it lies. A line drawn a pixel further over changes
     * each of those by little; a picture that is missing, turned or elsewhere changes them all.
     */
    fun pictureError(
        before: IntArray, after: IntArray, width: Int, height: Int,
        picture: StampImage, left: Float, top: Float, right: Float, bottom: Float,
    ): Float {
        require(before.size == width * height && after.size == before.size) { "pictures must have the same size" }
        if (!(right > left) || !(bottom > top)) return 1f
        val expected = layOver(before, width, height, picture, left, top, right, bottom)
        val x0 = max(0, floor(left).toInt() - 2)
        val y0 = max(0, floor(top).toInt() - 2)
        val x1 = min(width, ceil(right).toInt() + 2)
        val y1 = min(height, ceil(bottom).toInt() + 2)
        if (x1 <= x0 || y1 <= y0) return 1f
        val columns = x1 - x0
        val rows = y1 - y0
        // per colour channel: what the picture should add, and how far what was added is from that
        val wanted = IntArray(columns * rows)
        val wrong = IntArray(columns * rows)
        var signal = 0L
        var error = 0L
        for (c in 0 until 3) {
            val shift = 16 - 8 * c
            for (y in 0 until rows) {
                var i = (y0 + y) * width + x0
                var k = y * columns
                for (x in 0 until columns) {
                    val e = (expected[i] shr shift) and 0xFF
                    wanted[k] = e - ((before[i] shr shift) and 0xFF)
                    wrong[k] = ((after[i] shr shift) and 0xFF) - e
                    i++
                    k++
                }
            }
            signal += windowSums(wanted, columns, rows)
            error += windowSums(wrong, columns, rows)
        }
        // A picture that adds next to nothing (all but transparent) cannot be told from none.
        // Every pixel is in PICTURE_WINDOW x PICTURE_WINDOW squares, hence the factor.
        val least = columns.toLong() * rows * 3 * PICTURE_WINDOW * PICTURE_WINDOW
        return error.toFloat() / max(signal, least).toFloat()
    }

    /**
     * Where a renderer may draw what the file puts in a box of the page: the box (left, top,
     * right, bottom) in the renderer's points, once for each way a renderer is known to lay
     * out a page.
     *
     * Android's renderer counts in whole points. It reports A4, which is 595.28 x 841.89
     * points, as 595 x 841 – and some of its versions also *draw* the page fitted into that
     * size: everything a fraction of a percent smaller, which near the far corner of a page
     * is close to a whole point up and to the left of where the file says (seen on Android
     * 14 and 16). Others draw the page true to size and leave the fraction off (seen on
     * Android 7).
     * Which of the two a device does cannot be asked of it, and both are "where it was
     * placed". So both are given, and a check that looks for something by its coordinates
     * looks in both places ([lookForPicture]): first in the list as fitted into [shownWidth]
     * x [shownHeight], the size the renderer reports, then true to the size the file says,
     * [pageWidth] x [pageHeight] – or the one place when they are the same, as on every
     * page that measures whole points.
     *
     * @param unitScale renderer points per point of the page where the two differ on purpose
     *   (a page with its own unit); 1 otherwise
     */
    fun placesAsDrawn(
        left: Float, top: Float, right: Float, bottom: Float,
        pageWidth: Float, pageHeight: Float, shownWidth: Float, shownHeight: Float, unitScale: Float,
    ): List<FloatArray> {
        val trueToSize = floatArrayOf(left * unitScale, top * unitScale, right * unitScale, bottom * unitScale)
        if (!(pageWidth > 0f) || !(pageHeight > 0f) || !(shownWidth > 0f) || !(shownHeight > 0f)) return listOf(trueToSize)
        val x = shownWidth / pageWidth
        val y = shownHeight / pageHeight
        val fitted = floatArrayOf(left * x, top * y, right * x, bottom * y)
        // the same to within a hundredth of a point: one place
        for (i in 0 until 4) if (abs(fitted[i] - trueToSize[i]) > 0.01f) return listOf(fitted, trueToSize)
        return listOf(trueToSize)
    }

    /**
     * [pictureError], with the benefit of a pixel: when the picture is not close enough
     * ([enough]) exactly where it was placed, the least distance found for it anywhere within
     * a pixel of there, in steps of half a pixel.
     *
     * Renderers put pictures on whole pixels, and which ones is their business. Mostly that
     * changes little (see [PICTURE_WINDOW]) – but a thin stroke that lies beside a printed
     * line in one place lies *on* it a pixel further down, where it adds nothing to the page
     * at all. A picture that is a pixel off is where it was placed; one that is missing,
     * turned or covered is not found a pixel further on either.
     *
     * Looking around costs as much again for every place tried, so it is only done when it
     * can change the answer.
     */
    fun pictureErrorNearby(
        before: IntArray, after: IntArray, width: Int, height: Int,
        picture: StampImage, left: Float, top: Float, right: Float, bottom: Float,
        enough: Float = PICTURE_TOLERANCE,
    ): Float {
        val placed = pictureError(before, after, width, height, picture, left, top, right, bottom)
        return if (placed <= enough) placed else leastNearby(placed, before, after, width, height, picture, left, top, right, bottom, enough)
    }

    /**
     * The least of [placed] – what was measured exactly where the picture was placed – and
     * what is measured within a pixel of there; stops at the first place that is [enough].
     */
    private fun leastNearby(
        placed: Float, before: IntArray, after: IntArray, width: Int, height: Int,
        picture: StampImage, left: Float, top: Float, right: Float, bottom: Float, enough: Float,
    ): Float {
        var least = placed
        for (dy in -PICTURE_REACH..PICTURE_REACH) {
            for (dx in -PICTURE_REACH..PICTURE_REACH) {
                if (dx == 0 && dy == 0) continue
                val x = dx * 0.5f
                val y = dy * 0.5f
                val off = pictureError(before, after, width, height, picture, left + x, top + y, right + x, bottom + y)
                if (off < least) {
                    least = off
                    if (least <= enough) return least
                }
            }
        }
        return least
    }

    /**
     * What [lookForPicture] found: in which of the places it was given the picture fits best
     * ([place]), how far off it is there ([off] – this decides whether it counts as shown),
     * and how far off it was there before a pixel around the place was looked at
     * ([offWherePlaced]; the same when that was not needed).
     */
    class PictureSeen(val place: Int, val off: Float, val offWherePlaced: Float)

    /**
     * Looks for a picture in every place a renderer may have drawn it ([placesAsDrawn], here
     * in pixels of the drawings). It counts as shown if it is in any of them, and it is
     * measured in the one where it fits best.
     *
     * *Every* place is measured before one is taken. Taking the first that was close [enough]
     * was a mistake of this check while it was being built: in the middle of a page the
     * places are a pixel or two apart, and a picture a pixel or two beside where it is looked
     * for is, for most pictures, still close enough. On a device that draws its pages the
     * other way a fine pen was then measured where it was not – a quarter off, with the limit
     * at three tenths – when it was a twentieth off where it was. Nothing wrong was accepted
     * that way, but what was right had next to no room left, and the figures the limit rests
     * on were not those of the device.
     *
     * Only when the picture is close enough in none of the places is a pixel around each of
     * them looked at ([pictureErrorNearby]), the nearest miss first: that costs as much again
     * for every step.
     *
     * @param places left, top, right, bottom of each place; where the picture fits equally
     *   well in two, the earlier one is named
     */
    fun lookForPicture(
        before: IntArray, after: IntArray, width: Int, height: Int, picture: StampImage,
        places: List<FloatArray>, enough: Float = PICTURE_TOLERANCE,
    ): PictureSeen {
        require(places.isNotEmpty()) { "nowhere to look" }
        val placed = FloatArray(places.size) { i ->
            val p = places[i]
            pictureError(before, after, width, height, picture, p[0], p[1], p[2], p[3])
        }
        val nearestFirst = places.indices.sortedBy { placed[it] }
        var best = nearestFirst[0]
        var least = placed[best]
        if (least <= enough) return PictureSeen(best, least, least)
        for (i in nearestFirst) {
            val p = places[i]
            val nearby = leastNearby(placed[i], before, after, width, height, picture, p[0], p[1], p[2], p[3], enough)
            if (nearby < least) {
                least = nearby
                best = i
                if (least <= enough) break
            }
        }
        return PictureSeen(best, least, placed[best])
    }

    /**
     * Adds up [values] (rows of [columns]) over every square of [PICTURE_WINDOW] pixels that
     * reaches into the area – around the area there is nothing – and returns the sum of what
     * those sums amount to, whatever their sign.
     */
    private fun windowSums(values: IntArray, columns: Int, rows: Int): Long {
        val w = PICTURE_WINDOW
        val wide = columns + w - 1
        // along each row first: at every place, the sum of the w values that end there
        val along = IntArray(wide * rows)
        for (y in 0 until rows) {
            val from = y * columns
            val to = y * wide
            var sum = 0
            for (x in 0 until wide) {
                if (x < columns) sum += values[from + x]
                if (x >= w) sum -= values[from + x - w]
                along[to + x] = sum
            }
        }
        // then down each column, the same with those
        val running = IntArray(wide)
        var total = 0L
        for (y in 0 until rows + w - 1) {
            for (x in 0 until wide) {
                var sum = running[x]
                if (y < rows) sum += along[y * wide + x]
                if (y >= w) sum -= along[(y - w) * wide + x]
                running[x] = sum
                total += abs(sum)
            }
        }
        return total
    }

    /**
     * [base] with [picture] laid into the given box: what a renderer should produce. Every
     * pixel takes the average of the part of the picture that falls on it, the way a careful
     * renderer scales a picture down, mixed with what was there according to the picture's
     * opacity.
     */
    internal fun layOver(
        base: IntArray, width: Int, height: Int,
        picture: StampImage, left: Float, top: Float, right: Float, bottom: Float,
    ): IntArray {
        val out = base.copyOf()
        val x0 = max(0, floor(left).toInt())
        val y0 = max(0, floor(top).toInt())
        val x1 = min(width, ceil(right).toInt())
        val y1 = min(height, ceil(bottom).toInt())
        if (x1 <= x0 || y1 <= y0) return out
        val pw = picture.width
        val ph = picture.height
        val perX = pw / (right - left).toDouble()
        val perY = ph / (bottom - top).toDouble()
        // the picture's columns under each pixel column: first, last, and how much of the edges
        val fromX = DoubleArray(x1 - x0) { ((x0 + it - left) * perX).coerceIn(0.0, pw.toDouble()) }
        val toX = DoubleArray(x1 - x0) { ((x0 + it + 1 - left) * perX).coerceIn(0.0, pw.toDouble()) }
        for (y in y0 until y1) {
            val sy0 = ((y - top) * perY).coerceIn(0.0, ph.toDouble())
            val sy1 = ((y + 1 - top) * perY).coerceIn(0.0, ph.toDouble())
            for (x in x0 until x1) {
                val sx0 = fromX[x - x0]
                val sx1 = toX[x - x0]
                var red = 0.0
                var green = 0.0
                var blue = 0.0
                var cover = 0.0
                var py = floor(sy0).toInt()
                while (py < ph && py < sy1) {
                    val wy = min(py + 1.0, sy1) - max(py.toDouble(), sy0)
                    if (wy > 0.0) {
                        var px = floor(sx0).toInt()
                        while (px < pw && px < sx1) {
                            val wx = min(px + 1.0, sx1) - max(px.toDouble(), sx0)
                            if (wx > 0.0) {
                                val p = picture.pixels[py * pw + px]
                                val a = (p ushr 24) / 255.0 * wx * wy
                                red += ((p shr 16) and 0xFF) * a
                                green += ((p shr 8) and 0xFF) * a
                                blue += (p and 0xFF) * a
                                cover += a
                            }
                            px++
                        }
                    }
                    py++
                }
                // a pixel the picture only partly reaches is only partly covered
                val share = 1.0 / (perX * perY)
                cover *= share
                if (cover <= 0.0) continue
                val i = y * width + x
                val b = base[i]
                val r = (red * share + (1.0 - cover) * ((b shr 16) and 0xFF) + 0.5).toInt().coerceIn(0, 255)
                val g = (green * share + (1.0 - cover) * ((b shr 8) and 0xFF) + 0.5).toInt().coerceIn(0, 255)
                val bl = (blue * share + (1.0 - cover) * (b and 0xFF) + 0.5).toInt().coerceIn(0, 255)
                out[i] = (b and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or bl
            }
        }
        return out
    }

    /**
     * Side of the squares whose sums are compared, in pixels. Wide enough that a picture
     * drawn a pixel beside where it was expected hardly counts (a thin line moved by one
     * pixel changes the result by an eighth of its share at most), narrow enough that one
     * which is mirrored, upside down or a few points off is plainly something else.
     */
    const val PICTURE_WINDOW = 16

    /** How far around its place a picture is looked for ([pictureErrorNearby]), in half pixels. */
    private const val PICTURE_REACH = 2

    /**
     * How far off a placed picture may be drawn ([pictureError]) and still count as shown.
     *
     * Measured, not chosen by feel (docs/TESTING.md, "What renderers make of a placed
     * picture"): a picture that is drawn as it should be comes out at 0.11 or less with
     * Android's renderer on the versions tested (7.0, 14 and 16), and at 0.14 or less with
     * three desktop renderers. One that is not there is 1; one that is mirrored, upside
     * down, somewhere else, another picture or half hidden is 0.47 or more. The limit lies
     * between the two, at twice what an honest drawing was ever seen to measure.
     */
    const val PICTURE_TOLERANCE = 0.3f
}
