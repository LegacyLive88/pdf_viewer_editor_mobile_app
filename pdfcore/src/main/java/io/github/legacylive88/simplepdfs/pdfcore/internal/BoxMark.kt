package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Ticks a box that is drawn on a page, and clears one.
 *
 * A form that was printed to PDF, scanned, or laid out in a word processor has boxes to tick
 * that are nothing but four lines – there is no form field behind them. Ticking such a box
 * means drawing a tick into it, and that is what this does: the tick becomes part of the
 * page's content, like a signature placed with [ImageStamp], and every viewer and printer
 * shows it.
 *
 * Clearing a box works in two ways. A tick that this app drew is taken off the page again,
 * and the page is as it was before. A mark that came with the document – printed, or drawn
 * by other software – cannot be told from the rest of the page with any certainty, so it is
 * covered instead: with a patch in the colour of the paper inside the box. The mark is still
 * in the file then, underneath.
 */
internal object BoxMark {

    /** The marked-content tags that say what a stream of this app draws. */
    const val TICK_TAG = "LSPTick"
    const val COVER_TAG = "LSPCover"

    /**
     * The tick, in a square of side 1 with y running down: from the short stroke's start to
     * the corner at the bottom and up to the end of the long stroke.
     */
    private val TICK = floatArrayOf(0.20f, 0.54f, 0.40f, 0.75f, 0.81f, 0.24f)

    /** Width of its line, as a share of the square's side. */
    private const val TICK_WIDTH = 0.115f

    /**
     * The square the tick is drawn in: as large as fits into [box] (display space), in its
     * middle. A box that is wider than high gets a tick as high as it is, not a stretched one.
     */
    fun tickSquare(box: Quad): Quad {
        val side = min(box.right - box.left, box.bottom - box.top)
        val left = (box.left + box.right - side) / 2f
        val top = (box.top + box.bottom - side) / 2f
        return Quad(left, top, left + side, top, left + side, top + side, left, top + side)
    }

    /** Draws a tick into [box] (display space, upright as the page is displayed). */
    fun tick(doc: PDDocument, page: PDPage, geom: PageGeometry, box: Quad): COSStream {
        val square = tickSquare(box)
        val side = square.right - square.left
        val d2u = geom.displayToUser
        val text = StringBuilder()
        text.append('/').append(TICK_TAG).append(" BMC\nq\n0 G\n")
        text.append(ContentAppend.number((TICK_WIDTH * side).toDouble())).append(" w\n1 J\n1 j\n[] 0 d\n")
        for (i in 0 until 3) {
            val x = (square.left + TICK[2 * i] * side).toDouble()
            val y = (square.top + TICK[2 * i + 1] * side).toDouble()
            text.append(ContentAppend.number(d2u.x(x, y))).append(' ').append(ContentAppend.number(d2u.y(x, y)))
            text.append(if (i == 0) " m\n" else " l\n")
        }
        text.append("S\nQ\nEMC\n")
        return ContentAppend.behind(doc, page, text.toString())
    }

    /**
     * Covers [box] (display space) with the colour [rgb] (`0xRRGGBB`).
     *
     * @param radius how far the corners of the patch are rounded, in points: a box whose
     *   corners are rounded has its outline where a square patch has its corners
     */
    fun cover(doc: PDDocument, page: PDPage, geom: PageGeometry, box: Quad, rgb: Int, radius: Float = 0f): COSStream {
        val d2u = geom.displayToUser
        val text = StringBuilder()
        text.append('/').append(COVER_TAG).append(" BMC\nq\n")
        for (shift in intArrayOf(16, 8, 0)) {
            text.append(ContentAppend.number(((rgb shr shift) and 0xFF) / 255.0)).append(' ')
        }
        text.append("rg\n")
        fun point(x: Float, y: Float) {
            text.append(ContentAppend.number(d2u.x(x.toDouble(), y.toDouble()))).append(' ')
            text.append(ContentAppend.number(d2u.y(x.toDouble(), y.toDouble())))
        }
        val r = coverRadius(box, radius)
        if (r <= 0f) {
            // Every corner, and the middle of every side. The corners alone would describe
            // the same patch – but a shape of four straight sides is what renderers look
            // out for. PDFium (Android, Chrome) draws one on whole pixels and makes it up to
            // a pixel larger on one side for that, and the pixel it takes is the inner edge
            // of the line of the box: on a phone's screen, a fine line lost four tenths of
            // its ink that way. With points in between, the patch is a shape like any other
            // and is drawn where it is, with a soft edge (see [COVER_POINTS]; what renderers
            // make of it is measured by the cross check).
            val midX = (box.left + box.right) / 2f
            val midY = (box.top + box.bottom) / 2f
            val xs = floatArrayOf(box.left, midX, box.right, box.right, box.right, midX, box.left, box.left)
            val ys = floatArrayOf(box.top, box.top, box.top, midY, box.bottom, box.bottom, box.bottom, midY)
            for (i in 0 until COVER_POINTS) {
                point(xs[i], ys[i])
                text.append(if (i == 0) " m\n" else " l\n")
            }
        } else {
            // Clockwise as displayed, from the end of the top left corner: a side, then the
            // corner after it as a quarter of a circle (which a curve of this kind follows to
            // within a fortieth of a percent of the radius).
            val k = r * (1f - ARC)
            fun corner(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
                point(x1, y1); text.append(' '); point(x2, y2); text.append(' '); point(x3, y3); text.append(" c\n")
            }
            point(box.left + r, box.top); text.append(" m\n")
            point(box.right - r, box.top); text.append(" l\n")
            corner(box.right - k, box.top, box.right, box.top + k, box.right, box.top + r)
            point(box.right, box.bottom - r); text.append(" l\n")
            corner(box.right, box.bottom - k, box.right - k, box.bottom, box.right - r, box.bottom)
            point(box.left + r, box.bottom); text.append(" l\n")
            corner(box.left + k, box.bottom, box.left, box.bottom - k, box.left, box.bottom - r)
            point(box.left, box.top + r); text.append(" l\n")
            corner(box.left, box.top + k, box.left + k, box.top, box.left + r, box.top)
        }
        text.append("h\nf\nQ\nEMC\n")
        return ContentAppend.behind(doc, page, text.toString())
    }

    /** How far the corners of a patch over [box] are rounded when [radius] is asked for: no further than into a circle. */
    fun coverRadius(box: Quad, radius: Float): Float {
        if (!(radius >= MIN_RADIUS)) return 0f
        return min(radius, min(box.right - box.left, box.bottom - box.top) / 2f)
    }

    /**
     * How many points the outline of a patch without rounded corners has. Five or fewer – a
     * rectangle said in the usual ways – and renderers treat the patch as a rectangle, which
     * they draw on whole pixels.
     */
    const val COVER_POINTS = 8

    /** Rounding of less than this many points is not worth a curve: it is within the line of the box. */
    private const val MIN_RADIUS = 0.3f

    /** Where the control points of a curve lie that draws a quarter of a circle, as a share of the radius. */
    private const val ARC = 0.5522848f

    /**
     * A tick of this app in the content of a page.
     *
     * @property square the square the tick is in (display space)
     * @property stream the content stream that draws it and nothing else; null when it has
     *   become part of a longer stream (an edit of the page's text writes the content anew,
     *   as one stream), where it is the tokens [from] to [to] of the page's content
     * @property block the block of moved content it is in, when an edit of the text above
     *   moved it along with its box (see `FlowWriter`); [from] and [to] are then tokens of
     *   [form], the form that block draws
     */
    class OwnTick(
        val square: Quad, val stream: COSStream?, val from: Int, val to: Int,
        val block: FlowBlock? = null, val form: COSStream? = null,
    )

    /**
     * The tick this app drew into [box] last, if there is one.
     *
     * Being "one of ours" is not taken on trust from the tag: a tick qualifies only if it
     * says, operator for operator, what [tick] writes and nothing else. Then taking it off
     * the page takes away a tick and nothing but a tick.
     *
     * @param pt the page as it was read, for the blocks of moved content it has; without it
     *   a tick that was moved with its box is not found
     */
    fun ownTick(page: PDPage, geom: PageGeometry, box: Quad, pt: PageText? = null): OwnTick? {
        // 1. A stream of its own, as it is written: the usual case, and the cheap one.
        val streams = ContentAppend.streams(page)
        for (i in streams.indices.reversed()) {
            val stream = streams[i]
            // a tick is a few dozen bytes; anything long is something else
            if (stream.getLong(COSName.LENGTH, 0L) > 400L) continue
            if (stream.getDictionaryObject(COSName.FILTER) != null) continue
            val tokens = try {
                PDFStreamParser(stream.createInputStream().use { it.readBytes() }).also { it.parse() }.tokens
            } catch (_: Exception) {
                continue
            }
            val match = matchTick(tokens, 0) ?: continue
            if (match.second != tokens.size - 1) continue
            val square = squareOf(match.first, geom, box) ?: continue
            return OwnTick(square, stream, -1, -1)
        }
        // 2. Somewhere in the content, after it was written anew.
        val tokens = try {
            PDFStreamParser(page).also { it.parse() }.tokens
        } catch (_: Exception) {
            return null
        }
        lastTickIn(tokens, geom, box, 0.0, 0.0)?.let { return OwnTick(it.first, null, it.second, it.third) }
        // 3. In content that an edit of the page's text moved – the box went down or up the
        // page, and its tick with it. There the tick stands in the form that a block of
        // moved content draws, worded as it was written, and is drawn as far from where it
        // was written as the block says.
        if (pt == null || pt.flows.isEmpty() || !ContentEnd.of(page).clean) return null
        for (block in pt.flows.sortedByDescending { it.markOp }) {
            val form = pt.contexts.getOrNull(block.ctx)?.stream ?: continue
            if (form.getItem(COSName.MATRIX) != null) continue
            val inner = try {
                ContentTokens.parse(form)
            } catch (_: Exception) {
                continue
            }
            val hit = lastTickIn(inner, geom, box, block.tx.toDouble(), block.ty.toDouble()) ?: continue
            return OwnTick(hit.first, null, hit.second, hit.third, block, form)
        }
        return null
    }

    /**
     * The last tick of this app among [tokens] that is in [box], when what the tokens draw
     * is drawn moved by ([tx], [ty]) in the page's own coordinates: its square, and its
     * first and last token.
     */
    private fun lastTickIn(tokens: List<Any>, geom: PageGeometry, box: Quad, tx: Double, ty: Double): Triple<Quad, Int, Int>? {
        var found: Triple<Quad, Int, Int>? = null
        // Whether the coordinates in force may be other than the page's own: a tick of this
        // app is always written in those, so one that is found elsewhere is not one.
        var moved = false
        val saved = ArrayList<Boolean>()
        var i = 0
        while (i < tokens.size) {
            val token = tokens[i]
            if (token is Operator) {
                when (token.name) {
                    "q" -> saved.add(moved)
                    "Q" -> if (saved.isNotEmpty()) moved = saved.removeAt(saved.size - 1)
                    "cm" -> moved = true
                }
            } else if (token is COSName && token.name == TICK_TAG && !moved) {
                val match = matchTick(tokens, i)
                if (match != null) {
                    val points = match.first
                    for (k in 0 until 3) {
                        points[2 * k] += tx
                        points[2 * k + 1] += ty
                    }
                    squareOf(points, geom, box)?.let { found = Triple(it, i, match.second) }
                    i = match.second
                }
            }
            i++
        }
        return found
    }

    /** Takes a tick that [ownTick] found off the page. */
    fun removeTick(doc: PDDocument, page: PDPage, tick: OwnTick) {
        if (tick.stream != null) {
            ContentAppend.remove(page, tick.stream)
            return
        }
        val block = tick.block
        if (block != null) {
            // The form of the block is drawn by this page only, but it is part of what was
            // saved before: it is left as it is, and the block is given a copy without the tick.
            val form = tick.form ?: throw PdfEditException(PdfEditException.Reason.FAILED, "Form stream missing")
            val inner = ContentTokens.parse(form)
            val rest = ArrayList<Any>(inner.size)
            for (i in inner.indices) if (i < tick.from || i > tick.to) rest.add(inner[i])
            val tokens = ArrayList<Any>(ContentTokens.parse(page))
            val opAt = ArrayList<Int>()
            for ((i, token) in tokens.withIndex()) if (token is Operator) opAt.add(i)
            val name = opAt.getOrNull(block.doOp)?.let { it - 1 } ?: -1
            val first = opAt.getOrNull(block.markOp)?.let { it - 1 } ?: -1
            val last = opAt.getOrNull(block.endOp) ?: -1
            if (first < 0 || name <= first || last <= name || tokens[name] !is COSName) {
                throw PdfEditException(PdfEditException.Reason.FAILED, "The content of the page is not as it was read")
            }
            val resources = ResourceEditor(page.resources?.cosObject)
            if (ContentTokens.draws(rest)) {
                tokens[name] = resources.add(COSName.XOBJECT, ParagraphEditor.XOBJECT_PREFIX, ContentTokens.copyForm(doc, form, rest))
            } else {
                // the tick was all the block drew
                for (i in last downTo first) tokens.removeAt(i)
            }
            PageContent(doc, page, tokens, resources).install()
            return
        }
        val tokens = PDFStreamParser(page).also { it.parse() }.tokens
        val kept = ArrayList<Any>(tokens.size)
        for (i in tokens.indices) if (i < tick.from || i > tick.to) kept.add(tokens[i])
        val stream = doc.document.createCOSStream()
        stream.createOutputStream(COSName.FLATE_DECODE).use { ContentStreamWriter(it).writeTokens(kept) }
        page.cosObject.setItem(COSName.CONTENTS, stream)
    }

    /**
     * The square of a tick with these three points (user space), if it is an upright tick as
     * [tick] draws it and has its middle in [box].
     */
    private fun squareOf(points: DoubleArray, geom: PageGeometry, box: Quad): Quad? {
        val u2d = geom.userToDisplay
        val xs = FloatArray(3) { u2d.x(points[2 * it], points[2 * it + 1]).toFloat() }
        val ys = FloatArray(3) { u2d.y(points[2 * it], points[2 * it + 1]).toFloat() }
        // the long stroke tells how large the square is: the tick is always drawn the same
        val side = distance(xs[1], ys[1], xs[2], ys[2]) / distance(TICK[2], TICK[3], TICK[4], TICK[5])
        if (!(side > 0.5f)) return null
        val left = xs[1] - TICK[2] * side
        val top = ys[1] - TICK[3] * side
        val cx = left + side / 2f
        val cy = top + side / 2f
        if (cx < box.left || cx > box.right || cy < box.top || cy > box.bottom) return null
        val slack = 0.05f * side + 0.01f
        for (i in intArrayOf(0, 2)) {
            if (abs(xs[i] - (left + TICK[2 * i] * side)) > slack || abs(ys[i] - (top + TICK[2 * i + 1] * side)) > slack) return null
        }
        return Quad(left, top, left + side, top, left + side, top + side, left, top + side)
    }

    private fun abs(v: Float) = kotlin.math.abs(v)

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        return sqrt(dx * dx + dy * dy)
    }

    /** What [tick] writes, token for token: a name, operators by name, "#" for a number, "[]" for an empty list. */
    private val TICK_TOKENS = arrayOf(
        "/", "BMC", "q", "#", "G", "#", "w", "#", "J", "#", "j", "[]", "#", "d",
        "#", "#", "m", "#", "#", "l", "#", "#", "l", "S", "Q", "EMC",
    )

    /**
     * If the tokens from [start] on are a tick as [tick] writes it: its three points (user
     * space) and the index of its last token.
     */
    private fun matchTick(tokens: List<Any>, start: Int): Pair<DoubleArray, Int>? {
        if (start + TICK_TOKENS.size > tokens.size) return null
        val numbers = ArrayList<Double>(11)
        for (k in TICK_TOKENS.indices) {
            val token = tokens[start + k]
            val ok = when (val wanted = TICK_TOKENS[k]) {
                "/" -> token is COSName && token.name == TICK_TAG
                "#" -> token is COSNumber && numbers.add(token.doubleValue())
                "[]" -> token is COSArray && token.size() == 0
                else -> token is Operator && token.name == wanted
            }
            if (!ok) return null
        }
        // grey, width, cap, join, dash phase, then the three points
        if (numbers[0] != 0.0 || numbers[2] != 1.0 || numbers[3] != 1.0) return null
        return Pair(DoubleArray(6) { numbers[5 + it] }, start + TICK_TOKENS.size - 1)
    }

    // ---------------------------------------------------------------------------------------------
    // What the result should look like
    // ---------------------------------------------------------------------------------------------

    /**
     * The tick as a picture of [side] × [side] pixels, black where the line is and clear
     * elsewhere: what a page must show in the tick's square once it is drawn there. This is
     * for the check of the result (see `PlacedPicture`), which compares pictures; the page
     * itself gets lines, which stay sharp at any size.
     */
    fun tickPicture(side: Int = 96): StampImage {
        val pixels = IntArray(side * side)
        val half = TICK_WIDTH * side / 2f
        val px = FloatArray(3) { TICK[2 * it] * side }
        val py = FloatArray(3) { TICK[2 * it + 1] * side }
        for (y in 0 until side) {
            for (x in 0 until side) {
                val cx = x + 0.5f
                val cy = y + 0.5f
                val d = min(toSegment(cx, cy, px[0], py[0], px[1], py[1]), toSegment(cx, cy, px[1], py[1], px[2], py[2]))
                // one pixel of soft edge, as a renderer draws it
                val cover = (half - d + 0.5f).coerceIn(0f, 1f)
                pixels[y * side + x] = ((cover * 255f + 0.5f).toInt() shl 24)
            }
        }
        return StampImage(side, side, pixels)
    }

    /**
     * A patch of one colour as a picture, for the same check.
     *
     * @param box the patch, for its shape; only needed with [radius]
     * @param radius how far its corners are rounded, in the units of [box]
     */
    fun coverPicture(rgb: Int, box: Quad? = null, radius: Float = 0f): StampImage {
        val colour = 0xFF000000.toInt() or (rgb and 0xFFFFFF)
        val r = if (box == null) 0f else coverRadius(box, radius)
        if (box == null || r <= 0f) return StampImage(2, 2, intArrayOf(colour, colour, colour, colour))
        // Rounded: the corners of the picture are clear, so that what was there before is
        // expected to show in them still.
        val across = box.right - box.left
        val down = box.bottom - box.top
        val scale = COVER_SIDE / max(across, down)
        val width = max(2, (across * scale + 0.5f).toInt())
        val height = max(2, (down * scale + 0.5f).toInt())
        val rx = r * width / across
        val ry = r * height / down
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val cx = x + 0.5f
                val cy = y + 0.5f
                // how far into a corner's square this pixel is, as a share of the rounding
                val u = if (cx < rx) (rx - cx) / rx else if (cx > width - rx) (cx - (width - rx)) / rx else 0f
                val v = if (cy < ry) (ry - cy) / ry else if (cy > height - ry) (cy - (height - ry)) / ry else 0f
                // one pixel of soft edge, as a renderer draws it
                val cover = if (u <= 0f || v <= 0f) 1f else ((1f - sqrt(u * u + v * v)) * min(rx, ry) + 0.5f).coerceIn(0f, 1f)
                pixels[y * width + x] = ((cover * 255f + 0.5f).toInt() shl 24) or (rgb and 0xFFFFFF)
            }
        }
        return StampImage(width, height, pixels)
    }

    /** Pixels along the longer side of the picture of a rounded patch. */
    private const val COVER_SIDE = 96f

    private fun toSegment(x: Float, y: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val length = dx * dx + dy * dy
        val t = if (length <= 0f) 0f else max(0f, min(1f, ((x - x1) * dx + (y - y1) * dy) / length))
        return distance(x, y, x1 + t * dx, y1 + t * dy)
    }
}
