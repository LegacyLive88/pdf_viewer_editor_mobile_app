package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.render.BoxFinder
import java.io.DataInputStream
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A picture of part of a page, for the tests of what the app sees in pictures.
 *
 * @property left where in the page the picture begins, in points as the page is displayed
 * @property across pixels per point across the page
 * @property down pixels per point down the page (a renderer fits a page into whole pixels,
 *   so the two differ by a hair)
 */
class PagePicture(
    val width: Int, val height: Int, val left: Float, val top: Float, val across: Float, val down: Float, val pixels: IntArray,
) {
    /** The scale the picture was made for. */
    val scale: Float get() = Math.round(across).toFloat()

    /** A box as [BoxFinder] found it, in points of the page. */
    class Box(
        val left: Float, val top: Float, val right: Float, val bottom: Float, val marked: Boolean, val paper: Int,
        /** How far its corners are rounded: the radius, in points. */
        val corner: Float = 0f,
    ) {
        override fun toString(): String = "box($left, $top – $right, $bottom${if (marked) ", marked" else ""})"
    }

    /**
     * Looks for a box where the page is tapped at ([x], [y]) (points of the page), the way
     * the app does: in the part of the picture around the tap that it would have drawn.
     *
     * @param reach how far from the tap a box may be, in points
     */
    fun boxAt(x: Float, y: Float, reach: Float = 0f): Box? {
        val margin = BoxFinder.margin(reach)
        val x0 = max(0, floor((x - margin - left) * across).toInt())
        val y0 = max(0, floor((y - margin - top) * down).toInt())
        val x1 = min(width, ceil((x + margin - left) * across).toInt())
        val y1 = min(height, ceil((y + margin - top) * down).toInt())
        if (x1 <= x0 || y1 <= y0) return null
        val w = x1 - x0
        val h = y1 - y0
        val part = IntArray(w * h)
        for (row in 0 until h) System.arraycopy(pixels, (y0 + row) * width + x0, part, row * w, w)
        val found = BoxFinder.find(part, w, h, scale, (x - left) * across - x0, (y - top) * down - y0, reach * scale) ?: return null
        fun pageX(px: Float) = left + (x0 + px) / across
        fun pageY(py: Float) = top + (y0 + py) / down
        return Box(pageX(found.left), pageY(found.top), pageX(found.right), pageY(found.bottom), found.marked, found.paper, found.corner / across)
    }

    /** The colour at a place of the page (points). */
    fun colourAt(x: Float, y: Float): Int = pixels[((y - top) * down).toInt() * width + ((x - left) * across).toInt()] and 0xFFFFFF

    companion object {
        /** A picture that `tools/render_boxes.py` made with PDFium. */
        fun load(name: String): PagePicture {
            val stream = PagePicture::class.java.classLoader!!.getResourceAsStream("pictures/$name.px.gz")
                ?: throw IllegalArgumentException("no picture called $name")
            DataInputStream(GZIPInputStream(stream.buffered())).use { input ->
                val width = input.readInt()
                val height = input.readInt()
                val left = input.readFloat()
                val top = input.readFloat()
                val across = input.readFloat()
                val down = input.readFloat()
                val bytes = ByteArray(width * height * 3)
                input.readFully(bytes)
                val pixels = IntArray(width * height) { i ->
                    (0xFF shl 24) or ((bytes[3 * i].toInt() and 0xFF) shl 16) or ((bytes[3 * i + 1].toInt() and 0xFF) shl 8) or
                        (bytes[3 * i + 2].toInt() and 0xFF)
                }
                return PagePicture(width, height, left, top, across, down, pixels)
            }
        }
    }
}

/**
 * A sheet to draw test pictures on. Shapes are given in points and drawn with soft edges, as
 * a renderer draws them: every pixel takes the share of the shape that falls on it.
 *
 * A sheet is a whole page that begins at (0, 0), or ([part]) any part of one.
 *
 * @property width pixels across
 * @property across pixels per point across the sheet
 * @property down pixels per point down the sheet
 * @property originX where the sheet begins, in points
 */
class Sheet private constructor(
    val width: Int, val height: Int, val across: Float, val down: Float, private val originX: Float, private val originY: Float, paper: Int,
) {
    /**
     * A sheet of this many points, beginning at (0, 0).
     *
     * @param scale pixels per point
     */
    constructor(widthPoints: Float, heightPoints: Float, scale: Float = BoxFinder.SCALE, paper: Int = 0xFFFFFF) :
        this(ceil(widthPoints * scale).toInt(), ceil(heightPoints * scale).toInt(), scale, scale, 0f, 0f, paper)

    /** The scale the sheet was made for. */
    val scale: Float get() = across

    private val red = FloatArray(width * height) { ((paper shr 16) and 0xFF).toFloat() }
    private val green = FloatArray(width * height) { ((paper shr 8) and 0xFF).toFloat() }
    private val blue = FloatArray(width * height) { (paper and 0xFF).toFloat() }

    /** Where in the page the middle of a pixel is, in points. */
    fun pointX(px: Int): Float = originX + (px + 0.5f) / across
    fun pointY(py: Int): Float = originY + (py + 0.5f) / down

    /** Gives one pixel a colour (`0xRRGGBB`). */
    fun put(px: Int, py: Int, colour: Int) {
        val i = py * width + px
        red[i] = ((colour shr 16) and 0xFF).toFloat()
        green[i] = ((colour shr 8) and 0xFF).toFloat()
        blue[i] = (colour and 0xFF).toFloat()
    }

    /** Samples per pixel and direction when working out how much of a pixel a shape covers. */
    private val fine = 4

    /**
     * Paints every place for which [inside] holds (points) with [colour]; only the part of
     * the sheet from ([x0], [y0]) to ([x1], [y1]) is looked at.
     */
    fun paint(x0: Float, y0: Float, x1: Float, y1: Float, colour: Int, inside: (Float, Float) -> Boolean) {
        val px0 = max(0, floor((x0 - originX) * across).toInt() - 1)
        val py0 = max(0, floor((y0 - originY) * down).toInt() - 1)
        val px1 = min(width, ceil((x1 - originX) * across).toInt() + 1)
        val py1 = min(height, ceil((y1 - originY) * down).toInt() + 1)
        val r = ((colour shr 16) and 0xFF).toFloat()
        val g = ((colour shr 8) and 0xFF).toFloat()
        val b = (colour and 0xFF).toFloat()
        for (py in py0 until py1) for (px in px0 until px1) {
            var hits = 0
            for (sy in 0 until fine) for (sx in 0 until fine) {
                if (inside(originX + (px + (sx + 0.5f) / fine) / across, originY + (py + (sy + 0.5f) / fine) / down)) hits++
            }
            if (hits == 0) continue
            val share = hits.toFloat() / (fine * fine)
            val i = py * width + px
            red[i] += (r - red[i]) * share
            green[i] += (g - green[i]) * share
            blue[i] += (b - blue[i]) * share
        }
    }

    /** A filled rectangle. */
    fun block(left: Float, top: Float, right: Float, bottom: Float, colour: Int = 0) =
        paint(left, top, right, bottom, colour) { x, y -> x >= left && x < right && y >= top && y < bottom }

    /**
     * The outline of a box whose inside is left…bottom: a line of the given width around it,
     * with corners rounded by [radius] (of the inside), turned by [degrees] about its middle.
     */
    fun frame(left: Float, top: Float, right: Float, bottom: Float, line: Float, colour: Int = 0, radius: Float = 0f, degrees: Float = 0f) {
        val cx = (left + right) / 2
        val cy = (top + bottom) / 2
        val halfW = (right - left) / 2
        val halfH = (bottom - top) / 2
        val c = cos(Math.toRadians(degrees.toDouble())).toFloat()
        val s = sin(Math.toRadians(degrees.toDouble())).toFloat()
        val grow = line + (halfW + halfH) * abs(s) + 1f
        paint(left - grow, top - grow, right + grow, bottom + grow, colour) { x, y ->
            // back into the box's own, upright coordinates
            val dx = (x - cx) * c + (y - cy) * s
            val dy = -(x - cx) * s + (y - cy) * c
            // how far outside the (rounded) inside this place is
            val qx = abs(dx) - (halfW - radius)
            val qy = abs(dy) - (halfH - radius)
            val outside = sqrt(max(qx, 0f) * max(qx, 0f) + max(qy, 0f) * max(qy, 0f)) + min(max(qx, qy), 0f) - radius
            outside >= 0f && outside < line
        }
    }

    /** A straight stroke from one place to another. */
    fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, pen: Float, colour: Int = 0) {
        val dx = x2 - x1
        val dy = y2 - y1
        val length2 = dx * dx + dy * dy
        paint(min(x1, x2) - pen, min(y1, y2) - pen, max(x1, x2) + pen, max(y1, y2) + pen, colour) { x, y ->
            val t = if (length2 == 0f) 0f else (((x - x1) * dx + (y - y1) * dy) / length2).coerceIn(0f, 1f)
            val ox = x - (x1 + t * dx)
            val oy = y - (y1 + t * dy)
            ox * ox + oy * oy <= pen * pen / 4
        }
    }

    /** A ring: the outline of a circle (or, with two radii, of an oval) whose inside has the radii given. */
    fun ring(cx: Float, cy: Float, radiusX: Float, line: Float, colour: Int = 0, radiusY: Float = radiusX) {
        val grow = line + 1f
        paint(cx - radiusX - grow, cy - radiusY - grow, cx + radiusX + grow, cy + radiusY + grow, colour) { x, y ->
            val inner = ((x - cx) / radiusX).let { it * it } + ((y - cy) / radiusY).let { it * it }
            val outer = ((x - cx) / (radiusX + line)).let { it * it } + ((y - cy) / (radiusY + line)).let { it * it }
            inner >= 1f && outer < 1f
        }
    }

    /** A filled circle. */
    fun dot(cx: Float, cy: Float, radius: Float, colour: Int = 0) =
        paint(cx - radius, cy - radius, cx + radius, cy + radius, colour) { x, y -> (x - cx) * (x - cx) + (y - cy) * (y - cy) <= radius * radius }

    /** A tick as a pen makes it, inside the box left…bottom. */
    fun tick(left: Float, top: Float, right: Float, bottom: Float, pen: Float = 1f, colour: Int = 0) {
        val w = right - left
        val h = bottom - top
        stroke(left + 0.2f * w, top + 0.55f * h, left + 0.4f * w, top + 0.75f * h, pen, colour)
        stroke(left + 0.4f * w, top + 0.75f * h, left + 0.8f * w, top + 0.25f * h, pen, colour)
    }

    /** A cross from corner to corner of the box left…bottom. */
    fun cross(left: Float, top: Float, right: Float, bottom: Float, pen: Float = 0.8f, colour: Int = 0) {
        stroke(left, top, right, bottom, pen, colour)
        stroke(left, bottom, right, top, pen, colour)
    }

    /** The grain of a scan: every pixel a little lighter or darker, by [amount] at most. Always the same for the same [seed]. */
    fun grain(amount: Int, seed: Int = 1) {
        var state = seed * 7919 + 17
        fun next(): Int {
            state = state * 1103515245 + 12345
            return ((state ushr 16) and 0x7FFF) % (2 * amount + 1) - amount
        }
        for (i in red.indices) {
            val d = next()
            red[i] = (red[i] + d).coerceIn(0f, 255f)
            green[i] = (green[i] + d).coerceIn(0f, 255f)
            blue[i] = (blue[i] + d).coerceIn(0f, 255f)
        }
    }

    /** The pixels of the sheet, row after row, as `0xFFRRGGBB`. */
    fun pixels(): IntArray = IntArray(width * height) { i ->
        (0xFF shl 24) or ((red[i] + 0.5f).toInt().coerceIn(0, 255) shl 16) or ((green[i] + 0.5f).toInt().coerceIn(0, 255) shl 8) or
            (blue[i] + 0.5f).toInt().coerceIn(0, 255)
    }

    /** The picture, with nothing of the page around it. */
    fun picture(): PagePicture = PagePicture(width, height, originX, originY, across, down, pixels())

    companion object {
        /**
         * A sheet for part of a page: [width] × [height] pixels, of which the first is the
         * pixel ([firstX], [firstY]) of the whole page drawn at [across] and [down] pixels
         * per point.
         */
        fun part(width: Int, height: Int, across: Float, down: Float, firstX: Float, firstY: Float, paper: Int = 0xFFFFFF): Sheet =
            Sheet(width, height, across, down, firstX / across, firstY / down, paper)
    }
}
