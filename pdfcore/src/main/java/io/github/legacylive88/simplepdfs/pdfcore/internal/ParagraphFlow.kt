package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.Quad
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
 *     links, the fields of a form ([AnnotationFlow]).
 *  3. [verify] reads the page again and checks it against the plan: every letter and every
 *     line, shape and picture that was there before is there now, where it was or where it
 *     was sent, and nothing else is there but the new text.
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
) {
    /** An edit that has been thought through and can be carried out. */
    class Prepared(
        @JvmField val plan: ParagraphEditor.Plan,
        @JvmField val setter: TextSetter,
        @JvmField val lines: List<TextLayout.Line>,
        @JvmField val request: FlowRequest,
        @JvmField val survey: Survey,
        @JvmField val flow: FlowPlan,
    )

    // What apply did, for verify.
    private val movedGlyphs = HashSet<Glyph>()
    private val movedGraphics = HashSet<Graphic>()
    private val stretchedGraphics = HashSet<Graphic>()
    private val annotationAreas = ArrayList<Quad>()

    // ---------------------------------------------------------------------------------------------
    // 1. Thinking it through
    // ---------------------------------------------------------------------------------------------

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
        val newLast = if (lines.isEmpty()) null else plan.firstBaseline + (lines.size - 1) * plan.leading
        val request = FlowRequest(p.index, left, p.top, right, first.v, last.v, plan.fontSize, newLast)

        // The page, seen beside its neighbours.
        val own = FlowSurvey.summarise(pt)
        val others = ArrayList<PageSummary>()
        val taken = HashSet<Int>()
        fun take(index: Int) {
            if (index < 0 || index >= pageCount || index == pt.pageIndex || !taken.add(index)) return
            summaryOf(index)?.let { others.add(it) }
        }
        for (d in intArrayOf(-1, 1, -2, 2)) take(pt.pageIndex + d)
        val boxes = try {
            AnnotationFlow.boxes(page, pt.geom)
        } catch (_: Exception) {
            emptyList()
        }
        var survey = FlowSurvey.survey(pt, own, others, boxes)
        fun ownFurniture(s: Survey) = p.lines.any { s.itemOf[it]?.furniture == true }
        if (ownFurniture(survey)) throw FlowRefused(FlowRefusal.NOT_BODY_TEXT, "the paragraph is part of what every page has")

        // The paragraph itself would go further down than text goes on the pages of this
        // document: that is a full page, whatever else stands down there.
        fun deep(s: Survey) = newLast != null && newLast > s.page.lastBaseline + 0.05f

        var refusal: FlowRefused? = null
        var flow: FlowPlan? = null
        fun attempt(s: Survey) {
            refusal = null
            flow = null
            if (deep(s)) {
                refusal = FlowRefused(FlowRefusal.PAGE_FULL, "the paragraph would go below where the text of the page ends")
                return
            }
            try {
                flow = FlowPlanner.plan(s.page, request)
            } catch (e: FlowRefused) {
                if (e.why != FlowRefusal.FRAME_FULL) throw e
                refusal = e
            }
        }
        attempt(survey)
        if (flow == null || flow!!.overflow.isNotEmpty()) {
            // How far down the pages of this document go decides it: look at more of them.
            val known = others.size
            if (pageCount > 1) for (i in 0 until SPREAD) take((i.toLong() * (pageCount - 1) / (SPREAD - 1)).toInt())
            if (others.size > known) {
                survey = FlowSurvey.survey(pt, own, others, boxes)
                if (ownFurniture(survey)) throw FlowRefused(FlowRefusal.NOT_BODY_TEXT, "the paragraph is part of what every page has")
                attempt(survey)
            }
        }
        val settled = flow ?: throw refusal ?: FlowRefused(FlowRefusal.FRAME_FULL, "no room")
        if (settled.overflow.isNotEmpty()) {
            throw FlowRefused(FlowRefusal.PAGE_FULL, "the page has no room for what would have to move down")
        }
        return Prepared(plan, setter, lines, request, survey, settled)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. Doing it
    // ---------------------------------------------------------------------------------------------

    /** Tells whether something that lies on the page – not in its content – goes with what moves. */
    private class Followers(prepared: Prepared) : AnnotationFlow.Follows {
        private val flow = prepared.flow
        private val items = prepared.survey.page.items
        private val standing = prepared.survey.standing
        private val moved = HashSet<FlowItem>(flow.moved)
        private val reach = prepared.survey.bodySize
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

        override fun moved(left: Float, top: Float, right: Float, bottom: Float): Boolean {
            if (moved.isEmpty()) return false
            // It stands on the page by itself: the plan says where it goes.
            for (item in standing) {
                val box = item.source as FloatArray
                if (abs(box[0] - left) < 0.01f && abs(box[1] - top) < 0.01f && abs(box[2] - right) < 0.01f && abs(box[3] - bottom) < 0.01f) {
                    return item in moved
                }
            }
            // It lies on something: it goes with that.
            val on = FlowSurvey.carrier(items, left, top, right, bottom)
            if (on != null) return on in moved
            // Neither (a highlight on text that is gone, spaces between words that moved):
            // with what is around it.
            if (top < flow.cut - 0.5f) return false
            val x = (left + right) / 2f
            val y = (top + bottom) / 2f
            return y <= this.bottom + reach && x >= this.left - reach && x <= this.right + reach
        }
    }

    /**
     * Carries the edit out in the document as it is in memory.
     *
     * @return what was changed besides the page itself and has to be saved with it
     */
    fun apply(prepared: Prepared): Set<COSDictionary> {
        val page = doc.getPage(pt.pageIndex)
        val flow = prepared.flow
        val plan = prepared.plan
        val followers = Followers(prepared)

        val writer = FlowWriter(doc, page, pt)
        for (line in p.lines) for (g in line.glyphs) writer.delete(g)
        if (flow.moved.isNotEmpty()) {
            val there = writer.destination(pt.pageIndex, 0f, flow.shift)
            for (item in flow.moved) {
                when (val source = item.source) {
                    is TextLine -> for (g in source.glyphs) {
                        writer.send(g, there)
                        movedGlyphs.add(g)
                    }
                    is Graphic -> {
                        writer.send(source, there)
                        movedGraphics.add(source)
                    }
                }
            }
            // spaces that stand by themselves go with what is around them
            for (ghost in prepared.survey.ghosts) {
                val q = ghost.frame.quad(ghost.u0, ghost.u1, ghost.top, ghost.bottom)
                if (!followers.moved(q.left, q.top, q.right, q.bottom)) continue
                for (g in ghost.glyphs) {
                    writer.send(g, there)
                    movedGlyphs.add(g)
                }
            }
        }
        for (item in flow.stretched) {
            val g = item.source as? Graphic ?: continue
            writer.stretch(g, flow.cut, flow.shift)
            stretchedGraphics.add(g)
        }

        val written = writer.write()
        if (written.exports.isNotEmpty()) throw PdfEditException(PdfEditException.Reason.FAILED, "Content was sent to a page that is not there")
        val content = written.content
        if (prepared.lines.isNotEmpty()) {
            prepared.setter.write(
                content.tokens, content.resources, pt.geom, plan, prepared.lines, 0, prepared.lines.size,
                plan.fontSize, { plan.firstBaseline + it * plan.leading },
            )
        }
        content.install()
        prepared.setter.finish()

        return AnnotationFlow.follow(doc, page, pt.geom, flow.shift, followers, annotationAreas)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Checking it
    // ---------------------------------------------------------------------------------------------

    private fun fail(what: String): Nothing =
        throw PdfEditException(PdfEditException.Reason.VERIFICATION_FAILED, "Moving the text below the paragraph went wrong: $what")

    private fun cell(x: Int, y: Int): Long = (x.toLong() shl 32) xor (y.toLong() and 0xFFFFFFFFL)

    /**
     * Checks the page as it reads now, [after], against what was planned.
     *
     * @return the box around the new text (display space); null when the paragraph was emptied
     * @throws PdfEditException with [PdfEditException.Reason.VERIFICATION_FAILED]
     */
    fun verify(prepared: Prepared, after: PageText): Quad? {
        val shift = prepared.flow.shift
        val plan = prepared.plan

        // --- every letter that was there is there, where it was or where it was sent ------------
        val gone = HashSet<Glyph>()
        for (line in p.lines) gone.addAll(line.glyphs)
        val byPlace = HashMap<Long, ArrayList<Glyph>>()
        for (g in after.glyphs) byPlace.getOrPut(cell(floor(g.ox).toInt(), floor(g.oy).toInt())) { ArrayList() }.add(g)
        val found = HashSet<Glyph>(after.glyphs.size * 2)
        for (g in pt.glyphs) {
            if (g in gone) continue
            val x = g.ox
            val y = if (g in movedGlyphs) g.oy + shift else g.oy
            val tolerance = 0.1f + 1e-4f * (abs(x) + abs(y))
            var match: Glyph? = null
            search@ for (cx in floor(x - tolerance).toInt()..floor(x + tolerance).toInt()) {
                for (cy in floor(y - tolerance).toInt()..floor(y + tolerance).toInt()) {
                    val list = byPlace[cell(cx, cy)] ?: continue
                    for (a in list) {
                        if (a.text == g.text && abs(a.ox - x) <= tolerance && abs(a.oy - y) <= tolerance && a !in found) {
                            match = a
                            break@search
                        }
                    }
                }
            }
            if (match == null) fail("'${g.text}' is not at $x, $y")
            found.add(match)
        }

        // --- and what else is there is the new text, on the lines planned for it -----------------
        var expected = 0
        for (line in prepared.lines) for (word in line.words) {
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
        for (a in after.glyphs) {
            if (a in found) continue
            left = min(left, a.ox); right = max(right, a.ox + a.width)
            top = min(top, a.oy - a.asc); bottom = max(bottom, a.oy - a.desc)
            if (a.text.isBlank()) continue
            written++
            val index = ((a.oy - plan.firstBaseline) / plan.leading).roundToInt()
            if (index < 0 || index >= prepared.lines.size || abs(plan.firstBaseline + index * plan.leading - a.oy) > 0.5f) {
                fail("new text stands at ${a.oy}, where no line was planned")
            }
            if (a.ox < prepared.request.left - 2f || a.ox + a.width > prepared.request.right + 2f) {
                fail("new text stands at ${a.ox}, beside the paragraph")
            }
        }
        if (written != expected) fail("$written letters of new text were written instead of $expected")

        // --- every line, shape and picture likewise ----------------------------------------------
        if (after.graphics.size != pt.graphics.size) fail("${after.graphics.size} things are drawn instead of ${pt.graphics.size}")
        val shapes = HashMap<Long, ArrayList<Graphic>>()
        for (g in after.graphics) shapes.getOrPut(cell(floor(g.left / 2f).toInt(), floor(g.top / 2f).toInt())) { ArrayList() }.add(g)
        val taken = HashSet<Graphic>(after.graphics.size * 2)
        for (g in pt.graphics) {
            var t = g.top
            var b = g.bottom
            if (g in movedGraphics) {
                t += shift
                b += shift
            } else if (g in stretchedGraphics) {
                b += shift
            }
            var match: Graphic? = null
            search@ for (cx in floor((g.left - 0.5f) / 2f).toInt()..floor((g.left + 0.5f) / 2f).toInt()) {
                for (cy in floor((t - 0.5f) / 2f).toInt()..floor((t + 0.5f) / 2f).toInt()) {
                    val list = shapes[cell(cx, cy)] ?: continue
                    for (a in list) {
                        if (a.kind == g.kind && abs(a.left - g.left) <= 0.5f && abs(a.right - g.right) <= 0.5f &&
                            abs(a.top - t) <= 0.5f && abs(a.bottom - b) <= 0.5f && a !in taken
                        ) {
                            match = a
                            break@search
                        }
                    }
                }
            }
            if (match == null) fail("what was drawn at ${g.left}, ${g.top} is not at ${g.left}, $t")
            taken.add(match)
        }
        return if (right < left) null else Quad(left, top, right, top, right, bottom, left, bottom)
    }

    /** Everywhere the page may look different now (display space): see `PageChange.area`. */
    fun area(prepared: Prepared, newText: Quad?): List<Quad> {
        val shift = prepared.flow.shift
        val out = ArrayList<Quad>(pt.lineQuads(p))
        if (newText != null) out.add(newText)
        fun box(l: Float, t: Float, r: Float, b: Float) = Quad(l, t, r, t, r, b, l, b)
        for (m in prepared.flow.moved) {
            out.add(box(m.left, m.top, m.right, m.bottom))
            out.add(box(m.left, m.top + shift, m.right, m.bottom + shift))
        }
        for (s in prepared.flow.stretched) out.add(box(s.left, s.top, s.right, max(s.bottom, s.bottom + shift)))
        out.addAll(annotationAreas)
        return out
    }

    /** The largest type among what was changed or moved: ink reaches further beyond its box the larger it is. */
    fun largestType(prepared: Prepared): Float {
        var largest = prepared.plan.fontSize
        for (line in p.lines) for (g in line.glyphs) largest = max(largest, g.size)
        for (m in prepared.flow.moved) largest = max(largest, m.size)
        return largest
    }

    companion object {
        /** How many pages from all over the document are looked at when it matters how far down its pages go. */
        private const val SPREAD = 6
    }
}
