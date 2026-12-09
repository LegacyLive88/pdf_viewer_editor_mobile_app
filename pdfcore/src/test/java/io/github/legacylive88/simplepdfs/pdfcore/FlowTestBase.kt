package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * What the tests of moving text share: a way to write down where everything on a page is –
 * every word, and every line, shape and picture – and to compare two such records.
 *
 * The comparison is the heart of these tests. It does not ask whether a handful of chosen
 * words moved: it goes through *everything* that was on the page before an edit and demands
 * that it is either exactly where it was or exactly as much lower as the edit says, and that
 * it is still read in the same order. What is left over must be the new text, to the letter.
 */
abstract class FlowTestBase : PdfTestBase() {

    /** Makes a paragraph of body text about three lines longer. */
    protected val more = " The treasurer added a note about the accounts of the club, which were audited in March and " +
        "found to be in good order by the two members who had been asked to look at them."

    /** Something that is drawn on a page and is not text. */
    protected class Drawn(val kind: Int, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val box: Quad get() = Quad(left, top, right, top, right, bottom, left, bottom)
        val isPicture: Boolean get() = kind == 1 || kind == 2
        override fun toString(): String =
            String.format(Locale.US, "%s %.1f,%.1f–%.1f,%.1f", arrayOf("shape", "picture", "picture", "shading")[kind], left, top, right, bottom)
    }

    /** Where everything on a page is. */
    protected class Record(val words: List<Pair<String, Quad>>, val drawn: List<Drawn>, val paragraphs: List<String>)

    /** What a page draws besides text, read from the file itself with a fresh reader. */
    protected fun drawn(file: File, page: Int): List<Drawn> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            PageText.extract(doc.getPage(page), page, 0).graphics.map { Drawn(it.kind, it.left, it.top, it.right, it.bottom) }
        }
    }

    protected fun record(s: PdfSession, page: Int) = Record(s.wordBoxes(page), drawn(s.currentFile, page), s.paragraphTexts(page))

    /** The same from what the session itself holds of the page: quick, for tests that look at many pages. */
    protected fun recordFromMemory(s: PdfSession, page: Int) = Record(
        s.wordBoxes(page), s.graphicBoxes(page).map { Drawn(it[0].toInt(), it[1], it[2], it[3], it[4]) }, s.paragraphTexts(page),
    )

    protected fun show(q: Quad): String = String.format(Locale.US, "%.1f,%.1f–%.1f,%.1f", q.left, q.top, q.right, q.bottom)

    /** True for what stood wholly between two heights of the page (display space). */
    protected fun between(top: Float, bottom: Float): (Quad) -> Boolean = { it.top >= top && it.bottom <= bottom }

    /** The same, within a part of the page's width. */
    protected fun within(left: Float, top: Float, right: Float, bottom: Float): (Quad) -> Boolean =
        { it.left >= left && it.right <= right && it.top >= top && it.bottom <= bottom }

    protected val nothing: (Quad) -> Boolean = { false }

    protected fun movedArea(page: Int, left: Float, top: Float, right: Float, bottom: Float, down: Float): String =
        String.format(Locale.US, "%d:%.2f,%.2f,%.2f,%.2f:%.2f", page, left, top, right, bottom, down)

    private fun near(a: Quad, b: Quad, down: Float, tolerance: Float): Boolean =
        abs(a.left - b.left) <= tolerance && abs(a.right - b.right) <= tolerance &&
            abs(a.top - b.top - down) <= tolerance && abs(a.bottom - b.bottom - down) <= tolerance

    /**
     * Compares a page with what it was before a paragraph was edited. Every word outside that
     * paragraph, and everything that is drawn, must be where it was – or lower by [down]
     * points where [moves] says so of the place it had – and the words must be read in the
     * order they were read in before.
     *
     * @param edited the paragraph as it was before the edit; null when no paragraph is left out
     * @param stretches for lines and shapes: true when only the lower end is to be lower by [down]
     * @return the words that are new on the page, in the order they are read
     */
    protected fun assertFlowed(
        before: Record, after: Record, edited: ParagraphInfo?, down: Float,
        moves: (Quad) -> Boolean, stretches: (Drawn) -> Boolean = { false },
    ): List<String> {
        val used = BooleanArray(after.words.size)
        var last = -1
        var movedWords = 0
        for ((word, box) in before.words) {
            val cx = (box.left + box.right) / 2
            val cy = (box.top + box.bottom) / 2
            if (edited != null && edited.quads.any { it.contains(cx, cy) }) continue
            val d = if (moves(box)) down else 0f
            if (d != 0f) movedWords++
            var found = -1
            for (i in after.words.indices) {
                if (!used[i] && after.words[i].first == word && near(after.words[i].second, box, d, 0.05f)) {
                    found = i
                    break
                }
            }
            if (found < 0) {
                fail("'$word' at ${show(box)} should be " + (if (d == 0f) "where it was" else "$d lower") +
                    "; it is at " + after.words.filter { it.first == word }.map { show(it.second) })
            }
            used[found] = true
            if (found < last) fail("'$word' at ${show(box)} is read earlier than what was read before it")
            last = found
        }
        if (down != 0f && moves !== nothing) assertTrue("no word was expected to move: the test asks nothing", movedWords > 0)

        assertEquals("number of things drawn: ${after.drawn}", before.drawn.size, after.drawn.size)
        val taken = BooleanArray(after.drawn.size)
        for (g in before.drawn) {
            val stretched = stretches(g)
            val goes = !stretched && moves(g.box)
            val top = if (goes) g.top + down else g.top
            val bottom = if (goes || stretched) g.bottom + down else g.bottom
            val i = after.drawn.indices.firstOrNull {
                val a = after.drawn[it]
                !taken[it] && a.kind == g.kind && abs(a.left - g.left) <= 0.1f && abs(a.right - g.right) <= 0.1f &&
                    abs(a.top - top) <= 0.1f && abs(a.bottom - bottom) <= 0.1f
            }
            if (i == null) {
                fail("$g should be " + (if (goes) "$down lower" else if (stretched) "$down longer" else "where it was") + "; drawn now: ${after.drawn}")
            } else {
                taken[i] = true
            }
        }
        return after.words.filterIndexed { i, _ -> !used[i] }.map { it.first }
    }

    /**
     * The same question as [assertFlowed] where the test does not say what moves: every word
     * outside the edited paragraph and everything drawn is where it was, or lower by [down];
     * a line or shape may also have only its lower end lower by [down]. The words are read
     * in the order they were read in.
     *
     * @param wordsToo false when the new text may lie over other text (it did not fit and no
     *   room could be made), which muddles the words of both; only what is drawn is looked at then
     * @return the words that are new on the page, in the order they are read
     */
    protected fun assertMovedOrStayed(
        label: String, before: Record, after: Record, edited: ParagraphInfo?, down: Float, wordsToo: Boolean = true,
    ): List<String> {
        val used = BooleanArray(after.words.size)
        if (wordsToo) {
            var last = -1
            for ((word, box) in before.words) {
                val cx = (box.left + box.right) / 2
                val cy = (box.top + box.bottom) / 2
                if (edited != null && edited.quads.any { it.contains(cx, cy) }) continue
                var found = -1
                for (i in last + 1 until after.words.size) {
                    val a = after.words[i]
                    if (!used[i] && a.first == word && (near(a.second, box, 0f, 0.05f) || (down != 0f && near(a.second, box, down, 0.05f)))) {
                        found = i
                        break
                    }
                }
                if (found < 0) {
                    fail("$label: '$word' at ${show(box)} should be where it was or $down lower, and read after what was read before it" +
                        "; it is at " + after.words.filter { it.first == word }.map { show(it.second) })
                }
                used[found] = true
                last = found
            }
        }
        assertEquals("$label: number of things drawn", before.drawn.size, after.drawn.size)
        val taken = BooleanArray(after.drawn.size)
        for (g in before.drawn) {
            val i = after.drawn.indices.firstOrNull {
                val a = after.drawn[it]
                !taken[it] && a.kind == g.kind && abs(a.left - g.left) <= 0.1f && abs(a.right - g.right) <= 0.1f &&
                    ((abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom) <= 0.1f) ||
                        (abs(a.top - g.top - down) <= 0.1f && abs(a.bottom - g.bottom - down) <= 0.1f) ||
                        (g.kind == 0 && abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom - down) <= 0.1f))
            }
            if (i == null) fail("$label: $g should be where it was, $down lower or $down longer; drawn now: ${after.drawn}") else taken[i] = true
        }
        return after.words.filterIndexed { i, _ -> !used[i] }.map { it.first }
    }

    /** Two records of the same page that must not differ at all. */
    protected fun assertSamePage(expected: Record, actual: Record) {
        assertEquals(expected.paragraphs, actual.paragraphs)
        assertEquals(emptyList<String>(), assertFlowed(expected, actual, null, 0f, nothing))
    }

    /** The words of a text as a page would give them. */
    protected fun wordsOf(text: String): List<String> = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** The boxes of the links on a page (display space); for pages that are not turned. */
    protected fun linkBoxes(file: File, page: Int): List<Quad> = annotationBoxes(file, page, "Link")

    /** The boxes of everything of one kind that lies on a page – "Link", "Widget", "Highlight" – in the order of the file. */
    protected fun annotationBoxes(file: File, page: Int, kind: String): List<Quad> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val height = p.mediaBox.height
            p.annotations.filter { it.subtype == kind }.map {
                val r = it.rectangle
                Quad(r.lowerLeftX, height - r.upperRightY, r.upperRightX, height - r.upperRightY,
                    r.upperRightX, height - r.lowerLeftY, r.lowerLeftX, height - r.lowerLeftY)
            }
        }
    }

    /**
     * How a page's content is built after moves: the number of blocks of moved content that
     * the page draws, and whether a block of moved content draws another one. (It must not:
     * however often text is moved, the page stays one level deep.)
     */
    protected fun flowBlocks(file: File, page: Int): Pair<Int, Boolean> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val content = p.contents?.use { String(it.readBytes(), Charsets.ISO_8859_1) } ?: ""
            val blocks = Regex("/LSPFlow\\d*\\s+BMC").findAll(content).count()
            var nested = false
            val forms = p.resources?.cosObject?.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            if (forms != null) {
                for (key in forms.keySet()) {
                    val stream = forms.getDictionaryObject(key) as? COSStream ?: continue
                    if (stream.getNameAsString(COSName.SUBTYPE) != "Form") continue
                    val text = stream.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) }
                    if (text.contains("/LSPFlow")) nested = true
                }
            }
            Pair(blocks, nested)
        }
    }

    protected fun sameBytes(a: File, b: File): Boolean = a.readBytes().contentEquals(b.readBytes())
}
