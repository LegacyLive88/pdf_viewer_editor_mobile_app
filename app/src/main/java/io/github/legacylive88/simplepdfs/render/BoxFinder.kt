package io.github.legacylive88.simplepdfs.render

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds, in a picture of part of a page, the box to tick that a tap was meant for.
 *
 * Most forms that reach a phone are not forms in the PDF sense: they were printed to PDF,
 * laid out in a word processor or scanned, and their boxes are four lines, a character of a
 * symbol font, a cell of a table or a white square on a tinted band. Nothing in the file
 * says "this is a box". So the app does what the reader does and looks at the page: at the
 * picture the device's own renderer makes of it, which is the same whatever the box is made
 * of.
 *
 * ## What counts as a box
 * A box is a patch of paper with a straight edge on each of its four sides: the colour
 * changes there, to a line or to a differently coloured surrounding. It is between
 * [MIN_SIDE] and [MAX_SIDE] points wide and high and not much longer than it is high
 * ([MIN_ASPECT]). Its corners may be rounded a little, and it may sit a few degrees askew,
 * as on a scan. A circle is not a box (print is full of them: O, 0, e), nor is a solid block,
 * nor a field to write a line of text into.
 *
 * ## How it is found
 *  1. Every pixel is compared with its neighbours on either side; where they differ there is
 *     an *edge* – across the rows (for horizontal edges) or along them (for vertical ones).
 *  2. Edges that run on straight for long enough become *bars*.
 *  3. Four bars around a patch – one above, one below, one on either side, each reaching
 *     along most of its side – may be a box.
 *  4. Each of those is measured: what colour its paper is, and where the paper ends on each
 *     side. A line has two edges and so gives two bars; measured, both lead to the same box.
 *     What a stroke of the pen cuts off a box is recognised as a part of it and dropped.
 *  5. Of the boxes within reach of the tap, the one under it wins, then the nearest; of two
 *     that lie inside one another, the inner one (a tick box may sit in the cell of a table).
 *  6. That one is looked at closely: it has to have corners, which a circle has not, and what
 *     is in it decides whether it counts as marked.
 *
 * Nothing here knows about PDF or about Android: the picture is an array of colours, and the
 * same code is tested on the JVM with pictures drawn by PDFium.
 */
object BoxFinder {

    /** Pixels per point the picture should be drawn at. */
    const val SCALE = 6f

    /** Sides of the inside of a box, in points: smaller is a bullet or a letter, larger a frame. */
    const val MIN_SIDE = 5f
    const val MAX_SIDE = 40f

    /** The shorter side of a box is at least this share of the longer one. */
    const val MIN_ASPECT = 0.6f

    /** Thickest line (or two lines side by side) that is still one edge of a box, in points. */
    private const val MAX_LINE = 3f

    /** Shortest straight stretch of an edge that is taken for part of a bar, in points. */
    private const val MIN_RUN = 2.5f

    /** Neighbouring pixels further apart than this, in any colour channel, are an edge. */
    private const val EDGE = 24

    /** Pixels an edge may be missing for in a row and still run on. */
    private const val GAP = 2

    /**
     * How much of a side its bar may leave uncovered at either end, as a share of the side:
     * where a corner is rounded, the line leaves the side before it ends.
     */
    private const val CORNER = 0.25f

    /**
     * How far from a corner of the box its paper may end, as a share of the shorter side. It
     * is measured along both sides and added up: at a square corner that is nothing, at one
     * rounded with a radius of a fifth of the side 0.12, at the "corner" of a circle 0.29.
     */
    private const val CORNER_CUT = 0.19f

    /** Corners that have to be there. One may be missing: a fold, a tear, a label printed over it. */
    private const val CORNERS = 3

    /** A pixel inside the box further than this from the colour of the paper is part of a mark. */
    private const val INK = 40

    /** How much darker than its lightest parts the paper inside a box may be and still be paper. */
    private const val PAPER_BAND = 20

    /** Paper darker than this (0–255) is no paper to put a black tick on. */
    private const val MIN_PAPER = 140

    /** A stroke in a box that stops this share of the way short of the box's sides is no side itself. */
    private const val STROKE_SHORT = 0.08f

    /** Nor is one that leaves the way the box's own side runs by more than this for every pixel of its length (about three degrees). */
    private const val STROKE_TILT = 0.05f

    /** Sides along which the paper has to be seen to end at a line: a mark may hide one of them. */
    private const val SIDES = 3

    /** The outer part of the inside that is not looked at for marks, as a share of the shorter side: lines blur. */
    private const val RIM = 0.1f

    /** What is reported as the inside stays this far clear of the lines, in points. */
    private const val INSET = 0.1f

    /** A box may measure this much less than [MIN_SIDE] and still count: what is measured is the inside between soft lines. */
    private const val SIDE_GIVE = 0.5f

    private const val MAX_BARS = 400
    private const val MAX_CANDIDATES = 4000

    /** How many candidates are measured: the nearest to the tap, and of those the smallest. */
    private const val MAX_MEASURED = 160
    private const val MAX_TRIES = 8

    /** Two boxes whose sides are no further apart than this many pixels are the same thing seen twice. */
    private const val SAME = 2.5f

    /**
     * How far around a tap the picture has to reach, in points, for every box within [reach]
     * points of the tap to be in it whole.
     */
    fun margin(reach: Float): Float = reach + MAX_SIDE + 2 * MAX_LINE + 1f

    /**
     * What was found.
     *
     * @property left the inside of the box in pixels of the picture, fractions included;
     *   [right] and [bottom] are where it ends
     * @property marked there is something in the box
     * @property paper the colour of the paper inside the box, `0xRRGGBB`
     * @property corner how far the corners of the inside are rounded: the radius, in pixels;
     *   0 for a box with square corners
     */
    class Found(
        val left: Float, val top: Float, val right: Float, val bottom: Float, val marked: Boolean, val paper: Int,
        val corner: Float = 0f,
    )

    /**
     * Looks for a box at ([tapX], [tapY]) or within [reach] of it.
     *
     * @param pixels the picture, row by row, as `0xAARRGGBB` (the alpha is not looked at)
     * @param scale pixels per point of the picture; [SCALE] is what the limits were tuned at
     * @param tapX where the page was tapped, in pixels of the picture
     * @param reach how far from the tap a box may be, in pixels
     * @return the box, or null when nothing there looks like one
     */
    fun find(pixels: IntArray, width: Int, height: Int, scale: Float, tapX: Float, tapY: Float, reach: Float): Found? {
        require(pixels.size == width * height) { "the picture is not as large as it is said to be" }
        if (width < 8 || height < 8 || !(scale > 0f) || !(reach >= 0f)) return null
        val minRun = max(6, (MIN_RUN * scale).roundToInt())
        val maxThick = max(4, (MAX_LINE * scale).roundToInt())

        // 1. edges: across the rows, and along them
        val across = BooleanArray(width * height)
        val along = BooleanArray(width * height)
        for (y in 1 until height - 1) {
            var i = y * width
            for (x in 0 until width) {
                across[i] = differ(pixels[i - width], pixels[i + width], EDGE)
                i++
            }
        }
        for (y in 0 until height) {
            var i = y * width + 1
            for (x in 1 until width - 1) {
                along[i] = differ(pixels[i - 1], pixels[i + 1], EDGE)
                i++
            }
        }

        // 2. bars
        val horizontal = bars(across, width, height, false, minRun, maxThick)
        val vertical = bars(along, width, height, true, minRun, maxThick)
        if (horizontal.size < 2 || vertical.size < 2) return null

        // 3. what four bars enclose, near the tap: the nearest and smallest first
        val rough = candidates(horizontal, vertical, scale, tapX, tapY, reach)
        rough.sortWith(compareBy({ it.distance }, { it.area }))

        // 4. measured, each of them once: two that have the same sides are the same box
        val beyond = maxThick + 2
        val shapes = ArrayList<Shape>()
        for (i in 0 until min(rough.size, MAX_MEASURED)) {
            val shape = measure(pixels, width, height, scale, rough[i], beyond, tapX, tapY) ?: continue
            val twin = shapes.indexOfFirst { it.isSameAs(shape) }
            if (twin < 0) shapes.add(shape) else if (shape.unseen < shapes[twin].unseen) shapes[twin] = shape
        }
        // … and what a stroke of the pen cuts off a box is not a box of its own
        val boxes = shapes.filter { part -> shapes.none { part.isPartOf(it) } }.toMutableList()

        // 5. and 6.: the best of them that is a box on a closer look
        val order = compareBy<Shape>({ it.distance }, { it.area })
        repeat(MAX_TRIES) {
            var best = boxes.filter { it.distance <= reach }.minWithOrNull(order) ?: return null
            // A box with a box in it is the frame around that one – the cell of a table with a
            // tick box in it, the outer of two lines: the inner one is the box to tick.
            while (true) {
                val outer = best
                best = boxes.filter { it !== outer && it.area < outer.area && outer.holds(it) }.minWithOrNull(order) ?: break
            }
            look(pixels, width, height, scale, best)?.let { return it }
            boxes.remove(best)
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Edges and bars
    // ---------------------------------------------------------------------------------------------

    private fun differ(a: Int, b: Int, limit: Int): Boolean =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) >= limit ||
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) >= limit ||
            abs((a and 0xFF) - (b and 0xFF)) >= limit

    /**
     * A straight stretch of edge. For a horizontal bar, [a0]..[a1] are the rows it takes up
     * and [c0]..[c1] the columns it runs along; for a vertical one it is the other way round.
     * [slope] is how much it leaves its row (column) by for every pixel it runs along.
     */
    private class Bar(val a0: Int, val a1: Int, val c0: Int, val c1: Int, val slope: Float)

    /**
     * The bars in a map of edges. Each line of the map (a row, or a column when [upright]) is
     * cut into runs of edge; runs in neighbouring lines that lie over one another are the
     * same bar. That way a line that is a little askew – it steps from row to row – is one
     * bar still, and so are the two edges of a thin line.
     */
    private fun bars(edge: BooleanArray, width: Int, height: Int, upright: Boolean, minRun: Int, maxThick: Int): List<Bar> {
        val lines = if (upright) width else height
        val length = if (upright) height else width
        var runLine = IntArray(256)
        var runFrom = IntArray(256)
        var runTo = IntArray(256)
        var runs = 0
        val firstOfLine = IntArray(lines + 1)
        for (line in 0 until lines) {
            firstOfLine[line] = runs
            var start = -1
            var last = -1
            for (pos in 0..length) {
                val on = pos < length && edge[if (upright) pos * width + line else line * width + pos]
                if (on) {
                    if (start < 0) start = pos
                    last = pos
                } else if (start >= 0 && (pos - last > GAP || pos == length)) {
                    if (last - start + 1 >= minRun) {
                        if (runs == runLine.size) {
                            runLine = runLine.copyOf(runs * 2)
                            runFrom = runFrom.copyOf(runs * 2)
                            runTo = runTo.copyOf(runs * 2)
                        }
                        runLine[runs] = line
                        runFrom[runs] = start
                        runTo[runs] = last
                        runs++
                    }
                    start = -1
                }
            }
        }
        firstOfLine[lines] = runs

        // runs over one another, in the line before or the one before that, belong together
        val parent = IntArray(runs) { it }
        fun root(i: Int): Int {
            var r = i
            while (parent[r] != r) r = parent[r]
            var k = i
            while (parent[k] != r) {
                val next = parent[k]
                parent[k] = r
                k = next
            }
            return r
        }
        for (line in 1 until lines) {
            for (i in firstOfLine[line] until firstOfLine[line + 1]) {
                for (j in firstOfLine[max(0, line - 2)] until firstOfLine[line]) {
                    val shared = min(runTo[i], runTo[j]) - max(runFrom[i], runFrom[j]) + 1
                    val shorter = min(runTo[i] - runFrom[i], runTo[j] - runFrom[j]) + 1
                    if (shared * 2 >= shorter) {
                        val a = root(i)
                        val b = root(j)
                        if (a != b) parent[a] = b
                    }
                }
            }
        }
        val a0 = IntArray(runs) { Int.MAX_VALUE }
        val a1 = IntArray(runs) { -1 }
        val c0 = IntArray(runs) { Int.MAX_VALUE }
        val c1 = IntArray(runs) { -1 }
        for (i in 0 until runs) {
            val r = root(i)
            a0[r] = min(a0[r], runLine[i])
            a1[r] = max(a1[r], runLine[i])
            c0[r] = min(c0[r], runFrom[i])
            c1[r] = max(c1[r], runTo[i])
        }
        // Which way each bar runs: where it lies in its first fifth and where in its last. A bar
        // is the two edges of a line as often as one, and a mark may break one of them off at an
        // end: so both its upper and its lower edge are compared, and the one that moved less counts.
        val headLow = IntArray(runs) { Int.MAX_VALUE }
        val headHigh = IntArray(runs) { -1 }
        val tailLow = IntArray(runs) { Int.MAX_VALUE }
        val tailHigh = IntArray(runs) { -1 }
        for (i in 0 until runs) {
            val r = root(i)
            val fifth = max(2, (c1[r] - c0[r] + 1) / 5)
            if (runFrom[i] <= c0[r] + fifth) {
                headLow[r] = min(headLow[r], runLine[i])
                headHigh[r] = max(headHigh[r], runLine[i])
            }
            if (runTo[i] >= c1[r] - fifth) {
                tailLow[r] = min(tailLow[r], runLine[i])
                tailHigh[r] = max(tailHigh[r], runLine[i])
            }
        }
        val found = ArrayList<Bar>()
        for (i in 0 until runs) {
            if (a1[i] < 0 || a1[i] - a0[i] + 1 > maxThick) continue
            var slope = 0f
            if (headHigh[i] >= 0 && tailHigh[i] >= 0) {
                val low = tailLow[i] - headLow[i]
                val high = tailHigh[i] - headHigh[i]
                slope = (if (abs(low) < abs(high)) low else high) / (0.8f * (c1[i] - c0[i] + 1))
            }
            found.add(Bar(a0[i], a1[i], c0[i], c1[i], slope))
        }
        // in a picture full of print, the longest are the ones that can be sides of a box
        if (found.size > MAX_BARS) {
            found.sortByDescending { it.c1 - it.c0 }
            return found.subList(0, MAX_BARS)
        }
        return found
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes
    // ---------------------------------------------------------------------------------------------

    /** Four bars around a patch. [left]…[bottom] is the patch, in whole pixels; it ends before [right] and [bottom]. */
    private class Candidate(
        val left: Int, val top: Int, val right: Int, val bottom: Int,
        val above: Bar, val below: Bar, val before: Bar, val after: Bar,
        val distance: Float,
    ) {
        val area: Int get() = (right - left) * (bottom - top)
    }

    private fun candidates(
        horizontal: List<Bar>, vertical: List<Bar>, scale: Float, tapX: Float, tapY: Float, reach: Float,
    ): MutableList<Candidate> {
        // (the bars leave a pixel of the inside to the lines on every side)
        val minSide = (MIN_SIDE - SIDE_GIVE) * scale
        // (and the far edges of thick lines take the lines in)
        val maxSide = (MAX_SIDE + 2 * MAX_LINE) * scale
        // a box inside one that is within reach is no further off than this
        val far = reach + maxSide
        val found = ArrayList<Candidate>()
        for (above in horizontal) {
            val top = above.a1 + 1
            if (top > tapY + far) continue
            for (below in horizontal) {
                val bottom = below.a0
                val high = bottom - top
                if (high < minSide || high > maxSide || bottom < tapY - far) continue
                // what both of them run along
                val from = max(above.c0, below.c0)
                val to = min(above.c1, below.c1)
                if (to - from + 1 < high * MIN_ASPECT * (1 - 2 * CORNER)) continue
                val giveY = max(2f, CORNER * high)
                for (before in vertical) {
                    val left = before.a1 + 1
                    if (left > tapX + far || left > to) continue
                    if (before.c0 > top + giveY || before.c1 < bottom - 1 - giveY) continue
                    for (after in vertical) {
                        val right = after.a0
                        val wide = right - left
                        if (wide < minSide || wide > maxSide || wide < high * MIN_ASPECT * 0.8f || high < wide * MIN_ASPECT * 0.8f) continue
                        if (right < tapX - far) continue
                        if (after.c0 > top + giveY || after.c1 < bottom - 1 - giveY) continue
                        val giveX = max(2f, CORNER * wide)
                        if (from > left + giveX || to < right - 1 - giveX) continue
                        val dx = max(max(left - tapX, 0f), tapX - right)
                        val dy = max(max(top - tapY, 0f), tapY - bottom)
                        val distance = sqrt(dx * dx + dy * dy)
                        if (distance > far) continue
                        found.add(Candidate(left, top, right, bottom, above, below, before, after, distance))
                        if (found.size >= MAX_CANDIDATES) return found
                    }
                }
            }
        }
        return found
    }

    // ---------------------------------------------------------------------------------------------
    // Measuring: where the sides of a candidate are
    // ---------------------------------------------------------------------------------------------

    /**
     * A candidate, measured: its sides where the paper ends, to a fraction of a pixel.
     *
     * @property paper the colour of its paper
     * @property unseen how many of its sides are hidden by a mark
     * @property distance how far it is from the tap, in pixels; nothing when the tap is in it
     */
    private class Shape(
        val of: Candidate, val paper: Int, val left: Side, val top: Side, val right: Side, val bottom: Side, val distance: Float,
    ) {
        val unseen: Int = (if (left.seen) 0 else 1) + (if (top.seen) 0 else 1) + (if (right.seen) 0 else 1) + (if (bottom.seen) 0 else 1)
        val area: Float get() = (right.inner - left.inner) * (bottom.inner - top.inner)

        /** The same box, taken by other edges of its lines. */
        fun isSameAs(other: Shape): Boolean =
            abs(left.inner - other.left.inner) <= SAME && abs(top.inner - other.top.inner) <= SAME &&
                abs(right.inner - other.right.inner) <= SAME && abs(bottom.inner - other.bottom.inner) <= SAME

        /** [other] lies inside this one. */
        fun holds(other: Shape): Boolean =
            other.left.inner >= left.inner - SAME && other.top.inner >= top.inner - SAME &&
                other.right.inner <= right.inner + SAME && other.bottom.inner <= bottom.inner + SAME

        /**
         * This is only a part of [whole]: it has two sides or three in common with it, and
         * where it has a side of its own, that is a stroke lying in [whole] – one that stops
         * short of the sides it runs between, or does not run the way the side of [whole] does.
         * (A line that parts two cells of a table reaches from side to side and runs straight.)
         */
        fun isPartOf(whole: Shape): Boolean {
            if (whole === this || whole.area <= area || !whole.holds(this)) return false
            var shared = 0
            if (abs(top.inner - whole.top.inner) <= SAME) shared++ else if (!isStroke(of.above, whole.of.above, left.inner, right.inner)) return false
            if (abs(bottom.inner - whole.bottom.inner) <= SAME) shared++ else if (!isStroke(of.below, whole.of.below, left.inner, right.inner)) return false
            if (abs(left.inner - whole.left.inner) <= SAME) shared++ else if (!isStroke(of.before, whole.of.before, top.inner, bottom.inner)) return false
            if (abs(right.inner - whole.right.inner) <= SAME) shared++ else if (!isStroke(of.after, whole.of.after, top.inner, bottom.inner)) return false
            return shared >= 2
        }

        /** [bar], a side of this that should reach from [from] to [to], against the side [line] of the larger box. */
        private fun isStroke(bar: Bar, line: Bar, from: Float, to: Float): Boolean {
            val length = to - from
            val short = max(3f, STROKE_SHORT * length)
            if (bar.c0 > from + short || bar.c1 < to - short) return true
            val off = abs(bar.slope - line.slope)
            return off > STROKE_TILT && off * length > 3f
        }
    }

    /**
     * Measures [c]: the colour of its paper and where its sides are. Null when it cannot be a
     * box: no paper in it that a tick would show on, too small between its lines, or dark
     * along its sides – as a dark square with a little light in it is, white print on a block.
     * A box that was filled in has paper along its lines still, or the filling leaves a side free.
     */
    private fun measure(pixels: IntArray, width: Int, height: Int, scale: Float, c: Candidate, beyond: Int, tapX: Float, tapY: Float): Shape? {
        val wide = c.right - c.left
        val high = c.bottom - c.top
        // The paper is the lightest colour that takes up a fair part of the inside.
        val paper = paperIn(pixels, width, c.left, c.top, c.right, c.bottom) ?: return null
        if (luminance(paper) < MIN_PAPER) return null

        val midX0 = c.left + wide / 4
        val midX1 = c.right - wide / 4
        val midY0 = c.top + high / 4
        val midY1 = c.bottom - high / 4
        var top = side(pixels, width, height, paper, false, midX0, midX1, c.top, c.above.a0 - 1, -1, beyond)
        var bottom = side(pixels, width, height, paper, false, midX0, midX1, c.bottom - 1, c.below.a1 + 1, 1, beyond)
        var left = side(pixels, width, height, paper, true, midY0, midY1, c.left, c.before.a0 - 1, -1, beyond)
        var right = side(pixels, width, height, paper, true, midY0, midY1, c.right - 1, c.after.a1 + 1, 1, beyond)
        if (listOf(top, bottom, left, right).count { it.seen } < SIDES) return null
        // Where a mark covers a side, the line of the box cannot be told from the mark: the line
        // is then taken to be as thick there as on the sides where it can be seen.
        val known = listOf(top, bottom, left, right).filter { it.seen && !it.outer.isNaN() }.map { abs(it.outer - it.inner) }.sorted()
        if (known.isNotEmpty()) {
            val thick = known[known.size / 2]
            if (!top.seen && !top.outer.isNaN()) top = Side(top.outer + thick, top.outer, false)
            if (!left.seen && !left.outer.isNaN()) left = Side(left.outer + thick, left.outer, false)
            if (!bottom.seen && !bottom.outer.isNaN()) bottom = Side(bottom.outer - thick, bottom.outer, false)
            if (!right.seen && !right.outer.isNaN()) right = Side(right.outer - thick, right.outer, false)
        }
        val across = right.inner - left.inner
        val down = bottom.inner - top.inner
        val inset = INSET * scale
        if (across - 2 * inset < (MIN_SIDE - SIDE_GIVE) * scale || down - 2 * inset < (MIN_SIDE - SIDE_GIVE) * scale) return null
        if (across > (MAX_SIDE + SIDE_GIVE) * scale || down > (MAX_SIDE + SIDE_GIVE) * scale) return null
        if (across < down * MIN_ASPECT || down < across * MIN_ASPECT) return null
        val dx = max(max(left.inner - tapX, 0f), tapX - right.inner)
        val dy = max(max(top.inner - tapY, 0f), tapY - bottom.inner)
        return Shape(c, paper, left, top, right, bottom, sqrt(dx * dx + dy * dy))
    }

    // ---------------------------------------------------------------------------------------------
    // A closer look at one box
    // ---------------------------------------------------------------------------------------------

    private fun luminance(colour: Int): Int =
        (((colour shr 16) and 0xFF) * 54 + ((colour shr 8) and 0xFF) * 183 + (colour and 0xFF) * 19) shr 8

    /**
     * Whether [shape] is a box, and if so what is in it. Null when it is none: a circle, or
     * something round on one side.
     */
    private fun look(pixels: IntArray, width: Int, height: Int, scale: Float, shape: Shape): Found? {
        val left = shape.left
        val top = shape.top
        val right = shape.right
        val bottom = shape.bottom
        val paper = shape.paper
        // A box has corners, a circle has none. Two things can show that a corner is there: the
        // paper inside the box, grown from its middle outwards, gets into it; or, where a mark is
        // in the way of that, the outline of the box has a corner there when seen from outside.
        val gaps = cornerGaps(pixels, width, height, paper, left.inner, top.inner, right.inner, bottom.inner)
        val cut = CORNER_CUT * min(right.inner - left.inner, bottom.inner - top.inner) + 0.5f
        val cutOutside = CORNER_CUT * min(right.outer - left.outer, bottom.outer - top.outer) + 0.5f
        var corners = 0
        // How far each corner is rounded, as far as it can be told (see [rounding]).
        val rounded = ArrayList<Float>(4)
        for (k in 0 until 4) {
            val across = if (k % 2 == 0) left else right
            val down = if (k < 2) top else bottom
            val outside = outlineGap(pixels, width, height, paper, across.outer, down.outer, k, cutOutside)
            if (gaps[k] <= cut || outside <= cutOutside) corners++
            val lines = (abs(across.outer - across.inner) + abs(down.outer - down.inner)) / 2f
            rounding(gaps[k], cut, outside, cutOutside, lines)?.let { rounded.add(it) }
        }
        if (corners < CORNERS) return null
        // One corner may be off: something printed across it, or a mark that reaches into it.
        rounded.sort()
        val corner = (if (rounded.size >= 2) rounded[1] else 0f).let { if (it < MIN_ROUNDING * scale) 0f else it }

        // What is in it. (The rim is left out: lines blur into the inside, and on a scan they
        // are not quite straight.)
        val insideLeft = ceil(left.inner).toInt()
        val insideTop = ceil(top.inner).toInt()
        val insideRight = right.inner.toInt()
        val insideBottom = bottom.inner.toInt()
        val rim = max(2, (RIM * min(insideRight - insideLeft, insideBottom - insideTop)).roundToInt())
        val x0 = max(0, insideLeft + rim)
        val y0 = max(0, insideTop + rim)
        val x1 = min(width, insideRight - rim)
        val y1 = min(height, insideBottom - rim)
        val w = x1 - x0
        val h = y1 - y0
        if (w < 4 || h < 4) return null
        val n = w * h
        // Where a corner is rounded, the part of it that belongs to the line is no mark.
        fun round(gap: Float): Float = if (gap > 2f && gap <= cut) gap / 2 + 2f else 0f
        val roundTopLeft = round(gaps[0])
        val roundTopRight = round(gaps[1])
        val roundBottomLeft = round(gaps[2])
        val roundBottomRight = round(gaps[3])
        val ink = BooleanArray(n)
        var inked = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            if (!differ(pixels[y * width + x], paper, INK)) continue
            val fromLeft = x - left.inner
            val fromTop = y - top.inner
            val fromRight = right.inner - 1 - x
            val fromBottom = bottom.inner - 1 - y
            if ((fromLeft < roundTopLeft && fromTop < roundTopLeft) || (fromRight < roundTopRight && fromTop < roundTopRight) ||
                (fromLeft < roundBottomLeft && fromBottom < roundBottomLeft) || (fromRight < roundBottomRight && fromBottom < roundBottomRight)
            ) continue
            ink[(y - y0) * w + (x - x0)] = true
            inked++
        }
        val marked = inked * 100 >= n * MARK_SHARE || hasMark(ink, w, h)
        val inset = INSET * scale
        return Found(left.inner + inset, top.inner + inset, right.inner - inset, bottom.inner - inset, marked, paper, corner)
    }

    /** Corners rounded by less than this many points count as square: the difference is within a line's width. */
    private const val MIN_ROUNDING = 0.5f

    /** The way along both sides to where a quarter circle comes nearest to its corner, as a share of its radius: 2 − √2. */
    private const val ROUND_GAP = 0.586f

    /** By how many pixels the paper in a rounded corner is measured nearer to the corner than it is (see [rounding]). */
    private const val PAPER_SHORT = 0.4f

    /** The same for the outline, seen from outside. */
    private const val LINE_SHORT = 1.4f

    /**
     * The radius a corner is rounded with, in pixels, from the two things that tell:
     *  - how far the paper inside stays away from the corner ([inside], see [cornerGaps]) –
     *    which a mark in the corner makes look like more than it is;
     *  - how far the outline stays away from where its lines would meet ([outside], see
     *    [outlineGap]), less the width of the [lines] – which says nothing for a box that
     *    has no outline, and too little where something else touches the corner.
     * Where both tell, the smaller is taken: a corner is as square as either makes it.
     *
     * @return null when neither tells
     */
    private fun rounding(inside: Float, most: Float, outside: Float, mostOutside: Float, lines: Float): Float? {
        // Both are measured to the corner of the nearest pixel that counts as paper or as line.
        // Where a curve passes at a slant, that pixel is one the curve has cut a corner off, so
        // it is nearer than the curve itself: by about half a pixel for paper, which has to be
        // nearly all paper, and by about a pixel and a half for a line, which shows early.
        val fromInside = if (inside <= most) max(0f, (inside + PAPER_SHORT) / ROUND_GAP) else null
        val fromOutside = if (outside <= mostOutside && !lines.isNaN()) max(0f, (outside + LINE_SHORT) / ROUND_GAP - lines) else null
        return when {
            fromInside == null -> fromOutside
            fromOutside == null -> fromInside
            else -> min(fromInside, fromOutside)
        }
    }

    /**
     * The colour of the paper in a part of the picture: the middle one of its lightest
     * pixels, those within [PAPER_BAND] of the level that the lightest three in a hundred
     * reach – red, green and blue each for itself. Null when the part is too small to tell.
     *
     * The middle one and not the mean: the soft edges of lines and marks are among the light
     * pixels too, a shade darker than the paper each, and a mean would come out a shade
     * darker for them. A patch on white paper has to be white, not nearly white.
     */
    private fun paperIn(pixels: IntArray, width: Int, x0: Int, y0: Int, x1: Int, y1: Int): Int? {
        val w = x1 - x0
        val h = y1 - y0
        if (w < 4 || h < 4) return null
        val n = w * h
        val histogram = IntArray(256)
        for (y in y0 until y1) for (x in x0 until x1) histogram[luminance(pixels[y * width + x])]++
        var level = 255
        var seen = histogram[255]
        while (level > 0 && seen * 100 < n * 3) {
            level--
            seen += histogram[level]
        }
        val least = level - PAPER_BAND
        val red = IntArray(256)
        val green = IntArray(256)
        val blue = IntArray(256)
        var count = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = pixels[y * width + x]
            if (luminance(p) >= least) {
                red[(p shr 16) and 0xFF]++
                green[(p shr 8) and 0xFF]++
                blue[p and 0xFF]++
                count++
            }
        }
        if (count == 0) return null
        fun middle(of: IntArray): Int {
            var value = 255
            var above = of[255]
            while (value > 0 && above * 2 < count) {
                value--
                above += of[value]
            }
            return value
        }
        return (middle(red) shl 16) or (middle(green) shl 8) or middle(blue)
    }

    /**
     * How far the paper inside a box stays away from each of its corners – top left, top
     * right, bottom left, bottom right – in pixels: the way along one side and then along the
     * other, to the nearest bit of paper.
     *
     * The paper is grown from the middle of the box: every pixel of the paper's colour that
     * can be reached from there without crossing anything else. A mark may cut it into
     * pieces (a cross makes four of it), so it is grown from every such pixel in the middle
     * part – but not from the corners themselves, which outside a circle are paper too.
     *
     * @param left the sides of the box, to a fraction of a pixel
     */
    private fun cornerGaps(pixels: IntArray, width: Int, height: Int, paper: Int, left: Float, top: Float, right: Float, bottom: Float): FloatArray {
        // (a little more than the inside: the soft edge of a line is not all line)
        val grow = 2
        val fromX = max(0, left.toInt() - grow)
        val fromY = max(0, top.toInt() - grow)
        val wide = min(width, ceil(right).toInt() + grow) - fromX
        val high = min(height, ceil(bottom).toInt() + grow) - fromY
        if (wide <= 0 || high <= 0) return FloatArray(4) { Float.MAX_VALUE }
        val reached = BooleanArray(wide * high)
        val stack = IntArray(wide * high)
        var held = 0
        val middleX = (left + right) / 2f - fromX
        val middleY = (top + bottom) / 2f - fromY
        val rx = (right - left) * 0.4f
        val ry = (bottom - top) * 0.4f
        for (y in 0 until high) for (x in 0 until wide) {
            val dx = (x + 0.5f - middleX) / rx
            val dy = (y + 0.5f - middleY) / ry
            if (dx * dx + dy * dy < 1f && !differ(pixels[(fromY + y) * width + fromX + x], paper, EDGE)) {
                reached[y * wide + x] = true
                stack[held++] = y * wide + x
            }
        }
        while (held > 0) {
            val i = stack[--held]
            val x = i % wide
            val y = i / wide
            for (k in 0 until 4) {
                val nx = x + (if (k == 0) -1 else if (k == 1) 1 else 0)
                val ny = y + (if (k == 2) -1 else if (k == 3) 1 else 0)
                if (nx < 0 || nx >= wide || ny < 0 || ny >= high) continue
                val j = ny * wide + nx
                if (reached[j] || differ(pixels[(fromY + ny) * width + fromX + nx], paper, EDGE)) continue
                reached[j] = true
                stack[held++] = j
            }
        }
        val gaps = FloatArray(4) { Float.MAX_VALUE }
        for (y in 0 until high) for (x in 0 until wide) {
            if (!reached[y * wide + x]) continue
            // (a pixel reaches from x to x + 1)
            val fromLeft = max(0f, fromX + x - left)
            val fromTop = max(0f, fromY + y - top)
            val fromRight = max(0f, right - (fromX + x + 1))
            val fromBottom = max(0f, bottom - (fromY + y + 1))
            gaps[0] = min(gaps[0], fromLeft + fromTop)
            gaps[1] = min(gaps[1], fromRight + fromTop)
            gaps[2] = min(gaps[2], fromLeft + fromBottom)
            gaps[3] = min(gaps[3], fromRight + fromBottom)
        }
        return gaps
    }

    /**
     * How far inside corner [k] (as in [cornerGaps]) of the outline of a box – ([x], [y]) is
     * where its lines end on the far side – the outline begins: nothing where two lines meet
     * at a corner, a good deal where a ring bends away from it. Measured like [cornerGaps].
     *
     * @return more than [most] when there is nothing of an outline within that, or when what
     *   borders the box does not end at all (a box that is a white patch on a tinted page)
     */
    private fun outlineGap(pixels: IntArray, width: Int, height: Int, paper: Int, x: Float, y: Float, k: Int, most: Float): Float {
        if (x.isNaN() || y.isNaN() || most.isNaN()) return Float.MAX_VALUE
        val leftward = k % 2 == 0
        val upward = k < 2
        val span = most.toInt() + 2
        var least = Float.MAX_VALUE
        for (j in 0 until span) {
            val py = if (upward) y.toInt() + j else ceil(y).toInt() - 1 - j
            if (py < 0 || py >= height) continue
            val offY = max(0f, if (upward) py - y else y - (py + 1))
            for (i in 0 until span) {
                val px = if (leftward) x.toInt() + i else ceil(x).toInt() - 1 - i
                if (px < 0 || px >= width) continue
                if (!differ(pixels[py * width + px], paper, INK)) continue
                val offX = max(0f, if (leftward) px - x else x - (px + 1))
                least = min(least, offX + offY)
            }
        }
        return least
    }

    /** Ink inside a box amounts to a mark from this share of it on, in per cent, however it is spread. */
    private const val MARK_SHARE = 8

    /**
     * Whether the ink inside a box holds a mark: one connected piece that reaches across a
     * quarter of the box at least. Specks of dust on a scan do not.
     */
    private fun hasMark(ink: BooleanArray, w: Int, h: Int): Boolean {
        val reachNeeded = max(3, min(w, h) / 4)
        val piecesNeeded = max(4, w * h * 6 / 1000)
        val seen = BooleanArray(ink.size)
        val stack = IntArray(ink.size)
        for (start in ink.indices) {
            if (!ink[start] || seen[start]) continue
            var top = 0
            stack[top++] = start
            seen[start] = true
            var count = 0
            var minX = w
            var maxX = -1
            var minY = h
            var maxY = -1
            while (top > 0) {
                val i = stack[--top]
                val x = i % w
                val y = i / w
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val k = ny * w + nx
                        if (ink[k] && !seen[k]) {
                            seen[k] = true
                            stack[top++] = k
                        }
                    }
                }
            }
            if (count >= piecesNeeded && max(maxX - minX, maxY - minY) + 1 >= reachNeeded) return true
        }
        return false
    }

    /**
     * One side of a box.
     *
     * @property inner where the inside of the box begins (top, left) or ends (bottom, right)
     * @property outer where the line that borders it ends on the far side; not a number when
     *   it does not end (what borders the box is no line), or was not found
     * @property seen [inner] is where the paper was seen to end; false when something lies
     *   over the side, so that it is only where the bars have it
     */
    private class Side(val inner: Float, val outer: Float, val seen: Boolean)

    /**
     * Where one side of a box is, to a fraction of a pixel: the place where the colour along
     * the middle of the side is half way from the paper to what borders it – and, further
     * out, the place where it is half way back.
     *
     * The bars need not have the side where the paper ends. A mark that touches a line hides
     * its inner edge there, and then the bar is the outer edge of the line: so when the place
     * the bars give is not paper, the paper is looked for further in.
     *
     * @param upright the side is a left or right one (lines are columns), not a top or bottom one
     * @param from first line (column for a top or bottom side, row otherwise) of the stretch the colour is averaged over
     * @param inner the last line of the inside before the side, as the bars have it
     * @param outer the first line beyond the side's bar
     * @param step -1 for a top or left side (the side lies at lower numbers than the inside), 1 for the others
     * @param beyond how many lines a line may be thick: as far as that the paper is looked for on either side of it
     */
    private fun side(
        pixels: IntArray, width: Int, height: Int, paper: Int, upright: Boolean,
        from: Int, to: Int, inner: Int, outer: Int, step: Int, beyond: Int,
    ): Side {
        val lines = if (upright) width else height
        val asBars = (if (step < 0) inner else inner + 1).toFloat()
        if (to <= from) return Side(asBars, Float.NaN, true)
        // How far line [line] is from the colour of the paper: what its pixels are off by, taking
        // the one a quarter up from the least. So a line is paper while a quarter of it is, and
        // dark only where three quarters of it are: a mark that crosses the side, or lies along
        // part of it, does not move it.
        val offs = IntArray(to - from)
        fun off(line: Int): Int {
            if (line < 0 || line >= lines) return 0
            for (k in from until to) {
                val p = if (upright) pixels[k * width + line] else pixels[line * width + k]
                offs[k - from] = max(
                    abs(((p shr 16) and 0xFF) - ((paper shr 16) and 0xFF)),
                    max(abs(((p shr 8) and 0xFF) - ((paper shr 8) and 0xFF)), abs((p and 0xFF) - (paper and 0xFF))),
                )
            }
            offs.sort()
            return offs[offs.size / 4]
        }
        var peak = 0
        var line = inner
        while (line != outer + step) {
            peak = max(peak, off(line))
            line += step
        }
        if (peak < EDGE) return Side(asBars, Float.NaN, true)
        val half = peak / 2f

        /** Outwards from line [on], which is as dark as [dark]: where the line gives way to paper again. */
        fun ends(on: Int, dark: Int): Float {
            var at = on
            var value = dark
            repeat(beyond) {
                val further = at + step
                if (further < 0 || further >= lines) return Float.NaN
                val light = off(further)
                if (light < half) return at + 0.5f + step * (value - half) / (value - light)
                at = further
                value = light
            }
            return Float.NaN
        }

        // from two lines inside the box – or from nearer the side, if a mark leaves no more paper than that …
        line = inner - 2 * step
        var before = off(line)
        var nearer = 0
        while (before >= half && nearer < 2) {
            nearer++
            val value = off(line + nearer * step)
            if (value < half) {
                line += nearer * step
                before = value
            }
        }
        if (before >= half) {
            // … which is not paper. It may be something in the box that comes close to its line
            // – what the box is filled with –, and the bar its edge or both taken for one: then
            // there is a rim of paper further out, and the line beyond that.
            var at = inner
            var value = off(at)
            var rim = false
            for (k in 0 until beyond) {
                val next = at + step
                if (next < 0 || next >= lines) break
                val here = off(next)
                if (here < half) {
                    rim = true
                } else if (rim) {
                    return Side(next + 0.5f - step * (here - half) / (here - value), ends(next, here), true)
                }
                at = next
                value = here
            }
            // Or the bar is the far edge of the line: inwards, to where the paper is.
            repeat(beyond) {
                val further = line - step
                if (further < 0 || further >= lines) return Side(asBars, ends(inner, off(inner)), false)
                val light = off(further)
                if (light < half) return Side(line + 0.5f - step * (before - half) / (before - light), ends(line, before), true)
                line = further
                before = light
            }
            // nothing but a mark, as far in as a line may be thick
            var on = inner
            var dark = off(on)
            while (dark < half && on != outer) {
                on += step
                dark = off(on)
            }
            return Side(asBars, if (dark >= half) ends(on, dark) else Float.NaN, false)
        }
        // … outwards: the first line that is more than half way to what borders the box
        while (line != outer + step) {
            val next = line + step
            val here = off(next)
            if (here >= half) {
                // between the middles of the two lines, where the half way mark is crossed
                return Side(next + 0.5f - step * (here - half) / (here - before), ends(next, here), true)
            }
            before = here
            line = next
        }
        return Side(asBars, Float.NaN, true)
    }
}
