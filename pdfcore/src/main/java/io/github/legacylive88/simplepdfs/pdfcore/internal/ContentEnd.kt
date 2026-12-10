package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDPage
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException

/**
 * What the content of a page leaves behind when it has run to its end.
 *
 * Something that is added behind the content of a page meets whatever that content left in
 * force: a coordinate system that was scaled or turned and never set back, a clipping area,
 * transparency, a layer that was begun and not ended. Programs that write PDFs are not obliged
 * to tidy up after themselves, and many do not. This class finds out, from the operators
 * alone and without interpreting them, what is still open at the end, so that it can be closed
 * before anything is added (see [ImageStamp]).
 *
 * The graphics state is kept on a stack: `q` puts a copy of it aside, `Q` brings the last copy
 * back. Whatever happens between a `q` and its `Q` is therefore without consequence for what
 * follows. Only two things can reach the end of the content: changes made outside every
 * `q … Q` pair, and pairs that were never closed.
 */
internal class ContentEnd private constructor(
    /** `q` that were never closed by a `Q`. */
    @JvmField val unclosedSaves: Int,
    /** `Q` that had no `q` to close. Viewers ignore them. */
    @JvmField val strayRestores: Int,
    /** The content ends inside a text object (`BT` without `ET`). */
    @JvmField val inText: Boolean,
    /** Marked-content sequences (`BMC`, `BDC`) that were never ended. A layer is one. */
    @JvmField val openMarks: Int,
    /** Something outside every `q … Q` pair changed the graphics state. */
    @JvmField val stateChanged: Boolean,
) {
    /** True when what is added behind this content starts out as a page does: nothing is in force. */
    val clean: Boolean get() = !stateChanged && unclosedSaves == 0 && !inText && openMarks == 0

    companion object {
        /**
         * Reads the content of [page] to its end.
         *
         * @throws PdfEditException with [PdfEditException.Reason.PAGE_CONTENT_UNREADABLE] when
         *   the content cannot be read, or when it is out of balance in the one way that cannot
         *   be put right from outside (see [SURPLUS]).
         */
        fun of(page: PDPage): ContentEnd {
            try {
                val parser = PDFStreamParser(page)
                return scan { parser.parseNextToken() }
            } catch (e: PdfEditException) {
                throw e
            } catch (e: Exception) {
                throw PdfEditException(
                    PdfEditException.Reason.PAGE_CONTENT_UNREADABLE,
                    "The content of this page cannot be read: ${e.message}", e,
                )
            }
        }

        /** The same for content that has been read already (see [ContentTokens.parse]), or for a part of it. */
        fun of(tokens: List<Any>): ContentEnd {
            val each = tokens.iterator()
            return scan { if (each.hasNext()) each.next() else null }
        }

        private inline fun scan(next: () -> Any?): ContentEnd {
            var depth = 0
            var stray = 0
            var inText = false
            var marks = 0
            var changed = false
            // A surplus Q came after the state had been changed outside every pair.
            var resetPending = false
            while (true) {
                val token = next() ?: break
                if (token !is Operator) continue
                when (val name = token.name) {
                    "q" -> depth++
                    "Q" -> if (depth > 0) {
                        depth--
                    } else {
                        stray++
                        if (changed) resetPending = true
                    }
                    "BT" -> inText = true
                    "ET" -> inText = false
                    "BMC", "BDC" -> marks++
                    "EMC" -> if (marks > 0) marks--
                    else -> {
                        if (resetPending && name in PAINTING) {
                            throw PdfEditException(PdfEditException.Reason.PAGE_CONTENT_UNREADABLE, SURPLUS)
                        }
                        if (depth == 0 && name !in HARMLESS) changed = true
                    }
                }
            }
            return ContentEnd(depth, stray, inText, marks, changed)
        }

        /**
         * The one imbalance that cannot be closed from outside. To put the state back to what
         * a page starts with, the content is put between a `q` in front of it and a `Q` behind
         * it. A surplus `Q` inside the content, which viewers ignore, would now close that
         * `q` instead, and from there on the page would be drawn in the state it started with
         * rather than in the state the content had set up by then. That is harmless when
         * nothing had been set up (then both are the same; one more `q` in front makes up for
         * the one that was used up), and when nothing is drawn afterwards. Otherwise adding to
         * the page would change how the page itself looks, and so nothing is added.
         */
        private const val SURPLUS =
            "The content of this page closes more graphics states than it opens, in a way that does not allow adding to it"

        /** Operators that put something on the page. */
        @JvmField
        val PAINTING: Set<String> = hashSetOf(
            "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "sh", "Do", "BI", "Tj", "TJ", "'", "\"",
        )

        /**
         * Operators that leave the graphics state as it is: paths and painting them, pictures,
         * showing and positioning text, and the brackets that carry no state. Everything else
         * – also what this list does not know – counts as a change.
         */
        @JvmField
        val HARMLESS: Set<String> = hashSetOf(
            "m", "l", "c", "v", "y", "h", "re", "n",
            "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "sh", "Do", "BI",
            "Tj", "TJ", "'", "Td", "Tm", "T*",
            "MP", "DP", "BX", "EX",
        )
    }
}
