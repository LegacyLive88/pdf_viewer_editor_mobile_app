package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Undo: every edit is one update appended to the file, and taking it back means returning to
 * exactly the bytes the file had before.
 */
@RunWith(RobolectricTestRunner::class)
class UndoTest : PdfTestBase() {

    @Test
    fun undoGoesBackToExactlyTheBytesBeforeEachEdit() {
        val original = fixture("basic.pdf")
        val s = open(original)
        assertFalse(s.canUndo)
        assertNull("nothing to undo yet", s.undo())

        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
        val afterHighlight = s.currentFile.readBytes()
        s.replaceParagraph(paragraphWith(s, 0, "follows"), "Rewritten.")
        val afterEdit = s.currentFile.readBytes()
        assertTrue(afterEdit.copyOf(afterHighlight.size).contentEquals(afterHighlight))
        assertTrue(s.canUndo)

        // first undo: the paragraph is back, the highlight is still there
        val first = s.undo()!!
        assertEquals(EditKind.PARAGRAPH_EDITED, first.kind)
        assertEquals(0, first.pageIndex)
        assertTrue(s.currentFile.readBytes().contentEquals(afterHighlight))
        assertTrue(s.pageTextContent(0).contains("A second paragraph follows"))
        assertFalse(s.pageTextContent(0).contains("Rewritten."))
        assertEquals(1, s.markups(0).size)
        publish("one-undone", s.currentFile, pages = 2,
            mustContain = mapOf(0 to listOf("A second paragraph follows")), mustNotContain = mapOf(0 to listOf("Rewritten.")),
            highlightCount = mapOf(0 to 1), untouchedPrefixOf = original)

        // second undo: the document is the file that was opened, and that very file is used again
        val second = s.undo()!!
        assertEquals(EditKind.HIGHLIGHT_ADDED, second.kind)
        assertSame(original, s.currentFile)
        assertTrue(s.markups(0).isEmpty())
        assertFalse(s.canUndo)
        assertNull(s.undo())
    }

    @Test
    fun afterAnUndoTheDocumentCanBeEditedAgain() {
        val original = fixture("basic.pdf")
        val s = open(original)
        s.replaceParagraph(paragraphWith(s, 0, "Sales"), "A first attempt.")
        s.undo()
        s.replaceParagraph(paragraphWith(s, 0, "Sales"), "A better second attempt.")
        s.addHighlight(selectWords(s, 0, "better", "second"))
        assertTrue(s.pageTextContent(0).contains("A better second attempt."))
        assertFalse(s.pageTextContent(0).contains("first attempt"))

        // the undone edit left nothing behind in the file
        assertFalse(String(s.currentFile.readBytes(), Charsets.ISO_8859_1).contains("LSPF2"))
        val again = reopen(s.currentFile)
        assertTrue(again.pageTextContent(0).contains("A better second attempt."))
        assertEquals(1, again.markups(0).size)
        publish("redone", s.currentFile, pages = 2,
            mustContain = mapOf(0 to listOf("A better second attempt.")), mustNotContain = mapOf(0 to listOf("first attempt", "revenue")),
            highlightCount = mapOf(0 to 1), untouchedPrefixOf = original)

        // undo works its way back through everything done after the first undo as well
        assertEquals(EditKind.HIGHLIGHT_ADDED, s.undo()!!.kind)
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertSame(original, s.currentFile)
    }

    @Test
    fun whatWasSelectedBeforeAnUndoCannotBeUsedAfterwards() {
        val s = open("basic.pdf")
        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
        val selection = selectWords(s, 0, "forecasting.", "forecasting.")
        val paragraph = paragraphWith(s, 0, "follows")
        s.undo()
        try {
            s.addHighlight(selection)
            fail("a selection from before the undo must be refused")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.STALE, e.reason)
        }
        try {
            s.replaceParagraph(paragraph, "x")
            fail("a paragraph from before the undo must be refused")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.STALE, e.reason)
        }
        // asking again works
        s.addHighlight(selectWords(s, 0, "forecasting.", "forecasting."))
        assertEquals(1, s.markups(0).size)
    }

    @Test
    fun aFailedEditIsNotSomethingToUndo() {
        var reject = false
        val verifier = SaveVerifier { candidate, previous, check ->
            if (reject) throw IllegalStateException("simulated")
            reloadVerifier.verify(candidate, previous, check)
        }
        val s = open(fixture("basic.pdf"), verifier)
        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
        val good = s.currentFile.readBytes()
        reject = true
        try {
            s.replaceParagraph(paragraphWith(s, 0, "follows"), "Never saved.")
            fail("the edit must fail")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.VERIFICATION_FAILED, e.reason)
        }
        assertTrue(good.contentEquals(s.currentFile.readBytes()))
        reject = false
        // one undo takes back the highlight, not the edit that never happened
        assertEquals(EditKind.HIGHLIGHT_ADDED, s.undo()!!.kind)
        assertFalse(s.canUndo)
    }

    @Test
    fun editsMadeBeforeTheDocumentWasOpenedCannotBeUndone() {
        val first = open("basic.pdf")
        first.addHighlight(selectWords(first, 0, "Sales", "grew"))
        val later = reopen(first.currentFile)
        assertFalse(later.canUndo)
        assertNull(later.undo())
        assertEquals(1, later.markups(0).size)
    }

    @Test
    fun undoWorksOnEveryFileStructure() {
        for (name in listOf("xref_stream.pdf", "linearized.pdf", "incremental.pdf", "cairo.pdf", "lo_letter.pdf")) {
            if (!fixtureExists(name)) continue
            val original = fixture(name)
            val s = open(original)
            val word = s.wordBoxes(0).first { it.first.length > 3 }.first
            s.addHighlight(selectWords(s, 0, word, word))
            val one = s.currentFile.readBytes()
            s.addHighlight(s.select(0, pointOf(s, 0, s.wordBoxes(0).last().first), pointOf(s, 0, s.wordBoxes(0).last().first))!!)
            s.undo()
            assertTrue(name, one.contentEquals(s.currentFile.readBytes()))
            assertEquals(name, 1, reopen(s.currentFile).markups(0).count { it.kind == MarkupKind.HIGHLIGHT })
            s.undo()
            assertSame(name, original, s.currentFile)
        }
    }
}
