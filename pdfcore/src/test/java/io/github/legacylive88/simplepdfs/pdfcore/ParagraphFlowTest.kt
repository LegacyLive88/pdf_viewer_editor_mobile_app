package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

/**
 * Editing a paragraph moves what is below it: the plain cases, on a report of four pages
 * (`flow.pdf`) that has a running head and a page number on every page, a picture with a
 * frame and a caption, a heading with a rule, a list, and a link.
 *
 * Tables, columns, pictures beside the text and pages written in odd ways are the subject of
 * [FlowLayoutsTest]; every other test document is gone through in [FlowSweepTest].
 */
@RunWith(RobolectricTestRunner::class)
class ParagraphFlowTest : FlowTestBase() {

    @Test
    fun aShorterParagraphPullsUpWhatIsBelowIt() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val alpha = paragraphWith(s, 0, "Alpha:")
        assertEquals(4, alpha.quads.size)
        val before = record(s, 0)
        val nextPage = s.wordBoxes(1)

        val newText = "Alpha: The club had a busy year."
        val result = s.replaceParagraph(alpha, newText)
        assertTrue(result.changed)
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals("three lines of 14 points less", -42f, result.movedBy, 0.01f)
        assertEquals(1, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)
        assertFalse(result.overflowed)

        // Everything from the next paragraph down to the last line of the page came up: text,
        // the picture, its frame and caption, the heading and its rule, the list. The running
        // head, its rule, the title above and the page number below stayed.
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, alpha, -42f, between(150f, 780f)))
        assertEquals("read in the order it was read in", before.paragraphs.map { if (it.startsWith("Alpha:")) newText else it }, after.paragraphs)
        val now = paragraphWith(s, 0, "Alpha:")
        assertEquals("the first line stays where it was", alpha.quads[0].y4, now.quads[0].y4, 0.6f)
        assertEquals(alpha.quads[0].x4, now.quads[0].x4, 0.6f)
        assertEquals("the next page is not touched", nextPage, s.wordBoxes(1))
        assertEquals("one block of moved content", Pair(1, false), flowBlocks(s.currentFile, 0))

        // on disk: the original untouched, the change appended, and read the same by a new session
        assertTrue(sameBytesPrefix(original, s.currentFile))
        val again = reopen(s.currentFile)
        assertSamePage(after, record(again, 0))
        publish("pulled-up", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf(newText, "Annual report", "Bravo: Junior crews", "Figure 1: the boathouse", "Page 1 of 4"),
                1 to listOf("Golf:")),
            mustNotContain = mapOf(0 to listOf("Alpha: The club had a busy year on")),
            untouchedPrefixOf = original, changedAreas = areasOf(alpha),
            movedAreas = listOf(movedArea(0, 60f, 152f, 535f, 780f, -42f)), unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun aLongerParagraphPushesDownWhatIsBelowItAndALinkGoesWithItsText() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val golf = paragraphWith(s, 1, "Golf:")
        val before = record(s, 1)
        val link = linkBoxes(s.currentFile, 1).single()
        val hotel = paragraphWith(s, 1, "Hotel:")
        assertTrue("the link lies on the first words of the paragraph below", abs(link.top - hotel.top) < 4f)
        val pages = listOf(0, 2, 3).associateWith { s.wordBoxes(it) }

        val newText = golf.text + more
        val result = s.replaceParagraph(golf, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("two lines more", 28f, result.movedBy, 0.01f)
        assertEquals(golf.quads.size + 2, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)

        val after = record(s, 1)
        assertEquals(wordsOf(newText), assertFlowed(before, after, golf, 28f, between(170f, 780f)))
        assertEquals(before.paragraphs.map { if (it.startsWith("Golf:")) newText else it }, after.paragraphs)
        val linkNow = linkBoxes(s.currentFile, 1).single()
        assertEquals(link.top + 28f, linkNow.top, 0.01f)
        assertEquals(link.bottom + 28f, linkNow.bottom, 0.01f)
        assertEquals(link.left, linkNow.left, 0.01f)
        assertEquals(link.right, linkNow.right, 0.01f)
        for ((page, words) in pages) assertEquals("page $page", words, s.wordBoxes(page))

        val again = reopen(s.currentFile)
        assertSamePage(after, record(again, 1))
        val now = paragraphWith(s, 1, "Golf:")
        publish("pushed-down", s.currentFile, pages = 4,
            mustContain = mapOf(1 to listOf(newText, "Hotel:", "Page 2 of 4")),
            untouchedPrefixOf = original, changedAreas = areasOf(golf, now),
            movedAreas = listOf(movedArea(1, 60f, 172f, 535f, 240f, 28f)), unchangedPages = listOf(0, 2, 3),
            links = listOf("1>uri"))
    }

    @Test
    fun emptyingAParagraphLetsWhatFollowedItTakeItsPlace() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val golf = paragraphWith(s, 1, "Golf:")
        val hotel = paragraphWith(s, 1, "Hotel:")
        val before = record(s, 1)

        val result = s.replaceParagraph(golf, "  ")
        assertTrue(result.changed)
        assertEquals(0, result.lineCount)
        assertEquals(TextFlow.MOVED, result.flow)
        // the next paragraph begins where the emptied one began
        assertEquals(golf.top - hotel.top, result.movedBy, 0.3f)

        val after = record(s, 1)
        assertEquals(emptyList<String>(), assertFlowed(before, after, golf, result.movedBy, between(170f, 780f)))
        assertEquals(before.paragraphs.filter { !it.startsWith("Golf:") }, after.paragraphs)
        assertEquals(golf.quads[0].y4, paragraphWith(s, 1, "Hotel:").quads[0].y4, 0.05f)
        publish("emptied", s.currentFile, pages = 4, mustContain = mapOf(1 to listOf("Hotel:")), mustNotContain = mapOf(1 to listOf("Golf:")),
            untouchedPrefixOf = original, changedAreas = areasOf(golf),
            movedAreas = listOf(movedArea(1, 60f, 172f, 535f, 240f, result.movedBy)), unchangedPages = listOf(0, 2, 3))
    }

    @Test
    fun theLastParagraphOfAPageGrowsIntoTheRoomBelowIt() {
        val s = open("flow.pdf")
        val india = paragraphWith(s, 2, "India:")
        val before = record(s, 2)
        val newText = india.text + more
        val result = s.replaceParagraph(india, newText)
        assertTrue(result.changed)
        assertEquals("nothing is below it", TextFlow.NOT_NEEDED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertEquals(india.quads.size + 2, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)
        assertEquals(wordsOf(newText), assertFlowed(before, record(s, 2), india, 0f, nothing))
        assertEquals("nothing was moved, so no block of moved content", Pair(0, false), flowBlocks(s.currentFile, 2))
    }

    @Test
    fun onAFullPageTheParagraphIsEditedInTheRoomItHas() {
        // The last line of page 1 stands where the text of this document ends: nothing can
        // go further down. (Taking what no longer fits to the next page is the next step.)
        val s = open("flow.pdf")
        val bravo = paragraphWith(s, 0, "Bravo:")
        val before = record(s, 0)
        val result = s.replaceParagraph(bravo, bravo.text + more)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.PAGE_FULL, result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertFlowed(before, record(s, 0), bravo, 0f, nothing)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 0))
    }

    @Test
    fun whatEveryPageHasIsEditedWhereItIs() {
        val s = open("flow.pdf")
        val head = paragraphWith(s, 0, "Riverside")
        val before = record(s, 0)
        val result = s.replaceParagraph(head, head.text + more)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals("a running head is not text that other text follows", FlowObstacle.NOT_BODY_TEXT, result.flowObstacle)
        assertFlowed(before, record(s, 0), head, 0f, nothing)
    }

    @Test
    fun withMovingSwitchedOffEverythingStaysWhereItIs() {
        val s = open("flow.pdf")
        val alpha = paragraphWith(s, 0, "Alpha:")
        val before = record(s, 0)
        val newText = "Alpha: The club had a busy year."
        val result = s.replaceParagraph(alpha, newText, reflow = false)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.SWITCHED_OFF, result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertEquals(wordsOf(newText), assertFlowed(before, record(s, 0), alpha, 0f, nothing))
    }

    @Test
    fun aParagraphOfAsManyLinesAsBeforeMovesNothing() {
        val s = open("flow.pdf")
        val alpha = paragraphWith(s, 0, "Alpha:")
        val before = record(s, 0)
        val newText = alpha.text.replace("Alpha:", "Alfa:")
        val result = s.replaceParagraph(alpha, newText)
        assertEquals(alpha.quads.size, result.lineCount)
        assertEquals(TextFlow.NOT_NEEDED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(wordsOf(newText), assertFlowed(before, record(s, 0), alpha, 0f, nothing))
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 0))
    }

    @Test
    fun editsCanFollowEachOtherAndEachCanBeUndone() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val start = record(s, 0)

        // 1. the first paragraph loses three lines: the page comes up
        val alpha = paragraphWith(s, 0, "Alpha:")
        assertEquals(-42f, s.replaceParagraph(alpha, "Alpha: The club had a busy year.").movedBy, 0.01f)
        val first = record(s, 0)
        val firstBytes = s.currentFile.readBytes()

        // 2. the paragraph below it, which was moved itself, gains two: what is below it goes down again
        val bravo = paragraphWith(s, 0, "Bravo:")
        assertEquals("it is where the first edit put it", 158.1f - 42f, bravo.top, 0.3f)
        val longer = bravo.text + more
        val second = s.replaceParagraph(bravo, longer)
        assertEquals(TextFlow.MOVED, second.flow)
        assertEquals(28f, second.movedBy, 0.01f)
        val afterSecond = record(s, 0)
        assertEquals(wordsOf(longer), assertFlowed(first, afterSecond, bravo, 28f, between(bravo.bottom + 4f, 780f)))
        assertEquals(first.paragraphs.map { if (it.startsWith("Bravo:")) longer else it }, afterSecond.paragraphs)
        val secondBytes = s.currentFile.readBytes()

        // 3. a paragraph further down, moved twice by now, is emptied
        val charlie = paragraphWith(s, 0, "Charlie:")
        assertEquals(300.1f - 42f + 28f, charlie.top, 0.3f)
        val third = s.replaceParagraph(charlie, "")
        assertEquals(TextFlow.MOVED, third.flow)
        assertTrue(third.movedBy < -70f)
        val afterThird = record(s, 0)
        assertEquals(emptyList<String>(), assertFlowed(afterSecond, afterThird, charlie, third.movedBy, between(charlie.bottom + 4f, 780f)))
        assertEquals(afterSecond.paragraphs.filter { !it.startsWith("Charlie:") }, afterThird.paragraphs)

        // however often text is moved, the content of the page stays one level deep
        val (blocks, nested) = flowBlocks(s.currentFile, 0)
        assertFalse("a block of moved content draws another one", nested)
        assertTrue("$blocks blocks of moved content", blocks in 1..4)
        val again = reopen(s.currentFile)
        assertSamePage(afterThird, record(again, 0))
        // what a later reader finds: the text of now, in order, and none of what was removed
        val text = again.pageTextContent(0).replace('\n', ' ')
        assertTrue(text.contains("Alpha: The club had a busy year. $longer"))
        assertFalse(text.contains("Charlie:"))
        publish("three-edits", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf("Alpha: The club had a busy year.", longer, "Membership", "Foxtrot:", "Page 1 of 4")),
            mustNotContain = mapOf(0 to listOf("Charlie:")), untouchedPrefixOf = original, unchangedPages = listOf(1, 2, 3))

        // and back, one edit at a time, to the very bytes
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertTrue(s.currentFile.readBytes().contentEquals(secondBytes))
        assertSamePage(afterSecond, record(s, 0))
        s.undo()
        assertTrue(s.currentFile.readBytes().contentEquals(firstBytes))
        assertSamePage(first, record(s, 0))
        s.undo()
        assertSame(original, s.currentFile)
        assertSamePage(start, record(s, 0))
        assertFalse(s.canUndo)

        // after which the page can be edited as if nothing had happened
        val once = s.replaceParagraph(paragraphWith(s, 0, "Alpha:"), "Alpha: The club had a busy year.")
        assertEquals(-42f, once.movedBy, 0.01f)
        assertSamePage(first, record(s, 0))
    }

    @Test
    fun movedTextCanBeFoundSelectedHighlightedAndEdited() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val caption = paragraphWith(s, 0, "Figure")
        s.replaceParagraph(paragraphWith(s, 0, "Alpha:"), "Alpha: The club had a busy year.")

        // found where it is now
        val hit = s.findText(0, "the boathouse seen").single()
        assertEquals(caption.top - 42f, hit.quads[0].top, 0.05f)
        // a tap on it finds the paragraph
        val now = paragraphWith(s, 0, "Figure")
        assertEquals(caption.text, now.text)
        assertTrue(now.editable)
        assertEquals(caption.top - 42f, now.top, 0.05f)

        // a selection that runs from one moved paragraph into the next, in reading order
        val selection = selectWords(s, 0, "Bravo:", "Figure")
        assertTrue(selection.text.startsWith("Bravo: Junior crews"))
        assertTrue(selection.text.endsWith("\nFigure"))
        s.addHighlight(selection)
        val mark = s.markups(0).single()
        assertEquals(MarkupKind.HIGHLIGHT, mark.kind)
        assertEquals("three lines of the paragraph and the first word of the caption", 4, mark.quads.size)
        assertEquals(158.1f - 42f, mark.quads[0].top, 0.3f)
        assertEquals(caption.top - 42f, mark.quads[3].top, 0.3f)

        // moved text is edited like any other, and what is below it moves again – the highlight too
        val delta = paragraphWith(s, 0, "Delta:")
        val result = s.replaceParagraph(now, "Figure 1: the boathouse")
        assertEquals("one line as before", TextFlow.NOT_NEEDED, result.flow)
        val shorter = s.replaceParagraph(paragraphWith(s, 0, "Delta:"), "Delta: short.")
        assertEquals(TextFlow.MOVED, shorter.flow)
        assertEquals(-14f * (delta.quads.size - 1), shorter.movedBy, 0.01f)
        assertEquals("the highlight is above what moved and stays", mark.quads.map { it.top }, s.markups(0).single().quads.map { it.top })

        val again = reopen(s.currentFile)
        assertEquals(1, again.markups(0).size)
        assertTrue(again.pageTextContent(0).contains("Delta: short."))
        publish("moved-and-marked", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf("Figure 1: the boathouse", "Delta: short.", "Bravo: Junior crews")),
            highlights = mark.quads.map { "0:${quadBox(it)}" }, highlightCount = mapOf(0 to 1),
            untouchedPrefixOf = original, unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun highlightsGoWithTheTextTheyAreOn() {
        val original = fixture("flow.pdf")
        val s = open(original)
        // one on the title, which stays; one on a word further down; and one in another colour
        // that begins on the caption of the picture and ends in the paragraph after it
        s.addHighlight(selectWords(s, 0, "Annual", "Annual"))
        s.addHighlight(selectWords(s, 0, "Delta:", "Delta:"))
        s.addHighlight(selectWords(s, 0, "river", "Charlie:"), 0x80D0FF)
        val before = s.markups(0)
        assertEquals(listOf(1, 1, 2), before.map { it.quads.size })

        fun assertLower(what: String, was: MarkupInfo, now: MarkupInfo, down: Float) {
            assertEquals(what, was.quads.size, now.quads.size)
            assertEquals(what, was.colorRgb, now.colorRgb)
            for (i in was.quads.indices) {
                assertEquals(what, was.quads[i].top + down, now.quads[i].top, 0.01f)
                assertEquals(what, was.quads[i].bottom + down, now.quads[i].bottom, 0.01f)
                assertEquals(what, was.quads[i].left, now.quads[i].left, 0.01f)
                assertEquals(what, was.quads[i].right, now.quads[i].right, 0.01f)
            }
        }

        // the first paragraph of the page loses three lines
        assertEquals(-42f, s.replaceParagraph(paragraphWith(s, 0, "Alpha:"), "Alpha: The club had a busy year.").movedBy, 0.01f)
        val up = s.markups(0)
        assertEquals(3, up.size)
        assertLower("the one on the title", before[0], up[0], 0f)
        assertLower("the one on a word below", before[1], up[1], -42f)
        assertLower("the one over two paragraphs", before[2], up[2], -42f)

        // the paragraph above the picture gains two: down they go again
        val bravo = paragraphWith(s, 0, "Bravo:")
        assertEquals(28f, s.replaceParagraph(bravo, bravo.text + more).movedBy, 0.01f)
        val down = s.markups(0)
        assertEquals(3, down.size)
        assertLower("the one on the title", up[0], down[0], 0f)
        assertLower("the one on a word below", up[1], down[1], 28f)
        assertLower("the one over two paragraphs", up[2], down[2], 28f)
        // and each is still on its words
        assertEquals(paragraphWith(s, 0, "Figure").top, down[2].quads[0].top, 0.5f)
        assertEquals(paragraphWith(s, 0, "Charlie:").top, down[2].quads[1].top, 0.5f)
        assertEquals(paragraphWith(s, 0, "Delta:").top, down[1].quads[0].top, 0.5f)

        val again = reopen(s.currentFile)
        assertEquals(down.map { m -> m.quads.map { show(it) } }, again.markups(0).map { m -> m.quads.map { show(it) } })
        publish("marks-follow", s.currentFile, pages = 4,
            highlights = down.flatMap { m -> m.quads.map { "0:${quadBox(it)}" } }, highlightCount = mapOf(0 to 3),
            untouchedPrefixOf = original, unchangedPages = listOf(1, 2, 3))

        // undone, they are back where they were
        s.undo()
        s.undo()
        val back = s.markups(0)
        for (i in 0..2) assertLower("highlight $i", before[i], back[i], 0f)
    }

    @Test
    fun aSavedCopyHoldsNothingOfWhatWasRemoved() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val alpha = paragraphWith(s, 0, "Alpha:")
        s.replaceParagraph(alpha, "Alpha: gone.")
        val golf = paragraphWith(s, 1, "Golf:")
        s.replaceParagraph(golf, "")
        val shown = (0 until 4).map { s.pageTextContent(it) }
        val pages = (0 until 4).map { record(s, it) }

        val copy = java.io.File(tmp.newFolder(), "copy.pdf")
        val result = s.exportTo(copy)
        assertEquals(4, result.pageCount)
        assertFalse("a copy of an edited document is written anew", result.exactCopy)
        // the working file still holds the removed paragraphs (so that the edits can be undone); the copy does not
        assertPresent(s.currentFile, "Golf")
        assertAbsent(copy, "Golf")
        val c = open(copy)
        for (i in 0 until 4) {
            assertEquals("page $i", shown[i], c.pageTextContent(i))
            assertSamePage(pages[i], record(c, i))
        }
        // and the copy can be edited on: moved content is moved again
        val bravo = paragraphWith(c, 0, "Bravo:")
        assertEquals(TextFlow.MOVED, c.replaceParagraph(bravo, bravo.text + more).flow)
        assertFalse(flowBlocks(c.currentFile, 0).second)
        publish("copy", copy, pages = 4, mustContain = mapOf(0 to listOf("Alpha: gone.", "Foxtrot:"), 1 to listOf("Hotel:")),
            mustNotContain = mapOf(1 to listOf("Golf:")), absent = listOf("Golf"), singleRevision = true)
    }

    @Test
    fun whenMovingGoesWrongTheParagraphIsEditedInPlace() {
        // The first save – the one with the page moved – is turned down by whoever checks
        // saved files; the engine has to roll back and make the edit the old way.
        val original = fixture("flow.pdf")
        var calls = 0
        val s = open(original, verifier = SaveVerifier { candidate, previous, check ->
            calls++
            if (calls == 1) throw IllegalStateException("not this one")
            reloadVerifier.verify(candidate, previous, check)
        })
        val alpha = paragraphWith(s, 0, "Alpha:")
        val before = record(s, 0)
        val newText = "Alpha: The club had a busy year."
        val result = s.replaceParagraph(alpha, newText)
        assertEquals(2, calls)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.FAILED, result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertEquals(wordsOf(newText), assertFlowed(before, record(s, 0), alpha, 0f, nothing))
        assertEquals("nothing of the first attempt is left", Pair(0, false), flowBlocks(s.currentFile, 0))
        assertEquals(1, s.undoDepth)
        s.undo()
        assertSame(original, s.currentFile)
        assertSamePage(before, record(s, 0))
    }
}
