package io.github.legacylive88.simplepdfs.pdfcore.internal

import kotlin.math.max
import kotlin.math.min

/**
 * One thing on a page as the planner sees it: a line of text, or anything else that takes up
 * room – a rule, a shape, a picture, text that runs up the margin. All measures are display
 * space: x to the right, y down, in points.
 */
internal class FlowItem(
    /** For a line of upright text: where it stands. For everything else the same as [bottom]. */
    @JvmField val baseline: Float,
    @JvmField val left: Float, @JvmField val top: Float, @JvmField val right: Float, @JvmField val bottom: Float,
    /** Size of the type; 0 for what is not upright text. */
    @JvmField val size: Float,
    /** Index of the paragraph a line of upright text belongs to; -1 for everything else. */
    @JvmField val paragraph: Int,
    /** A path of lines and curves, which may be made longer; see [slanted]. */
    @JvmField val path: Boolean = false,
    /** For a path: the heights at which it cannot be cut and pulled apart (see [Graphic.slanted]). */
    @JvmField val slanted: FloatArray? = null,
    /** What this stands for: a [TextLine], a [Graphic]. The planner does not look at it. */
    @JvmField val source: Any? = null,
) {
    val isText: Boolean get() = paragraph >= 0

    /** Part of what every page has: a running head, a page number, the rule beside them. It stays. */
    @JvmField var furniture: Boolean = false

    /** As large as the page or reaching out of the part that text is in: a frame, a ground, a stripe down the side. It stays. */
    @JvmField var pageLevel: Boolean = false

    /**
     * Stands by itself in the margin at the foot of the page, below where text goes: initials
     * in a corner, a stamp, a line at the foot of the first page. It stays ([furniture] is
     * set as well), and nothing waits for it: the last line of the text may stand beside it
     * or reach into it, as it could before.
     */
    @JvmField var margin: Boolean = false

    /** For a path: the lowest it could reach and still be seen (see [Graphic.room]). */
    @JvmField var room: Float = Float.MAX_VALUE

    /** True when the path can be made longer or shorter at the height [y] without bending anything. */
    fun straightAt(y: Float): Boolean {
        if (!path) return false
        val s = slanted ?: return true
        var i = 0
        while (i < s.size) {
            if (y > s[i] - 0.05f && y < s[i + 1] + 0.05f) return false
            i += 2
        }
        return true
    }
}

/** A page as the planner sees it. */
internal class FlowPage(
    @JvmField val width: Float,
    @JvmField val height: Float,
    @JvmField val items: List<FlowItem>,
    /** The lowest a baseline of the text may stand on this page (see [FlowSurvey]). */
    @JvmField val lastBaseline: Float,
    /** The lowest anything that is drawn may reach. */
    @JvmField val lowestEdge: Float,
)

/** The paragraph that is being edited, as it was and as it will be. */
internal class FlowRequest(
    @JvmField val paragraph: Int,
    @JvmField val left: Float, @JvmField val top: Float, @JvmField val right: Float,
    @JvmField val firstBaseline: Float,
    @JvmField val lastBaseline: Float,
    @JvmField val size: Float,
    /** Where its last line will stand, as far as it is set on this page. Null when the paragraph is deleted. */
    @JvmField val newLastBaseline: Float?,
    /**
     * The paragraph has more lines than the page has room for and goes on on the next page.
     * Whatever is below it then leaves the page with it, however little that is.
     */
    @JvmField val splits: Boolean = false,
    /** The top of its last line. Where it is not given, the line is taken to be as tall as type usually is ([Survey.ASCENT]). */
    @JvmField val lastTop: Float = Float.NaN,
)

/** Why the text below a paragraph is left where it is. */
internal enum class FlowRefusal {
    /** The paragraph does not read across the page, or is part of what every page has. */
    NOT_BODY_TEXT,

    /** Other text or a picture lies across the paragraph's last line, so that there is no saying what is below it. */
    ENTANGLED,

    /** The text is set in columns and its column is full. */
    COLUMN_FULL,

    /** A frame around the text would have to grow beyond the part of the page that text is in. */
    FRAME_FULL,

    /** The page is written in a way that does not allow moving parts of it (see [GlyphExtractor.immovable]). */
    IMMOVABLE,

    /** What no longer fits on the page would fill more pages than may be added, or holds something larger than a page. */
    TOO_FAR,

    /** What no longer fits on the page cannot be taken to the next one. */
    PAGE_FULL,
}

internal class FlowRefused(@JvmField val why: FlowRefusal, detail: String) : Exception("$why: $detail")

/** What is to happen to a page. */
internal class FlowPlan(
    /** True when the text is set in columns and only the paragraph's own column moves. */
    @JvmField val columns: Boolean,
    /**
     * The height below which everything that moves lies: a point of a path that is made
     * longer moves if it is below this.
     */
    @JvmField val cut: Float,
    /** How far it moves: down when positive. */
    @JvmField val shift: Float,
    /** What moves, from the top of the page down. */
    @JvmField val moved: List<FlowItem>,
    /** Paths that are made longer or shorter by [shift] at [cut]: the lines down a table, a frame around the text. */
    @JvmField val stretched: List<FlowItem>,
    /** Those of [moved] that no longer fit on the page, from the top down. Empty when all fits. */
    @JvmField val overflow: List<FlowItem>,
    /**
     * What is below the paragraph and stays all the same, because it would otherwise have had
     * to leave the page and there was white space to use up instead (see
     * [FlowPlanner.heldBack]). It is not among [moved].
     */
    @JvmField val held: List<FlowItem> = emptyList(),
) {
    val nothingMoves: Boolean get() = moved.isEmpty() && stretched.isEmpty()

    /** Those of [moved] that stay on the page, from the top down. */
    val kept: List<FlowItem>
        get() {
            if (overflow.isEmpty()) return moved
            val gone = HashSet<FlowItem>(overflow)
            return moved.filter { it !in gone }
        }
}

/**
 * Decides what on a page moves when a paragraph becomes longer or shorter.
 *
 * A PDF has no notion of text that follows other text: a page is a set of things at fixed
 * places. What a reader sees as "the text below" has to be found from where things are.
 * This is pure geometry – it knows nothing of PDF – so that every case can be tested with a
 * handful of boxes.
 *
 * ## The rules
 *
 * **The cut.** What is below the last line of the paragraph moves; what is beside it or
 * above it stays. A line of text is below when its baseline is; a rule or picture is below
 * when its top is, so that the rule under a row of a table moves and the underline of the
 * paragraph's own last line does not.
 *
 * **A paragraph is never pulled apart.** If the cut would run through other text – a taller
 * cell in the same row of a table, the neighbouring column of an article – there are two
 * readings, told apart by what is below the edited paragraph:
 *  - *Rows.* Nothing of the paragraph's own column lies beside the other text. Then that text
 *    is a taller neighbour in the same row: the cut moves down to its last line, and what is
 *    below moves only by as much as the edited paragraph outgrows it.
 *  - *Columns.* Text of the paragraph's own column does lie beside it. Then the two are
 *    columns that have nothing to do with each other: only what is below the paragraph in
 *    its own column moves, the other column stays as it is.
 *
 * **Everything below moves by the same distance.** Spacing is kept as it was, as in a word
 * processor. When the paragraph is deleted, what followed comes up by the paragraph and the
 * smaller of the two spaces it stood between – or, if it was set well apart from the
 * paragraph, by the paragraph alone.
 *
 * **What stays:** what every page has (running heads, page numbers), what is as large as the
 * page (frames, grounds), and a picture that reaches across the cut.
 *
 * **Frames grow.** A box or a rule that reaches across the cut and consists of straight
 * lines – the lines down a table, the frame around a paragraph – is made longer by as much
 * as the text below it moves.
 *
 * **White space is used up before anything leaves the page.** Where what would have to leave
 * is set well apart from what is above it, it stays and the text above comes down towards
 * it: see [heldBack].
 *
 * **What no longer fits leaves the page**, from the first thing that would pass the lowest
 * line of text down: see [FlowPlan.overflow]. A paragraph may be parted between two of its
 * lines there, as a page break parts it in any book. A table that is held together by
 * lines down the page is not parted: it leaves as a whole, or the page is left as it is.
 * Neither are columns of text that stand side by side: what does not fit at the foot of one
 * belongs at the head of the next, not on the next page.
 *
 * **A label is not parted from what stands under it.** Where nothing but rules, boxes or
 * pictures would leave – the lines to write on at the foot of a form, the box for a remark,
 * a signature under the closing of a letter – the short paragraph they stand right under
 * leaves with them, and lines of one length that stand one under the other leave together:
 * see [overflowOf].
 */
internal object FlowPlanner {

    /** How much of a line's size its baseline has to be below the cut to count as below. */
    private const val TEXT_BELOW = 0.5f

    /** How far below the baseline of the last line, in its size, a rule or picture has to begin to count as below. */
    private const val GRAPHIC_BELOW = 0.25f

    /** Things overlap sideways when they share more than this, in points. */
    private const val OVERLAP = 1f

    /** The distance, in sizes of the type, that a paragraph keeps from the lower edge of what it stands in or on. */
    private const val CLEAR = 0.25f

    /** How near, in sizes of the type, a line down the page has to be to moving text to be a line of its table. */
    private const val REACH = 1.5f

    /** Lines and boxes that are no further apart than this, in points, are drawn as one thing: the grid of a table. */
    private const val TOUCH = 1f

    /** A paragraph of this many lines or more is running text rather than the cell of a table (see [partsColumns]). */
    private const val LONG = 5

    /**
     * Two lines whose baselines are further apart than this, in sizes of the type, are set
     * apart on purpose and not by the spacing of the text: three empty lines and more.
     */
    private const val SPACE_BETWEEN_LINES = 4f

    /** The same between text and a rule or picture, edge to edge. */
    private const val SPACE_TO_GRAPHIC = 3f

    /**
     * How much white space, edge to edge and in sizes of the type, is left between what
     * comes down and what is held back for it (see [heldBack]): an empty line.
     */
    private const val SPACE_LEFT = 1f

    /**
     * A paragraph of no more lines than this is a label, a caption or the closing of a letter
     * rather than running text: what stands right under it belongs to it (see [overflowOf]).
     */
    const val LABEL = 2

    /** How far below the baseline of such a paragraph, in sizes of its type, what stands right under it begins at most: an empty line between them. */
    const val FOLLOW = 2f

    /**
     * Rules or boxes of one length that stand one under the other, no further apart than
     * this in points, are a series: lines to write on, the rows of a table without lines
     * down it. (Points and not sizes of the type: what is written on by hand is spaced for
     * the hand – 12 mm at most.)
     */
    const val SERIES = 34f

    /**
     * A move of less than this, in sizes of the type, is not made: nobody would see it, and a
     * page is not taken apart for it. (It comes about when a cell of a table outgrows its
     * neighbour by the difference between two ways of spacing lines.)
     */
    private const val TOO_LITTLE = 0.1f

    fun plan(page: FlowPage, r: FlowRequest): FlowPlan {
        val movable = ArrayList<FlowItem>()
        for (item in page.items) {
            if (item.isText && item.paragraph == r.paragraph) continue
            if (item.furniture || item.pageLevel) continue
            movable.add(item)
        }
        movable.sortWith(compareBy({ it.top }, { it.left }))

        var cutBase = r.lastBaseline
        var cutSize = r.size
        fun below(item: FlowItem): Boolean =
            if (item.isText) item.baseline > cutBase + TEXT_BELOW * min(item.size, cutSize)
            else item.top >= cutBase + GRAPHIC_BELOW * cutSize

        fun threshold(): Float = cutBase + GRAPHIC_BELOW * cutSize

        /** Something that is not text, reaches across the cut and cannot be made longer there. */
        fun wall(item: FlowItem): Boolean {
            if (item.isText) return false
            val t = threshold()
            return item.top < t - 0.01f && item.bottom > t + 0.5f && !item.straightAt(t)
        }

        // 1. What is below the paragraph in its own column, with the cut where the paragraph ends.
        val belowFirst = movable.filter { below(it) }
        val shadow = shadowOf(belowFirst, r.left, r.right)
        val wallsFirst = movable.filter { wall(it) }

        // 2. What the cut would pull apart: move it down, as long as nothing of the paragraph's
        //    own column is passed.
        val byParagraph = HashMap<Int, ArrayList<FlowItem>>()
        for (item in movable) if (item.isText) byParagraph.getOrPut(item.paragraph) { ArrayList() }.add(item)
        var columns = false
        var extended = false
        var round = 0
        while (true) {
            var next = cutBase
            var nextSize = cutSize
            var blocked = false
            for (lines in byParagraph.values) {
                if (lines.size < 2) continue
                var above = false
                var under = false
                var last = lines[0]
                for (line in lines) {
                    if (below(line)) under = true else above = true
                    if (line.baseline > last.baseline) last = line
                }
                if (!above || !under) continue
                val overP = min(lines.maxOf { it.right }, r.right) - max(lines.minOf { it.left }, r.left) > OVERLAP
                if (overP || lines.any { it in shadow }) {
                    if (round == 0 && overP) {
                        throw FlowRefused(FlowRefusal.ENTANGLED, "other text lies across the last line of the paragraph")
                    }
                    blocked = true
                    continue
                }
                if (last.baseline > next) {
                    next = last.baseline
                    nextSize = last.size
                }
            }
            for (item in movable) {
                if (!wall(item)) continue
                if (item in shadow) {
                    blocked = true
                    continue
                }
                val asBaseline = item.bottom - GRAPHIC_BELOW * cutSize
                if (asBaseline > next) {
                    next = asBaseline
                    nextSize = cutSize
                }
            }
            if (blocked) {
                columns = true
                break
            }
            if (next <= cutBase + 0.01f) break
            // would the longer cut pass something of the paragraph's own column?
            val passed = shadow.any {
                if (it.isText) it.baseline <= next + TEXT_BELOW * min(it.size, nextSize) else it.top < next + GRAPHIC_BELOW * nextSize
            }
            if (passed) {
                columns = true
                break
            }
            cutBase = next
            cutSize = nextSize
            extended = true
            round++
            if (round > 50) break
        }
        if (!columns) {
            // What is below the cut but not under the paragraph: the next rows of a table,
            // or the rest of another column?
            val side = movable.filter { below(it) && it !in shadow }
            if (side.isNotEmpty()) {
                val beside = movable.filter { !below(it) && it.bottom > r.top + 0.5f }
                if (looksLikeColumns(side, shadow, beside)) columns = true
            }
        }
        if (columns) {
            cutBase = r.lastBaseline
            cutSize = r.size
            extended = false
        }

        // 3. What moves.
        val moved = ArrayList<FlowItem>()
        if (columns) {
            // of a paragraph the cut runs through, nothing moves
            val apart = HashSet<Int>()
            for ((id, lines) in byParagraph) if (lines.any { below(it) } && lines.any { !below(it) }) apart.add(id)
            for (item in shadow) if (!(item.isText && item.paragraph in apart)) moved.add(item)
        } else {
            for (item in movable) if (below(item)) moved.add(item)
        }

        // 4. How far.
        val newLast = r.newLastBaseline ?: run {
            // The paragraph is gone. What followed it comes up by the paragraph and one of
            // the two spaces it stood between: the smaller one. Between paragraphs set alike
            // that is the same as taking the paragraph's place; where a heading follows, or
            // precedes, the wider space is the one that is left.
            val first = moved.firstOrNull() ?: return FlowPlan(columns, threshold(), 0f, emptyList(), emptyList(), emptyList())
            var above: FlowItem? = null
            var ownBottom = -Float.MAX_VALUE
            for (item in page.items) {
                if (item.isText && item.paragraph == r.paragraph) {
                    ownBottom = max(ownBottom, item.bottom)
                    continue
                }
                if (item.pageLevel || item.bottom > r.top + 0.5f) continue
                if (min(item.right, r.right) - max(item.left, r.left) <= OVERLAP) continue
                if (above == null || item.bottom > above.bottom) above = item
            }
            if (ownBottom == -Float.MAX_VALUE) ownBottom = r.lastBaseline + GRAPHIC_BELOW * r.size
            // taking the paragraph's place closes the space below it …
            var move = if (first.isText) first.baseline - r.firstBaseline else first.top - r.top
            var space = if (first.isText) first.baseline - r.lastBaseline else first.top - ownBottom
            var other = first
            if (above != null) {
                // … keeping the distance to the paragraph closes the space above it
                val keeping = if (above.isText) r.lastBaseline - above.baseline else ownBottom - above.bottom
                if (keeping < move) {
                    move = keeping
                    space = if (above.isText) r.firstBaseline - above.baseline else r.top - above.bottom
                    other = above
                }
            }
            // What is set well apart from the paragraph – a line at the foot of a form, the
            // next block of a poster – has its place for a reason of its own: it comes up by
            // what the paragraph took up and no more.
            val ordinary = if (other.isText) SPACE_BETWEEN_LINES * max(r.size, other.size) else SPACE_TO_GRAPHIC * r.size
            if (space > ordinary) move = ownBottom - r.top
            r.lastBaseline - max(move, 0f)
        }
        var shift = when {
            columns -> newLast - r.lastBaseline
            newLast >= r.lastBaseline -> max(0f, newLast - cutBase)
            extended -> 0f
            else -> {
                // Shorter: what is below comes up, but no nearer to what stands beside the
                // paragraph's old lines than it was to the paragraph.
                var band = newLast
                val t = threshold()
                for (item in movable) {
                    if (below(item)) continue
                    // what lies over the paragraph itself is its own: an underline, a ground
                    if (min(item.right, r.right) - max(item.left, r.left) > OVERLAP) continue
                    // a line down a table gets shorter with its row
                    if (item.path && item.top < t - 0.01f && item.bottom > t + 0.5f && item.straightAt(t)) continue
                    val b = if (item.isText) item.baseline else item.bottom - GRAPHIC_BELOW * cutSize
                    // what reaches as far down as the paragraph did, or a little further, keeps the row as it is
                    if (b > band) band = min(b, r.lastBaseline)
                }
                band - r.lastBaseline
            }
        }
        if (kotlin.math.abs(shift) < TOO_LITTLE * cutSize) shift = 0f

        /**
         * What lies across the end of the paragraph, over the paragraph itself, and is neither
         * moved nor made longer – the picture it stands on, the balloon around it, a stamp
         * that begins on its last line – leaves the paragraph the room it has and no more.
         * (Beside the paragraph such a thing is a neighbour in its row, which the paragraph
         * may outgrow: see 2. And a thing behind some of its words only, a tint or a ring
         * drawn around them, says nothing.) The measures are those by which a paragraph that
         * is changed where it stands finds its room (ParagraphEditor.plan), so that it finds
         * none where this refuses.
         *
         * @param inItsRow nothing moves: the paragraph grows into room its row already has.
         *   A frame of straight lines around it is then no narrower for it than for the
         *   neighbour that made the room.
         */
        fun leaveStanding(going: Set<FlowItem>, growing: Set<FlowItem>, inItsRow: Boolean) {
            if (newLast <= r.lastBaseline + TOO_LITTLE * r.size) return
            val from = r.lastBaseline + GRAPHIC_BELOW * r.size
            val to = newLast + GRAPHIC_BELOW * r.size
            val lastTop = if (r.lastTop.isNaN()) r.lastBaseline - Survey.ASCENT * r.size else r.lastTop
            val within = lastTop + GRAPHIC_BELOW * r.size
            val keep = CLEAR * r.size
            for (item in page.items) {
                if (item.isText || item.pageLevel || item.margin || item in going || item in growing) continue
                if (min(item.right, r.right) - max(item.left, r.left) <= OVERLAP) continue
                if (item.top >= from || item.bottom <= from + 0.5f) continue
                if (item.top >= within) {
                    throw FlowRefused(FlowRefusal.ENTANGLED, "something that cannot move begins within the paragraph's last line")
                }
                if (inItsRow && item.straightAt(from)) continue
                val around = item.top <= r.top + GRAPHIC_BELOW * r.size && item.left <= r.left + keep && item.right >= r.right - keep
                if (around && to > item.bottom - keep) {
                    throw FlowRefused(FlowRefusal.FRAME_FULL, "what the paragraph stands in or on cannot be made longer")
                }
            }
        }

        if (r.splits) {
            if (columns) throw FlowRefused(FlowRefusal.COLUMN_FULL, "the column has no room for the longer paragraph")
            // as far as the paragraph goes on this page, and nothing of it beside a taller neighbour
            shift = max(0f, (r.newLastBaseline ?: r.lastBaseline) - r.lastBaseline)
        } else if (shift == 0f) {
            leaveStanding(HashSet(moved), emptySet(), inItsRow = true)
            return FlowPlan(columns, threshold(), 0f, emptyList(), emptyList(), emptyList())
        }

        // 5. In columns, a picture that reaches across the cut stays where it is. Text of the
        //    paragraph's column must not be on it: then it is no neighbour but a ground, and
        //    the text belongs where it is.
        val cut = threshold()
        if (columns) {
            for (w in wallsFirst) {
                for (m in moved) {
                    if (min(m.right, w.right) - max(m.left, w.left) <= OVERLAP) continue
                    if (min(m.bottom, w.bottom) - max(m.top, w.top) > OVERLAP) {
                        throw FlowRefused(FlowRefusal.ENTANGLED, "a picture lies across the paragraph's last line and under the text below it")
                    }
                }
            }
        }

        // 6. In columns, what stays – the other column, a picture beside the text – decides
        //    how far the paragraph's own column can go.
        //
        //    Coming up, nothing is brought nearer to something that stays than it was to
        //    whatever stood above it before: the first thing that would be is left where it
        //    is, whole, and so is everything below it, so that what follows it keeps its
        //    distance to it. (A rule across both columns cannot come up while the other
        //    column is as long as it was.)
        //
        //    Going down, something that stands under another column as well – a rule or a
        //    note below both, a heading across the page – makes room only if it has to:
        //    where the column that grows still ends as far above it as the nearest thing
        //    did before, it stays, and so does everything below it. For the rest, nothing
        //    should be in the way; if something is, the page is not what it was taken for.
        //
        //    (In rows neither happens: everything below moves, and coming up the distance
        //    is measured so that nothing is met; see 9.)
        if (columns) {
            val staying = ArrayList<FlowItem>()
            val own = ArrayList<FlowItem>()
            for (item in page.items) {
                if (item.isText && item.paragraph == r.paragraph) {
                    own.add(item)
                    continue
                }
                if (item.pageLevel) continue
                if (item !in moved) staying.add(item)
            }
            val topOf = HashMap<Int, Float>()
            for (m in moved) if (m.isText) topOf[m.paragraph] = min(topOf[m.paragraph] ?: Float.MAX_VALUE, m.top)
            fun unitTop(m: FlowItem): Float = if (m.isText) topOf.getValue(m.paragraph) else m.top
            fun sideways(a: FlowItem, b: FlowItem): Boolean = min(a.right, b.right) - max(a.left, b.left) > OVERLAP
            fun wasAbove(a: FlowItem, b: FlowItem): Boolean = a.bottom <= b.top + 0.5f
            /** How near [m] stands to the nearest thing above it. */
            fun clearance(m: FlowItem): Float {
                var least = Float.MAX_VALUE
                for (t in page.items) {
                    if (t === m || t.pageLevel || !sideways(m, t) || !wasAbove(t, m)) continue
                    least = min(least, m.top - t.bottom)
                }
                return least
            }
            fun aboveParagraph(s: FlowItem): Boolean =
                if (s.isText) s.baseline < r.firstBaseline - 0.5f * min(s.size, r.size) else s.bottom <= r.top + 0.5f

            var stop = Float.MAX_VALUE
            if (shift < 0f) {
                for (m in moved) {
                    var keep = Float.NaN
                    for (s in staying) {
                        if (!sideways(m, s) || !wasAbove(s, m) || aboveParagraph(s)) continue
                        if (keep.isNaN()) keep = clearance(m)
                        if (m.top + shift - s.bottom < keep - 0.05f) {
                            stop = min(stop, unitTop(m))
                            break
                        }
                    }
                }
            } else {
                for (m in moved) {
                    val top = unitTop(m)
                    if (top >= stop) continue
                    val shared = staying.any { s -> !s.furniture && sideways(m, s) && wasAbove(s, m) && !aboveParagraph(s) }
                    if (!shared) continue
                    // has the whole of it room where it is?
                    var room = true
                    for (u in moved) {
                        if (unitTop(u) != top || (u.isText != m.isText) || (u.isText && u.paragraph != m.paragraph) || (!u.isText && u !== m)) continue
                        val keep = clearance(u)
                        for (t in moved.asSequence() + own.asSequence()) {
                            if (t === u || (t.isText && u.isText && t.paragraph == u.paragraph)) continue
                            if (!sideways(u, t) || !wasAbove(t, u)) continue
                            if (t.bottom + shift + keep > u.top + 0.05f) room = false
                        }
                    }
                    if (room) stop = top
                }
            }
            if (stop < Float.MAX_VALUE) moved.removeAll { unitTop(it) >= stop - 0.05f }
            if (shift > 0f) {
                val going = HashSet<FlowItem>(moved)
                for (m in moved) {
                    for (s in page.items) {
                        if (s.pageLevel || s in going || (s.isText && s.paragraph == r.paragraph)) continue
                        if (!sideways(m, s) || !wasAbove(m, s)) continue
                        if (s.margin) continue
                        if (m.bottom + shift > s.top + 0.5f) {
                            if (s.furniture) throw FlowRefused(FlowRefusal.COLUMN_FULL, "the column would run into what stands at the foot of every page")
                            throw FlowRefused(FlowRefusal.ENTANGLED, "something that cannot move is where the text below would go")
                        }
                    }
                }
            }
        }

        // 7. The longer paragraph itself must have the room it takes: where its new lines go,
        //    nothing may be left standing.
        if (newLast > r.lastBaseline) {
            val from = r.lastBaseline + GRAPHIC_BELOW * r.size
            val to = newLast + GRAPHIC_BELOW * r.size
            for (item in page.items) {
                if (item.pageLevel || item.margin || (item.isText && item.paragraph == r.paragraph) || item in moved) continue
                if (min(item.right, r.right) - max(item.left, r.left) <= OVERLAP) continue
                // what reaches up into the paragraph's old lines was under or behind it before
                if (item.top < from) continue
                if (item.top < to) throw FlowRefused(FlowRefusal.ENTANGLED, "something that cannot move is where the longer paragraph would go")
            }
        }

        // 8. Straight paths across the cut: the lines down a table and frames grow with what is in them.
        val stretched = ArrayList<FlowItem>()
        for (item in movable) {
            if (item.isText || !item.path) continue
            if (!(item.top < cut - 0.01f && item.bottom > cut + 0.5f) || !item.straightAt(cut)) continue
            val around = item.left <= r.left + 1f && item.right >= r.right - 1f && item.top <= r.top + 1f
            val reach = REACH * cutSize
            val beside = !columns && moved.any { m ->
                m.top < item.bottom && m.left - reach <= item.right && m.right + reach >= item.left
            }
            if (!around && !beside) continue
            if (r.splits) {
                throw FlowRefused(FlowRefusal.FRAME_FULL, "a frame or a table with lines down it cannot go on on the next page")
            }
            if (shift < 0f && item.bottom + shift <= cut + 0.5f) continue
            if (shift > 0f && item.bottom + shift > page.lowestEdge) {
                throw FlowRefused(FlowRefusal.FRAME_FULL, "a frame or line down the page would reach below where the page's content ends")
            }
            if (shift > 0f && item.bottom + shift > item.room + 0.05f) {
                throw FlowRefused(FlowRefusal.FRAME_FULL, "a frame or line down the page would reach out of what it is clipped to")
            }
            stretched.add(item)
        }

        // 8b. What lies across the end of the paragraph and is neither moved nor made longer
        //     leaves the paragraph the room it has and no more.
        leaveStanding(HashSet(moved), HashSet(stretched), inItsRow = false)

        // 9. Coming up in rows, nothing may be brought nearer to what stays beside the paragraph
        //    than the rows of the paragraph's own column are to each other – two lines that
        //    were a paragraph's space apart do not end up a line's space apart, let alone
        //    closer. If that would happen the page is not what it was taken for, and is left
        //    alone. (What stands above the paragraph is not looked at: nothing comes nearer to
        //    it than the paragraph's own first line was.)
        if (!columns && shift < 0f) {
            var rowGap = Float.NaN
            for (item in shadow) {
                if (!item.isText) continue
                val gap = item.baseline - cutBase
                if (rowGap.isNaN() || gap < rowGap) rowGap = gap
            }
            val going = HashSet<FlowItem>(moved)
            val growing = HashSet<FlowItem>(stretched)
            for (m in moved) {
                for (s in page.items) {
                    if (s.pageLevel || s in going || (s.isText && s.paragraph == r.paragraph)) continue
                    if (min(m.right, s.right) - max(m.left, s.left) <= OVERLAP) continue
                    val above = if (s.isText) s.baseline < r.firstBaseline - 0.5f * min(s.size, r.size) else s.bottom <= r.top + 0.5f
                    if (above) continue
                    if (m.isText && s.isText) {
                        val before = m.baseline - s.baseline
                        if (before <= 0f) continue
                        val least = min(before, if (rowGap.isNaN()) 1.15f * max(m.size, s.size) else rowGap)
                        if (before + shift < least - 0.25f) {
                            throw FlowRefused(FlowRefusal.ENTANGLED, "text beside the paragraph's column would be pushed into what is above it")
                        }
                    } else {
                        // one of them is no text: what was wholly above must still be –
                        // however thin either is, so that a rule is not taken past a line
                        val bottom = if (s in growing) s.bottom + shift else s.bottom
                        if (s.bottom <= m.top + 0.5f && m.top + shift < bottom - 0.5f) {
                            throw FlowRefused(FlowRefusal.ENTANGLED, "something beside the paragraph's column would be pushed into what is above it")
                        }
                    }
                }
            }
        }

        // 10. What no longer fits – once the white space the page has is used up.
        var overflow: List<FlowItem> = when {
            r.splits -> ArrayList(moved)
            shift > 0f -> overflowOf(page, moved, shift)
            else -> emptyList()
        }
        var held: List<FlowItem> = emptyList()
        if (overflow.isNotEmpty() && !r.splits && !columns) {
            var ceiling = cut
            for (s in stretched) ceiling = max(ceiling, s.bottom)
            held = heldBack(moved, overflow, shift, ceiling, cutSize)
            if (held.isNotEmpty()) {
                moved.removeAll(HashSet(held))
                overflow = emptyList()
            }
        }
        if (overflow.isNotEmpty()) {
            if (columns) throw FlowRefused(FlowRefusal.COLUMN_FULL, "the column has no room for the longer paragraph")
            if (partsColumns(overflow, page.items)) {
                throw FlowRefused(FlowRefusal.COLUMN_FULL, "columns of text stand side by side where the page is full")
            }
            // a line down a table that stays must not be left reaching down beside rows that are gone
            val first = overflow.minOf { it.top }
            if (stretched.any { it.bottom > first + 0.5f }) {
                throw FlowRefused(FlowRefusal.FRAME_FULL, "a table with lines down it cannot go on on the next page")
            }
        }
        return FlowPlan(columns, cut, shift, moved, stretched, overflow, held)
    }

    /**
     * Before anything leaves a page, the white space on it is used up.
     *
     * Where what would have to leave stands well apart from what is above it – by more than
     * three empty lines: the line to sign on at the foot of a letter, a note at the foot of a
     * form, a signature put low on the page – it has its place for a reason of its own. What
     * is above it comes down towards it and it stays where it is, as long as an empty line is
     * left between the two. The lowest such place is taken, so that as little as can be
     * stays behind.
     *
     * @param moved what moves down by [shift]
     * @param overflow those of it that would no longer fit on the page
     * @param ceiling how far down that reaches which stands above everything in [moved] and
     *   comes down with it: the paragraph or its row, a frame that grows
     * @param size the size of the type there
     * @return those of [moved] that stay after all – everything below the white space that
     *   is used –, from the top down; empty where no white space will do
     */
    fun heldBack(moved: List<FlowItem>, overflow: List<FlowItem>, shift: Float, ceiling: Float, size: Float): List<FlowItem> {
        if (overflow.isEmpty() || shift <= 0f) return emptyList()
        val first = overflow.minOf { it.top }
        val sorted = moved.sortedWith(compareBy({ it.top }, { it.left }))
        var reach = ceiling
        var above = size
        var best = -1
        for ((k, item) in sorted.withIndex()) {
            if (item.top > first + 0.05f) break
            val s = max(above, item.size)
            val space = item.top - reach
            if (space > SPACE_TO_GRAPHIC * s && space - shift >= SPACE_LEFT * s) best = k
            if (item.bottom > reach) {
                reach = item.bottom
                if (item.isText) above = item.size
            }
        }
        return if (best < 0) emptyList() else ArrayList(sorted.subList(best, sorted.size))
    }

    /**
     * Of what moves down a page by [shift], that which no longer fits on it: everything from
     * the first thing down that would pass the lowest line of text.
     *
     * What is drawn as one goes as one. Lines and boxes that touch – the grid of a table –
     * are not parted: when one of them leaves, those it touches leave, and with them
     * everything from the highest of them down.
     *
     * And nothing that is drawn leaves without the words it belongs to. Where no line of
     * text would leave – only a rule, a box, a picture that stands lowest on the page and has
     * no room to go down, while the text above it has – two things are looked for above
     * what leaves, in this order:
     *  - the *label* it stands right under: a paragraph of one or two lines ([LABEL]) no
     *    more than an empty line above it ([FOLLOW]). It leaves as well – "Remarks:" with
     *    the box for them, the closing of a letter with the signature under it, a caption
     *    with its figure. Running text is no label: a picture under the last line of a long
     *    paragraph leaves by itself.
     *  - a *series* it carries on: a rule or box of the same length right above it
     *    ([SERIES]). Lines to write on leave together, and so on up to their label.
     */
    fun overflowOf(page: FlowPage, moved: List<FlowItem>, shift: Float): List<FlowItem> {
        var first = Float.MAX_VALUE
        for (m in moved) {
            val over = if (m.isText) m.baseline + shift > page.lastBaseline + 0.05f else m.bottom + shift > page.lowestEdge + 0.05f
            if (over && m.top < first) first = m.top
        }
        if (first == Float.MAX_VALUE) return emptyList()
        val out = HashSet<FlowItem>()

        /** Everything from [first] down, and what is drawn as one with any of it. */
        fun gather() {
            for (m in moved) if (m.top >= first - 0.05f) out.add(m)
            var round = 0
            while (round++ < 50) {
                var higher = false
                for (m in moved) {
                    if (m.isText || m in out) continue
                    val touches = out.any { o ->
                        !o.isText && m.left <= o.right + TOUCH && m.right >= o.left - TOUCH && m.top <= o.bottom + TOUCH && m.bottom >= o.top - TOUCH
                    }
                    if (!touches) continue
                    out.add(m)
                    if (m.top < first) first = m.top
                    higher = true
                }
                if (!higher) break
                for (m in moved) if (m.top >= first - 0.05f) out.add(m)
            }
        }
        gather()

        var round = 0
        while (round++ < 50 && out.none { it.isText }) {
            val label = labelAbove(moved, out)
            if (label != null) {
                first = min(first, label)
                gather()
                break
            }
            var series = Float.MAX_VALUE
            for (m in moved) {
                if (m.isText || m in out) continue
                val carriedOn = out.any { o ->
                    kotlin.math.abs(o.left - m.left) <= TOUCH && kotlin.math.abs(o.right - m.right) <= TOUCH &&
                        o.top - m.bottom >= -TOUCH && o.top - m.bottom <= SERIES
                }
                if (carriedOn) series = min(series, m.top)
            }
            if (series >= first) break
            first = series
            gather()
        }
        return moved.filter { it in out }
    }

    /**
     * The label that [out] – things that are drawn, no text – stands right under: the lowest
     * line of text above it that it lies under, if that is no further up than [FOLLOW] and
     * belongs to a paragraph of no more than [LABEL] lines.
     *
     * @return the height at which that paragraph begins; null when there is none
     */
    private fun labelAbove(moved: List<FlowItem>, out: Set<FlowItem>): Float? {
        var line: FlowItem? = null
        for (m in moved) {
            if (!m.isText || m in out) continue
            val under = out.any { o -> min(o.right, m.right) - max(o.left, m.left) > OVERLAP && o.top - m.baseline <= FOLLOW * m.size }
            if (under && (line == null || m.baseline > line.baseline)) line = m
        }
        if (line == null) return null
        var top = line.top
        var lines = 0
        for (m in moved) {
            if (!m.isText || m.paragraph != line.paragraph) continue
            lines++
            top = min(top, m.top)
        }
        return if (lines <= LABEL) top else null
    }

    /**
     * Whether what leaves a page, [overflow], is the lower ends of columns of text that stand
     * side by side – rather than the last rows of a table, whose cells stand side by side as
     * well. Told apart as everywhere here: the cells of a row begin at one height, the
     * paragraphs of two columns wherever the ones before them happened to end. A single line
     * beside a paragraph is a label or a figure, not a column (a price beside the last line
     * of what it is for); and two long paragraphs side by side are columns even where they
     * begin level, as the first paragraphs of two columns do.
     *
     * @param all everything on the page, for the lines of those paragraphs that stay
     */
    fun partsColumns(overflow: List<FlowItem>, all: List<FlowItem>): Boolean {
        val leaving = HashMap<Int, ArrayList<FlowItem>>()
        for (item in overflow) if (item.isText) leaving.getOrPut(item.paragraph) { ArrayList() }.add(item)
        if (leaving.size < 2) return false
        val firstOf = HashMap<Int, Float>()
        val linesOf = HashMap<Int, Int>()
        for (item in all) {
            if (!item.isText || item.paragraph !in leaving) continue
            val first = firstOf[item.paragraph]
            if (first == null || item.baseline < first) firstOf[item.paragraph] = item.baseline
            linesOf[item.paragraph] = (linesOf[item.paragraph] ?: 0) + 1
        }
        val ids = leaving.keys.toList()
        var level = 0
        var apart = 0
        for (i in ids.indices) {
            val a = leaving.getValue(ids[i])
            for (j in i + 1 until ids.size) {
                val b = leaving.getValue(ids[j])
                val size = min(a[0].size, b[0].size)
                // side by side: at one height, and neither under the other
                val sideways = min(a.maxOf { it.right }, b.maxOf { it.right }) - max(a.minOf { it.left }, b.minOf { it.left })
                if (sideways > OVERLAP) continue
                val together = min(a.maxOf { it.bottom }, b.maxOf { it.bottom }) - max(a.minOf { it.top }, b.minOf { it.top })
                if (together < 0.5f * size) continue
                val fewer = min(linesOf.getValue(ids[i]), linesOf.getValue(ids[j]))
                val rowLike = fewer < 2 ||
                    (fewer < LONG && kotlin.math.abs(firstOf.getValue(ids[i]) - firstOf.getValue(ids[j])) <= 0.3f * size)
                if (rowLike) level++ else apart++
            }
        }
        return apart > level
    }

    /**
     * What is below a paragraph in its own column: everything, from the top down, that lies
     * under the paragraph or under something that is already counted. A heading across the
     * page, once counted, takes everything below it along.
     */
    private fun shadowOf(below: List<FlowItem>, left: Float, right: Float): Set<FlowItem> {
        val out = LinkedHashSet<FlowItem>()
        var l = left
        var r = right
        for (item in below) {
            if (min(item.right, r) - max(item.left, l) > OVERLAP) {
                out.add(item)
                l = min(l, item.left)
                r = max(r, item.right)
            }
        }
        return out
    }

    /**
     * Whether what stands beside the paragraph's column, below the cut, is another column of
     * running text rather than the other cells of a table.
     *
     * Three signs, any of them is enough:
     *  - it is mostly paragraphs of three lines and more, and they do not begin at the heights
     *    at which the paragraphs of the edited column begin (the cells of a row do);
     *  - its lines do not stand on the baselines of the edited column's lines although that
     *    column has lines all along it (a narrow column of notes beside the text);
     *  - more of its paragraphs carry on a column that runs down beside the edited paragraph,
     *    without beginning where a paragraph of the edited column begins, than do begin at
     *    such a height. A cell of the next row of a table begins where the other cells of
     *    its row begin; the next paragraph of a neighbouring column begins wherever the one
     *    before it happened to end.
     *
     * @param side what is below the cut and not under the paragraph
     * @param shadow what is below the cut and under the paragraph
     * @param beside what is not below the cut but reaches down beside the paragraph
     */
    private fun looksLikeColumns(side: List<FlowItem>, shadow: Set<FlowItem>, beside: List<FlowItem>): Boolean {
        val sideText = side.filter { it.isText }
        if (sideText.isEmpty()) return false
        val shadowText = shadow.filter { it.isText }

        val sideParagraphs = sideText.groupBy { it.paragraph }
        val shadowStarts = shadowText.groupBy { it.paragraph }.values.map { lines -> lines.minOf { it.baseline } }
        fun startsLevel(lines: List<FlowItem>): Boolean {
            val first = lines.minBy { it.baseline }
            return shadowStarts.any { kotlin.math.abs(it - first.baseline) <= 0.3f * first.size }
        }

        if (sideText.size >= 2) {
            val wrapped = sideParagraphs.values.filter { it.size >= 3 }.sumOf { it.size }
            val alignedStarts = sideParagraphs.values.count { startsLevel(it) }
            if (sideText.size >= 6 && wrapped >= 0.6f * sideText.size && alignedStarts < 0.5f * sideParagraphs.size) return true

            var alignedLines = 0
            for (line in sideText) {
                if (shadowText.any { kotlin.math.abs(it.baseline - line.baseline) <= 0.25f * line.size }) alignedLines++
            }
            val from = sideText.minOf { it.baseline - it.size }
            val to = sideText.maxOf { it.baseline + it.size }
            val along = shadowText.count { it.baseline in from..to }
            if (alignedLines < 0.34f * sideText.size && along >= sideText.size) return true
        }

        // From the top down: does a paragraph carry on a column that runs beside the edited one?
        val units = ArrayList<List<FlowItem>>(sideParagraphs.values)
        for (item in side) if (!item.isText) units.add(listOf(item))
        units.sortBy { unit -> unit.minOf { it.top } }
        val carrying = HashSet<FlowItem>(beside)
        var forColumns = 0
        var forRows = 0
        for (unit in units) {
            val left = unit.minOf { it.left }
            val right = unit.maxOf { it.right }
            val top = unit.minOf { it.top }
            val slack = 0.5f * max(unit[0].size, 4f)
            // what stands above it in its own column: the nearest thing
            var above: FlowItem? = null
            for (item in carrying.asSequence() + side.asSequence()) {
                if (item in unit) continue
                if (min(item.right, right) - max(item.left, left) <= OVERLAP || item.bottom > top + slack) continue
                if (above == null || item.bottom > above.bottom) above = item
            }
            val carries = above != null && above in carrying
            if (carries) carrying.addAll(unit)
            if (!unit[0].isText) continue
            if (startsLevel(unit)) forRows++ else if (carries) forColumns++
        }
        return forColumns > forRows
    }

    /**
     * What happens to a page that takes in content from the page before it: everything in
     * the part of the page that text is in moves down by [height] to make room at its head.
     *
     * @throws FlowRefused when what no longer fits at its foot cannot be taken further
     */
    fun planIncoming(page: FlowPage, height: Float): FlowPlan {
        val moved = ArrayList<FlowItem>()
        for (item in page.items) {
            if (item.furniture || item.pageLevel) continue
            moved.add(item)
        }
        moved.sortWith(compareBy({ it.top }, { it.left }))
        if (height <= 0f || moved.isEmpty()) return FlowPlan(false, -Float.MAX_VALUE, 0f, emptyList(), emptyList(), emptyList())
        var overflow = overflowOf(page, moved, height)
        var held: List<FlowItem> = emptyList()
        if (overflow.isNotEmpty()) {
            // white space between two things the page has; none above the first of them,
            // which is where what comes in goes
            val size = moved.firstOrNull { it.isText }?.size ?: 0f
            held = heldBack(moved, overflow, height, moved[0].top, size)
            if (held.isNotEmpty()) {
                moved.removeAll(HashSet(held))
                overflow = emptyList()
            }
        }
        if (overflow.isNotEmpty() && partsColumns(overflow, page.items)) {
            throw FlowRefused(FlowRefusal.COLUMN_FULL, "columns of text stand side by side where the next page is full")
        }
        return FlowPlan(false, -Float.MAX_VALUE, height, moved, emptyList(), overflow, held)
    }
}
