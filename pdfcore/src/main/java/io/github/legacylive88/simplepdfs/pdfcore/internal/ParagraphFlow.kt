package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import io.github.legacylive88.simplepdfs.pdfcore.PageChange
import io.github.legacylive88.simplepdfs.pdfcore.PageMove
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Edits a paragraph and moves what is below it by as much as the paragraph became longer or
 * shorter – what a word processor does without being asked, and what a PDF has no notion of.
 *
 * Three steps, kept apart so that the first can say no before anything is touched:
 *  1. [prepare] breaks the new text into lines, looks at the page ([FlowSurvey]) and decides
 *     what moves ([FlowPlanner]). It changes nothing. It throws [FlowRefused] when this is
 *     not a page where moving things can be done well; the paragraph is then edited in the
 *     room it has ([ParagraphEditor]).
 *  2. [apply] writes the page's content anew with everything in its new place ([FlowWriter]),
 *     sets the new text ([TextSetter]) and takes along what lies on moved text: highlights,
 *     links, the fields of a form ([AnnotationFlow]). What was marked on the paragraph's own
 *     words is put on those words where they stand now ([WordMarks]).
 *  3. [verify] reads the pages again and checks them against the plan: every letter and every
 *     line, shape and picture that was there before is there now, where it was or where it
 *     was sent, and nothing else is there but the new text.
 *
 * ## When the page is full
 * What no longer fits on the page goes to the head of the next one, and what is there moves
 * down to make room; what no longer fits *there* goes on to the page after it, and so on,
 * until a page has the room (see [Stage]). That is only right where the text runs on from
 * page to page, and so it is only done where it does:
 *  - A page that ended early – the last page of a chapter, a letter that is signed half way
 *    down – ended there for a reason. What follows it on the next page does not carry on
 *    from it, and is not pushed down: what no longer fits gets **a page of its own**, put in
 *    behind the page it came from.
 *  - The same happens when the next page is not a page like this one: another size, turned
 *    another way, a picture all over it, columns side by side, a page that begins lower than
 *    pages do (the opening of a chapter) – and at the end of the document.
 *  - And when it would take more than [MAX_CHAIN] pages to find room: then none of them is
 *    touched, and what does not fit on the paragraph's page gets a page of its own.
 *
 * The paragraph itself may be what does not fit: then as many of its lines as the page has
 * room for stay, and the others go on at the head of the next page, with what was below the
 * paragraph behind them.
 *
 * And it may be more than a page holds – a long text put into a paragraph. A page that is
 * there only takes in what it has room for, so then **as many pages are added as it takes**
 * (up to [MAX_ADDED]): the paragraph's lines fill them one after the other, and what was
 * below the paragraph follows its last line, parted between two lines where a page ends.
 *
 * What goes to another page leaves behind what belongs to the page it was on – its ground,
 * a picture all over it. Dark text can do without; light text could not be seen any more,
 * and text that is not drawn at all (what a scanned page was read as) belongs to its
 * picture. Such text only goes on to a page that has the same ground, and never to a page
 * that is added, which has none: the paragraph is then edited in the room it has.
 *
 * One instance serves one edit.
 */
internal class ParagraphFlow(
    private val doc: PDDocument,
    private val pt: PageText,
    private val p: TextParagraph,
    private val fonts: FontBook,
    private val pageCount: Int,
    /** What is known of another page of the document (see [PageSummary]); null for a page that cannot be read. */
    private val summaryOf: (Int) -> PageSummary?,
    /** Another page of the document as it reads now; null for a page that cannot be read. */
    private val textOf: (Int) -> PageText? = { null },
) {
    /**
     * A page that takes in what no longer fits on the page before it. What comes in is put
     * at its head; what the page has moves down ([flow]), and what of that no longer fits
     * ([FlowPlan.overflow]) goes on to the next stage.
     */
    class Stage(
        /** The number of the page (the number it will have, for a page that is added). */
        @JvmField val pageIndex: Int,
        /** The page as it is; null for a page that is added to the document to take this in. */
        @JvmField val pt: PageText?,
        @JvmField val survey: Survey?,
        /** What happens to what the page has; null on a page that is added, which has nothing. */
        @JvmField val flow: FlowPlan?,
        /** By how much what comes in is moved, measured from where it was on the page it is from (display space). */
        @JvmField val dx: Float, @JvmField val dy: Float,
        /** Where the first of the paragraph's lines that go on here stands; NaN when none does. */
        @JvmField val textBaseline: Float,
        /** Which of the paragraph's lines stand on this page: from [lineFrom] until [lineTo]. */
        @JvmField val lineFrom: Int, @JvmField val lineTo: Int,
        /**
         * For a page that is added: what it takes in of what leaves the last page that was
         * there before. (Where that is more than a page holds, several pages are added and
         * each takes its share.) Null for a page that was there: it takes in all that leaves
         * the page before it.
         */
        @JvmField val takes: Set<FlowItem>?,
    ) {
        val isNew: Boolean get() = pt == null
    }

    /** An edit that has been thought through and can be carried out. */
    class Prepared(
        @JvmField val plan: ParagraphEditor.Plan,
        @JvmField val setter: TextSetter,
        /** The new text, made safe and without space around it, and the lines it is broken into. */
        @JvmField val text: String,
        @JvmField val lines: List<TextLayout.Line>,
        @JvmField val request: FlowRequest,
        @JvmField val survey: Survey,
        @JvmField val flow: FlowPlan,
        /** How many of [lines] stand on the paragraph's own page. The others go on at the head of the next. */
        @JvmField val kept: Int,
        /** The pages behind the paragraph's own that take in what no longer fits, in order. Empty when all fits. */
        @JvmField val stages: List<Stage>,
    ) {
        /** The number of the first page that is added to the document; -1 when none is. */
        val pageAdded: Int get() = stages.firstOrNull { it.isNew }?.pageIndex ?: -1

        /** How many pages are added. They follow each other and are the last pages that change. */
        val pagesAdded: Int get() = stages.count { it.isNew }

        /** The last page that is changed, [own] being the paragraph's. */
        fun lastPage(own: Int): Int = stages.lastOrNull()?.pageIndex ?: own
    }

    /** What was done to one page, for [verify] and [changes]. */
    private class Done(
        @JvmField val pageIndex: Int,
        /** The page as it was; null for a page that was added. */
        @JvmField val pt: PageText?,
        /** How far what moved on the page moved down it. */
        @JvmField val shift: Float,
    ) {
        @JvmField val movedGlyphs = HashSet<Glyph>()
        @JvmField val movedGraphics = HashSet<Graphic>()
        @JvmField val stretchedGraphics = HashSet<Graphic>()

        /** What left the page, and the page each of it went to. */
        @JvmField val leftItems = HashMap<FlowItem, Stage>()
        @JvmField val leftGlyphs = HashMap<Glyph, Stage>()
        @JvmField val leftGraphics = HashMap<Graphic, Stage>()

        /** The box around the new text on this page; null when there is none. */
        @JvmField var newText: Quad? = null
    }

    private val done = ArrayList<Done>()
    private val annotationAreas = HashMap<Int, ArrayList<Quad>>()

    // ---------------------------------------------------------------------------------------------
    // 1. Thinking it through
    // ---------------------------------------------------------------------------------------------

    private val summaries = TreeMap<Int, PageSummary?>()

    private fun take(index: Int) {
        if (index < 0 || index >= pageCount || summaries.containsKey(index)) return
        summaries[index] = summaryOf(index)
    }

    /** [text], a page of the document, seen beside the pages around it. */
    private fun surveyOf(text: PageText): Survey {
        val own = summaries[text.pageIndex] ?: FlowSurvey.summarise(text).also { summaries[text.pageIndex] = it }
        for (d in intArrayOf(-1, 1, -2, 2)) take(text.pageIndex + d)
        val others = ArrayList<PageSummary>()
        for ((index, summary) in summaries) if (index != text.pageIndex && summary != null) others.add(summary)
        val boxes = try {
            AnnotationFlow.boxes(doc.getPage(text.pageIndex), text.geom)
        } catch (_: Exception) {
            emptyList()
        }
        return FlowSurvey.survey(text, own, others, boxes)
    }

    /**
     * @return what is to be done; null when the paragraph takes up as many lines as before,
     *   so that nothing has to move
     * @throws FlowRefused when what is below the paragraph is better left where it is
     */
    fun prepare(rawText: String): Prepared? {
        val page = doc.getPage(pt.pageIndex)
        val plan = ParagraphEditor(doc, page, pt, fonts).plan(p)
        val text = TextLayout.sanitize(rawText).trim('\n', ' ')
        val setter = TextSetter(doc, fonts, plan.style)
        val lines = if (text.isEmpty()) emptyList() else setter.wrap(plan, text, plan.fontSize)
        if (lines.size == p.lines.size) return null

        pt.immovable?.let { throw FlowRefused(FlowRefusal.IMMOVABLE, it) }
        if (p.lines.any { !FlowSurvey.upright(it) }) {
            throw FlowRefused(FlowRefusal.NOT_BODY_TEXT, "the paragraph is not written straight across the page")
        }
        try {
            ContentEnd.of(page)
        } catch (e: PdfEditException) {
            throw FlowRefused(FlowRefusal.IMMOVABLE, e.message ?: "the content of the page cannot be read to its end")
        }

        // Where the paragraph is and where it will be: the room both take up.
        val first = p.lines[0]
        val last = p.lines[p.lines.size - 1]
        var left = p.left
        var right = p.right
        for ((i, line) in lines.withIndex()) {
            if (line.words.isEmpty()) continue
            val natural = line.width * plan.fontSize
            val start = when (plan.alignment) {
                Alignment.LEFT, Alignment.JUSTIFIED -> if (i == 0) plan.firstLeft else plan.bodyLeft
                Alignment.RIGHT -> plan.right - natural
                Alignment.CENTER -> plan.centre - natural / 2f
            }
            val end = if (plan.alignment == Alignment.JUSTIFIED && !line.last) max(start + natural, plan.right) else start + natural
            left = min(left, start)
            right = max(right, end)
        }

        // The page, seen beside its neighbours.
        var survey = surveyOf(pt)
        fun ownFurniture(s: Survey) = p.lines.any { s.itemOf[it]?.furniture == true }
        if (ownFurniture(survey)) throw FlowRefused(FlowRefusal.NOT_BODY_TEXT, "the paragraph is part of what every page has")

        /**
         * How many of the paragraph's lines the page has room for: down to where the text of a
         * page of this document ends. (Never fewer than it has now, by the hair that the
         * spacing of its lines may be off.)
         */
        fun fitting(s: Survey): Int {
            var n = lines.size
            val least = min(lines.size, p.lines.size)
            while (n > least && plan.firstBaseline + (n - 1) * plan.leading > s.page.lastBaseline + 0.05f) n--
            return n
        }

        var refusal: FlowRefused? = null
        var flow: FlowPlan? = null
        var request: FlowRequest? = null
        var kept = 0
        fun attempt(s: Survey) {
            refusal = null
            flow = null
            kept = fitting(s)
            val newLast = if (lines.isEmpty()) null else plan.firstBaseline + (kept - 1) * plan.leading
            val r = FlowRequest(p.index, left, p.top, right, first.v, last.v, plan.fontSize, newLast, kept < lines.size, last.top)
            request = r
            try {
                flow = FlowPlanner.plan(s.page, r)
            } catch (e: FlowRefused) {
                if (e.why != FlowRefusal.FRAME_FULL) throw e
                refusal = e
            }
        }
        attempt(survey)
        if (flow == null || flow!!.overflow.isNotEmpty() || flow!!.held.isNotEmpty() || kept < lines.size) {
            // How far down the pages of this document go decides it: look at more of them.
            val known = summaries.size
            if (pageCount > 1) for (i in 0 until SPREAD) take((i.toLong() * (pageCount - 1) / (SPREAD - 1)).toInt())
            if (summaries.size > known) {
                survey = surveyOf(pt)
                if (ownFurniture(survey)) throw FlowRefused(FlowRefusal.NOT_BODY_TEXT, "the paragraph is part of what every page has")
                attempt(survey)
            }
        }
        val settled = flow ?: throw refusal ?: FlowRefused(FlowRefusal.FRAME_FULL, "no room")
        val asked = request!!
        val stages = if (settled.overflow.isEmpty() && kept == lines.size) {
            emptyList()
        } else {
            chain(plan, kept, lines.size - kept, asked, survey, settled)
        }
        return Prepared(plan, setter, text, lines, asked, survey, settled, kept, stages)
    }

    /**
     * Where what no longer fits on the paragraph's page goes: the pages that take it in, one
     * after the other (see the class description).
     *
     * @param firstLine the first line of the paragraph that does not stand on its own page
     * @param onward how many lines of the paragraph go on on the pages that follow
     */
    private fun chain(
        plan: ParagraphEditor.Plan, firstLine: Int, onward: Int, request: FlowRequest, survey: Survey, flow: FlowPlan,
    ): List<Stage> {
        val ownEnd = if (onward > 0) survey.itemOf[p.lines[p.lines.size - 1]] else null
        val stages = ArrayList<Stage>()
        var carry: List<FlowItem> = flow.overflow
        var lines = onward
        var from = survey
        var geom = pt.geom
        var index = pt.pageIndex
        while (carry.isNotEmpty() || lines > 0) {
            if (stages.size >= MAX_CHAIN) {
                // Too many pages would change for one edit: none does, and what does not fit
                // on the paragraph's own page gets a page to itself.
                stages.clear()
                stages.addAll(
                    added(pt.pageIndex + 1, flow.overflow, firstLine, onward, plan, request, survey, needsGround(flow.overflow, onward > 0, plan)),
                )
                break
            }
            val ground = needsGround(carry, lines > 0, plan)
            var stage: Stage? = null
            if (from.full && index + 1 < pageCount) {
                stage = existing(index + 1, carry, firstLine, lines, plan, request, from, geom, if (stages.isEmpty()) ownEnd else null, ground)
            }
            if (stage == null) {
                stages.addAll(added(index + 1, carry, firstLine, lines, plan, request, from, ground))
                break
            }
            stages.add(stage)
            carry = stage.flow!!.overflow
            lines = 0
            from = stage.survey!!
            geom = stage.pt!!.geom
            index++
        }
        return stages
    }

    /**
     * Whether text among what goes on to another page would be lost to the eye there: light
     * text that does not take its ground along (a dark panel that goes with it), or text
     * that is not drawn at all.
     *
     * @param ownLines lines of the paragraph itself go on
     */
    private fun needsGround(carry: List<FlowItem>, ownLines: Boolean, plan: ParagraphEditor.Plan): Boolean {
        if (ownLines && light(plan.color)) return true
        for (item in carry) {
            val line = item.source as? TextLine ?: continue
            if (line.glyphs.none { !it.text.isBlank() && (it.renderMode == 3 || light(it.color)) }) continue
            val held = carry.any {
                it !== item && it.source is Graphic && it.left <= item.left + 1f && it.right >= item.right - 1f &&
                    it.top <= item.top + 1f && it.bottom >= item.bottom - 1f
            }
            if (!held) return true
        }
        return false
    }

    /** A colour (0xRRGGBB) too light to be read on white paper. */
    private fun light(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return 0.2126f * r + 0.7152f * g + 0.0722f * b > LIGHT * 255f
    }

    /** Where what comes in stands on the page that takes it in. */
    private class Placement(
        @JvmField val dy: Float,
        @JvmField val textBaseline: Float,
        /** The lowest baseline of text among it, where text is the lowest of it; NaN where something else is. */
        @JvmField val lastBaseline: Float,
        /** The lowest edge of all of it. */
        @JvmField val bottom: Float,
        /** Whether the page has room for all of it. */
        @JvmField val fits: Boolean,
    )

    /**
     * Puts what comes in at the head of a page.
     *
     * The paragraph's own lines come first, from the first line of the page down, and what
     * was below the paragraph keeps the distance it had to the paragraph's last line. Where
     * no line of the paragraph comes along, the first thing that comes in takes the place of
     * the page's first line.
     *
     * @param top where the upper edge of the first line of the page is
     * @param head the first thing the page has where this goes, if it has anything
     * @param limit the lowest a baseline may stand on the page, [edge] the lowest anything may reach
     */
    private fun place(
        carry: List<FlowItem>, lines: Int, plan: ParagraphEditor.Plan, request: FlowRequest,
        top: Float, pitch: Float, head: FlowItem?, limit: Float, edge: Float,
    ): Placement {
        // A line of the same type as the page's own first line takes exactly its place.
        fun first(size: Float): Float =
            if (head != null && head.isText && abs(head.size - size) <= 0.05f * size + 0.05f && head.top <= top + 0.5f * pitch) {
                head.baseline
            } else {
                top + Survey.ASCENT * size
            }
        var textBaseline = Float.NaN
        var lowestText = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        var fits = true
        val dy: Float
        if (lines > 0) {
            textBaseline = first(plan.fontSize)
            lowestText = textBaseline + (lines - 1) * plan.leading
            bottom = lowestText - plan.descent
            if (lowestText > limit + 0.05f) fits = false
            dy = lowestText - request.lastBaseline
        } else {
            val leader = carry.minByOrNull { it.top }
            dy = when {
                leader == null -> 0f
                leader.isText -> first(leader.size) - leader.baseline
                else -> top - leader.top
            }
        }
        for (item in carry) {
            if (item.isText) {
                lowestText = max(lowestText, item.baseline + dy)
                if (item.baseline + dy > limit + 0.05f) fits = false
            } else if (item.bottom + dy > edge + 0.05f) {
                fits = false
            }
            bottom = max(bottom, item.bottom + dy)
        }
        // is text the lowest of it?
        val textLast = lowestText > -Float.MAX_VALUE && carry.none { !it.isText && it.bottom + dy > lowestText + 0.5f }
        return Placement(dy, textBaseline, if (textLast) lowestText else Float.NaN, bottom, fits)
    }

    /**
     * The page [index] as one that takes in [carry] and [lines] lines of the paragraph; null
     * when it is not a page to do that with (see the class description).
     *
     * @param firstLine the first of those lines
     * @param from the page all that is from, [geom] how it is laid out
     * @param ownEnd the paragraph's last line as it was, when lines of the paragraph come in
     * @param ground what comes in needs the ground it stands on (see [needsGround])
     */
    private fun existing(
        index: Int, carry: List<FlowItem>, firstLine: Int, lines: Int, plan: ParagraphEditor.Plan, request: FlowRequest,
        from: Survey, geom: PageGeometry, ownEnd: FlowItem?, ground: Boolean,
    ): Stage? {
        val text = textOf(index) ?: return null
        if (text.immovable != null || !alike(geom, text.geom)) return null
        try {
            ContentEnd.of(doc.getPage(index))
        } catch (_: PdfEditException) {
            return null
        }
        val survey = surveyOf(text)
        fun has(page: FlowPage, item: FlowItem): Boolean = page.items.any {
            it.pageLevel && it.source is Graphic && abs(it.left - item.left) <= 2f && abs(it.right - item.right) <= 2f &&
                abs(it.top - item.top) <= 2f && abs(it.bottom - item.bottom) <= 2f
        }
        // A page with a picture all over it is not a page of text – unless the page before has the same.
        for (item in survey.page.items) {
            if (!item.pageLevel) continue
            val g = item.source as? Graphic ?: continue
            if (g.kind != Graphic.PATH && !has(from.page, item)) return null
        }
        // And what needs the ground of the page it is from only goes where that ground is too.
        if (ground) {
            for (item in from.page.items) if (item.pageLevel && item.source is Graphic && !has(survey.page, item)) return null
        }

        // Pages of a book have their text nearer the inner edge: what comes over is set where the text of this page is.
        var dx = 0f
        val textLines = { s: Survey -> s.page.items.count { it.isText && !it.furniture } }
        if (abs((survey.bodyRight - survey.bodyLeft) - (from.bodyRight - from.bodyLeft)) <= 2f &&
            abs(survey.bodyLeft - from.bodyLeft) > 0.5f && abs(survey.bodyLeft - from.bodyLeft) <= 0.2f * survey.page.width &&
            textLines(survey) >= 3 && textLines(from) >= 3
        ) {
            dx = survey.bodyLeft - from.bodyLeft
        }

        // What the page has where this goes.
        var left = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        if (lines > 0) {
            left = request.left + dx
            right = request.right + dx
        }
        for (item in carry) {
            left = min(left, item.left + dx)
            right = max(right, item.right + dx)
        }
        var head: FlowItem? = null
        for (item in survey.page.items) {
            if (item.furniture || item.pageLevel) continue
            if (min(item.right, right) - max(item.left, left) <= 1f) continue
            if (head == null || item.top < head.top) head = item
        }
        // A page that begins lower than pages do begins something new.
        if (head != null && head.top > survey.bodyTop + SUNK * survey.pitch) return null
        val top = if (head != null) min(head.top, survey.bodyTop) else survey.bodyTop

        val placed = place(carry, lines, plan, request, top, survey.pitch, head, survey.page.lastBaseline, survey.page.lowestEdge)
        if (!placed.fits) return null

        // How far what the page has moves down.
        var push = 0f
        if (head != null) {
            push = if (head.isText && !placed.lastBaseline.isNaN()) {
                val last = carry.filter { it.isText }.maxByOrNull { it.baseline } ?: ownEnd
                placed.lastBaseline + (if (runsOn(last, head, from, survey)) survey.pitch else spaceBefore(head, survey)) - head.baseline
            } else {
                placed.bottom + max(0.5f * survey.bodySize, survey.paragraphGap - survey.bodySize) - head.top
            }
            if (push < 0.1f * survey.bodySize) push = 0f
        }
        val flow = try {
            FlowPlanner.planIncoming(survey.page, push)
        } catch (_: FlowRefused) {
            return null
        }
        return Stage(index, text, survey, flow, dx, placed.dy, placed.textBaseline, firstLine, firstLine + lines, null)
    }

    /**
     * Whether the text at the head of a page, [head], carries on from [last], the last line
     * that comes in from the page before: one paragraph that the end of the page parted.
     * Then the two are a line's space apart, not a paragraph's.
     */
    private fun runsOn(last: FlowItem?, head: FlowItem, from: Survey, survey: Survey): Boolean {
        if (last == null || !last.isText) return false
        if (abs(head.size - last.size) > 0.05f * last.size + 0.05f) return false
        // a line that ends short of the margin ends its paragraph
        if (last.right < from.bodyRight - 0.15f * (from.bodyRight - from.bodyLeft)) return false
        // and a line that is set in begins one
        var others = Float.MAX_VALUE
        for (item in survey.page.items) {
            if (item !== head && item.isText && item.paragraph == head.paragraph) others = min(others, item.left)
        }
        if (others < Float.MAX_VALUE && head.left > others + 1f) return false
        return true
    }

    /** How far below the last line of what comes in a paragraph that begins with [head] stands. */
    private fun spaceBefore(head: FlowItem, survey: Survey): Float =
        // a heading has more room above it than a paragraph
        if (head.size > 1.15f * survey.bodySize) max(survey.paragraphGap, 1.6f * head.size) else max(survey.paragraphGap, survey.pitch)

    /**
     * The pages that are added to the document behind the page of [from], to take in [carry]
     * and [lines] lines of the paragraph, from [firstLine] on: one, unless all that is more
     * than a page holds. Then the paragraph's lines fill page after page, what was below the
     * paragraph follows its last line at the distance it had, and what of that does not fit
     * under it goes to the head of one page more (see [FlowPlanner.overflowOf] for where it
     * is parted).
     */
    private fun added(
        index: Int, carry: List<FlowItem>, firstLine: Int, lines: Int, plan: ParagraphEditor.Plan, request: FlowRequest,
        from: Survey, ground: Boolean,
    ): List<Stage> {
        if (ground) {
            throw FlowRefused(FlowRefusal.PAGE_FULL, "what no longer fits is light or unseen text, which another page has no ground for")
        }
        val out = ArrayList<Stage>()
        val limit = from.page.lastBaseline
        var rest = carry
        var line = firstLine
        var left = lines
        var page = index
        while (true) {
            if (out.size >= MAX_ADDED) {
                throw FlowRefused(FlowRefusal.TOO_FAR, "what no longer fits on the page would fill more than $MAX_ADDED pages")
            }
            if (left > 0) {
                // A page full of the paragraph's lines, as long as there are more of them than that.
                val first = from.bodyTop + Survey.ASCENT * plan.fontSize
                val room = if (plan.leading > 0.01f) max(1, floor((limit + 0.05f - first) / plan.leading).toInt() + 1) else left
                if (left > room) {
                    out.add(Stage(page, null, null, null, 0f, 0f, first, line, line + room, emptySet()))
                    line += room
                    left -= room
                    page++
                    continue
                }
            }
            val placed = place(rest, left, plan, request, from.bodyTop, from.pitch, null, limit, from.page.lowestEdge)
            val over = if (placed.fits) emptyList() else FlowPlanner.overflowOf(from.page, rest, placed.dy)
            if (left == 0 && over.size == rest.size) {
                // not even the first of it fits at the head of an empty page
                throw FlowRefused(FlowRefusal.TOO_FAR, "something that no longer fits on the page is larger than a page")
            }
            val gone = HashSet<FlowItem>(over)
            out.add(Stage(page, null, null, null, 0f, placed.dy, placed.textBaseline, line, line + left, rest.filterTo(HashSet()) { it !in gone }))
            line += left
            left = 0
            page++
            rest = over
            if (rest.isEmpty()) break
        }
        return out
    }

    /** Two pages that are of one size and turned the same way: what is on one can be put on the other as it is. */
    private fun alike(a: PageGeometry, b: PageGeometry): Boolean =
        a.rotation == b.rotation && abs(a.displayWidth - b.displayWidth) <= 1.0 && abs(a.displayHeight - b.displayHeight) <= 1.0

    // ---------------------------------------------------------------------------------------------
    // 2. Doing it
    // ---------------------------------------------------------------------------------------------

    /** Tells where something that lies on a page – not in its content – goes with what moves. */
    private class Followers(
        survey: Survey, private val flow: FlowPlan,
        /** Where what moves on the page goes; null when nothing does. */
        private val stay: AnnotationFlow.Destination?,
        /** Where each thing that leaves the page goes. */
        private val out: Map<FlowItem, AnnotationFlow.Destination>,
        /** On the paragraph's own page: where the words of the paragraph are now. */
        private val marks: WordMarks?,
    ) : AnnotationFlow.Follows {
        private val items = survey.page.items
        private val standing = survey.standing
        private val moved = HashSet<FlowItem>(flow.moved)
        private val leaving = flow.overflow.filter { it in out }.sortedBy { it.top }
        private val reach = survey.bodySize
        private var left = Float.MAX_VALUE
        private var right = -Float.MAX_VALUE
        private var bottom = -Float.MAX_VALUE

        init {
            for (m in flow.moved) {
                left = min(left, m.left)
                right = max(right, m.right)
                bottom = max(bottom, m.bottom)
            }
        }

        private fun of(item: FlowItem): AnnotationFlow.Destination? = out[item] ?: if (item in moved) stay else null

        override fun rewritten(boxes: List<Quad>): AnnotationFlow.Rewritten? = marks?.rewritten(boxes)

        override fun where(left: Float, top: Float, right: Float, bottom: Float): AnnotationFlow.Destination? {
            if (moved.isEmpty()) return null
            // It stands on the page by itself: the plan says where it goes.
            for (item in standing) {
                val box = item.source as FloatArray
                if (abs(box[0] - left) < 0.01f && abs(box[1] - top) < 0.01f && abs(box[2] - right) < 0.01f && abs(box[3] - bottom) < 0.01f) {
                    return of(item)
                }
            }
            // It lies on something: it goes with that.
            val on = FlowSurvey.carrier(items, left, top, right, bottom)
            if (on != null) return of(on)
            // Neither (a highlight on text that is gone, spaces between words that moved):
            // with what is around it.
            if (top < flow.cut - 0.5f) return null
            val x = (left + right) / 2f
            val y = (top + bottom) / 2f
            if (y > this.bottom + reach || x < this.left - reach || x > this.right + reach) return null
            if (leaving.isEmpty() || y < leaving[0].top - 0.5f) return stay
            var beside = leaving[0]
            for (item in leaving) if (item.top <= y + 0.5f) beside = item else break
            return out[beside]
        }
    }

    /**
     * By how much something has to be moved in the coordinates a page is written in, to move
     * what it draws by ([dx], [dy]) as displayed from where it was on a page laid out as
     * [from] to a page laid out as [to]. (Both are turned the same way, so it is a plain move.)
     */
    private fun translation(from: PageGeometry, to: PageGeometry, dx: Float, dy: Float): FloatArray {
        val x = from.userToDisplay.x(0.0, 0.0) + dx
        val y = from.userToDisplay.y(0.0, 0.0) + dy
        return floatArrayOf(to.displayToUser.x(x, y).toFloat(), to.displayToUser.y(x, y).toFloat())
    }

    /** A page like [like] with nothing on it, put into the document behind it as page [index]. */
    private fun blankPageAfter(like: PDPage, index: Int, changed: MutableSet<COSDictionary>): PDPage {
        fun box(r: PDRectangle): COSArray {
            val a = COSArray()
            a.add(COSFloat(r.lowerLeftX)); a.add(COSFloat(r.lowerLeftY))
            a.add(COSFloat(r.upperRightX)); a.add(COSFloat(r.upperRightY))
            return a
        }
        val dict = COSDictionary()
        dict.setItem(COSName.TYPE, COSName.PAGE)
        val media = like.mediaBox
        val crop = like.cropBox
        dict.setItem(COSName.MEDIA_BOX, box(media))
        val cropped = abs(crop.lowerLeftX - media.lowerLeftX) > 0.001f || abs(crop.lowerLeftY - media.lowerLeftY) > 0.001f ||
            abs(crop.upperRightX - media.upperRightX) > 0.001f || abs(crop.upperRightY - media.upperRightY) > 0.001f
        if (cropped) dict.setItem(COSName.CROP_BOX, box(crop))
        if (like.rotation != 0) dict.setInt(COSName.ROTATE, like.rotation)
        like.cosObject.getDictionaryObject(USER_UNIT)?.let { dict.setItem(USER_UNIT, it) }
        val resources = COSDictionary()
        resources.isDirect = true
        dict.setItem(COSName.RESOURCES, resources)
        changed.addAll(PageTree.insertAfter(like.cosObject, listOf(dict)))
        PageTree.shiftPageLabels(doc, index, 1)?.let { changed.add(it) }
        changed.add(dict)
        return PDPage(dict)
    }

    /**
     * Carries the edit out in the document as it is in memory.
     *
     * @return everything that was changed and has to be saved: the pages, what lies on them,
     *   and – where pages were added – what holds the pages of the document together
     */
    fun apply(prepared: Prepared): Set<COSDictionary> {
        val changed = LinkedHashSet<COSDictionary>()
        val plan = prepared.plan
        val stages = prepared.stages
        val count = stages.size + 1

        // The pages this is about, in order: the paragraph's own, then one for each stage.
        // Those that are there come first and are fetched before any is added, while their
        // numbers hold.
        val pages = ArrayList<PDPage>(count)
        pages.add(doc.getPage(pt.pageIndex))
        for (s in stages) if (!s.isNew) pages.add(doc.getPage(s.pageIndex))
        for (s in stages) if (s.isNew) pages.add(blankPageAfter(pages[pages.size - 1], s.pageIndex, changed))
        val texts = ArrayList<PageText?>(count)
        val surveys = ArrayList<Survey?>(count)
        val flows = ArrayList<FlowPlan?>(count)
        val indices = IntArray(count)
        texts.add(pt)
        surveys.add(prepared.survey)
        flows.add(prepared.flow)
        indices[0] = pt.pageIndex
        for ((i, s) in stages.withIndex()) {
            texts.add(s.pt)
            surveys.add(s.survey)
            flows.add(s.flow)
            indices[i + 1] = s.pageIndex
        }
        val geoms = ArrayList<PageGeometry>(count)
        for (i in 0 until count) geoms.add(texts[i]?.geom ?: PageGeometry.of(pages[i]))

        // Where what comes to a page is from: the page before it – or, for pages that are
        // added, the last page that was there, which they share out between them.
        val sourceOf = IntArray(count)
        var lastOld = 0
        for (i in 1 until count) {
            if (stages[i - 1].isNew) {
                sourceOf[i] = lastOld
            } else {
                sourceOf[i] = i - 1
                lastOld = i
            }
        }

        // How the paragraph is set on each page it goes on on, and where each of its lines
        // stands: for the new text, and for what was marked on the old.
        val lines = prepared.lines
        val plans = ArrayList<ParagraphEditor.Plan>(count)
        plans.add(plan)
        for (stage in stages) {
            plans.add(
                if (stage.dx == 0f) plan else ParagraphEditor.Plan(
                    plan.frame, plan.style, plan.color, plan.fontSize, plan.leading, plan.alignment,
                    plan.firstLeft + stage.dx, plan.bodyLeft + stage.dx, plan.right + stage.dx, plan.centre + stage.dx,
                    plan.halfWidth, plan.leftLimit + stage.dx, plan.firstBaseline, plan.bottomLimit, plan.descent,
                ),
            )
        }
        val onward = arrayOfNulls<AnnotationFlow.Destination>(count)
        val marks = WordMarks(pt, p, prepared.text, lines, prepared.setter.measure) { n ->
            if (n < prepared.kept) {
                WordMarks.Place(null, plan, plan.firstBaseline + n * plan.leading, plan.fontSize)
            } else {
                var place: WordMarks.Place? = null
                for ((k, stage) in stages.withIndex()) {
                    if (n < stage.lineFrom || n >= stage.lineTo) continue
                    val to = onward[k + 1] ?: AnnotationFlow.Destination(indices[k + 1], pages[k + 1], geoms[k + 1], 0f, 0f).also { onward[k + 1] = it }
                    place = WordMarks.Place(to, plans[k + 1], stage.textBaseline + (n - stage.lineFrom) * plan.leading, plan.fontSize)
                }
                place
            }
        }

        // 1. Each page's content anew, with what moves on it moved and what leaves it taken out.
        val contents = arrayOfNulls<PageContent>(count)
        val exports = ArrayList<List<FlowWriter.Piece>>(count)
        val followers = arrayOfNulls<Followers>(count)
        for (i in 0 until count) {
            val text = texts[i]
            val flow = flows[i]
            val survey = surveys[i]
            if (text == null || flow == null || survey == null) {
                // a page that was added: nothing on it yet
                contents[i] = PageContent.blank(doc, pages[i])
                exports.add(emptyList())
                done.add(Done(indices[i], null, 0f))
                continue
            }
            val record = Done(indices[i], text, flow.shift)
            done.add(record)
            val writer = FlowWriter(doc, pages[i], text)
            val stay = if (flow.shift != 0f) AnnotationFlow.Destination(indices[i], pages[i], geoms[i], 0f, flow.shift) else null

            // Where each thing that leaves the page goes.
            val outOf = HashMap<FlowItem, AnnotationFlow.Destination>()
            val numberOf = HashMap<AnnotationFlow.Destination, Int>()
            val stageOf = HashMap<AnnotationFlow.Destination, Stage>()
            for (j in i + 1 until count) {
                if (sourceOf[j] != i || flow.overflow.isEmpty()) continue
                val stage = stages[j - 1]
                val to = AnnotationFlow.Destination(indices[j], pages[j], geoms[j], stage.dx, stage.dy)
                var any = false
                for (item in flow.overflow) {
                    if (item in outOf || (stage.takes != null && item !in stage.takes)) continue
                    outOf[item] = to
                    record.leftItems[item] = stage
                    any = true
                }
                if (any) {
                    numberOf[to] = writer.destination(indices[j], stage.dx, stage.dy)
                    stageOf[to] = stage
                }
            }
            if (outOf.size != flow.overflow.size) {
                throw PdfEditException(PdfEditException.Reason.FAILED, "Not everything that leaves page ${indices[i] + 1} has a page to go to")
            }
            val follows = Followers(survey, flow, stay, outOf, if (i == 0) marks else null)
            followers[i] = follows

            if (i == 0) for (line in p.lines) for (g in line.glyphs) writer.delete(g)
            val here = if (stay != null) writer.destination(indices[i], 0f, flow.shift) else FlowWriter.STAY
            for (item in flow.moved) {
                val out = outOf[item]
                val stage = if (out != null) stageOf.getValue(out) else null
                val to = if (out != null) numberOf.getValue(out) else here
                if (to == FlowWriter.STAY) continue
                when (val source = item.source) {
                    is TextLine -> for (g in source.glyphs) {
                        writer.send(g, to)
                        if (stage != null) record.leftGlyphs[g] = stage else record.movedGlyphs.add(g)
                    }
                    is Graphic -> {
                        writer.send(source, to)
                        if (stage != null) record.leftGraphics[source] = stage else record.movedGraphics.add(source)
                    }
                }
            }
            // spaces that stand by themselves go with what is around them
            if (flow.moved.isNotEmpty()) {
                for (ghost in survey.ghosts) {
                    val q = ghost.frame.quad(ghost.u0, ghost.u1, ghost.top, ghost.bottom)
                    val where = follows.where(q.left, q.top, q.right, q.bottom) ?: continue
                    val stage = stageOf[where]
                    val to = numberOf[where] ?: here
                    if (to == FlowWriter.STAY) continue
                    for (g in ghost.glyphs) {
                        writer.send(g, to)
                        if (stage != null) record.leftGlyphs[g] = stage else record.movedGlyphs.add(g)
                    }
                }
            }
            if (i == 0) {
                for (item in flow.stretched) {
                    val g = item.source as? Graphic ?: continue
                    writer.stretch(g, flow.cut, flow.shift)
                    record.stretchedGraphics.add(g)
                }
            }
            val written = writer.write()
            contents[i] = written.content
            exports.add(written.exports)
        }

        // 2. What left a page is drawn on the page it went to.
        for (i in 0 until count) {
            if (exports[i].isEmpty()) continue
            for ((pageIndex, pieces) in exports[i].groupBy { it.move.page }) {
                val j = indices.indexOf(pageIndex)
                if (j <= i) throw PdfEditException(PdfEditException.Reason.FAILED, "Content of page ${indices[i] + 1} has no page to go to")
                val stage = stages[j - 1]
                val t = translation(geoms[i], geoms[j], stage.dx, stage.dy)
                // Each stream it is from gets a number of its own here: the higher, the earlier it
                // is read (see GlyphExtractor.rank), and all of them before what was brought in before.
                val origins = pieces.map { it.origin }.distinct().sortedDescending()
                val base = texts[j]?.flows?.maxOfOrNull { it.origin } ?: 0
                val content = contents[j]!!
                for (piece in pieces) {
                    content.addFlow(piece.form, piece.tx + t[0], piece.ty + t[1], base + origins.size - origins.indexOf(piece.origin))
                }
            }
        }

        // 3. The new text: on the paragraph's page, and the lines that go on on the pages behind it.
        if (prepared.kept > 0) {
            val content = contents[0]!!
            prepared.setter.write(
                content.tokens, content.resources, geoms[0], plan, lines, 0, prepared.kept,
                plan.fontSize, { plan.firstBaseline + it * plan.leading },
            )
        }
        for ((n, stage) in stages.withIndex()) {
            if (stage.lineTo <= stage.lineFrom) continue
            val content = contents[n + 1]!!
            prepared.setter.write(
                content.tokens, content.resources, geoms[n + 1], plans[n + 1], lines, stage.lineFrom, stage.lineTo,
                plan.fontSize, { stage.textBaseline + (it - stage.lineFrom) * plan.leading },
            )
        }
        for (i in 0 until count) {
            contents[i]!!.install()
            changed.add(pages[i].cosObject)
        }
        prepared.setter.finish()

        // 4. What lies on the pages goes with what it lies on. From the last page back, so that
        //    a page has given up what leaves it before it takes in what comes.
        for (i in count - 1 downTo 0) {
            val follows = followers[i] ?: continue
            changed.addAll(
                AnnotationFlow.follow(doc, pages[i], indices[i], geoms[i], follows) { pageIndex, box ->
                    annotationAreas.getOrPut(pageIndex) { ArrayList() }.add(box)
                },
            )
        }
        return changed
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Checking it
    // ---------------------------------------------------------------------------------------------

    private fun fail(what: String): Nothing =
        throw PdfEditException(PdfEditException.Reason.VERIFICATION_FAILED, "Moving the text below the paragraph went wrong: $what")

    private fun cell(x: Int, y: Int): Long = (x.toLong() shl 32) xor (y.toLong() and 0xFFFFFFFFL)

    /** A letter and where it has to be now. */
    private class Spot(@JvmField val g: Glyph, @JvmField val x: Float, @JvmField val y: Float)

    /** Something drawn and where it has to be now. */
    private class Shape(
        @JvmField val g: Graphic, @JvmField val left: Float, @JvmField val top: Float, @JvmField val right: Float, @JvmField val bottom: Float,
    )

    /**
     * Checks the pages as they read now against what was planned.
     *
     * @param after the page of that number as it reads now
     * @throws PdfEditException with [PdfEditException.Reason.VERIFICATION_FAILED]
     */
    fun verify(prepared: Prepared, after: (Int) -> PageText) {
        val plan = prepared.plan
        val lines = prepared.lines

        // Where everything that was on these pages has to be.
        val gone = HashSet<Glyph>()
        for (line in p.lines) gone.addAll(line.glyphs)
        val spots = HashMap<Int, ArrayList<Spot>>()
        val shapes = HashMap<Int, ArrayList<Shape>>()
        for ((n, d) in done.withIndex()) {
            val text = d.pt ?: continue
            for (g in text.glyphs) {
                if (n == 0 && g in gone) continue
                val out = d.leftGlyphs[g]
                if (out != null) {
                    spots.getOrPut(out.pageIndex) { ArrayList() }.add(Spot(g, g.ox + out.dx, g.oy + out.dy))
                } else {
                    spots.getOrPut(d.pageIndex) { ArrayList() }.add(Spot(g, g.ox, if (g in d.movedGlyphs) g.oy + d.shift else g.oy))
                }
            }
            for (g in text.graphics) {
                val out = d.leftGraphics[g]
                if (out != null) {
                    shapes.getOrPut(out.pageIndex) { ArrayList() }
                        .add(Shape(g, g.left + out.dx, g.top + out.dy, g.right + out.dx, g.bottom + out.dy))
                } else {
                    var t = g.top
                    var b = g.bottom
                    if (g in d.movedGraphics) {
                        t += d.shift
                        b += d.shift
                    } else if (g in d.stretchedGraphics) {
                        b += d.shift
                    }
                    shapes.getOrPut(d.pageIndex) { ArrayList() }.add(Shape(g, g.left, t, g.right, b))
                }
            }
        }

        for ((n, d) in done.withIndex()) {
            val now = after(d.pageIndex)
            val on = "page ${d.pageIndex + 1}"

            // --- every letter that was there is there, where it was or where it was sent ----------
            val byPlace = HashMap<Long, ArrayList<Glyph>>()
            for (g in now.glyphs) byPlace.getOrPut(cell(floor(g.ox).toInt(), floor(g.oy).toInt())) { ArrayList() }.add(g)
            val found = HashSet<Glyph>(now.glyphs.size * 2)
            for (spot in spots[d.pageIndex] ?: emptyList<Spot>()) {
                val x = spot.x
                val y = spot.y
                val tolerance = 0.1f + 1e-4f * (abs(x) + abs(y))
                var match: Glyph? = null
                search@ for (cx in floor(x - tolerance).toInt()..floor(x + tolerance).toInt()) {
                    for (cy in floor(y - tolerance).toInt()..floor(y + tolerance).toInt()) {
                        val list = byPlace[cell(cx, cy)] ?: continue
                        for (a in list) {
                            if (a.text == spot.g.text && abs(a.ox - x) <= tolerance && abs(a.oy - y) <= tolerance && a !in found) {
                                match = a
                                break@search
                            }
                        }
                    }
                }
                if (match == null) fail("'${spot.g.text}' is not at $x, $y on $on")
                found.add(match)
            }

            // --- and what else is there is the new text, on the lines planned for it ----------------
            // which of the paragraph's lines stand on this page, and where
            var from = 0
            var to = 0
            var firstBaseline = 0f
            var dx = 0f
            if (n == 0) {
                to = prepared.kept
                firstBaseline = plan.firstBaseline
            } else if (prepared.stages[n - 1].lineTo > prepared.stages[n - 1].lineFrom) {
                val stage = prepared.stages[n - 1]
                from = stage.lineFrom
                to = stage.lineTo
                firstBaseline = stage.textBaseline
                dx = stage.dx
            }
            var expected = 0
            for (index in from until to) for (word in lines[index].words) {
                var i = 0
                while (i < word.length) {
                    val cp = word.codePointAt(i)
                    i += Character.charCount(cp)
                    if (GlyphExtractor.cleanText(String(Character.toChars(cp))).isNotBlank()) expected++
                }
            }
            var written = 0
            var left = Float.MAX_VALUE
            var top = Float.MAX_VALUE
            var right = -Float.MAX_VALUE
            var bottom = -Float.MAX_VALUE
            for (a in now.glyphs) {
                if (a in found) continue
                left = min(left, a.ox); right = max(right, a.ox + a.width)
                top = min(top, a.oy - a.asc); bottom = max(bottom, a.oy - a.desc)
                if (a.text.isBlank()) continue
                written++
                val index = ((a.oy - firstBaseline) / plan.leading).roundToInt()
                if (index < 0 || index >= to - from || abs(firstBaseline + index * plan.leading - a.oy) > 0.5f) {
                    fail("new text stands at ${a.oy} on $on, where no line was planned")
                }
                if (a.ox < prepared.request.left + dx - 2f || a.ox + a.width > prepared.request.right + dx + 2f) {
                    fail("new text stands at ${a.ox} on $on, beside the paragraph")
                }
            }
            if (written != expected) fail("$written letters of new text were written on $on instead of $expected")
            d.newText = if (right < left) null else Quad(left, top, right, top, right, bottom, left, bottom)

            // --- every line, shape and picture likewise --------------------------------------------
            val wanted = shapes[d.pageIndex] ?: emptyList<Shape>()
            if (now.graphics.size != wanted.size) fail("${now.graphics.size} things are drawn on $on instead of ${wanted.size}")
            val drawn = HashMap<Long, ArrayList<Graphic>>()
            for (g in now.graphics) drawn.getOrPut(cell(floor(g.left / 2f).toInt(), floor(g.top / 2f).toInt())) { ArrayList() }.add(g)
            val taken = HashSet<Graphic>(now.graphics.size * 2)
            for (shape in wanted) {
                var match: Graphic? = null
                search@ for (cx in floor((shape.left - 0.5f) / 2f).toInt()..floor((shape.left + 0.5f) / 2f).toInt()) {
                    for (cy in floor((shape.top - 0.5f) / 2f).toInt()..floor((shape.top + 0.5f) / 2f).toInt()) {
                        val list = drawn[cell(cx, cy)] ?: continue
                        for (a in list) {
                            if (a.kind == shape.g.kind && abs(a.left - shape.left) <= 0.5f && abs(a.right - shape.right) <= 0.5f &&
                                abs(a.top - shape.top) <= 0.5f && abs(a.bottom - shape.bottom) <= 0.5f && a !in taken
                            ) {
                                match = a
                                break@search
                            }
                        }
                    }
                }
                if (match == null) fail("what was drawn at ${shape.g.left}, ${shape.g.top} is not at ${shape.left}, ${shape.top} on $on")
                taken.add(match)
            }
        }
    }

    /**
     * What the edit did to each page it changed, for whoever checks the saved file: where a
     * page may look different now, and which page is new. Call after [verify].
     *
     * @param sizeOf the size of the page of that number as it is displayed
     */
    fun changes(prepared: Prepared, sizeOf: (Int) -> PageSize): List<PageChange> {
        fun box(l: Float, t: Float, r: Float, b: Float) = Quad(l, t, r, t, r, b, l, b)
        val areas = HashMap<Int, ArrayList<Quad>>()
        val largest = HashMap<Int, Float>()
        val moves = HashMap<Int, ArrayList<PageMove>>()
        fun at(pageIndex: Int): ArrayList<Quad> = areas.getOrPut(pageIndex) { ArrayList() }
        /** What stands in [box] on [pageIndex] now stood on [from], ([dx], [dy]) away. Only pages that were there are a source. */
        fun moved(pageIndex: Int, box: Quad, from: Done, dx: Float, dy: Float) {
            if (from.pt == null) return
            moves.getOrPut(pageIndex) { ArrayList() }.add(PageMove(box, from.pageIndex, dx, dy))
        }
        fun type(pageIndex: Int, size: Float) {
            largest[pageIndex] = max(largest[pageIndex] ?: 0f, size)
        }
        val flows = ArrayList<FlowPlan?>()
        flows.add(prepared.flow)
        for (s in prepared.stages) flows.add(s.flow)

        at(pt.pageIndex).addAll(pt.lineQuads(p))
        for (line in p.lines) for (g in line.glyphs) type(pt.pageIndex, g.size)
        for ((n, d) in done.withIndex()) {
            d.newText?.let {
                at(d.pageIndex).add(it)
                type(d.pageIndex, prepared.plan.fontSize)
            }
            val flow = flows[n] ?: continue
            for (m in flow.moved) {
                val out = d.leftItems[m]
                if (out != null) {
                    at(d.pageIndex).add(box(m.left, m.top, m.right, m.bottom))
                    val there = box(m.left + out.dx, m.top + out.dy, m.right + out.dx, m.bottom + out.dy)
                    at(out.pageIndex).add(there)
                    moved(out.pageIndex, there, d, out.dx, out.dy)
                    type(out.pageIndex, m.size)
                } else if (d.shift != 0f) {
                    at(d.pageIndex).add(box(m.left, m.top, m.right, m.bottom))
                    val there = box(m.left, m.top + d.shift, m.right, m.bottom + d.shift)
                    at(d.pageIndex).add(there)
                    moved(d.pageIndex, there, d, 0f, d.shift)
                }
                type(d.pageIndex, m.size)
            }
            for (s in flow.stretched) at(d.pageIndex).add(box(s.left, s.top, s.right, max(s.bottom, s.bottom + d.shift)))
        }
        for ((pageIndex, list) in annotationAreas) at(pageIndex).addAll(list)

        val out = ArrayList<PageChange>(done.size)
        for (d in done) {
            out.add(
                PageChange(
                    d.pageIndex, sizeOf(d.pageIndex), true, areas[d.pageIndex] ?: emptyList(),
                    PageChange.overhangFor(largest[d.pageIndex] ?: prepared.plan.fontSize),
                    previousIndex = if (d.pt == null) PageChange.NEW_PAGE else d.pageIndex,
                    moves = moves[d.pageIndex] ?: emptyList(),
                ),
            )
        }
        return out
    }

    companion object {
        /** How many pages from all over the document are looked at when it matters how far down its pages go. */
        private const val SPREAD = 6

        /** The most pages behind the paragraph's own that one edit changes. */
        const val MAX_CHAIN = 8

        /** The most pages one edit adds to a document. */
        const val MAX_ADDED = 20

        /** A page whose first line stands more than this many lines lower than pages begin, begins something new. */
        private const val SUNK = 3f

        /** Text lighter than this (0 black, 1 white) is not read on white paper. */
        private const val LIGHT = 0.75f

        private val USER_UNIT: COSName = COSName.getPDFName("UserUnit")
    }
}
