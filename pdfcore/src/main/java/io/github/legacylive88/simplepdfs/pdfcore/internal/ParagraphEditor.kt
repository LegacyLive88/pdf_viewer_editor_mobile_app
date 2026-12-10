package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Replaces the text of one paragraph.
 *
 * This is a real edit, not a cover-up: the paragraph's glyphs are deleted from the page's
 * content streams and the new text is typeset in their place. Concretely:
 *
 *  1. every text-showing operator (`Tj`, `TJ`, `'`, `"`) that drew part of the paragraph is
 *     rewritten so the removed glyphs are replaced by an equivalent pen movement – everything
 *     else drawn by the same operator, or after it, stays exactly where it was;
 *  2. if the text lives inside a form XObject, that form (and any enclosing forms) is copied
 *     first, so other pages that share it are not affected;
 *  3. the new text is wrapped to the paragraph's width, in a bundled font that is embedded as
 *     a subset, and appended to the page content in default user space.
 */
internal class ParagraphEditor(
    private val doc: PDDocument,
    private val page: PDPage,
    private val pt: PageText,
    private val fonts: FontBook,
) {
    class Outcome(
        @JvmField val fontScale: Float,
        @JvmField val overflowed: Boolean,
        @JvmField val lineCount: Int,
        /** Number of operators in the page stream that precede the newly added text block. */
        @JvmField val originalOperatorCount: Int,
        /** How the paragraph was set before, which is how the new text was set. */
        @JvmField val plan: Plan,
        /** The new text as it was set (made safe, without space around it) and the lines it was broken into. */
        @JvmField val text: String,
        @JvmField val lines: List<TextLayout.Line>,
        /** The size of the type and the distance from line to line it was set with (both smaller where it had to be made to fit). */
        @JvmField val size: Float,
        @JvmField val leading: Float,
        /** The width of a character at size 1 in the fonts it was set in. */
        @JvmField val measure: (Int) -> Float,
    )

    /** How the paragraph was set, measured before anything is changed. */
    class Plan(
        @JvmField val frame: Frame,
        @JvmField val style: FontBook.Style,
        @JvmField val color: Int,
        @JvmField val fontSize: Float,
        @JvmField val leading: Float,
        @JvmField val alignment: Alignment,
        /** Left edge of the first line and of the following lines (LEFT / JUSTIFIED). */
        @JvmField val firstLeft: Float,
        @JvmField val bodyLeft: Float,
        /** Right edge text may run to. */
        @JvmField val right: Float,
        /** Centre axis (CENTER) and the half width available around it. */
        @JvmField val centre: Float,
        @JvmField val halfWidth: Float,
        /** Left limit for RIGHT aligned text. */
        @JvmField val leftLimit: Float,
        @JvmField val firstBaseline: Float,
        /** Lowest position (frame v) the descenders of the last line may reach. */
        @JvmField val bottomLimit: Float,
        @JvmField val descent: Float,
    )

    // ---------------------------------------------------------------------------------------------
    // Planning
    // ---------------------------------------------------------------------------------------------

    fun plan(p: TextParagraph): Plan {
        val lines = p.lines
        val frame = p.frame
        val first = lines[0]

        // Dominant font, colour and size, weighted by how much text uses them.
        val fontWeight = HashMap<PDFont, Float>()
        val colorWeight = HashMap<Int, Float>()
        var descent = 0f
        for (line in lines) for (g in line.glyphs) {
            if (g.duplicate || g.text.isBlank()) continue
            val wgt = max(g.width, 0.01f)
            fontWeight[g.font] = (fontWeight[g.font] ?: 0f) + wgt
            colorWeight[g.color] = (colorWeight[g.color] ?: 0f) + wgt
            descent = min(descent, g.desc)
        }
        val font = fontWeight.maxByOrNull { it.value }?.key ?: first.glyphs[0].font
        val color = colorWeight.maxByOrNull { it.value }?.key ?: 0
        val sizes = lines.map { it.size }.sorted()
        val fontSize = sizes[sizes.size / 2]
        if (descent == 0f) descent = -0.22f * fontSize

        val leading = if (lines.size >= 2) {
            val gaps = ArrayList<Float>()
            for (i in 1 until lines.size) gaps.add(lines[i].v - lines[i - 1].v)
            gaps.sort()
            gaps[gaps.size / 2]
        } else {
            leadingOfThePage(p, fontSize) ?: (1.2f * fontSize)
        }

        // Everything else on the page that is written in the same direction.
        val others = pt.layout.lines.filter { it.bucket == p.bucket && it.paragraph != p.index && it.words.isNotEmpty() }
        val sameDirection = pt.layout.lines.filter { it.bucket == p.bucket && it.words.isNotEmpty() }
        val pageLeft = sameDirection.minOf { it.u0 }
        val pageRight = sameDirection.maxOf { it.u1 }

        val paraLeft = p.left
        val paraRight = p.right
        val paraTop = p.top
        val paraBottom = p.bottom

        val alignment = detectAlignment(p, pageLeft, pageRight, fontSize, sameDirection.size)

        // Nearest text to the right on the same rows limits how far a line may grow.
        var obstacleRight = Float.MAX_VALUE
        for (o in others) {
            val vOverlap = min(o.bottom, paraBottom) - max(o.top, paraTop)
            if (vOverlap > 0.2f * min(o.size, fontSize) && o.u0 >= paraRight - 0.1f * fontSize) {
                obstacleRight = min(obstacleRight, o.u0)
            }
        }
        var obstacleLeft = -Float.MAX_VALUE
        for (o in others) {
            val vOverlap = min(o.bottom, paraBottom) - max(o.top, paraTop)
            if (vOverlap > 0.2f * min(o.size, fontSize) && o.u1 <= paraLeft + 0.1f * fontSize) {
                obstacleLeft = max(obstacleLeft, o.u1)
            }
        }
        // More than the gap at which two pieces of text on one line are read as one (see
        // LayoutAnalyzer.joins): the new text must not grow into the cell beside it.
        val gapKeep = 0.85f * fontSize

        // What is on the page besides text takes up room as well: what is drawn there (lines,
        // shapes, pictures) and what lies on it as a piece of the document (the field of a
        // form, a stamp). It is looked at where the paragraph's lines run straight along the
        // page or down it. Seen from the paragraph, u runs along its lines and v down them.
        val square = squareOf(frame)
        val lying: List<FloatArray> = if (square == null) emptyList() else try {
            AnnotationFlow.boxes(page, pt.geom, contentOnly = true)
        } catch (_: Exception) {
            emptyList()
        }
        val box = FloatArray(4)

        // What stands beside the line limits it: the lines down a table, the frame or panel
        // the paragraph stands in, a picture, a field. Inside a frame the text keeps as much
        // distance from the far side as it has from the near one.
        var wallRight = Float.MAX_VALUE
        var wallLeft = -Float.MAX_VALUE
        if (lines.size == 1 && square != null) {
            val least = 0.3f * fontSize
            fun beside(path: Boolean) {
                // only what stands beside the line for most of its height: not an underline, not a rule between rows
                if (min(box[3], paraBottom) - max(box[1], paraTop) <= max(least, 0.6f * (paraBottom - paraTop))) return
                val keep = if (path) 0f else 0.6f * fontSize
                when {
                    box[0] <= paraLeft - 0.5f && box[2] >= paraRight + 0.5f -> if (path) {
                        // around the text or behind it
                        wallLeft = max(wallLeft, box[0])
                        wallRight = min(wallRight, box[2])
                    }
                    box[0] >= paraRight - 0.1f * fontSize -> wallRight = min(wallRight, box[0] - keep)
                    box[2] <= paraLeft + 0.1f * fontSize -> wallLeft = max(wallLeft, box[2] + keep)
                }
            }
            for (g in pt.graphics) {
                seenFrom(square, g.left, g.top, g.right, g.bottom, box)
                beside(g.kind == Graphic.PATH)
            }
            for (b in lying) {
                seenFrom(square, b[0], b[1], b[2], b[3], box)
                beside(false)
            }
        }
        val usual = 0.35f * fontSize
        val padLeft = if (wallLeft > -Float.MAX_VALUE && paraLeft - wallLeft <= 2f * fontSize) max(paraLeft - wallLeft, 0.2f * fontSize) else -1f
        val padRight = if (wallRight < Float.MAX_VALUE && wallRight - paraRight <= 2f * fontSize) max(wallRight - paraRight, 0.2f * fontSize) else -1f
        // how far the text may go towards a wall: as near as it is to the wall on its other side, where it is near one
        val roomRightTo = if (wallRight < Float.MAX_VALUE) wallRight - (if (padLeft >= 0f) padLeft else usual) else Float.MAX_VALUE
        val roomLeftFrom = if (wallLeft > -Float.MAX_VALUE) wallLeft + (if (padRight >= 0f) padRight else usual) else -Float.MAX_VALUE

        var right = paraRight
        var leftLimit = paraLeft
        var centre = (paraLeft + paraRight) / 2f
        var halfWidth = (paraRight - paraLeft) / 2f
        when (alignment) {
            Alignment.LEFT, Alignment.JUSTIFIED -> {
                // A multi-line paragraph shows its own wrap width. A single line does not, so let
                // it run as far as the text column goes.
                if (lines.size == 1) right = max(paraRight, min(min(pageRight, obstacleRight - gapKeep), roomRightTo))
            }
            Alignment.RIGHT -> {
                leftLimit = if (lines.size == 1) min(paraLeft, max(max(pageLeft, obstacleLeft + gapKeep), roomLeftFrom)) else paraLeft
            }
            Alignment.CENTER -> {
                centre = if (lines.size == 1) first.centre else lines.map { it.centre }.sorted()[lines.size / 2]
                val roomRight = min(min(pageRight, obstacleRight - gapKeep), if (wallRight < Float.MAX_VALUE) wallRight - usual else Float.MAX_VALUE) - centre
                val roomLeft = centre - max(max(pageLeft, obstacleLeft + gapKeep), if (wallLeft > -Float.MAX_VALUE) wallLeft + usual else -Float.MAX_VALUE)
                halfWidth = max(halfWidth, min(roomLeft, roomRight))
            }
        }

        val bodyLeft = if (lines.size >= 2) lines.subList(1, lines.size).minOf { it.u0 } else first.u0
        val firstLeft = first.u0

        // Room below: the next text underneath, what is drawn or lies underneath, or the
        // bottom page margin.
        val corners = arrayOf(
            floatArrayOf(0f, 0f),
            floatArrayOf(pt.geom.displayWidth.toFloat(), 0f),
            floatArrayOf(0f, pt.geom.displayHeight.toFloat()),
            floatArrayOf(pt.geom.displayWidth.toFloat(), pt.geom.displayHeight.toFloat()),
        )
        var bottomLimit = corners.maxOf { frame.v(it[0], it[1]) } - PAGE_MARGIN
        val spanLeft = min(paraLeft, leftLimit)
        val spanRight = max(paraRight, right)
        for (o in others) {
            if (o.top < paraBottom - 0.3f * fontSize) continue
            val uOverlap = min(o.u1, spanRight) - max(o.u0, spanLeft)
            if (uOverlap > 0f) bottomLimit = min(bottomLimit, o.top - 0.15f * fontSize)
        }
        if (square != null) {
            val last = lines[lines.size - 1]
            // What begins here or lower is below the paragraph (as in FlowPlanner: the underline
            // of the last line is not, the rule under a row of a table is) …
            val from = last.v + BELOW * last.size
            // … and what begins lower than this begins within the last line.
            val within = last.top + BELOW * last.size
            val clear = CLEAR * fontSize
            /** What is in [box] – drawn as [g], or lying on the page when that is null – may end the room. */
            fun under(g: Graphic?) {
                // above the end of the paragraph, or its own: an underline, a line struck through it
                if (box[3] <= from + 0.5f) return
                if (min(box[2], spanRight) - max(box[0], spanLeft) <= OVERLAP) return
                if (box[1] >= within) {
                    // Below. (Or it begins within the last line and goes on below it: then
                    // there is no room, and nothing can be put between the two.)
                    bottomLimit = min(bottomLimit, box[1] - clear)
                    return
                }
                // It reaches from above the last line to below it. Around the paragraph or
                // behind it – a frame, a panel, the grid of a table, a picture the text stands
                // on – it ends the room where it has its lower side. Behind a part of the
                // paragraph only, it is a mark on some of its words: it says nothing.
                if (box[1] > paraTop + BELOW * fontSize || box[0] > paraLeft + clear || box[2] < paraRight - clear) return
                val lower = if (g == null) box[3] else lowerSide(square, g, from, spanLeft, spanRight, box[3])
                if (lower < Float.MAX_VALUE) bottomLimit = min(bottomLimit, lower - clear)
            }
            for (g in pt.graphics) {
                seenFrom(square, g.left, g.top, g.right, g.bottom, box)
                under(g)
            }
            for (b in lying) {
                seenFrom(square, b[0], b[1], b[2], b[3], box)
                under(null)
            }
        }
        // Never less room than the paragraph already occupies.
        bottomLimit = max(bottomLimit, paraBottom)

        return Plan(
            frame = frame,
            style = FontBook.styleFor(font),
            color = color,
            fontSize = fontSize,
            leading = leading,
            alignment = alignment,
            firstLeft = firstLeft,
            bodyLeft = bodyLeft,
            right = right,
            centre = centre,
            halfWidth = halfWidth,
            leftLimit = leftLimit,
            firstBaseline = first.v,
            bottomLimit = bottomLimit,
            descent = descent,
        )
    }

    /**
     * The frame of text that runs straight along the page or down it, without the little it
     * may lean by. Null for text at an angle: what is drawn at right angles to the page is
     * not at right angles to it, and is not looked at.
     */
    private fun squareOf(frame: Frame): Frame? = when {
        abs(frame.dirY) < LEAN -> Frame(if (frame.dirX > 0f) 1f else -1f, 0f)
        abs(frame.dirX) < LEAN -> Frame(0f, if (frame.dirY > 0f) 1f else -1f)
        else -> null
    }

    /** A box of the page (display space) as the paragraph sees it: from u, v to u, v. */
    private fun seenFrom(square: Frame, left: Float, top: Float, right: Float, bottom: Float, out: FloatArray) {
        val u1 = square.u(left, top)
        val v1 = square.v(left, top)
        val u2 = square.u(right, bottom)
        val v2 = square.v(right, bottom)
        out[0] = min(u1, u2); out[1] = min(v1, v2)
        out[2] = max(u1, u2); out[3] = max(v1, v2)
    }

    /**
     * Where something the paragraph stands in or on ends the room below it.
     *
     * A path does where it has its first side along the lines, under the paragraph: the
     * lower side of a frame or panel, the next rule of a table whose grid is one path. A
     * path without such a side does at its lowest point if it is bent anywhere (an oval, a
     * balloon) – and nowhere if it is all straight lines down the page, which end no room.
     * A picture, a shading, and a path of which the sides are not known, do at their lower
     * edge.
     *
     * @param from where "under the paragraph" begins
     * @param left the span the paragraph may take up, from here …
     * @param right … to here
     * @param lowest the lower edge of [g], seen from the paragraph
     * @return [Float.MAX_VALUE] when it ends no room
     */
    private fun lowerSide(square: Frame, g: Graphic, from: Float, left: Float, right: Float, lowest: Float): Float {
        if (g.kind != Graphic.PATH) return lowest
        val sides = g.sides ?: return lowest
        var lower = Float.MAX_VALUE
        var i = 0
        while (i < sides.size) {
            val u1 = square.u(sides[i], sides[i + 1])
            val v1 = square.v(sides[i], sides[i + 1])
            val u2 = square.u(sides[i + 2], sides[i + 3])
            val v2 = square.v(sides[i + 2], sides[i + 3])
            i += 4
            if (abs(v1 - v2) > ALONG) continue // it runs down the lines
            val v = min(v1, v2) - g.stroke
            if (v < from) continue
            if (min(max(u1, u2), right) - max(min(u1, u2), left) <= OVERLAP) continue
            lower = min(lower, v)
        }
        if (lower == Float.MAX_VALUE && g.slanted != null) lower = lowest
        return lower
    }

    /**
     * A single line does not show how far apart its lines would be set. The rest of the page
     * does: the distance that other paragraphs of the same size keep is the one a second line
     * of this paragraph would have had. A paragraph close by says more than one far away – a
     * cell of a table is set like the cell beside it, whatever the text under the table does –
     * so the nearest one is asked first, and what is usual on the page otherwise. Null when
     * the page has no such paragraph.
     */
    private fun leadingOfThePage(p: TextParagraph, size: Float): Float? {
        val all = ArrayList<Float>()
        var nearest = Float.NaN
        var nearestDistance = NEARBY * size
        for (q in pt.layout.paragraphs) {
            if (q === p || q.bucket != p.bucket) continue
            val gaps = ArrayList<Float>()
            for (i in 1 until q.lines.size) {
                val a = q.lines[i - 1]
                val b = q.lines[i]
                if (abs(a.size - size) > 0.03f * size || abs(b.size - size) > 0.03f * size) continue
                gaps.add(b.v - a.v)
            }
            if (gaps.isEmpty()) continue
            all.addAll(gaps)
            gaps.sort()
            val own = gaps[gaps.size / 2]
            if (own < 0.9f * size || own > 2.5f * size) continue
            // how far away it is: down or up the page first, sideways for what is level
            val distance = max(0f, max(q.top - p.bottom, p.top - q.bottom)) + 0.01f * max(0f, max(q.left - p.right, p.left - q.right))
            if (distance < nearestDistance) {
                nearestDistance = distance
                nearest = own
            }
        }
        if (!nearest.isNaN()) return nearest
        if (all.isEmpty()) return null
        all.sort()
        val usual = all[all.size / 2]
        return if (usual >= 0.9f * size && usual <= 2.5f * size) usual else null
    }

    private fun detectAlignment(
        p: TextParagraph, pageLeft: Float, pageRight: Float, size: Float, linesOnPage: Int,
    ): Alignment {
        val lines = p.lines
        val n = lines.size
        if (n == 1) {
            val line = lines[0]
            if (linesOnPage < 4) return Alignment.LEFT
            val pageWidth = pageRight - pageLeft
            val fromLeft = line.u0 - pageLeft
            val fromRight = pageRight - line.u1
            if (fromLeft > 2f * size && fromRight > 2f * size && abs(fromLeft - fromRight) <= 1.5f * size) {
                return Alignment.CENTER
            }
            if (fromRight <= 0.5f * size && fromLeft > 0.25f * pageWidth) return Alignment.RIGHT
            return Alignment.LEFT
        }
        fun spread(values: List<Float>): Float = if (values.isEmpty()) 0f else values.max() - values.min()
        val tol = 0.4f * size
        val bodyLefts = lines.subList(1, n).map { it.u0 }
        val leftAligned = spread(bodyLefts) <= tol
        if (leftAligned) {
            if (n >= 3 && spread(lines.subList(0, n - 1).map { it.u1 }) <= tol) return Alignment.JUSTIFIED
            return Alignment.LEFT
        }
        if (spread(lines.map { it.u1 }) <= tol) return Alignment.RIGHT
        if (spread(lines.map { it.centre }) <= 1.2f * tol) return Alignment.CENTER
        return Alignment.LEFT
    }

    // ---------------------------------------------------------------------------------------------
    // Applying
    // ---------------------------------------------------------------------------------------------

    private val removals = HashMap<Int, HashMap<Int, HashMap<Int, Float>>>()
    private val needsRewrite = HashSet<Int>()
    private val childByParentOp = HashMap<Long, Int>()

    private fun key(ctx: Int, op: Int): Long = (ctx.toLong() shl 32) or (op.toLong() and 0xFFFFFFFFL)

    /**
     * Applies the edit to the in-memory document. Throws without having changed anything only
     * for unsupported characters; any later failure leaves the document half modified and the
     * caller must discard it (the session reloads from the last saved file).
     */
    fun replace(p: TextParagraph, rawText: String): Outcome {
        val plan = plan(p)
        val text = TextLayout.sanitize(rawText).trim('\n', ' ')
        val missing = fonts.unsupported(plan.style, text)
        if (missing.isNotEmpty()) {
            throw PdfEditException(
                PdfEditException.Reason.UNSUPPORTED_CHARACTERS,
                "The built-in fonts cannot draw: $missing",
            )
        }

        // 1. Which glyphs go.
        for (line in p.lines) for (g in line.glyphs) {
            removals.getOrPut(g.ctx) { HashMap() }.getOrPut(g.op) { HashMap() }[g.ord] = g.tjAdjust
        }
        for (c in pt.contexts) if (c.parent >= 0) childByParentOp[key(c.parent, c.parentOp)] = c.id
        for (ctxId in removals.keys) {
            var c = ctxId
            while (c >= 0 && needsRewrite.add(c)) c = pt.contexts[c].parent
        }
        needsRewrite.add(0)

        // 2. Rewrite the page stream (and, through it, any nested forms).
        val pageResources = ResourceEditor(page.resources?.cosObject)
        val state = TokenState()
        val out = ContentTokens.dropEmptyBlocks(rewriteTokens(0, ContentTokens.parse(page), pageResources, state))
        val originalOperatorCount = out.count { it is Operator }

        // 3. Close whatever the original content left open, so the new text starts clean.
        repeat(state.depth) { out.add(op("Q")) }
        if (state.inText) out.add(op("ET"))

        // 4. Typeset the new text.
        val typeset = if (text.isEmpty()) null else typeset(plan, text, pageResources, out)

        // 5. Drop what earlier edits added to the page's resources and nothing refers to any more.
        ContentTokens.pruneOwn(pageResources, out)

        // 6. Install the new content and resources.
        page.cosObject.setItem(COSName.CONTENTS, ContentTokens.stream(doc, out))
        if (pageResources.modified) page.setResources(PDResources(pageResources.dict))

        return Outcome(
            fontScale = typeset?.scale ?: 1f,
            overflowed = typeset?.overflowed ?: false,
            lineCount = typeset?.lines?.size ?: 0,
            originalOperatorCount = originalOperatorCount,
            plan = plan,
            text = text,
            lines = typeset?.lines ?: emptyList(),
            size = plan.fontSize * (typeset?.scale ?: 1f),
            leading = plan.leading * (typeset?.scale ?: 1f),
            measure = typeset?.measure ?: { 0f },
        )
    }

    private class TokenState {
        var depth = 0
        var inText = false
        var operatorCount = 0
    }

    private fun op(name: String): Operator = ContentTokens.op(name)

    private fun rewriteTokens(
        ctxId: Int, tokens: List<Any>, resources: ResourceEditor, state: TokenState?,
    ): ArrayList<Any> {
        val ctx = pt.contexts[ctxId]
        val out = ArrayList<Any>(tokens.size + 64)
        var opIndex = -1
        var operandStart = 0
        val ctxRemovals = removals[ctxId]

        for (tok in tokens) {
            if (tok !is Operator) {
                out.add(tok)
                continue
            }
            opIndex++
            val name = tok.name
            if (state != null) {
                when (name) {
                    "q" -> state.depth++
                    "Q" -> if (state.depth > 0) state.depth--
                    "BT" -> state.inText = true
                    "ET" -> state.inText = false
                }
            }

            val remove = ctxRemovals?.get(opIndex)
            val child = if (name == "Do") childByParentOp[key(ctxId, opIndex)] else null
            if (remove != null && (name == "Tj" || name == "TJ" || name == "'" || name == "\"")) {
                val operands = ArrayList<Any>(out.subList(operandStart, out.size))
                while (out.size > operandStart) out.removeAt(out.size - 1)
                val font = ctx.fontByOp[opIndex]
                    ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Lost track of a text operator")
                out.addAll(ContentTokens.rewriteTextOperator(name, operands, remove, font, tok))
            } else if (child != null && child in needsRewrite) {
                val newForm = rewriteForm(child)
                val newName = resources.add(COSName.XOBJECT, XOBJECT_PREFIX, newForm)
                // The operand of Do is the name just before the operator.
                if (out.size > operandStart) out[operandStart] = newName
                out.add(tok)
            } else {
                out.add(tok)
            }
            operandStart = out.size
        }
        state?.operatorCount = opIndex + 1
        return out
    }

    /** Builds a private copy of a form XObject with the paragraph's glyphs removed. */
    private fun rewriteForm(ctxId: Int): COSStream {
        val ctx = pt.contexts[ctxId]
        val old = ctx.stream ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Form stream missing")
        val resources = ResourceEditor(ctx.resources?.cosObject)
        val tokens = rewriteTokens(ctxId, ContentTokens.parse(old), resources, null)
        val copy = ContentTokens.copyForm(doc, old, tokens)
        if (resources.modified) copy.setItem(COSName.RESOURCES, resources.dict)
        return copy
    }

    // ---------------------------------------------------------------------------------------------
    // Typesetting the replacement text
    // ---------------------------------------------------------------------------------------------

    private class Typeset(val scale: Float, val overflowed: Boolean, val lines: List<TextLayout.Line>, val measure: (Int) -> Float)

    private fun typeset(plan: Plan, text: String, resources: ResourceEditor, out: ArrayList<Any>): Typeset {
        val setter = TextSetter(doc, fonts, plan.style)

        // Find the largest size (down to MIN_SCALE) at which the text fits the room available.
        var scale = 1f
        var lines: List<TextLayout.Line>
        var overflowed = false
        while (true) {
            val size = plan.fontSize * scale
            lines = setter.wrap(plan, text, size)
            val lastBaseline = plan.firstBaseline + (lines.size - 1) * plan.leading * scale
            val bottom = lastBaseline - plan.descent * scale
            if (bottom <= plan.bottomLimit + 0.5f) break
            if (scale <= MIN_SCALE + 1e-3f) {
                overflowed = true
                break
            }
            scale = max(MIN_SCALE, scale - 0.05f)
        }
        val size = plan.fontSize * scale
        val leading = plan.leading * scale

        // Graphics state: back to default user space, default transparency, then the text.
        val preamble = ArrayList<Any>()
        val base = pt.endState.baseCtm
        if (!base.isIdentity()) {
            val inv = base.inverse()
            for (v in doubleArrayOf(inv.a, inv.b, inv.c, inv.d, inv.e, inv.f)) preamble.add(COSFloat(v.toFloat()))
            preamble.add(op("cm"))
        }
        if (pt.endState.needsGraphicsStateReset) {
            val gs = COSDictionary()
            gs.setItem(COSName.TYPE, COSName.EXT_G_STATE)
            gs.setItem(COSName.getPDFName("ca"), COSFloat(1f))
            gs.setItem(COSName.getPDFName("CA"), COSFloat(1f))
            gs.setItem(COSName.getPDFName("BM"), COSName.getPDFName("Normal"))
            gs.setItem(COSName.getPDFName("SMask"), COSName.getPDFName("None"))
            gs.isDirect = true
            preamble.add(resources.add(COSName.EXT_G_STATE, GSTATE_PREFIX, gs))
            preamble.add(op("gs"))
        }
        setter.write(out, resources, pt.geom, plan, lines, 0, lines.size, size, { plan.firstBaseline + it * leading }, preamble)
        // Build the subset font programs now that every character is known.
        setter.finish()
        return Typeset(scale, overflowed, lines, setter.measure)
    }

    companion object {
        /** How far from a single line, in its sizes, a paragraph may stand to be asked how lines are spaced. */
        private const val NEARBY = 5f

        /** Text whose direction is off a right angle by less than this (the sine of it) runs straight along the page or down it. */
        private const val LEAN = 0.002f

        /**
         * How far below the baseline of the last line, in its size, something that is drawn
         * has to begin to be below the paragraph: where its descenders end. The same measure
         * as in [FlowPlanner], so that both ways of editing agree on what is below.
         */
        private const val BELOW = 0.25f

        /** The distance, in sizes of the type, that the paragraph keeps from a rule or picture below it. */
        private const val CLEAR = 0.25f

        /** Things overlap sideways when they share more than this, in points. */
        private const val OVERLAP = 1f

        /** A side of a path runs along the lines when its ends are no further apart than this across them, in points. */
        private const val ALONG = 0.05f

        const val FONT_PREFIX = "LSPF"
        const val XOBJECT_PREFIX = "LSPX"
        const val GSTATE_PREFIX = "LSPG"

        /** Smallest factor the font may be scaled by to make longer text fit. */
        const val MIN_SCALE = 0.6f

        /** Largest extra gap per word space when justifying, in em. */
        const val MAX_JUSTIFY_STRETCH = 0.6f

        /** Distance kept from the bottom page edge when a paragraph grows, in points. */
        const val PAGE_MARGIN = 24f
    }
}
