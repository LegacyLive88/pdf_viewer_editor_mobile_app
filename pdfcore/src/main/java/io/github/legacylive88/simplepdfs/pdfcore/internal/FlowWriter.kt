package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import kotlin.math.abs

/**
 * The content of a page while it is being put together anew: its tokens and the resources
 * they name. Whatever is added goes behind what is there, into the state a page starts with.
 */
internal class PageContent(
    private val doc: PDDocument,
    @JvmField val page: PDPage,
    @JvmField val tokens: ArrayList<Any>,
    @JvmField val resources: ResourceEditor,
) {
    /**
     * Adds a block that draws [form] moved by ([tx], [ty]), in the page's own coordinates.
     *
     * @param origin where the content of the form is from (see [FlowBlock.origin])
     */
    fun addFlow(form: COSStream, tx: Float, ty: Float, origin: Int = 0) {
        val name = resources.nameOf(COSName.XOBJECT, form)
            ?: resources.add(COSName.XOBJECT, ParagraphEditor.XOBJECT_PREFIX, form)
        tokens.addAll(ContentTokens.flowBlock(name, tx, ty, origin))
    }

    /** Makes this the content of the page. The page's dictionary is changed and has to be saved. */
    fun install() {
        val cleaned = ContentTokens.dropEmptyBlocks(tokens)
        ContentTokens.pruneOwn(resources, cleaned)
        page.cosObject.setItem(COSName.CONTENTS, ContentTokens.stream(doc, cleaned))
        if (resources.modified) page.setResources(PDResources(resources.dict))
        // Whatever the content was, it must now end in the state a page starts with: the
        // next thing that is added relies on it.
        if (!ContentEnd.of(page).clean) {
            throw PdfEditException(PdfEditException.Reason.FAILED, "The content of the page could not be closed")
        }
    }

    companion object {
        /** The content of a page that has none yet. */
        fun blank(doc: PDDocument, page: PDPage) = PageContent(doc, page, ArrayList(), ResourceEditor(page.resources?.cosObject))
    }
}

/**
 * Writes the content of a page anew with parts of it moved: down or up the page, or to
 * another page.
 *
 * ## How content is moved
 * A PDF page is a program: operators that set colours, fonts and coordinate systems, and
 * operators that draw with them. What a drawing operator does depends on everything that ran
 * before it, so a piece of content cannot simply be cut out and put down elsewhere.
 *
 * What can be done is to run the *whole* program a second time, moved as a whole, and to let
 * each run draw only its share. So for every group of things that go to the same place the
 * page's content is copied into a form XObject – a piece of content that can be drawn like a
 * picture – in which everything else is switched off, and the form is drawn moved by the
 * distance wanted:
 * ```
 * /LSPFlow BMC q 1 0 0 1 tx ty cm /LSPX4 Do Q EMC
 * ```
 * In the page's own content the things that moved are switched off in turn. Every operator
 * that sets something up stays in all copies, in its order; so each thing is drawn in exactly
 * the state it was drawn in before – same font, same colour, same clipping, same place in
 * the pile of things drawn over one another within its group.
 *
 * *Switching off* is: for text, replacing the glyphs by the pen movement they made (as when
 * a paragraph is edited); for a line or shape, leaving out its path, or painting it with the
 * operator that paints nothing where the path is also a clipping path; for a picture, a
 * shading or a form, leaving out the operator that draws it. A form of which only a part is
 * wanted is copied and treated the same way.
 *
 * ## Reading order
 * Text is read in the order it is written in. Moved text is written elsewhere than it was –
 * behind the content it was taken out of – but because all copies keep the operators that
 * set things up, the number of those that precede a letter is the same in every copy. That
 * count is how [GlyphExtractor] puts moved text back where it was in the order of reading
 * ([Glyph.rank]). For it to hold, nothing here may add or drop an operator that counts
 * ([GlyphExtractor.ticksOf]); an operator that draws a picture or a form, which does count,
 * therefore leaves a point behind when it is taken out ([leaveOut]).
 *
 * ## Layers
 * A block as above is a *layer*: on a later edit, what it draws is known by the form it
 * comes from and can be moved again – by changing the distance when all of it moves, by
 * copying the form in two when only a part does. A moved block is never drawn inside
 * another, however often a page is edited.
 *
 * The page's content is thereby a row of elements: stretches of content of its own and
 * blocks, in the order they are drawn. Each element is treated by itself and what it gives –
 * the part that stays, then the parts that move – is written where the element was. So what
 * was drawn over what stays so, between elements as within them.
 *
 * ## Lines that grow
 * A straight line or box across the place where the page is pulled apart – the lines down a
 * table, the frame around a text – can be made longer instead of moved ([stretch]): every
 * point of its path below that place is moved, the others stay.
 */
internal class FlowWriter(private val doc: PDDocument, private val page: PDPage, private val pt: PageText) {

    /** Where something goes: to the page [page] of the document, moved by ([dx], [dy]) in display space. */
    class Move(@JvmField val page: Int, @JvmField val dx: Float, @JvmField val dy: Float)

    /**
     * Content that goes to another page: [form] draws it where it was on this page when it is
     * drawn moved by ([tx], [ty]) in this page's coordinates; [move] says where it is to go.
     */
    class Piece(
        @JvmField val form: COSStream, @JvmField val move: Move, @JvmField val tx: Float, @JvmField val ty: Float,
        /** Where its content is from, on this page (see [FlowBlock.origin]). */
        @JvmField val origin: Int = 0,
    )

    class Result(@JvmField val content: PageContent, @JvmField val exports: List<Piece>)

    // What happens to each glyph and graphic, by its place in the order of the content:
    // STAY, GONE, or the number of a move.
    private val destOf = IntArray(pt.glyphs.size + pt.graphics.size)
    private val moves = ArrayList<Move>()
    private val warps = HashMap<Long, Warp>()

    /** The number under which things are sent to page [pageIndex], moved by ([dx], [dy]) in display space. */
    fun destination(pageIndex: Int, dx: Float, dy: Float): Int {
        for ((i, m) in moves.withIndex()) if (m.page == pageIndex && m.dx == dx && m.dy == dy) return i + 1
        moves.add(Move(pageIndex, dx, dy))
        return moves.size
    }

    /** Takes [g] off the page. */
    fun delete(g: Glyph) {
        destOf[g.streamIndex] = GONE
    }

    fun send(g: Glyph, destination: Int) {
        destOf[g.streamIndex] = destination
    }

    fun send(g: Graphic, destination: Int) {
        destOf[g.streamIndex] = destination
    }

    /** Makes the path [g] longer (or shorter): its points below [cut] (display space) move down by [shift]. */
    fun stretch(g: Graphic, cut: Float, shift: Float) {
        val toDisplay = g.toDisplay ?: return
        warps[key(g.ctx, g.firstOp)] = Warp(toDisplay, cut, shift)
        warped.add(g)
    }

    private val warped = ArrayList<Graphic>()

    // ---------------------------------------------------------------------------------------------
    // Writing
    // ---------------------------------------------------------------------------------------------

    /** A stretch of the page's own content, or a block of moved content. */
    private class Element(
        @JvmField val block: FlowBlock?,
        /** Its tokens in the page's content: [from] until [to]. */
        @JvmField val from: Int, @JvmField val to: Int,
        /** The operators it holds, first and last. */
        @JvmField val firstOp: Int, @JvmField val lastOp: Int,
    ) {
        /** Where its things go, in the order they are first met. */
        @JvmField val dests = LinkedHashSet<Int>()
        @JvmField var warped = false
    }

    private class Pass(
        /** The things that are drawn: those that go there. */
        @JvmField val dest: Int,
        /** The part that stays where it is: what draws nothing that can be seen stays with it. */
        @JvmField val base: Boolean,
    )

    private val glyphsByOp = HashMap<Long, ArrayList<Glyph>>()
    private val graphicByOp = HashMap<Long, Graphic>()
    private val childByParentOp = HashMap<Long, Int>()
    private val totals = IntArray(pt.contexts.size)
    private val warpedIn = IntArray(pt.contexts.size)
    private val counts = HashMap<Long, Int>()

    private fun key(ctx: Int, op: Int): Long = (ctx.toLong() shl 32) or (op.toLong() and 0xFFFFFFFFL)

    private fun op(name: String): Operator = ContentTokens.op(name)

    /**
     * Writes the page's content with everything where it was sent.
     *
     * The page itself is not changed: the result is [PageContent] to add to (the new text of
     * the paragraph, what comes in from another page) and then to install.
     *
     * @throws FlowRefused when the content is laid out in a way this cannot work with
     */
    fun write(): Result {
        val tokens = ContentTokens.parse(page)
        val opAt = ArrayList<Int>()
        for ((i, tok) in tokens.withIndex()) if (tok is Operator) opAt.add(i)

        // 1. The elements of the content, in order.
        val elements = ArrayList<Element>()
        val elementOfLayer = HashMap<Int, Int>()
        var cursorToken = 0
        var cursorOp = 0
        for (b in pt.flows.sortedBy { it.markOp }) {
            val known = b.markOp >= cursorOp && b.endOp < opAt.size &&
                (tokens[opAt[b.markOp]] as Operator).name == "BMC" && (tokens[opAt[b.endOp]] as Operator).name == "EMC" &&
                pt.contexts.getOrNull(b.ctx)?.stream != null
            if (!known) throw FlowRefused(FlowRefusal.IMMOVABLE, "the content of the page is not as it was read")
            val start = if (b.markOp == 0) 0 else opAt[b.markOp - 1] + 1
            val end = opAt[b.endOp] + 1
            if (start > cursorToken) elements.add(Element(null, cursorToken, start, cursorOp, b.markOp - 1))
            elementOfLayer[b.ctx] = elements.size
            elements.add(Element(b, start, end, b.markOp, b.endOp))
            cursorToken = end
            cursorOp = b.endOp + 1
        }
        if (cursorToken < tokens.size || elements.isEmpty()) {
            elements.add(Element(null, cursorToken, tokens.size, cursorOp, opAt.size - 1))
        }

        // 2. What each element and each form holds.
        for (c in pt.contexts) if (c.parent >= 0) childByParentOp[key(c.parent, c.parentOp)] = c.id
        fun elementOf(ctx: Int, opIndex: Int): Element {
            val layer = pt.contexts[ctx].layer
            if (layer != 0) {
                return elements[elementOfLayer[layer] ?: throw FlowRefused(FlowRefusal.IMMOVABLE, "content of an unknown layer")]
            }
            var top = opIndex
            var id = ctx
            while (id != 0) {
                val c = pt.contexts[id]
                top = c.parentOp
                id = c.parent
            }
            for (e in elements) if (e.block == null && top >= e.firstOp && top <= e.lastOp) return e
            throw FlowRefused(FlowRefusal.IMMOVABLE, "content outside the page's content")
        }

        fun count(ctx: Int, dest: Int) {
            var c = ctx
            while (c > 0) {
                totals[c]++
                val k = key(c, dest)
                counts[k] = (counts[k] ?: 0) + 1
                c = pt.contexts[c].parent
            }
        }
        for (g in pt.glyphs) {
            glyphsByOp.getOrPut(key(g.ctx, g.op)) { ArrayList() }.add(g)
            val dest = destOf[g.streamIndex]
            count(g.ctx, dest)
            elementOf(g.ctx, g.op).dests.add(dest)
        }
        for (g in pt.graphics) {
            graphicByOp[key(g.ctx, g.op)] = g
            val dest = destOf[g.streamIndex]
            count(g.ctx, dest)
            elementOf(g.ctx, g.op).dests.add(dest)
        }
        for (g in warped) {
            // only what stays can be made longer
            if (destOf[g.streamIndex] != STAY) {
                warps.remove(key(g.ctx, g.firstOp))
                continue
            }
            var c = g.ctx
            while (c > 0) {
                warpedIn[c]++
                c = pt.contexts[c].parent
            }
            elementOf(g.ctx, g.op).warped = true
        }

        // 3. Element by element: what stays, then what moves.
        val resources = ResourceEditor(page.resources?.cosObject)
        val content = PageContent(doc, page, ArrayList(tokens.size + 64), resources)
        val exports = ArrayList<Piece>()
        val d2u = pt.geom.displayToUser
        fun place(piece: Piece) {
            val m = piece.move
            if (m.page != pt.pageIndex) {
                exports.add(piece)
                return
            }
            content.addFlow(
                piece.form,
                piece.tx + d2u.vx(m.dx.toDouble(), m.dy.toDouble()).toFloat(),
                piece.ty + d2u.vy(m.dx.toDouble(), m.dy.toDouble()).toFloat(),
                piece.origin,
            )
        }
        // A form that has no resources of its own draws with those of the page: a copy of the
        // page's content that holds such a form has to bring all of them along.
        val borrows = pt.contexts.any { it.stream != null && it.stream.getItem(COSName.RESOURCES) == null }
        for (e in elements) {
            val block = e.block
            if (block == null) {
                val slice = tokens.subList(e.from, e.to)
                val end = ContentEnd.of(slice)
                content.tokens.addAll(closed(rewrite(0, slice, e.firstOp, Pass(STAY, true), resources), end))
                for (d in e.dests) {
                    if (d <= 0) continue
                    val scratch = ResourceEditor(resources.dict)
                    val body = ContentTokens.dropEmptyBlocks(closed(rewrite(0, slice, e.firstOp, Pass(d, false), scratch), end))
                    val needed = if (borrows) scratch.dict else ContentTokens.minimalResources(body, scratch.dict)
                    place(Piece(ContentTokens.form(doc, body, needed, page.cropBox), moves[d - 1], 0f, 0f))
                }
            } else {
                val onlyStays = e.dests.all { it == STAY }
                if (onlyStays && !e.warped) {
                    content.tokens.addAll(tokens.subList(e.from, e.to))
                    continue
                }
                if (STAY in e.dests) content.addFlow(layerForm(block.ctx, Pass(STAY, true)), block.tx, block.ty, block.origin)
                val whole = e.dests.size == 1
                for (d in e.dests) {
                    if (d <= 0) continue
                    val form = if (whole) pt.contexts[block.ctx].stream!! else layerForm(block.ctx, Pass(d, false))
                    place(Piece(form, moves[d - 1], block.tx, block.ty, block.origin))
                }
            }
        }
        return Result(content, exports)
    }

    /** [body] between what closes everything the content it was made from leaves open (see [ContentAppend]). */
    private fun closed(body: List<Any>, end: ContentEnd): List<Any> {
        if (end.clean) return body
        val out = ArrayList<Any>(body.size + 8)
        repeat(end.strayRestores + 1) { out.add(op("q")) }
        out.addAll(body)
        if (end.inText) out.add(op("ET"))
        repeat(end.openMarks) { out.add(op("EMC")) }
        repeat(end.unclosedSaves + 1) { out.add(op("Q")) }
        return out
    }

    /** A copy of the form a block of moved content draws, with only what [pass] names left in it. */
    private fun layerForm(ctxId: Int, pass: Pass): COSStream {
        val old = pt.contexts[ctxId].stream ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Form stream missing")
        val scratch = ResourceEditor(old.getDictionaryObject(COSName.RESOURCES) as? COSDictionary)
        val body = ContentTokens.dropEmptyBlocks(rewrite(ctxId, ContentTokens.parse(old), 0, pass, scratch))
        val copy = ContentTokens.copyForm(doc, old, body)
        copy.setItem(COSName.RESOURCES, ContentTokens.minimalResources(body, scratch.dict))
        return copy
    }

    /** A copy of a form that is drawn from within the content, with only what [pass] names left in it. */
    private fun partOfForm(ctxId: Int, pass: Pass): COSStream {
        val ctx = pt.contexts[ctxId]
        val old = ctx.stream ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Form stream missing")
        val resources = ResourceEditor(ctx.resources?.cosObject)
        val body = ContentTokens.dropEmptyBlocks(rewrite(ctxId, ContentTokens.parse(old), 0, pass, resources))
        val copy = ContentTokens.copyForm(doc, old, body)
        if (resources.modified) copy.setItem(COSName.RESOURCES, resources.dict)
        return copy
    }

    private fun keeps(k: Long, pass: Pass): Boolean {
        // what cannot be seen was never given a place to go: it stays behind
        val g = graphicByOp[k] ?: return pass.base
        return destOf[g.streamIndex] == pass.dest
    }

    private fun truncate(out: ArrayList<Any>, size: Int) {
        while (out.size > size) out.removeAt(out.size - 1)
    }

    /**
     * Takes out the operator that draws a picture or a form, whose operands are the last
     * tokens of [out] from [size] on. A point is left in its place, so that what comes after
     * it is found at the same count in every copy (see [GlyphExtractor.ticksOf]).
     */
    private fun leaveOut(out: ArrayList<Any>, size: Int) {
        truncate(out, size)
        out.addAll(ContentTokens.gap())
    }

    /**
     * The tokens of one stream – the page's own content, or part of it, or a form – with
     * everything switched off that [pass] does not name.
     *
     * @param firstOp the number of the first operator of [tokens] within its stream
     * @param resources those of the stream; forms that are copied are added to them
     */
    private fun rewrite(ctxId: Int, tokens: List<Any>, firstOp: Int, pass: Pass, resources: ResourceEditor): ArrayList<Any> {
        val ctx = pt.contexts[ctxId]
        val out = ArrayList<Any>(tokens.size + 16)
        var opIndex = firstOp - 1
        var operandStart = 0
        // The path that is being built: where its tokens begin, whether anything but path
        // operators is among them, and whether it is (also) a clipping path.
        var pathStart = -1
        var pathPure = true
        var pathClips = false
        var warp: Warp? = null

        for (tok in tokens) {
            if (tok !is Operator) {
                out.add(tok)
                continue
            }
            opIndex++
            val name = tok.name
            val k = key(ctxId, opIndex)
            when (name) {
                "m", "l", "c", "v", "y", "re" -> {
                    if (pathStart < 0) {
                        pathStart = operandStart
                        pathPure = true
                        pathClips = false
                        warp = if (pass.dest == STAY) warps[k] else null
                    }
                    val w = warp
                    if (w == null || !w.apply(name, out, operandStart)) out.add(tok)
                }
                "h" -> out.add(tok)
                "W", "W*" -> {
                    if (pathStart >= 0) pathClips = true
                    out.add(tok)
                }
                "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n" -> {
                    if (pathStart < 0 || name == "n" || keeps(k, pass)) {
                        out.add(tok)
                    } else if (pathPure && !pathClips) {
                        // nothing depends on this path: it goes, operators and all
                        truncate(out, pathStart)
                    } else {
                        truncate(out, operandStart)
                        out.add(op("n"))
                    }
                    pathStart = -1
                    warp = null
                }
                "sh", "BI" -> {
                    if (pathStart >= 0) pathPure = false
                    if (keeps(k, pass)) out.add(tok) else truncate(out, operandStart)
                }
                "Do" -> {
                    if (pathStart >= 0) pathPure = false
                    val child = childByParentOp[k]
                    if (child == null) {
                        // a picture, or something that was not followed
                        if (keeps(k, pass)) out.add(tok) else leaveOut(out, operandStart)
                    } else {
                        val total = totals[child]
                        val kept = counts[key(child, pass.dest)] ?: 0
                        val grows = pass.dest == STAY && warpedIn[child] > 0
                        when {
                            // a form that draws nothing that can be seen stays behind, like all such things
                            total == 0 -> if (pass.base) out.add(tok) else leaveOut(out, operandStart)
                            kept == total && !grows -> out.add(tok)
                            kept == 0 && !grows -> leaveOut(out, operandStart)
                            else -> {
                                val form = partOfForm(child, pass)
                                if (out.size > operandStart) {
                                    out[out.size - 1] = resources.add(COSName.XOBJECT, ParagraphEditor.XOBJECT_PREFIX, form)
                                }
                                out.add(tok)
                            }
                        }
                    }
                }
                "Tj", "TJ", "'", "\"" -> {
                    if (pathStart >= 0) pathPure = false
                    var remove: HashMap<Int, Float>? = null
                    val shown = glyphsByOp[k]
                    if (shown != null) {
                        for (g in shown) {
                            if (destOf[g.streamIndex] == pass.dest) continue
                            val map = remove ?: HashMap<Int, Float>().also { remove = it }
                            map[g.ord] = g.tjAdjust
                        }
                    }
                    val gone = remove
                    if (gone == null) {
                        out.add(tok)
                    } else {
                        val font = ctx.fontByOp[opIndex]
                            ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Lost track of a text operator")
                        val operands = ArrayList<Any>(out.subList(operandStart, out.size))
                        truncate(out, operandStart)
                        out.addAll(ContentTokens.rewriteTextOperator(name, operands, gone, font, tok))
                    }
                }
                else -> {
                    if (pathStart >= 0) pathPure = false
                    out.add(tok)
                }
            }
            operandStart = out.size
        }
        return out
    }

    /** Moves the points of a path that lie below [cut] (display space) down by [shift]. */
    private class Warp(private val toDisplay: Affine, private val cut: Float, private val shift: Float) {
        private val back: Affine? = if (abs(toDisplay.determinant) > 1e-9) toDisplay.inverse() else null

        private fun moved(x: Double, y: Double): DoubleArray? {
            val b = back ?: return null
            val dx = toDisplay.x(x, y)
            val dy = toDisplay.y(x, y)
            if (dy <= cut) return null
            return doubleArrayOf(b.x(dx, dy + shift), b.y(dx, dy + shift))
        }

        /**
         * Rewrites the operands of one path operator, which are the last tokens of [out] from
         * [start] on, and adds the operator. Returns false, having done nothing, when no
         * point of it moves.
         */
        fun apply(name: String, out: ArrayList<Any>, start: Int): Boolean {
            val count = when (name) {
                "m", "l" -> 2
                "c" -> 6
                else -> 4
            }
            if (out.size - start != count) return false
            val v = DoubleArray(count)
            for (i in 0 until count) v[i] = (out[start + i] as? COSNumber)?.doubleValue() ?: return false
            if (name == "re") {
                // a rectangle is its four corners, joined and closed
                val xs = doubleArrayOf(v[0], v[0] + v[2], v[0] + v[2], v[0])
                val ys = doubleArrayOf(v[1], v[1], v[1] + v[3], v[1] + v[3])
                val corners = Array(4) { moved(xs[it], ys[it]) }
                if (corners.all { it == null }) return false
                while (out.size > start) out.removeAt(out.size - 1)
                for (i in 0 until 4) {
                    val c = corners[i]
                    out.add(COSFloat((c?.get(0) ?: xs[i]).toFloat()))
                    out.add(COSFloat((c?.get(1) ?: ys[i]).toFloat()))
                    out.add(ContentTokens.op(if (i == 0) "m" else "l"))
                }
                out.add(ContentTokens.op("h"))
                return true
            }
            var any = false
            var i = 0
            while (i < count) {
                val m = moved(v[i], v[i + 1])
                if (m != null) {
                    out[start + i] = COSFloat(m[0].toFloat())
                    out[start + i + 1] = COSFloat(m[1].toFloat())
                    any = true
                }
                i += 2
            }
            if (!any) return false
            out.add(ContentTokens.op(name))
            return true
        }
    }

    companion object {
        const val STAY = 0
        const val GONE = -1
    }
}
