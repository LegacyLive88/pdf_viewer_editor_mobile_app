package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import kotlin.math.max
import kotlin.math.min

/**
 * Makes what lies *on* a page go with what is *in* it.
 *
 * A highlight, a link and a field of a form are not part of a page's content: they are
 * annotations, each with a place of its own. When the text they lie on moves down the page,
 * they have to be moved too – or the highlight is left on the wrong line and the link on
 * empty paper.
 *
 * An annotation says where it is in up to three ways, and all of them are moved:
 *  - `/Rect`, the box it takes up. What it looks like (its appearance stream) is fitted into
 *    that box by the viewer, so moving the box moves the picture;
 *  - `/QuadPoints`, one box per line, for text markup and links;
 *  - the points of a drawing (`/Vertices`, `/L`, `/CL`, `/InkList`).
 *
 * A highlight that begins on text which stays and ends on text which moves is pulled apart
 * with it: each of its boxes goes with its own line.
 */
internal object AnnotationFlow {

    private val QUADPOINTS: COSName = COSName.getPDFName("QuadPoints")
    private val INKLIST: COSName = COSName.getPDFName("InkList")
    private val POINT_LISTS = listOf(COSName.getPDFName("Vertices"), COSName.getPDFName("L"), COSName.getPDFName("CL"))
    private const val HIDDEN = 2
    private const val NO_VIEW = 32

    /** Tells where what lies in a box of the page (left, top, right, bottom; display space) went: true when it moved. */
    fun interface Follows {
        fun moved(left: Float, top: Float, right: Float, bottom: Float): Boolean
    }

    /**
     * The boxes (left, top, right, bottom; display space) of what lies on [page] as one piece
     * and can be seen there: the fields of a form, links that are not tied to lines of text,
     * notes, stamps. Those of them that lie on nothing in the page's content take up room of
     * their own (see [FlowSurvey.survey]).
     */
    fun boxes(page: PDPage, geom: PageGeometry): List<FloatArray> {
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return emptyList()
        val out = ArrayList<FloatArray>()
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary ?: continue
            if (dict.getNameAsString(COSName.SUBTYPE) == "Popup") continue
            // hidden, or not shown on screen: it takes up no room
            if (dict.getInt(COSName.F, 0) and (HIDDEN or NO_VIEW) != 0) continue
            val rect = numbers(dict.getDictionaryObject(COSName.RECT)) ?: continue
            if (rect.size != 4) continue
            if ((numbers(dict.getDictionaryObject(QUADPOINTS))?.size ?: 0) >= 8) continue
            val box = displayBox(geom, floatArrayOf(rect[0], rect[1], rect[2], rect[1], rect[2], rect[3], rect[0], rect[3]), 0)
            if (box[2] - box[0] < 0.5f || box[3] - box[1] < 0.5f) continue
            out.add(box)
        }
        return out
    }

    /**
     * Moves the annotations of [page] that lie on content which was moved down the page by
     * [dy] points (display space; up when negative).
     *
     * @param areas receives where each moved annotation was and where it is now
     * @return the dictionaries that were changed and have to be saved
     */
    fun follow(
        doc: PDDocument, page: PDPage, geom: PageGeometry, dy: Float, follows: Follows, areas: MutableList<Quad>,
    ): Set<COSDictionary> {
        val changed = LinkedHashSet<COSDictionary>()
        if (dy == 0f) return changed
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return changed
        val d2u = geom.displayToUser
        val tx = d2u.vx(0.0, dy.toDouble()).toFloat()
        val ty = d2u.vy(0.0, dy.toDouble()).toFloat()
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary ?: continue
            // the window a note opens in is not on the text
            if (dict.getNameAsString(COSName.SUBTYPE) == "Popup") continue
            try {
                if (one(doc, dict, geom, dy, tx, ty, follows, areas)) changed.add(dict)
            } catch (_: Exception) {
                // an annotation that cannot be read stays where it is
            }
        }
        return changed
    }

    private fun one(
        doc: PDDocument, dict: COSDictionary, geom: PageGeometry, dy: Float, tx: Float, ty: Float,
        follows: Follows, areas: MutableList<Quad>,
    ): Boolean {
        val rect = numbers(dict.getDictionaryObject(COSName.RECT)) ?: return false
        if (rect.size != 4) return false
        val quads = numbers(dict.getDictionaryObject(QUADPOINTS))?.takeIf { it.size >= 8 }
        if (quads == null) {
            val box = displayBox(geom, floatArrayOf(rect[0], rect[1], rect[2], rect[1], rect[2], rect[3], rect[0], rect[3]), 0)
            if (!follows.moved(box[0], box[1], box[2], box[3])) return false
            shiftAll(dict, rect, null, tx, ty)
            note(areas, box, dy)
            return true
        }
        val n = quads.size / 8
        val boxes = Array(n) { displayBox(geom, quads, it * 8) }
        val goes = BooleanArray(n) { follows.moved(boxes[it][0], boxes[it][1], boxes[it][2], boxes[it][3]) }
        val count = goes.count { it }
        if (count == 0) return false
        for (q in 0 until n) if (goes[q]) note(areas, boxes[q], dy)
        if (count == n) {
            shiftAll(dict, rect, quads, tx, ty)
            return true
        }
        // Some of its lines moved and some did not.
        if (Markup.isHighlight(dict)) {
            val now = Markup.displayQuads(dict, geom).map { q ->
                if (follows.moved(q.left, q.top, q.right, q.bottom)) {
                    Quad(q.x1, q.y1 + dy, q.x2, q.y2 + dy, q.x3, q.y3 + dy, q.x4, q.y4 + dy)
                } else {
                    q
                }
            }
            Markup.requad(doc, dict, geom, now)
            return true
        }
        // The margin the box had around its lines is kept.
        val before = bounds(quads)
        val pad = floatArrayOf(
            max(0f, before[0] - min(rect[0], rect[2])), max(0f, before[1] - min(rect[1], rect[3])),
            max(0f, max(rect[0], rect[2]) - before[2]), max(0f, max(rect[1], rect[3]) - before[3]),
        )
        for (q in 0 until n) {
            if (!goes[q]) continue
            for (k in 0 until 4) {
                quads[q * 8 + 2 * k] += tx
                quads[q * 8 + 2 * k + 1] += ty
            }
        }
        val after = bounds(quads)
        dict.setItem(QUADPOINTS, array(quads))
        dict.setItem(COSName.RECT, array(floatArrayOf(after[0] - pad[0], after[1] - pad[1], after[2] + pad[2], after[3] + pad[3])))
        // what it looked like was drawn for the lines where they were: viewers draw it anew
        dict.removeItem(COSName.AP)
        return true
    }

    /** Moves an annotation as a whole. */
    private fun shiftAll(dict: COSDictionary, rect: FloatArray, quads: FloatArray?, tx: Float, ty: Float) {
        dict.setItem(COSName.RECT, array(shifted(rect, tx, ty)))
        if (quads != null) dict.setItem(QUADPOINTS, array(shifted(quads, tx, ty)))
        for (key in POINT_LISTS) {
            val points = numbers(dict.getDictionaryObject(key)) ?: continue
            if (points.size % 2 == 0) dict.setItem(key, array(shifted(points, tx, ty)))
        }
        val ink = dict.getDictionaryObject(INKLIST) as? COSArray
        if (ink != null) {
            val moved = COSArray()
            var ok = true
            for (i in 0 until ink.size()) {
                val stroke = numbers(ink.getObject(i))
                if (stroke == null || stroke.size % 2 != 0) {
                    ok = false
                    break
                }
                moved.add(array(shifted(stroke, tx, ty)))
            }
            if (ok) dict.setItem(INKLIST, moved)
        }
    }

    private fun note(areas: MutableList<Quad>, box: FloatArray, dy: Float) {
        areas.add(Quad(box[0], box[1], box[2], box[1], box[2], box[3], box[0], box[3]))
        areas.add(Quad(box[0], box[1] + dy, box[2], box[1] + dy, box[2], box[3] + dy, box[0], box[3] + dy))
    }

    private fun numbers(value: COSBase?): FloatArray? {
        val array = value as? COSArray ?: return null
        val out = FloatArray(array.size())
        for (i in 0 until array.size()) out[i] = (array.getObject(i) as? COSNumber)?.floatValue() ?: return null
        return out
    }

    private fun array(values: FloatArray): COSArray {
        val out = COSArray()
        for (v in values) out.add(COSFloat(v))
        return out
    }

    private fun shifted(pairs: FloatArray, tx: Float, ty: Float): FloatArray =
        FloatArray(pairs.size) { pairs[it] + if (it % 2 == 0) tx else ty }

    /** The extent (left, bottom, right, top) of points given as pairs, in their own coordinates. */
    private fun bounds(pairs: FloatArray): FloatArray {
        val out = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        var i = 0
        while (i + 1 < pairs.size) {
            out[0] = min(out[0], pairs[i]); out[2] = max(out[2], pairs[i])
            out[1] = min(out[1], pairs[i + 1]); out[3] = max(out[3], pairs[i + 1])
            i += 2
        }
        return out
    }

    /** The box (left, top, right, bottom; display space) around four points of [pairs] from [from] on. */
    private fun displayBox(geom: PageGeometry, pairs: FloatArray, from: Int): FloatArray {
        val u2d = geom.userToDisplay
        val out = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (k in 0 until 4) {
            val x = u2d.x(pairs[from + 2 * k].toDouble(), pairs[from + 2 * k + 1].toDouble()).toFloat()
            val y = u2d.y(pairs[from + 2 * k].toDouble(), pairs[from + 2 * k + 1].toDouble()).toFloat()
            out[0] = min(out[0], x); out[2] = max(out[2], x)
            out[1] = min(out[1], y); out[3] = max(out[3], y)
        }
        return out
    }
}
