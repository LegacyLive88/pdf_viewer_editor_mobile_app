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
 * with it: each of its boxes goes with its own line. When some of its lines go to another
 * page, it becomes two: an annotation lies on one page. Text markup whose boxes do not all
 * go the same way is drawn anew for the boxes it has then ([Markup.requad]): what it looked
 * like was drawn for the boxes it had.
 *
 * Text that was not moved but written anew – the paragraph that was edited – is another
 * matter: its words stand elsewhere now, on other lines, and some are other words. What was
 * marked on it (text markup and links) is given boxes around the same words where they
 * stand now ([Follows.rewritten], which [WordMarks] answers), and is taken away when its
 * words are gone.
 */
internal object AnnotationFlow {

    private val QUADPOINTS: COSName = COSName.getPDFName("QuadPoints")
    private val INKLIST: COSName = COSName.getPDFName("InkList")
    private val POINT_LISTS = listOf(COSName.getPDFName("Vertices"), COSName.getPDFName("L"), COSName.getPDFName("CL"))
    private val POPUP: COSName = COSName.getPDFName("Popup")
    private val NM: COSName = COSName.getPDFName("NM")
    private val STRUCT_PARENT: COSName = COSName.getPDFName("StructParent")
    private val IRT: COSName = COSName.getPDFName("IRT")
    private const val HIDDEN = 2
    private const val NO_VIEW = 32

    /** Kinds of annotation that point at something on the page and are no piece of it: a link, the icon of a note, of a file, of a sound, a caret. */
    private val POINTERS = setOf("Link", "Text", "FileAttachment", "Sound", "Caret")

    /** Where something goes: to the page [page] of the document, moved by ([dx], [dy]) in display space. */
    class Destination(
        @JvmField val pageIndex: Int,
        @JvmField val page: PDPage,
        @JvmField val geom: PageGeometry,
        @JvmField val dx: Float, @JvmField val dy: Float,
    )

    /** A box around words that were written anew, where they stand now. */
    class Placed(
        /** The page they stand on now, when that is not the page they were on. */
        @JvmField val to: Destination?,
        /** The box, in the display space of the page it is on. */
        @JvmField val quad: Quad,
    )

    /** What became of boxes that lay on text which was written anew. */
    class Rewritten(
        /** For each box that was asked about: whether it lay on such text. */
        @JvmField val on: BooleanArray,
        /** Boxes around the words those boxes lay on, one for each line they stand on now. None when the words are gone. */
        @JvmField val pieces: List<Placed>,
    )

    fun interface Follows {
        /** Tells where what lies in a box of the page (left, top, right, bottom; display space) went: null when it stayed where it is. */
        fun where(left: Float, top: Float, right: Float, bottom: Float): Destination?

        /**
         * For the boxes of one annotation (display space): what became of those that lay on
         * text which was written anew. Null when none of them did.
         */
        fun rewritten(boxes: List<Quad>): Rewritten? = null
    }

    /** Is told where something that lies on a page was or is now: the page and the box (display space). */
    fun interface Noted {
        fun at(pageIndex: Int, box: Quad)
    }

    /**
     * The boxes (left, top, right, bottom; display space) of what lies on [page] as one piece
     * and can be seen there: the fields of a form, links that are not tied to lines of text,
     * notes, stamps. Those of them that lie on nothing in the page's content take up room of
     * their own (see [FlowSurvey.survey]).
     *
     * @param contentOnly only those that are a piece of the document itself – the field of
     *   a form, text typed onto the page, a stamp, a signature drawn by hand – and not what
     *   merely points at something: the icon of a note or of an attached file, a link
     */
    fun boxes(page: PDPage, geom: PageGeometry, contentOnly: Boolean = false): List<FloatArray> {
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return emptyList()
        val out = ArrayList<FloatArray>()
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary ?: continue
            val subtype = dict.getNameAsString(COSName.SUBTYPE)
            if (subtype == "Popup") continue
            if (contentOnly && subtype in POINTERS) continue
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
     * Moves the annotations of [page] that lie on content which was moved: down or up the
     * page, or to another page.
     *
     * @param pageIndex the number of [page]
     * @param noted is told where each moved annotation was and where it is now
     * @return the dictionaries that were changed and have to be saved. The pages themselves
     *   are not among them: a page that lost or gained an annotation has a new list of them.
     */
    fun follow(
        doc: PDDocument, page: PDPage, pageIndex: Int, geom: PageGeometry, follows: Follows, noted: Noted,
    ): Set<COSDictionary> {
        val changed = LinkedHashSet<COSDictionary>()
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return changed
        val leaving = LinkedHashMap<COSDictionary, Destination>()
        val arriving = ArrayList<Pair<COSDictionary, Destination>>()
        val gone = HashSet<COSDictionary>()
        val here = HashSet<COSDictionary>()
        for (i in 0 until array.size()) (array.getObject(i) as? COSDictionary)?.let { here.add(it) }
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary ?: continue
            // the window a note opens in is not on the text: it goes where its note goes
            if (dict.getNameAsString(COSName.SUBTYPE) == "Popup") continue
            try {
                one(doc, dict, page, pageIndex, geom, follows, noted, changed, leaving, arriving, gone)
            } catch (_: Exception) {
                // an annotation that cannot be read stays where it is
            }
        }
        // What is gone takes the window of its note with it, and what was said in reply to it.
        var more = gone.isNotEmpty()
        while (more) {
            more = false
            for (i in 0 until array.size()) {
                val dict = array.getObject(i) as? COSDictionary ?: continue
                if (dict in gone) {
                    val popup = dict.getDictionaryObject(POPUP) as? COSDictionary
                    if (popup != null && gone.add(popup)) more = true
                } else {
                    val to = dict.getDictionaryObject(IRT)
                    if (to is COSDictionary && to in gone) {
                        gone.add(dict)
                        more = true
                    }
                }
            }
        }
        for (dict in gone) {
            leaving.remove(dict)
            changed.remove(dict)
        }
        // An annotation that changes pages takes the window of its note along.
        for ((dict, to) in ArrayList(leaving.entries.map { it.key to it.value })) {
            val popup = dict.getDictionaryObject(POPUP) as? COSDictionary ?: continue
            if (popup !in here || popup in leaving) continue
            val rect = numbers(popup.getDictionaryObject(COSName.RECT))
            if (rect != null && rect.size == 4) {
                val t = translation(geom, to)
                popup.setItem(COSName.RECT, array(shifted(rect, t[0], t[1])))
            }
            leaving[popup] = to
            changed.add(popup)
        }
        if (leaving.isEmpty() && arriving.isEmpty() && gone.isEmpty()) return changed

        // The pages' lists of what lies on them. A list is never changed in place: it may be
        // an object of its own, which would not be saved (see PageTree).
        val kept = COSArray()
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary
            if (dict == null || (dict !in leaving && dict !in gone)) kept.add(array.get(i))
        }
        page.cosObject.setItem(COSName.ANNOTS, kept)
        val byPage = LinkedHashMap<PDPage, ArrayList<COSDictionary>>()
        for ((dict, to) in leaving) {
            dict.setItem(COSName.P, to.page.cosObject)
            byPage.getOrPut(to.page) { ArrayList() }.add(dict)
        }
        for ((dict, to) in arriving) {
            dict.setItem(COSName.P, to.page.cosObject)
            byPage.getOrPut(to.page) { ArrayList() }.add(dict)
            changed.add(dict)
        }
        for ((target, dicts) in byPage) {
            val grown = COSArray()
            val existing = target.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray
            if (existing != null) for (i in 0 until existing.size()) grown.add(existing.get(i))
            for (dict in dicts) grown.add(dict)
            target.cosObject.setItem(COSName.ANNOTS, grown)
        }
        return changed
    }

    /**
     * By how much something moves in the coordinates the page is written in. Between two
     * pages that are turned alike, going from one to the other is a plain move as well.
     */
    private fun translation(geom: PageGeometry, to: Destination): FloatArray {
        val u2d = geom.userToDisplay
        val d2u = to.geom.displayToUser
        val x = u2d.x(0.0, 0.0) + to.dx
        val y = u2d.y(0.0, 0.0) + to.dy
        return floatArrayOf(d2u.x(x, y).toFloat(), d2u.y(x, y).toFloat())
    }

    private fun one(
        doc: PDDocument, dict: COSDictionary, page: PDPage, pageIndex: Int, geom: PageGeometry, follows: Follows, noted: Noted,
        changed: MutableSet<COSDictionary>, leaving: MutableMap<COSDictionary, Destination>,
        arriving: MutableList<Pair<COSDictionary, Destination>>, gone: MutableSet<COSDictionary>,
    ) {
        val rect = numbers(dict.getDictionaryObject(COSName.RECT)) ?: return
        if (rect.size != 4) return
        val quads = numbers(dict.getDictionaryObject(QUADPOINTS))?.takeIf { it.size >= 8 }
        // What marks words – text markup, a link – may lie on words that were written anew.
        if (Markup.isTextMarkup(dict) || dict.getNameAsString(COSName.SUBTYPE) == "Link") {
            val shown = if (quads != null) {
                Markup.displayQuads(dict, geom)
            } else {
                val b = displayBox(geom, floatArrayOf(rect[0], rect[1], rect[2], rect[1], rect[2], rect[3], rect[0], rect[3]), 0)
                listOf(Quad(b[0], b[1], b[2], b[1], b[2], b[3], b[0], b[3]))
            }
            if (quads == null || shown.size == quads.size / 8) {
                val anew = follows.rewritten(shown)
                if (anew != null) {
                    found(doc, dict, page, pageIndex, geom, follows, noted, shown, anew, rect, quads, changed, leaving, arriving, gone)
                    return
                }
            }
        }
        fun note(box: FloatArray, to: Destination) {
            noted.at(pageIndex, Quad(box[0], box[1], box[2], box[1], box[2], box[3], box[0], box[3]))
            noted.at(
                to.pageIndex,
                Quad(box[0] + to.dx, box[1] + to.dy, box[2] + to.dx, box[1] + to.dy, box[2] + to.dx, box[3] + to.dy, box[0] + to.dx, box[3] + to.dy),
            )
        }
        if (quads == null) {
            val box = displayBox(geom, floatArrayOf(rect[0], rect[1], rect[2], rect[1], rect[2], rect[3], rect[0], rect[3]), 0)
            val to = follows.where(box[0], box[1], box[2], box[3]) ?: return
            val t = translation(geom, to)
            shiftAll(dict, rect, null, t[0], t[1])
            note(box, to)
            changed.add(dict)
            if (to.pageIndex != pageIndex) leaving[dict] = to
            return
        }
        val n = quads.size / 8
        val boxes = Array(n) { displayBox(geom, quads, it * 8) }
        val goes = Array(n) { follows.where(boxes[it][0], boxes[it][1], boxes[it][2], boxes[it][3]) }
        if (goes.all { it == null }) return
        for (q in 0 until n) goes[q]?.let { note(boxes[q], it) }
        val first = goes[0]
        if (first != null && goes.all { it === first }) {
            val t = translation(geom, first)
            shiftAll(dict, rect, quads, t[0], t[1])
            changed.add(dict)
            if (first.pageIndex != pageIndex) leaving[dict] = first
            return
        }

        // Its lines did not all go the same way. Those that are on this page afterwards stay
        // one annotation, pulled apart as its lines were; those that went to another page
        // become one there. If none is left here, the annotation itself goes with the first.
        fun copy(): COSDictionary {
            val copy = COSDictionary(dict)
            copy.removeItem(COSName.AP)
            copy.removeItem(POPUP)
            copy.removeItem(NM)
            copy.removeItem(STRUCT_PARENT)
            return copy
        }
        if (Markup.isTextMarkup(dict)) {
            val here = ArrayList<Quad>()
            val there = LinkedHashMap<Destination, ArrayList<Quad>>()
            for (q in Markup.displayQuads(dict, geom)) {
                val to = follows.where(q.left, q.top, q.right, q.bottom)
                val now = if (to == null) q else Quad(
                    q.x1 + to.dx, q.y1 + to.dy, q.x2 + to.dx, q.y2 + to.dy, q.x3 + to.dx, q.y3 + to.dy, q.x4 + to.dx, q.y4 + to.dy,
                )
                if (to == null || to.pageIndex == pageIndex) here.add(now) else there.getOrPut(to) { ArrayList() }.add(now)
            }
            val home = if (here.isEmpty()) there.keys.firstOrNull() else null
            for ((to, list) in there) {
                if (to === home) continue
                val other = copy()
                Markup.requad(doc, other, to.geom, list)
                arriving.add(other to to)
            }
            if (home != null) {
                Markup.requad(doc, dict, home.geom, there.getValue(home))
                leaving[dict] = home
            } else {
                Markup.requad(doc, dict, geom, here)
            }
            changed.add(dict)
            return
        }
        // The margin the box had around its lines is kept.
        val before = bounds(quads)
        val pad = floatArrayOf(
            max(0f, before[0] - min(rect[0], rect[2])), max(0f, before[1] - min(rect[1], rect[3])),
            max(0f, max(rect[0], rect[2]) - before[2]), max(0f, max(rect[1], rect[3]) - before[3]),
        )
        fun settle(target: COSDictionary, lines: List<Int>) {
            val out = FloatArray(lines.size * 8)
            for ((i, q) in lines.withIndex()) {
                val to = goes[q]
                val t = if (to == null) floatArrayOf(0f, 0f) else translation(geom, to)
                for (k in 0 until 4) {
                    out[i * 8 + 2 * k] = quads[q * 8 + 2 * k] + t[0]
                    out[i * 8 + 2 * k + 1] = quads[q * 8 + 2 * k + 1] + t[1]
                }
            }
            val after = bounds(out)
            target.setItem(QUADPOINTS, array(out))
            target.setItem(COSName.RECT, array(floatArrayOf(after[0] - pad[0], after[1] - pad[1], after[2] + pad[2], after[3] + pad[3])))
            // what it looked like was drawn for the lines where they were: viewers draw it anew
            target.removeItem(COSName.AP)
        }
        val here = ArrayList<Int>()
        val there = LinkedHashMap<Destination, ArrayList<Int>>()
        for (q in 0 until n) {
            val to = goes[q]
            if (to == null || to.pageIndex == pageIndex) here.add(q) else there.getOrPut(to) { ArrayList() }.add(q)
        }
        val home = if (here.isEmpty()) there.keys.firstOrNull() else null
        for ((to, lines) in there) {
            if (to === home) continue
            val other = copy()
            settle(other, lines)
            arriving.add(other to to)
        }
        if (home != null) {
            settle(dict, there.getValue(home))
            leaving[dict] = home
        } else {
            settle(dict, here)
        }
        changed.add(dict)
    }

    /**
     * An annotation of which boxes lay on text that was written anew ([anew]): those are put
     * around their words where they stand now, the others go with what they lie on, as ever.
     * Each page gets what is on it: the annotation stays on its own page while it has
     * something there, and is copied for every other.
     */
    private fun found(
        doc: PDDocument, dict: COSDictionary, page: PDPage, pageIndex: Int, geom: PageGeometry, follows: Follows, noted: Noted,
        shown: List<Quad>, anew: Rewritten, rect: FloatArray, quads: FloatArray?,
        changed: MutableSet<COSDictionary>, leaving: MutableMap<COSDictionary, Destination>,
        arriving: MutableList<Pair<COSDictionary, Destination>>, gone: MutableSet<COSDictionary>,
    ) {
        val self = Destination(pageIndex, page, geom, 0f, 0f)
        val parts = LinkedHashMap<Int, Pair<Destination, ArrayList<Quad>>>()
        fun put(to: Destination?, quad: Quad) {
            val at = if (to == null || to.pageIndex == pageIndex) self else to
            parts.getOrPut(at.pageIndex) { Pair(at, ArrayList()) }.second.add(quad)
        }
        var given = false
        for ((q, box) in shown.withIndex()) {
            if (anew.on[q]) {
                noted.at(pageIndex, box)
                if (!given) {
                    for (piece in anew.pieces) {
                        put(piece.to, piece.quad)
                        noted.at(piece.to?.pageIndex ?: pageIndex, piece.quad)
                    }
                }
                given = true
            } else {
                val to = follows.where(box.left, box.top, box.right, box.bottom)
                if (to == null) {
                    put(null, box)
                } else {
                    val now = Quad(
                        box.x1 + to.dx, box.y1 + to.dy, box.x2 + to.dx, box.y2 + to.dy,
                        box.x3 + to.dx, box.y3 + to.dy, box.x4 + to.dx, box.y4 + to.dy,
                    )
                    put(to, now)
                    noted.at(pageIndex, box)
                    noted.at(to.pageIndex, now)
                }
            }
        }
        if (parts.isEmpty()) {
            // its words are gone, and it with them
            gone.add(dict)
            return
        }
        fun copy(): COSDictionary {
            val copy = COSDictionary(dict)
            copy.removeItem(COSName.AP)
            copy.removeItem(POPUP)
            copy.removeItem(NM)
            copy.removeItem(STRUCT_PARENT)
            return copy
        }
        /** The corners of [quad] in the coordinates the page is written in: top left, top right, bottom left, bottom right. */
        fun corners(g: PageGeometry, quad: Quad): FloatArray {
            val d2u = g.displayToUser
            val xs = floatArrayOf(quad.x1, quad.x2, quad.x4, quad.x3)
            val ys = floatArrayOf(quad.y1, quad.y2, quad.y4, quad.y3)
            return FloatArray(8) {
                val x = xs[it / 2].toDouble()
                val y = ys[it / 2].toDouble()
                (if (it % 2 == 0) d2u.x(x, y) else d2u.y(x, y)).toFloat()
            }
        }
        val markup = Markup.isTextMarkup(dict)

        if (quads == null && !markup) {
            // A link with one box for all of it. A box cannot go round the end of a line, so
            // it gets one for each line its words stand on: the link itself the first of
            // them, and a copy of it each of the others.
            var first = true
            for ((_, part) in parts) {
                val (to, list) = part
                for (quad in list) {
                    val b = bounds(corners(to.geom, quad))
                    val target = if (first) dict else copy()
                    target.setItem(COSName.RECT, array(floatArrayOf(b[0], b[1], b[2], b[3])))
                    if (!first) arriving.add(target to to) else if (to !== self) leaving[dict] = to
                    first = false
                }
            }
            changed.add(dict)
            return
        }

        // The margin a link's box had around its lines is kept.
        val pad = if (quads == null || markup) {
            FloatArray(4)
        } else {
            val before = bounds(quads)
            floatArrayOf(
                max(0f, before[0] - min(rect[0], rect[2])), max(0f, before[1] - min(rect[1], rect[3])),
                max(0f, max(rect[0], rect[2]) - before[2]), max(0f, max(rect[1], rect[3]) - before[3]),
            )
        }
        fun write(target: COSDictionary, g: PageGeometry, list: List<Quad>) {
            if (markup) {
                Markup.requad(doc, target, g, list)
                return
            }
            val out = FloatArray(list.size * 8)
            for ((i, quad) in list.withIndex()) corners(g, quad).copyInto(out, i * 8)
            val after = bounds(out)
            target.setItem(QUADPOINTS, array(out))
            target.setItem(COSName.RECT, array(floatArrayOf(after[0] - pad[0], after[1] - pad[1], after[2] + pad[2], after[3] + pad[3])))
            target.removeItem(COSName.AP)
        }
        val home = parts[pageIndex] ?: parts.values.first()
        for ((_, part) in parts) {
            if (part === home) continue
            val other = copy()
            write(other, part.first.geom, part.second)
            arriving.add(other to part.first)
        }
        write(dict, home.first.geom, home.second)
        if (home.first !== self) leaving[dict] = home.first
        changed.add(dict)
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
