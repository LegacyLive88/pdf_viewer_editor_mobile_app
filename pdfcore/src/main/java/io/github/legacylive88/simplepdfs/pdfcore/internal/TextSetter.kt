package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import kotlin.math.max

/**
 * Sets text in the fonts that come with the app: measures it, breaks it into lines, and
 * writes lines into the content of a page.
 *
 * One setter serves one edit. Its fonts are embedded into the document as subsets, and a
 * subset can only be made when every character is known – so text may be written to several
 * pages (a paragraph that runs on onto the next one), and [finish] is called once at the end.
 */
internal class TextSetter(
    private val doc: PDDocument,
    private val fonts: FontBook,
    style: FontBook.Style,
) {
    /** A font being embedded for this edit. */
    private inner class Face(val asset: String) {
        var loaded: PDType0Font? = null
        var used = false
        fun font(): PDType0Font = loaded ?: fonts.open(asset).use { PDType0Font.load(doc, it, true) }.also { loaded = it }
    }

    private val primary = Face(style.asset)
    private val fallback = Face(FontBook.FALLBACK_ASSET)

    private fun faceFor(cp: Int): Face = if (cp == ' '.code || fonts.hasGlyph(primary.asset, cp)) primary else fallback

    private val widths = HashMap<Int, Float>()

    /** Advance width of one character at font size 1. */
    val measure: (Int) -> Float = { cp ->
        widths.getOrPut(cp) {
            try {
                faceFor(cp).font().getStringWidth(String(Character.toChars(cp))) / 1000f
            } catch (_: Exception) {
                0.5f
            }
        }
    }

    /** [text] broken into lines that fit the width [plan] gives a paragraph, at type of [size] points. */
    fun wrap(plan: ParagraphEditor.Plan, text: String, size: Float): List<TextLayout.Line> {
        // A hair of tolerance so text that fitted before the edit still fits after rounding.
        val slack = 0.02f * size
        val first = max(lineWidth(plan, 0) + slack, size) / size
        val other = max(lineWidth(plan, 1) + slack, size) / size
        return TextLayout.wrap(text, first, other, measure)
    }

    /**
     * Writes the lines [from] until [to] of [lines] as one block of text (`/LSPEdit BMC … EMC`).
     *
     * @param geom the page they are written to
     * @param size size of the type, in points
     * @param baseline where line `i` stands, measured as [ParagraphEditor.Plan.firstBaseline] is
     * @param preamble operators to put in front of the text, inside the block's `q … Q`: what
     *   takes the graphics state back to that of a page that has drawn nothing yet, where the
     *   block is not written into such a state anyway
     */
    fun write(
        out: MutableList<Any>, resources: ResourceEditor, geom: PageGeometry, plan: ParagraphEditor.Plan,
        lines: List<TextLayout.Line>, from: Int, to: Int, size: Float, baseline: (Int) -> Float,
        preamble: List<Any> = emptyList(),
    ) {
        fun op(name: String) = ContentTokens.op(name)
        // Tag the block as ours so it can be given back its place in reading order when read.
        out.add(COSName.getPDFName(GlyphExtractor.EDIT_TAG))
        out.add(op("BMC"))
        out.add(op("q"))
        out.addAll(preamble)
        out.add(op("BT"))
        out.add(COSInteger.ZERO); out.add(op("Tc"))
        out.add(COSInteger.ZERO); out.add(op("Tw"))
        out.add(COSInteger.get(100)); out.add(op("Tz"))
        out.add(COSInteger.ZERO); out.add(op("Ts"))
        out.add(COSInteger.ZERO); out.add(op("Tr"))
        out.add(COSFloat(((plan.color shr 16) and 0xFF) / 255f))
        out.add(COSFloat(((plan.color shr 8) and 0xFF) / 255f))
        out.add(COSFloat((plan.color and 0xFF) / 255f))
        out.add(op("rg"))

        // Text axes in user space: along the baseline, and "up" from it.
        val d2u = geom.displayToUser
        val f = plan.frame
        val ax = d2u.vx(f.dirX.toDouble(), f.dirY.toDouble())
        val ay = d2u.vy(f.dirX.toDouble(), f.dirY.toDouble())
        val bx = d2u.vx(f.dirY.toDouble(), -f.dirX.toDouble())
        val by = d2u.vy(f.dirY.toDouble(), -f.dirX.toDouble())

        var current: Face? = null
        for (index in from until to) {
            val line = lines[index]
            if (line.words.isEmpty()) continue
            val start = startOf(plan, line, index, size)
            val v = baseline(index)
            val dx = f.x(start, v).toDouble()
            val dy = f.y(start, v).toDouble()
            out.add(COSFloat(ax.toFloat())); out.add(COSFloat(ay.toFloat()))
            out.add(COSFloat(bx.toFloat())); out.add(COSFloat(by.toFloat()))
            out.add(COSFloat(d2u.x(dx, dy).toFloat())); out.add(COSFloat(d2u.y(dx, dy).toFloat()))
            out.add(op("Tm"))

            val adjustment = -stretchOf(plan, line, index, size) * 1000f / size

            val s = line.text
            var array = COSArray()
            val run = StringBuilder()
            var runFace: Face? = null

            fun flushRun() {
                if (run.isEmpty()) return
                val pd = runFace!!.font()
                var i = 0
                while (i < run.length) {
                    val cp = run.codePointAt(i)
                    pd.addToSubset(cp)
                    i += Character.charCount(cp)
                }
                array.add(COSString(pd.encode(run.toString())))
                run.setLength(0)
            }

            fun flushArray() {
                flushRun()
                if (array.size() > 0) {
                    out.add(array)
                    out.add(op("TJ"))
                    array = COSArray()
                }
            }

            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                val face = faceFor(cp)
                if (face !== runFace) {
                    flushArray()
                    runFace = face
                    if (face !== current) {
                        val font = face.font().cosObject
                        face.used = true
                        out.add(resources.nameOf(COSName.FONT, font) ?: resources.add(COSName.FONT, ParagraphEditor.FONT_PREFIX, font))
                        out.add(COSFloat(size))
                        out.add(op("Tf"))
                        current = face
                    }
                }
                run.appendCodePoint(cp)
                if (cp == ' '.code && adjustment != 0f) {
                    flushRun()
                    array.add(COSFloat(adjustment))
                }
            }
            flushArray()
        }
        out.add(op("ET"))
        out.add(op("Q"))
        out.add(op("EMC"))
    }

    /** Builds the subset font programs, now that every character is known. Call once, after the last [write]. */
    fun finish() {
        for (face in arrayOf(primary, fallback)) {
            val pd = face.loaded ?: continue
            if (face.used) pd.subset()
        }
    }

    companion object {
        /** The width line [index] of a paragraph may take up. */
        fun lineWidth(plan: ParagraphEditor.Plan, index: Int): Float = when (plan.alignment) {
            Alignment.LEFT, Alignment.JUSTIFIED -> plan.right - (if (index == 0) plan.firstLeft else plan.bodyLeft)
            Alignment.RIGHT -> plan.right - plan.leftLimit
            Alignment.CENTER -> 2f * plan.halfWidth
        }

        /** Where [line], line [index] of a paragraph, begins along its baseline when set at [size] points. */
        fun startOf(plan: ParagraphEditor.Plan, line: TextLayout.Line, index: Int, size: Float): Float = when (plan.alignment) {
            Alignment.LEFT, Alignment.JUSTIFIED -> if (index == 0) plan.firstLeft else plan.bodyLeft
            Alignment.RIGHT -> plan.right - line.width * size
            Alignment.CENTER -> plan.centre - line.width * size / 2f
        }

        /**
         * By how much each space between the words of [line] is widened so that the line fills
         * its width. More than nothing only in justified text, never on a last line, and not
         * when it would tear the line apart.
         */
        fun stretchOf(plan: ParagraphEditor.Plan, line: TextLayout.Line, index: Int, size: Float): Float {
            if (plan.alignment != Alignment.JUSTIFIED || line.last || line.spaces == 0) return 0f
            val each = (lineWidth(plan, index) - line.width * size) / line.spaces
            return if (each > 0f && each <= ParagraphEditor.MAX_JUSTIFY_STRETCH * size) each else 0f
        }
    }
}
