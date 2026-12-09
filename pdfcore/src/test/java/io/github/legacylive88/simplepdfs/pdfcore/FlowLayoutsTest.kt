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
 * Editing a paragraph moves what is below it – on pages that are not one column of plain
 * text. `flow_table.pdf` has an invoice (a table with rules, a tinted panel, a box to tick),
 * a page in two columns, a page with a picture beside the text and a page of labels with
 * text beside them; `flow_odd.pdf` has pages that are written in unusual ways.
 *
 * What each test asks is the same as in [ParagraphFlowTest]: *everything* on the page is
 * where it was or lower by exactly what the edit says, in the order it was read in.
 */
@RunWith(RobolectricTestRunner::class)
class FlowLayoutsTest : FlowTestBase() {

    /** The lines that run down the table of the invoice: from its head to under its last row. */
    private val linesDown: (Drawn) -> Boolean = { it.kind == 0 && it.right - it.left < 1f && it.top < 160f && it.bottom > 290f }

    private val longerRow = ", brushed on by hand and left to dry"

    // ---------------------------------------------------------------------------------------------
    // A table with rules
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aRowOfATableGrowsAndTheRowsBelowMakeRoom() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val varnish = paragraphWith(s, 0, "Varnish")
        assertEquals("the description of the second row has two lines", 2, varnish.quads.size)
        val before = record(s, 0)
        assertEquals("five lines run down the table", 5, before.drawn.count(linesDown))

        val newText = varnish.text + longerRow
        val result = s.replaceParagraph(varnish, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals("one line of 13 points more", 13f, result.movedBy, 0.01f)
        assertEquals(3, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)

        // The rows below, their rules, the totals, the panel, the box and the signature line
        // went down. The other cells of the row itself stayed beside its first line, and so
        // did the head of the table. The lines down the table became as much longer.
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, varnish, 13f, between(228f, 780f), linesDown))
        assertEquals(before.paragraphs.map { if (it.startsWith("Varnish")) newText else it }, after.paragraphs)
        val now = paragraphWith(s, 0, "Varnish")
        assertTrue("the description stays in its column: ${show(now.quads.last())}", now.left >= 76f && now.right <= 329.8f)
        assertEquals("one block of moved content", Pair(1, false), flowBlocks(s.currentFile, 0))
        for (page in 1..3) assertEquals("page $page", Pair(0, false), flowBlocks(s.currentFile, page))

        val again = reopen(s.currentFile)
        assertSamePage(after, record(again, 0))
        publish("table-row-grown", s.currentFile, pages = 4,
            mustContain = mapOf(0 to listOf(newText, "Life jackets, adult", "Paid in full", "Thank you for your business.")),
            untouchedPrefixOf = original, changedAreas = areasOf(varnish, now),
            movedAreas = listOf(movedArea(0, 60f, 228.5f, 535f, 780f, 13f)), unchangedPages = listOf(1, 2, 3))

        s.undo()
        assertSame(original, s.currentFile)
        assertSamePage(before, record(s, 0))
    }

    @Test
    fun aRowOfATableShrinksAndTheRowsBelowCloseUp() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val varnish = paragraphWith(s, 0, "Varnish")
        val before = record(s, 0)
        val result = s.replaceParagraph(varnish, "Varnish")
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(-13f, result.movedBy, 0.01f)
        assertEquals(1, result.lineCount)
        val after = record(s, 0)
        assertEquals(listOf("Varnish"), assertFlowed(before, after, varnish, -13f, between(228f, 780f), linesDown))
        assertEquals(before.paragraphs.map { if (it.startsWith("Varnish")) "Varnish" else it }, after.paragraphs)
        // the row is now as high as the others: its rule is as far under it as theirs are
        val rules = after.drawn.filter { it.kind == 0 && it.right - it.left > 400f && it.bottom - it.top < 1f }.map { it.top }.sorted()
        assertEquals("rule under the first row, then under the second", 22f, rules[2] - rules[1], 0.05f)
        publish("table-row-shrunk", s.currentFile, pages = 4, mustContain = mapOf(0 to listOf("Varnish", "Life jackets, adult")),
            mustNotContain = mapOf(0 to listOf("two coats each")), untouchedPrefixOf = original, changedAreas = areasOf(varnish),
            movedAreas = listOf(movedArea(0, 60f, 228.5f, 535f, 780f, -13f)), unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun aCellGrowsIntoTheRoomItsRowHasAndStaysBetweenTheLinesOfItsColumn() {
        val s = open("flow_table.pdf")
        // the quantity of the second row: "12", beside a description of two lines
        val cell = paragraphWith(s, 0, "12")
        assertEquals("12", cell.text)
        val before = record(s, 0)
        val newText = "12 tins, large"
        val result = s.replaceParagraph(cell, newText)
        assertTrue(result.changed)
        assertEquals("the row is two lines high: there is room", TextFlow.NOT_NEEDED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertEquals(2, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, cell, 0f, nothing))
        assertEquals("each cell is still read by itself", before.paragraphs.map { if (it == "12") newText else it }, after.paragraphs)
        val now = paragraphWith(s, 0, "large")
        assertTrue("between the lines at 330 and 400: ${now.left}–${now.right}", now.left >= 330.3f && now.right <= 399.8f)
        assertEquals("it begins where it began", cell.left, now.left, 0.1f)
        assertEquals(cell.quads[0].y4, now.quads[0].y4, 0.6f)
        assertEquals("its lines are as far apart as those of the cell beside it", 13f, now.quads[1].y4 - now.quads[0].y4, 0.05f)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 0))
    }

    @Test
    fun aCellThatOutgrowsItsRowMakesTheRowHigher() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val cell = paragraphWith(s, 0, "12")
        val before = record(s, 0)
        val newText = "12 tins of the large size"
        val result = s.replaceParagraph(cell, newText)
        assertEquals("three lines between the lines of its column", 3, result.lineCount)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("one line more than the description beside it has", 13f, result.movedBy, 0.01f)
        assertEquals(1f, result.fontScale, 0.001f)
        // the rows below make room exactly as they do for the description; the description
        // itself and the other cells of the row stay
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, cell, 13f, between(228f, 780f), linesDown))
        // The table is read as it was, cell by cell and row by row. (Further down, three lines
        // of sums that are set unusually far apart are now read one by one: what is usual on
        // a page is worked out anew after every edit, and this cell has changed it.)
        val table: (List<String>) -> List<String> = { all -> all.takeWhile { !it.startsWith("Subtotal") } }
        assertEquals(table(before.paragraphs).map { if (it == "12") newText else it }, table(after.paragraphs))
        assertEquals(before.paragraphs.joinToString(" ").replace(" 12 185.00", " $newText 185.00"), after.paragraphs.joinToString(" "))
        val now = paragraphWith(s, 0, "tins")
        assertTrue("between the lines at 330 and 400: ${now.left}–${now.right}", now.left >= 330.3f && now.right <= 399.8f)
        publish("table-cell-grown", s.currentFile, pages = 4, mustContain = mapOf(0 to listOf(newText, "Varnish for the wooden boats,", "Life jackets, adult")),
            untouchedPrefixOf = original, changedAreas = areasOf(cell, now),
            movedAreas = listOf(movedArea(0, 60f, 228.5f, 535f, 780f, 13f)), unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun aPanelGrowsWithTheTextInIt() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val terms = paragraphWith(s, 0, "Payment")
        assertEquals(2, terms.quads.size)
        val before = record(s, 0)
        val panel: (Drawn) -> Boolean = { it.kind == 0 && abs(it.top - 362.6f) < 0.2f && it.bottom - it.top > 50f }
        assertEquals(1, before.drawn.count(panel))

        val newText = terms.text + more
        val result = s.replaceParagraph(terms, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("two lines of 14 points more", 28f, result.movedBy, 0.01f)
        assertEquals(4, result.lineCount)
        // the line about the bank, which is in the panel too, the box and the signature line
        // went down; the panel reaches as much further down; the table above is as it was
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, terms, 28f, between(398f, 780f), panel))
        assertEquals(before.paragraphs.map { if (it.startsWith("Payment")) newText else it }, after.paragraphs)
        val now = paragraphWith(s, 0, "Payment")
        val grown = after.drawn.single { it.kind == 0 && abs(it.top - 362.6f) < 0.2f && it.bottom - it.top > 50f }
        assertTrue("the text is inside the panel", now.left > grown.left && now.right < grown.right && now.bottom < grown.bottom)
        publish("panel-grown", s.currentFile, pages = 4, mustContain = mapOf(0 to listOf(newText, "Bank:", "Paid in full")),
            untouchedPrefixOf = original, changedAreas = areasOf(terms, now) + listOf("0:60.00,362.00,535.00,450.00"),
            movedAreas = listOf(movedArea(0, 60f, 424f, 535f, 760f, 28f)), unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun anAddressGrowsByTheLinesThatAreTyped() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val address = paragraphWith(s, 0, "Harbour")
        assertEquals(3, address.quads.size)
        val before = record(s, 0)
        val newText = address.text + "\nPO Box 12\nFree State"
        val result = s.replaceParagraph(address, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals("a line for every line that was typed", 5, result.lineCount)
        // the whole table goes down as it is – no line of it is made longer; the title and
        // the date above stay
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, address, 28f, between(140f, 780f)))
        // a line that was typed is a line – and is afterwards read as a paragraph of its own,
        // after the address and before the table, where it stands
        val now = paragraphWith(s, 0, "Harbour")
        val box = paragraphWith(s, 0, "Box")
        val state = paragraphWith(s, 0, "State")
        assertEquals(address.text, now.text)
        assertEquals("PO Box 12", box.text)
        assertEquals("Free State", state.text)
        assertEquals("lines keep their distance", address.quads[2].y4 + 14f, box.quads[0].y4, 0.6f)
        assertEquals(14f, state.quads[0].y4 - box.quads[0].y4, 0.05f)
        assertEquals(address.left, box.left, 0.1f)
        assertEquals(address.left, state.left, 0.1f)
        assertEquals(listOf("Invoice 2026-0042", "9 December 2026", address.text, "PO Box 12", "Free State", "Description"), after.paragraphs.take(6))
        publish("address-grown", s.currentFile, pages = 4, mustContain = mapOf(0 to listOf("PO Box 12", "Free State", "Description")),
            untouchedPrefixOf = original, changedAreas = areasOf(address, now, box, state),
            movedAreas = listOf(movedArea(0, 60f, 140f, 535f, 760f, 28f)), unchangedPages = listOf(1, 2, 3))
    }

    @Test
    fun aHighlightAcrossRowsIsPulledApartWithThem() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        // from the unit price of the second row to the first word of the third row
        val selection = selectWords(s, 0, "185.00", "Life")
        s.addHighlight(selection)
        val was = s.markups(0).single()
        assertTrue("the highlight has boxes on two rows: ${was.quads.map { show(it) }}", was.quads.size >= 2)
        val upper = was.quads.filter { it.top < 228f }
        val lower = was.quads.filter { it.top >= 228f }
        assertTrue(upper.isNotEmpty() && lower.isNotEmpty())

        val varnish = paragraphWith(s, 0, "Varnish")
        assertEquals(13f, s.replaceParagraph(varnish, varnish.text + longerRow).movedBy, 0.01f)
        val now = s.markups(0).single()
        assertEquals(was.colorRgb, now.colorRgb)
        assertEquals(was.quads.size, now.quads.size)
        for ((i, q) in was.quads.withIndex()) {
            val down = if (q.top >= 228f) 13f else 0f
            assertEquals("box $i", q.top + down, now.quads[i].top, 0.05f)
            assertEquals("box $i", q.bottom + down, now.quads[i].bottom, 0.05f)
            assertEquals("box $i", q.left, now.quads[i].left, 0.05f)
            assertEquals("box $i", q.right, now.quads[i].right, 0.05f)
        }
        // each part is still on its words
        val life = s.wordBoxes(0).first { it.first == "Life" }.second
        assertTrue(now.quads.any { abs(it.top - life.top) < 1.5f && it.left <= life.left + 0.5f && it.right >= life.right - 0.5f })
        val again = reopen(s.currentFile)
        assertEquals(now.quads.map { show(it) }, again.markups(0).single().quads.map { show(it) })
        publish("highlight-pulled-apart", s.currentFile, pages = 4,
            highlights = now.quads.map { "0:${quadBox(it)}" }, highlightCount = mapOf(0 to 1),
            untouchedPrefixOf = original, unchangedPages = listOf(1, 2, 3))

        s.undo()
        assertEquals(was.quads.map { show(it) }, s.markups(0).single().quads.map { show(it) })
    }

    @Test
    fun aTickGoesWithItsBoxAndCanBeTakenOffAgain() {
        val s = open("flow_table.pdf")
        val start = record(s, 0)
        // the box before "Paid in full"
        val box = Quad(72f, 441.5f, 83f, 441.5f, 83f, 452.5f, 72f, 452.5f)
        val square = s.tickBox(0, box)
        val ticked = record(s, 0)
        assertEquals("the tick is one more thing drawn", start.drawn.size + 1, ticked.drawn.size)

        // a row of the table above becomes a line longer: box and tick go down together
        val varnish = paragraphWith(s, 0, "Varnish")
        val newText = varnish.text + longerRow
        assertEquals(13f, s.replaceParagraph(varnish, newText).movedBy, 0.01f)
        val moved = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(ticked, moved, varnish, 13f, between(228f, 780f), linesDown))
        val tickNow = moved.drawn.single { abs(it.top - (square.top + 13f)) < 4f && it.left > 72f && it.right < 83f && it.kind == 0 }
        assertTrue("the tick is in its box", tickNow.top > 454.1f && tickNow.bottom < 465.9f)

        // taking the tick off where the box is now removes it – nothing is painted over it
        val lower = Quad(72f, 454.5f, 83f, 454.5f, 83f, 465.5f, 72f, 465.5f)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, lower, 0xFFFFFF))
        val cleared = record(s, 0)
        assertEquals("the tick is gone and nothing was added", moved.drawn.size - 1, cleared.drawn.size)
        assertEquals(moved.words, cleared.words)
        assertEquals(moved.paragraphs, cleared.paragraphs)
        // the page is what it would be had the box never been ticked
        val plain = open("flow_table.pdf")
        val v = paragraphWith(plain, 0, "Varnish")
        plain.replaceParagraph(v, newText)
        assertSamePage(record(plain, 0), cleared)
        assertFalse(flowBlocks(s.currentFile, 0).second)
        assertSamePage(cleared, record(reopen(s.currentFile), 0))

        // and the box can be ticked again, moved again, and everything undone
        s.tickBox(0, lower)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, lower, 0xFFFFFF))
        assertSamePage(cleared, record(s, 0))
        repeat(5) { assertNotNull(s.undo()) }
        assertFalse(s.canUndo)
        assertSamePage(start, record(s, 0))
    }

    @Test
    fun aTickThatWasAllThatMovedLeavesNothingBehindWhenItIsTakenOff() {
        // The box is ticked after the page was edited: the tick is content of its own, behind
        // everything else. The next edit moves it by itself, into a block that holds nothing
        // but the tick – and taking the tick off takes the block away too.
        val s = open("flow_table.pdf")
        val varnish = paragraphWith(s, 0, "Varnish")
        s.replaceParagraph(varnish, varnish.text + longerRow)
        val lower = Quad(72f, 454.5f, 83f, 454.5f, 83f, 465.5f, 72f, 465.5f)
        s.tickBox(0, lower)
        val blocksBefore = flowBlocks(s.currentFile, 0).first
        val again = paragraphWith(s, 0, "Varnish")
        assertEquals(-26f, s.replaceParagraph(again, "Varnish").movedBy, 0.01f)
        val upper = Quad(72f, 428.5f, 83f, 428.5f, 83f, 439.5f, 72f, 439.5f)
        val withTick = record(s, 0)
        val blocksWithTick = flowBlocks(s.currentFile, 0).first
        assertTrue("the tick moved in a block of its own", blocksWithTick > blocksBefore)
        assertEquals(BoxCleared.TICK_REMOVED, s.clearBox(0, upper, 0xFFFFFF))
        val cleared = record(s, 0)
        assertEquals(withTick.drawn.size - 1, cleared.drawn.size)
        assertEquals(withTick.words, cleared.words)
        assertEquals("its block went with it", blocksWithTick - 1, flowBlocks(s.currentFile, 0).first)
    }

    // ---------------------------------------------------------------------------------------------
    // Two columns
    // ---------------------------------------------------------------------------------------------

    /** The left column of the page in two columns, and the right one. */
    private val leftColumn = 60f to 296f
    private val rightColumn = 296f to 540f

    @Test
    fun inTwoColumnsOnlyTheColumnOfTheParagraphMovesAndWhatIsBelowBothMakesRoom() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val mike = paragraphWith(s, 1, "Mike:")
        assertEquals(8, mike.quads.size)
        val before = record(s, 1)
        val newText = mike.text + more
        val result = s.replaceParagraph(mike, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("four lines of 13 points more", 52f, result.movedBy, 0.01f)
        assertEquals(12, result.lineCount)

        // November and Oscar, below it in the left column, went down – and so did the rule
        // and the note under both columns, which the left column would have run into. The
        // right column did not move.
        val after = record(s, 1)
        val moves: (Quad) -> Boolean = { (it.right <= leftColumn.second && it.top >= 285f) || it.top >= 490f }
        assertEquals(wordsOf(newText), assertFlowed(before, after, mike, 52f, moves))
        assertEquals(before.paragraphs.map { if (it.startsWith("Mike:")) newText else it }, after.paragraphs)
        val now = paragraphWith(s, 1, "Mike:")
        assertTrue("the paragraph keeps to its column", now.right <= 283f)
        for (name in listOf("Papa:", "Quebec:", "Romeo:", "Sierra:")) {
            assertTrue(name, after.words.any { it.first == name } && before.words.first { it.first == name }.second.top ==
                after.words.first { it.first == name }.second.top)
        }
        val again = reopen(s.currentFile)
        assertSamePage(after, record(again, 1))
        publish("column-grown", s.currentFile, pages = 4, mustContain = mapOf(1 to listOf(newText, "November:", "Papa:", "Note: both columns")),
            untouchedPrefixOf = original, changedAreas = areasOf(mike, now),
            movedAreas = listOf(movedArea(1, 60f, 285f, 296f, 480f, 52f), movedArea(1, 60f, 490f, 535f, 512f, 52f)),
            unchangedPages = listOf(0, 2, 3))
    }

    @Test
    fun aShorterParagraphInAColumnPullsUpItsColumnOnly() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val mike = paragraphWith(s, 1, "Mike:")
        val before = record(s, 1)
        val result = s.replaceParagraph(mike, "Mike: short.")
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("seven lines of 13 points less", -91f, result.movedBy, 0.01f)
        // the right column is as long as it was, so the rule and the note under the columns stay
        val after = record(s, 1)
        val moves: (Quad) -> Boolean = { it.right <= leftColumn.second && it.top >= 285f && it.bottom <= 480f }
        assertEquals(listOf("Mike:", "short."), assertFlowed(before, after, mike, -91f, moves))
        assertEquals(before.paragraphs.map { if (it.startsWith("Mike:")) "Mike: short." else it }, after.paragraphs)
        assertEquals(199.8f, paragraphWith(s, 1, "November:").top, 0.3f)
        publish("column-shrunk", s.currentFile, pages = 4, mustContain = mapOf(1 to listOf("Mike: short.", "November:", "Sierra:")),
            untouchedPrefixOf = original, changedAreas = areasOf(mike),
            movedAreas = listOf(movedArea(1, 60f, 285f, 296f, 480f, -91f)), unchangedPages = listOf(0, 2, 3))
    }

    @Test
    fun theOtherColumnMovesJustTheSame() {
        val s = open("flow_table.pdf")
        val quebec = paragraphWith(s, 1, "Quebec:")
        assertEquals(4, quebec.quads.size)
        val before = record(s, 1)
        val newText = quebec.text + more
        val result = s.replaceParagraph(quebec, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(52f, result.movedBy, 0.01f)
        // Romeo and Sierra went down; they still end above the rule, which therefore stays
        val after = record(s, 1)
        val moves: (Quad) -> Boolean = { it.left >= rightColumn.first && it.top >= 258f && it.bottom <= 480f }
        assertEquals(wordsOf(newText), assertFlowed(before, after, quebec, 52f, moves))
        assertEquals(before.paragraphs.map { if (it.startsWith("Quebec:")) newText else it }, after.paragraphs)
        assertTrue(paragraphWith(s, 1, "Quebec:").left >= 309f)
    }

    @Test
    fun theLastParagraphOfAColumnGrowsIntoTheRoomBelowIt() {
        val s = open("flow_table.pdf")
        val sierra = paragraphWith(s, 1, "Sierra:")
        val before = record(s, 1)
        val newText = sierra.text + more
        val result = s.replaceParagraph(sierra, newText)
        assertTrue(result.changed)
        assertEquals(TextFlow.NOT_NEEDED, result.flow)
        assertNull(result.flowObstacle)
        assertEquals(8, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)
        assertEquals(wordsOf(newText), assertFlowed(before, record(s, 1), sierra, 0f, nothing))
        val now = paragraphWith(s, 1, "Sierra:")
        assertTrue("it ends above the rule under the columns: ${now.bottom}", now.bottom < 493f)
    }

    @Test
    fun aColumnThatWouldRunOffThePageStaysAsItIs() {
        val s = open("flow_table.pdf")
        val mike = paragraphWith(s, 1, "Mike:")
        val before = record(s, 1)
        val result = s.replaceParagraph(mike, mike.text + more.repeat(8))
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.COLUMN_FULL, result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertNotNull("the reason is kept for the log", s.lastFlowNote)
        // The paragraph was set as small as it may be and still runs over what follows it in
        // its column – which is what the caller is told, to pass on. Nothing else on the page
        // has moved: the other column, the rule and the note under both, everything drawn.
        assertTrue(result.overflowed)
        assertEquals("the smallest the type is made", 0.6f, result.fontScale, 0.001f)
        val elsewhere = Record(before.words.filter { it.second.left >= rightColumn.first || it.second.top < 175f || it.second.top > 480f }, before.drawn, before.paragraphs)
        assertFlowed(elsewhere, record(s, 1), mike, 0f, nothing)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 1))
    }

    // ---------------------------------------------------------------------------------------------
    // A picture beside the text
    // ---------------------------------------------------------------------------------------------

    @Test
    fun textBesideAPictureGoesDownAndThePictureStays() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val tango = paragraphWith(s, 2, "Tango:")
        val before = record(s, 2)
        assertEquals(1, before.drawn.count { it.isPicture })
        val newText = tango.text + more
        val result = s.replaceParagraph(tango, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("three lines of 14 points more", 42f, result.movedBy, 0.01f)
        assertEquals(9, result.lineCount)
        // every paragraph below went down, the one across the whole page too; the picture,
        // which begins above the end of the paragraph, is where it was
        val after = record(s, 2)
        assertEquals(wordsOf(newText), assertFlowed(before, after, tango, 42f, between(180f, 780f)))
        val picture = after.drawn.single { it.isPicture }
        assertEquals(122f, picture.top, 0.1f)
        val now = paragraphWith(s, 2, "Tango:")
        assertTrue("the paragraph still keeps clear of the picture: ${now.right}", now.right < picture.left - 5f)
        publish("beside-picture-grown", s.currentFile, pages = 4, mustContain = mapOf(2 to listOf(newText, "Uniform:", "Xray:")),
            untouchedPrefixOf = original, changedAreas = areasOf(tango, now),
            movedAreas = listOf(movedArea(2, 60f, 182f, 350f, 366f, 42f), movedArea(2, 60f, 366f, 535f, 480f, 42f)),
            unchangedPages = listOf(0, 1, 3))
    }

    @Test
    fun comingUpBesideAPictureTheTextBelowThePictureStaysWhereItIs() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val tango = paragraphWith(s, 2, "Tango:")
        val before = record(s, 2)
        val result = s.replaceParagraph(tango, "Tango: short.")
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals("five lines of 14 points less", -70f, result.movedBy, 0.01f)
        // The two paragraphs beside the picture came up. The one that runs across the whole
        // page would have come to lie on the picture: it stays, and so does what follows it.
        val after = record(s, 2)
        val moves: (Quad) -> Boolean = { it.top >= 180f && it.bottom <= 362f && it.right <= 350f }
        assertEquals(listOf("Tango:", "short."), assertFlowed(before, after, tango, -70f, moves))
        assertEquals(370.1f, paragraphWith(s, 2, "Whiskey:").top, 0.3f)
        assertEquals(116.1f, paragraphWith(s, 2, "Uniform:").top, 0.3f)
        assertEquals(before.paragraphs.map { if (it.startsWith("Tango:")) "Tango: short." else it }, after.paragraphs)
        publish("beside-picture-shrunk", s.currentFile, pages = 4, mustContain = mapOf(2 to listOf("Tango: short.", "Whiskey:")),
            untouchedPrefixOf = original, changedAreas = areasOf(tango),
            movedAreas = listOf(movedArea(2, 60f, 182f, 350f, 362f, -70f)), unchangedPages = listOf(0, 1, 3))
    }

    // ---------------------------------------------------------------------------------------------
    // Labels with text beside them
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rowsOfLabelsAndTextMoveTogether() {
        val original = fixture("flow_table.pdf")
        val s = open(original)
        val hazel = paragraphWith(s, 3, "Hazel:")
        assertEquals(4, hazel.quads.size)
        val before = record(s, 3)
        val newText = hazel.text + more
        val result = s.replaceParagraph(hazel, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(42f, result.movedBy, 0.01f)
        assertEquals(7, result.lineCount)
        // the rows below went down, each label with its text; the label of the row itself stays
        val after = record(s, 3)
        assertEquals(wordsOf(newText), assertFlowed(before, after, hazel, 42f, between(155f, 780f)))
        val labelOf = { name: String -> after.words.first { it.first == name }.second }
        assertEquals("the label of the second row is level with its text", paragraphWith(s, 3, "Ivy:").quads[0].y4, labelOf("2015").y4, 0.05f)
        assertEquals(94.1f, labelOf("2019").top, 0.3f)
        val now = paragraphWith(s, 3, "Hazel:")
        assertTrue("the text keeps to its side: ${now.left}", now.left >= 179f)
        publish("labels-grown", s.currentFile, pages = 4, mustContain = mapOf(3 to listOf(newText, "2015 - 2019", "Ivy:", "Records: kept")),
            untouchedPrefixOf = original, changedAreas = areasOf(hazel, now),
            movedAreas = listOf(movedArea(3, 60f, 155f, 535f, 300f, 42f)), unchangedPages = listOf(0, 1, 2))
    }

    @Test
    fun aRowOfLabelAndTextShrinksAndTheRowsBelowComeUp() {
        val s = open("flow_table.pdf")
        val ivy = paragraphWith(s, 3, "Ivy:")
        val before = record(s, 3)
        val result = s.replaceParagraph(ivy, "Ivy: short.")
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(-28f, result.movedBy, 0.01f)
        val after = record(s, 3)
        assertEquals(listOf("Ivy:", "short."), assertFlowed(before, after, ivy, -28f, between(205f, 780f)))
        assertEquals("the label of the row stays beside it", 160.1f, after.words.first { it.first == "2015" }.second.top, 0.3f)
    }

    @Test
    fun aLabelGrowsWithoutMovingAnythingAndKeepsToItsSide() {
        val s = open("flow_table.pdf")
        val label = paragraphWith(s, 3, "2019")
        assertEquals("2019 - 2023", label.text)
        val before = record(s, 3)
        val newText = "2019 - 2023 and again from 2025 on"
        val result = s.replaceParagraph(label, newText)
        assertTrue(result.changed)
        assertEquals("the text beside it is four lines high: there is room", TextFlow.NOT_NEEDED, result.flow)
        assertEquals(2, result.lineCount)
        assertEquals(1f, result.fontScale, 0.001f)
        val after = record(s, 3)
        assertEquals(wordsOf(newText), assertFlowed(before, after, label, 0f, nothing))
        val now = paragraphWith(s, 3, "again")
        assertTrue("it stays left of the text beside it: ${now.right}", now.right < 172f)
        assertEquals("and is still read by itself", newText, now.text)
    }

    // ---------------------------------------------------------------------------------------------
    // Pages that are written in unusual ways
    // ---------------------------------------------------------------------------------------------

    @Test
    fun formsDrawnTwicePicturesInTheContentAndShadingsMoveAndTextInTheMarginStays() {
        val original = fixture("flow_odd.pdf")
        val s = open(original)
        val yankee = paragraphWith(s, 0, "Yankee:")
        val before = record(s, 0)
        assertEquals("a picture written into the content, and a shading", listOf(2, 3), before.drawn.map { it.kind }.filter { it >= 2 })
        val margin = before.words.filter { it.second.right < 60f }
        assertEquals("the words up the margin", listOf("Printed", "for", "the", "members", "of", "the", "club"), margin.map { it.first })

        val newText = yankee.text + more
        val result = s.replaceParagraph(yankee, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        assertEquals(5, result.lineCount)
        // Everything below in the part of the page that text is in went down: the paragraph
        // after it, the stamp that is drawn twice from one form (text and frame, both times),
        // the picture, the shading, the last paragraph. The line of text that runs up the
        // margin belongs to the page as a whole and stayed.
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertFlowed(before, after, yankee, 28f, within(60f, 140f, 540f, 780f)))
        assertEquals(before.paragraphs.map { if (it.startsWith("Yankee:")) newText else it }, after.paragraphs)
        val stamps = after.words.filter { it.first == "Stamp:" }.map { it.second }
        assertEquals(2, stamps.size)
        assertEquals("both drawings of the form are level", stamps[0].top, stamps[1].top, 0.01f)
        val now = paragraphWith(s, 0, "Yankee:")
        val again = reopen(s.currentFile)
        assertSamePage(after, record(again, 0))
        publish("odd-page", s.currentFile, pages = 3, mustContain = mapOf(0 to listOf(newText, "Zulu:", "Amber:", "Printed for the members")),
            untouchedPrefixOf = original, changedAreas = areasOf(yankee, now),
            movedAreas = listOf(movedArea(0, 60f, 140f, 540f, 350f, 28f)), unchangedPages = listOf(1, 2))

        // the same again, and back: a second edit moves what the first one moved
        val zulu = paragraphWith(s, 0, "Zulu:")
        val second = s.replaceParagraph(zulu, "Zulu: short.")
        assertEquals(TextFlow.MOVED, second.flow)
        assertEquals(-14f, second.movedBy, 0.01f)
        assertEquals(listOf("Zulu:", "short."), assertFlowed(after, record(s, 0), zulu, -14f, within(60f, zulu.bottom + 4f, 540f, 780f)))
        assertFalse(flowBlocks(s.currentFile, 0).second)
        s.undo()
        s.undo()
        assertSame(original, s.currentFile)
        assertSamePage(before, record(s, 0))
    }

    @Test
    fun onATurnedPageDownIsWhereTheReaderSeesIt() {
        val original = fixture("flow_odd.pdf")
        val s = open(original)
        val birch = paragraphWith(s, 1, "Birch:")
        val before = record(s, 1)
        val newText = birch.text + more
        val result = s.replaceParagraph(birch, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(28f, result.movedBy, 0.01f)
        val after = record(s, 1)
        assertEquals(wordsOf(newText), assertFlowed(before, after, birch, 28f, between(birch.bottom + 4f, 2000f)))
        assertEquals(142.1f + 28f, paragraphWith(s, 1, "Cedar:").top, 0.3f)
        assertEquals(212.1f + 28f, paragraphWith(s, 1, "Dogwood:").top, 0.3f)
        val now = paragraphWith(s, 1, "Birch:")
        publish("turned-page", s.currentFile, pages = 3, mustContain = mapOf(1 to listOf(newText, "Cedar:", "Dogwood:")),
            untouchedPrefixOf = original, changedAreas = areasOf(birch, now),
            movedAreas = listOf(movedArea(1, 60f, 138f, 780f, 242f, 28f)), unchangedPages = listOf(0, 2))
    }

    @Test
    fun aPageThatCannotBeTakenApartIsEditedInPlace() {
        // Its content draws through a window – a clipping path in the shape of letters that
        // is never closed again – so no part of it can be drawn a second time elsewhere.
        val s = open("flow_odd.pdf")
        val elder = paragraphWith(s, 2, "Elder:")
        val before = record(s, 2)
        val result = s.replaceParagraph(elder, elder.text + more)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertEquals(FlowObstacle.PAGE_LAYOUT, result.flowObstacle)
        assertEquals(0f, result.movedBy, 0f)
        assertFlowed(before, record(s, 2), elder, 0f, nothing)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 2))
    }

    // ---------------------------------------------------------------------------------------------
    // The documents of the older tests
    // ---------------------------------------------------------------------------------------------

    @Test
    fun inAnArticleOfTwoColumnsTheOtherColumnIsNotTouched() {
        val original = fixture("columns.pdf")
        val s = open(original)
        val first = paragraphWith(s, 0, "left")
        assertTrue(first.text, first.text.startsWith("The left column"))
        val second = paragraphWith(s, 0, "pears,")
        val before = record(s, 0)
        val across = 305f   // between the columns
        val rightColumn = before.words.filter { it.second.left > across }
        assertTrue("the page has a right column", rightColumn.size > 10)

        val newText = first.text + more
        val result = s.replaceParagraph(first, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertTrue("lines of 12 points were added: ${result.movedBy}", result.movedBy >= 12f && result.movedBy % 12f < 0.01f)

        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertMovedOrStayed("two columns", before, after, first, result.movedBy))
        val now = paragraphWith(s, 0, "left")
        assertTrue("the longer paragraph stays in its column: ${now.right}", now.right < across)
        // its own column went down …
        val moved = paragraphWith(s, 0, "pears,")
        assertEquals(second.top + result.movedBy, moved.top, 0.05f)
        assertEquals(second.left, moved.left, 0.05f)
        // … and of the other one not a letter moved
        val rightNow = after.words.filter { it.second.left > across }
        assertEquals(rightColumn.map { it.first }, rightNow.map { it.first })
        for ((was, isNow) in rightColumn.zip(rightNow)) {
            assertEquals(was.first, was.second.top, isNow.second.top, 0.01f)
            assertEquals(was.first, was.second.left, isNow.second.left, 0.01f)
        }
        publish("older-columns-grown", s.currentFile, pages = 1, mustContain = mapOf(0 to listOf(newText, second.text)),
            untouchedPrefixOf = original, changedAreas = areasOf(first, now, second, moved),
            movedAreas = listOf(movedArea(0, second.left - 1f, second.top - 1f, second.right + 1f, second.bottom + 1f, result.movedBy)))
    }

    @Test
    fun aFormThatIsDrawnOnTwoPagesIsChangedOnTheEditedPageOnly() {
        val original = fixture("form_shared.pdf")
        val s = open(original)
        val nested = paragraphWith(s, 0, "nested")
        assertEquals(2, nested.quads.size)
        val outer = paragraphWith(s, 0, "Outer")
        val before = record(s, 0)
        val otherPage = record(s, 1)

        // longer by a line: what the form draws below the paragraph goes down
        val newText = nested.text + " It is changed here and nowhere else."
        val result = s.replaceParagraph(nested, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        assertEquals(3, result.lineCount)
        assertEquals("one line of 15 points more", 15f, result.movedBy, 0.01f)
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertMovedOrStayed("shared form, longer", before, after, nested, 15f))
        assertEquals(outer.top + 15f, paragraphWith(s, 0, "Outer").top, 0.05f)
        // the other page draws the same form, and still draws it as it was
        assertSamePage(otherPage, record(s, 1))
        assertEquals(nested.text, paragraphWith(s, 1, "nested").text)
        assertEquals(Pair(0, false), flowBlocks(s.currentFile, 1))
        publish("older-shared-form", s.currentFile, pages = 2,
            mustContain = mapOf(0 to listOf(newText, outer.text), 1 to listOf(nested.text, outer.text)),
            untouchedPrefixOf = original, changedAreas = areasOf(nested, paragraphWith(s, 0, "nested")),
            movedAreas = listOf(movedArea(0, outer.left - 2f, outer.top - 2f, outer.right + 2f, outer.bottom + 2f, 15f)), unchangedPages = listOf(1))

        assertNotNull(s.undo())
        assertSamePage(before, record(s, 0))
        assertSamePage(otherPage, record(s, 1))

        // shorter by a line: it comes up. (Not handed to the other readers: the form holds a
        // line that its own edge cuts off, just where the text comes up to, and a reader
        // that takes no notice of such edges reads the two into each other.)
        val shorter = s.replaceParagraph(paragraphWith(s, 0, "nested"), "Text inside a form.")
        assertEquals(TextFlow.MOVED, shorter.flow)
        assertEquals(-15f, shorter.movedBy, 0.01f)
        assertEquals(listOf("Text", "inside", "a", "form."), assertMovedOrStayed("shared form, shorter", before, record(s, 0), nested, -15f))
        assertEquals(outer.top - 15f, paragraphWith(s, 0, "Outer").top, 0.05f)
        assertSamePage(otherPage, record(s, 1))
    }

    @Test
    fun theFieldsOfAFormGoDownWithTheirLabels() {
        val original = fixture("form_boxes.pdf")
        val s = open(original)
        val label = paragraphWith(s, 0, "agree")
        assertEquals("I agree to the terms", label.text)
        val before = record(s, 0)
        val fieldsBefore = annotationBoxes(s.currentFile, 0, "Widget")
        val nextPage = annotationBoxes(s.currentFile, 1, "Widget")
        assertEquals("a box, a button and a field to write in among them", 13, fieldsBefore.size)
        val boxesBefore = s.formBoxes(0)

        val newText = label.text + " and conditions of the club, which were sent to every member by post in January and again in June," +
            " and I have read the rules of the boathouse as they hang beside its door"
        val result = s.replaceParagraph(label, newText)
        assertEquals(TextFlow.MOVED, result.flow)
        val down = result.movedBy
        assertTrue("the label has ${result.lineCount} lines and what is below went down by $down", result.lineCount >= 2 && down > 10f)
        val after = record(s, 0)
        assertEquals(wordsOf(newText), assertMovedOrStayed("form", before, after, label, down))

        // The box of the label itself stays beside its first line; every other field of the
        // page – boxes, the button, the field to write in – is lower by as much as its label.
        val fieldsNow = annotationBoxes(s.currentFile, 0, "Widget")
        assertEquals(fieldsBefore.size, fieldsNow.size)
        for ((was, isNow) in fieldsBefore.zip(fieldsNow)) {
            val expected = if (was.top < label.bottom) 0f else down
            assertEquals("field at ${show(was)}", was.top + expected, isNow.top, 0.01f)
            assertEquals("field at ${show(was)}", was.bottom + expected, isNow.bottom, 0.01f)
            assertEquals(was.left, isNow.left, 0.01f)
            assertEquals(was.right, isNow.right, 0.01f)
        }
        assertEquals("only one field stayed", 1, fieldsBefore.count { it.top < label.bottom })
        assertEquals("the page after it is as it was", nextPage.map { show(it) }, annotationBoxes(s.currentFile, 1, "Widget").map { show(it) })

        // The boxes are still boxes that can be ticked, where they are now.
        val boxesNow = s.formBoxes(0)
        assertEquals(boxesBefore.map { it.checked }, boxesNow.map { it.checked })
        val newsletter = boxesNow[1]
        assertTrue(newsletter.checked)
        assertEquals(boxesBefore[1].box.top + down, newsletter.box.top, 0.01f)
        assertTrue(s.setFormBox(newsletter, false))
        assertFalse(s.formBoxes(0)[1].checked)
        assertEquals("unticking moved nothing", newsletter.box.top, s.formBoxes(0)[1].box.top, 0.01f)
        publish("older-form-fields", s.currentFile, pages = 2, mustContain = mapOf(0 to listOf(newText, "Send me the newsletter")),
            untouchedPrefixOf = original, unchangedPages = listOf(1))

        assertNotNull(s.undo())
        assertNotNull(s.undo())
        assertSamePage(before, record(s, 0))
        assertEquals(fieldsBefore.map { show(it) }, annotationBoxes(s.currentFile, 0, "Widget").map { show(it) })
    }
}
