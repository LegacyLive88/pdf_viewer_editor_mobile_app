package io.github.legacylive88.simplepdfs

import android.graphics.Bitmap
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * How a page of a PDF lies on the screen, worked out here from the file with PDFBox and
 * nothing of the app: where a place of the page's own coordinates ("user space", y running
 * up, from the corner the file says) is on the page as it is displayed (points, y running
 * down from the top left, after the page was turned the way the file says).
 */
class DisplayedPage(page: PDPage) {
    private val box = page.cropBox
    private val turn = ((page.rotation % 360) + 360) % 360

    /** Size of the page as it is displayed, in points. */
    val width: Float = if (turn % 180 == 0) box.width else box.height
    val height: Float = if (turn % 180 == 0) box.height else box.width

    fun x(ux: Float, uy: Float): Float = when (turn) {
        90 -> uy - box.lowerLeftY
        180 -> box.upperRightX - ux
        270 -> box.upperRightY - uy
        else -> ux - box.lowerLeftX
    }

    fun y(ux: Float, uy: Float): Float = when (turn) {
        90 -> ux - box.lowerLeftX
        180 -> uy - box.lowerLeftY
        270 -> box.upperRightX - ux
        else -> box.upperRightY - uy
    }
}

/**
 * Something that the content of a page draws: an outline or a filled shape, in points as the
 * page is displayed.
 *
 * @property tag the marked content it is part of ("LSPTick" for a tick of this app), or null
 * @property outlines the corners of each of its outlines, x and y in turn
 * @property filled a filled shape; otherwise lines of [pen] points
 * @property colour `0xRRGGBB`
 * @property curves how many of its sides are curves
 */
class DrawnShape(
    val tag: String?, val outlines: List<FloatArray>, val closed: List<Boolean>, val filled: Boolean, val pen: Float, val colour: Int,
    val curves: Int,
) {
    val left: Float get() = outlines.minOf { o -> (o.indices step 2).minOf { o[it] } }
    val right: Float get() = outlines.maxOf { o -> (o.indices step 2).maxOf { o[it] } }
    val top: Float get() = outlines.minOf { o -> (1 until o.size step 2).minOf { o[it] } }
    val bottom: Float get() = outlines.maxOf { o -> (1 until o.size step 2).maxOf { o[it] } }

    override fun toString(): String =
        "${tag ?: "shape"}(%.2f, %.2f – %.2f, %.2f%s)".format(left, top, right, bottom, if (filled) ", filled #%06X".format(colour) else "")
}

/**
 * Reads what the content of a page draws with lines and filled shapes – boxes, ticks,
 * patches – and leaves out everything else (text, pictures, shadings, what is drawn through
 * other objects). That is all of what this app adds to a page when a box is ticked or
 * cleared, and all of what the test pages made in the tests consist of.
 *
 * It is a reader of its own: it shares no code with the app, so that what the app writes is
 * measured by something that does not repeat its mistakes.
 */
object DrawnShapes {

    /** How many straight pieces a curve is cut into. */
    private const val PIECES = 12

    private class State(var m: FloatArray, var fill: Int, var stroke: Int, var pen: Float) {
        fun copy() = State(m.clone(), fill, stroke, pen)
    }

    fun of(page: PDPage): List<DrawnShape> {
        val displayed = DisplayedPage(page)
        val tokens = PDFStreamParser(page).also { it.parse() }.tokens
        val shapes = ArrayList<DrawnShape>()
        var state = State(floatArrayOf(1f, 0f, 0f, 1f, 0f, 0f), 0, 0, 1f)
        val saved = ArrayList<State>()
        val tags = ArrayList<String>()
        val numbers = ArrayList<Float>()
        val names = ArrayList<String>()

        // the path that is being built: outlines in display space
        val outlines = ArrayList<ArrayList<Float>>()
        val closed = ArrayList<Boolean>()
        var curves = 0
        var currentX = 0f
        var currentY = 0f
        var startX = 0f
        var startY = 0f

        fun place(ux: Float, uy: Float): FloatArray {
            val m = state.m
            val x = ux * m[0] + uy * m[2] + m[4]
            val y = ux * m[1] + uy * m[3] + m[5]
            return floatArrayOf(displayed.x(x, y), displayed.y(x, y))
        }
        fun move(ux: Float, uy: Float) {
            outlines.add(ArrayList())
            closed.add(false)
            place(ux, uy).let { outlines.last().add(it[0]); outlines.last().add(it[1]) }
            currentX = ux; currentY = uy; startX = ux; startY = uy
        }
        fun line(ux: Float, uy: Float) {
            if (outlines.isEmpty()) return move(ux, uy)
            place(ux, uy).let { outlines.last().add(it[0]); outlines.last().add(it[1]) }
            currentX = ux; currentY = uy
        }
        fun curve(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            val x0 = currentX
            val y0 = currentY
            for (i in 1..PIECES) {
                val t = i.toFloat() / PIECES
                val u = 1f - t
                line(
                    u * u * u * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t * x3,
                    u * u * u * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t * y3,
                )
            }
            curves++
        }
        fun close() {
            if (outlines.isEmpty()) return
            closed[closed.size - 1] = true
            currentX = startX; currentY = startY
        }
        fun paint(fill: Boolean, stroke: Boolean) {
            if (outlines.isNotEmpty()) {
                val list = outlines.map { it.toFloatArray() }
                // how much the page's own scaling widens a line
                val m = state.m
                val widening = sqrt(abs(m[0] * m[3] - m[1] * m[2]))
                if (fill) shapes.add(DrawnShape(tags.lastOrNull(), list, closed.map { true }, true, 0f, state.fill, curves))
                if (stroke) shapes.add(DrawnShape(tags.lastOrNull(), list, ArrayList(closed), false, state.pen * widening, state.stroke, curves))
            }
            outlines.clear()
            closed.clear()
            curves = 0
        }
        fun colour(values: List<Float>): Int? {
            fun part(v: Float) = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            return when (values.size) {
                1 -> part(values[0]).let { (it shl 16) or (it shl 8) or it }
                3 -> (part(values[0]) shl 16) or (part(values[1]) shl 8) or part(values[2])
                4 -> {
                    val k = 1f - values[3]
                    (part((1f - values[0]) * k) shl 16) or (part((1f - values[1]) * k) shl 8) or part((1f - values[2]) * k)
                }
                else -> null
            }
        }

        for (token in tokens) {
            when (token) {
                is COSNumber -> numbers.add(token.floatValue())
                is COSName -> names.add(token.name)
                is Operator -> {
                    val n = numbers
                    when (token.name) {
                        "q" -> saved.add(state.copy())
                        "Q" -> if (saved.isNotEmpty()) state = saved.removeAt(saved.size - 1)
                        "cm" -> if (n.size == 6) {
                            val c = state.m
                            state.m = floatArrayOf(
                                n[0] * c[0] + n[1] * c[2], n[0] * c[1] + n[1] * c[3],
                                n[2] * c[0] + n[3] * c[2], n[2] * c[1] + n[3] * c[3],
                                n[4] * c[0] + n[5] * c[2] + c[4], n[4] * c[1] + n[5] * c[3] + c[5],
                            )
                        }
                        "w" -> if (n.size == 1) state.pen = n[0]
                        "g", "rg", "k", "sc", "scn" -> colour(n)?.let { state.fill = it }
                        "G", "RG", "K", "SC", "SCN" -> colour(n)?.let { state.stroke = it }
                        "m" -> if (n.size == 2) move(n[0], n[1])
                        "l" -> if (n.size == 2) line(n[0], n[1])
                        "c" -> if (n.size == 6) curve(n[0], n[1], n[2], n[3], n[4], n[5])
                        "v" -> if (n.size == 4) curve(currentX, currentY, n[0], n[1], n[2], n[3])
                        "y" -> if (n.size == 4) curve(n[0], n[1], n[2], n[3], n[2], n[3])
                        "h" -> close()
                        "re" -> if (n.size == 4) {
                            move(n[0], n[1]); line(n[0] + n[2], n[1]); line(n[0] + n[2], n[1] + n[3]); line(n[0], n[1] + n[3]); close()
                        }
                        "S" -> paint(fill = false, stroke = true)
                        "s" -> { close(); paint(fill = false, stroke = true) }
                        "f", "F", "f*" -> paint(fill = true, stroke = false)
                        "B", "B*" -> paint(fill = true, stroke = true)
                        "b", "b*" -> { close(); paint(fill = true, stroke = true) }
                        "n" -> paint(fill = false, stroke = false)
                        "BMC", "BDC" -> tags.add(names.firstOrNull() ?: "")
                        "EMC" -> if (tags.isNotEmpty()) tags.removeAt(tags.size - 1)
                    }
                    numbers.clear()
                    names.clear()
                }
                else -> Unit
            }
        }
        return shapes
    }

    fun of(file: File, pageIndex: Int): List<DrawnShape> = PDDocument.load(file).use { of(it.getPage(pageIndex)) }

    /** Draws [shape] on [sheet], whose points are the page's as it is displayed. */
    fun draw(shape: DrawnShape, sheet: Sheet) {
        if (shape.filled) {
            sheet.paint(shape.left, shape.top, shape.right, shape.bottom, shape.colour) { x, y ->
                var turns = 0
                for (o in shape.outlines) {
                    val count = o.size / 2
                    for (i in 0 until count) {
                        val ax = o[2 * i]
                        val ay = o[2 * i + 1]
                        val bx = o[2 * ((i + 1) % count)]
                        val by = o[2 * ((i + 1) % count) + 1]
                        val side = (bx - ax) * (y - ay) - (x - ax) * (by - ay)
                        if (ay <= y) {
                            if (by > y && side > 0f) turns++
                        } else if (by <= y && side < 0f) turns--
                    }
                }
                turns != 0
            }
        } else {
            // (a line is never thinner than a renderer can draw it)
            val pen = max(shape.pen, 1f / min(sheet.across, sheet.down))
            for ((k, o) in shape.outlines.withIndex()) {
                val count = o.size / 2
                val pieces = if (shape.closed[k]) count else count - 1
                for (i in 0 until pieces) {
                    val j = (i + 1) % count
                    sheet.stroke(o[2 * i], o[2 * i + 1], o[2 * j], o[2 * j + 1], pen, shape.colour)
                }
            }
        }
    }
}

/**
 * Stands in for what the device's renderer draws, in tests in which the app looks at the
 * picture of a page to see whether there is a box where it was tapped.
 *
 * A page shows, one on top of the other:
 * 1. the pictures of it that were made beforehand with a real renderer ([pictures]; where
 *    there is none, white paper), or else the lines and filled shapes of its content;
 * 2. what a test adds ([extra]);
 * 3. what the app has drawn on it since: ticks and patches, read from the file as it is now;
 * 4. the form's tick boxes, where the renderer is one that draws form fields ([drawsForm]).
 *
 * So a box that the app ticked is seen ticked when the app looks again – because the file
 * says so, not because the test does.
 *
 * @param pictures pictures of parts of pages, by page number
 */
class PagePainter(private val pictures: Map<Int, List<PagePicture>> = emptyMap()) : FakeRasterizer.Painter {

    /** How the renderer fits a page that does not measure whole points; the same as `FakeRasterizer.Factory.drawsPagesFitted`. */
    @Volatile var fitted = false

    /** Whether the renderer draws form fields, as the one of Android 15 and newer does. */
    @Volatile var drawsForm = false

    /** Called with the page number and a sheet to draw on, in points of the page as it is displayed. */
    @Volatile var extra: ((Int, Sheet) -> Unit)? = null

    /** How often a page was looked at. */
    @Volatile var painted = 0

    /** The longest side of any picture that was asked for, in pixels. */
    @Volatile var largest = 0

    override fun paint(file: File, pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float) {
        PDDocument.load(file).use { doc ->
            val page = doc.getPage(pageIndex)
            val displayed = DisplayedPage(page)
            // the renderer counts in whole points; a fitted page is squeezed into them
            val across = if (fitted) scale * displayed.width.toInt() / displayed.width else scale
            val down = if (fitted) scale * displayed.height.toInt() / displayed.height else scale
            val sheet = Sheet.part(bitmap.width, bitmap.height, across, down, offsetX, offsetY)
            val shapes = DrawnShapes.of(page)
            val own = setOf("LSPTick", "LSPCover")

            val base = pictures[pageIndex]
            if (base != null) {
                for (py in 0 until sheet.height) {
                    val y = sheet.pointY(py)
                    for (px in 0 until sheet.width) {
                        val x = sheet.pointX(px)
                        for (picture in base) {
                            val i = ((x - picture.left) * picture.across).toInt()
                            val j = ((y - picture.top) * picture.down).toInt()
                            if (x >= picture.left && y >= picture.top && i < picture.width && j < picture.height) {
                                sheet.put(px, py, picture.pixels[j * picture.width + i] and 0xFFFFFF)
                                break
                            }
                        }
                    }
                }
            } else {
                for (shape in shapes) if (shape.tag !in own) DrawnShapes.draw(shape, sheet)
            }
            extra?.invoke(pageIndex, sheet)
            for (shape in shapes) if (shape.tag in own) DrawnShapes.draw(shape, sheet)
            if (drawsForm) drawForm(page, displayed, sheet)

            bitmap.setPixels(sheet.pixels(), 0, sheet.width, 0, 0, sheet.width, sheet.height)
        }
        largest = max(largest, max(bitmap.width, bitmap.height))
        painted++
    }

    /** The tick boxes and option buttons of the form as a viewer shows them: each with the picture of the state it is in. */
    private fun drawForm(page: PDPage, displayed: DisplayedPage, sheet: Sheet) {
        val annotations = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return
        for (i in 0 until annotations.size()) {
            val widget = annotations.getObject(i) as? COSDictionary ?: continue
            if (widget.getNameAsString(COSName.SUBTYPE) != "Widget") continue
            var type: String? = null
            var flags: Int? = null
            var node: COSDictionary? = widget
            while (node != null) {
                if (type == null) type = node.getNameAsString(COSName.getPDFName("FT"))
                if (flags == null && node.containsKey(COSName.getPDFName("Ff"))) flags = node.getInt(COSName.getPDFName("Ff"))
                node = node.getDictionaryObject(COSName.PARENT) as? COSDictionary
            }
            val push = ((flags ?: 0) and (1 shl 16)) != 0
            val option = ((flags ?: 0) and (1 shl 15)) != 0
            // a field without pictures of its states shows nothing
            if (type != "Btn" || push || widget.getDictionaryObject(COSName.AP) == null) continue
            val r = (widget.getDictionaryObject(COSName.RECT) as COSArray).toFloatArray()
            val xs = floatArrayOf(displayed.x(r[0], r[1]), displayed.x(r[2], r[3]))
            val ys = floatArrayOf(displayed.y(r[0], r[1]), displayed.y(r[2], r[3]))
            val left = xs.min()
            val right = xs.max()
            val top = ys.min()
            val bottom = ys.max()
            val state = widget.getNameAsString(COSName.AS)
            val on = state != null && state != "Off"
            if (option) {
                sheet.ring((left + right) / 2, (top + bottom) / 2, (right - left) / 2 - 1f, 0.8f, radiusY = (bottom - top) / 2 - 1f)
                if (on) sheet.dot((left + right) / 2, (top + bottom) / 2, (right - left) / 4)
            } else {
                sheet.frame(left + 1f, top + 1f, right - 1f, bottom - 1f, 0.8f)
                if (on) sheet.tick(left + 1f, top + 1f, right - 1f, bottom - 1f, pen = 1.2f)
            }
        }
    }
}
