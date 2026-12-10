package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Text that no longer fits on its page, in a book (`flow_book.pdf`, 25 pages): one full page
 * after the other, the text nearer the inner edge on every page, chapters that begin low on a
 * page and end somewhere on one, a table on a page that lies on its side, a plate, a page in
 * two columns.
 *
 * What is asked here is where the text goes when it has to go on: through the pages that
 * follow for as long as they are full, and not onto a page that begins something else or is
 * of another kind. That *everything* the pages showed is still shown, in order, is asked of
 * every edit by [FlowTestBase.editAcross].
 */
@RunWith(RobolectricTestRunner::class)
class FlowBookTest : FlowTestBase() {
    private val book = "flow_book.pdf"

    /** The words of the text of a page: all but its running head and its number. */
    private fun body(r: Record) = r.words.filter { it.second.top > 50f && it.second.bottom < 792f }

    /**
     * Where the lowest line of text stands on the pages of the book (its top): no page of
     * text is written further down than that. Not every page is written that far – none of
     * the pages is set on a grid, and a page ends a line early when the next line is the
     * first of a paragraph that would stand alone.
     */
    private fun lowestLine(pages: List<Record>): Float =
        pages.indices.filter { it != 9 && it != 11 }.maxOf { i -> body(pages[i]).maxOf { it.second.top } }

    /**
     * The words of a page that cannot stay when its text from [from] on moves [down]: those
     * that would come to stand below the lowest line of [lowestLine].
     */
    private fun leaving(r: Record, from: Float, down: Float, lowest: Float): List<Pair<String, Quad>> =
        body(r).filter { it.second.top >= from && it.second.top + down > lowest + 0.2f }

    /**
     * Asks of every page from the paragraph's own to the last that an edit changed that it
     * gave on just what it had no room for, and that this stands at the head of the page
     * after it; and writes down, for [publish], which parts of which page went where.
     *
     * @param lowest the top of the lowest line that text may stand on
     * @return the parts that moved down their page, and the parts that went on to the next
     */
    private fun assertGivenOn(e: Beyond, p: ParagraphInfo, lowest: Float = lowestLine(e.before)): Pair<List<String>, List<String>> {
        val moved = ArrayList<String>()
        val carried = ArrayList<String>()
        for ((k, page) in e.pages.withIndex()) {
            val index = p.pageIndex + k
            val added = index >= e.before.size || (e.result.pageAdded in 0..index)
            if (added) {
                assertEquals("page $index was added: nothing was on it", 0, page.stayed + page.moved + page.left)
                continue
            }
            val was = e.before[index]
            val from = if (k == 0) p.bottom else 0f
            val gone = leaving(was, from, page.down, lowest)
            assertEquals("page $index gives on what it has no room for", gone.size, page.left)
            val top = if (k == 0) p.bottom + 2f else body(was).minOf { it.second.top } - 1.5f
            val bottom = if (gone.isEmpty()) body(was).maxOf { it.second.bottom } + 3f else gone.minOf { it.second.top } - 1.5f
            if (page.moved > 0) moved.add(movedArea(index, 56f, top, 540f, bottom, page.down))
            if (gone.isEmpty()) continue
            val next = e.pages[k + 1]
            assertEquals("page ${index + 1} takes in what page $index gave on", gone.size, next.cameIn)
            assertEquals(page.dx, next.inDx, 0.01f)
            assertEquals(page.dy, next.inDy, 0.01f)
            // it stands at the head of that page, in the order it had ...
            val there = body(e.after[index + 1])
            assertEquals(gone.map { it.first }, there.take(gone.size).map { it.first })
            // ... its first line on the first line of the page
            assertEquals("page ${index + 1}", 64.1f, there[0].second.top, 0.1f)
            assertEquals(64.1f - gone[0].second.top, page.dy, 0.05f)
            carried.add(carriedArea(index, 56f, bottom, 540f, gone.maxOf { it.second.bottom } + 3f, index + 1, page.dx, page.dy))
        }
        return Pair(moved, carried)
    }

    /** The text of the pages [from] to [to], word by word. */
    private fun story(pages: List<Record>, from: Int, to: Int): List<String> = (from..to).flatMap { i -> body(pages[i]).map { it.first } }

    /** Demands that pages [from] to [to] hold the text they held, in its order, with the new text for the old. */
    private fun assertSameStory(e: Beyond, from: Int, to: Int, p: ParagraphInfo, newText: String) {
        val before = story(e.before, from, to - e.result.pagesAdded)
        val at = before.indexOf(wordsOf(p.text)[0])
        val expected = before.subList(0, at) + wordsOf(newText) + before.subList(at + wordsOf(p.text).size, before.size)
        assertEquals(expected, story(e.after, from, to))
    }

    @Test
    fun whatNoLongerFitsGoesFromPageToPageUntilAPageHasRoom() {
        val original = fixture(book)
        val s = open(original)
        assertEquals(25, s.pageCount)
        val first = paragraphWith(s, 0, "R01:")
        val newText = first.text + more

        val e = editAcross(s, first, newText, "R01")
        assertEquals("the last baseline of the book is 70 points above the foot of the page", 764.1f, lowestLine(e.before), 0.1f)
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(first.quads.size + 2, result.lineCount)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals("the chapter ends on page 4, which has room", 3, result.lastPageChanged)
        assertEquals(-1, result.pageAdded)
        assertEquals(0, result.pagesAdded)
        assertEquals(25, s.pageCount)

        val pages = e.pages
        assertEquals(4, pages.size)
        assertEquals(wordsOf(newText), pages[0].newWords)
        for (k in 1..3) assertEquals(emptyList<String>(), pages[k].newWords)
        val (moved, carried) = assertGivenOn(e, first)
        assertEquals(3, carried.size)
        // On the pages of a book the text stands nearer the inner edge: what goes from a
        // right-hand page to a left-hand one stands 16 points further out there, and back.
        assertEquals(listOf(-16f, 16f, -16f), pages.take(3).map { it.dx })
        for (k in 0..3) {
            val left = body(e.after[k]).minOf { it.second.left }
            assertEquals("page $k: all its text begins at its own margin", if (k % 2 == 0) 80f else 64f, left, 0.1f)
            assertEquals("the running head and the page number", e.before[k].words.size - body(e.before[k]).size, pages[k].stayed - if (k == 0) body(e.before[0]).count { it.second.top < first.top } else 0)
            assertEquals("the rule under the running head", 1, pages[k].drawnStayed)
        }
        // two lines went from each page to the next; the third page had a line to spare
        assertEquals(listOf(28f, 28f, 28f, 14f), pages.map { it.down })
        assertEquals(0, pages[3].left)
        assertSameStory(e, 0, 3, first, newText)
        // a paragraph that the end of a page parts is read as one where it goes on
        for (k in 1..3) {
            assertEquals("page $k: as many paragraphs as before, or one more or less at its ends",
                e.before[k].paragraphs.size.toFloat(), e.after[k].paragraphs.size.toFloat(), 1f)
            assertFalse(flowBlocks(s.currentFile, k).second)
        }

        assertTrue(sameBytesPrefix(original, s.currentFile))
        val again = reopen(s.currentFile)
        for (i in 0..4) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 0, "R01:")
        publish("from-page-to-page", s.currentFile, pages = 25,
            mustContain = mapOf(0 to listOf(newText), 3 to listOf("R21:")),
            untouchedPrefixOf = original, changedAreas = areasOf(first, now), movedAreas = moved, carriedAreas = carried,
            unchangedPages = (4 until 25).toList())

        assertUndone(s, original, e.before)
    }

    @Test
    fun aParagraphThatEndedWithItsPageKeepsItsDistanceAndAChapterThatDidGetsAPage() {
        // Page 6 ends with the end of a paragraph, and page 7 begins with a new one: what
        // comes to stand in front of it is the end of another paragraph. Page 7 is full to
        // its last line and ends the chapter; page 8 begins the next one, low on the page.
        val original = fixture(book)
        val s = open(original)
        val p = paragraphWith(s, 5, "R28:")
        val newText = p.text + more

        val e = editAcross(s, p, newText, "R28")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals("a page for the end of the chapter", 7, result.pageAdded)
        assertEquals(1, result.pagesAdded)
        assertEquals(7, result.lastPageChanged)
        assertEquals(26, s.pageCount)

        val (own, next, added) = e.pages
        val (moved, carried) = assertGivenOn(e, p)
        assertEquals(2, carried.size)
        // two lines came in, and the paragraph the page began with is a paragraph's distance
        // below them: 14 for each line and the 7 that stand between two paragraphs of this book
        assertEquals(35f, next.down, 0.01f)
        val texts = e.after[6].paragraphs
        val head = e.before[5].paragraphs.last()
        val tail = texts.first { it != "The boats" && it != "7" }
        assertTrue("the end of the paragraph is a paragraph of its own on the next page", head.endsWith(tail))
        assertTrue(texts[texts.indexOf(tail) + 1].startsWith("R34:"))
        assertEquals(e.before[6].paragraphs.size + 1, texts.size)
        assertEquals(16f, own.dx, 0.01f)
        // the page that was added: as large as the page before it, the text as far in
        assertEquals(s.pageSize(6), s.pageSize(7))
        assertEquals(0f, next.dx, 0.01f)
        assertEquals(1, e.after[7].paragraphs.size)
        assertTrue(e.before[6].paragraphs.last().endsWith(e.after[7].paragraphs[0]))
        assertEquals(emptyList<Drawn>(), e.after[7].drawn)
        assertEquals(emptyList<String>(), added.newWords)
        // the chapter that follows begins where it began, one page further on
        assertTrue(e.after[8].paragraphs.contains("3 The crews"))
        assertSameStory(e, 5, 7, p, newText)

        assertPageTree(s.currentFile, 26)
        val now = paragraphWith(s, 5, "R28:")
        publish("end-of-a-chapter", s.currentFile, pages = 26,
            mustContain = mapOf(5 to listOf(newText), 6 to listOf("R34:", "R41:"), 7 to listOf(e.after[7].paragraphs[0]), 8 to listOf("The crews")),
            mustNotContain = mapOf(7 to listOf("The boats", "The River Book")),
            untouchedPrefixOf = original, changedAreas = areasOf(p, now), movedAreas = moved, carriedAreas = carried, newPages = listOf(7),
            unchangedPages = (0..4).toList(), samePages = (8 until 26).associateWith { it - 1 },
            pageSizes = List(26) { if (it == 10) "842x595" else "595x842" })

        assertUndone(s, original, e.before)
    }

    @Test
    fun aPageOfAnotherShapeOrKindIsNotWrittenOn() {
        val original = fixture(book)
        // the page that follows: a table on a page that lies on its side; a plate; text in two columns
        for ((index, word, what) in listOf(Triple(8, "R48:", "Table 1"), Triple(10, "R56:", "Plate 1"), Triple(12, "R63:", "C1a:"))) {
            val s = open(original)
            val p = paragraphWith(s, index, word)
            val newText = p.text + more
            val special = record(s, index + 1)
            assertTrue(what, special.paragraphs.any { it.startsWith(what) })

            val e = editAcross(s, p, newText, word)
            assertEquals(word, TextFlow.MOVED, e.result.flow)
            assertEquals(word, 28f, e.result.movedBy, 0.01f)
            assertEquals("$word: a page is added right behind its own", index + 1, e.result.pageAdded)
            assertEquals(word, 1, e.result.pagesAdded)
            assertEquals(word, index + 1, e.result.lastPageChanged)
            assertEquals(26, s.pageCount)
            assertEquals("$word: upright, as the page of the text is", s.pageSize(index), s.pageSize(index + 1))
            val (own, added) = e.pages
            // How far down text may stand is taken from the pages around: on the pages before
            // and after the plate that is the line of its caption, which stands ten points
            // lower than any line of the text.
            val caption = body(e.before[11]).maxOf { it.second.top }
            assertEquals(774.1f, caption, 0.1f)
            assertGivenOn(e, p, if (index == 10 || index == 12) caption else lowestLine(e.before))
            assertTrue(word, own.left > 0)
            assertEquals("$word: as far in as it was", 0f, own.dx, 0.01f)
            assertEquals(word, own.left, added.cameIn)
            assertEquals(word, own.left, e.after[index + 1].words.size)
            assertEquals(word, emptyList<Drawn>(), e.after[index + 1].drawn)
            // the page of another kind is what it was, one page further on
            assertSamePage(special, e.after[index + 2])
            assertEquals(s.pageSize(index + 2), open(original).pageSize(index + 1))
            assertSameStory(e, index, index + 1, p, newText)
            assertUndone(s, original, e.before)
        }
    }

    @Test
    fun aChangeGoesThroughTheFullPagesThatFollowToTheEndOfTheBook() {
        val original = fixture(book)
        val s = open(original)
        val p = paragraphWith(s, 17, "R93:")
        val newText = p.text + more

        val e = editAcross(s, p, newText, "R93")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals("the last page of the book gives on, too: to a page that is added", 25, result.pageAdded)
        assertEquals(1, result.pagesAdded)
        assertEquals(25, result.lastPageChanged)
        assertEquals(26, s.pageCount)
        val pages = e.pages
        assertEquals("eight pages that were there, and the one that was added", 9, pages.size)
        val (moved, carried) = assertGivenOn(e, p)
        assertEquals(8, carried.size)
        for (k in 0..7) {
            assertTrue("page ${17 + k} gives on", pages[k].left > 0)
            // no page gives on more than it took in and the space between two paragraphs
            if (k > 0) assertTrue("page ${17 + k} moved ${pages[k].down}", pages[k].down in 13.9f..35.1f)
            assertFalse(flowBlocks(s.currentFile, 17 + k).second)
        }
        assertEquals(pages[7].left, e.after[25].words.size)
        assertSameStory(e, 17, 25, p, newText)

        val again = reopen(s.currentFile)
        for (i in 16..25) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 17, "R93:")
        publish("to-the-end-of-the-book", s.currentFile, pages = 26,
            mustContain = mapOf(17 to listOf(newText), 25 to listOf(e.after[25].paragraphs.single())),
            untouchedPrefixOf = original, changedAreas = areasOf(p, now), movedAreas = moved, carriedAreas = carried, newPages = listOf(25),
            unchangedPages = (0..16).toList())

        assertUndone(s, original, e.before)
    }

    @Test
    fun whereMoreThanEightPagesWouldChangeAPageIsAddedRightBehindTheParagraph() {
        // From page 17 on, nine pages are full to their last line: a line more on page 17
        // would move a line on every one of them.
        val original = fixture(book)
        val s = open(original)
        val p = paragraphWith(s, 16, "R86:")
        val newText = p.text + more

        val e = editAcross(s, p, newText, "R86")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals(17, result.pageAdded)
        assertEquals(1, result.pagesAdded)
        assertEquals("no page but its own and the one that was added", 17, result.lastPageChanged)
        assertEquals(26, s.pageCount)
        val (own, added) = e.pages
        assertGivenOn(e, p)
        assertTrue(own.left > 0)
        assertEquals(own.left, added.cameIn)
        assertEquals(own.left, e.after[17].words.size)
        // every page that followed is as it was (editAcross has compared them all), one page further on
        assertTrue(e.after[18].paragraphs.any { it.startsWith("R93:") })
        assertUndone(s, original, e.before)
    }

    @Test
    fun lightTextOnAPictureStaysOnIt() {
        // The caption of the plate is white, on the picture that fills the page: on a page
        // of its own it would be white on white.
        val original = fixture(book)
        val s = open(original)
        val caption = paragraphWith(s, 11, "Plate")
        val before = (0 until 25).map { record(s, it) }
        val newText = caption.text + more
        val result = s.replaceParagraph(caption, newText)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.PAGE_FULL, result.flowObstacle)
        assertEquals(-1, result.pageAdded)
        assertEquals(0, result.pagesAdded)
        assertEquals(11, result.lastPageChanged)
        assertEquals(25, s.pageCount)
        assertTrue("it is set smaller, in the room it has", result.fontScale < 1f)
        assertEquals(wordsOf(newText), assertFlowed(before[11], record(s, 11), caption, 0f, nothing))
        for (i in listOf(10, 12)) assertSamePage(before[i], record(s, i))
        assertUndone(s, original, before)
    }

    @Test
    fun columnsOfAFullPageStayAsTheyAre() {
        val original = fixture(book)
        val s = open(original)
        val p = paragraphWith(s, 13, "C1a:")
        val before = (0 until 25).map { record(s, it) }
        val newText = p.text + more
        val result = s.replaceParagraph(p, newText)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals("what stands beside a column cannot go to another page with it", FlowObstacle.COLUMN_FULL, result.flowObstacle)
        assertEquals(0, result.pagesAdded)
        assertEquals(25, s.pageCount)
        assertEquals(wordsOf(newText), assertFlowed(before[13], record(s, 13), p, 0f, nothing))
        for (i in listOf(12, 14)) assertSamePage(before[i], record(s, i))
        assertUndone(s, original, before)
    }
}
