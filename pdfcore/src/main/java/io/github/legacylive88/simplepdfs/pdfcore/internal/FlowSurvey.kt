package io.github.legacylive88.simplepdfs.pdfcore.internal

import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What is needed of a page to compare it with others: where its lines of upright text stand
 * and what they say, and what is drawn at its top and bottom. Plain numbers and text – it
 * holds nothing of the document, so it can be kept while the document is saved and reloaded.
 */
internal class PageSummary(
    @JvmField val width: Float,
    @JvmField val height: Float,
    @JvmField val lines: List<Line>,
    /** Boxes (left, top, right, bottom) of what is drawn entirely within the top or bottom band of the page. */
    @JvmField val bandGraphics: List<FloatArray>,
) {
    class Line(
        @JvmField val baseline: Float,
        @JvmField val left: Float, @JvmField val right: Float,
        @JvmField val top: Float, @JvmField val bottom: Float,
        @JvmField val size: Float,
        /** What the line says, with every number replaced by `#`: "Page 3 of 12" and "Page 4 of 12" are the same. */
        @JvmField val key: String,
        /** The paragraph of its page the line belongs to. */
        @JvmField val paragraph: Int = -1,
    )

    fun sameSizeAs(other: PageSummary): Boolean = abs(width - other.width) <= 1f && abs(height - other.height) <= 1f
}

/** A page made ready for [FlowPlanner], and what else an edit needs to know about it. */
internal class Survey(
    @JvmField val page: FlowPage,
    /** The planner's item for each line of text ([TextLine]) and each [Graphic] of the page. */
    @JvmField val itemOf: IdentityHashMap<Any, FlowItem>,
    /** Lines that hold nothing but spaces: they follow what they are next to. */
    @JvmField val ghosts: List<TextLine>,
    /** Size of the type most of the page's text is set in. */
    @JvmField val bodySize: Float,
    /** Where the first line of a page of this document stands. */
    @JvmField val firstBaseline: Float,
    /** The lowest line of the page's own text. */
    @JvmField val ownLast: Float,
    /**
     * What lies on the page and on nothing in its content – a field of a form to write in,
     * a button – as things that take up room. Their [FlowItem.source] is the box they were
     * given as.
     */
    @JvmField val standing: List<FlowItem> = emptyList(),
    /** From where to where across the page its text goes. */
    @JvmField val bodyLeft: Float = 0f,
    @JvmField val bodyRight: Float = 0f,
    /** How far apart the lines of a paragraph stand on this page, baseline to baseline. */
    @JvmField val pitch: Float = 1.2f * bodySize,
    /** How far below the last line of a paragraph the first line of the next one stands. */
    @JvmField val paragraphGap: Float = 1.5f * pitch,
) {
    /**
     * True when the text of the page goes down to where the pages of this document end, or
     * nearly: a page that is full. One that ends higher up ends there for a reason – a
     * chapter is over, a letter is signed – and what follows it on the next page does not
     * carry on from it.
     */
    val full: Boolean get() = ownLast >= page.lastBaseline - FULL_WITHIN * pitch

    /** Where the upper edge of the first line of a page of this document is. */
    val bodyTop: Float get() = firstBaseline - ASCENT * bodySize

    companion object {
        /** A page is full when no more than this many lines would still have fitted on it. */
        const val FULL_WITHIN = 3.2f

        /** How far above its baseline a line of text begins, in sizes of its type. */
        const val ASCENT = 0.75f
    }
}

/**
 * Looks at a page, and at pages around it, to find out what a reader would say without
 * thinking: which lines are the running head and the page number, and how far down the page
 * the text goes.
 *
 * ## What every page has
 * A line near the top or bottom of the page ([BAND]) is taken for part of what every page has
 * when another page has the same line in the same place – the same words, numbers aside, on
 * the same baseline, beginning, ending or centred at the same point. That goes for whole
 * paragraphs only: where the pages of a document all begin alike – a list that carries on, a
 * form of many pages – the first lines of a longer paragraph may well be the same on the next
 * page, and are text like the rest of it. Lines, rules and
 * pictures up there and down there are judged the same way, by their place and size. Where
 * no other page says so (a document of one page, a title page), a line or two at the very
 * bottom of the page, set well apart from the text above, in small type or reading like a
 * page number, is taken for a footer all the same.
 *
 * ## What stands in the margin at the foot
 * A picture more than half of which is below the lowest line text may stand on, or a rule
 * or shape that begins a line below it, is in the margin: initials in the corner of a page,
 * a stamp, a line across the foot of a letter's first page. It has its place on the page,
 * not in the text, and stays there ([FlowItem.margin]) – unless it belongs to the text:
 *  - it lies on a line of it or touches something that is part of it: a signature on the
 *    line to sign on goes with that line;
 *  - it is a rule or box within the width of the text that stands right under a label – a
 *    paragraph of one or two lines, no more than an empty line above it – or carries on a
 *    series of rules of one length: the lines to write on under "Notes:", the rule under
 *    the last row of a table. (A picture does not: initials are put right under the last
 *    line of a full page, and belong to the page. Nor does a stripe across the whole
 *    page.)
 *
 * ## How far down the text goes
 * The lowest baseline of text on the pages compared: where two of them end on the same line,
 * that is how far the text of this document goes. Where they do not – a short letter, a
 * single page – the text may go as far down as it starts from the top (a bottom margin like
 * the top margin, within reason), but never into the footer.
 */
internal object FlowSurvey {

    /** The share of a page's height, at its top and at its bottom, where running heads and feet are looked for. */
    const val BAND = 0.15f

    /** Pages that all end on the same line are full there only if that line is this far down the page, in parts of its height. */
    private const val FULL_FROM = 0.7f

    /** A rule or shape is in the margin at the foot when it begins this far below the lowest line of text, in sizes of the type: a line lower. */
    private const val MARGIN_LINE = 1.2f

    /** Things that are no further apart than this, in points, are drawn as one. */
    private const val TOUCH = 1f

    /**
     * A line of text that reads straight across the page. Text that leans by a fraction of a
     * degree – a scan that was put through text recognition – is not: its lines are not at
     * one height, and are treated like everything else that merely takes up room.
     */
    fun upright(line: TextLine): Boolean =
        line.bucket == 0 && line.words.isNotEmpty() && abs(line.frame.dirY) < 0.002f && line.frame.dirX > 0f

    fun summarise(pt: PageText): PageSummary {
        val w = pt.geom.displayWidth.toFloat()
        val h = pt.geom.displayHeight.toFloat()
        val lines = ArrayList<PageSummary.Line>()
        for (line in pt.layout.lines) {
            if (!upright(line)) continue
            lines.add(PageSummary.Line(line.v, line.u0, line.u1, line.top, line.bottom, line.size, keyOf(line.text), line.paragraph))
        }
        val graphics = ArrayList<FloatArray>()
        for (g in pt.graphics) {
            if (g.bottom <= BAND * h || g.top >= (1f - BAND) * h) graphics.add(floatArrayOf(g.left, g.top, g.right, g.bottom))
        }
        return PageSummary(w, h, lines, graphics)
    }

    private val NUMBER = Regex("\\d+")
    private val SPACES = Regex("\\s+")
    private val PAGE_NUMBER = Regex("^[\\s\\-–—|.]*(?:[a-z]+\\.?\\s*)?#(?:\\s*(?:/|[a-z]+)\\s*#)?[\\s\\-–—|.]*$")
    private val ROMAN = Regex("^[\\s\\-–—|.]*[ivxlc]+[\\s\\-–—|.]*$")

    fun keyOf(text: String): String = text.trim().replace(NUMBER, "#").replace(SPACES, " ")

    /** True for what reads like a page number: "7", "- 7 -", "Page 7", "7 / 12", "page 7 of 12", "vii". */
    fun pageNumberLike(key: String): Boolean {
        val k = key.lowercase()
        return PAGE_NUMBER.matches(k) || ROMAN.matches(k)
    }

    private fun band(page: PageSummary, y: Float): Int = when {
        y <= BAND * page.height -> -1
        y >= (1f - BAND) * page.height -> 1
        else -> 0
    }

    private fun sameLine(a: PageSummary.Line, b: PageSummary.Line): Boolean =
        abs(a.baseline - b.baseline) <= 1f && abs(a.size - b.size) <= 0.05f * a.size + 0.05f && a.key == b.key &&
            (abs(a.left - b.left) <= 2f || abs(a.right - b.right) <= 2f || abs(a.left + a.right - b.left - b.right) <= 4f)

    private fun sameBox(a: FloatArray, b: FloatArray): Boolean =
        abs(a[0] - b[0]) <= 1f && abs(a[1] - b[1]) <= 1f && abs(a[2] - b[2]) <= 1f && abs(a[3] - b[3]) <= 1f

    /** For each line of each page: whether it is part of what every page has. */
    private fun furniture(pages: List<PageSummary>): IdentityHashMap<PageSummary, BooleanArray> {
        val flags = IdentityHashMap<PageSummary, BooleanArray>()
        for (page in pages) flags[page] = BooleanArray(page.lines.size)
        for (a in pages) {
            val mine = flags[a]!!
            for ((i, line) in a.lines.withIndex()) {
                val side = band(a, line.baseline)
                if (side == 0) continue
                for (b in pages) {
                    if (b === a || !a.sameSizeAs(b)) continue
                    if (b.lines.any { band(b, it.baseline) == side && sameLine(line, it) }) {
                        mine[i] = true
                        break
                    }
                }
            }
        }
        // whole paragraphs only: a few lines of a longer one are not a running head
        for (page in pages) {
            val mine = flags[page]!!
            val broken = HashSet<Int>()
            for ((i, line) in page.lines.withIndex()) if (!mine[i] && line.paragraph >= 0) broken.add(line.paragraph)
            for ((i, line) in page.lines.withIndex()) if (mine[i] && line.paragraph in broken) mine[i] = false
        }
        for (page in pages) isolatedFooter(page, flags[page]!!)
        return flags
    }

    /** A line or two at the very bottom, well apart from the text above (see the class description). */
    private fun isolatedFooter(page: PageSummary, flags: BooleanArray) {
        val lines = page.lines
        if (lines.size < 2) return
        val body = bodySize(page, flags)
        val order = lines.indices.sortedByDescending { lines[it].baseline }
        var last = -1
        for (n in 0 until order.size - 1) {
            val lower = lines[order[n]]
            val upper = lines[order[n + 1]]
            if (lower.baseline < 0.88f * page.height) return
            if (lower.baseline - upper.baseline >= 2.5f * max(body, lower.size)) {
                last = n
                break
            }
        }
        if (last < 0) return
        val cluster = order.subList(0, last + 1)
        val small = cluster.all { lines[it].size <= 0.9f * body }
        val numbers = cluster.all { pageNumberLike(lines[it].key) }
        val lowDown = cluster.all { lines[it].baseline > 0.94f * page.height }
        if (small || numbers || lowDown) for (i in cluster) flags[i] = true
    }

    /** The size of type most of a page's text is set in, by the length of the lines. */
    private fun bodySize(page: PageSummary, flags: BooleanArray): Float {
        val weights = HashMap<Int, Float>()
        for ((i, line) in page.lines.withIndex()) {
            if (flags[i]) continue
            val key = (line.size * 10f).roundToInt()
            weights[key] = (weights[key] ?: 0f) + max(line.right - line.left, 1f)
        }
        var best = 0
        var most = -1f
        for ((k, v) in weights) if (v > most || (v == most && k < best)) {
            most = v
            best = k
        }
        return if (most < 0f) 11f else best / 10f
    }

    /**
     * Makes [pt] ready for the planner.
     *
     * @param own the summary of [pt] itself
     * @param others summaries of other pages of the document: its neighbours and, for a
     *   better idea of how far down text goes, a few from further away
     * @param boxes what lies on the page as a whole (see [AnnotationFlow.boxes]). A box that
     *   lies on nothing the page draws becomes a thing on the page like a picture: it moves
     *   when it is below an edited paragraph, it is in the way when it is not, and a page is
     *   full when it would be pushed off it. A box in the margin at the foot of the page,
     *   where text never goes, stays there.
     */
    fun survey(pt: PageText, own: PageSummary, others: List<PageSummary>, boxes: List<FloatArray> = emptyList()): Survey {
        val w = own.width
        val h = own.height
        val pages = ArrayList<PageSummary>()
        pages.add(own)
        for (o in others) if (o !== own && own.sameSizeAs(o)) pages.add(o)
        val flags = furniture(pages)
        val mine = flags[own]!!
        val bodySize = bodySize(own, mine)

        // --- what the page has ----------------------------------------------------------------
        val items = ArrayList<FlowItem>()
        val itemOf = IdentityHashMap<Any, FlowItem>()
        val ghosts = ArrayList<TextLine>()
        var footerTop = h
        var headerBottom = 0f
        // from where to where across the page its text goes
        var bodyLeft = Float.MAX_VALUE
        var bodyRight = -Float.MAX_VALUE
        var index = 0
        for (line in pt.layout.lines) {
            if (!upright(line)) continue
            if (!mine[index++]) {
                bodyLeft = min(bodyLeft, line.u0)
                bodyRight = max(bodyRight, line.u1)
            }
        }
        index = 0
        for (line in pt.layout.lines) {
            if (upright(line)) {
                val item = FlowItem(line.v, line.u0, line.top, line.u1, line.bottom, line.size, line.paragraph, source = line)
                item.furniture = mine[index++]
                if (item.furniture) {
                    if (band(own, line.v) > 0) footerTop = min(footerTop, line.top) else headerBottom = max(headerBottom, line.bottom)
                }
                items.add(item)
                itemOf[line] = item
            } else if (line.words.isEmpty()) {
                ghosts.add(line)
            } else {
                // text that runs another way: something that takes up room, like a picture
                val q = line.frame.quad(line.u0, line.u1, line.top, line.bottom)
                val item = FlowItem(q.bottom, q.left, q.top, q.right, q.bottom, 0f, -1, source = line)
                if (max(q.right - q.left, q.bottom - q.top) >= 0.5f * h) item.pageLevel = true
                // up or down the margin, beside all the text: a stamp of the printer, the
                // number of a preprint – it belongs to the page, not to a line of it
                if (q.right <= bodyLeft - 0.5f * bodySize || q.left >= bodyRight + 0.5f * bodySize) item.pageLevel = true
                items.add(item)
                itemOf[line] = item
            }
        }
        val elsewhere = ArrayList<FloatArray>()
        for (o in pages) if (o !== own) elsewhere.addAll(o.bandGraphics)
        for (g in pt.graphics) {
            val item = FlowItem(
                g.bottom, g.left, g.top, g.right, g.bottom, 0f, -1,
                path = g.kind == Graphic.PATH && !g.clips, slanted = g.slanted, source = g,
            )
            item.room = g.room
            val tall = g.bottom - g.top
            val wide = g.right - g.left
            if (tall >= 0.75f * h || (wide >= 0.9f * w && tall >= 0.5f * h)) item.pageLevel = true
            val box = floatArrayOf(g.left, g.top, g.right, g.bottom)
            val low = g.top >= (1f - BAND) * h
            val high = g.bottom <= BAND * h
            if ((low || high) && elsewhere.any { sameBox(box, it) }) item.furniture = true
            // the rule above a footer, the rule under a running head: they belong to it
            if (low && footerTop < h && g.top >= footerTop - 1.5f * bodySize) item.furniture = true
            if (high && headerBottom > 0f && g.bottom <= headerBottom + 1.5f * bodySize) item.furniture = true
            if (item.furniture && low) footerTop = min(footerTop, g.top)
            items.add(item)
            itemOf[g] = item
        }

        // --- how far down the text goes -------------------------------------------------------
        val lowest = ArrayList<Float>()
        val firsts = ArrayList<Float>()
        var ownLast = -1f
        var ownFirst = -1f
        for (page in pages) {
            val f = flags[page]!!
            var low = -1f
            var first = Float.MAX_VALUE
            for ((i, line) in page.lines.withIndex()) {
                if (f[i]) continue
                low = max(low, line.baseline)
                first = min(first, line.baseline)
            }
            if (low < 0f) continue
            lowest.add(low)
            if (first < 0.3f * h) firsts.add(first)
            if (page === own) {
                ownLast = low
                ownFirst = first
            }
        }
        val bodyLast = lowest.maxOrNull() ?: -1f
        // Two pages that end on the same line, well down the page: that is where pages of
        // this document end. (Higher up it says nothing – two pages of a form, two slides
        // that are laid out alike and have room below.)
        val agreed = bodyLast >= FULL_FROM * h && lowest.count { it >= bodyLast - 0.6f * bodySize } >= 2
        firsts.sort()
        val firstBaseline = when {
            firsts.isNotEmpty() -> firsts[firsts.size / 2]
            ownFirst in 0f..(0.5f * h) -> ownFirst
            else -> 72f
        }
        val topMargin = (firstBaseline - 0.75f * bodySize).coerceIn(36f, 72f)
        val byMargin = min(h - topMargin - 0.25f * bodySize, footerTop - 0.75f * bodySize)
        var last = if (agreed) bodyLast else max(bodyLast, byMargin)
        last = min(last, footerTop - 0.5f * bodySize)
        // what is there may be there
        last = max(last, ownLast)

        // --- what stands in the margin at the foot --------------------------------------------
        val marginal = ArrayList<FlowItem>()
        for (item in items) {
            val g = item.source as? Graphic ?: continue
            if (item.furniture || item.pageLevel) continue
            val below = if (g.kind == Graphic.PATH) {
                item.top >= last + MARGIN_LINE * bodySize
            } else {
                (item.top + item.bottom) / 2f >= last + 0.25f * bodySize
            }
            if (below) marginal.add(item)
        }
        // … by itself: not what lies on the text, is drawn as one with something that is part
        // of it, stands right under a label or carries on a series (see the class description)
        val lineCount = HashMap<Int, Int>()
        for (item in items) if (item.isText && !item.furniture) lineCount[item.paragraph] = (lineCount[item.paragraph] ?: 0) + 1
        fun underALabel(m: FlowItem): Boolean {
            if (m.left < bodyLeft - 2f || m.right > bodyRight + 2f) return false
            var line: FlowItem? = null
            for (o in items) {
                if (!o.isText || o.furniture || min(m.right, o.right) - max(m.left, o.left) <= 1f) continue
                if (line == null || o.baseline > line.baseline) line = o
            }
            return line != null && m.top - line.baseline <= FlowPlanner.FOLLOW * line.size &&
                (lineCount[line.paragraph] ?: 0) <= FlowPlanner.LABEL
        }
        var again = marginal.isNotEmpty()
        while (again) {
            again = false
            val each = marginal.iterator()
            while (each.hasNext()) {
                val m = each.next()
                val rule = (m.source as Graphic).kind == Graphic.PATH
                val bound = (rule && underALabel(m)) || items.any { o ->
                    o !== m && !o.furniture && !o.pageLevel && o !in marginal && min(m.right, o.right) - max(m.left, o.left) > -TOUCH &&
                        if (o.isText) {
                            min(m.right, o.right) - max(m.left, o.left) > 1f && min(m.bottom, o.bottom) - max(m.top, o.top) >= 0.75f * o.size
                        } else {
                            min(m.bottom, o.bottom) - max(m.top, o.top) > -TOUCH ||
                                // the next of a series: as long as the one above it, and close under it
                                (rule && o.source is Graphic && abs(o.left - m.left) <= TOUCH && abs(o.right - m.right) <= TOUCH &&
                                    m.top - o.bottom >= -TOUCH && m.top - o.bottom <= FlowPlanner.SERIES)
                        }
                }
                if (bound) {
                    each.remove()
                    again = true
                }
            }
        }
        for (m in marginal) {
            m.furniture = true
            m.margin = true
        }

        // --- what lies on the page and on nothing in it ---------------------------------------
        val standing = ArrayList<FlowItem>()
        for (box in boxes) {
            if (carrier(items, box[0], box[1], box[2], box[3]) != null) continue
            val item = FlowItem(box[3], box[0], box[1], box[2], box[3], 0f, -1, source = box)
            val tall = box[3] - box[1]
            val wide = box[2] - box[0]
            if (tall >= 0.75f * h || (wide >= 0.9f * w && tall >= 0.5f * h)) item.pageLevel = true
            if (box[1] >= last) item.furniture = true
            standing.add(item)
        }
        items.addAll(standing)

        var lowestDrawn = -1f
        for (item in items) if (!item.isText && !item.furniture && !item.pageLevel) lowestDrawn = max(lowestDrawn, item.bottom)
        var edge = max(last + 0.5f * bodySize, lowestDrawn)
        edge = min(edge, min(h - 12f, footerTop - 1f))
        edge = max(edge, lowestDrawn)

        // --- how its lines and paragraphs are spaced ------------------------------------------
        val pitches = ArrayList<Float>()
        val gaps = ArrayList<Float>()
        var before: TextLine? = null
        for (paragraph in pt.layout.paragraphs) {
            var previous: TextLine? = null
            for (line in paragraph.lines) {
                val item = itemOf[line]
                if (item == null || !item.isText || item.furniture || abs(line.size - bodySize) > 0.1f * bodySize) {
                    previous = null
                    continue
                }
                val above = previous
                if (above != null && line.v > above.v) pitches.add(line.v - above.v)
                previous = line
            }
            val first = paragraph.lines.firstOrNull()
            val last = paragraph.lines.lastOrNull()
            val usable = first != null && last != null && itemOf[first]?.let { it.isText && !it.furniture } == true &&
                abs(first.size - bodySize) <= 0.1f * bodySize && abs(last.size - bodySize) <= 0.1f * bodySize
            if (!usable) {
                before = null
                continue
            }
            val prev = before
            // the paragraph that follows in the same column
            if (prev != null && first!!.v > prev.v && min(first.u1, prev.u1) - max(first.u0, prev.u0) > 0f) gaps.add(first.v - prev.v)
            before = last
        }
        pitches.sort()
        val pitch = if (pitches.isEmpty()) 1.2f * bodySize else pitches[pitches.size / 2]
        val ordinary = gaps.filter { it >= 0.8f * pitch && it <= 3.5f * pitch }.sorted()
        val paragraphGap = if (ordinary.isEmpty()) 1.5f * pitch else ordinary[ordinary.size / 2]
        if (bodyLeft > bodyRight) {
            bodyLeft = 0f
            bodyRight = w
        }

        return Survey(
            FlowPage(w, h, items, last, edge), itemOf, ghosts, bodySize, firstBaseline, ownLast, standing,
            bodyLeft, bodyRight, pitch, paragraphGap,
        )
    }

    /**
     * What a box that lies on the page (left, top, right, bottom) lies *on*: the smallest
     * thing under its middle – a line of text, a picture, or a shape that is drawn as the
     * box's own outline. Null when it lies on nothing. A frame or ground that holds much
     * else says nothing about what lies in it, and neither does another box.
     */
    fun carrier(items: List<FlowItem>, left: Float, top: Float, right: Float, bottom: Float): FlowItem? {
        val x = (left + right) / 2f
        val y = (top + bottom) / 2f
        val margin = 2f + 0.25f * min(right - left, bottom - top)
        var on: FlowItem? = null
        var least = Float.MAX_VALUE
        for (item in items) {
            if (item.pageLevel || item.source is FloatArray) continue
            if (x < item.left - 1f || x > item.right + 1f || y < item.top - 1f || y > item.bottom + 1f) continue
            if (item.path && (item.left < left - margin || item.right > right + margin || item.top < top - margin || item.bottom > bottom + margin)) continue
            val area = (item.right - item.left) * (item.bottom - item.top)
            if (area < least) {
                least = area
                on = item
            }
        }
        return on
    }
}
