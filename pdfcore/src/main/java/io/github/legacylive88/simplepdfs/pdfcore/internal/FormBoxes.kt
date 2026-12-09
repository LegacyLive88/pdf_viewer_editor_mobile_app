package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import kotlin.math.max
import kotlin.math.min

/**
 * Tick boxes and option buttons that are real form fields.
 *
 * A fillable form keeps the state of each box in the file: the field has a value, and each
 * of its places on a page (a *widget*) says which of its ready-made pictures – ticked, not
 * ticked – is the current one. Ticking such a box means changing those two entries, which is
 * what every form-filling program does, and what every viewer that shows form fields then
 * displays. Drawing a tick on the page underneath instead would be wrong twice over: the form
 * would still say "not ticked", and the field's own picture, drawn on top of the page, may
 * hide the tick.
 *
 * Option buttons (radio buttons) are tick boxes that share one field: choosing one sets the
 * field's value to that button's name and switches the others off.
 */
internal object FormBoxes {

    private val FT: COSName = COSName.getPDFName("FT")
    private val FF: COSName = COSName.getPDFName("Ff")
    private val BTN: COSName = COSName.getPDFName("Btn")
    private val XFA: COSName = COSName.getPDFName("XFA")
    private val ACRO_FORM: COSName = COSName.getPDFName("AcroForm")
    private val YES: COSName = COSName.getPDFName("Yes")

    /** The state "not ticked". (The library's `COSName.OFF` is another name, in capitals, for layers.) */
    private val OFF: COSName = COSName.getPDFName("Off")

    private const val FLAG_READ_ONLY = 1
    private const val FLAG_NO_TOGGLE_TO_OFF = 1 shl 14
    private const val FLAG_RADIO = 1 shl 15
    private const val FLAG_PUSH_BUTTON = 1 shl 16
    private const val FLAG_RADIOS_IN_UNISON = 1 shl 25

    /**
     * One box on a page.
     *
     * @property index where the widget is in the page's list of annotations
     * @property box where it is, in display space
     * @property on the name of its "ticked" state; null when it has no picture for one yet
     * @property canBeCleared false for an option button of a group in which one must stay chosen
     * @property framed the field draws its own outline: where form fields are not drawn, there is
     *   nothing to be seen of it
     */
    class Widget(
        val index: Int,
        val dict: COSDictionary,
        val field: COSDictionary,
        val box: Quad,
        val on: COSName?,
        val checked: Boolean,
        val radio: Boolean,
        val locked: Boolean,
        val canBeCleared: Boolean,
        val framed: Boolean,
    )

    /** The tick boxes and option buttons on [page] that can be seen, in the order of its annotation list. */
    fun read(page: PDPage, geom: PageGeometry): List<Widget> {
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return emptyList()
        val list = ArrayList<Widget>()
        for (i in 0 until array.size()) {
            val dict = array.getObject(i) as? COSDictionary ?: continue
            try {
                widget(i, dict, geom)?.let { list.add(it) }
            } catch (_: Exception) {
                // a field that cannot be made out is not offered
            }
        }
        return list
    }

    /** Whether an annotation is a tick box or an option button of the form (and not a button to press). */
    fun isBox(dict: COSDictionary): Boolean = try {
        dict.getNameAsString(COSName.SUBTYPE) == "Widget" && inherited(dict, FT) == BTN &&
            ((inherited(dict, FF) as? COSNumber)?.intValue() ?: 0) and FLAG_PUSH_BUTTON == 0
    } catch (_: Exception) {
        false
    }

    private fun widget(index: Int, dict: COSDictionary, geom: PageGeometry): Widget? {
        if (dict.getNameAsString(COSName.SUBTYPE) != "Widget") return null
        if (inherited(dict, FT) != BTN) return null
        val flags = (inherited(dict, FF) as? COSNumber)?.intValue() ?: 0
        if (flags and FLAG_PUSH_BUTTON != 0) return null
        val shown = dict.getInt(COSName.F, 0)
        if (shown and 2 != 0 || shown and 32 != 0) return null // Hidden, NoView
        val rect = dict.getDictionaryObject(COSName.RECT) as? COSArray ?: return null
        if (rect.size() < 4) return null
        val r = DoubleArray(4) { (rect.getObject(it) as? COSNumber)?.doubleValue() ?: return null }
        val u2d = geom.userToDisplay
        val xs = doubleArrayOf(u2d.x(r[0], r[1]), u2d.x(r[2], r[3]))
        val ys = doubleArrayOf(u2d.y(r[0], r[1]), u2d.y(r[2], r[3]))
        val left = min(xs[0], xs[1]).toFloat()
        val right = max(xs[0], xs[1]).toFloat()
        val top = min(ys[0], ys[1]).toFloat()
        val bottom = max(ys[0], ys[1]).toFloat()
        if (right - left < 2f || bottom - top < 2f) return null
        val field = fieldOf(dict)
        val on = onState(dict)
        val state = dict.getDictionaryObject(COSName.AS) as? COSName
        val value = inherited(field, COSName.V) as? COSName
        val checked = when {
            state != null -> state != OFF
            on != null -> value == on
            else -> value != null && value != OFF
        }
        val radio = flags and FLAG_RADIO != 0
        return Widget(
            index, dict, field, Quad(left, top, right, top, right, bottom, left, bottom), on, checked, radio,
            // (the ReadOnly flag a widget may carry as an annotation does not count: the field's does)
            locked = flags and FLAG_READ_ONLY != 0,
            canBeCleared = !(radio && flags and FLAG_NO_TOGGLE_TO_OFF != 0),
            framed = drawsOwnFrame(dict),
        )
    }

    /**
     * Whether the widget draws something also when it is not ticked – its outline, as a rule.
     * Many forms have the outline of each box on the page itself and a field on top that
     * draws nothing but the tick; others leave the outline to the field.
     */
    private fun drawsOwnFrame(widget: COSDictionary): Boolean {
        val look = widget.getDictionaryObject(COSName.MK) as? COSDictionary
        if (look != null && ((look.getDictionaryObject(COSName.BC) as? COSArray)?.size() ?: 0) > 0) return true
        val appearance = widget.getDictionaryObject(COSName.AP) as? COSDictionary ?: return false
        val states = appearance.getDictionaryObject(COSName.N) as? COSDictionary ?: return false
        val off = states.getDictionaryObject(OFF) as? COSStream ?: return false
        return try {
            val parser = PDFStreamParser(off.createInputStream().use { it.readBytes() })
            var paints = false
            while (!paints) {
                val token = parser.parseNextToken() ?: break
                if (token is Operator && token.name in ContentEnd.PAINTING) paints = true
            }
            paints
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Ticks or clears [widget] in memory.
     *
     * @return the dictionaries that were changed and have to be written
     */
    fun set(doc: PDDocument, page: PDPage, widget: Widget, checked: Boolean): Set<COSDictionary> {
        if (widget.locked) throw PdfEditException(PdfEditException.Reason.NOT_ALLOWED, "The form does not allow this box to be changed")
        if (!checked && !widget.canBeCleared) {
            throw PdfEditException(PdfEditException.Reason.NOT_ALLOWED, "One of these options has to stay chosen")
        }
        val changed = LinkedHashSet<COSDictionary>()
        val field = widget.field
        val flags = (inherited(widget.dict, FF) as? COSNumber)?.intValue() ?: 0
        val unison = !widget.radio || flags and FLAG_RADIOS_IN_UNISON != 0
        val on = widget.on ?: giveAppearance(doc, widget.dict)
        val siblings = widgetsOf(field)
        for (sibling in siblings) {
            val own = if (sibling === widget.dict) on else onState(sibling)
            val state = when {
                !checked -> OFF
                sibling === widget.dict -> on
                unison && own == on -> on
                else -> OFF
            }
            if (sibling.getDictionaryObject(COSName.AS) != state) {
                sibling.setItem(COSName.AS, state)
                changed.add(sibling)
            }
        }
        val value: COSName = if (checked) on else OFF
        if (field.getDictionaryObject(COSName.V) != value) {
            field.setItem(COSName.V, value)
            changed.add(field)
        }
        // A widget that is written into the page's list rather than referred to from it is
        // written with the page.
        changed.add(widget.dict)
        changed.add(page.cosObject)
        dropXfa(doc)?.let { changed.add(it) }
        return changed
    }

    /**
     * A form may carry a second description of itself in another format (XFA), with its own
     * copy of every value. Programs that understand it show *that* copy, and would go on
     * showing the box as it was. The first description – the one changed here, and the only
     * one most viewers read – is complete without it, so the second one is taken out, as other
     * form-filling software does.
     *
     * @return the dictionary that was changed, if there was something to take out
     */
    private fun dropXfa(doc: PDDocument): COSDictionary? {
        val catalog = doc.documentCatalog.cosObject
        val form = catalog.getDictionaryObject(ACRO_FORM) as? COSDictionary ?: return null
        if (!form.containsKey(XFA)) return null
        form.removeItem(XFA)
        // written on its own when the catalog refers to it, with the catalog when it is part of it
        return if (catalog.getItem(ACRO_FORM) is COSObject) form else catalog
    }

    /** The field a widget belongs to: itself when it has a name of its own or no parent, its parent otherwise. */
    private fun fieldOf(widget: COSDictionary): COSDictionary {
        if (widget.containsKey(COSName.T)) return widget
        return widget.getDictionaryObject(COSName.PARENT) as? COSDictionary ?: widget
    }

    /** Every widget of [field]: the field itself when it is one, its kids otherwise. */
    private fun widgetsOf(field: COSDictionary): List<COSDictionary> {
        val kids = field.getDictionaryObject(COSName.KIDS) as? COSArray
        if (kids == null || kids.size() == 0) return listOf(field)
        val list = ArrayList<COSDictionary>()
        for (i in 0 until kids.size()) {
            val kid = kids.getObject(i) as? COSDictionary ?: continue
            // a kid with a name is a field of its own, not a place of this one
            if (!kid.containsKey(COSName.T)) list.add(kid)
        }
        if (field.getNameAsString(COSName.SUBTYPE) == "Widget") list.add(field)
        return list
    }

    /** The name of the state in which the widget shows as ticked: the one that is not "Off". */
    private fun onState(widget: COSDictionary): COSName? {
        val appearance = widget.getDictionaryObject(COSName.AP) as? COSDictionary ?: return null
        for (key in arrayOf(COSName.N, COSName.D)) {
            val states = appearance.getDictionaryObject(key) as? COSDictionary ?: continue
            for (name in states.keySet()) if (name != OFF) return name
        }
        return null
    }

    /** An entry of the field or, when it has none, of the nearest parent that has one. */
    private fun inherited(dict: COSDictionary, key: COSName): COSBase? {
        var node: COSDictionary? = dict
        var guard = 0
        while (node != null && guard++ < 32) {
            node.getDictionaryObject(key)?.let { return it }
            node = node.getDictionaryObject(COSName.PARENT) as? COSDictionary
        }
        return null
    }

    /**
     * Gives a widget that has no picture of itself ticked one: a plain tick. Forms that leave
     * the pictures to the viewer are rare, but they exist, and without a picture a ticked box
     * shows as an empty one in every viewer that does not make its own.
     *
     * @return the name of the new "ticked" state
     */
    private fun giveAppearance(doc: PDDocument, widget: COSDictionary): COSName {
        val rect = widget.getDictionaryObject(COSName.RECT) as COSArray
        val r = DoubleArray(4) { (rect.getObject(it) as COSNumber).doubleValue() }
        val w = kotlin.math.abs(r[2] - r[0])
        val h = kotlin.math.abs(r[3] - r[1])
        val side = min(w, h)
        val x0 = (w - side) / 2
        val y0 = (h - side) / 2
        val n = ContentAppend::number
        // the tick of BoxMark, in a space where y runs up
        val text = "q\n0 G\n${n(0.115 * side)} w\n1 J\n1 j\n" +
            "${n(x0 + 0.20 * side)} ${n(y0 + 0.46 * side)} m\n" +
            "${n(x0 + 0.40 * side)} ${n(y0 + 0.25 * side)} l\n" +
            "${n(x0 + 0.81 * side)} ${n(y0 + 0.76 * side)} l\nS\nQ\n"
        val states = COSDictionary()
        states.setItem(YES, form(doc, w, h, text))
        states.setItem(OFF, form(doc, w, h, ""))
        val appearance = COSDictionary()
        appearance.setItem(COSName.N, states)
        widget.setItem(COSName.AP, appearance)
        return YES
    }

    private fun form(doc: PDDocument, width: Double, height: Double, content: String): COSStream {
        val stream = doc.document.createCOSStream()
        stream.setItem(COSName.TYPE, COSName.XOBJECT)
        stream.setItem(COSName.SUBTYPE, COSName.FORM)
        val box = COSArray()
        for (v in doubleArrayOf(0.0, 0.0, width, height)) box.add(com.tom_roush.pdfbox.cos.COSFloat(v.toFloat()))
        stream.setItem(COSName.BBOX, box)
        stream.setItem(COSName.RESOURCES, COSDictionary())
        stream.createOutputStream().use { it.write(content.toByteArray(Charsets.US_ASCII)) }
        return stream
    }
}
