package io.github.legacylive88.simplepdfs.pdfcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.math.abs

/**
 * What stands at the foot of a page when the text above it gets longer.
 *
 * Two things a reader would not think twice about, and a page of a PDF says nothing of:
 *  - what stands by itself in the margin below the text – initials in a corner, a stamp, a
 *    rule – has its place on the page and stays there, whatever the text does;
 *  - what stands at the foot of the page with white space above it – the line to sign on
 *    under a letter, a signature – stays where it is while there is white space to use up,
 *    and only goes on to another page when there is none left.
 *
 * `flow_foot.pdf` has three pages made for it: a full page with initials and a rule in the
 * margin; the page it carries on to, whose last line is a line to sign on with a signature
 * on it; and a letter that ends half way down and is signed on the last line of the page.
 *
 * And a third thing: a label is not parted from what stands under it. `flow_form.pdf` has
 * four pages that end with something drawn right under a short line of text – "Notes:" with
 * lines to write on below it in the margin, "Remarks:" with lines that reach down to the
 * foot, the closing of a letter (the test signs under it), and a table whose last row has
 * its rule in the margin.
 */
@RunWith(RobolectricTestRunner::class)
class FlowFootTest : FlowTestBase() {

    private fun stamp() = StampImage(240, 90, IntArray(240 * 90) { if ((it / 240 + it % 240) % 9 < 3) 0xFF1A237E.toInt() else 0 })

    private fun pictures(r: Record) = r.drawn.filter { it.isPicture }

    @Test
    fun whatStandsInTheMarginStaysAndASignatureGoesWithItsLine() {
        val original = fixture("flow_foot.pdf")
        val s = open(original)
        val start = (0 until 3).map { record(s, it) }
        val initials = pictures(start[0]).single()
        assertTrue("in the margin, below the last line of text", initials.top > start[0].words.maxOf { it.second.bottom })
        val signature = pictures(start[1]).single()
        val label = paragraphWith(s, 1, "Signature:")

        // Two lines more on the full first page: its last two lines go to the head of the
        // second, which is full as well – and what no longer fits there is the line to sign on.
        val m2 = paragraphWith(s, 0, "M2:")
        val e = editAcross(s, m2, m2.text + more, "m2")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals("a page for the line to sign on, behind the second", 2, e.result.pageAdded)
        assertEquals(1, e.result.pagesAdded)
        assertEquals(2, e.result.lastPageChanged)
        assertEquals(4, s.pageCount)
        val (first, second, added) = e.pages

        // The first page: its last two lines went on, and nothing that is drawn moved or left.
        assertTrue("two lines of words went on: ${first.left}", first.left in 15..40)
        assertEquals("the initials and the rule", 2, first.drawnStayed)
        assertEquals(0, first.drawnMoved)
        assertEquals(0, first.drawnLeft)
        val still = pictures(e.after[0]).single()
        assertEquals(initials.top, still.top, 0.01f)
        assertEquals(initials.left, still.left, 0.01f)
        assertEquals("the rule in the margin", start[0].drawn.filter { !it.isPicture }.map { show(it.box) }, e.after[0].drawn.filter { !it.isPicture }.map { show(it.box) })

        // The second page: two lines came in, all its text is two lines lower, and the line
        // to sign on left with its rule and with the signature that lies on it.
        assertEquals(first.left, second.cameIn)
        assertEquals(28f, second.down, 0.01f)
        assertEquals("the label", 1, second.left)
        assertEquals("the rule and the signature", 2, second.drawnLeft)
        assertEquals(0, e.after[1].drawn.size)

        // The page that was added has them, as they stood to each other.
        assertEquals(listOf("Signature:"), e.after[2].paragraphs)
        assertEquals(2, added.drawnIn)
        val there = paragraphWith(s, 2, "Signature:")
        val signed = pictures(e.after[2]).single()
        assertEquals(signature.left - label.left, signed.left - there.left, 0.05f)
        assertEquals(signature.top - label.top, signed.top - there.top, 0.05f)
        assertEquals("where the text of a page begins", start[0].words[0].second.top, there.top, 0.5f)
        // and the letter is the fourth page now, as it was
        assertSamePage(start[2], e.after.getOrNull(3) ?: record(s, 3))

        val now = paragraphWith(s, 0, "M2:")
        publish("margin-stays-signature-goes", s.currentFile, pages = 4,
            mustContain = mapOf(2 to listOf("Signature:"), 3 to listOf("Signed:")), mustNotContain = mapOf(1 to listOf("Signature:")),
            untouchedPrefixOf = original, changedAreas = areasOf(m2, now),
            movedAreas = listOf(movedArea(0, 60f, m2.bottom + 2f, 535f, 748f, 28f), movedArea(1, 60f, 58f, 535f, 749f, 28f)),
            carriedAreas = listOf(
                carriedArea(0, 60f, 749f, 535f, 777f, 1, 0f, first.dy),
                carriedArea(1, 60f, 760f, 535f, 800f, 2, 0f, second.dy),
            ),
            newPages = listOf(2), samePages = mapOf(3 to 2))
        assertUndone(s, original, e.before)
    }

    @Test
    fun whiteSpaceAboveALineToSignOnIsUsedUpBeforeTheLineLeavesThePage() {
        val original = fixture("flow_foot.pdf")
        val s = open(original)
        val before = (0 until 3).map { record(s, it) }
        val signedAt = paragraphWith(s, 2, "Signed:")
        val l3 = paragraphWith(s, 2, "L3:")
        val rules = before[2].drawn.map { show(it.box) }
        assertEquals(2, rules.size)

        // Three lines more in the middle of the letter: the paragraph below comes down, and
        // the line to sign on – label, date and both rules – stays on the last line of the page.
        val l2 = paragraphWith(s, 2, "L2:")
        val e = editAcross(s, l2, l2.text + more, "l2")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(-1, e.result.pageAdded)
        assertEquals(2, e.result.lastPageChanged)
        assertEquals(3, s.pageCount)
        assertEquals(signedAt.top, paragraphWith(s, 2, "Signed:").top, 0.01f)
        assertEquals(l3.top + 28f, paragraphWith(s, 2, "L3:").top, 0.01f)
        assertEquals(rules, e.after[2].drawn.map { show(it.box) })
        assertEquals("both rules stayed", 2, e.pages[0].drawnStayed)
        assertEquals(0, e.pages[0].left)
        val grown = paragraphWith(s, 2, "L2:")
        publish("white-space-used", s.currentFile, pages = 3, mustContain = mapOf(2 to listOf("Signed:", "Date:")),
            untouchedPrefixOf = original, changedAreas = areasOf(l2, grown),
            movedAreas = listOf(movedArea(2, 60f, l2.bottom + 2f, 535f, l3.bottom + 4f, 28f)),
            unchangedPages = listOf(0, 1))
        val afterOne = s.currentFile.readBytes()

        // As many lines more as leave a line or two of white above it: it still stays.
        val room = signedAt.top - paragraphWith(s, 2, "L3:").bottom
        val most = ((room - 11f) / 14f).toInt()
        assertTrue("$most lines of room", most in 15..30)
        val l1 = paragraphWith(s, 2, "L1:")
        val near = editAcross(s, l1, l1.text + "\nOne line more.".repeat(most - 1), "l1")
        assertEquals(14f * (most - 1), near.result.movedBy, 0.01f)
        assertEquals(-1, near.result.pageAdded)
        assertEquals(signedAt.top, paragraphWith(s, 2, "Signed:").top, 0.01f)
        assertTrue("white is left", signedAt.top - paragraphWith(s, 2, "L3:").bottom >= 11f)

        // And when no empty line would be left, the line to sign on goes on: the letter is
        // the last page, so a page is added for it.
        val again = paragraphWith(s, 2, "L1:")
        val white = signedAt.top - paragraphWith(s, 2, "L3:").bottom
        val extra = ((white - 8f) / 14f).toInt() + 1
        val over = editAcross(s, again, again.text + "\nAnd more.".repeat(extra), "l1 again")
        assertEquals(14f * extra, over.result.movedBy, 0.01f)
        assertEquals(3, over.result.pageAdded)
        assertEquals(4, s.pageCount)
        assertEquals("label and date", 2, over.pages[0].left)
        assertEquals("their rules", 2, over.pages[0].drawnLeft)
        assertEquals(setOf("Signed:", "Date:"), over.after[3].paragraphs.toSet())
        assertEquals(2, over.after[3].drawn.size)
        val there = paragraphWith(s, 3, "Signed:")
        assertEquals(signedAt.left, there.left, 0.05f)
        assertEquals("at the head of the page", before[0].words[0].second.top, there.top, 0.5f)
        assertTrue(paragraphWith(s, 2, "L3:").bottom < 780f)

        // each step can be taken back
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertEquals(3, s.pageCount)
        assertNotNull(s.undo())
        assertTrue(s.currentFile.readBytes().contentEquals(afterOne))
        assertNotNull(s.undo())
        assertSame(original, s.currentFile)
        for (i in 0 until 3) assertSamePage(before[i], record(s, i))
    }

    @Test
    fun aSignatureAtTheFootOfAPageStaysThereWhileThereIsWhiteSpaceAboveIt() {
        // Put on the page with this app, below everything, with half a page of white above
        // it: nothing on the page stands lower.
        val original = fixture("basic.pdf")
        val s = open(original)
        val box = s.placeImage(0, PdfPoint(420f, 700f), 150f, 70f, stamp())
        val signed = s.currentFile.readBytes()
        val title = paragraphWith(s, 0, "Quarterly")
        val first = paragraphWith(s, 0, "revenue")
        val e = editAcross(s, title, "This heading was made so much longer that it takes up two lines of the page.", "title")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(2, e.result.lineCount)
        assertTrue(e.result.movedBy > 0f)
        assertEquals("no page for the picture", -1, e.result.pageAdded)
        assertEquals(2, s.pageCount)
        assertEquals("the text came down", first.top + e.result.movedBy, paragraphWith(s, 0, "revenue").top, 0.01f)
        val still = pictures(e.after[0]).single()
        assertEquals("the signature is where it was put", box.top, still.top, 0.05f)
        assertEquals(box.left, still.left, 0.05f)
        assertEquals(1, e.pages[0].drawnStayed)

        // Text down to just above it: it has to make room, and being the lowest thing on
        // the page there is nowhere for it to go but on.
        val bullets = paragraphWith(s, 0, "roadmap")
        val lines = ((box.top - bullets.bottom) / 15f).toInt() + 1
        val far = editAcross(s, bullets, bullets.text + "\nOne more point.".repeat(lines), "bullets")
        assertEquals("a page for the picture", 1, far.result.pageAdded)
        assertEquals(3, s.pageCount)
        assertEquals(0, far.pages[0].left)
        assertEquals(1, far.pages[0].drawnLeft)
        assertEquals(1, far.pages[1].drawnIn)
        assertEquals(emptyList<String>(), far.after[1].paragraphs)
        val there = pictures(far.after[1]).single()
        assertEquals(box.left, there.left, 0.05f)
        assertEquals(box.bottom - box.top, there.bottom - there.top, 0.05f)
        assertTrue("at the head of the page", there.top < 100f)

        assertNotNull(s.undo())
        assertEquals(2, s.pageCount)
        assertNotNull(s.undo())
        assertTrue(s.currentFile.readBytes().contentEquals(signed))
    }

    @Test
    fun initialsPutInTheMarginOfAFullPageStayThereWhenItsTextGoesOn() {
        val original = fixture("flow.pdf")
        val s = open(original)
        // between the last line of the text and the page number
        val lowest = record(s, 0).words.filter { it.first != "Page" && it.second.top < 780f }.maxOf { it.second.bottom }
        val box = s.placeImage(0, PdfPoint(470f, 787f), 60f, 20f, stamp())
        assertTrue("below the text: ${box.top} > $lowest", box.top > lowest)
        val signed = s.currentFile.readBytes()
        val picturesBefore = pictures(record(s, 0)).size

        val bravo = paragraphWith(s, 0, "Bravo:")
        val e = editAcross(s, bravo, bravo.text + more, "bravo")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(1, e.result.lastPageChanged)
        assertEquals(-1, e.result.pageAdded)
        val (own, next) = e.pages
        assertTrue("the last two lines went on", own.left > 10)
        assertEquals(own.left, next.cameIn)
        assertEquals("no picture left the page", 0, own.drawnLeft)
        assertEquals(0, next.drawnIn)
        assertEquals(picturesBefore, pictures(e.after[0]).size)
        assertEquals("the initials are where they were put", 1, pictures(e.after[0]).count { abs(it.top - box.top) < 0.05f && abs(it.left - box.left) < 0.05f })

        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertTrue(s.currentFile.readBytes().contentEquals(signed))
    }

    // ---- a label and what stands under it ----------------------------------------------------------

    @Test
    fun linesToWriteOnInTheMarginGoWithTheirLabelAndAStripeAcrossTheFootStays() {
        val original = fixture("flow_form.pdf")
        val s = open(original)
        val start = record(s, 0)
        val label = paragraphWith(s, 0, "Notes:")
        val below = start.drawn.filter { it.top > label.bottom }.sortedBy { it.top }
        assertEquals("three lines to write on and the stripe: $below", 4, below.size)
        val stripe = below[3]
        val firstLine = record(s, 2).words[0].second.top

        // Two lines more on the full page: its last line of text and the label no longer fit.
        // The lines to write on leave with the label; the stripe is the page's and stays.
        val f2 = paragraphWith(s, 0, "F2:")
        val e = editAcross(s, f2, f2.text + more, "f2")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals("the next page begins something of its own, so a page is added", 1, e.result.pageAdded)
        assertEquals(1, e.result.pagesAdded)
        assertEquals(5, s.pageCount)
        val (own, added) = e.pages
        assertEquals("the three lines to write on", 3, own.drawnLeft)
        assertEquals("the stripe", 1, own.drawnStayed)
        assertEquals(0, own.drawnMoved)
        assertEquals(show(stripe.box), show(e.after[0].drawn.single().box))
        assertEquals("Notes:", e.after[1].paragraphs.last())
        assertEquals(2, e.after[1].paragraphs.size)
        assertEquals(3, added.drawnIn)
        val there = paragraphWith(s, 1, "Notes:")
        val rules = e.after[1].drawn.sortedBy { it.top }
        assertEquals(3, rules.size)
        for (k in 0 until 3) assertEquals("as far under the label as it was", below[k].top - label.top, rules[k].top - there.top, 0.05f)
        assertEquals("the line of text that went on stands where a page begins", firstLine, e.after[1].words[0].second.top, 0.5f)
        val now = paragraphWith(s, 0, "F2:")
        publish("lines-go-with-their-label", s.currentFile, pages = 5,
            mustContain = mapOf(1 to listOf("Notes:")), mustNotContain = mapOf(0 to listOf("Notes:")),
            untouchedPrefixOf = original, changedAreas = areasOf(f2, now),
            movedAreas = listOf(movedArea(0, 60f, f2.bottom + 2f, 535f, label.top - 26f, 28f)),
            carriedAreas = listOf(carriedArea(0, 60f, label.top - 25f, 535f, stripe.top - 4f, 1, 0f, own.dy)),
            newPages = listOf(1), samePages = mapOf(2 to 1, 3 to 2, 4 to 3))
        assertUndone(s, original, e.before)

        // A paragraph that gets shorter: the label comes up, and its lines with it – as far
        // under it as they were. The stripe stays at the foot.
        val f3 = paragraphWith(s, 0, "F3:")
        val shorter = editAcross(s, f3, "F3: This was said in a single line.", "f3")
        val up = -shorter.result.movedBy
        assertTrue("up by the lines that went: $up", up >= 28f)
        assertEquals(-1, shorter.result.pageAdded)
        assertEquals(label.top - up, paragraphWith(s, 0, "Notes:").top, 0.01f)
        val after = shorter.after[0].drawn.sortedBy { it.top }
        assertEquals(4, after.size)
        for (k in 0 until 3) assertEquals(below[k].top - up, after[k].top, 0.05f)
        assertEquals(show(stripe.box), show(after[3].box))
        assertEquals(3, shorter.pages[0].drawnMoved)
        assertEquals(1, shorter.pages[0].drawnStayed)
        val less = paragraphWith(s, 0, "F3:")
        publish("lines-come-up-with-their-label", s.currentFile, pages = 4, mustContain = mapOf(0 to listOf("Notes:")),
            untouchedPrefixOf = original, changedAreas = areasOf(f3, less),
            movedAreas = listOf(movedArea(0, 60f, f3.bottom + 2f, 535f, stripe.top - 4f, -up)),
            unchangedPages = listOf(1, 2, 3))
        assertUndone(s, original, shorter.before)
    }

    @Test
    fun linesToWriteOnThatHaveNoRoomLeaveTogetherAndTakeTheirLabelAlong() {
        val original = fixture("flow_form.pdf")
        val s = open(original)
        val start = record(s, 1)
        val label = paragraphWith(s, 1, "Remarks:")
        val lines = start.drawn.sortedBy { it.top }
        assertEquals(3, lines.size)
        val firstLine = record(s, 2).words[0].second.top
        val g4 = paragraphWith(s, 1, "G4:")

        // Two lines more above them: the label would have room for them, and so would the
        // first two lines to write on – the third reaches as far down as a page goes. Not
        // that line alone goes on to the next page: the three and their label go together.
        val g1 = paragraphWith(s, 1, "G1:")
        val e = editAcross(s, g1, g1.text + more, "g1")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(2, e.result.pageAdded)
        assertEquals(5, s.pageCount)
        val (own, added) = e.pages
        assertEquals("the label", 1, own.left)
        assertEquals("all three lines", 3, own.drawnLeft)
        assertEquals(0, e.after[1].drawn.size)
        assertEquals("the text above them is two lines lower, and still on its page", g4.top + 28f, paragraphWith(s, 1, "G4:").top, 0.01f)
        assertEquals(listOf("Remarks:"), e.after[2].paragraphs)
        assertEquals(3, added.drawnIn)
        val there = paragraphWith(s, 2, "Remarks:")
        assertEquals("where a page begins", firstLine, there.top, 0.5f)
        val rules = e.after[2].drawn.sortedBy { it.top }
        for (k in 0 until 3) assertEquals(lines[k].top - label.top, rules[k].top - there.top, 0.05f)
        val now = paragraphWith(s, 1, "G1:")
        publish("label-and-lines-go-together", s.currentFile, pages = 5,
            mustContain = mapOf(2 to listOf("Remarks:")), mustNotContain = mapOf(1 to listOf("Remarks:")),
            untouchedPrefixOf = original, changedAreas = areasOf(g1, now),
            movedAreas = listOf(movedArea(1, 60f, g1.bottom + 2f, 535f, label.top - 4f, 28f)),
            carriedAreas = listOf(carriedArea(1, 60f, label.top - 3f, 535f, lines[2].bottom + 3f, 2, 0f, own.dy)),
            newPages = listOf(2), unchangedPages = listOf(0), samePages = mapOf(3 to 2, 4 to 3))
        assertUndone(s, original, e.before)
    }

    @Test
    fun aSignatureUnderTheClosingOfALetterGoesOnWithTheClosing() {
        val original = fixture("flow_form.pdf")
        val s = open(original)
        val closing = paragraphWith(s, 2, "Yours")
        val box = s.placeImage(2, PdfPoint(140f, closing.bottom + 28f), 130f, 44f, stamp())
        assertTrue("right under the closing: ${box.top} below ${closing.bottom}", box.top > closing.bottom && box.top - closing.bottom < 12f)
        val signed = java.io.File(tmp.newFolder(), "signed.pdf")
        signed.writeBytes(s.currentFile.readBytes())
        val h4 = paragraphWith(s, 2, "H4:")
        val firstLine = record(s, 0).words[0].second.top

        // Two lines more above: the closing would have room, the signature under it has not.
        // A signature is not sent on without the words it stands under.
        val h2 = paragraphWith(s, 2, "H2:")
        val e = editAcross(s, h2, h2.text + more, "h2")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals(3, e.result.pageAdded)
        assertEquals(5, s.pageCount)
        val (own, added) = e.pages
        assertEquals("Yours faithfully,", 2, own.left)
        assertEquals("the signature", 1, own.drawnLeft)
        assertEquals(0, pictures(e.after[2]).size)
        assertEquals(h4.top + 28f, paragraphWith(s, 2, "H4:").top, 0.01f)
        assertEquals(listOf("Yours faithfully,"), e.after[3].paragraphs)
        assertEquals(1, added.drawnIn)
        val there = paragraphWith(s, 3, "Yours")
        assertEquals(firstLine, there.top, 0.5f)
        val picture = pictures(e.after[3]).single()
        assertEquals("as far under the closing as it was put", box.top - closing.top, picture.top - there.top, 0.05f)
        assertEquals(box.left - closing.left, picture.left - there.left, 0.05f)
        val now = paragraphWith(s, 2, "H2:")
        publish("closing-and-signature-go-together", s.currentFile, pages = 5,
            mustContain = mapOf(3 to listOf("Yours faithfully,")), mustNotContain = mapOf(2 to listOf("faithfully")),
            untouchedPrefixOf = signed, changedAreas = areasOf(h2, now),
            movedAreas = listOf(movedArea(2, 60f, h2.bottom + 2f, 535f, closing.top - 4f, 28f)),
            carriedAreas = listOf(carriedArea(2, 60f, closing.top - 3f, 535f, box.bottom + 3f, 3, 0f, own.dy)),
            newPages = listOf(3), unchangedPages = listOf(0, 1), samePages = mapOf(4 to 3))

        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertEquals(4, s.pageCount)
        assertTrue(s.currentFile.readBytes().contentEquals(signed.readBytes()))
        assertEquals(EditKind.IMAGE_PLACED, s.undo()!!.kind)
        assertSame(original, s.currentFile)
    }

    @Test
    fun theRuleUnderTheLastRowOfATableGoesOnWithThatRow() {
        val original = fixture("flow_form.pdf")
        val s = open(original)
        val start = record(s, 3)
        val rules = start.drawn.sortedBy { it.top }
        assertEquals("one above the table and one under each of its five rows", 6, rules.size)
        val lastRow = start.words.filter { it.second.top > rules[4].bottom }
        assertEquals("Mooring E, south bank 980.00", lastRow.joinToString(" ") { it.first })
        assertTrue("the rule under the last row is below it", rules[5].top > lastRow.maxOf { it.second.bottom })
        val rowTop = lastRow.minOf { it.second.top }
        val firstLine = start.words[0].second.top

        val t1 = paragraphWith(s, 3, "T1:")
        val e = editAcross(s, t1, t1.text + more, "t1")
        assertEquals(28f, e.result.movedBy, 0.01f)
        assertEquals("the table ends the document: a page is added", 4, e.result.pageAdded)
        assertEquals(5, s.pageCount)
        val (own, added) = e.pages
        assertEquals("the words of the last row", lastRow.size, own.left)
        assertEquals("its rule, and no other", 1, own.drawnLeft)
        assertEquals("the other rules of the table are two lines lower", 5, own.drawnMoved)
        assertEquals(0, own.drawnStayed)
        assertEquals(rules.take(5).map { show(Drawn(it.kind, it.left, it.top + 28f, it.right, it.bottom + 28f).box) }, e.after[3].drawn.sortedBy { it.top }.map { show(it.box) })
        assertEquals("Mooring E, south bank 980.00", e.after[4].words.joinToString(" ") { it.first })
        assertEquals(1, added.drawnIn)
        val rule = e.after[4].drawn.single()
        val row = e.after[4].words.minOf { it.second.top }
        assertEquals("where a page begins", firstLine, row, 0.5f)
        assertEquals("as far under its row as it was", rules[5].top - rowTop, rule.top - row, 0.05f)
        val now = paragraphWith(s, 3, "T1:")
        publish("rule-goes-with-its-row", s.currentFile, pages = 5,
            mustContain = mapOf(4 to listOf("Mooring E")), mustNotContain = mapOf(3 to listOf("Mooring E")),
            untouchedPrefixOf = original, changedAreas = areasOf(t1, now),
            movedAreas = listOf(movedArea(3, 60f, t1.bottom + 2f, 535f, rowTop - 4f, 28f)),
            carriedAreas = listOf(carriedArea(3, 60f, rowTop - 3f, 535f, rules[5].bottom + 3f, 4, 0f, own.dy)),
            newPages = listOf(4), unchangedPages = listOf(0, 1, 2))
        assertUndone(s, original, e.before)
    }
}
