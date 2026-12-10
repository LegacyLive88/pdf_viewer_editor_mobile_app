package io.github.legacylive88.simplepdfs.pdfcore

import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowItem
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowPage
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowPlan
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowPlanner
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowRefusal
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowRefused
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The rules by which the text below an edited paragraph moves, tried on pages made of a
 * handful of boxes. No PDF is involved: the planner sees only where things are.
 *
 * A page here is A4 (595 × 842), measured from its top; text is 11 point on 14.
 */
class FlowPlannerTest {

    private val items = ArrayList<FlowItem>()
    private val names = HashMap<FlowItem, String>()

    private fun line(name: String, paragraph: Int, baseline: Float, left: Float = 72f, right: Float = 523f, size: Float = 11f): FlowItem {
        val item = FlowItem(baseline, left, baseline - 0.72f * size, right, baseline + 0.21f * size, size, paragraph)
        items.add(item)
        names[item] = name
        return item
    }

    /** A paragraph of [count] lines; its lines are called `name1`, `name2`, … */
    private fun paragraph(name: String, id: Int, first: Float, count: Int, left: Float = 72f, right: Float = 523f): List<FlowItem> =
        (0 until count).map { line("$name${it + 1}", id, first + 14f * it, left, right) }

    /** Running text from the baseline [from] down to [until], a line every 14 points: it leaves no white space. */
    private fun fill(name: String, id: Int, from: Float, until: Float): List<FlowItem> =
        paragraph(name, id, from, ((until - from) / 14f).toInt() + 1)

    private fun box(name: String, left: Float, top: Float, right: Float, bottom: Float, path: Boolean = true, slanted: FloatArray? = null): FlowItem {
        val item = FlowItem(bottom, left, top, right, bottom, 0f, -1, path, slanted)
        items.add(item)
        names[item] = name
        return item
    }

    private fun picture(name: String, left: Float, top: Float, right: Float, bottom: Float) = box(name, left, top, right, bottom, path = false)

    private fun page(lastBaseline: Float = 772f, lowestEdge: Float = 780f) = FlowPage(595f, 842f, ArrayList(items), lastBaseline, lowestEdge)

    /** The paragraph [id] is to have [lines] lines (0: it is deleted). */
    private fun request(id: Int, lines: Int): FlowRequest {
        val own = items.filter { it.paragraph == id }
        val first = own.minOf { it.baseline }
        return FlowRequest(
            id, own.minOf { it.left }, own.minOf { it.top }, own.maxOf { it.right }, first, own.maxOf { it.baseline }, own[0].size,
            if (lines == 0) null else first + 14f * (lines - 1),
        )
    }

    private fun plan(id: Int, lines: Int, page: FlowPage = page()): FlowPlan = FlowPlanner.plan(page, request(id, lines))

    /** The paragraph [id] gets more lines than the page has room for: [here] of them stand on this page. */
    private fun goesOn(id: Int, here: Int): FlowRequest {
        val own = items.filter { it.paragraph == id }
        val first = own.minOf { it.baseline }
        return FlowRequest(
            id, own.minOf { it.left }, own.minOf { it.top }, own.maxOf { it.right }, first, own.maxOf { it.baseline }, own[0].size,
            first + 14f * (here - 1), splits = true,
        )
    }

    private fun refusalOf(request: FlowRequest): FlowRefusal = try {
        FlowPlanner.plan(page(), request)
        fail("the plan should have been refused")
        throw IllegalStateException()
    } catch (e: FlowRefused) {
        e.why
    }

    private fun refusal(id: Int, lines: Int, page: FlowPage = page()): FlowRefusal = try {
        FlowPlanner.plan(page, request(id, lines))
        fail("the plan should have been refused")
        throw IllegalStateException()
    } catch (e: FlowRefused) {
        e.why
    }

    private fun moved(plan: FlowPlan): Set<String> = plan.moved.map { names[it]!! }.toSet()
    private fun stretched(plan: FlowPlan): Set<String> = plan.stretched.map { names[it]!! }.toSet()
    private fun overflow(plan: FlowPlan): Set<String> = plan.overflow.map { names[it]!! }.toSet()
    private fun held(plan: FlowPlan): Set<String> = plan.held.map { names[it]!! }.toSet()

    // ---------------------------------------------------------------------------------------------
    // One column
    // ---------------------------------------------------------------------------------------------

    private fun letter() {
        line("heading", 0, 80f, 72f, 200f, 18f)
        paragraph("a", 1, 110f, 3)
        paragraph("b", 2, 160f, 2)
        box("rule", 72f, 192f, 523f, 192.5f)
        paragraph("c", 3, 214f, 4)
    }

    @Test
    fun everythingBelowTheParagraphMovesByAsMuchAsItGrows() {
        letter()
        val plan = plan(1, 5)
        assertEquals(28f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), moved(plan))
        assertFalse(plan.columns)
        assertTrue(plan.stretched.isEmpty())
        assertTrue(plan.overflow.isEmpty())
        // in the order of the page
        assertEquals(listOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), plan.moved.map { names[it] })
    }

    @Test
    fun whenTheParagraphGetsShorterWhatIsBelowComesUp() {
        letter()
        val plan = plan(1, 1)
        assertEquals(-28f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), moved(plan))
    }

    @Test
    fun aParagraphOfTheSameHeightMovesNothing() {
        letter()
        val plan = plan(2, 2)
        assertEquals(0f, plan.shift, 0f)
        assertTrue(plan.nothingMoves)
    }

    @Test
    fun whenTheParagraphIsDeletedWhatFollowedItTakesItsPlace() {
        letter()
        val plan = plan(1, 0)
        // "b" began at 160 and now begins where "a" began, at 110
        assertEquals(-50f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), moved(plan))
    }

    @Test
    fun aHeadingThatFollowsADeletedParagraphKeepsTheDistanceItHad() {
        line("caption", 1, 100f, 72f, 250f, 9f)
        paragraph("a", 2, 114f, 5)                  // 114 … 170
        line("heading", 3, 196f, 72f, 200f, 12f)   // set well apart from the paragraph before it
        paragraph("b", 4, 214f, 3)
        val plan = plan(2, 0)
        // the heading stood 26 points under the paragraph and now stands 26 under the caption –
        // not 14, where the paragraph began
        assertEquals(100f - 170f, plan.shift, 0.001f)
        assertEquals(setOf("heading", "b1", "b2", "b3"), moved(plan))
    }

    @Test
    fun theParagraphUnderAHeadingIsDeletedAndTheNextOneTakesItsPlace() {
        line("heading", 1, 100f, 72f, 200f, 12f)
        paragraph("a", 2, 118f, 3)                  // 118 … 146, close under its heading
        paragraph("b", 3, 172f, 3)                  // 26 points further down
        val plan = plan(2, 0)
        // the smaller of the two spaces is closed: the next paragraph stands 26 under the
        // heading, as far as it stood under the paragraph – it is not drawn up to 18
        assertEquals(100f - 146f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "b3"), moved(plan))
    }

    @Test
    fun theFirstThingOnAPageIsDeletedAndWhatFollowsTakesItsPlace() {
        paragraph("a", 1, 110f, 3)                  // 110 … 138
        paragraph("b", 2, 164f, 3)
        val plan = plan(1, 0)
        assertEquals(110f - 164f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "b3"), moved(plan))
    }

    @Test
    fun whatIsSetWellApartFromADeletedParagraphComesUpByTheParagraphAndNoMore() {
        val a = paragraph("a", 1, 110f, 3)          // 110 … 138
        line("marker", 2, 700f)                     // at the foot of the page
        val plan = plan(1, 0)
        // not by the 590 points to where the paragraph began
        assertEquals(a.minOf { it.top } - a.maxOf { it.bottom }, plan.shift, 0.001f)
        assertEquals(setOf("marker"), moved(plan))

        // and with something above the paragraph it is no different
        items.clear()
        names.clear()
        line("title", 1, 80f)
        val b = paragraph("b", 2, 300f, 3)
        line("marker", 3, 700f)
        val second = plan(2, 0)
        assertEquals(b.minOf { it.top } - b.maxOf { it.bottom }, second.shift, 0.001f)
        assertEquals(setOf("marker"), moved(second))
    }

    @Test
    fun whenTheLastParagraphGrowsNothingElseMoves() {
        letter()
        val plan = plan(3, 6)
        assertTrue(plan.moved.isEmpty())
        assertTrue(plan.overflow.isEmpty())
    }

    @Test
    fun theUnderlineOfTheLastLineStaysAndARuleBelowItMoves() {
        line("title", 0, 100f, 72f, 180f, 12f)
        box("underline", 72f, 101.5f, 180f, 102.25f)
        box("rule", 72f, 108f, 523f, 108.5f)
        paragraph("a", 1, 130f, 2)
        val plan = plan(0, 2)
        assertEquals(setOf("rule", "a1", "a2"), moved(plan))
    }

    @Test
    fun whatEveryPageHasAndWhatIsAsLargeAsThePageStays() {
        line("head", 9, 36f, 72f, 250f, 9f).furniture = true
        box("head rule", 72f, 44f, 523f, 44.5f).furniture = true
        letter()
        line("page number", 8, 806f, 280f, 315f, 9f).furniture = true
        box("frame", 20f, 20f, 575f, 822f).pageLevel = true
        val plan = plan(1, 4)
        assertEquals(setOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), moved(plan))
        assertTrue("the frame of the page is not made longer", plan.stretched.isEmpty())
    }

    @Test
    fun whatPassesTheLowestLineOfTextLeavesThePageFromThereDown() {
        letter()
        fill("e", 6, 284f, 702f)
        paragraph("d", 4, 730f, 4) // 730, 744, 758, 772: the page is full
        val plan = plan(1, 4)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals("only the last line no longer fits", setOf("d4"), overflow(plan))
        assertTrue(plan.held.isEmpty())
        val two = plan(1, 5)
        assertEquals(setOf("d3", "d4"), overflow(two))
        assertTrue(two.moved.containsAll(two.overflow))
    }

    @Test
    fun whatStandsBesideTheFirstThingThatLeavesLeavesWithIt() {
        letter()
        fill("e", 6, 284f, 716f)
        paragraph("d", 4, 744f, 3, 72f, 300f)
        line("price", 5, 772f, 400f, 523f)
        box("picture", 320f, 735f, 380f, 778f)
        val plan = plan(1, 4)
        // d3 (772) and the price beside it pass the last line; the picture's lower edge passes
        // where content ends, and it begins above them: everything from its top goes
        assertEquals(setOf("picture", "d1", "d2", "d3", "price"), overflow(plan))
    }

    @Test
    fun aLineThatBeginsAboveTheFirstThingThatLeavesStays() {
        letter()
        fill("e", 6, 284f, 716f)
        paragraph("d", 4, 744f, 3, 72f, 300f)
        // the picture begins a little below the top of the line beside it
        box("picture", 320f, 740f, 380f, 778f)
        val plan = plan(1, 4)
        assertEquals(setOf("picture", "d2", "d3"), overflow(plan))
    }

    // ---------------------------------------------------------------------------------------------
    // Tables
    // ---------------------------------------------------------------------------------------------

    /** Three rows of three cells with a rule under each row and lines down the whole table. */
    private fun table(secondRowLinesInFirstCell: Int = 1, secondRowLinesInSecondCell: Int = 1) {
        // row 1
        line("r1c1", 10, 100f, 78f, 180f); line("r1c2", 11, 100f, 336f, 380f); line("r1c3", 12, 100f, 476f, 517f)
        box("rule1", 72f, 106f, 523f, 106.5f)
        // row 2
        paragraph("r2c1_", 20, 121f, secondRowLinesInFirstCell, 78f, 250f)
        paragraph("r2c2_", 21, 121f, secondRowLinesInSecondCell, 336f, 390f)
        line("r2c3", 22, 121f, 476f, 517f)
        val height = 14f * (maxOf(secondRowLinesInFirstCell, secondRowLinesInSecondCell) - 1)
        box("rule2", 72f, 127f + height, 523f, 127.5f + height)
        // row 3
        line("r3c1", 30, 142f + height, 78f, 200f); line("r3c2", 31, 142f + height, 336f, 350f); line("r3c3", 32, 142f + height, 476f, 517f)
        box("rule3", 72f, 148f + height, 523f, 148.5f + height)
        for ((i, x) in floatArrayOf(72f, 330f, 470f, 523f).withIndex()) box("down$i", x - 0.25f, 85f, x + 0.25f, 148.5f + height)
        line("total", 40, 170f + height, 440f, 517f)
    }

    @Test
    fun inATableTheRowsBelowMoveAndTheCellsOfTheSameRowStay() {
        table()
        val plan = plan(20, 2)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals(setOf("rule2", "r3c1", "r3c2", "r3c3", "rule3", "total"), moved(plan))
        assertFalse(plan.columns)
        assertEquals("the lines down the table grow with it", setOf("down0", "down1", "down2", "down3"), stretched(plan))
        // points of those lines below this height move, the ones above stay
        assertTrue(plan.cut > 121f && plan.cut < 127f)
    }

    @Test
    fun aCellGrowsIntoTheRoomItsRowAlreadyHas() {
        table(secondRowLinesInFirstCell = 1, secondRowLinesInSecondCell = 3)
        // the first cell has one line beside a cell of three: two more lines fit without moving anything
        assertTrue(plan(20, 2).nothingMoves)
        assertTrue(plan(20, 3).nothingMoves)
        // a fourth line is one more than the row has room for
        val plan = plan(20, 4)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals(setOf("rule2", "r3c1", "r3c2", "r3c3", "rule3", "total"), moved(plan))
        assertEquals(setOf("down0", "down1", "down2", "down3"), stretched(plan))
    }

    @Test
    fun aMoveTooSmallToBeSeenIsNotMade() {
        table(secondRowLinesInFirstCell = 1, secondRowLinesInSecondCell = 2)
        // the cell beside has its second line at 135; this one's second line would stand a
        // fifth of a point lower, because its lines are spaced a little wider
        fun request(newLast: Float): FlowRequest {
            val own = items.filter { it.paragraph == 20 }
            return FlowRequest(20, own.minOf { it.left }, own.minOf { it.top }, own.maxOf { it.right }, 121f, 121f, 11f, newLast)
        }
        assertTrue(FlowPlanner.plan(page(), request(135.2f)).nothingMoves)
        // two points are worth moving for
        val plan = FlowPlanner.plan(page(), request(137f))
        assertEquals(2f, plan.shift, 0.001f)
        assertTrue("rule2" in moved(plan))
    }

    @Test
    fun whatStandsBesideALineAndReachesALittleBelowItKeepsTheRowAsItIs() {
        // A box to tick beside its label, as tall as the line and a point more; a button below.
        line("label", 1, 269f, 96f, 261f)
        picture("box", 72f, 259f, 85f, 272f)
        picture("button", 72f, 296f, 132f, 312f)
        // the label is deleted: its box stays, and so the button has nowhere to come up to
        assertTrue(plan(1, 0).nothingMoves)

        // and a cell whose second line stands two points lower than the edited cell's does the same
        items.clear()
        names.clear()
        paragraph("a", 1, 110f, 2, 72f, 250f)                    // 110, 124
        line("b1", 2, 110f, 300f, 523f)
        line("b2", 2, 126f, 300f, 523f)
        paragraph("next", 3, 150f, 2)
        assertTrue(plan(1, 1).nothingMoves)
    }

    @Test
    fun aRowGetsNoLowerThanItsTallestCell() {
        table(secondRowLinesInFirstCell = 3, secondRowLinesInSecondCell = 2)
        // from three lines to one: the row keeps the two lines of the cell beside it
        val plan = plan(20, 1)
        assertEquals(-14f, plan.shift, 0.001f)
        assertEquals(setOf("rule2", "r3c1", "r3c2", "r3c3", "rule3", "total"), moved(plan))
        assertEquals(setOf("down0", "down1", "down2", "down3"), stretched(plan))
        // and when the cell is emptied altogether, too
        assertEquals(-14f, plan(20, 0).shift, 0.001f)
    }

    @Test
    fun theShorterCellOfARowChangesNothingWhenItGetsShorterStill() {
        table(secondRowLinesInFirstCell = 2, secondRowLinesInSecondCell = 3)
        assertTrue(plan(20, 1).nothingMoves)
    }

    @Test
    fun aTableWithoutAnyLinesMovesAsATable() {
        // labels on the left, values on the right, one line each, nothing drawn
        for (i in 0 until 5) {
            line("label$i", 50 + i, 100f + 18f * i, 72f, 160f)
            line("value$i", 60 + i, 100f + 18f * i, 300f, 420f)
        }
        val plan = plan(61, 2)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals(setOf("label2", "value2", "label3", "value3", "label4", "value4"), moved(plan))
        assertFalse(plan.columns)
    }

    // ---------------------------------------------------------------------------------------------
    // Columns
    // ---------------------------------------------------------------------------------------------

    /** Two columns of running text; paragraphs begin at different heights left and right. */
    private fun article() {
        line("title", 0, 80f, 72f, 300f, 16f)
        paragraph("l1_", 1, 110f, 6, 72f, 285f)
        paragraph("l2_", 2, 201f, 5, 72f, 285f)
        paragraph("l3_", 3, 278f, 4, 72f, 285f)
        paragraph("r1_", 5, 110f, 8, 310f, 523f)
        paragraph("r2_", 6, 229f, 6, 310f, 523f)
        paragraph("r3_", 7, 320f, 3, 310f, 523f)
    }

    @Test
    fun inColumnsOnlyTheColumnOfTheParagraphMoves() {
        article()
        // the last line of l1 is at 180; r1 runs from 110 to 208 beside it
        val plan = plan(1, 7)
        assertTrue(plan.columns)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals((1..5).map { "l2_$it" }.toSet() + (1..4).map { "l3_$it" }.toSet(), moved(plan))
    }

    @Test
    fun columnsAreToldFromATableAlsoWhereTheCutPassesBetweenParagraphs() {
        // the same, but the paragraph ends level with a paragraph of the other column
        line("title", 0, 80f, 72f, 300f, 16f)
        paragraph("l1_", 1, 110f, 6, 72f, 285f)   // ends at 180
        paragraph("l2_", 2, 201f, 5, 72f, 285f)
        paragraph("l3_", 3, 278f, 4, 72f, 285f)
        paragraph("r1_", 5, 110f, 6, 310f, 523f)  // ends at 180 as well
        paragraph("r2_", 6, 208f, 6, 310f, 523f)  // does not begin where l2 begins
        paragraph("r3_", 7, 306f, 3, 310f, 523f)
        val plan = plan(1, 7)
        assertTrue(plan.columns)
        assertEquals((1..5).map { "l2_$it" }.toSet() + (1..4).map { "l3_$it" }.toSet(), moved(plan))
    }

    @Test
    fun twoLanguagesSideBySideAreRowsAlthoughBothSidesAreRunningText() {
        // each clause begins at the same height left and right
        paragraph("l1_", 1, 110f, 4, 72f, 285f); paragraph("r1_", 5, 110f, 4, 310f, 523f)
        paragraph("l2_", 2, 180f, 5, 72f, 285f); paragraph("r2_", 6, 180f, 4, 310f, 523f)
        paragraph("l3_", 3, 264f, 3, 72f, 285f); paragraph("r3_", 7, 264f, 4, 310f, 523f)
        val plan = plan(1, 5)
        assertFalse(plan.columns)
        assertEquals(14f, plan.shift, 0.001f)
        // everything below the first clause, on both sides; the clause beside it stays
        assertEquals(
            (1..5).map { "l2_$it" }.toSet() + (1..4).map { "r2_$it" } + (1..3).map { "l3_$it" } + (1..4).map { "r3_$it" },
            moved(plan),
        )
    }

    @Test
    fun aNarrowColumnOfNotesBesideTheTextStays() {
        paragraph("a", 1, 110f, 4, 180f, 523f)
        paragraph("b", 2, 180f, 6, 180f, 523f)
        paragraph("c", 3, 278f, 6, 180f, 523f)
        // notes in small type on their own lines
        line("note1", 10, 196f, 60f, 160f, 8f)
        line("note2", 11, 233f, 60f, 150f, 8f)
        line("note3", 12, 301f, 60f, 155f, 8f)
        val plan = plan(1, 5)
        assertTrue(plan.columns)
        assertEquals((1..6).map { "b$it" }.toSet() + (1..6).map { "c$it" }.toSet(), moved(plan))
    }

    @Test
    fun whatLiesAcrossBothColumnsBelowThemMakesRoomOnlyWhenItHasTo() {
        article()
        box("rule", 72f, 372f, 523f, 372.5f)
        line("note", 9, 386f, 72f, 523f, 9f)
        // The left column ends at 320, the right one at 348, and the rule is 22 points below
        // that. With one line more – and with two – the left column still ends no nearer to
        // the rule than the right one does: nothing below both has to move.
        val column = (1..5).map { "l2_$it" }.toSet() + (1..4).map { "l3_$it" }.toSet()
        val one = plan(1, 7)
        assertTrue(one.columns)
        assertEquals(14f, one.shift, 0.001f)
        assertEquals(column, moved(one))
        assertEquals(column, moved(plan(1, 8)))
        // With three lines more it would end 8 points above the rule: rule and note go down
        // with it, as far as the column does. The other column stays.
        val three = plan(1, 9)
        assertEquals(42f, three.shift, 0.001f)
        assertEquals(column + setOf("rule", "note"), moved(three))
    }

    @Test
    fun aThinRuleBelowBothColumnsIsNotPulledUpThroughTheOtherColumn() {
        article()
        // half a point thick: 77 points up it would lie between two lines of the right-hand
        // column, touching neither by more than a hair
        box("rule", 72f, 372f, 523f, 372.5f)
        line("note", 9, 386f, 72f, 523f, 9f)
        val plan = plan(1, 1)
        assertTrue(plan.columns)
        assertEquals(-70f, plan.shift, 0.001f)
        assertEquals((1..5).map { "l2_$it" }.toSet() + (1..4).map { "l3_$it" }.toSet(), moved(plan))
    }

    @Test
    fun whatLiesAcrossBothColumnsComesUpWhileItKeepsItsDistanceToTheOtherColumn() {
        // the left column is the longer one here, and the rule is where it is because of it
        line("title", 0, 80f, 72f, 300f, 16f)
        paragraph("l1_", 1, 110f, 6, 72f, 285f)
        paragraph("l2_", 2, 201f, 8, 72f, 285f)   // ends at 299
        paragraph("r1_", 5, 110f, 8, 310f, 523f)  // ends at 208
        box("rule", 72f, 322f, 523f, 322.5f)
        line("note", 9, 336f, 72f, 523f, 9f)
        // two lines less on the left: the rule comes up 28 and is still far below the right column
        val two = plan(1, 4)
        assertTrue(two.columns)
        assertEquals((1..8).map { "l2_$it" }.toSet() + setOf("rule", "note"), moved(two))
        // the whole paragraph gone: the left column would end at 208 like the right one, and
        // the rule keeps the distance it had to the column that was the longer one
        assertEquals((1..8).map { "l2_$it" }.toSet() + setOf("rule", "note"), moved(plan(1, 0)))
    }

    @Test
    fun comingUpInColumnsStopsAtWhatStays() {
        article()
        // the note lies right under the longer right-hand column (which ends at 348)
        line("note", 9, 364f, 72f, 523f, 9f)
        val plan = plan(1, 3)
        assertTrue(plan.columns)
        assertEquals(-42f, plan.shift, 0.001f)
        assertTrue(moved(plan).containsAll((1..5).map { "l2_$it" } + (1..4).map { "l3_$it" }))
        assertFalse("42 points up it would stand in the other column", "note" in moved(plan))
    }

    @Test
    fun comingUpInColumnsAParagraphIsNotPulledApartAndWhatFollowsItKeepsItsDistance() {
        article()
        // a note of two lines under both columns: its first line would stand in the other
        // column, its short second line would not; nor would the line that follows it
        line("note1", 9, 364f, 72f, 523f, 9f)
        line("note2", 9, 376f, 72f, 200f, 9f)
        line("tail", 10, 400f, 72f, 285f)
        val plan = plan(1, 3)
        assertTrue(plan.columns)
        assertEquals(-42f, plan.shift, 0.001f)
        assertEquals((1..5).map { "l2_$it" }.toSet() + (1..4).map { "l3_$it" }.toSet(), moved(plan))
    }

    @Test
    fun goingDownInColumnsIntoWhatStaysIsRefused() {
        article()
        // something every page has stands under the left column, well above the last line of the page
        line("foot", 9, 424f, 72f, 200f, 9f).furniture = true
        // l3 ends at 320: seven more lines bring it to 418, into the line at the foot
        assertEquals(FlowRefusal.COLUMN_FULL, refusal(1, 13))
        // five more lines do not reach it
        assertEquals(70f, plan(1, 11).shift, 0.001f)
    }

    @Test
    fun aFullColumnIsRefused() {
        article()
        paragraph("l4_", 4, 590f, 14, 72f, 285f) // down to 772
        assertEquals(FlowRefusal.COLUMN_FULL, refusal(1, 7))
    }

    // ---------------------------------------------------------------------------------------------
    // Pictures and frames
    // ---------------------------------------------------------------------------------------------

    @Test
    fun textBesideAPictureMovesAndThePictureStays() {
        paragraph("a", 1, 110f, 3, 72f, 340f)
        paragraph("b", 2, 160f, 4, 72f, 340f)   // ends at 202
        picture("picture", 363f, 100f, 523f, 280f)
        paragraph("c", 3, 320f, 3)               // across the page, 32 points below the picture
        // One line more: the text beside the picture goes down and still ends far above the
        // picture's foot. What is below the picture is where it is because of the picture,
        // and has no reason to move.
        val one = plan(1, 4)
        assertTrue(one.columns)
        assertEquals(14f, one.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "b3", "b4"), moved(one))
        // Eight lines more and the text beside the picture ends below it: now the paragraph
        // across the page has to make room.
        val eight = plan(1, 11)
        assertEquals(112f, eight.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "b3", "b4", "c1", "c2", "c3"), moved(eight))
    }

    @Test
    fun comingUpBesideAPictureTheTextBelowThePictureStaysWhereItIs() {
        paragraph("a", 1, 110f, 6, 72f, 340f)   // ends at 180
        paragraph("b", 2, 201f, 4, 72f, 340f)
        picture("picture", 363f, 100f, 523f, 290f)
        paragraph("c", 3, 330f, 3)               // across the page, 32 points below the picture
        paragraph("d", 4, 420f, 2)
        // five lines less: b comes up; c would stand on the picture, and d follows c
        val plan = plan(1, 1)
        assertTrue(plan.columns)
        assertEquals(-70f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2", "b3", "b4"), moved(plan))
        // One line less: c could come up without touching the picture, but it would stand
        // nearer to it than it did. It is where it is because of the picture – the text
        // beside the picture ends far above – so it stays.
        assertEquals(setOf("b1", "b2", "b3", "b4"), moved(plan(1, 5)))
    }

    @Test
    fun comingUpBesideAPictureTheTextBelowItComesAlongWhereItFollowedTheText() {
        paragraph("a", 1, 110f, 6, 72f, 340f)   // ends at 180
        paragraph("b", 2, 201f, 8, 72f, 340f)   // ends at 299, below the picture
        picture("picture", 363f, 100f, 523f, 250f)
        paragraph("c", 3, 320f, 3)               // across the page, a paragraph's space below b
        val all = (1..8).map { "b$it" }.toSet() + setOf("c1", "c2", "c3")
        // two lines less: c comes up with b and still stands 34 points below the picture
        val two = plan(1, 4)
        assertTrue(two.columns)
        assertEquals(-28f, two.shift, 0.001f)
        assertEquals(all, moved(two))
        // four lines less: it would stand 6 points below the picture, nearer than it stood
        // to the text above it – it stays, and the text beside the picture comes up alone
        assertEquals((1..8).map { "b$it" }.toSet(), moved(plan(1, 2)))
    }

    @Test
    fun textOnAPictureThatLiesAcrossTheCutIsLeftAlone() {
        picture("picture", 60f, 100f, 540f, 300f)
        paragraph("a", 1, 130f, 2, 80f, 500f)
        paragraph("b", 2, 180f, 2, 80f, 500f)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 3))
    }

    @Test
    fun aParagraphOnAPictureHasTheRoomThePictureGivesItAndNoMore() {
        // the picture reaches down to 300; the paragraph on it is the only text it carries
        picture("picture", 60f, 100f, 540f, 300f)
        paragraph("a", 1, 130f, 2, 80f, 500f)
        paragraph("after", 2, 340f, 2)
        // three lines more: they have room on the picture, and nothing has to make way
        val inside = plan(1, 5)
        assertTrue(inside.nothingMoves)
        assertEquals(0f, inside.shift, 0f)
        // the twelfth line would end 2.75 above the picture's edge: that is as near as it may come
        assertTrue(plan(1, 12).nothingMoves)
        // the thirteenth would stand on that edge. A picture is not made longer, and the
        // paragraph does not leave it by the foot
        assertEquals(FlowRefusal.FRAME_FULL, refusal(1, 13))
        // the same in a balloon, which is a path, but one that cannot be cut and pulled apart
        items.clear()
        box("balloon", 60f, 100f, 540f, 300f, slanted = floatArrayOf(100f, 300f))
        paragraph("a", 1, 130f, 2, 80f, 500f)
        paragraph("after", 2, 340f, 2)
        assertTrue(plan(1, 12).nothingMoves)
        assertEquals(FlowRefusal.FRAME_FULL, refusal(1, 13))
        // getting shorter on it is nobody's business
        assertTrue(plan(1, 1).nothingMoves)
    }

    @Test
    fun whatBeginsWithinTheLastLineOfTheParagraphLeavesItNoRoom() {
        // a signature that was put over the end of the paragraph: it begins four points above
        // the line the paragraph ends on, and it stays where it is
        paragraph("a", 1, 110f, 2)
        picture("signature", 100f, 120f, 220f, 170f)
        paragraph("b", 2, 200f, 2)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 3))
        // a box of straight lines that begins there is no better: it is not around the
        // paragraph, and nothing in it moves that it could grow with
        items.clear()
        paragraph("a", 1, 110f, 2)
        box("box", 100f, 120f, 220f, 170f)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 3))
        // one line less, or as many: nothing is asked of it, and nothing moves
        assertTrue(plan(1, 2).nothingMoves)
        assertTrue(plan(1, 1).nothingMoves)
    }

    @Test
    fun aTintBehindSomeWordsOfTheLastLineSaysNothing() {
        // from the top of the line to a point below its descenders, behind a few words
        paragraph("a", 1, 110f, 2)
        box("tint", 100f, 114f, 220f, 128f)
        paragraph("b", 2, 160f, 2)
        val plan = plan(1, 3)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals(setOf("b1", "b2"), moved(plan))
        assertEquals(emptySet<String>(), stretched(plan))
    }

    @Test
    fun aFrameOfStraightLinesIsNoNarrowerForTheParagraphThanForItsNeighbour() {
        // a row in a panel that ends four points below the last line of its taller cell. The
        // shorter cell may grow to that line: what is tight enough for one is so for the other
        box("panel", 72f, 96f, 523f, 144f)
        paragraph("a", 1, 112f, 1, 84f, 280f)
        paragraph("x", 2, 112f, 3, 300f, 511f)
        paragraph("after", 3, 180f, 2)
        val plan = plan(1, 3)
        assertTrue(plan.nothingMoves)
        // a line more than that, and the row grows: the panel with it
        val more = plan(1, 4)
        assertEquals(14f, more.shift, 0.001f)
        assertEquals(setOf("panel"), stretched(more))
        assertEquals(setOf("after1", "after2"), moved(more))
    }

    @Test
    fun aPictureBelowTheParagraphMovesLikeText() {
        paragraph("a", 1, 110f, 2)
        picture("picture", 72f, 150f, 300f, 250f)
        line("caption", 2, 264f, 72f, 300f, 9f)
        val plan = plan(1, 3)
        assertEquals(setOf("picture", "caption"), moved(plan))
        assertFalse(plan.columns)
    }

    @Test
    fun aFrameAroundTheParagraphAndWhatFollowsItGrows() {
        box("panel", 72f, 96f, 523f, 180f)
        paragraph("a", 1, 112f, 2, 84f, 511f)
        line("bank", 2, 160f, 84f, 300f)
        paragraph("after", 3, 210f, 2)
        val plan = plan(1, 3)
        assertEquals(setOf("bank", "after1", "after2"), moved(plan))
        assertEquals(setOf("panel"), stretched(plan))
        // and gets shorter with it
        val shorter = plan(1, 1)
        assertEquals(-14f, shorter.shift, 0.001f)
        assertEquals(setOf("panel"), stretched(shorter))
    }

    @Test
    fun aFrameWithRoundedCornersGrowsBetweenItsCornersOnly() {
        box("panel", 72f, 96f, 523f, 180f, slanted = floatArrayOf(96f, 102f, 174f, 180f))
        paragraph("a", 1, 112f, 2, 84f, 511f)
        line("bank", 2, 160f, 84f, 300f)
        assertEquals(setOf("panel"), stretched(plan(1, 3)))
    }

    @Test
    fun aShapeThatIsNotStraightWhereItWouldBeCutIsTreatedAsAPicture() {
        // an oval around the paragraph and the line below it: it cannot be made longer
        box("oval", 72f, 96f, 523f, 180f, slanted = floatArrayOf(96f, 180f))
        paragraph("a", 1, 112f, 2, 84f, 511f)
        line("inside", 2, 160f, 84f, 300f)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 3))
    }

    @Test
    fun aFrameThatWouldReachBelowThePartOfThePageThatIsInUseIsRefused() {
        box("panel", 72f, 96f, 523f, 770f)
        paragraph("a", 1, 112f, 2, 84f, 511f)
        line("bank", 2, 160f, 84f, 300f)
        assertEquals(FlowRefusal.FRAME_FULL, refusal(1, 3))
    }

    // ---------------------------------------------------------------------------------------------
    // What is in the way
    // ---------------------------------------------------------------------------------------------

    @Test
    fun otherTextAcrossTheLastLineOfTheParagraphIsRefused() {
        paragraph("a", 1, 110f, 2, 72f, 300f)
        // a paragraph that begins beside the second line and overlaps the first sideways
        paragraph("x", 2, 117f, 3, 250f, 523f)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 3))
    }

    @Test
    fun whatCannotMoveAndIsWhereTheLongerParagraphWouldGoIsRefused() {
        paragraph("a", 1, 110f, 2)
        line("stamp", 9, 150f, 72f, 200f, 9f).furniture = true
        paragraph("b", 2, 180f, 2)
        assertEquals(FlowRefusal.ENTANGLED, refusal(1, 4))
    }

    // ---------------------------------------------------------------------------------------------
    // What no longer fits on the page
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aParagraphThatGoesOnOnTheNextPageTakesAllThatIsBelowItAlong() {
        letter()
        paragraph("d", 4, 744f, 3) // 744, 758, 772: the page is full
        // "c" (214 to 256) gets forty lines: 214 + 39 x 14 = 760 is the last that fits above 772
        val request = goesOn(3, 40)
        val plan = FlowPlanner.plan(page(), request)
        assertEquals("as far as the paragraph goes on this page", 760f - 256f, plan.shift, 0.001f)
        assertEquals("all that is below it, however little", setOf("d1", "d2", "d3"), overflow(plan))
        assertEquals(setOf("d1", "d2", "d3"), moved(plan))
        // and also where nothing of it would have passed the last line by itself
        items.clear()
        letter()
        line("note", 4, 300f, 72f, 200f)
        val little = FlowPlanner.plan(page(), goesOn(3, 40))
        assertEquals(setOf("note"), overflow(little))
    }

    @Test
    fun aParagraphInAFrameOrAColumnDoesNotGoOnOnTheNextPage() {
        box("panel", 72f, 96f, 523f, 700f)
        paragraph("a", 1, 112f, 2, 84f, 511f)
        line("bank", 2, 160f, 84f, 300f)
        assertEquals("a frame is not cut in two", FlowRefusal.FRAME_FULL, refusalOf(goesOn(1, 48)))

        items.clear()
        article()
        assertEquals("a column goes on in the next column, which is not this paragraph's to take", FlowRefusal.COLUMN_FULL, refusalOf(goesOn(1, 48)))
    }

    @Test
    fun theLowerEndsOfTwoColumnsDoNotLeaveThePage() {
        // a paragraph across the page, and below it two columns that begin where the paragraphs
        // before them happened to end, down to the last line of the page
        paragraph("a", 1, 110f, 3)
        paragraph("l1_", 2, 170f, 20, 72f, 285f)   // 170 … 436
        paragraph("l2_", 3, 457f, 23, 72f, 285f)   // 457 … 765
        paragraph("r1_", 5, 170f, 12, 310f, 523f)  // 170 … 324
        paragraph("r2_", 6, 345f, 31, 310f, 523f)  // 345 … 765
        assertEquals(FlowRefusal.COLUMN_FULL, refusal(1, 4))
        // with room below them, they move like anything else
        assertEquals(14f, plan(1, 4, page(lastBaseline = 786f, lowestEdge = 800f)).shift, 0.001f)
    }

    @Test
    fun theLastRowsOfATableLeaveThePageTogether() {
        paragraph("a", 1, 110f, 3)
        fill("e", 2, 166f, 674f)
        // a list of prices without any lines: a label and a figure in every row
        for (i in 0 until 6) {
            line("item$i", 10 + i, 702f + 14f * i, 72f, 300f)
            line("price$i", 20 + i, 702f + 14f * i, 440f, 523f)
        }
        val plan = plan(1, 5) // two lines more: the rows at 758 and 772 no longer fit
        assertEquals(28f, plan.shift, 0.001f)
        assertEquals(setOf("item4", "price4", "item5", "price5"), overflow(plan))
    }

    @Test
    fun aTableWithLinesDownItIsNotPartedByTheEndOfThePage() {
        // A table that fills the page: a row every 28 points down to the last line, a rule
        // under each, and lines down it from top to bottom. The paragraph is one of its cells:
        // the lines down the table grow with its row – and would be left reaching down beside
        // a row that is gone.
        for (r in 0..24) {
            line("r${r}c1", 100 + r, 100f + 28f * r, 78f, 180f)
            line("r${r}c2", 200 + r, 100f + 28f * r, 336f, 380f)
            box("under$r", 72f, 106f + 28f * r, 523f, 106.5f + 28f * r)
        }
        for ((i, x) in floatArrayOf(72f, 330f, 523f).withIndex()) box("line$i", x - 0.25f, 85f, x + 0.25f, 778.5f)
        val roomy = FlowPage(595f, 842f, ArrayList(items), 772f, 800f)
        assertEquals(FlowRefusal.FRAME_FULL, refusal(101, 2, roomy))
        // on a page that has a line to spare the row is simply made taller
        val spare = FlowPage(595f, 842f, ArrayList(items), 786f, 800f)
        assertEquals(setOf("line0", "line1", "line2"), stretched(plan(101, 2, spare)))
        assertTrue(plan(101, 2, spare).overflow.isEmpty())

        // a small table, moved as a whole by a paragraph above it, leaves as a whole
        items.clear()
        paragraph("intro", 1, 60f, 1)
        table()
        val height = 772f - 170f
        for (item in items.filter { names[it] != "intro1" }) {
            // put the table at the foot of the page: its last line of text on the last line
            val moved = FlowItem(item.baseline + height, item.left, item.top + height, item.right, item.bottom + height, item.size, item.paragraph, item.path, item.slanted)
            names[moved] = names.remove(item)!!
            items[items.indexOf(item)] = moved
        }
        fill("e", 2, 88f, 665f)
        val plan = plan(1, 2)
        assertEquals(14f, plan.shift, 0.001f)
        assertTrue("nothing of it is made longer", plan.stretched.isEmpty())
        assertEquals("the line below the table no longer fits", setOf("total"), overflow(plan))
        // three lines more, and its last row no longer fits: the rule under that row goes
        // with it, the lines down the table touch the rule, and with them every row goes
        assertEquals(setOf("total"), overflow(plan(1, 3)))
        val two = plan(1, 4)
        assertTrue(overflow(two).containsAll(setOf("down0", "down1", "down2", "down3", "r1c1", "r2c3", "r3c1", "rule1", "rule3", "total")))
        assertEquals("all of the table", items.count { names[it] != "intro1" && !names[it]!!.startsWith("e") }, two.overflow.size)
    }

    @Test
    fun whatIsDrawnAsOneLeavesAsOne() {
        paragraph("a", 1, 110f, 3)
        // a box of four lines that touch at their corners, the lowest of them at the foot of the page
        box("top", 72f, 700f, 523f, 700.5f)
        box("left", 72f, 700f, 72.5f, 776f)
        box("right", 522.5f, 700f, 523f, 776f)
        box("bottom", 72f, 775.5f, 523f, 776f)
        paragraph("inside", 2, 720f, 3, 84f, 511f)
        paragraph("above", 3, 660f, 2)
        val moved = items.filter { it.paragraph != 1 }
        val out = FlowPlanner.overflowOf(page(), moved, 14f).map { names[it]!! }.toSet()
        // only "bottom" passes where content ends (780): the sides touch it, the top touches them
        assertEquals(setOf("top", "left", "right", "bottom", "inside1", "inside2", "inside3"), out)
        assertTrue(FlowPlanner.overflowOf(page(), moved, 3f).isEmpty())
    }

    @Test
    fun aPageInColumnsThatIsFullTakesNothingIn() {
        line("head", 9, 36f, 72f, 250f, 9f).furniture = true
        paragraph("l1_", 2, 72f, 20, 72f, 285f)    // 72 … 338
        paragraph("l2_", 3, 359f, 30, 72f, 285f)   // 359 … 765
        paragraph("r1_", 5, 72f, 12, 310f, 523f)   // 72 … 226
        paragraph("r2_", 6, 247f, 38, 310f, 523f)  // 247 … 765
        try {
            FlowPlanner.planIncoming(page(), 28f)
            fail("the lower ends of two columns would have to go on")
        } catch (e: FlowRefused) {
            assertEquals(FlowRefusal.COLUMN_FULL, e.why)
        }
        // nothing comes in, nothing is planned
        assertTrue(FlowPlanner.planIncoming(page(), 0f).nothingMoves)
    }

    // ---------------------------------------------------------------------------------------------
    // A page that takes in what the page before it could not hold
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aPageThatTakesInLinesMovesItsTextDownAndPassesOnWhatNoLongerFits() {
        line("head", 9, 36f, 72f, 250f, 9f).furniture = true
        paragraph("a", 1, 72f, 3)
        fill("c", 3, 128f, 702f)
        paragraph("b", 2, 730f, 4)
        line("page number", 8, 806f, 280f, 315f, 9f).furniture = true
        val plan = FlowPlanner.planIncoming(page(), 28f)
        assertEquals(28f, plan.shift, 0.001f)
        assertEquals("all the text of the page", items.size - 2, plan.moved.size)
        assertTrue(moved(plan).containsAll(setOf("a1", "a2", "a3", "c1", "c42", "b1", "b2", "b3", "b4")))
        assertEquals(setOf("b3", "b4"), overflow(plan))
    }

    @Test
    fun aPageThatTakesLinesInUsesUpItsWhiteSpaceToo() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 400f)
        line("signed", 7, 772f, 72f, 110f)
        val plan = FlowPlanner.planIncoming(page(), 28f)
        assertEquals(28f, plan.shift, 0.001f)
        assertTrue("nothing has to go on", plan.overflow.isEmpty())
        assertEquals(setOf("signed"), held(plan))
        assertFalse("signed" in moved(plan))
        assertTrue(moved(plan).containsAll(setOf("a1", "b1")))

        // White space above everything the page has is where what comes in goes: that is
        // not room to spare.
        items.clear()
        paragraph("late", 1, 300f, 3)
        fill("b", 2, 352f, 772f) // … 744, 758, 772
        val low = FlowPlanner.planIncoming(page(), 28f)
        assertTrue(low.held.isEmpty())
        assertEquals(setOf("b30", "b31"), overflow(low))
    }

    // ---------------------------------------------------------------------------------------------
    // What stands at the foot of a page
    // ---------------------------------------------------------------------------------------------

    /** The letter, which ends at 256, and on the last line of the page a line to sign on. */
    private fun signedLetter() {
        letter()
        line("signed", 7, 772f, 72f, 110f)
        box("line", 116f, 773.75f, 300f, 774.25f)
    }

    @Test
    fun whiteSpaceIsUsedUpBeforeAnythingLeavesThePage() {
        signedLetter()
        val plan = plan(1, 5)
        assertEquals(28f, plan.shift, 0.001f)
        assertEquals("the text comes down", setOf("b1", "b2", "rule", "c1", "c2", "c3", "c4"), moved(plan))
        assertTrue("nothing leaves the page", plan.overflow.isEmpty())
        assertEquals("what stands at the foot stays there", setOf("signed", "line"), held(plan))

        // … as long as an empty line is left above it. The text ends at 256 (its lower edge at
        // 258.31), the label begins at 764.08: 505.77 of white, of which 11 are to stay.
        val far = plan(1, 3 + 35)
        assertEquals(490f, far.shift, 0.001f)
        assertEquals(setOf("signed", "line"), held(far))
        assertTrue(far.overflow.isEmpty())
        // One line more, and it has to go.
        val over = plan(1, 3 + 36)
        assertTrue(over.held.isEmpty())
        assertEquals(setOf("signed", "line"), overflow(over))
        assertTrue(moved(over).containsAll(setOf("c4", "signed", "line")))
    }

    @Test
    fun theLowestWhiteSpaceIsTheOneThatIsUsed() {
        // text, white space, a block of text, white space, and the line to sign on
        paragraph("a", 1, 110f, 3)
        paragraph("b", 2, 300f, 4)
        line("signed", 7, 772f, 72f, 110f)
        val plan = plan(1, 5)
        assertEquals("the block between comes down with the text", setOf("b1", "b2", "b3", "b4"), moved(plan))
        assertEquals(setOf("signed"), held(plan))
        assertTrue(plan.overflow.isEmpty())
    }

    @Test
    fun theSpaceBetweenParagraphsIsNotWhiteSpaceToUseUp() {
        // A page that is full. Before its last paragraph there are two empty lines: that is
        // how the text is set, not room that is to spare.
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 688f)
        paragraph("c", 3, 730f, 4) // 730 … 772
        val plan = plan(1, 4)
        assertTrue(plan.held.isEmpty())
        assertEquals(setOf("c4"), overflow(plan))

        // Three empty lines are white space – as long as one of them is left.
        items.clear()
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 674f)
        paragraph("c", 3, 730f, 4)
        val one = plan(1, 4)
        assertEquals(setOf("c1", "c2", "c3", "c4"), held(one))
        assertTrue(one.overflow.isEmpty())
        assertFalse("c1" in moved(one))
        val three = plan(1, 6)
        assertTrue("three lines more would leave none", three.held.isEmpty())
        assertEquals(setOf("c2", "c3", "c4"), overflow(three))
    }

    @Test
    fun aFrameThatGrowsComesDownTowardsWhatIsHeldLikeTheTextInIt() {
        // the paragraph stands in a panel that reaches a good way below its last line
        box("panel", 66f, 586f, 529f, 650f)
        paragraph("a", 1, 600f, 3) // 600 … 628
        line("signed", 7, 772f, 72f, 110f)
        val plan = plan(1, 10)
        assertEquals(98f, plan.shift, 0.001f)
        assertEquals(setOf("panel"), stretched(plan))
        assertEquals("the panel ends at 748, the label begins at 764.08", setOf("signed"), held(plan))
        // One line more: the text would still be two lines above the label, the panel no more than two points.
        val more = plan(1, 11)
        assertTrue(more.held.isEmpty())
        assertEquals(setOf("signed"), overflow(more))
    }

    @Test
    fun whenTheParagraphItselfGoesOnEverythingBelowItGoesWithIt() {
        signedLetter()
        // the last paragraph of the letter gets more lines than the page has room for: 40 of them stand on it
        val plan = FlowPlanner.plan(page(), goesOn(3, 40))
        assertTrue(plan.held.isEmpty())
        assertEquals(setOf("signed", "line"), overflow(plan))
    }

    @Test
    fun whatStandsInTheMarginAtTheFootStaysAndIsInNobodysWay() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 758f) // 46 lines, and room for one more
        // initials beside the last line of the page and below it
        val initials = picture("initials", 480f, 768f, 540f, 796f)
        initials.furniture = true
        // Something that stays where the text is to go stops it …
        assertEquals(FlowRefusal.ENTANGLED, refusal(2, 47))
        // … but not what stands in the margin: the last line of a page may stand beside it.
        initials.margin = true
        val grown = plan(2, 47)
        assertTrue(grown.nothingMoves)
        assertEquals(14f, grown.shift, 0.001f)
        // It neither moves nor leaves the page when the text above it does.
        val one = plan(1, 4)
        assertFalse("initials" in moved(one))
        assertTrue(one.overflow.isEmpty())
        val two = plan(1, 5)
        assertEquals(setOf("b46"), overflow(two))
        assertTrue(two.held.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------
    // A label and what stands under it
    // ---------------------------------------------------------------------------------------------

    @Test
    fun aBoxThatHasToLeaveTakesTheLabelItStandsUnderAlong() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 646f)
        line("remarks", 3, 668f, 72f, 130f)
        // the box for them reaches down to where the content of the page ends (780)
        box("box", 72f, 680f, 523f, 778f)
        // One line more: the label would still have room (682), the box has none.
        val plan = plan(1, 4)
        assertEquals(14f, plan.shift, 0.001f)
        assertEquals("the label goes with its box", setOf("remarks", "box"), overflow(plan))
        assertTrue(plan.held.isEmpty())
        assertTrue("the text above stays on the page", "b38" in moved(plan) && "b38" !in overflow(plan))
    }

    @Test
    fun linesToWriteOnLeaveThePageTogetherAndTheirLabelWithThem() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 674f)
        line("notes", 3, 696f, 72f, 110f)
        // three lines to write on, 30 apart; the lowest has no room to go down
        box("line1", 72f, 715.75f, 523f, 716.25f)
        box("line2", 72f, 745.75f, 523f, 746.25f)
        box("line3", 72f, 775.75f, 523f, 776.25f)
        val plan = plan(1, 4)
        assertEquals("not the lowest line alone", setOf("notes", "line1", "line2", "line3"), overflow(plan))
        assertFalse("b40" in overflow(plan))

        // Under running text there is no label: the lines still leave together.
        items.clear()
        names.clear()
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 696f)
        box("line1", 72f, 715.75f, 523f, 716.25f)
        box("line2", 72f, 745.75f, 523f, 746.25f)
        box("line3", 72f, 775.75f, 523f, 776.25f)
        assertEquals(setOf("line1", "line2", "line3"), overflow(plan(1, 4)))
    }

    @Test
    fun aSignatureUnderTheClosingOfALetterTakesTheClosingAlong() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 674f)
        // "Yours faithfully," and "for the committee", and the signature right under them
        paragraph("closing", 3, 696f, 2, 72f, 200f)
        picture("signature", 80f, 720f, 200f, 776f)
        val plan = plan(1, 4)
        assertEquals(setOf("closing1", "closing2", "signature"), overflow(plan))
        assertFalse("b40" in overflow(plan))
    }

    @Test
    fun aPictureUnderRunningTextLeavesByItself() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 716f)
        // right under the last line of a long paragraph: that line is no label
        picture("figure", 80f, 726f, 300f, 776f)
        val plan = plan(1, 4)
        assertEquals(setOf("figure"), overflow(plan))
        // nor is a label taken along that stands further up than an empty line
        items.clear()
        names.clear()
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 660f)
        line("caption", 3, 682f, 72f, 200f)
        picture("figure", 80f, 712f, 300f, 776f)
        assertEquals(setOf("figure"), overflow(plan(1, 4)))
    }

    @Test
    fun theRuleUnderTheLastRowLeavesWithItsRowAndTheRuleAboveItStays() {
        paragraph("a", 1, 72f, 3)
        fill("b", 2, 128f, 646f)
        // three rows of two cells with a rule under each and no lines down the table
        for (k in 0..2) {
            val y = 674f + 36f * k
            line("item$k", 10 + 2 * k, y, 72f, 300f)
            line("price$k", 11 + 2 * k, y, 420f, 523f)
            box("rule$k", 72f, y + 20f, 523f, y + 20.5f)
        }
        // One line more: the last row would have room (760), the rule under it (780.5) has not.
        val plan = plan(1, 4)
        assertEquals(setOf("item2", "price2", "rule2"), overflow(plan))
        assertTrue("rule1" in moved(plan))
    }
}
