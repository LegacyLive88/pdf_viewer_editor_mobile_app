package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Locale

/**
 * A paragraph that is changed where it stands – nothing on the page being moved for it – has
 * only the room that is there. Other text ends that room, and so does everything else:
 *  - what is drawn under the paragraph: a rule, a picture;
 *  - what is drawn around it or behind it: a panel, a frame, the grid of a table, a balloon,
 *    a picture it stands on – at the lower side of that;
 *  - what lies on the page as a piece of the document: the field of a form, a stamp;
 *  - beside a single line: a field, as well as what is drawn.
 *
 * Text that would not fit in the room is set smaller (down to six tenths of its size), as it
 * always was where other text was in the way.
 *
 * What does *not* end the room: the underline of the paragraph's own last line, a tint behind
 * some of its words, the lines down a table, the icon of a note, a link.
 *
 * The document, `room.pdf`, is made for this by `tools/make_fixtures.py`: every paragraph in
 * it begins with a word of its own and has two lines of Helvetica 11 on 14. The heights used
 * here are those the document is written with (the page is 792 high; what is at y there is
 * at 792 − y here).
 *
 * This way of editing is what `reflow = false` asks for, and what is done wherever moving the
 * text below is refused – for one, for a paragraph that reads up the page.
 *
 * One test uses a page of `flow_odd.pdf` instead: a page that is shown turned by a quarter.
 */
@RunWith(RobolectricTestRunner::class)
class ParagraphRoomTest : FlowTestBase() {

    private val pages = 5

    private fun topOf(p: ParagraphInfo): Float = p.quads.minOf { it.top }
    private fun bottomOf(p: ParagraphInfo): Float = p.quads.maxOf { it.bottom }
    private fun leftOf(p: ParagraphInfo): Float = p.quads.minOf { it.left }
    private fun rightOf(p: ParagraphInfo): Float = p.quads.maxOf { it.right }

    /** The words of each line of a paragraph, as the page gives them. */
    private fun linesOf(s: PdfSession, p: ParagraphInfo): List<List<String>> {
        val words = s.wordBoxes(p.pageIndex)
        return p.quads.map { line ->
            words.filter { (_, q) -> line.contains((q.left + q.right) / 2f, (q.top + q.bottom) / 2f) }.map { it.first }
        }
    }

    /**
     * The paragraph's text made longer by [lines] lines: the words of its first line, without
     * the first of them, put in again that many times behind that line. Each time that is a
     * line's worth of words less one – which can be set as one line more, and which the line
     * the paragraph ends on, more than half full, cannot take up.
     */
    private fun longer(s: PdfSession, p: ParagraphInfo, lines: Int): String {
        val all = linesOf(s, p)
        val out = ArrayList<String>(all[0])
        repeat(lines) { out.addAll(all[0].drop(1)) }
        for (i in 1 until all.size) out.addAll(all[i])
        return out.joinToString(" ")
    }

    private class Edit(val result: ParagraphEditResult, val before: ParagraphInfo, val after: ParagraphInfo)

    /**
     * Changes the paragraph that begins with [marker] and demands that the new words are on
     * the page and that everything else on it – every other word, and all that is drawn – is
     * exactly where it was.
     */
    private fun edit(s: PdfSession, page: Int, marker: String, text: String, reflow: Boolean = false, count: Int = pages): Edit {
        val p = paragraphWith(s, page, marker)
        val before = record(s, page)
        val lying = annotationCounts(s.currentFile, 0 until count)
        val result = s.replaceParagraph(p, text, reflow = reflow)
        assertTrue("$marker: changed", result.changed)
        assertTrue("$marker: ${result.flow}", result.flow != TextFlow.MOVED)
        assertEquals("$marker: nothing moved", 0f, result.movedBy, 0f)
        assertEquals("$marker: no page added", -1, result.pageAdded)
        val after = record(s, page)
        assertEquals("$marker: the new words", wordsOf(text), assertFlowed(before, after, p, 0f, nothing))
        assertEquals("$marker: what lies on the pages", lying, annotationCounts(s.currentFile, 0 until count))
        return Edit(result, p, paragraphWith(s, page, marker))
    }

    private fun assertFullSize(what: String, e: Edit, lines: Int) {
        assertEquals("$what: the size of the type", 1f, e.result.fontScale, 0.001f)
        assertFalse("$what: overflowed", e.result.overflowed)
        assertEquals("$what: lines", lines, e.result.lineCount)
        assertEquals("$what: lines on the page", lines, e.after.quads.size)
    }

    private fun assertSmaller(what: String, e: Edit) {
        assertTrue("$what: the type should be smaller, it is at ${e.result.fontScale}", e.result.fontScale < 0.999f)
        assertTrue("$what: no smaller than six tenths", e.result.fontScale >= 0.6f - 0.001f)
        assertFalse("$what: it has to fit", e.result.overflowed)
        assertEquals("$what: the size the page gives", e.before.fontSize * e.result.fontScale, e.after.fontSize, 0.06f)
    }

    /**
     * For the cross check: the only part of [page] that may look different – from the top of
     * the paragraph to [bottom], which is where what is under it begins. (The check allows
     * six points around what it is given; they are taken off here, so that what it allows
     * ends half a point above [bottom].)
     */
    private fun room(page: Int, p: ParagraphInfo, bottom: Float, right: Float = 0f): String {
        val to = if (right > 0f) right - 6.5f else 546f
        return String.format(Locale.US, "%d:%.2f,%.2f,%.2f,%.2f", page, leftOf(p) - 4f, topOf(p) - 4f, to, bottom - 6.5f)
    }

    private fun others(vararg page: Int): List<Int> = (0 until pages).filter { it !in page }

    // ---------------------------------------------------------------------------------------------

    @Test
    fun aParagraphTakesTheRoomAboveARuleAPictureOrABarAndStopsThere() {
        val original = fixture("room.pdf")
        val s = open(original)
        // the rule is drawn at 684 with a line of 0.75, the picture begins at 564, the bar at 444
        val under = linkedMapOf("Ruled" to 792f - 684f - 0.375f, "Pictured" to 792f - 564f, "Barred" to 792f - 444f)
        val drawn = s.graphicBoxes(0)
        val areas = ArrayList<String>()
        val said = ArrayList<String>()
        for ((marker, top) in under) {
            assertTrue("$marker: something is drawn at $top", drawn.any { kotlin.math.abs(it[2] - top) < 0.01f })
            val p = paragraphWith(s, 0, marker)
            assertEquals(2, p.quads.size)
            val one = longer(s, p, 1)
            val two = longer(s, p, 2)

            // a line more: there is room for it
            val first = edit(s, 0, marker, one)
            assertFullSize("$marker, a line more", first, 3)
            assertTrue("$marker: clear of what is under it", bottomOf(first.after) <= top - 2f)

            // two lines more: there is none – without the rule the next text would be far enough
            val second = edit(s, 0, marker, two)
            assertSmaller("$marker, two lines more", second)
            assertTrue("$marker ends at ${bottomOf(second.after)}, what is under it begins at $top", bottomOf(second.after) <= top - 1f)
            assertEquals("$marker: where it begins", topOf(p), topOf(second.after), 2.5f)
            areas.add(room(0, p, top))
            said.add(two)
        }
        assertEquals(drawn.map { it.toList() }, s.graphicBoxes(0).map { it.toList() })

        val again = reopen(s.currentFile)
        for (text in said) assertTrue(text, again.paragraphTexts(0).contains(text))
        publish("under", s.currentFile, pages, mustContain = mapOf(0 to said), untouchedPrefixOf = original,
            changedAreas = areas, unchangedPages = others(0))

        // and back, step by step, to the file that was opened
        repeat(6) { assertNotNull(s.undo()) }
        assertSame(original, s.currentFile)
    }

    @Test
    fun whatIsTheParagraphsOwnEndsNoRoom() {
        val original = fixture("room.pdf")
        val s = open(original)
        // the underline of its last line, a tint behind some of its words, lines down the page
        // beside it, the icon of a note under it, a link under it: two lines more, at full size
        val cases = listOf(0 to "Underlined", 0 to "Marked", 1 to "Lined", 2 to "Noted", 2 to "Linked")
        val said = HashMap<Int, ArrayList<String>>()
        val areas = ArrayList<String>()
        for ((page, marker) in cases) {
            val p = paragraphWith(s, page, marker)
            val text = longer(s, p, 2)
            val e = edit(s, page, marker, text)
            assertFullSize(marker, e, 4)
            assertEquals("$marker: lines 14 apart", bottomOf(p) + 28f, bottomOf(e.after), 0.6f)
            said.getOrPut(page) { ArrayList() }.add(text)
            areas.addAll(areasOf(p, e.after))
        }
        // the note and the link are where they were, and what they are
        assertEquals(listOf(Quad(72f, 332f, 92f, 332f, 92f, 352f, 72f, 352f)), annotationBoxes(s.currentFile, 2, "Text"))
        assertEquals(listOf(Quad(72f, 522f, 300f, 522f, 300f, 552f, 72f, 552f)), annotationBoxes(s.currentFile, 2, "Link"))
        publish("own", s.currentFile, pages, mustContain = said, untouchedPrefixOf = original,
            changedAreas = areas, unchangedPages = others(0, 1, 2), links = listOf("2>uri"))
    }

    @Test
    fun aParagraphStaysInItsPanelItsFrameItsCellAndItsBalloon() {
        val original = fixture("room.pdf")
        val s = open(original)
        val drawn = s.graphicBoxes(1)

        // name, lines more that fit, the height at which its room ends: the lower edge of the
        // panel (684); the lower side of the frame (566, a line of 0.75); the rule under the
        // row of the table (404, a line of 0.5) – the grid is one path, which reaches far
        // below that; the lowest point of the oval (250, a line of 0.75)
        class Case(val marker: String, val fits: Int, val ends: Float)
        val cases = listOf(
            Case("Panelled", 1, 792f - 684f),
            Case("Framed", 0, 792f - 566f - 0.375f),
            Case("Celled", 1, 792f - 404f - 0.25f),
            Case("Ballooned", 2, 792f - 250f - 0.375f),
        )
        val areas = ArrayList<String>()
        val said = ArrayList<String>()
        for (c in cases) {
            val p = paragraphWith(s, 1, c.marker)
            assertEquals(c.marker, 2, p.quads.size)
            val fitting = longer(s, p, c.fits)
            val more = longer(s, p, c.fits + 1)
            if (c.fits > 0) {
                val e = edit(s, 1, c.marker, fitting)
                assertFullSize("${c.marker}, ${c.fits} more", e, 2 + c.fits)
                assertTrue("${c.marker}: inside", bottomOf(e.after) <= c.ends - 2f)
            }
            val e = edit(s, 1, c.marker, more)
            assertSmaller("${c.marker}, ${c.fits + 1} more", e)
            assertTrue("${c.marker} ends at ${bottomOf(e.after)}, its room at ${c.ends}", bottomOf(e.after) <= c.ends - 1f)
            // sideways it is where it was: no wider than its two lines were
            assertTrue("${c.marker}: to the right", rightOf(e.after) <= rightOf(p) + 0.5f)
            areas.add(room(1, p, c.ends, right = rightOf(p) + 8f))
            said.add(more)
        }
        // the cell beside it, and the row under it, are read as they were
        assertTrue(s.paragraphTexts(1).any { it.startsWith("Neighbour is a paragraph") })
        assertTrue(s.paragraphTexts(1).containsAll(listOf("Second row, left", "Second row, right")))
        assertEquals(drawn.map { it.toList() }, s.graphicBoxes(1).map { it.toList() })

        publish("around", s.currentFile, pages, mustContain = mapOf(1 to said + listOf("Second row, left", "A line under the frame.")),
            untouchedPrefixOf = original, changedAreas = areas, unchangedPages = others(1))
    }

    @Test
    fun aParagraphStopsAtAFieldOfTheFormAndAtAStamp() {
        val original = fixture("room.pdf")
        val s = open(original)
        // the field begins at 684, the stamp at 564
        val under = linkedMapOf("Fielded" to 792f - 684f, "Stamped" to 792f - 564f)
        assertEquals(under["Fielded"]!!, annotationBoxes(original, 2, "Widget")[0].top, 0.01f)
        assertEquals(under["Stamped"]!!, annotationBoxes(original, 2, "Stamp")[0].top, 0.01f)
        val areas = ArrayList<String>()
        val said = ArrayList<String>()
        for ((marker, top) in under) {
            val p = paragraphWith(s, 2, marker)
            val one = longer(s, p, 1)
            val two = longer(s, p, 2)
            val first = edit(s, 2, marker, one)
            assertFullSize("$marker, a line more", first, 3)
            assertTrue("$marker: clear of what lies under it", bottomOf(first.after) <= top - 2f)
            val second = edit(s, 2, marker, two)
            assertSmaller("$marker, two lines more", second)
            assertTrue("$marker ends at ${bottomOf(second.after)}, what lies under it begins at $top", bottomOf(second.after) <= top - 1f)
            areas.add(room(2, p, top))
            said.add(two)
        }
        assertEquals(annotationBoxes(original, 2, "Widget"), annotationBoxes(s.currentFile, 2, "Widget"))
        assertEquals(annotationBoxes(original, 2, "Stamp"), annotationBoxes(s.currentFile, 2, "Stamp"))
        publish("lying", s.currentFile, pages, mustContain = mapOf(2 to said), untouchedPrefixOf = original,
            changedAreas = areas, unchangedPages = others(2), fields = listOf("answer", "applicant"))
    }

    @Test
    fun aLabelDoesNotRunUnderTheFieldBesideIt() {
        val original = fixture("room.pdf")
        val s = open(original)
        val field = annotationBoxes(original, 2, "Widget")[1]
        assertEquals(180f, field.left, 0.01f)
        val p = paragraphWith(s, 2, "Applicant")
        assertEquals("Applicant name", p.text)
        assertEquals(1, p.quads.size)
        // the label and the field are at one height
        assertTrue(field.top < bottomOf(p) && field.bottom > topOf(p))

        val text = "Applicant name as it stands in the passport"
        val e = edit(s, 2, "Applicant", text)
        // it is broken where the field begins, and goes on under itself
        assertEquals(1f, e.result.fontScale, 0.001f)
        assertFalse(e.result.overflowed)
        assertTrue("lines: ${e.result.lineCount}", e.result.lineCount >= 2)
        assertTrue("the label reaches ${rightOf(e.after)}, the field begins at ${field.left}", rightOf(e.after) <= field.left - 3f)
        assertEquals(leftOf(p), leftOf(e.after), 0.5f)
        assertEquals("lines 14 apart, like the paragraphs around it", 14f * (e.result.lineCount - 1), bottomOf(e.after) - bottomOf(p), 0.6f)

        publish("label", s.currentFile, pages, mustContain = mapOf(2 to listOf("as it stands in the")), untouchedPrefixOf = original,
            changedAreas = listOf(room(2, p, bottomOf(e.after) + 8f, right = field.left)), unchangedPages = others(2),
            fields = listOf("answer", "applicant"))
    }

    @Test
    fun aHeadingOnATintStaysOnIt() {
        val original = fixture("room.pdf")
        val s = open(original)
        // the tint: from 72 to 300 across, from 150 up to 176
        val p = paragraphWith(s, 2, "Shaded")
        assertEquals("Shaded heading", p.text)
        val text = "Shaded heading that is longer than its tint is"
        val e = edit(s, 2, "Shaded", text)
        // it would be two lines at its size, and the tint has room for one
        assertSmaller("the heading", e)
        assertEquals(1, e.result.lineCount)
        assertTrue("it reaches ${rightOf(e.after)}", rightOf(e.after) <= 300f - 3f)
        assertTrue("it ends at ${bottomOf(e.after)}", bottomOf(e.after) <= 792f - 150f - 1f)
        assertEquals("on the line it stood on", bottomOf(p), bottomOf(e.after), 1.2f)
        publish("tint", s.currentFile, pages, mustContain = mapOf(2 to listOf(text)), untouchedPrefixOf = original,
            changedAreas = listOf(String.format(Locale.US, "2:%.2f,%.2f,%.2f,%.2f", 78.5f, 622.5f, 293.5f, 635.5f)),
            unchangedPages = others(2))
    }

    @Test
    fun aParagraphThatReadsUpThePageStopsAtTheRuleBesideIt() {
        val original = fixture("room.pdf")
        // the rule runs up the page at 136, a line of 0.75; the lines of the paragraph follow
        // one another towards it
        val rule = 136f - 0.375f
        for (reflow in listOf(false, true)) {
            val s = open(original)
            val p = paragraphWith(s, 3, "Sideways")
            assertEquals(2, p.quads.size)
            assertTrue("it reads up the page", p.quads[0].y1 > p.quads[0].y2 + 50f)
            val one = longer(s, p, 1)
            val two = longer(s, p, 2)

            val first = edit(s, 3, "Sideways", one, reflow)
            assertFullSize("a line more", first, 3)
            assertTrue("clear of the rule: ${rightOf(first.after)}", rightOf(first.after) <= rule - 2f)
            // where moving was asked for, it is refused for text like this, and says so
            assertEquals(TextFlow.LEFT_IN_PLACE, first.result.flow)
            assertEquals(if (reflow) FlowObstacle.NOT_BODY_TEXT else FlowObstacle.SWITCHED_OFF, first.result.flowObstacle)

            val second = edit(s, 3, "Sideways", two, reflow)
            assertSmaller("two lines more", second)
            assertTrue("it reaches ${rightOf(second.after)}, the rule is at $rule", rightOf(second.after) <= rule - 1f)
            assertEquals("where it begins", leftOf(p), leftOf(second.after), 2.5f)
            if (reflow) {
                publish("sideways", s.currentFile, pages, mustContain = mapOf(3 to listOf(two)), untouchedPrefixOf = original,
                    changedAreas = listOf(String.format(Locale.US, "3:%.2f,%.2f,%.2f,%.2f", leftOf(p) - 4f, topOf(p) - 4f, rule - 6.5f, bottomOf(p) + 4f)),
                    unchangedPages = others(3))
            }
        }
    }

    @Test
    fun onAPageThatIsShownTurnedTheRoomEndsWhereTheReaderSeesTheRule() {
        // flow_odd.pdf, page 2, is shown turned by a quarter: what reads across the screen is
        // written up the sheet, and the rule under its second paragraph is a line up the sheet
        // at x = 196 – which the reader sees across the page, 196 from its top
        val original = fixture("flow_odd.pdf")
        val s = open(original)
        val rule = 196f - 0.25f
        val drawn = s.graphicBoxes(1)
        assertTrue("the rule as it is shown", drawn.any { kotlin.math.abs(it[2] - rule) < 0.01f && it[3] - it[1] > 600f })
        val p = paragraphWith(s, 1, "Cedar:")
        assertEquals(2, p.quads.size)
        assertTrue("it reads across the page as it is shown", p.quads[0].x2 > p.quads[0].x1 + 300f)
        // the next text begins well below the rule: but for the rule, two lines more would have room
        assertTrue(topOf(paragraphWith(s, 1, "Dogwood:")) > rule + 14f)
        val one = longer(s, p, 1)
        val two = longer(s, p, 2)

        val first = edit(s, 1, "Cedar:", one, count = 3)
        assertFullSize("a line more", first, 3)
        assertTrue("clear of the rule: ${bottomOf(first.after)}", bottomOf(first.after) <= rule - 2f)

        val second = edit(s, 1, "Cedar:", two, count = 3)
        assertSmaller("two lines more", second)
        assertTrue("it ends at ${bottomOf(second.after)}, the rule is at $rule", bottomOf(second.after) <= rule - 1f)
        assertEquals("where it begins", topOf(p), topOf(second.after), 2.5f)
        assertEquals(drawn.map { it.toList() }, s.graphicBoxes(1).map { it.toList() })

        publish("turned", s.currentFile, 3, mustContain = mapOf(1 to listOf(two, "Birch:", "Dogwood:")), untouchedPrefixOf = original,
            changedAreas = listOf(String.format(Locale.US, "1:%.2f,%.2f,%.2f,%.2f", leftOf(p) - 4f, topOf(p) - 4f, 696f, rule - 6.5f)),
            unchangedPages = listOf(0, 2))
    }

    @Test
    fun aParagraphOnAPictureGoesAsFarAsThePictureDoes() {
        val original = fixture("room.pdf")
        // the picture reaches from 740 down to 600
        val edge = 792f - 600f
        // with moving switched off, and with moving asked for: a picture cannot be made longer,
        // so that moving is refused where the paragraph would leave the picture by its foot
        for (reflow in listOf(false, true)) {
            val s = open(original)
            val p = paragraphWith(s, 3, "Photographed")
            assertEquals(2, p.quads.size)
            assertTrue(s.graphicBoxes(3).any { it[0] == 1f && kotlin.math.abs(it[4] - edge) < 0.01f && it[2] < topOf(p) })
            val two = longer(s, p, 2)
            val long = longer(s, p, 10)

            // standing on a picture is no hindrance: two lines more, at full size
            val first = edit(s, 3, "Photographed", two, reflow)
            assertFullSize("two lines more", first, 4)
            assertEquals(if (reflow) TextFlow.NOT_NEEDED else TextFlow.LEFT_IN_PLACE, first.result.flow)

            // nine lines have room on it; twelve are set smaller, and none of them below it –
            // although the next text is far below
            val second = edit(s, 3, "Photographed", long, reflow)
            assertSmaller("ten lines more", second)
            assertTrue("it ends at ${bottomOf(second.after)}, the picture at $edge", bottomOf(second.after) <= edge - 1f)
            assertEquals(TextFlow.LEFT_IN_PLACE, second.result.flow)
            assertEquals(if (reflow) FlowObstacle.FRAME_FULL else FlowObstacle.SWITCHED_OFF, second.result.flowObstacle)
            if (reflow) {
                publish("picture", s.currentFile, pages, mustContain = mapOf(3 to listOf(long)), untouchedPrefixOf = original,
                    changedAreas = listOf(room(3, p, edge, right = 540f)), unchangedPages = others(3))
            }
        }
    }

    @Test
    fun aPictureThatBeginsWithinTheLastLineLeavesNoRoom() {
        val original = fixture("room.pdf")
        // the picture begins at 470, four points above the line the paragraph ends on
        val top = 792f - 470f
        for (reflow in listOf(false, true)) {
            val s = open(original)
            val p = paragraphWith(s, 3, "Signed")
            assertEquals(2, p.quads.size)
            assertTrue("the picture begins within the last line", top > p.quads[1].top && top < p.quads[1].bottom)
            val text = longer(s, p, 1)
            val e = edit(s, 3, "Signed", text, reflow)
            assertSmaller("a line more", e)
            assertEquals("as many lines as it had", 2, e.result.lineCount)
            assertTrue("no lower than it was: ${bottomOf(e.after)}, was ${bottomOf(p)}", bottomOf(e.after) <= bottomOf(p) + 0.6f)
            // where moving was asked for it is refused: there is no saying what is below a
            // paragraph that something lies across the end of
            assertEquals(TextFlow.LEFT_IN_PLACE, e.result.flow)
            assertEquals(if (reflow) FlowObstacle.ENTANGLED else FlowObstacle.SWITCHED_OFF, e.result.flowObstacle)
            if (reflow) {
                publish("signed", s.currentFile, pages, mustContain = mapOf(3 to listOf(text)), untouchedPrefixOf = original,
                    changedAreas = areasOf(p), unchangedPages = others(3))
            }
        }
    }

    @Test
    fun whereMovingIsAskedForABalloonIsNotLeftByItsFootEither() {
        val original = fixture("room.pdf")
        val s = open(original)
        val ends = 792f - 250f - 0.375f
        val p = paragraphWith(s, 1, "Ballooned")
        val two = longer(s, p, 2)
        val three = longer(s, p, 3)
        // two lines more have room in it: nothing has to move for them
        val inside = edit(s, 1, "Ballooned", two, reflow = true)
        assertFullSize("two lines more", inside, 4)
        assertEquals(TextFlow.NOT_NEEDED, inside.result.flow)
        // a third has not, and an oval is not made longer: the paragraph is changed where it stands
        val beyond = edit(s, 1, "Ballooned", three, reflow = true)
        assertSmaller("three lines more", beyond)
        assertEquals(TextFlow.LEFT_IN_PLACE, beyond.result.flow)
        assertEquals(FlowObstacle.FRAME_FULL, beyond.result.flowObstacle)
        assertTrue("it ends at ${bottomOf(beyond.after)}, the balloon at $ends", bottomOf(beyond.after) <= ends - 1f)
        // the line under the balloon is where it was (edit() has looked at every word): said once more, by name
        assertTrue(s.paragraphTexts(1).contains("A line under the balloon."))
    }

    @Test
    fun whatHasNoRoomAtAllIsSetAtTheSmallestSizeAndSaysSo() {
        val s = open("room.pdf")
        // the frame is tight; five lines more cannot be made to fit above its lower side
        val p = paragraphWith(s, 1, "Framed")
        val e = edit(s, 1, "Framed", longer(s, p, 5))
        assertEquals(0.6f, e.result.fontScale, 0.001f)
        assertTrue("it is said that it does not fit", e.result.overflowed)
    }

    @Test
    fun linesThatAreBrokenByHandStopAtTheRuleToo() {
        val s = open("room.pdf")
        val top = 792f - 684f - 0.375f
        val p = paragraphWith(s, 0, "Ruled")
        val lines = linesOf(s, p)
        // four lines, each ended by hand: they stay four lines, and are set smaller to stand above the rule
        val text = listOf(lines[0], lines[0].drop(1), lines[0].drop(2), lines[1]).joinToString("\n") { it.joinToString(" ") }
        val before = record(s, 0)
        val result = s.replaceParagraph(p, text, reflow = false)
        assertTrue(result.changed)
        assertEquals(4, result.lineCount)
        assertTrue("smaller: ${result.fontScale}", result.fontScale < 0.999f)
        assertFalse(result.overflowed)
        // (a line that was ended by hand is read as the end of a paragraph: the words are
        // looked for on the page, not in one paragraph)
        val after = record(s, 0)
        assertEquals(wordsOf(text), assertFlowed(before, after, p, 0f, nothing))
        val own = after.words.filter { it.second.top >= topOf(p) - 3f && it.second.top < top }
        assertEquals(wordsOf(text), own.map { it.first })
        assertEquals("lines", 4, own.map { Math.round(it.second.bottom) }.distinct().size)
        assertTrue("it ends at ${own.maxOf { it.second.bottom }}", own.maxOf { it.second.bottom } <= top - 1f)
    }
}
