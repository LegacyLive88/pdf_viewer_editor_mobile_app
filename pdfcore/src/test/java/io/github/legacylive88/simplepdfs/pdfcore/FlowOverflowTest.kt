package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

/**
 * Editing a paragraph on a page that is full: what no longer fits goes on to the next page.
 *
 * On the report of four pages (`flow.pdf`): its first page is full and its text runs on on
 * the second, which ends half way down; the third begins something new; the fourth is full
 * and the last. Pages of a book – one after the other full, with mirrored margins, chapters,
 * a table on a page that lies on its side, a plate, columns – are the subject of
 * [FlowBookTest].
 *
 * Every test goes through [editAcross], which compares *everything* on *every* page of the
 * document with what was there before (see [FlowTestBase.assertFlowedAcross]).
 */
@RunWith(RobolectricTestRunner::class)
class FlowOverflowTest : FlowTestBase() {

    /**
     * Whoever checks a saved file (the app, with the device's renderer) is told for each page
     * that changed which page it was before, or that it is new, and what was moved on to it
     * from where. Here that is held against what was done: the words in each moved area are
     * the words that stood there on the page it names, as far away as it says.
     */
    @Test
    fun whoeverChecksTheSaveIsToldWhatMovedWhereAndWhichPagesAreNew() {
        var told: SaveCheck? = null
        val s = open(fixture("flow.pdf"), SaveVerifier { candidate, previous, check ->
            told = check
            reloadVerifier.verify(candidate, previous, check)
        })
        fun centreIn(q: Quad, area: Quad, dx: Float, dy: Float) =
            area.contains((q.left + q.right) / 2f + dx, (q.top + q.bottom) / 2f + dy)
        /** Checks the moves of [change] and returns, for each page they came from, the words they hold. */
        fun movesOf(change: PageChange, before: List<Record>, after: Record): Map<Int, List<String>> {
            val out = LinkedHashMap<Int, ArrayList<String>>()
            for (m in change.moves) {
                val now = after.words.filter { centreIn(it.second, m.area, 0f, 0f) }.map { it.first }
                // (what stood at a place stands there plus the distance now)
                val was = before[m.fromPage].words.filter { centreIn(it.second, m.area, m.dx, m.dy) }.map { it.first }
                assertEquals("page ${change.pageIndex + 1}, from page ${m.fromPage + 1} by ${m.dx}, ${m.dy}", was, now)
                out.getOrPut(m.fromPage) { ArrayList() }.addAll(now)
            }
            return out
        }

        // onto the page that carries on
        val bravo = paragraphWith(s, 0, "Bravo:")
        var before = (0 until 4).map { record(s, it) }
        val leaving = wordsBetween(before[0], 748f, 780f).map { it.first }
        var result = s.replaceParagraph(bravo, bravo.text + more)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(1, result.lastPageChanged)
        var check = told!!
        assertEquals(4, check.expectedPageCount)
        assertEquals(listOf(0, 1), check.changes.map { it.pageIndex })
        assertEquals(listOf(0, 1), check.changes.map { it.previousIndex })
        assertFalse(check.changes.any { it.isNew })
        var after = (0 until 4).map { record(s, it) }
        // on its own page, what stayed on it went down by the distance
        assertEquals(setOf(Triple(0, 0f, 28f)), check.changes[0].moves.map { Triple(it.fromPage, it.dx, Math.round(it.dy * 100) / 100f) }.toSet())
        val own = movesOf(check.changes[0], before, after[0])
        assertEquals(wordsBetween(before[0], bravo.bottom, 780f).size - leaving.size, own.getValue(0).size)
        // on the next page: what came from the first, and what the page had, two lines lower
        val next = movesOf(check.changes[1], before, after[1])
        assertEquals(leaving, next.getValue(0))
        assertTrue(next.getValue(1).isNotEmpty())
        assertTrue(check.changes[1].moves.filter { it.fromPage == 1 }.all { it.dx == 0f && abs(it.dy - 28f) < 0.01f })
        assertTrue(check.changes[1].moves.filter { it.fromPage == 0 }.all { it.dx == 0f && abs(it.dy - (64.1f - 750.1f)) < 0.01f })
        // each moved area is within what may look different
        for (c in check.changes) for (m in c.moves) assertTrue(c.area.any { it == m.area })

        // Undo says which pages it changed back
        var undone = s.undo()!!
        assertEquals(EditKind.PARAGRAPH_EDITED, undone.kind)
        assertEquals(0, undone.pageIndex)
        assertEquals(1, undone.lastPageIndex)
        assertEquals(0, undone.pagesRemoved)
        assertEquals(-1, undone.pagesRemovedAt)

        // onto a page that is added
        val juliet = paragraphWith(s, 3, "Juliet:")
        before = (0 until 4).map { record(s, it) }
        val gone = wordsBetween(before[3], 748f, 780f).map { it.first }
        result = s.replaceParagraph(juliet, juliet.text + more)
        assertEquals(4, result.pageAdded)
        check = told!!
        assertEquals(5, check.expectedPageCount)
        assertEquals(listOf(3, 4), check.changes.map { it.pageIndex })
        assertEquals(listOf(3, PageChange.NEW_PAGE), check.changes.map { it.previousIndex })
        assertTrue(check.changes[1].isNew)
        after = (0 until 5).map { record(s, it) }
        assertEquals(setOf(3), movesOf(check.changes[0], before, after[3]).keys)
        assertEquals(mapOf(3 to gone), movesOf(check.changes[1], before, after[4]))
        undone = s.undo()!!
        assertEquals(3, undone.pageIndex)
        assertEquals(3, undone.lastPageIndex)
        assertEquals(1, undone.pagesRemoved)
        assertEquals(4, undone.pagesRemovedAt)
        assertEquals(4, s.pageCount)

        // an edit in place moves nothing, and says so
        val alpha = paragraphWith(s, 0, "Alpha:")
        assertTrue(s.replaceParagraph(alpha, alpha.text + more, reflow = false).changed)
        assertEquals(emptyList<PageMove>(), told!!.changes.single().moves)
        undone = s.undo()!!
        assertEquals(0, undone.lastPageIndex)
        assertEquals(0, undone.pagesRemoved)
    }

    @Test
    fun whatNoLongerFitsOnAFullPageGoesOnAtTheHeadOfTheNext() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val bravo = paragraphWith(s, 0, "Bravo:")
        val foxtrot = paragraphWith(s, 0, "Foxtrot:")
        assertEquals("the last line of the page stands where the text of this document ends", 764.1f, foxtrot.quads.last().top, 0.1f)
        val link = linkBoxes(s.currentFile, 1).single()

        val newText = bravo.text + more
        val e = editAcross(s, bravo, newText, "bravo")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals("two lines more", bravo.quads.size + 2, result.lineCount)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals(1, result.lastPageChanged)
        assertEquals(-1, result.pageAdded)
        assertEquals(0, result.linesOnNextPage)
        assertEquals(1f, result.fontScale, 0.001f)
        assertFalse(result.overflowed)

        // The page of the paragraph: what is below it is two lines lower – and the two lines
        // that stood lowest are not on it any more. The head, the title and the page number stayed.
        val (first, second) = e.pages
        assertEquals(wordsOf(newText), first.newWords)
        val below = wordsBetween(e.before[0], bravo.bottom, 780f)
        val leaving = wordsBetween(e.before[0], 748f, 780f)
        assertEquals("two lines of the paragraph that runs on on the next page", 31, leaving.size)
        assertEquals(leaving.size, first.left)
        assertEquals(below.size - leaving.size, first.moved)
        assertEquals(e.before[0].words.size - wordsOf(bravo.text).size - below.size, first.stayed)
        assertEquals(28f, first.down, 0.01f)
        assertEquals("the picture, its frame and the rule under the heading", 3, first.drawnMoved)
        assertEquals("the rule under the running head", 1, first.drawnStayed)
        assertEquals(0, first.drawnLeft)
        // They stand where the text of the next page began: as far in, and on its first two lines.
        assertEquals(0f, first.dx, 0.01f)
        assertEquals(64.1f - 750.1f, first.dy, 0.01f)
        assertEquals(leaving.map { it.first }, wordsBetween(e.after[1], 60f, 90f).map { it.first })

        // The next page: all it had is two lines lower, but for its head and its page number.
        assertEquals(emptyList<String>(), second.newWords)
        val body = wordsBetween(e.before[1], 60f, 780f)
        assertEquals(body.size, second.moved)
        assertEquals(28f, second.down, 0.01f)
        assertEquals(e.before[1].words.size - body.size, second.stayed)
        assertEquals(0, second.left)
        assertEquals("the rule under the running head", 1, second.drawnStayed)

        // What the end of the page parted is read as one paragraph, on both pages.
        val carried = textOf(leaving)
        assertTrue(foxtrot.text.endsWith(" $carried"))
        assertEquals(
            e.before[0].paragraphs.map {
                if (it.startsWith("Bravo:")) newText else if (it.startsWith("Foxtrot:")) it.removeSuffix(" $carried") else it
            },
            e.after[0].paragraphs,
        )
        val rest = e.before[1].paragraphs.single { it.startsWith("Junior crews trained") }
        assertEquals(e.before[1].paragraphs.map { if (it === rest) "$carried $rest" else it }, e.after[1].paragraphs)
        val joined = s.paragraphAt(1, PdfPoint(100f, 70f))!!
        assertEquals("$carried $rest", joined.text)
        assertTrue(joined.editable)
        assertEquals(5, joined.quads.size)
        assertEquals(64.1f, s.findText(1, "open days in").single().quads[0].top, 0.1f)

        // The link on the first words of a paragraph of the next page went down with them.
        val linkNow = linkBoxes(s.currentFile, 1).single()
        assertEquals(link.top + 28f, linkNow.top, 0.01f)
        assertEquals(link.bottom + 28f, linkNow.bottom, 0.01f)
        assertEquals(link.left, linkNow.left, 0.01f)
        assertEquals(link.right, linkNow.right, 0.01f)

        // On disk: the original untouched, the change appended, and read the same by a new session.
        assertTrue(sameBytesPrefix(original, s.currentFile))
        val again = reopen(s.currentFile)
        for (i in 0 until 4) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 0, "Bravo:")
        publish("to-the-next-page", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf(newText, "Page 1 of 4"), 1 to listOf(textOf(leaving.take(14)), "Golf:", "Hotel:", "Page 2 of 4")),
            textGone = mapOf(0 to listOf(textOf(leaving.take(14)))), textCome = mapOf(1 to listOf(textOf(leaving.take(14)))),
            untouchedPrefixOf = original, changedAreas = areasOf(bravo, now),
            movedAreas = listOf(movedArea(0, 60f, bravo.bottom + 2f, 535f, 748f, 28f), movedArea(1, 60f, 63f, 535f, 240f, 28f)),
            carriedAreas = listOf(carriedArea(0, 60f, 749f, 535f, 776f, 1, 0f, -686f)),
            unchangedPages = listOf(2, 3), links = listOf("1>uri"), pageSizes = List(4) { "595x842" })

        assertUndone(s, original, e.before)
        assertEquals(link.top, linkBoxes(s.currentFile, 1).single().top, 0.01f)
    }

    @Test
    fun aParagraphAtTheFootOfAFullPageGoesOnOnTheNextPage() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val foxtrot = paragraphWith(s, 0, "Foxtrot:")
        assertEquals(12, foxtrot.quads.size)
        val newText = foxtrot.text + more

        val e = editAcross(s, foxtrot, newText, "foxtrot")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(14, result.lineCount)
        assertEquals("two of its lines stand on the next page", 2, result.linesOnNextPage)
        assertEquals("nothing on its own page moved", 0f, result.movedBy, 0f)
        assertEquals(1, result.lastPageChanged)
        assertEquals(-1, result.pageAdded)
        assertEquals(1f, result.fontScale, 0.001f)
        assertFalse(result.overflowed)

        val (first, second) = e.pages
        assertEquals(0, first.moved)
        assertEquals(0, first.left)
        assertEquals(e.before[0].words.size - wordsOf(foxtrot.text).size, first.stayed)
        assertEquals("the text, in order, over both pages", wordsOf(newText), first.newWords + second.newWords)

        // On its own page the paragraph takes up the lines it had, down to the last line of the page ...
        val here = paragraphWith(s, 0, "Foxtrot:")
        assertEquals(12, here.quads.size)
        for (i in 0 until 12) assertEquals("line $i", foxtrot.quads[i].y4, here.quads[i].y4, 0.6f)
        assertEquals(first.newWords.joinToString(" "), here.text)
        // ... and goes on where the text of the next page began, in the same type and as far in.
        val there = s.paragraphAt(1, PdfPoint(100f, 70f))!!
        assertEquals(second.newWords.joinToString(" "), there.text)
        assertEquals(2, there.quads.size)
        assertEquals("on the first line of the page", 74.3f, there.quads[0].y4, 0.6f)
        assertEquals(88.3f, there.quads[1].y4, 0.6f)
        assertEquals(here.quads[1].left, there.quads[0].left, 0.3f)
        assertEquals(here.fontSize, there.fontSize, 0.01f)
        assertTrue(there.editable)
        assertTrue(there.text.endsWith("to look at them."))

        // What the next page had is two lines lower.
        val body = wordsBetween(e.before[1], 60f, 780f)
        assertEquals(body.size, second.moved)
        assertEquals(28f, second.down, 0.01f)
        assertEquals(e.before[1].words.size - body.size, second.stayed)
        val texts = e.after[1].paragraphs
        assertEquals("read after the head, before what the page had", texts.indexOfFirst { it.startsWith("Junior crews trained") } - 1, texts.indexOf(there.text))

        assertTrue(sameBytesPrefix(original, s.currentFile))
        val again = reopen(s.currentFile)
        for (i in 0 until 4) assertSamePage(e.after[i], record(again, i))
        publish("paragraph-goes-on", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf(here.text, "Page 1 of 4"), 1 to listOf(there.text, "Junior crews trained", "Golf:", "Page 2 of 4")),
            untouchedPrefixOf = original, changedAreas = areasOf(foxtrot, here, there),
            movedAreas = listOf(movedArea(1, 60f, 63f, 535f, 240f, 28f)),
            unchangedPages = listOf(2, 3), links = listOf("1>uri"))

        assertUndone(s, original, e.before)
    }

    @Test
    fun atTheEndOfTheDocumentAPageIsAddedForWhatNoLongerFits() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val juliet = paragraphWith(s, 3, "Juliet:")
        val newText = juliet.text + more

        val e = editAcross(s, juliet, newText, "juliet")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(juliet.quads.size + 2, result.lineCount)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals("the page behind the last", 4, result.pageAdded)
        assertEquals(4, result.lastPageChanged)
        assertEquals(0, result.linesOnNextPage)
        assertEquals(5, s.pageCount)

        val (first, added) = e.pages
        assertEquals(wordsOf(newText), first.newWords)
        val leaving = wordsBetween(e.before[3], 748f, 780f)
        assertEquals(36, leaving.size)
        assertEquals(leaving.size, first.left)
        assertEquals(wordsBetween(e.before[3], juliet.bottom, 780f).size - leaving.size, first.moved)
        assertEquals(0f, first.dx, 0.01f)
        assertEquals(64.1f - 750.1f, first.dy, 0.01f)

        // The page that was added is as large as the page before it and has nothing on it
        // but what went on: no running head, no page number.
        assertEquals(s.pageSize(3), s.pageSize(4))
        assertEquals(emptyList<String>(), added.newWords)
        assertEquals(leaving.map { it.first }, e.after[4].words.map { it.first })
        assertEquals(emptyList<Drawn>(), e.after[4].drawn)
        assertEquals(listOf(textOf(leaving)), e.after[4].paragraphs)
        val there = s.paragraphAt(4, PdfPoint(100f, 70f))!!
        assertEquals(listOf(64.1f, 78.1f), there.quads.map { Math.round(it.top * 10f) / 10f })
        assertEquals(72f, there.left, 0.1f)
        assertTrue(there.editable)
        assertEquals(0, annotationCounts(s.currentFile, 4..4)[0])

        assertTrue(sameBytesPrefix(original, s.currentFile))
        assertPageTree(s.currentFile, 5)
        val again = reopen(s.currentFile)
        assertEquals(5, again.pageCount)
        for (i in 0 until 5) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 3, "Juliet:")
        publish("page-added-at-the-end", s.currentFile, pages = 5,
            mustContain = mapOf(3 to listOf(newText, "Page 4 of 4"), 4 to listOf(textOf(leaving))),
            mustNotContain = mapOf(4 to listOf("Riverside", "Page")),
            textGone = mapOf(3 to listOf(textOf(leaving.take(14)))), textCome = mapOf(4 to listOf(textOf(leaving.take(14)))),
            untouchedPrefixOf = original, changedAreas = areasOf(juliet, now),
            movedAreas = listOf(movedArea(3, 60f, juliet.bottom + 2f, 535f, 748f, 28f)),
            carriedAreas = listOf(carriedArea(3, 60f, 749f, 535f, 776f, 4, 0f, -686f)), newPages = listOf(4),
            unchangedPages = listOf(0, 1, 2), links = listOf("1>uri"), pageSizes = List(5) { "595x842" })

        // The page that was added is a page like any other: its text can be edited ...
        val longer = s.replaceParagraph(there, there.text + more)
        assertEquals("nothing is below it", TextFlow.NOT_NEEDED, longer.flow)
        assertEquals(4, longer.lineCount)
        assertEquals(4, longer.lastPageChanged)
        assertEquals(5, s.pageCount)
        // ... and it goes when the edit that added it is undone.
        assertEquals(4, s.undo()!!.pageIndex)
        assertEquals(5, s.pageCount)
        for (i in 0 until 5) assertSamePage(e.after[i], record(s, i))
        assertUndone(s, original, e.before)
    }

    // ---- a page that ends early: what follows it is something else -------------------------------

    /**
     * Makes "Golf", in the middle of page 2, [times] times two to three lines longer. Page 2
     * ends half way down and page 3 begins something new, so whatever no longer fits must get
     * a page of its own between them.
     */
    private fun golfLonger(s: PdfSession, times: Int): Beyond {
        val golf = paragraphWith(s, 1, "Golf:")
        val e = editAcross(s, golf, golf.text + more.repeat(times), "golf x$times")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertNull(e.result.flowObstacle)
        assertEquals("a page is added behind page 2", 2, e.result.pageAdded)
        assertEquals(1, e.result.pagesAdded)
        assertEquals(2, e.result.lastPageChanged)
        assertEquals(5, s.pageCount)
        assertEquals(s.pageSize(1), s.pageSize(2))
        // what page 3 and 4 were is one page further on, untouched (editAcross has compared them)
        assertTrue(e.after[3].paragraphs.any { it.startsWith("India:") })
        assertTrue(e.after[4].paragraphs.any { it.startsWith("Kilo:") })
        assertEquals("nothing is drawn on the page that was added", emptyList<Drawn>(), e.after[2].drawn)
        return e
    }

    @Test
    fun onAPageThatEndsEarlyAParagraphThatNoLongerFitsGetsAPageOfItsOwn() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val golf = paragraphWith(s, 1, "Golf:")
        val hotel = paragraphWith(s, 1, "Hotel:")
        val link = linkBoxes(s.currentFile, 1).single()

        val e = golfLonger(s, 21)
        val result = e.result
        assertEquals(46, result.lineCount)
        assertEquals(0, result.linesOnNextPage)
        assertEquals("nothing that moved is still on the page", 0f, result.movedBy, 0f)
        val (first, added) = e.pages
        assertEquals(wordsOf(golf.text + more.repeat(21)), first.newWords)
        assertEquals("the paragraph that followed went whole", wordsOf(hotel.text).size, first.left)
        assertEquals(0, first.moved)
        assertEquals(0f, first.dx, 0.01f)
        assertEquals("to the first line of the page", 64.1f - hotel.quads[0].top, first.dy, 0.05f)
        assertEquals(emptyList<String>(), added.newWords)
        assertEquals(listOf(hotel.text), e.after[2].paragraphs)
        val there = paragraphWith(s, 2, "Hotel:")
        assertEquals(hotel.quads.size, there.quads.size)
        assertEquals(64.1f, there.quads[0].top, 0.1f)
        assertEquals(hotel.left, there.left, 0.01f)
        assertTrue(there.editable)

        // The link on its first words went with it.
        assertEquals(emptyList<Quad>(), linkBoxes(s.currentFile, 1))
        val linkNow = linkBoxes(s.currentFile, 2).single()
        assertEquals(link.top + first.dy, linkNow.top, 0.01f)
        assertEquals(link.bottom + first.dy, linkNow.bottom, 0.01f)
        assertEquals(link.left, linkNow.left, 0.01f)
        assertEquals(link.right, linkNow.right, 0.01f)

        assertTrue(sameBytesPrefix(original, s.currentFile))
        assertPageTree(s.currentFile, 5)
        val again = reopen(s.currentFile)
        for (i in 0 until 5) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 1, "Golf:")
        publish("a-page-between", s.currentFile, pages = 5,
            mustContain = mapOf(1 to listOf("Golf:", "Page 2 of 4"), 2 to listOf(hotel.text), 3 to listOf("India:", "Page 3 of 4"), 4 to listOf("Kilo:", "Page 4 of 4")),
            mustNotContain = mapOf(1 to listOf("Hotel:"), 2 to listOf("Riverside", "Page")),
            untouchedPrefixOf = original, changedAreas = areasOf(golf, now),
            carriedAreas = listOf(carriedArea(1, 60f, hotel.top - 2f, 535f, hotel.bottom + 3f, 2, 0f, first.dy)), newPages = listOf(2),
            unchangedPages = listOf(0), samePages = mapOf(3 to 2, 4 to 3), links = listOf("2>uri"), pageSizes = List(5) { "595x842" })

        assertUndone(s, original, e.before)
        assertEquals(link.top, linkBoxes(s.currentFile, 1).single().top, 0.01f)
    }

    @Test
    fun aParagraphThatThePageEndPartsGoesOnOnThePageThatIsAdded() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val golf = paragraphWith(s, 1, "Golf:")
        val hotel = paragraphWith(s, 1, "Hotel:")
        val link = linkBoxes(s.currentFile, 1).single()

        val e = golfLonger(s, 20)
        val result = e.result
        assertEquals(44, result.lineCount)
        assertEquals(0, result.linesOnNextPage)
        assertEquals(560f, result.movedBy, 0.01f)
        val (first, _) = e.pages
        // Two lines of the paragraph below stay, forty lines lower; its other two lines go on.
        val staying = wordsBetween(e.before[1], hotel.top - 1f, hotel.quads[1].bottom + 1f)
        val leaving = wordsBetween(e.before[1], hotel.quads[2].top - 1f, hotel.bottom + 1f)
        assertEquals(wordsOf(hotel.text).size, staying.size + leaving.size)
        assertEquals(staying.size, first.moved)
        assertEquals(560f, first.down, 0.01f)
        assertEquals(leaving.size, first.left)
        assertEquals(64.1f - hotel.quads[2].top, first.dy, 0.05f)
        assertEquals(listOf(textOf(leaving)), e.after[2].paragraphs)
        assertTrue("the paragraph is read to its end on its own page", e.after[1].paragraphs.contains(textOf(staying)))
        assertEquals("a third line would stand below the last line the page has room for", hotel.quads[1].top + 560f,
            s.wordBoxes(1).filter { it.second.top in 60f..780f }.maxOf { it.second.top }, 0.1f)
        assertTrue(hotel.quads[2].top + 560f > 764.2f)
        // The link is on its first words: it stays on the page, and went down with them.
        val linkNow = linkBoxes(s.currentFile, 1).single()
        assertEquals(link.top + 560f, linkNow.top, 0.01f)
        assertEquals(emptyList<Quad>(), linkBoxes(s.currentFile, 2))

        val now = paragraphWith(s, 1, "Golf:")
        publish("parted-onto-a-page-between", s.currentFile, pages = 5,
            mustContain = mapOf(1 to listOf("Hotel:", textOf(staying.takeLast(8))), 2 to listOf(textOf(leaving))),
            untouchedPrefixOf = original, changedAreas = areasOf(golf, now),
            movedAreas = listOf(movedArea(1, 60f, hotel.top - 2f, 535f, hotel.quads[1].bottom + 1.5f, 560f)),
            carriedAreas = listOf(carriedArea(1, 60f, hotel.quads[2].top - 2f, 535f, hotel.bottom + 3f, 2, 0f, first.dy)), newPages = listOf(2),
            unchangedPages = listOf(0), samePages = mapOf(3 to 2, 4 to 3), links = listOf("1>uri"))

        assertUndone(s, original, e.before)
    }

    @Test
    fun theParagraphItselfGoesOnOnThePageThatIsAddedAndWhatFollowedItKeepsItsDistance() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val golf = paragraphWith(s, 1, "Golf:")
        val hotel = paragraphWith(s, 1, "Hotel:")
        val distance = hotel.quads[0].top - golf.quads.last().top
        assertEquals("a line and the space between two paragraphs", 22f, distance, 0.05f)

        val e = golfLonger(s, 22)
        val result = e.result
        assertEquals(48, result.lineCount)
        assertEquals("its last line stands on the page that was added", 1, result.linesOnNextPage)
        assertEquals(0f, result.movedBy, 0f)
        val (first, added) = e.pages
        assertEquals(wordsOf(golf.text + more.repeat(22)), first.newWords + added.newWords)
        assertEquals(wordsOf(hotel.text).size, first.left)
        assertEquals(0, first.moved)

        val here = paragraphWith(s, 1, "Golf:")
        assertEquals(47, here.quads.size)
        assertEquals("down to the last line but one", golf.quads[0].y4 + 46 * 14f, here.quads.last().y4, 0.6f)
        val tail = s.paragraphAt(2, PdfPoint(100f, 70f))!!
        assertEquals(added.newWords.joinToString(" "), tail.text)
        assertEquals(1, tail.quads.size)
        assertEquals("on the first line of the page", 74.3f, tail.quads[0].y4, 0.6f)
        assertEquals(golf.left, tail.left, 0.3f)
        // the paragraph that followed stands as far below the last line as it stood before
        val there = paragraphWith(s, 2, "Hotel:")
        assertEquals(64.1f + distance, there.quads[0].top, 0.1f)
        assertEquals(64.1f + distance - hotel.quads[0].top, first.dy, 0.05f)
        assertEquals(listOf(tail.text, hotel.text), e.after[2].paragraphs)
        val linkNow = linkBoxes(s.currentFile, 2).single()
        assertEquals(there.quads[0].top - 1.1f, linkNow.top, 0.2f)

        val again = reopen(s.currentFile)
        for (i in 0 until 5) assertSamePage(e.after[i], record(again, i))
        publish("goes-on-on-a-page-between", s.currentFile, pages = 5,
            mustContain = mapOf(1 to listOf("Golf:"), 2 to listOf(tail.text, hotel.text)),
            mustNotContain = mapOf(1 to listOf("Hotel:")),
            untouchedPrefixOf = original, changedAreas = areasOf(golf, here, tail),
            carriedAreas = listOf(carriedArea(1, 60f, hotel.top - 2f, 535f, hotel.bottom + 3f, 2, 0f, first.dy)), newPages = listOf(2),
            unchangedPages = listOf(0), samePages = mapOf(3 to 2, 4 to 3), links = listOf("2>uri"))

        assertUndone(s, original, e.before)
    }

    // ---- more than a few lines -------------------------------------------------------------------

    @Test
    fun aParagraphThatGrowsByHalfAPageTakesAPictureAndARuleAlong() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val bravo = paragraphWith(s, 0, "Bravo:")
        val newText = bravo.text + more.repeat(16)

        val e = editAcross(s, bravo, newText, "bravo x16")
        val result = e.result
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(35, result.lineCount)
        assertEquals(448f, result.movedBy, 0.01f)
        assertEquals(1, result.lastPageChanged)
        assertEquals(0, result.pagesAdded)
        assertEquals(4, s.pageCount)

        val (first, second) = e.pages
        assertEquals(wordsOf(newText), first.newWords)
        // The picture, its frame and its caption are still on the page, 32 lines lower ...
        assertEquals("the picture and its frame", 2, first.drawnMoved)
        assertEquals(448f, first.down, 0.01f)
        assertTrue(first.moved > 0)
        val figure = paragraphWith(s, 0, "Figure")
        assertTrue(figure.top > 600f)
        // ... and everything from the paragraph after it on – the heading with its rule, the
        // list, six paragraphs in all – is at the head of the next page.
        assertEquals("the rule under the heading", 1, first.drawnLeft)
        assertEquals(1, second.drawnIn)
        assertEquals(first.left, second.cameIn)
        assertTrue(first.left > 350)
        assertEquals(0f, first.dx, 0.01f)
        val texts = e.after[1].paragraphs
        val heading = texts.indexOf("Membership")
        assertTrue(heading > 0)
        assertTrue(texts[heading + 1].startsWith("Delta:"))
        assertTrue(texts.indexOfFirst { it.startsWith("Foxtrot:") } in heading + 2 until texts.indexOfFirst { it.startsWith("Golf:") })
        // the heading's rule is under the heading there, too
        val headingNow = (0 until s.wordBoxes(1).count { it.first == "Membership" }).map { paragraphWith(s, 1, "Membership", it) }.first { it.text == "Membership" }
        val rule = e.after[1].drawn.single { it.top > 60f && it.bottom < 780f }
        assertEquals(headingNow.bottom, rule.top, 4f)
        // What page 2 had is lower by what came in: the paragraph the page end had parted
        // goes on on the line after its last.
        assertEquals(450f, second.down, 0.01f)
        val joined = paragraphWith(s, 1, "Foxtrot:")
        assertEquals(15, joined.quads.size)
        assertTrue(joined.text.endsWith(e.before[1].paragraphs.single { it.startsWith("Junior crews trained") }))
        assertEquals(0, second.left)

        assertTrue(sameBytesPrefix(original, s.currentFile))
        val again = reopen(s.currentFile)
        for (i in 0 until 4) assertSamePage(e.after[i], record(again, i))
        val now = paragraphWith(s, 0, "Bravo:")
        publish("half-a-page-longer", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf("Bravo:", "Figure", "Page 1 of 4"), 1 to listOf("Membership", "Delta:", "Foxtrot:", "Golf:", "Hotel:", "Page 2 of 4")),
            mustNotContain = mapOf(0 to listOf("Delta:", "Foxtrot:")),
            untouchedPrefixOf = original, changedAreas = areasOf(bravo, now),
            movedAreas = listOf(movedArea(0, 60f, bravo.bottom + 2f, 535f, 328f, 448f), movedArea(1, 60f, 63f, 535f, 240f, 450f)),
            carriedAreas = listOf(carriedArea(0, 60f, 329f, 535f, 776f, 1, 0f, first.dy)),
            unchangedPages = listOf(2, 3), links = listOf("1>uri"))

        assertUndone(s, original, e.before)
    }

    @Test
    fun textOfMoreThanAPageGetsAsManyPagesAsItTakes() {
        val original = fixture("flow.pdf")
        // (1) the last paragraph of the document: it fills a page that is added and ends on a second
        var s = open(original)
        val kilo = paragraphWith(s, 3, "Kilo:")
        var newText = kilo.text + more.repeat(30)
        var e = editAcross(s, kilo, newText, "kilo x30")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(105, e.result.lineCount)
        assertEquals(60, e.result.linesOnNextPage)
        assertEquals(4, e.result.pageAdded)
        assertEquals(2, e.result.pagesAdded)
        assertEquals(5, e.result.lastPageChanged)
        assertEquals(6, s.pageCount)
        assertEquals(wordsOf(newText), e.pages.flatMap { it.newWords })
        val fourth = s.paragraphAt(4, PdfPoint(100f, 70f))!!
        assertEquals("a page of 51 lines", 51, fourth.quads.size)
        assertEquals("from the first line of the page ...", 74.3f, fourth.quads[0].y4, 0.6f)
        assertEquals("... to the last", 774.3f, fourth.quads.last().y4, 0.6f)
        val fifth = s.paragraphAt(5, PdfPoint(100f, 70f))!!
        assertEquals(9, fifth.quads.size)
        assertTrue(fifth.text.endsWith("to look at them."))
        assertEquals(listOf(fourth.text), e.after[4].paragraphs)
        assertEquals(listOf(fifth.text), e.after[5].paragraphs)
        assertPageTree(s.currentFile, 6)
        val here = paragraphWith(s, 3, "Kilo:")
        publish("two-pages-added", s.currentFile, pages = 6,
            mustContain = mapOf(3 to listOf("Juliet:", "Kilo:", "Page 4 of 4"), 4 to listOf(fourth.text.take(300)), 5 to listOf(fifth.text)),
            untouchedPrefixOf = original, changedAreas = areasOf(kilo, here, fourth, fifth), newPages = listOf(4, 5),
            unchangedPages = listOf(0, 1, 2), links = listOf("1>uri"), pageSizes = List(6) { "595x842" })
        assertUndone(s, original, e.before)

        // (2) a paragraph at the head of a page: what was below it follows on the second page
        //     that is added, at the distance it had, and what does not fit there on a third
        s = open(original)
        val juliet = paragraphWith(s, 3, "Juliet:")
        val after = paragraphWith(s, 3, "Kilo:")
        val distance = after.quads[0].top - juliet.quads.last().top
        newText = juliet.text + more.repeat(30)
        e = editAcross(s, juliet, newText, "juliet x30")
        assertEquals(65, e.result.lineCount)
        assertEquals(14, e.result.linesOnNextPage)
        assertEquals(0f, e.result.movedBy, 0f)
        assertEquals(4, e.result.pageAdded)
        assertEquals(2, e.result.pagesAdded)
        assertEquals(6, s.pageCount)
        val (own, next, last) = e.pages
        assertEquals(wordsOf(newText), own.newWords + next.newWords)
        assertEquals(wordsOf(after.text).size, own.left)
        assertEquals(0, own.moved)
        assertEquals(emptyList<String>(), last.newWords)
        assertEquals(own.left, next.cameIn + last.cameIn)
        val tail = s.paragraphAt(4, PdfPoint(100f, 70f))!!
        assertEquals(14, tail.quads.size)
        val kiloNow = paragraphWith(s, 4, "Kilo:")
        assertEquals("as far below the paragraph as it was", tail.quads.last().top + distance, kiloNow.quads[0].top, 2.2f)
        assertEquals(126f, next.inDy, 0.05f)
        assertEquals("down to the last line of the page", 764.1f, kiloNow.quads.last().top, 0.1f)
        assertEquals(36, kiloNow.quads.size)
        val rest = s.paragraphAt(5, PdfPoint(100f, 70f))!!
        assertEquals(9, rest.quads.size)
        assertEquals(64.1f, rest.quads[0].top, 0.1f)
        assertEquals(after.text, kiloNow.text + " " + rest.text)
        assertEquals(-588f, last.inDy, 0.05f)
        assertUndone(s, original, e.before)

        // (3) on the first page, which is full: the pages are added right behind it, and the
        //     page that followed is as it was, two pages further on
        s = open(original)
        val bravo = paragraphWith(s, 0, "Bravo:")
        newText = bravo.text + more.repeat(30)
        e = editAcross(s, bravo, newText, "bravo x30")
        assertEquals(63, e.result.lineCount)
        assertEquals(19, e.result.linesOnNextPage)
        assertEquals(1, e.result.pageAdded)
        assertEquals(2, e.result.pagesAdded)
        assertEquals(2, e.result.lastPageChanged)
        assertEquals(6, s.pageCount)
        val (page, one, two) = e.pages
        assertEquals(wordsOf(newText), page.newWords + one.newWords)
        assertEquals("the picture, its frame and the rule under the heading", 3, page.drawnLeft)
        assertEquals(3, one.drawnIn)
        assertEquals(page.left, one.cameIn + two.cameIn)
        assertTrue(two.cameIn > 0)
        assertTrue(e.after[3].paragraphs.any { it.startsWith("Golf:") })
        assertEquals(1, linkBoxes(s.currentFile, 3).size)
        // the second page that was added holds the end of what was on page 1, and nothing else
        val end = e.after[2].paragraphs.last()
        assertTrue(e.before[0].paragraphs.single { it.startsWith("Foxtrot:") }.endsWith(end))
        assertEquals(two.cameIn, e.after[2].words.size)
        publish("pages-added-behind-the-first", s.currentFile, pages = 6,
            mustContain = mapOf(0 to listOf("Alpha:", "Bravo:"), 1 to listOf("Figure", "Charlie:"), 2 to listOf(end.takeLast(160)), 3 to listOf("Golf:", "Page 2 of 4")),
            mustNotContain = mapOf(0 to listOf("Figure", "Charlie:")),
            untouchedPrefixOf = original, samePages = mapOf(3 to 1, 4 to 2, 5 to 3), links = listOf("3>uri"),
            pageSizes = List(6) { "595x842" })
        assertUndone(s, original, e.before)
    }

    @Test
    fun anEditMayAddTwentyPagesAndNoMore() {
        // A label beside a tick box: narrow, so that a few hundred words make a thousand lines.
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        val count = s.pageCount
        val before = (0 until count).map { record(s, it) }
        val blue = paragraphWith(s, 0, "Blue")
        val result = s.replaceParagraph(blue, blue.text + more.repeat(40))
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.TOO_FAR, result.flowObstacle)
        assertEquals(-1, result.pageAdded)
        assertEquals(0, result.pagesAdded)
        assertEquals(0, result.linesOnNextPage)
        assertEquals(0, result.lastPageChanged)
        assertEquals(count, s.pageCount)
        // The paragraph is changed in the room it has, as it is where nothing is moved: what
        // does not fit there runs on past it, and the result says so.
        assertTrue(result.overflowed)
        assertEquals(0.6f, result.fontScale, 0.001f)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 0))
        for (i in 1 until count) assertSamePage(before[i], record(s, i))
        assertUndone(s, original, before)
    }

    // ---- what lies on the text ---------------------------------------------------------------------

    @Test
    fun highlightsGoWithTheirLinesToTheNextPage() {
        val original = fixture("flow.pdf")
        val s = open(original)
        fun centre(q: Quad) = PdfPoint((q.x1 + q.x3) / 2f, (q.y1 + q.y3) / 2f)
        fun line(page: Int, top: Float) = s.wordBoxes(page).filter { abs(it.second.top - top) < 0.5f }.map { it.second }
        // yellow, on the title; blue, over the last three lines of page 1; yellow again, on three
        // words of the last line, which cuts the blue one in two there; and yellow on the first
        // two lines of page 2
        s.addHighlight(selectWords(s, 0, "Annual", "Annual"))
        val lastLine = line(0, 764.1f)
        s.addHighlight(s.select(0, centre(line(0, 736.1f).first()), centre(lastLine.last()))!!, 0x80D0FF)
        s.addHighlight(s.select(0, centre(lastLine[1]), centre(lastLine[3]))!!)
        s.addHighlight(s.select(1, centre(line(1, 64.1f).first()), centre(line(1, 78.1f).last()))!!)
        val marked = s.currentFile.readBytes()
        val before = listOf(s.markups(0), s.markups(1))
        assertEquals(listOf(1, 4, 1), before[0].map { it.quads.size })
        assertEquals(listOf(2), before[1].map { it.quads.size })
        val blueBefore = before[0][1]
        val yellowBefore = before[0][2]
        val records = (0 until 4).map { record(s, it) }

        val bravo = paragraphWith(s, 0, "Bravo:")
        // the blue one lies over the lines that stay and over lines that go: it becomes two
        val e = editAcross(s, bravo, bravo.text + more, "bravo", parted = 1)
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(1, e.result.lastPageChanged)

        fun tops(m: MarkupInfo) = m.quads.map { Math.round(it.top * 10f) / 10f }
        val here = s.markups(0)
        val there = s.markups(1)
        // On page 1: the title's, and of the blue one the line that is still on the page.
        assertEquals(2, here.size)
        assertEquals(before[0][0].quads.map { show(it) }, here[0].quads.map { show(it) })
        assertEquals(blueBefore.colorRgb, here[1].colorRgb)
        assertEquals("the line that was third from last is the last now", listOf(764.1f), tops(here[1]))
        assertEquals(blueBefore.quads[0].left, here[1].quads[0].left, 0.01f)
        assertEquals(blueBefore.quads[0].right, here[1].quads[0].right, 0.01f)
        // On page 2: its own, two lines lower; the yellow one of the last line, on the second
        // line now; and the rest of the blue one, on the first two lines.
        assertEquals(3, there.size)
        val own = there.single { it.quads.size == 2 }
        assertEquals(listOf(92.1f, 106.1f), tops(own))
        assertEquals(before[1][0].quads[0].left, own.quads[0].left, 0.01f)
        val yellow = there.single { it.quads.size == 1 }
        assertEquals(yellowBefore.colorRgb, yellow.colorRgb)
        assertEquals(listOf(78.1f), tops(yellow))
        assertEquals(yellowBefore.quads[0].left, yellow.quads[0].left, 0.01f)
        assertEquals(yellowBefore.quads[0].right, yellow.quads[0].right, 0.01f)
        val blue = there.single { it.quads.size == 3 }
        assertEquals(blueBefore.colorRgb, blue.colorRgb)
        assertEquals(listOf(64.1f, 78.1f, 78.1f), tops(blue))
        for (i in 0 until 3) {
            assertEquals(blueBefore.quads[i + 1].left, blue.quads[i].left, 0.01f)
            assertEquals(blueBefore.quads[i + 1].right, blue.quads[i].right, 0.01f)
        }
        // each is on the words it was on
        assertEquals(wordsBetween(records[0], 763f, 776f).map { it.first }, wordsBetween(e.after[1], 77f, 90f).map { it.first })

        val again = reopen(s.currentFile)
        for (i in 0..1) assertEquals(s.markups(i).map { m -> m.quads.map { show(it) } }, again.markups(i).map { m -> m.quads.map { show(it) } })
        publish("marks-go-on", s.currentFile, pages = 4,
            highlights = here.flatMap { m -> m.quads.map { "0:${quadBox(it)}" } } + there.flatMap { m -> m.quads.map { "1:${quadBox(it)}" } },
            highlightCount = mapOf(0 to 2, 1 to 3), untouchedPrefixOf = original, unchangedPages = listOf(2, 3), links = listOf("1>uri"))

        // undone, every one of them is back where it was, and whole
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertTrue(s.currentFile.readBytes().contentEquals(marked))
        for (i in 0..1) assertEquals(before[i].map { m -> m.quads.map { show(it) } }, s.markups(i).map { m -> m.quads.map { show(it) } })
        for (i in 0 until 4) assertSamePage(records[i], record(s, i))
    }

    @Test
    fun aSignatureGoesDownWithTheTextAndOnToTheNextPage() {
        // A picture put on the page with this app is a thing on the page like any other.
        val image = StampImage(240, 90, IntArray(240 * 90) { if ((it / 240 + it % 240) % 9 < 3) 0xFF1A237E.toInt() else 0 })
        val original = fixture("flow.pdf")
        val s = open(original)
        // under the last paragraph of page 2, which ends half way down
        val hotel = paragraphWith(s, 1, "Hotel:")
        val box = s.placeImage(1, PdfPoint(150f, hotel.bottom + 50f), 150f, 70f, image)
        val signed = s.currentFile.readBytes()
        assertEquals(1, record(s, 1).drawn.count { abs(it.top - box.top) < 0.5f })

        // two lines more above it: it goes down with what it stands under
        val golf = paragraphWith(s, 1, "Golf:")
        val e = editAcross(s, golf, golf.text + more, "golf")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(1, e.result.lastPageChanged)
        assertEquals("the picture", 1, e.pages[0].drawnMoved)
        assertEquals(1, e.after[1].drawn.count { abs(it.top - (box.top + 28f)) < 0.5f && abs(it.bottom - (box.bottom + 28f)) < 0.5f })
        // the page can be signed again, and its text marked
        val second = s.placeImage(1, PdfPoint(400f, hotel.bottom + 78f), 150f, 70f, image)
        s.addHighlight(selectWords(s, 1, "Hotel:", "Hotel:"))
        val twice = (0 until 4).map { record(s, it) }
        assertEquals(2, twice[1].drawn.count { it.bottom - it.top in 50f..60f })

        // forty lines more: both pictures go on to the page that is added, below the lines
        // of the paragraph they stood under, and as far below them as they were
        val again = paragraphWith(s, 1, "Golf:")
        val far = editAcross(s, again, golf.text + more.repeat(20), "golf x20")
        assertEquals(2, far.result.pageAdded)
        assertEquals(1, far.result.pagesAdded)
        val (own, added) = far.pages
        assertEquals("both pictures", 2, own.drawnLeft)
        assertEquals(2, added.drawnIn)
        assertEquals(0, far.after[1].drawn.count { it.bottom - it.top in 50f..60f })
        val there = far.after[2].drawn.filter { it.bottom - it.top in 50f..60f }.sortedBy { it.left }
        assertEquals(2, there.size)
        val rest = far.after[2].words.maxOf { it.second.bottom }
        assertEquals("as far below the text as it was", box.top + 28f - (hotel.bottom + 28f), there[0].top - rest, 0.6f)
        assertEquals(second.top - box.top - 28f, there[1].top - there[0].top, 0.05f)
        assertEquals(box.left, there[0].left, 0.05f)

        // a copy shows what the document shows
        val copy = java.io.File(tmp.newFolder(), "copy.pdf")
        assertEquals(5, s.exportTo(copy).pageCount)
        val c = open(copy)
        for (i in 0 until 5) assertSamePage(far.after[i], record(c, i))
        publish("signatures-go-on", s.currentFile, pages = 5, mustContain = mapOf(1 to listOf("Golf:", "Hotel:"), 3 to listOf("India:")),
            untouchedPrefixOf = original, unchangedPages = listOf(0), samePages = mapOf(3 to 2, 4 to 3), links = listOf("1>uri"))

        // and every step can be taken back
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        for (i in 0 until 4) assertSamePage(twice[i], record(s, i))
        repeat(3) { assertNotNull(s.undo()) }
        assertTrue(s.currentFile.readBytes().contentEquals(signed))
        assertNotNull(s.undo())
        assertSame(original, s.currentFile)
    }

    // ---- one edit after another --------------------------------------------------------------------

    @Test
    fun aPageThatTookTextInTakesInMoreAndCanBeEditedOn() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val foxtrot = paragraphWith(s, 0, "Foxtrot:")
        val rest = paragraphWith(s, 1, "Junior").text
        val bravo = paragraphWith(s, 0, "Bravo:")
        editAcross(s, bravo, bravo.text + more, "bravo")
        val afterOne = s.currentFile.readBytes()

        // Two more lines: they come to stand in front of the two that went on before them.
        val alpha = paragraphWith(s, 0, "Alpha:")
        val e = editAcross(s, alpha, alpha.text + more, "alpha")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(1, e.result.lastPageChanged)
        assertEquals(0, e.result.pagesAdded)
        val (first, second) = e.pages
        assertEquals(64.1f - 750.1f, first.dy, 0.05f)
        assertEquals(28f, second.down, 0.01f)
        assertEquals("all that page 2 had, with what it took in before", wordsBetween(e.before[1], 60f, 780f).size, second.moved)
        val joined = s.paragraphAt(1, PdfPoint(100f, 70f))!!
        assertEquals("four lines that were on page 1, and the three the page began with", 7, joined.quads.size)
        assertTrue(joined.editable)
        assertTrue(foxtrot.text.endsWith(joined.text.removeSuffix(" $rest")))
        assertEquals(wordsOf(foxtrot.text).size, wordsOf(paragraphWith(s, 0, "Foxtrot:").text).size + wordsOf(joined.text).size - wordsOf(rest).size)
        for (i in 0..1) assertFalse("page $i", flowBlocks(s.currentFile, i).second)
        val twice = (0 until 4).map { record(s, it) }
        // Seen from the document as it was: all below the two paragraphs is four lines lower,
        // and the four lines that stood lowest are at the head of page 2 – by every viewer's account.
        val bravoNow = paragraphWith(s, 0, "Bravo:")
        assertEquals(bravo.bottom + 56f, bravoNow.bottom, 0.6f)
        publish("twice-to-the-next-page", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf("Alpha:", "Bravo:", "Foxtrot:", "Page 1 of 4"), 1 to listOf(joined.text, "Golf:", "Hotel:", "Page 2 of 4")),
            untouchedPrefixOf = original, changedAreas = areasOf(alpha, paragraphWith(s, 0, "Alpha:"), bravo, bravoNow),
            movedAreas = listOf(movedArea(0, 60f, bravo.bottom + 2f, 535f, 720.5f, 56f), movedArea(1, 60f, 63f, 535f, 240f, 56f)),
            carriedAreas = listOf(carriedArea(0, 60f, 720.5f, 535f, 776f, 1, 0f, 64.1f - 722.1f)),
            unchangedPages = listOf(2, 3), links = listOf("1>uri"))

        // That paragraph – part of it moved here, part of it moved down – is edited like any other.
        val short = editAcross(s, joined, "Short now.", "joined")
        assertEquals(TextFlow.MOVED, short.result.flow)
        assertEquals(-84f, short.result.movedBy, 0.01f)
        assertEquals(1, short.result.lastPageChanged)
        assertEquals(listOf("Short", "now."), short.pages.single().newWords)
        assertEquals("six lines higher", twice[1].words.first { it.first == "Golf:" }.second.top - 84f, paragraphWith(s, 1, "Golf:").top, 0.05f)

        // Undone one by one, the document is each time what it was.
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        for (i in 0 until 4) assertSamePage(twice[i], record(s, i))
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertTrue(s.currentFile.readBytes().contentEquals(afterOne))
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertSame(original, s.currentFile)
        assertFalse(s.canUndo)
    }

    @Test
    fun aParagraphThatGetsShorterDoesNotBringBackWhatWentOn() {
        // Whether a page ends where it does because it was full, or because its author wanted
        // it to, a file does not say: text is taken on when it has to be, and never back.
        val original = fixture("flow.pdf")
        val s = open(original)
        val bravo = paragraphWith(s, 0, "Bravo:")
        editAcross(s, bravo, bravo.text + more, "longer")
        val next = record(s, 1)

        val now = paragraphWith(s, 0, "Bravo:")
        val e = editAcross(s, now, "Bravo: short.", "shorter")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals("four lines less", -56f, e.result.movedBy, 0.01f)
        assertEquals("only its own page changed", 0, e.result.lastPageChanged)
        assertEquals(4, s.pageCount)
        assertSamePage(next, record(s, 1))
        assertEquals("the page ends four lines earlier", 708.1f, s.wordBoxes(0).filter { it.second.top in 60f..780f }.maxOf { it.second.top }, 0.1f)
        assertEquals(64.1f, s.findText(1, "open days in").single().quads[0].top, 0.1f)
    }

    @Test
    fun aSavedCopyOfADocumentThatGrewIsTheDocumentAsItIsShown() {
        val original = fixture("flow.pdf")
        val s = open(original)
        val bravo = paragraphWith(s, 0, "Bravo:")
        editAcross(s, bravo, bravo.text + more, "bravo")
        val juliet = paragraphWith(s, 3, "Juliet:")
        editAcross(s, juliet, juliet.text + more, "juliet")
        assertEquals(5, s.pageCount)
        val shown = (0 until 5).map { s.pageTextContent(it) }
        val pages = (0 until 5).map { record(s, it) }

        val copy = java.io.File(tmp.newFolder(), "copy.pdf")
        val result = s.exportTo(copy)
        assertEquals(5, result.pageCount)
        assertFalse(result.exactCopy)
        assertPageTree(copy, 5)
        val c = open(copy)
        assertEquals(5, c.pageCount)
        for (i in 0 until 5) {
            assertEquals("page $i", shown[i], c.pageTextContent(i))
            assertSamePage(pages[i], record(c, i))
        }
        assertEquals(1, linkBoxes(copy, 1).size)
        // the copy is a document like any other: text goes on from page to page in it, too
        val again = paragraphWith(c, 0, "Alpha:")
        val more2 = editAcross(c, again, again.text + more, "alpha in the copy")
        assertEquals(1, more2.result.lastPageChanged)
        for (i in 0..1) assertFalse(flowBlocks(c.currentFile, i).second)
        // a part of it: the page that was added, alone
        val part = java.io.File(tmp.newFolder(), "part.pdf")
        assertEquals(1, s.exportTo(part, 4..4).pageCount)
        assertSamePage(pages[4], record(open(part), 0))
        publish("copy-of-a-document-that-grew", copy, pages = 5,
            mustContain = mapOf(0 to listOf("Bravo:"), 1 to listOf("Golf:", "Hotel:"), 3 to listOf("Juliet:"), 4 to listOf(pages[4].paragraphs.single())),
            singleRevision = true, links = listOf("1>uri"), pageSizes = List(5) { "595x842" })
    }

    // ---- the page that is added --------------------------------------------------------------------

    @Test
    fun aPageThatIsAddedIsAsLargeAsThePageBeforeItWhereverThatPageBegins() {
        // (1) A4 to the hundredth of a point: 595.276 x 841.89
        var original = fixture("a4_turned.pdf")
        var s = open(original)
        var p = paragraphWith(s, 0, "second")
        var marker = paragraphWith(s, 0, "Bottom")
        // While there is white space above the marker at the foot, that is used (see
        // FlowFootTest): forty-two lines more, at 14.4 points each, leave none.
        var e = editAcross(s, p, p.text + "\nand one line more".repeat(42), "a4")
        assertEquals(43, e.result.lineCount)
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(1, e.result.pageAdded)
        assertEquals(1, e.result.pagesAdded)
        assertEquals(7, s.pageCount)
        assertEquals(s.pageSize(0), s.pageSize(1))
        assertEquals(595.276f, s.pageSize(1).width, 0.001f)
        assertEquals(841.89f, s.pageSize(1).height, 0.001f)
        assertEquals("the page that followed is turned on its side, as it was", s.pageSize(2).height, s.pageSize(1).width, 0.001f)
        assertEquals(listOf("Bottom marker"), e.after[1].paragraphs)
        var there = paragraphWith(s, 1, "Bottom")
        assertEquals("as far in as it was", marker.left, there.left, 0.01f)
        assertEquals("where the text of the page begins", e.before[0].words[0].second.top, there.top, 0.1f)
        assertEquals(there.top - marker.top, e.pages[0].dy, 0.01f)
        // where the paragraph is now: its 43 lines, 14.4 points apart
        fun lines(page: Int, from: ParagraphInfo, count: Int, pitch: Float) =
            String.format(java.util.Locale.US, "%d:%.2f,%.2f,%.2f,%.2f", page, from.left, from.top, from.left + 160f, from.top + count * pitch + 4f)
        publish("a-page-of-a4", s.currentFile, pages = 7, mustContain = mapOf(1 to listOf("Bottom marker")), mustNotContain = mapOf(0 to listOf("Bottom marker")),
            untouchedPrefixOf = original, changedAreas = areasOf(p) + lines(0, p, 43, 14.4f),
            carriedAreas = listOf(carriedArea(0, 60f, marker.top - 3f, 200f, marker.bottom + 3f, 1, 0f, e.pages[0].dy)), newPages = listOf(1),
            samePages = (2..6).associateWith { it - 1 },
            pageSizes = listOf("595x842", "595x842", "842x595", "595x842", "842x595", "781x550", "420x596"))
        assertUndone(s, original, e.before)

        // (2) a page whose lower left corner is not at 0, 0
        s = open(original)
        p = paragraphWith(s, 5, "Offset")
        marker = paragraphWith(s, 5, "Bottom")
        e = editAcross(s, p, p.text + "\nand one line more".repeat(31), "offset")
        assertEquals("the two lines it had and 31 more", 33, e.result.lineCount)
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(6, e.result.pageAdded)
        assertEquals(7, s.pageCount)
        assertEquals(s.pageSize(5), s.pageSize(6))
        assertEquals(419.9f, s.pageSize(6).width, 0.01f)
        assertEquals(listOf("Bottom marker"), e.after[6].paragraphs)
        there = paragraphWith(s, 6, "Bottom")
        assertEquals(marker.left, there.left, 0.01f)
        assertEquals(e.before[5].words[0].second.top, there.top, 2.5f)
        publish("a-page-that-begins-elsewhere", s.currentFile, pages = 7, mustContain = mapOf(6 to listOf("Bottom marker")),
            untouchedPrefixOf = original, changedAreas = areasOf(p) + lines(5, p, 33, 15f),
            carriedAreas = listOf(carriedArea(5, 40f, marker.top - 3f, 200f, marker.bottom + 3f, 6, 0f, e.pages[0].dy)), newPages = listOf(6),
            unchangedPages = listOf(0, 1, 2, 3, 4),
            pageSizes = listOf("595x842", "842x595", "595x842", "842x595", "781x550", "420x596", "420x596"))
        assertUndone(s, original, e.before)
    }

    @Test
    fun aPageThatIsAddedTakesItsPlaceAmongThePagesTheirNumbersAndTheirBookmarks() {
        // Page 3 of six is the only page of its node of the page tree and has its size from
        // the node above; the pages are numbered i, ii, 1, 2, 3, 4.
        val original = fixture("page_tree.pdf")
        val s = open(original)
        val p = paragraphWith(s, 2, "charlie")
        val newText = p.text + more.repeat(3)
        val e = editAcross(s, p, newText, "charlie")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(3, e.result.pageAdded)
        assertEquals(1, e.result.pagesAdded)
        assertTrue(e.result.linesOnNextPage > 0)
        assertEquals(7, s.pageCount)
        assertEquals("the size its page inherits", s.pageSize(2), s.pageSize(3))
        assertEquals(PageSize(400f, 600f), s.pageSize(3))
        val (own, added) = e.pages
        assertEquals(wordsOf(newText), own.newWords + added.newWords)
        assertEquals("the line that stood below the paragraph", 6, own.left)
        assertEquals(listOf("Only page 3 says CHARLIE here."), e.after[3].paragraphs.takeLast(1))
        assertTrue(e.after[4].paragraphs.any { it.contains("delta") })
        assertPageTree(s.currentFile, 7)
        val again = reopen(s.currentFile)
        for (i in 0 until 7) assertSamePage(e.after[i], record(again, i))
        publish("a-page-in-the-tree", s.currentFile, pages = 7, untouchedPrefixOf = original,
            mustContain = mapOf(2 to listOf("charlie"), 3 to listOf("Only page 3 says CHARLIE here."), 4 to listOf("delta")),
            unchangedPages = listOf(0, 1), samePages = mapOf(4 to 3, 5 to 4, 6 to 5),
            // the page that was added goes on in the numbering of its page, and the pages behind it count on
            pageLabels = listOf("i", "ii", "1", "2", "3", "4", "5"),
            pageSizes = listOf("612x792", "792x612", "400x600", "400x600", "400x600", "500x700", "612x792"),
            // bookmarks and links lead to the pages they led to
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>2",
                ".Charlie details>2", "Chapter delta>4", ".Echo inside delta>5", "Chapter foxtrot>6", "Website>-1"),
            links = listOf("0>2", "6>4", "6>2", "6>uri"))
        assertUndone(s, original, e.before)

        // in the pages with Roman numbers, the page that is added gets one, too
        val alpha = paragraphWith(s, 0, "alpha")
        val front = editAcross(s, alpha, alpha.text + more.repeat(4), "alpha")
        assertEquals(1, front.result.pagesAdded)
        publish("a-page-with-a-roman-number", s.currentFile, pages = 7, untouchedPrefixOf = original,
            pageLabels = listOf("i", "ii", "iii", "1", "2", "3", "4"),
            pageSizes = listOf("612x792", "612x792", "792x612", "400x600", "400x600", "500x700", "612x792"))
    }

    // ---- when it goes wrong ------------------------------------------------------------------------

    @Test
    fun whenTheSaveIsTurnedDownNoPageIsAddedAndEveryPageIsAsItWas() {
        val original = fixture("flow.pdf")
        var calls = 0
        val s = open(original, verifier = SaveVerifier { candidate, previous, check ->
            calls++
            if (calls == 1) throw IllegalStateException("not this one")
            reloadVerifier.verify(candidate, previous, check)
        })
        val before = (0 until 4).map { record(s, it) }
        val juliet = paragraphWith(s, 3, "Juliet:")
        val newText = juliet.text + more
        val result = s.replaceParagraph(juliet, newText)
        assertEquals("the save with a page added, then the one without", 2, calls)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.FAILED, result.flowObstacle)
        assertEquals(-1, result.pageAdded)
        assertEquals(0, result.pagesAdded)
        assertEquals(0, result.linesOnNextPage)
        assertEquals(3, result.lastPageChanged)
        assertEquals("the page that was added is gone again", 4, s.pageCount)
        assertPageTree(s.currentFile, 4)
        for (i in 0 until 3) assertSamePage(before[i], record(s, i))
        assertEquals(wordsOf(newText), assertFlowed(before[3], record(s, 3), juliet, 0f, nothing))
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 3))
        assertEquals(1, s.undoDepth)
        assertUndone(s, original, before)

        // and when both are turned down, nothing at all has happened
        calls = -1000
        val strict = open(original, verifier = SaveVerifier { _, _, _ -> throw IllegalStateException("none") })
        val p = paragraphWith(strict, 3, "Juliet:")
        try {
            strict.replaceParagraph(p, p.text + more)
            org.junit.Assert.fail("an edit that cannot be saved must fail")
        } catch (expected: PdfEditException) {
            // as it must
        }
        assertSame(original, strict.currentFile)
        assertEquals(4, strict.pageCount)
        assertFalse(strict.canUndo)
        for (i in 0 until 4) assertSamePage(before[i], record(strict, i))
    }
}
