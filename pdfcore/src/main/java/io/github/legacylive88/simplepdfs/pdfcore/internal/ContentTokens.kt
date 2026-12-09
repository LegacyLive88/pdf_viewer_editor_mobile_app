package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Working with the content of a page as a list of tokens: operands (numbers, names, strings,
 * arrays) each followed by the operator that uses them.
 *
 * Everything here is about the wording of content, not about what it draws; it is shared by
 * the two ways a paragraph is edited ([ParagraphEditor], [FlowWriter]).
 */
internal object ContentTokens {

    /** The marked-content tags of what this app writes into a page's content. */
    val OWN_TAGS: Set<String> = hashSetOf(GlyphExtractor.EDIT_TAG, BoxMark.TICK_TAG, BoxMark.COVER_TAG)

    fun op(name: String): Operator = Operator.getOperator(name)

    /** The content of [page] – all its streams, as one – as tokens. */
    fun parse(page: PDPage): List<Any> = PDFStreamParser(page).also { it.parse() }.tokens

    fun parse(stream: COSStream): List<Any> =
        PDFStreamParser(stream.createInputStream().use { it.readBytes() }).also { it.parse() }.tokens

    /** A new stream that holds [tokens]. */
    fun stream(doc: PDDocument, tokens: List<Any>): COSStream {
        val stream = doc.document.createCOSStream()
        stream.createOutputStream(COSName.FLATE_DECODE).use { ContentStreamWriter(it).writeTokens(tokens) }
        return stream
    }

    /** A new form XObject that draws [tokens] with [resources], and shows what lies within [box]. */
    fun form(doc: PDDocument, tokens: List<Any>, resources: COSDictionary, box: PDRectangle): COSStream {
        val form = stream(doc, tokens)
        form.setItem(COSName.TYPE, COSName.XOBJECT)
        form.setItem(COSName.SUBTYPE, COSName.FORM)
        val bbox = COSArray()
        bbox.add(COSFloat(box.lowerLeftX)); bbox.add(COSFloat(box.lowerLeftY))
        bbox.add(COSFloat(box.upperRightX)); bbox.add(COSFloat(box.upperRightY))
        form.setItem(COSName.BBOX, bbox)
        form.setItem(COSName.RESOURCES, resources)
        return form
    }

    /** A copy of the form [old] that draws [tokens] instead of what it drew. */
    fun copyForm(doc: PDDocument, old: COSStream, tokens: List<Any>): COSStream {
        val copy = doc.document.createCOSStream()
        for ((k, v) in old.entrySet()) {
            if (k == COSName.LENGTH || k == COSName.FILTER || k == COSName.DECODE_PARMS ||
                k == COSName.F || k == COSName.F_FILTER || k == COSName.F_DECODE_PARMS || k == COSName.DL
            ) continue
            copy.setItem(k, v)
        }
        copy.createOutputStream(COSName.FLATE_DECODE).use { ContentStreamWriter(it).writeTokens(tokens) }
        return copy
    }

    /**
     * A block that draws the form [name] moved by ([tx], [ty]): the exact wording by which
     * [GlyphExtractor] knows a block of moved content again (see [FlowBlock]).
     */
    fun flowBlock(name: COSName, tx: Float, ty: Float, origin: Int = 0): List<Any> = listOf(
        COSName.getPDFName(GlyphExtractor.flowTag(origin)), op("BMC"),
        op("q"),
        COSInteger.ONE, COSInteger.ZERO, COSInteger.ZERO, COSInteger.ONE, COSFloat(tx), COSFloat(ty), op("cm"),
        name, op("Do"),
        op("Q"),
        op("EMC"),
    )

    // ---------------------------------------------------------------------------------------------
    // Taking glyphs out of a text operator
    // ---------------------------------------------------------------------------------------------

    /**
     * Rewrites one text-showing operator so that the glyphs in [remove] (ordinal within the
     * operator → the `TJ` number that moves the pen as the glyph did) are no longer drawn
     * but the pen ends up exactly where it did before.
     */
    fun rewriteTextOperator(
        name: String, operands: List<Any>, remove: Map<Int, Float>, font: PDFont, original: Operator,
    ): List<Any> {
        val result = ArrayList<Any>()
        val elements: List<COSBase>
        when (name) {
            "TJ" -> {
                val arr = operands.firstOrNull() as? COSArray ?: return operands + original
                elements = (0 until arr.size()).map { arr.getObject(it) }
            }
            "Tj" -> {
                val s = operands.firstOrNull() as? COSString ?: return operands + original
                elements = listOf(s)
            }
            "'" -> {
                val s = operands.firstOrNull() as? COSString ?: return operands + original
                result.add(op("T*"))
                elements = listOf(s)
            }
            else -> { // "
                if (operands.size < 3) return operands + original
                val s = operands[2] as? COSString ?: return operands + original
                result.add(operands[0]); result.add(op("Tw"))
                result.add(operands[1]); result.add(op("Tc"))
                result.add(op("T*"))
                elements = listOf(s)
            }
        }

        val array = COSArray()
        val pendingBytes = ByteArrayOutputStream()
        var pendingAdjust = 0f
        var ordinal = 0

        fun flushBytes() {
            if (pendingBytes.size() > 0) {
                array.add(COSString(pendingBytes.toByteArray()))
                pendingBytes.reset()
            }
        }

        fun flushAdjust() {
            if (pendingAdjust != 0f) {
                array.add(COSFloat(pendingAdjust))
                pendingAdjust = 0f
            }
        }

        for (el in elements) {
            when (el) {
                is COSNumber -> {
                    flushBytes()
                    pendingAdjust += el.floatValue()
                }
                is COSString -> {
                    val bytes = el.bytes
                    val input = ByteArrayInputStream(bytes)
                    while (input.available() > 0) {
                        val before = input.available()
                        font.readCode(input)
                        val length = before - input.available()
                        val start = bytes.size - before
                        val adjust = remove[ordinal]
                        if (adjust != null) {
                            flushBytes()
                            pendingAdjust += adjust
                        } else {
                            flushAdjust()
                            pendingBytes.write(bytes, start, length)
                        }
                        ordinal++
                    }
                }
                else -> {} // the interpreter ignores anything else inside a TJ array as well
            }
        }
        flushBytes()
        flushAdjust()
        if (array.size() > 0) {
            result.add(array)
            result.add(op("TJ"))
        }
        return result
    }

    /**
     * What is left in the place of an operator that drew a picture or a form and was taken
     * out: a point that draws nothing and counts as the operator did (see [GlyphExtractor.ticksOf]).
     */
    fun gap(): List<Any> = listOf(COSName.getPDFName(GlyphExtractor.GAP_TAG), op("MP"))

    /** True when the operand of a text-showing operator holds anything to show. */
    fun showsGlyphs(operand: Any?): Boolean = when (operand) {
        is COSString -> operand.bytes.isNotEmpty()
        is COSArray -> (0 until operand.size()).any { (operand.getObject(it) as? COSString)?.bytes?.isNotEmpty() == true }
        else -> false
    }

    // ---------------------------------------------------------------------------------------------
    // Tidying up
    // ---------------------------------------------------------------------------------------------

    private val PAINTS = hashSetOf("S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "sh", "Do", "BI")

    /**
     * Removes the blocks this app wrote into a page's content (`/LSPEdit BMC … EMC` and the
     * like) that no longer draw anything: their paragraph has been edited again, or what they
     * drew has been moved elsewhere. Without this every such change would leave an empty
     * shell, and its font, behind.
     */
    fun dropEmptyBlocks(tokens: List<Any>): ArrayList<Any> {
        val out = ArrayList<Any>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            val next = tokens.getOrNull(i + 1)
            if (tok is COSName && tok.name in OWN_TAGS && next is Operator && next.name == "BMC") {
                // find the matching EMC
                var depth = 0
                var end = -1
                var draws = false
                var j = i + 1
                while (j < tokens.size) {
                    val t = tokens[j]
                    if (t is Operator) {
                        when (t.name) {
                            "BMC", "BDC" -> depth++
                            "EMC" -> {
                                depth--
                                if (depth == 0) end = j
                            }
                            // An operator whose glyphs were all removed is left as pure pen
                            // movement (`[-1234] TJ`); only actual strings draw something.
                            "Tj", "TJ", "'", "\"" -> if (showsGlyphs(tokens[j - 1])) draws = true
                            else -> if (t.name in PAINTS) draws = true
                        }
                    }
                    if (end >= 0) break
                    j++
                }
                if (end >= 0 && !draws) {
                    i = end + 1
                    continue
                }
            }
            out.add(tok)
            i++
        }
        return out
    }

    /** True when [tokens] draw anything: show text, paint a path, a shading, a picture or a form. */
    fun draws(tokens: List<Any>): Boolean {
        for ((i, t) in tokens.withIndex()) {
            if (t !is Operator) continue
            when (t.name) {
                "Tj", "TJ", "'", "\"" -> if (i > 0 && showsGlyphs(tokens[i - 1])) return true
                else -> if (t.name in PAINTS) return true
            }
        }
        return false
    }

    /**
     * The resources [tokens] name, by kind. Names that mean something by themselves
     * (`/DeviceRGB`) are listed like any other: whoever looks them up will not find them.
     */
    fun usedResources(tokens: List<Any>): Map<COSName, Set<COSName>> {
        val used = HashMap<COSName, HashSet<COSName>>()
        fun note(kind: COSName, name: Any?) {
            if (name is COSName) used.getOrPut(kind) { HashSet() }.add(name)
        }
        var start = 0
        for ((i, tok) in tokens.withIndex()) {
            if (tok !is Operator) continue
            val count = i - start
            when (tok.name) {
                "Tf" -> if (count >= 2) note(COSName.FONT, tokens[i - 2])
                "Do" -> if (count >= 1) note(COSName.XOBJECT, tokens[i - 1])
                "gs" -> if (count >= 1) note(COSName.EXT_G_STATE, tokens[i - 1])
                "cs", "CS" -> if (count >= 1) note(COSName.COLORSPACE, tokens[i - 1])
                "scn", "SCN" -> if (count >= 1) note(COSName.PATTERN, tokens[i - 1])
                "sh" -> if (count >= 1) note(COSName.SHADING, tokens[i - 1])
                "BDC", "DP" -> if (count >= 2) note(PROPERTIES, tokens[i - 1])
                "BI" -> {
                    val parameters = tok.imageParameters
                    if (parameters != null) {
                        note(COSName.COLORSPACE, parameters.getDictionaryObject(COSName.CS, COSName.COLORSPACE))
                    }
                }
            }
            start = i + 1
        }
        return used
    }

    /** A resource dictionary with just what [tokens] name, taken from [source]. */
    fun minimalResources(tokens: List<Any>, source: COSDictionary?): COSDictionary {
        val out = COSDictionary()
        out.isDirect = true
        if (source == null) return out
        for ((kind, names) in usedResources(tokens)) {
            val from = source.getDictionaryObject(kind) as? COSDictionary ?: continue
            var list: COSDictionary? = null
            for (name in names) {
                // as it is written there: a reference stays a reference
                val item = from.getItem(name) ?: continue
                val target = list ?: COSDictionary().also {
                    it.isDirect = true
                    out.setItem(kind, it)
                    list = it
                }
                target.setItem(name, item)
            }
        }
        return out
    }

    /**
     * Takes the fonts, forms and graphics states this app added to a page off its list of
     * resources when [tokens], the page's content, no longer use them.
     */
    fun pruneOwn(resources: ResourceEditor, tokens: List<Any>) {
        val used = usedResources(tokens)
        for ((kind, prefix) in OWN_RESOURCES) {
            val existing = resources.dict.getDictionaryObject(kind) as? COSDictionary ?: continue
            val named = used[kind] ?: emptySet()
            val stale = existing.keySet().filter { it.name.startsWith(prefix) && it !in named }
            if (stale.isEmpty()) continue
            val list = resources.sub(kind)
            for (name in stale) list.removeItem(name)
        }
    }

    private val PROPERTIES: COSName = COSName.getPDFName("Properties")

    private val OWN_RESOURCES = listOf(
        COSName.FONT to ParagraphEditor.FONT_PREFIX,
        COSName.XOBJECT to ParagraphEditor.XOBJECT_PREFIX,
        COSName.EXT_G_STATE to ParagraphEditor.GSTATE_PREFIX,
    )
}
