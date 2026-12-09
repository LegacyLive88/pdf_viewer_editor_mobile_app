package io.github.legacylive88.simplepdfs.pdfcore

import io.github.legacylive88.simplepdfs.pdfcore.internal.TextLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.TreeMap

/**
 * Editing a paragraph moves what is below it – tried on *every* test document, page by page
 * and paragraph by paragraph, whatever is in it: other producers' files, turned pages, text
 * inside forms that pages share, scans, forms to fill in, signed and protected files.
 *
 * Nothing here knows what a page looks like. What is asked is what must hold on any page:
 *  - the edit is made, and the attempt to move things never goes wrong half way (it either
 *    moves them, finds nothing to move, or leaves the page as it is for a reason it can name);
 *  - every other word of the page and everything drawn on it is where it was or lower by
 *    exactly as much as the result says, and is read in the order it was read in;
 *  - the pages before and after are untouched;
 *  - undoing the edit gives back the page as it was.
 *
 * The documents with layouts made for the purpose are looked at closely in
 * [ParagraphFlowTest] and [FlowLayoutsTest].
 */
@RunWith(RobolectricTestRunner::class)
class FlowSweepTest : FlowTestBase() {

    /** Every test document that opens without a password. */
    private val documents = listOf(
        "a4_turned.pdf", "annotated.pdf", "basic.pdf", "big.pdf", "boxes.pdf", "cairo.pdf", "chrome_article.pdf", "columns.pdf",
        "encrypted_owner.pdf", "extras.pdf", "flow.pdf", "flow_odd.pdf", "flow_table.pdf", "form_boxes.pdf", "form_pages.pdf",
        "form_shared.pdf", "form_stamp.pdf", "form_xfa.pdf", "fpdf_unicode.pdf", "incremental.pdf", "justified.pdf", "layers.pdf",
        "linearized.pdf", "lo_letter.pdf", "matplotlib_type3.pdf", "operators.pdf", "page_tree.pdf", "pool.pdf", "rotated.pdf",
        "scan.pdf", "signed.pdf", "tight.pdf", "xref_stream.pdf",
    )

    /** How the edits of a run ended, for the summary that is written next to the test results. */
    private val outcomes = TreeMap<String, TreeMap<String, Int>>()

    private fun note(document: String, outcome: String) {
        val counts = outcomes.getOrPut(document) { TreeMap() }
        counts[outcome] = (counts[outcome] ?: 0) + 1
    }

    /** Every edit by itself: which paragraph, what came of it and why. */
    private val log = StringBuilder()

    /** The paragraphs of a page that can be edited, in reading order, each once. */
    private fun paragraphsOf(s: PdfSession, page: Int): List<ParagraphInfo> {
        val seen = HashSet<Int>()
        val out = ArrayList<ParagraphInfo>()
        for ((_, box) in s.wordBoxes(page)) {
            val info = s.paragraphAt(page, PdfPoint((box.left + box.right) / 2f, (box.top + box.bottom) / 2f)) ?: continue
            if (seen.add(info.paragraphIndex) && info.editable) out.add(info)
        }
        return out
    }

    /** A handful of [all], spread over the page: the first, the last and some in between. */
    private fun <T> sample(all: List<T>, count: Int): List<T> {
        if (all.size <= count) return all
        return (0 until count).map { all[it * (all.size - 1) / (count - 1)] }.distinct()
    }

    private fun squeezed(text: String): String = text.filter { !it.isWhitespace() }

    /**
     * Makes one edit, checks the page, takes the edit back and checks that the page is what
     * it was. Returns how the edit ended.
     */
    private fun tryEdit(document: String, s: PdfSession, page: Int, index: Int, newText: (String) -> String): String {
        // found anew every time: an edit and its undoing give the page a new revision
        val paragraph = paragraphsOf(s, page).getOrNull(index) ?: return "gone"
        val label = "$document page ${page + 1} '${paragraph.text.take(24)}'"
        val text = newText(paragraph.text)
        if (s.unsupportedCharacters(paragraph, text).isNotEmpty()) return "characters"
        val before = recordFromMemory(s, page)
        val neighbours = listOf(page - 1, page + 1).filter { it in 0 until s.pageCount }.associateWith { s.wordBoxes(it) }
        val depth = s.undoDepth

        val result = s.replaceParagraph(paragraph, text)
        assertNotEquals("$label: moving was begun and went wrong (${s.lastFlowNote})", FlowObstacle.FAILED, result.flowObstacle)
        val outcome = when {
            !result.changed -> "unchanged"
            result.flow == TextFlow.MOVED -> "moved"
            result.flow == TextFlow.NOT_NEEDED -> "nothing to move"
            else -> "in place: ${result.flowObstacle}"
        }
        log.append(String.format(java.util.Locale.US, "%-58s %2d → %2d lines  %-28s %7.1f  %s%n", label, paragraph.quads.size, result.lineCount, outcome,
            result.movedBy, s.lastFlowNote ?: ""))
        if (result.flow == TextFlow.MOVED) assertTrue("$label: moved by nothing", result.movedBy != 0f) else assertEquals(label, 0f, result.movedBy, 0f)
        if (result.flow != TextFlow.LEFT_IN_PLACE) assertEquals("$label: ${result.flow} with an obstacle", null, result.flowObstacle)
        if (result.changed) {
            assertEquals("$label: one edit, one step to undo", depth + 1, s.undoDepth)
            val after = recordFromMemory(s, page)
            // where the text did not fit and nothing could make room, it may lie over what follows
            val clean = !result.overflowed
            val fresh = assertMovedOrStayed(label, before, after, paragraph, result.movedBy, wordsToo = clean)
            if (clean) assertEquals("$label: the new words", squeezed(TextLayout.sanitize(text)), squeezed(fresh.joinToString(" ")))
            for ((other, words) in neighbours) assertEquals("$label: page ${other + 1} was touched", words, s.wordBoxes(other))
            assertFalse("$label: a block of moved content draws another", flowBlocks(s.currentFile, page).second)
            s.undo()
        }
        assertEquals(label, depth, s.undoDepth)
        assertSamePage(before, recordFromMemory(s, page))
        return outcome
    }

    @Test
    fun everyParagraphOfEveryDocumentCanBeMadeLongerShorterAndEmptyAndThePageStaysInOrder() {
        var edits = 0
        for (document in documents) {
            if (!fixtureExists(document)) continue
            val s = open(document)
            if (!s.capabilities.canEditContent) {
                note(document, "may not be edited")
                continue
            }
            val pages = (listOf(0, 1, 2, s.pageCount - 1)).filter { it in 0 until s.pageCount }.distinct()
            for (page in pages) {
                val all = paragraphsOf(s, page)
                if (all.isEmpty()) {
                    note(document, "no text to edit")
                    continue
                }
                val chosen = sample(all.indices.toList(), 5)
                for ((n, index) in chosen.withIndex()) {
                    note(document, "longer – " + tryEdit(document, s, page, index) { it + more })
                    note(document, "shorter – " + tryEdit(document, s, page, index) { it.split(' ').take(2).joinToString(" ") })
                    edits += 2
                    if (n == 0 || n == chosen.size - 1) {
                        note(document, "emptied – " + tryEdit(document, s, page, index) { "" })
                        edits++
                    }
                }
            }
            assertFalse("$document: everything was taken back", s.canUndo)
        }
        val summary = StringBuilder()
        for ((document, counts) in outcomes) {
            summary.append(document).append('\n')
            for ((outcome, n) in counts) summary.append(String.format(java.util.Locale.US, "  %3d  %s%n", n, outcome))
        }
        File("build/flow-sweep.txt").writeText(summary.toString())
        File("build/flow-sweep-edits.txt").writeText(log.toString())
        assertTrue("only $edits edits were tried", edits > 300)
        // the sweep is worth something only if things did move in it
        val moved = outcomes.values.sumOf { counts -> counts.filterKeys { it.endsWith("moved") }.values.sum() }
        assertTrue("only $moved edits moved anything", moved > 100)
    }
}
