package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.contentstream.PDFStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.DrawObject
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingColorN
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingColorSpace
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingDeviceCMYKColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingDeviceGrayColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetStrokingDeviceRGBColor
import com.tom_roush.pdfbox.contentstream.operator.state.Concatenate
import com.tom_roush.pdfbox.contentstream.operator.state.Restore
import com.tom_roush.pdfbox.contentstream.operator.state.Save
import com.tom_roush.pdfbox.contentstream.operator.state.SetGraphicsStateParameters
import com.tom_roush.pdfbox.contentstream.operator.state.SetLineWidth
import com.tom_roush.pdfbox.contentstream.operator.state.SetMatrix
import com.tom_roush.pdfbox.contentstream.operator.text.BeginText
import com.tom_roush.pdfbox.contentstream.operator.text.EndText
import com.tom_roush.pdfbox.contentstream.operator.text.MoveText
import com.tom_roush.pdfbox.contentstream.operator.text.MoveTextSetLeading
import com.tom_roush.pdfbox.contentstream.operator.text.NextLine
import com.tom_roush.pdfbox.contentstream.operator.text.SetCharSpacing
import com.tom_roush.pdfbox.contentstream.operator.text.SetFontAndSize
import com.tom_roush.pdfbox.contentstream.operator.text.SetTextHorizontalScaling
import com.tom_roush.pdfbox.contentstream.operator.text.SetTextLeading
import com.tom_roush.pdfbox.contentstream.operator.text.SetTextRenderingMode
import com.tom_roush.pdfbox.contentstream.operator.text.SetTextRise
import com.tom_roush.pdfbox.contentstream.operator.text.SetWordSpacing
import com.tom_roush.pdfbox.contentstream.operator.text.ShowText
import com.tom_roush.pdfbox.contentstream.operator.text.ShowTextAdjusted
import com.tom_roush.pdfbox.contentstream.operator.text.ShowTextLine
import com.tom_roush.pdfbox.contentstream.operator.text.ShowTextLineAndSpace
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDSimpleFont
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.font.PDType3Font
import com.tom_roush.pdfbox.pdmodel.font.encoding.GlyphList
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDTransparencyGroup
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDGraphicsState
import com.tom_roush.pdfbox.util.Matrix
import java.io.ByteArrayInputStream
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One glyph drawn on a page, with both its on-screen geometry (display space) and its exact
 * origin in the PDF content (which stream, which operator, which glyph within that operator).
 * The second part is what makes real text editing possible: a paragraph can be removed by
 * deleting exactly its glyphs from the content streams.
 */
internal class Glyph(
    /** Unicode text of this glyph; empty for glyphs that carry no text (control characters). */
    @JvmField val text: String,
    /** Baseline origin, display space. */
    @JvmField val ox: Float, @JvmField val oy: Float,
    /** Unit vector along the baseline in reading direction, display space. */
    @JvmField val dirX: Float, @JvmField val dirY: Float,
    /** Advance width of the glyph itself along [dirX],[dirY] (>= 0). */
    @JvmField val width: Float,
    /** How far the pen moved after this glyph, including character/word spacing. */
    @JvmField val penAdvance: Float,
    /** Em size in display units (font size after all scaling). */
    @JvmField val size: Float,
    /** Extent above (positive) and below (negative) the baseline, display units. */
    @JvmField val asc: Float, @JvmField val desc: Float,
    /** Width of a space in this font at this size, display units (0 if unknown). */
    @JvmField val spaceWidth: Float,
    @JvmField val font: PDFont,
    /** 0xRRGGBB fill colour (stroke colour for stroke-only text). */
    @JvmField val color: Int,
    /** PDF text rendering mode (0 fill … 3 invisible). */
    @JvmField val renderMode: Int,
    /** False when the PDF gives no Unicode value for this glyph ([text] is then U+FFFD). */
    @JvmField val mapped: Boolean,
    /** True for vertically written text. */
    @JvmField val vertical: Boolean,
    // --- where the glyph comes from -------------------------------------------------------
    /** Index into [GlyphExtractor.contexts]. */
    @JvmField val ctx: Int,
    /** Index of the text-showing operator within its stream (counting operators only). */
    @JvmField val op: Int,
    /** Ordinal of this glyph among all glyphs shown by that operator. */
    @JvmField val ord: Int,
    /** `TJ` adjustment (thousandths of text space) that moves the pen exactly as this glyph did. */
    @JvmField val tjAdjust: Float,
    /** Position in content-stream order across the whole page. */
    @JvmField val streamIndex: Int,
    /** How far its stream had got when the glyph was drawn, in the measure of [GlyphExtractor.ticksOf]. */
    @JvmField val tick: Int,
    /** True when the glyph lies outside the bounding box of a form it is drawn in, i.e. is not shown. */
    @JvmField val clipped: Boolean,
    /**
     * Which block of text this app wrote when a paragraph was edited the glyph belongs to (see
     * [GlyphExtractor.EDIT_TAG]): counted from 1 in the order the page draws them, 0 for text
     * that is no such text.
     */
    @JvmField val editBlock: Int,
) {
    /** True for text this app wrote when a paragraph was edited. */
    val fromEdit: Boolean get() = editBlock != 0

    /** Set by the layout pass for glyphs that merely repeat another glyph (fake bold, shadows). */
    @JvmField var duplicate: Boolean = false

    /** Linear reading-order index assigned by the layout pass (-1 if not part of the layout). */
    @JvmField var seq: Int = -1

    /**
     * Its place in the order the page's content was written in before any of it was moved.
     * The same as [streamIndex] unless the page has blocks of moved content
     * (see [GlyphExtractor.rank]).
     */
    @JvmField var rank: Int = streamIndex
}

/** A content stream that was processed: the page itself (index 0) or a nested form XObject. */
internal class StreamContext(
    @JvmField val id: Int,
    /** Parent context index, -1 for the page. */
    @JvmField val parent: Int,
    /** Index of the `Do` operator in the parent stream that invoked this form. */
    @JvmField val parentOp: Int,
    /** The form's stream; null for the page. */
    @JvmField val stream: COSStream?,
    /** Resources that were in effect while this stream was processed. */
    @JvmField val resources: PDResources?,
) {
    @JvmField var opIndex: Int = -1
    @JvmField var dispatchDepth: Int = 0

    /** One entry per open marked-content sequence: what it is ([GlyphExtractor.MARK_OWN], [GlyphExtractor.MARK_EDIT]). */
    @JvmField val marks: ArrayList<Int> = ArrayList()

    /** Inside text this app wrote when a paragraph was edited. */
    @JvmField var inEdit: Boolean = false

    /** Which of those blocks of text it is inside, counted from 1; 0 outside them. */
    @JvmField var editBlock: Int = 0

    /** Inside something this app added to the content: no part of what the stream was before. */
    @JvmField var inOwn: Boolean = false

    /** How far this stream has got, in the measure of [GlyphExtractor.ticksOf]. */
    @JvmField var clock: Int = 0

    /** How far the stream that draws this form had got when it did. */
    @JvmField var entryTick: Int = 0

    /** True for a form that is drawn from inside one of this app's blocks: all of it is the app's then. */
    @JvmField var inherited: Boolean = false

    /**
     * Which layer of the page this stream belongs to: 0 for the page's own content, otherwise
     * the [id] of the form that a block of moved content draws (see [FlowBlock]).
     */
    @JvmField var layer: Int = 0

    /** Font that was current for each text-showing operator that produced glyphs. */
    @JvmField val fontByOp: HashMap<Int, PDFont> = HashMap()
}

/**
 * Something a page draws that is not text: a line or a shape, a picture, a shading.
 *
 * Like a [Glyph] it is known by where it is on the page and by where it is in the content, so
 * that it can be taken out of the content or drawn again elsewhere.
 */
internal class Graphic(
    @JvmField val kind: Int,
    /** Index into [GlyphExtractor.contexts]. */
    @JvmField val ctx: Int,
    /** Index of the operator that paints it within its stream (counting operators only). */
    @JvmField val op: Int,
    /** For a path: index of the first operator that builds it. Otherwise the same as [op]. */
    @JvmField val firstOp: Int,
    // What can be seen of it, display space: its own extent, cut to what it is clipped to.
    @JvmField val left: Float, @JvmField val top: Float, @JvmField val right: Float, @JvmField val bottom: Float,
    /**
     * For a path: the heights (display space, pairs of upper and lower end) at which it has a
     * curve or a line that runs neither along nor across the page. Null when it has none.
     */
    @JvmField val slanted: FloatArray?,
    /** The path is stroked or filled and, with `W`, is also what later drawing is clipped to. */
    @JvmField val clips: Boolean,
    /** For a path: from the coordinates its operators are written in to display space. */
    @JvmField val toDisplay: Affine?,
    /** Position in content-stream order across the whole page, shared with [Glyph.streamIndex]. */
    @JvmField val streamIndex: Int,
    /**
     * For a path: the lowest it could reach and still be seen (display space) – where the
     * page, or what it is clipped to, ends.
     */
    @JvmField val room: Float = Float.MAX_VALUE,
    /**
     * For a path: its straight lines that run along the page or down it, as far as they can
     * be seen – four numbers each, from one end to the other (display space). Where they
     * are is where a frame, a panel or the grid of a table has its sides, which the box
     * around all of it does not say. Null for what is not a path, and for a path of more
     * such lines than are kept ([GlyphExtractor.MOST_SIDES]): a drawing rather than a frame.
     */
    @JvmField val sides: FloatArray? = null,
    /** For a path that is drawn with a line: half the width of that line (display space). 0 for a shape that is only filled. */
    @JvmField val stroke: Float = 0f,
) {
    /**
     * True when the part of this path below the height [y] can be moved down or up without
     * bending anything: every line that crosses that height runs straight down the page.
     */
    fun straightAt(y: Float): Boolean {
        if (kind != PATH) return false
        val s = slanted ?: return true
        var i = 0
        while (i < s.size) {
            if (y > s[i] - 0.05f && y < s[i + 1] + 0.05f) return false
            i += 2
        }
        return true
    }

    companion object {
        const val PATH = 0
        const val IMAGE = 1
        const val INLINE_IMAGE = 2
        const val SHADING = 3
    }
}

/**
 * A block of content that an edit of this app moved (see `FlowWriter`): in the page's own
 * content it reads `/LSPFlow BMC q 1 0 0 1 tx ty cm /Name Do Q EMC`, and the form it draws
 * holds what was moved.
 */
internal class FlowBlock(
    /** Context of the form the block draws. */
    @JvmField val ctx: Int,
    /** Index of the block's `BMC` in the page's content; `q`, `cm`, `Do`, `Q` and `EMC` follow it directly. */
    @JvmField val markOp: Int,
    /** How far the block moves what its form draws, in the page's own coordinates. */
    @JvmField val tx: Float, @JvmField val ty: Float,
    /**
     * Where what it draws is from: 0 for content of this page, another number for content
     * that was brought in from another page (see [GlyphExtractor.flowOrigin]). Blocks of one
     * origin draw parts of one and the same stream. The higher the number, the earlier it is
     * read (see [GlyphExtractor.rank]).
     */
    @JvmField val origin: Int = 0,
) {
    val cmOp: Int get() = markOp + 2
    val doOp: Int get() = markOp + 3
    val endOp: Int get() = markOp + 5
}

/** Graphics state left over at the very end of the page content (see [GlyphExtractor.endState]). */
internal class EndState(
    /** Number of `q` that were never closed by a `Q`. */
    @JvmField val unclosedSaves: Int,
    /** CTM in effect after those unclosed saves are popped. */
    @JvmField val baseCtm: Affine,
    /** True when alpha, blend mode or a soft mask differ from the defaults in that state. */
    @JvmField val needsGraphicsStateReset: Boolean,
)

/**
 * Walks a page's content (including nested form XObjects) and records every glyph.
 *
 * This deliberately does not use PDFBox's PDFTextStripper: the stripper's geometry is a set of
 * historical heuristics, and it does not expose which operator each glyph came from.
 */
internal class GlyphExtractor(private val page: PDPage, private val geom: PageGeometry) : PDFStreamEngine() {

    val glyphs: ArrayList<Glyph> = ArrayList(2048)
    val contexts: ArrayList<StreamContext> = ArrayList()
    lateinit var endState: EndState
        private set

    /** Everything the page draws that is not text and can be seen, in the order it is drawn. */
    val graphics: ArrayList<Graphic> = ArrayList()

    /** The blocks of moved content the page has, in the order they are drawn. */
    val flows: ArrayList<FlowBlock> = ArrayList()

    /**
     * Set when the page draws something in a way that does not allow moving parts of it
     * about: what it is, for the record.
     */
    var immovable: String? = null
        private set

    private val stack = ArrayList<StreamContext>()
    private var streamCounter = 0
    private var editBlocks = 0
    private val u2d = geom.userToDisplay

    init {
        addOperator(BeginText())
        addOperator(Concatenate())
        addOperator(DrawObject()) // text variant: follows form XObjects, ignores images
        addOperator(EndText())
        addOperator(SetGraphicsStateParameters())
        addOperator(Save())
        addOperator(Restore())
        addOperator(NextLine())
        addOperator(SetCharSpacing())
        addOperator(MoveText())
        addOperator(MoveTextSetLeading())
        addOperator(SetFontAndSize())
        addOperator(ShowText())
        addOperator(ShowTextAdjusted())
        addOperator(SetTextLeading())
        addOperator(SetMatrix())
        addOperator(SetTextRenderingMode())
        addOperator(SetTextRise())
        addOperator(SetWordSpacing())
        addOperator(SetTextHorizontalScaling())
        addOperator(ShowTextLine())
        addOperator(ShowTextLineAndSpace())
        // Colours, so replacement text can keep the original colour.
        addOperator(SetStrokingColorSpace())
        addOperator(SetNonStrokingColorSpace())
        addOperator(SetStrokingColor())
        addOperator(SetNonStrokingColor())
        addOperator(SetStrokingColorN())
        addOperator(SetNonStrokingColorN())
        addOperator(SetStrokingDeviceGrayColor())
        addOperator(SetNonStrokingDeviceGrayColor())
        addOperator(SetStrokingDeviceRGBColor())
        addOperator(SetNonStrokingDeviceRGBColor())
        addOperator(SetStrokingDeviceCMYKColor())
        addOperator(SetNonStrokingDeviceCMYKColor())
        // How wide a line is drawn says how far it reaches beyond its path.
        addOperator(SetLineWidth())
    }

    /** Processes the page. Call once. */
    fun run() {
        val root = StreamContext(0, -1, -1, null, page.resources)
        contexts.add(root)
        stack.add(root)
        processPage(page)
        stack.clear()
        endState = EndState(pageDepth, baseCtm, baseNeedsReset)
        rank()
    }

    /**
     * Gives every glyph its [Glyph.rank]: where it was in the order of the page's content
     * before any of that was moved.
     *
     * Text is read in the order it is written in the content. Content that an edit moved is
     * no longer where it was written: it is drawn by a block behind the stretch of content it
     * was taken out of. But the block draws a copy of that stretch, and every such copy keeps
     * all operators that draw nothing, in their order (see [ticksOf]). So the number of those
     * operators that came before a glyph is the same in whichever copy the glyph is now
     * drawn, and says where it was before.
     *
     * Content that was brought in from the page before ([FlowBlock.origin]) stands at the
     * head of the page, above the text the page had, and is read right before that: what was
     * brought in last first, as it stands above what was brought in before it. Each time, the
     * parts that come from different streams are numbered from the highest down in the order
     * they are read in, so that the higher number is always read first. "Right before the
     * text the page had" is found on the page itself: before the uppermost of the page's own
     * letters below all that was brought in. What the page's content draws before that – a
     * running head, often the page number too – is still read first.
     */
    private fun rank() {
        if (flows.isEmpty()) return
        val originOfLayer = HashMap<Int, Int>()
        for (b in flows) originOfLayer[b.ctx] = b.origin
        val originOf = IntArray(contexts.size) { originOfLayer[contexts[it].layer] ?: 0 }
        // For each stream: how far the streams around it had got when they drew it, from the
        // stream of its layer inwards.
        val paths = arrayOfNulls<IntArray>(contexts.size)
        fun pathOf(id: Int): IntArray {
            paths[id]?.let { return it }
            val c = contexts[id]
            val path = if (id == 0 || id == c.layer || c.parent < 0) IntArray(0) else pathOf(c.parent) + c.entryTick
            paths[id] = path
            return path
        }
        val order = glyphs.indices.sortedWith(
            Comparator { i, j ->
                val a = glyphs[i]
                val b = glyphs[j]
                val oa = originOf[a.ctx]
                val ob = originOf[b.ctx]
                if (oa != ob) return@Comparator ob.compareTo(oa)
                val pa = pathOf(a.ctx)
                val pb = pathOf(b.ctx)
                val shared = min(pa.size, pb.size) + 1
                for (k in 0 until shared) {
                    val x = if (k < pa.size) pa[k] else a.tick
                    val y = if (k < pb.size) pb[k] else b.tick
                    if (x != y) return@Comparator x.compareTo(y)
                }
                if (pa.size != pb.size) return@Comparator pa.size.compareTo(pb.size)
                a.streamIndex.compareTo(b.streamIndex)
            },
        )
        // What was brought in comes first in that order. It belongs right before the text
        // that stands below it: so many of the page's own letters are read before it.
        var incoming = 0
        var top = Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (g in glyphs) {
            if (originOf[g.ctx] <= 0) continue
            incoming++
            if (g.text.isBlank()) continue
            top = min(top, g.oy - g.asc)
            bottom = max(bottom, g.oy)
        }
        var lead = 0
        if (incoming > 0 && top < Float.MAX_VALUE) {
            var anchor = -1
            var anchorY = Float.MAX_VALUE
            for (position in incoming until order.size) {
                val g = glyphs[order[position]]
                // (text written by an edit is at the end of the content, wherever it stands on
                // the page: it is put in its place later, see LayoutAnalyzer)
                if (g.fromEdit || g.text.isBlank() || g.oy <= bottom + 0.01f) continue
                if (g.oy < anchorY - 0.01f) {
                    anchorY = g.oy
                    anchor = position
                }
            }
            if (anchor >= 0) {
                lead = anchor - incoming
            } else {
                // nothing of the page's own below it: then after what stands above it
                while (incoming + lead < order.size && glyphs[order[incoming + lead]].oy <= top + 0.01f) lead++
            }
        }
        for ((position, index) in order.withIndex()) {
            glyphs[index].rank = when {
                lead == 0 -> position
                position < incoming -> position + lead
                position < incoming + lead -> position - incoming
                else -> position
            }
        }
    }

    // The interpreter restores its graphics stack when it finishes a stream, so what the page
    // content leaves behind has to be tracked while it runs: how many `q` are still open, and
    // the state underneath them (which only operators outside any q/Q pair can change).
    private var pageDepth = 0
    private var baseCtm = Affine.IDENTITY
    private var baseNeedsReset = false

    /** The page's content has, so far, changed the graphics state for good or closed more than it opened. */
    private var pageUntidy = false
    private var pageInText = false

    private fun currentCtm(): Affine {
        val m = graphicsState.currentTransformationMatrix
        return Affine(
            m.scaleX.toDouble(), m.shearY.toDouble(),
            m.shearX.toDouble(), m.scaleY.toDouble(),
            m.translateX.toDouble(), m.translateY.toDouble(),
        )
    }

    private fun currentStateNeedsReset(): Boolean {
        val gs: PDGraphicsState = graphicsState
        val blend = gs.blendMode
        return abs(gs.nonStrokeAlphaConstant - 1.0) > 1e-4 ||
            abs(gs.alphaConstant - 1.0) > 1e-4 ||
            gs.softMask != null ||
            (blend != null && blend !== BlendMode.NORMAL && blend !== BlendMode.COMPATIBLE)
    }

    // --- stream / operator bookkeeping --------------------------------------------------------

    override fun processOperator(operator: Operator, operands: MutableList<COSBase>?) {
        val ctx = stack.last()
        // Operators such as ' and " are implemented by dispatching other operators; only the
        // outermost dispatch corresponds to a token in the stream.
        val real = ctx.dispatchDepth == 0
        val name = operator.name
        if (real) {
            ctx.opIndex++
            if (name == "BMC" || name == "BDC") {
                val tag = (operands?.firstOrNull() as? COSName)?.name
                ctx.marks.add(if (name == "BMC") markOf(tag) else 0)
                marksChanged(ctx)
            } else if (name == "EMC" && ctx.marks.isNotEmpty()) {
                ctx.marks.removeAt(ctx.marks.size - 1)
                marksChanged(ctx)
            }
            if (!ctx.inOwn) ctx.clock += ticksOf(name)
            if (ctx.id == 0) followFlowBlock(ctx, name, operands)
            graphic(ctx, name, operator, operands)
        }
        ctx.dispatchDepth++
        try {
            super.processOperator(operator, operands)
        } finally {
            ctx.dispatchDepth--
        }
        if (real && ctx.id == 0) {
            when (name) {
                "q" -> pageDepth++
                "Q" -> if (pageDepth > 0) pageDepth-- else pageUntidy = true
                "cm" -> if (pageDepth == 0) baseCtm = currentCtm()
                "gs" -> if (pageDepth == 0) baseNeedsReset = currentStateNeedsReset()
                "BT" -> pageInText = true
                "ET" -> pageInText = false
            }
            // the same reckoning as ContentEnd: what is done outside every q … Q pair stays in force
            if (pageDepth == 0 && name != "q" && name != "Q" && name !in STATELESS && name !in ContentEnd.HARMLESS) pageUntidy = true
        }
    }

    private fun markOf(tag: String?): Int = when {
        tag == null -> 0
        tag == EDIT_TAG -> MARK_OWN or MARK_EDIT
        tag in ContentTokens.OWN_TAGS || flowOrigin(tag) >= 0 -> MARK_OWN
        else -> 0
    }

    private fun marksChanged(ctx: StreamContext) {
        var edit = ctx.inherited
        var own = false
        for (m in ctx.marks) {
            if (m and MARK_EDIT != 0) edit = true
            if (m and MARK_OWN != 0) own = true
        }
        if (!edit) ctx.editBlock = 0 else if (!ctx.inEdit) ctx.editBlock = ++editBlocks
        ctx.inEdit = edit
        ctx.inOwn = own
    }

    override fun showForm(form: PDFormXObject) {
        enterForm(form) { super.showForm(form) }
    }

    override fun showTransparencyGroup(form: PDTransparencyGroup) {
        enterForm(form) { super.showTransparencyGroup(form) }
    }

    private inline fun enterForm(form: PDFormXObject, body: () -> Unit) {
        val parent = stack.last()
        // Resources in effect inside the form: its own, or (legacy PDFs) the invoking stream's.
        val res = form.resources ?: parent.resources
        val ctx = StreamContext(contexts.size, parent.id, parent.opIndex, form.cosObject, res)
        ctx.inherited = parent.inEdit
        ctx.inEdit = parent.inEdit
        ctx.editBlock = parent.editBlock
        ctx.layer = parent.layer
        ctx.entryTick = parent.clock
        contexts.add(ctx)
        stack.add(ctx)
        // the form a block of moved content draws: remembered until the block is complete
        opening?.let { if (parent.id == 0 && it.step == 3 && it.ctx < 0) it.ctx = ctx.id }
        val clip = formClip(form)
        if (clip != null) clips.add(clip)
        // What the form draws is cut to its box, and whatever it clips to ends with it.
        val clipBefore = visible
        val savedClips = clipStack.size
        val floorBefore = clipFloor
        clipFloor = savedClips
        if (clip != null) {
            val box = floatArrayOf(
                min(min(clip[0], clip[2]), min(clip[4], clip[6])), min(min(clip[1], clip[3]), min(clip[5], clip[7])),
                max(max(clip[0], clip[2]), max(clip[4], clip[6])), max(max(clip[1], clip[3]), max(clip[5], clip[7])),
            )
            visible = intersect(visible, box)
        }
        val pathBefore = path
        path = null
        try {
            body()
        } finally {
            while (clipStack.size > savedClips) clipStack.removeAt(clipStack.size - 1)
            clipFloor = floorBefore
            visible = clipBefore
            path = pathBefore
            if (clip != null) clips.removeAt(clips.size - 1)
            stack.removeAt(stack.size - 1)
        }
    }

    // --- blocks of moved content -------------------------------------------------------------------

    private class Opening(val markOp: Int, val origin: Int) {
        var step = 0
        var ctx = -1
        var tx = 0f
        var ty = 0f
    }

    private var opening: Opening? = null

    /**
     * Recognises a block of moved content by its exact wording (see [FlowBlock]). Anything
     * else that carries the tag is ordinary content: it is drawn all the same, it just is no
     * layer of its own.
     */
    private fun followFlowBlock(ctx: StreamContext, name: String, operands: List<COSBase>?) {
        val open = opening
        // A block counts only where it is drawn as a page begins: in the page's own
        // coordinates, with nothing left in force by what came before it. Elsewhere moving
        // it would not move what it draws by as much.
        fun begin() {
            if (name != "BMC" || pageDepth != 0 || pageUntidy || pageInText || ctx.marks.size != 1) return
            val origin = flowOrigin((operands?.firstOrNull() as? COSName)?.name)
            if (origin >= 0) opening = Opening(ctx.opIndex, origin)
        }
        if (open == null) {
            begin()
            return
        }
        val expected = FLOW_OPERATORS[open.step]
        if (name != expected) {
            opening = null
            // one block may begin where a broken one was given up
            begin()
            return
        }
        when (name) {
            "cm" -> {
                val v = FloatArray(6) { (operands?.getOrNull(it) as? COSNumber)?.floatValue() ?: Float.NaN }
                if (operands?.size != 6 || v[0] != 1f || v[1] != 0f || v[2] != 0f || v[3] != 1f || v[4].isNaN() || v[5].isNaN()) {
                    opening = null
                    return
                }
                open.tx = v[4]
                open.ty = v[5]
            }
            "EMC" -> {
                opening = null
                if (open.ctx > 0) {
                    flows.add(FlowBlock(open.ctx, open.markOp, open.tx, open.ty, open.origin))
                    for (i in open.ctx until contexts.size) contexts[i].layer = open.ctx
                }
                return
            }
        }
        open.step++
    }

    // --- graphics ----------------------------------------------------------------------------------

    /** What can be seen at this point of the content: the page, cut down by every clipping path so far (display space). */
    private var visible = floatArrayOf(0f, 0f, geom.displayWidth.toFloat(), geom.displayHeight.toFloat())
    private val clipStack = ArrayList<FloatArray>()

    /** A `Q` inside a form cannot bring back what was saved outside it. */
    private var clipFloor = 0

    /** A path while it is being built. */
    private class Path(val firstOp: Int, val toDisplay: Affine) {
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        var clips = false
        var hasPoint = false
        var x = 0f
        var y = 0f
        var startX = 0f
        var startY = 0f
        var slanted: ArrayList<Float>? = null

        /** The straight lines along the page and down it, four numbers each; null once there were more than are kept. */
        var sides: FloatArray? = FloatArray(0)
        var sideCount = 0

        /** The lines that filling the shape adds: from where a part of it was left open back to where that part began. */
        var open: FloatArray = FloatArray(0)
        var openCount = 0

        fun side(x1: Float, y1: Float, x2: Float, y2: Float) {
            var s = sides ?: return
            if (sideCount >= MOST_SIDES) {
                sides = null
                return
            }
            if (4 * sideCount == s.size) {
                s = s.copyOf(max(16, 2 * s.size))
                sides = s
            }
            val at = 4 * sideCount
            s[at] = x1; s[at + 1] = y1; s[at + 2] = x2; s[at + 3] = y2
            sideCount++
        }

        /** A part of the shape ends here. Where it was not closed, filling it closes it. */
        fun part() {
            if (!hasPoint || max(abs(x - startX), abs(y - startY)) <= STRAIGHT || openCount >= MOST_SIDES) return
            if (4 * openCount == open.size) open = open.copyOf(max(8, 2 * open.size))
            val at = 4 * openCount
            open[at] = x; open[at + 1] = y; open[at + 2] = startX; open[at + 3] = startY
            openCount++
        }

        /** The shape is filled: the parts that were left open are closed by a line each. */
        fun closeParts() {
            for (i in 0 until openCount) line(open[4 * i], open[4 * i + 1], open[4 * i + 2], open[4 * i + 3])
            openCount = 0
        }

        private fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            val across = abs(x2 - x1)
            val down = abs(y2 - y1)
            if (min(across, down) > STRAIGHT) slant(y1, y2) else if (max(across, down) > SIDE) side(x1, y1, x2, y2)
        }

        fun point(px: Float, py: Float) {
            left = min(left, px); right = max(right, px)
            top = min(top, py); bottom = max(bottom, py)
        }

        fun slant(y1: Float, y2: Float) {
            val list = slanted ?: ArrayList<Float>().also { slanted = it }
            list.add(min(y1, y2)); list.add(max(y1, y2))
        }

        fun lineTo(px: Float, py: Float) {
            if (hasPoint) line(x, y, px, py)
            point(px, py)
            x = px; y = py
            hasPoint = true
        }
    }

    private var path: Path? = null

    private fun intersect(a: FloatArray, b: FloatArray): FloatArray =
        floatArrayOf(max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3]))

    /** From the coordinates the current stream is written in, at this point, to display space. */
    private fun toDisplay(): Affine {
        val m = currentCtm()
        return Affine(
            u2d.vx(m.a, m.b), u2d.vy(m.a, m.b),
            u2d.vx(m.c, m.d), u2d.vy(m.c, m.d),
            u2d.x(m.e, m.f), u2d.y(m.e, m.f),
        )
    }

    private fun number(operands: List<COSBase>?, i: Int): Double =
        (operands?.getOrNull(i) as? COSNumber)?.doubleValue() ?: Double.NaN

    /** Follows the operators that draw something other than text. Called for every operator of a stream, before it is carried out. */
    private fun graphic(ctx: StreamContext, name: String, operator: Operator, operands: List<COSBase>?) {
        when (name) {
            "q" -> clipStack.add(visible)
            "Q" -> if (clipStack.size > clipFloor) visible = clipStack.removeAt(clipStack.size - 1)
            "m", "l", "c", "v", "y", "re" -> {
                val p = path ?: Path(ctx.opIndex, toDisplay()).also { path = it }
                val t = p.toDisplay
                val count = when (name) { "m", "l" -> 2; "c" -> 6; else -> 4 }
                val v = DoubleArray(count) { number(operands, it) }
                if (v.any { it.isNaN() }) return
                fun dx(i: Int) = t.x(v[i], v[i + 1]).toFloat()
                fun dy(i: Int) = t.y(v[i], v[i + 1]).toFloat()
                when (name) {
                    "m" -> {
                        p.part()
                        p.x = dx(0); p.y = dy(0)
                        p.startX = p.x; p.startY = p.y
                        p.hasPoint = true
                        p.point(p.x, p.y)
                    }
                    "l" -> p.lineTo(dx(0), dy(0))
                    "re" -> {
                        val x = v[0]; val y = v[1]; val w = v[2]; val h = v[3]
                        val xs = doubleArrayOf(x, x + w, x + w, x)
                        val ys = doubleArrayOf(y, y, y + h, y + h)
                        p.part()
                        p.hasPoint = false
                        for (i in 0..4) {
                            val k = i % 4
                            p.lineTo(t.x(xs[k], ys[k]).toFloat(), t.y(xs[k], ys[k]).toFloat())
                        }
                        p.startX = p.x; p.startY = p.y
                    }
                    else -> { // a curve: the points that steer it bound it
                        var lo = if (p.hasPoint) p.y else Float.MAX_VALUE
                        var hi = if (p.hasPoint) p.y else -Float.MAX_VALUE
                        var i = 0
                        while (i < count) {
                            val px = dx(i); val py = dy(i)
                            p.point(px, py)
                            lo = min(lo, py); hi = max(hi, py)
                            p.x = px; p.y = py
                            i += 2
                        }
                        p.hasPoint = true
                        p.slant(lo, hi)
                    }
                }
            }
            "h" -> path?.let { if (it.hasPoint) it.lineTo(it.startX, it.startY) }
            "W", "W*" -> path?.clips = true
            "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n" -> {
                val p = path ?: return
                path = null
                if (p.left > p.right) return
                // closing a shape may add a line: the one back to where it began
                if (name != "S" && name != "n" && p.hasPoint) p.lineTo(p.startX, p.startY)
                // filling it closes every part of it that was left open
                if (name != "S" && name != "s" && name != "n") p.closeParts()
                if (name != "n") {
                    var grow = 0f
                    if (name != "f" && name != "F" && name != "f*") {
                        val t = p.toDisplay
                        grow = (graphicsState.lineWidth * sqrt(abs(t.determinant))).toFloat() / 2f
                    }
                    val box = intersect(visible, floatArrayOf(p.left - grow, p.top - grow, p.right + grow, p.bottom + grow))
                    if (box[0] <= box[2] && box[1] <= box[3]) {
                        graphics.add(
                            Graphic(
                                Graphic.PATH, ctx.id, ctx.opIndex, p.firstOp, box[0], box[1], box[2], box[3],
                                merged(p.slanted), p.clips, p.toDisplay, streamCounter++, visible[3],
                                seen(p.sides, p.sideCount, grow), grow,
                            ),
                        )
                    }
                }
                if (p.clips) visible = intersect(visible, floatArrayOf(p.left, p.top, p.right, p.bottom))
            }
            "sh" -> if (visible[0] < visible[2] && visible[1] < visible[3]) {
                // a shading fills whatever it is clipped to
                graphics.add(
                    Graphic(Graphic.SHADING, ctx.id, ctx.opIndex, ctx.opIndex, visible[0], visible[1], visible[2], visible[3], null, false, null, streamCounter++),
                )
            }
            "BI" -> picture(ctx, Graphic.INLINE_IMAGE)
            "Do" -> {
                val xobject = operands?.firstOrNull() as? COSName ?: return
                val image = try {
                    ctx.resources?.isImageXObject(xobject) == true
                } catch (_: Exception) {
                    false
                }
                if (image) picture(ctx, Graphic.IMAGE)
            }
        }
    }

    /** A picture fills the square from (0,0) to (1,1) of the coordinates in force. */
    private fun picture(ctx: StreamContext, kind: Int) {
        val t = toDisplay()
        val xs = floatArrayOf(t.x(0.0, 0.0).toFloat(), t.x(1.0, 0.0).toFloat(), t.x(1.0, 1.0).toFloat(), t.x(0.0, 1.0).toFloat())
        val ys = floatArrayOf(t.y(0.0, 0.0).toFloat(), t.y(1.0, 0.0).toFloat(), t.y(1.0, 1.0).toFloat(), t.y(0.0, 1.0).toFloat())
        val box = intersect(visible, floatArrayOf(xs.min(), ys.min(), xs.max(), ys.max()))
        if (box[0] > box[2] || box[1] > box[3]) return
        graphics.add(Graphic(kind, ctx.id, ctx.opIndex, ctx.opIndex, box[0], box[1], box[2], box[3], null, false, null, streamCounter++))
    }

    /**
     * The straight lines of a path as far as they can be seen at this point of the content:
     * cut to what the page is clipped to, without those that are outside it.
     *
     * @param grow half the width of the line they are drawn with
     */
    private fun seen(sides: FloatArray?, count: Int, grow: Float): FloatArray? {
        if (sides == null) return null
        val out = FloatArray(4 * count)
        var n = 0
        for (i in 0 until count) {
            var x1 = sides[4 * i]; var y1 = sides[4 * i + 1]
            var x2 = sides[4 * i + 2]; var y2 = sides[4 * i + 3]
            if (abs(y2 - y1) <= STRAIGHT) {
                // along the page
                if (max(y1, y2) + grow < visible[1] || min(y1, y2) - grow > visible[3]) continue
                val from = max(min(x1, x2), visible[0])
                val to = min(max(x1, x2), visible[2])
                if (to - from <= SIDE) continue
                x1 = from; x2 = to
            } else {
                // down the page
                if (max(x1, x2) + grow < visible[0] || min(x1, x2) - grow > visible[2]) continue
                val from = max(min(y1, y2), visible[1])
                val to = min(max(y1, y2), visible[3])
                if (to - from <= SIDE) continue
                y1 = from; y2 = to
            }
            out[n] = x1; out[n + 1] = y1; out[n + 2] = x2; out[n + 3] = y2
            n += 4
        }
        return if (n == out.size) out else out.copyOf(n)
    }

    /** The heights at which a path is not straight, as few stretches as say the same. */
    private fun merged(list: ArrayList<Float>?): FloatArray? {
        if (list == null || list.isEmpty()) return null
        val n = list.size / 2
        val order = (0 until n).sortedBy { list[2 * it] }
        val out = ArrayList<Float>()
        for (i in order) {
            val a = list[2 * i]
            val b = list[2 * i + 1]
            if (out.isNotEmpty() && a <= out[out.size - 1] + 0.5f) {
                if (b > out[out.size - 1]) out[out.size - 1] = b
            } else {
                out.add(a); out.add(b)
            }
        }
        // a drawing of many curves: what matters is where it begins and ends
        if (out.size > 2 * MAX_STRETCHES) return floatArrayOf(out[0], out.max())
        return out.toFloatArray()
    }

    /**
     * A form XObject clips everything it draws to its `/BBox`. Text outside it is in the file
     * but never visible (typical for a page that was embedded and cropped), so it must not be
     * selectable. Returns the box as a quadrilateral in display space.
     */
    private fun formClip(form: PDFormXObject): FloatArray? = try {
        val bbox = form.bBox
        if (bbox == null) null else {
            val total = form.matrix.multiply(graphicsState.currentTransformationMatrix)
            val xs = floatArrayOf(bbox.lowerLeftX, bbox.upperRightX, bbox.upperRightX, bbox.lowerLeftX)
            val ys = floatArrayOf(bbox.lowerLeftY, bbox.lowerLeftY, bbox.upperRightY, bbox.upperRightY)
            val out = FloatArray(8)
            for (i in 0 until 4) {
                val p = total.transformPoint(xs[i], ys[i])
                out[i * 2] = u2d.x(p.x.toDouble(), p.y.toDouble()).toFloat()
                out[i * 2 + 1] = u2d.y(p.x.toDouble(), p.y.toDouble()).toFloat()
            }
            out
        }
    } catch (_: Exception) {
        null
    }

    private val clips = ArrayList<FloatArray>()

    /** True when the point lies outside any enclosing form's bounding box. */
    private fun isClipped(x: Float, y: Float): Boolean {
        for (quad in clips) {
            var sign = 0
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                val ex = quad[j * 2] - quad[i * 2]
                val ey = quad[j * 2 + 1] - quad[i * 2 + 1]
                val length = sqrt((ex * ex + ey * ey).toDouble()).toFloat()
                if (length < 1e-4f) return true // a box without area shows nothing
                // Signed distance of the point from this edge.
                val distance = (ex * (y - quad[i * 2 + 1]) - ey * (x - quad[i * 2])) / length
                // A little tolerance: text often sits exactly on the edge of its box.
                if (distance > CLIP_TOLERANCE || distance < -CLIP_TOLERANCE) {
                    val sgn = if (distance > 0f) 1 else -1
                    if (sign == 0) sign = sgn else if (sign != sgn) return true
                }
            }
        }
        return false
    }

    // --- glyphs -------------------------------------------------------------------------------

    private var glyphOrdinal = 0
    private var ordinalOwnerCtx = -1
    private var ordinalOwnerOp = -1

    /**
     * Same algorithm as the base class, with per-glyph bookkeeping added. Kept as a full
     * re-implementation (rather than calling super and hooking showGlyph) because the code
     * length and pen advance of each glyph are needed and are not passed to the hooks.
     */
    override fun showText(string: ByteArray) {
        val ctx = stack.last()
        if (ordinalOwnerCtx != ctx.id || ordinalOwnerOp != ctx.opIndex) {
            ordinalOwnerCtx = ctx.id
            ordinalOwnerOp = ctx.opIndex
            glyphOrdinal = 0
        }

        val state = graphicsState
        val textState = state.textState
        var font: PDFont? = textState.font
        if (font == null) font = PDType1Font.HELVETICA
        font!!
        ctx.fontByOp[ctx.opIndex] = font

        val fontSize = textState.fontSize
        val horizontalScaling = textState.horizontalScaling / 100f
        val charSpacing = textState.characterSpacing
        val rise = textState.rise
        val renderMode = textState.renderingMode.intValue()
        val vertical = font.isVertical

        val parameters = Matrix(fontSize * horizontalScaling, 0f, 0f, fontSize, 0f, rise)
        val ctm = state.currentTransformationMatrix

        var color = 0
        var colorResolved = false

        val input = ByteArrayInputStream(string)
        while (input.available() > 0) {
            val before = input.available()
            val code = font.readCode(input)
            val codeLength = before - input.available()

            var wordSpacing = 0f
            if (codeLength == 1 && code == 32) wordSpacing += textState.wordSpacing

            val textMatrix = textMatrix
            val trm = parameters.multiply(textMatrix).multiply(ctm)
            if (vertical) trm.translate(font.getPositionVector(code))

            val w = font.getDisplacement(code)

            val tx: Float
            val ty: Float
            val penText: Float // pen movement in unscaled text space units
            if (vertical) {
                penText = w.y * fontSize + charSpacing + wordSpacing
                tx = 0f
                ty = penText
            } else {
                penText = w.x * fontSize + charSpacing + wordSpacing
                tx = penText * horizontalScaling
                ty = 0f
            }

            if (fontSize != 0f && horizontalScaling != 0f) {
                // Text that is (also) a clipping path: taking a letter away would change what shows through.
                if (renderMode >= 4 && immovable == null) immovable = "text is used as a clipping path"
                if (!colorResolved) {
                    color = resolveColor(state, renderMode)
                    colorResolved = true
                }
                record(
                    ctx, font, code, trm, w.x, w.y, penText, fontSize, horizontalScaling,
                    vertical, color, renderMode,
                )
            }
            glyphOrdinal++

            textMatrix.concatenate(Matrix.getTranslateInstance(tx, ty))
        }
    }

    private fun record(
        ctx: StreamContext, font: PDFont, code: Int, trm: Matrix,
        wx: Float, wy: Float, penText: Float, fontSize: Float, hScale: Float,
        vertical: Boolean, color: Int, renderMode: Int,
    ) {
        // Glyph space axes in user space: (a,b) is one em along the writing direction of the
        // glyph, (c,d) one em "up".
        val a = trm.scaleX.toDouble()
        val b = trm.shearY.toDouble()
        val c = trm.shearX.toDouble()
        val d = trm.scaleY.toDouble()
        val e = trm.translateX.toDouble()
        val f = trm.translateY.toDouble()

        // … and in display space.
        val xAxisX = u2d.vx(a, b)
        val xAxisY = u2d.vy(a, b)
        val yAxisX = u2d.vx(c, d)
        val yAxisY = u2d.vy(c, d)
        val ox = u2d.x(e, f)
        val oy = u2d.y(e, f)

        val xLen = sqrt(xAxisX * xAxisX + xAxisY * xAxisY)
        val yLen = sqrt(yAxisX * yAxisX + yAxisY * yAxisY)
        if (xLen < 1e-4 || yLen < 1e-4) return // degenerate, invisible

        val dirX: Double
        val dirY: Double
        val width: Double
        val pen: Double
        val size: Double
        var asc: Double
        var desc: Double

        if (!vertical) {
            dirX = xAxisX / xLen
            dirY = xAxisY / xLen
            // Visual "up" for this baseline direction in y-down display space.
            val upX = dirY
            val upY = -dirX
            // Signed height of one em along that up vector (negative for mirrored text).
            val emUp = yAxisX * upX + yAxisY * upY
            size = abs(emUp)
            if (size < 1e-3) return
            width = abs(wx.toDouble()) * xLen
            // The pen moves by penText * Th in text space, and one text space unit along x spans
            // xLen / (fontSize * Th) on screen, so Th cancels out. The division is signed on
            // purpose: with a negative font size the baseline direction is reversed too.
            pen = penText.toDouble() / fontSize.toDouble() * xLen
            val (fa, fd) = fontExtents(font)
            asc = fa * size
            desc = fd * size
        } else {
            // Vertical writing: the pen moves along the glyph space y axis (downwards).
            val sign = if (wy < 0f) -1.0 else 1.0
            dirX = sign * yAxisX / yLen
            dirY = sign * yAxisY / yLen
            size = xLen
            width = abs(wy.toDouble()) * yLen
            pen = abs(penText.toDouble()) * (yLen / abs(fontSize.toDouble()))
            asc = 0.5 * size
            desc = -0.5 * size
        }

        val unicode = unicodeFor(font, code)
        val mapped = unicode != null
        val text = cleanText(unicode ?: "\uFFFD")

        val space = try {
            val sw = font.spaceWidth
            if (sw > 0f && !sw.isNaN()) sw / 1000.0 * (if (vertical) size else xLen) else 0.0
        } catch (_: Exception) {
            0.0
        }

        // TJ number that reproduces this glyph's pen movement: tx = -n/1000 * fontSize (* Th).
        val tj = -penText * 1000f / fontSize

        // Visible only if its middle lies within the bounding boxes of all enclosing forms.
        val clipped = if (clips.isEmpty()) false else {
            val midAlong = width / 2.0
            val midUp = (asc + desc) / 2.0
            val cx = ox + dirX * midAlong + dirY * midUp
            val cy = oy + dirY * midAlong - dirX * midUp
            isClipped(cx.toFloat(), cy.toFloat())
        }

        glyphs.add(
            Glyph(
                text = text,
                ox = ox.toFloat(), oy = oy.toFloat(),
                dirX = dirX.toFloat(), dirY = dirY.toFloat(),
                width = width.toFloat(),
                penAdvance = pen.toFloat(),
                size = size.toFloat(),
                asc = asc.toFloat(), desc = desc.toFloat(),
                spaceWidth = space.toFloat(),
                font = font,
                color = color,
                renderMode = renderMode,
                mapped = mapped,
                vertical = vertical,
                ctx = ctx.id,
                op = ctx.opIndex,
                ord = glyphOrdinal,
                tjAdjust = tj,
                streamIndex = streamCounter++,
                tick = ctx.clock,
                clipped = clipped,
                editBlock = if (ctx.inEdit) ctx.editBlock else 0,
            ),
        )
    }

    private val extentCache = HashMap<PDFont, Pair<Double, Double>>()

    /** Ascent/descent of the font in em units, sanitised: many PDFs carry nonsense values. */
    private fun fontExtents(font: PDFont): Pair<Double, Double> = extentCache.getOrPut(font) {
        var asc = Double.NaN
        var desc = Double.NaN
        try {
            if (font !is PDType3Font) {
                val fd = font.fontDescriptor
                if (fd != null) {
                    asc = fd.ascent / 1000.0
                    desc = fd.descent / 1000.0
                    if (desc > 0) desc = -desc // some producers write a positive descent
                }
            }
        } catch (_: Exception) {
        }
        if (asc.isNaN() || asc < 0.5 || asc > 1.1) asc = DEFAULT_ASCENT
        if (desc.isNaN() || desc > -0.08 || desc < -0.4) desc = DEFAULT_DESCENT
        Pair(asc, desc)
    }

    private fun unicodeFor(font: PDFont, code: Int): String? {
        var unicode: String? = try {
            font.toUnicode(code, glyphList())
        } catch (_: Exception) {
            null
        }
        if (unicode == null || unicode.isEmpty()) {
            // Same fallback PDFBox's own text extraction uses: for simple (single-byte) fonts the
            // code is very often the character itself; composite fonts give no such hint.
            unicode = if (font is PDSimpleFont && code in 0x20..0xFF && code != 0x7F) {
                String(charArrayOf(code.toChar()))
            } else {
                null
            }
        }
        return unicode
    }

    private fun resolveColor(state: PDGraphicsState, renderMode: Int): Int = try {
        val strokeOnly = renderMode == 1 || renderMode == 5
        val color = if (strokeOnly) state.strokingColor else state.nonStrokingColor
        if (color == null || color.isPattern) 0 else color.toRGB() and 0xFFFFFF
    } catch (_: Exception) {
        0
    }

    companion object {
        const val DEFAULT_ASCENT = 0.88
        const val DEFAULT_DESCENT = -0.22

        /**
         * Marked-content tag (`/LSPEdit BMC … EMC`) this app puts around the text it writes
         * when a paragraph is edited. The replacement text is added at the end of the page
         * content, so without a marker it would also come last in reading order.
         */
        const val EDIT_TAG = "LSPEdit"

        /**
         * Marked-content tag of a block that draws content an edit moved: the text below a
         * paragraph that became longer or shorter (see [FlowBlock]).
         */
        const val FLOW_TAG = "LSPFlow"

        /** The operators of such a block after its `BMC`, in order. */
        private val FLOW_OPERATORS = arrayOf("q", "cm", "Do", "Q", "EMC")

        /**
         * Where the content of a block of moved content is from, by the block's tag: 0 for
         * `LSPFlow`, content of the page itself; the number for `LSPFlow12`, content that was
         * brought in from another page. -1 when [tag] is no such tag.
         */
        fun flowOrigin(tag: String?): Int {
            if (tag == null || !tag.startsWith(FLOW_TAG)) return -1
            if (tag.length == FLOW_TAG.length) return 0
            if (tag.length > FLOW_TAG.length + 6) return -1
            var n = 0
            for (i in FLOW_TAG.length until tag.length) {
                val ch = tag[i]
                if (ch !in '0'..'9') return -1
                n = n * 10 + (ch - '0')
            }
            return if (n > 0) n else -1
        }

        /** The tag of a block of moved content whose content is from [origin]. */
        fun flowTag(origin: Int): String = if (origin > 0) FLOW_TAG + origin else FLOW_TAG

        /** A marked-content sequence that this app added to the content. */
        const val MARK_OWN = 1

        /** A marked-content sequence that holds the new text of an edited paragraph. */
        const val MARK_EDIT = 2

        /**
         * Marked-content tag of the point that stands where an operator was taken out which
         * drew a picture or a form: it keeps the count of [ticksOf] as it was.
         */
        const val GAP_TAG = "LSPGap"

        /**
         * How much an operator counts in the measure by which the same place is found again
         * in every copy of a stream.
         *
         * When part of a page is moved, its content is copied and in each copy the things that
         * belong elsewhere are taken out (see `FlowWriter`). Taken out are operators that
         * build and paint paths, that show text and that draw pictures; what sets something
         * up – colours, fonts, positions, `q` and `Q`, `BT` and `ET` – stays in every copy.
         * So only the latter count. The operators that take text to the next line while
         * showing it count for what is left of them when their text is taken out (`'` leaves
         * `T*`, `"` leaves `Tw`, `Tc` and `T*`); a picture or form that is taken out leaves a
         * point marked [GAP_TAG], and counts as that does.
         *
         * Nothing inside what this app added to the content counts ([StreamContext.inOwn]):
         * such a block is dropped from a copy that has nothing of it left.
         */
        fun ticksOf(operator: String): Int = when (operator) {
            "m", "l", "c", "v", "y", "re", "h", "W", "W*",
            "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n",
            "sh", "BI", "ID", "EI", "Tj", "TJ",
            "BMC", "BDC", "EMC", "DP",
            -> 0
            "\"" -> 3
            else -> 1
        }

        /** Brackets that carry no graphics state (and are reckoned with on their own). */
        private val STATELESS = hashSetOf("BT", "ET", "BMC", "BDC", "EMC")

        /** A line counts as running along or across the page when it strays less than this, in points. */
        private const val STRAIGHT = 0.05f

        /** A straight line of a path is kept as one of its sides ([Graphic.sides]) when it is longer than this, in points. */
        private const val SIDE = 1f

        /** No more sides than this are kept of one path: what has more is a drawing, and is known by the box around it. */
        const val MOST_SIDES = 6000

        /** More separate stretches of curves than this in one path are remembered as one. */
        private const val MAX_STRETCHES = 12

        /** Slack for the form clip test, in points. */
        private const val CLIP_TOLERANCE = 0.5f

        @Volatile
        private var glyphListCache: GlyphList? = null

        /** Adobe glyph list plus PDFBox's additional names, as used by PDFTextStripper. */
        private fun glyphList(): GlyphList {
            glyphListCache?.let { return it }
            synchronized(this) {
                glyphListCache?.let { return it }
                val path = "com/tom_roush/pdfbox/resources/glyphlist/additional.txt"
                val list = try {
                    val input = if (PDFBoxResourceLoader.isReady()) {
                        PDFBoxResourceLoader.getStream(path)
                    } else {
                        GlyphList::class.java.getResourceAsStream("/$path")
                    }
                    if (input != null) input.use { GlyphList(GlyphList.getAdobeGlyphList(), it) } else GlyphList.getAdobeGlyphList()
                } catch (_: Exception) {
                    GlyphList.getAdobeGlyphList()
                }
                glyphListCache = list
                return list
            }
        }

        /**
         * Normalises the Unicode value of a glyph for use as text:
         *  - Latin ligatures (\uFB01, \uFB02, …) are expanded so searching and editing see plain letters,
         *  - a soft hyphen is a *visible* hyphen in PDF content,
         *  - non-breaking and other exotic spaces become ordinary spaces,
         *  - control characters carry no text.
         */
        fun cleanText(raw: String): String {
            var needsWork = false
            for (ch in raw) {
                if (ch < ' ' || ch == '\u007F' || ch == '\u00A0' || ch == '\u00AD' ||
                    ch in '\u2000'..'\u200F' || ch in '\u2028'..'\u202F' || ch == '\u3000' ||
                    ch in '\uFB00'..'\uFB06' || ch == '\uFEFF' || ch in '\u0080'..'\u009F'
                ) {
                    needsWork = true
                    break
                }
            }
            if (!needsWork) return raw
            val sb = StringBuilder(raw.length + 2)
            for (ch in raw) {
                when {
                    ch == '\t' || ch == '\n' || ch == '\r' -> sb.append(' ')
                    ch < ' ' || ch == '\u007F' || ch in '\u0080'..'\u009F' -> {}
                    ch == '\u00A0' || ch in '\u2000'..'\u200A' || ch == '\u202F' || ch == '\u3000' -> sb.append(' ')
                    ch == '\u00AD' -> sb.append('-')
                    ch in '\u200B'..'\u200F' || ch in '\u2028'..'\u202E' || ch == '\uFEFF' -> {}
                    ch in '\uFB00'..'\uFB06' -> sb.append(Normalizer.normalize(ch.toString(), Normalizer.Form.NFKC))
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }
    }
}
