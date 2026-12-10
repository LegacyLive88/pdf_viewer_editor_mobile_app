package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.WordMarks
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.math.abs

/**
 * What is marked on a paragraph – highlighted, underlined, struck out, made a link – stays on
 * its words when the paragraph is edited.
 *
 * Every test here asks the same question of the document after an edit: *which words lie
 * under the mark now?* The answer is read from the page as it is afterwards (the words and
 * where they stand) and from the annotation as it is afterwards (its boxes), so it does not
 * depend on how the engine worked the boxes out. The cross check asks the same of two other
 * PDF programs ([marked]).
 */
@RunWith(RobolectricTestRunner::class)
class WordMarksTest : FlowTestBase() {

    // ---- reading the page -----------------------------------------------------------------------

    /** The words a box lies on: those whose middle is in it, in the order they are read. */
    private fun under(s: PdfSession, page: Int, box: Quad): List<Pair<String, Quad>> =
        s.wordBoxes(page).filter { (_, q) -> box.contains((q.left + q.right) / 2f, (q.top + q.bottom) / 2f) }

    private fun textUnder(s: PdfSession, page: Int, boxes: List<Quad>): String =
        boxes.flatMap { under(s, page, it) }.joinToString(" ") { it.first }

    private fun textUnder(s: PdfSession, mark: MarkupInfo): String = textUnder(s, mark.pageIndex, mark.quads)

    /**
     * A box of a mark is drawn round its words: all of them stand on one line, it begins
     * where the first begins and ends where the last ends, and it is about as high as they are.
     */
    private fun assertRound(s: PdfSession, page: Int, box: Quad) {
        val words = under(s, page, box)
        assertTrue("a box at ${show(box)} with no word in it", words.isNotEmpty())
        val first = words.first().second
        val last = words.last().second
        for ((word, q) in words) assertEquals("'$word' stands on the line of the others", first.top, q.top, 1f)
        assertEquals("the box ${show(box)} begins where '${words.first().first}' begins", first.left, box.left, 0.6f)
        assertEquals("the box ${show(box)} ends where '${words.last().first}' ends", last.right, box.right, 0.6f)
        // (about: text that is written anew may be set in a font that says of itself that it is a little higher)
        val slack = 0.25f * (first.bottom - first.top)
        assertTrue("the box ${show(box)} is as high as its words ${show(first)}", abs(box.top - first.top) < slack && abs(box.bottom - first.bottom) < slack)
        // and no word of the line that is not in it is touched by it
        for ((word, q) in s.wordBoxes(page)) {
            if (abs(q.top - first.top) > 1f || words.any { abs(it.second.left - q.left) < 0.01f }) continue
            assertTrue("'$word' at ${show(q)} is outside the box ${show(box)}", q.right <= box.left + 0.6f || q.left >= box.right - 0.6f)
        }
    }

    private fun assertRound(s: PdfSession, mark: MarkupInfo) {
        for (q in mark.quads) assertRound(s, mark.pageIndex, q)
    }

    /** For the cross check: what two other programs must find under a box of a mark. */
    private fun marked(s: PdfSession, page: Int, kind: String, box: Quad): String =
        "$page|$kind|${quadBox(box)}|${textUnder(s, page, listOf(box))}"

    private fun marked(s: PdfSession, marks: List<MarkupInfo>): List<String> =
        marks.flatMap { m -> m.quads.map { marked(s, m.pageIndex, "Highlight", it) } }

    private fun highlightBoxes(marks: List<MarkupInfo>): List<String> = marks.flatMap { m -> m.quads.map { "${m.pageIndex}:${quadBox(it)}" } }

    private fun lineCount(s: PdfSession, page: Int, boxes: List<Quad>): Int =
        boxes.flatMap { under(s, page, it) }.map { Math.round(it.second.top) }.distinct().size

    // ---- which words are the same -----------------------------------------------------------------

    @Test
    fun wordsArePairedInTheirOrderAndAsManyAsCanBe() {
        fun pairs(old: String, new: String): List<Int> {
            val ids = HashMap<String, Int>()
            val a = old.split(' ').filter { it.isNotEmpty() }.map { ids.getOrPut(it) { ids.size } }.toIntArray()
            val b = new.split(' ').filter { it.isNotEmpty() }.map { ids.getOrPut(it) { ids.size } }.toIntArray()
            return WordMarks.paired(a, b).toList()
        }
        assertEquals(listOf(0, 1, 2), pairs("a b c", "a b c"))
        assertEquals("a word put in", listOf(0, 2, 3), pairs("a b c", "a x b c"))
        assertEquals("a word taken out", listOf(0, -1, 1), pairs("a b c", "a c"))
        assertEquals("a word in the stead of another", listOf(0, -1, 2), pairs("a b c", "a x c"))
        assertEquals("nothing alike", listOf(-1, -1), pairs("a b", "x y z"))
        assertEquals("nothing left", listOf(-1, -1), pairs("a b", ""))
        assertEquals("put in at either end", listOf(1, 2), pairs("a b", "x a b y"))
        // a word that is there several times is the one that keeps the others in order
        assertEquals(listOf(-1, -1, -1, -1, 4, -1), pairs("the cat sat on the mat", "a dog lay under the tree"))
        assertEquals(listOf(0, 1, 3, 4), pairs("the end the end", "the end of the end"))
        assertEquals("turned round: only one of them can stay", 1, pairs("a b", "b a").count { it >= 0 })

        // A very long text against another: only what they begin and end with alike is
        // paired, and the rest is taken as put in the stead of the rest.
        val long = IntArray(1500) { it + 10 }
        val other = IntArray(1500) { if (it == 700) 710 else it + 5000 }
        long[0] = 1; other[0] = 1
        long[1499] = 2; other[1499] = 2
        val far = WordMarks.paired(long, other)
        assertEquals(0, far[0])
        assertEquals(1499, far[1499])
        assertEquals("not looked for one by one", 2, far.count { it >= 0 })
        // within what is looked at one by one, it is found
        val near = WordMarks.paired(long.copyOf(1000).also { it[999] = 2 }, other.copyOf(1000).also { it[999] = 2 })
        assertEquals(700, near[700])
        assertArrayEquals(intArrayOf(0, 700, 999), near.filter { it >= 0 }.toIntArray())
    }

    // ---- a highlight follows its words ------------------------------------------------------------

    @Test
    fun aHighlightGoesWithItsWordsToAnotherLine() {
        val original = fixture("flow.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 0, "eleven", "times"))
        val marks = s.currentFile.readBytes()
        val was = s.markups(0).single()
        assertEquals("eleven times", textUnder(s, was))
        val records = (0 until 4).map { record(s, it) }

        // a line of words in front of them: they stand a line lower, and further along it
        val bravo = paragraphWith(s, 0, "Bravo:")
        val text = bravo.text.replace("Bravo: ", "Bravo: The season opened in March with a row to the old bridge and back, in bright sunshine. ")
        val e = editAcross(s, bravo, text, "bravo")
        assertEquals(TextFlow.MOVED, e.result.flow)
        assertEquals(14f, e.result.movedBy, 0.01f)

        val now = s.markups(0).single()
        assertEquals(MarkupKind.HIGHLIGHT, now.kind)
        assertEquals(was.colorRgb, now.colorRgb)
        assertEquals("eleven times", textUnder(s, now))
        assertEquals(1, now.quads.size)
        assertRound(s, now)
        assertTrue("it is not where it was: ${show(now.quads[0])}", abs(now.quads[0].top - was.quads[0].top) > 10f || abs(now.quads[0].left - was.quads[0].left) > 10f)
        // the same in the file as another reader finds it
        val again = reopen(s.currentFile)
        assertEquals(now.quads.map { show(it) }, again.markups(0).single().quads.map { show(it) })
        assertEquals("eleven times", textUnder(again, again.markups(0).single()))
        publish("highlight-goes-with-its-words", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(now)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(now)))

        // and undone it is where it was
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertTrue(s.currentFile.readBytes().contentEquals(marks))
        assertEquals(was.quads.map { show(it) }, s.markups(0).single().quads.map { show(it) })
        for (i in 0 until 4) assertSamePage(records[i], record(s, i))
        assertNotNull(s.undo())
        assertSame(original, s.currentFile)
    }

    @Test
    fun aHighlightOverTwoLinesIsOneBoxWhereItsWordsStandOnOneLineAndTwoAgainWhereTheyDoNot() {
        val s = open(fixture("flow.pdf"))
        // "… enough members present / to decide. Costs …": the end of one line and the beginning of the next
        s.addHighlight(selectWords(s, 0, "present", "decide."))
        val was = s.markups(0).single()
        assertEquals("present to decide.", textUnder(s, was))
        assertEquals(2, was.quads.size)

        // Without what stood in front of them the paragraph is a line shorter, and the three
        // words stand in the middle of its first line.
        val bravo = paragraphWith(s, 0, "Bravo:")
        val front = "Junior crews trained four mornings a week and brought home medals from three regattas. The committee met eleven times and every"
        assertTrue(bravo.text.contains(front))
        val shorter = editAcross(s, bravo, bravo.text.replace(front, "Every"), "shorter")
        assertEquals(-14f, shorter.result.movedBy, 0.01f)
        val one = s.markups(0).single()
        assertEquals("present to decide.", textUnder(s, one))
        assertEquals("as many boxes as lines", lineCount(s, 0, one.quads), one.quads.size)
        assertEquals(1, one.quads.size)
        assertRound(s, one)
        publish("highlight-on-one-line", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(one)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(one)))

        // A new line begun between two of them: the words are parted by the end of a line again.
        val back = paragraphWith(s, 0, "Bravo:")
        assertTrue(s.replaceParagraph(back, back.text.replace("present to decide.", "present to\ndecide.")).changed)
        val two = s.markups(0).single()
        assertEquals("present to decide.", textUnder(s, two))
        assertEquals(2, lineCount(s, 0, two.quads))
        assertEquals(2, two.quads.size)
        assertRound(s, two)
        publish("highlight-on-two-lines", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(two)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(two)))
    }

    @Test
    fun wordsPutInBetweenMarkedWordsAreMarkedAndWordsPutInBesideThemAreNot() {
        val s = open(fixture("flow.pdf"))
        s.addHighlight(selectWords(s, 0, "slightly", "budget."))
        assertEquals("slightly under budget.", textUnder(s, s.markups(0).single()))
        fun edit(from: String, to: String): MarkupInfo {
            val alpha = paragraphWith(s, 0, "Alpha:")
            assertTrue("'$from' in ${alpha.text}", alpha.text.contains(from))
            assertTrue(s.replaceParagraph(alpha, alpha.text.replace(from, to)).changed)
            val mark = s.markups(0).single()
            assertRound(s, mark)
            return mark
        }
        // between two of them: marked, as what stands between marked words is
        assertEquals("slightly but clearly under budget.", textUnder(s, edit("slightly under", "slightly but clearly under")))
        // in front of the first and behind the last: not marked
        assertEquals("slightly but clearly under budget.", textUnder(s, edit("rains, slightly", "rains, and even slightly")))
        assertEquals("slightly but clearly under budget.", textUnder(s, edit("budget. Two", "budget. Truly. Two")))
        // in the stead of a marked word, at the end and at the beginning: marked as that was
        assertEquals("slightly but clearly under the estimate.", textUnder(s, edit("under budget.", "under the estimate.")))
        assertEquals("just a little but clearly under the estimate.", textUnder(s, edit("slightly but", "just a little but")))
        // a marked word that is spelt another way is still that word
        assertEquals("just a little but clearly below the estimate.", textUnder(s, edit("under the", "below the")))
        // one of them taken out: the mark is that much shorter
        val last = edit("but clearly below", "below")
        assertEquals("just a little below the estimate.", textUnder(s, last))
        publish("marked-words-edited", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(last)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(last)))
    }

    @Test
    fun aMarkWhoseWordsAreTakenOutIsGoneAndTheOthersStay() {
        val original = fixture("flow.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 0, "busy", "year"))
        s.addHighlight(selectWords(s, 0, "third", "row,"), 0x80D0FF)
        s.addHighlight(selectWords(s, 0, "open", "days"), 0xFFB0B0)
        val marks = s.currentFile.readBytes()
        assertEquals(listOf("busy year", "third season in a row,", "open days"), s.markups(0).map { textUnder(s, it) })
        assertEquals(3, annotationCounts(s.currentFile, 0..0)[0])

        // Half a sentence is taken out, and a word of another mark.
        val alpha = paragraphWith(s, 0, "Alpha:")
        val text = alpha.text.replace("grew for the third season in a row, helped", "grew, helped").replace("a busy year", "a year")
        assertTrue(s.replaceParagraph(alpha, text).changed)
        val now = s.markups(0)
        assertEquals("the blue one went with its words", listOf(0xFFEB3B, 0xFFB0B0), now.map { it.colorRgb })
        assertEquals(listOf("year", "open days"), now.map { textUnder(s, it) })
        for (mark in now) assertRound(s, mark)
        assertEquals("and is not in the page's list any more", 2, annotationCounts(s.currentFile, 0..0)[0])
        assertEquals(2, reopen(s.currentFile).markups(0).size)
        publish("mark-gone-with-its-words", s.currentFile, pages = 4, highlights = highlightBoxes(now),
            highlightCount = mapOf(0 to 2), marked = marked(s, now))

        // All of the paragraph's text replaced by other text: nothing that was marked is there any more.
        val again = paragraphWith(s, 0, "Alpha:")
        assertTrue(s.replaceParagraph(again, "Alpha: Nothing of what stood here before is left to be read.").changed)
        assertEquals(emptyList<MarkupInfo>(), s.markups(0))
        assertEquals(0, annotationCounts(s.currentFile, 0..0)[0])

        // Undone, each is back, whole and where it was.
        assertNotNull(s.undo())
        assertEquals(listOf("year", "open days"), s.markups(0).map { textUnder(s, it) })
        assertNotNull(s.undo())
        assertTrue(s.currentFile.readBytes().contentEquals(marks))
        assertEquals(listOf("busy year", "third season in a row,", "open days"), s.markups(0).map { textUnder(s, it) })

        // The paragraph taken out altogether (what was below it comes up): its marks go with
        // it – in whichever way the paragraph is taken out –, and come back with it.
        for (reflow in listOf(true, false)) {
            val whole = paragraphWith(s, 0, "Alpha:")
            val result = s.replaceParagraph(whole, "", reflow = reflow)
            assertTrue(result.changed)
            assertEquals(if (reflow) TextFlow.MOVED else TextFlow.LEFT_IN_PLACE, result.flow)
            assertEquals("reflow = $reflow", emptyList<MarkupInfo>(), s.markups(0))
            assertEquals("reflow = $reflow", 0, annotationCounts(s.currentFile, 0..0)[0])
            assertNotNull(s.undo())
            assertTrue(s.currentFile.readBytes().contentEquals(marks))
            assertEquals(3, s.markups(0).size)
        }
    }

    @Test
    fun aMarkIsPartedWhereThePageEnds() {
        val original = fixture("flow.pdf")
        val s = open(original)
        // the last words of the page: "… with the help of a grant from the city."
        s.addHighlight(selectWords(s, 0, "grant", "city.", 3, 3))
        val marks = s.currentFile.readBytes()
        val was = s.markups(0).single()
        assertEquals("grant from the city.", textUnder(s, was))
        assertEquals(emptyList<MarkupInfo>(), s.markups(1))

        // Two words more in the last line: it is too long by them, its end goes on at the
        // head of the next page – and with it the part of the mark that lies on those words.
        val foxtrot = paragraphWith(s, 0, "Foxtrot:")
        val at = foxtrot.text.lastIndexOf("grant")
        val e = editAcross(s, foxtrot, foxtrot.text.substring(0, at) + "very generous " + foxtrot.text.substring(at), "foxtrot", parted = 1)
        assertEquals(1, e.result.linesOnNextPage)
        assertEquals(1, e.result.lastPageChanged)
        assertEquals(0, e.result.pagesAdded)

        val here = s.markups(0).single()
        val there = s.markups(1).single()
        assertEquals(was.colorRgb, here.colorRgb)
        assertEquals(was.colorRgb, there.colorRgb)
        val first = textUnder(s, here)
        val second = textUnder(s, there)
        assertTrue("some of the words stayed: '$first'", first.isNotEmpty())
        assertTrue("and some went on: '$second'", second.isNotEmpty())
        assertEquals("grant from the city.", "$first $second")
        assertRound(s, here)
        assertRound(s, there)
        assertTrue("at the foot of the one page: ${show(here.quads[0])}", here.quads[0].top > 750f)
        assertTrue("and at the head of the other: ${show(there.quads[0])}", there.quads[0].top < 80f)
        val again = reopen(s.currentFile)
        assertEquals(first, textUnder(again, again.markups(0).single()))
        assertEquals(second, textUnder(again, again.markups(1).single()))
        publish("mark-parted-by-the-page", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(here, there)),
            highlightCount = mapOf(0 to 1, 1 to 1), marked = marked(s, listOf(here, there)), links = listOf("1>uri"))

        // The two words taken out again: the line fits, comes back, and the mark is one again.
        val longer = paragraphWith(s, 0, "Foxtrot:")
        val back = editAcross(s, longer, longer.text.replace("very generous ", ""), "back", parted = 0)
        assertEquals(0, back.result.linesOnNextPage)
        val whole = s.markups(0)
        assertEquals("what is left on the first page: ${whole.map { textUnder(s, it) }}", 1, whole.size)
        // (Text is not fetched back from the next page: what went on stays there, and so does its mark.)
        assertEquals(listOf(first), whole.map { textUnder(s, it) })
        assertEquals(listOf(second), s.markups(1).map { textUnder(s, it) })

        // Undone twice, it is one mark on one page, to the byte.
        assertNotNull(s.undo())
        assertNotNull(s.undo())
        assertTrue(s.currentFile.readBytes().contentEquals(marks))
        assertEquals("grant from the city.", textUnder(s, s.markups(0).single()))
    }

    @Test
    fun aMarkThatRunsOnIntoTheNextParagraphIsFoundOnItsWordsInBoth() {
        val s = open(fixture("flow.pdf"))
        // from the last line of one paragraph into the first line of the next: one mark, two boxes
        s.addHighlight(s.select(0, pointOf(s, 0, "grant"), pointOf(s, 0, "crews"))!!)
        val was = s.markups(0).single()
        assertEquals("grant from the city. Bravo: Junior crews", textUnder(s, was))
        assertEquals(2, was.quads.size)

        // The first paragraph is written anew, longer: its part of the mark is found on its
        // words, and the other part goes down with the line it lies on.
        val alpha = paragraphWith(s, 0, "Alpha:")
        val e = editAcross(s, alpha, alpha.text.replace("of a grant", "of a small but very welcome grant") + more, "alpha")
        assertTrue("moved by ${e.result.movedBy}", e.result.movedBy >= 28f)
        val now = s.markups(0).single()
        assertEquals("grant from the city. Bravo: Junior crews", textUnder(s, now))
        assertEquals("as many boxes as lines", lineCount(s, 0, now.quads), now.quads.size)
        assertRound(s, now)
        val lower = now.quads.last()
        assertEquals("the box on the next paragraph is as much lower as that is", was.quads[1].top + e.result.movedBy, lower.top, 0.01f)
        assertEquals(was.quads[1].left, lower.left, 0.01f)
        assertEquals(was.quads[1].right, lower.right, 0.01f)
        publish("mark-over-two-paragraphs", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(now)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(now)))
    }

    @Test
    fun aMarkFollowsWhereTheParagraphIsNotMovedAndItsTypeIsMadeSmaller() {
        val s = open(fixture("flow.pdf"))
        s.addHighlight(selectWords(s, 0, "slightly", "budget."))
        val was = s.markups(0).single()
        // Nothing below may move: the longer text is set smaller in the room the paragraph has.
        val alpha = paragraphWith(s, 0, "Alpha:")
        val result = s.replaceParagraph(alpha, alpha.text.replace("Alpha: ", "Alpha: As the secretary had told the meeting in the autumn, ") + more, reflow = false)
        assertTrue(result.changed)
        assertEquals(TextFlow.LEFT_IN_PLACE, result.flow)
        assertTrue("set smaller: ${result.fontScale}", result.fontScale < 0.95f)
        val now = s.markups(0).single()
        assertEquals("slightly under budget.", textUnder(s, now))
        assertEquals("as many boxes as lines", lineCount(s, 0, now.quads), now.quads.size)
        assertRound(s, now)
        val height = now.quads[0].bottom - now.quads[0].top
        assertEquals("as much lower as the type is smaller", (was.quads[0].bottom - was.quads[0].top) * result.fontScale, height, 0.05f)
        publish("mark-on-smaller-type", s.currentFile, pages = 4, highlights = highlightBoxes(listOf(now)),
            highlightCount = mapOf(0 to 1), marked = marked(s, listOf(now)))
    }

    @Test
    fun aMarkOnAWordThatWasPartedAtTheEndOfALineIsOnTheWordWhereItStandsWhole() {
        // "… that the reno- / vation of the boathouse …": the hyphen is on the page, not in
        // the word. Written anew, the paragraph has the word whole, wherever it comes to stand.
        val original = fixture("hyphen.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 0, "reno-", "vation"))
        s.addHighlight(selectWords(s, 0, "con-", "builders"), 0x80D0FF)
        s.addHighlight(selectWords(s, 0, "Anglo-", "Saxon"), 0xFFB0B0)
        val before = s.markups(0)
        assertEquals(listOf("reno- vation", "con- gratulated the builders", "Anglo- Saxon"), before.map { textUnder(s, it) })
        assertEquals("each over the end of a line", listOf(2, 2, 2), before.map { it.quads.size })
        val p = paragraphWith(s, 0, "committee")
        assertEquals(
            "The committee was glad to see that the renovation of the boathouse had gone well, and congratulated the builders " +
                "on their work. The Anglo- Saxon rowing week will be held there next year.",
            p.text,
        )

        assertTrue(s.replaceParagraph(p, p.text.replace("was glad", "was very glad")).changed)
        val now = s.markups(0)
        assertEquals(before.map { it.colorRgb }, now.map { it.colorRgb })
        // (the hyphen of "Anglo-" is the word's own, and is there as before)
        assertEquals(listOf("renovation", "congratulated the builders", "Anglo- Saxon"), now.map { textUnder(s, it) })
        assertEquals("a word stands on one line", 1, now[0].quads.size)
        for (mark in now) {
            assertEquals("as many boxes as lines", lineCount(s, 0, mark.quads), mark.quads.size)
            assertRound(s, mark)
        }
        publish("marks-on-parted-words", s.currentFile, pages = 1, highlights = highlightBoxes(now),
            highlightCount = mapOf(0 to 3), marked = marked(s, now))
        assertNotNull(s.undo())
        assertEquals(before.map { m -> m.quads.map { show(it) } }, s.markups(0).map { m -> m.quads.map { show(it) } })

        // Only one part of such a word marked: that part of the word is marked afterwards,
        // to the letter – the first four letters of "renovation", and its last six.
        for ((part, letters) in listOf("reno-" to "reno", "vation" to "vation")) {
            val half = open(original)
            half.addHighlight(selectWords(half, 0, part, part))
            assertEquals(part, textUnder(half, half.markups(0).single()))
            val q = paragraphWith(half, 0, "committee")
            assertTrue(half.replaceParagraph(q, q.text.replace("was glad", "was very glad")).changed)
            val box = half.markups(0).single().quads.single()
            val word = half.wordBoxes(0).single { it.first == "renovation" }.second
            // (Helvetica at 12 points: "reno" is 24.0 wide)
            val middle = word.left + 24.01f
            assertTrue("$part: the box ${show(box)} lies on the word ${show(word)}", abs(box.top - word.top) < 3.2f && abs(box.bottom - word.bottom) < 3.2f)
            if (letters == "reno") {
                assertEquals("it begins with the word", word.left, box.left, 0.6f)
                assertEquals("and ends behind its fourth letter", middle, box.right, 0.6f)
            } else {
                assertEquals("it begins behind the fourth letter", middle, box.left, 0.6f)
                assertEquals("and ends with the word", word.right, box.right, 0.6f)
            }
            publish("mark-on-part-of-a-word-$letters", half.currentFile, pages = 1, highlights = listOf("0:${quadBox(box)}"),
                highlightCount = mapOf(0 to 1), marked = listOf("0|Highlight|${quadBox(box)}|$letters"))
        }
    }

    // ---- however the paragraph is set ---------------------------------------------------------------

    @Test
    fun marksFollowInCentredRightAlignedAndJustifiedText() {
        val s = open(fixture("basic.pdf"))
        s.addHighlight(selectWords(s, 0, "Report", "Report"))
        s.addHighlight(selectWords(s, 0, "November", "November"), 0x80D0FF)
        assertEquals(listOf("Report", "November"), s.markups(0).map { textUnder(s, it) })
        val leftOfReport = s.markups(0)[0].quads[0].left
        val leftOfNovember = s.markups(0)[1].quads[0].left

        // a centred title grows to both sides: its last word goes to the right
        val title = paragraphWith(s, 0, "Quarterly")
        assertTrue(s.replaceParagraph(title, "Quarterly Sales Report").changed)
        // a line that ends at the right margin grows to the left
        val date = paragraphWith(s, 0, "November")
        assertTrue(s.replaceParagraph(date, date.text + ", revised").changed)
        val now = s.markups(0)
        assertEquals(listOf("Report", "November"), now.map { textUnder(s, it) })
        for (mark in now) assertRound(s, mark)
        assertTrue("to the right: ${now[0].quads[0].left} from $leftOfReport", now[0].quads[0].left > leftOfReport + 5f)
        assertTrue("to the left: ${now[1].quads[0].left} from $leftOfNovember", now[1].quads[0].left < leftOfNovember - 20f)
        publish("marks-centred-and-right", s.currentFile, pages = 2, highlights = highlightBoxes(now),
            highlightCount = mapOf(0 to 2), marked = marked(s, now))

        // justified: the spaces of a line are stretched, each line by another amount
        val j = open(fixture("justified.pdf"))
        j.addHighlight(selectWords(j, 0, "neighbouring", "paragraphs", 0, 0))
        j.addHighlight(selectWords(j, 0, "right", "margin."), 0x80D0FF)
        assertEquals(listOf("neighbouring paragraphs", "right margin."), j.markups(0).map { textUnder(j, it) })
        assertEquals("over the end of a line", 2, j.markups(0)[1].quads.size)
        val p = paragraphWith(j, 0, "stretches")
        assertTrue(p.text, p.text.startsWith("Justified text stretches"))
        assertTrue(j.replaceParagraph(p, p.text.replace("Justified text stretches", "Justified text, as its name says, gently stretches")).changed)
        val justified = j.markups(0)
        assertEquals(listOf("neighbouring paragraphs", "right margin."), justified.map { textUnder(j, it) })
        for (mark in justified) {
            assertEquals("as many boxes as lines", lineCount(j, 0, mark.quads), mark.quads.size)
            assertRound(j, mark)
        }
        publish("marks-justified", j.currentFile, pages = 1, highlights = highlightBoxes(justified),
            highlightCount = mapOf(0 to 2), marked = marked(j, justified))
    }

    /**
     * As [assertRound], on a page that may be shown turned: the words of [box] stand on one
     * line, the box begins and ends with them the way they run, and is about as high as they are.
     */
    private fun assertRoundTurned(s: PdfSession, page: Int, box: Quad, upright: Boolean) {
        val words = under(s, page, box)
        assertTrue("page $page: a box at ${show(box)} with no word in it", words.isNotEmpty())
        val boxes = words.map { it.second }
        val left = boxes.minOf { it.left }
        val right = boxes.maxOf { it.right }
        val top = boxes.minOf { it.top }
        val bottom = boxes.maxOf { it.bottom }
        val along = if (upright) maxOf(abs(box.left - left), abs(box.right - right)) else maxOf(abs(box.top - top), abs(box.bottom - bottom))
        val across = if (upright) maxOf(abs(box.top - top), abs(box.bottom - bottom)) else maxOf(abs(box.left - left), abs(box.right - right))
        val height = if (upright) boxes[0].bottom - boxes[0].top else boxes[0].right - boxes[0].left
        val label = "page $page: ${show(box)} round ${words.map { it.first + " " + show(it.second) }}"
        for (q in boxes) assertEquals("$label: on one line", if (upright) boxes[0].top else boxes[0].left, if (upright) q.top else q.left, 1f)
        assertTrue("$label: begins and ends with them", along < 0.6f)
        assertTrue("$label: as high as they are", across < 0.25f * height)
    }

    private fun linesTurned(s: PdfSession, page: Int, boxes: List<Quad>, upright: Boolean): Int =
        boxes.flatMap { under(s, page, it) }.map { Math.round(if (upright) it.second.top else it.second.left) }.distinct().size

    @Test
    fun marksFollowOnPagesThatAreShownTurned() {
        // Pages shown turned by a quarter, a half and three quarters, with and without a
        // crop box, and one whose corner is not at nought.
        val s = open(fixture("rotated.pdf"))
        val expected = ArrayList<MarkupInfo>()
        for (page in 0 until s.pageCount) {
            val upright = page == 0 || page == 2 || page == 5
            // "… and a second line below it." – on the sixth page "second offset line"
            val words = if (page == 5) "second offset line" else "second line"
            s.addHighlight(selectWords(s, page, "second", "line", 0, if (page == 5) 0 else 1))
            val was = s.markups(page).single()
            assertEquals("page $page", words, textUnder(s, was))
            assertEquals("page $page", 1, was.quads.size)
            assertRoundTurned(s, page, was.quads[0], upright)

            // A word in front of them: they stand further along their line.
            val p = paragraphWith(s, page, "second")
            val further = if (page == 5) p.text.replace("text second", "text a second") else p.text.replace("and a second", "and so a second")
            assertTrue("page $page", s.replaceParagraph(p, further).changed)
            val one = s.markups(page).single()
            assertEquals("page $page", words, textUnder(s, one))
            assertEquals("page $page: one line, one box", 1, one.quads.size)
            assertEquals("page $page", 1, linesTurned(s, page, one.quads, upright))
            assertRoundTurned(s, page, one.quads[0], upright)
            val went = if (upright) abs(one.quads[0].left - was.quads[0].left) else abs(one.quads[0].top - was.quads[0].top)
            assertTrue("page $page: it went along the line with them, by $went", went > 8f)
            val stayed = if (upright) abs(one.quads[0].top - was.quads[0].top) else abs(one.quads[0].left - was.quads[0].left)
            assertTrue("page $page: and is on the line it was on, off by $stayed", stayed < 0.6f)

            // More words in front of them: the line ends between them, and there is a box on either line.
            val q = paragraphWith(s, page, "second")
            val parted = if (page == 5) q.text.replace("a second", "and then a second") else q.text.replace("and so a second", "and then quite a second")
            assertTrue("page $page", s.replaceParagraph(q, parted).changed)
            val two = s.markups(page).single()
            assertEquals("page $page", words, textUnder(s, two))
            assertEquals("page $page: two lines", 2, linesTurned(s, page, two.quads, upright))
            assertEquals("page $page: two boxes", 2, two.quads.size)
            for (box in two.quads) assertRoundTurned(s, page, box, upright)
            expected.add(two)
        }
        val again = reopen(s.currentFile)
        for (page in 0 until again.pageCount) {
            assertEquals("page $page", if (page == 5) "second offset line" else "second line", textUnder(again, again.markups(page).single()))
        }
        publish("marks-on-turned-pages", s.currentFile, pages = 7, highlights = highlightBoxes(expected),
            highlightCount = (0 until 7).associateWith { 1 }, marked = marked(s, expected))
    }

    // ---- links ------------------------------------------------------------------------------------

    private fun link(dict: COSDictionary, height: Float, box: Quad, quads: Boolean, target: String) {
        dict.setItem(COSName.SUBTYPE, COSName.getPDFName("Link"))
        dict.setItem(COSName.getPDFName("Border"), numbers(0f, 0f, 0f))
        val action = COSDictionary()
        action.setItem(COSName.S, COSName.getPDFName("URI"))
        action.setItem(COSName.getPDFName("URI"), COSString(target))
        dict.setItem(COSName.A, action)
        // a point of margin round the words, as link boxes have
        dict.setItem(COSName.RECT, numbers(box.left - 1f, height - box.bottom - 1f, box.right + 1f, height - box.top + 1f))
        if (quads) {
            dict.setItem(
                COSName.getPDFName("QuadPoints"),
                numbers(box.left, height - box.top, box.right, height - box.top, box.left, height - box.bottom, box.right, height - box.bottom),
            )
        }
    }

    /** Where each link of a page leads, in the order of the file. */
    private fun targets(file: File, page: Int): List<String> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val list = doc.getPage(page).cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return@use emptyList()
            (0 until list.size()).mapNotNull { list.getObject(it) as? COSDictionary }
                .filter { it.getNameAsString(COSName.SUBTYPE) == "Link" }
                .map { (it.getDictionaryObject(COSName.A) as COSDictionary).getString(COSName.getPDFName("URI")) }
        }
    }

    @Test
    fun aLinkGoesWithItsWordsAndIsTwoWhereTheyStandOnTwoLines() {
        // The report's own link, a box over "Hotel: Costs for", and one more over three words
        // of the next line, with a box for each line as some programs write them.
        val plain = fixture("flow.pdf")
        val probe = open(plain)
        val opening = wordBox(probe, 1, "longer", "hours")
        val original = withAnnotation(plain, 1) { dict, height -> link(dict, height, opening, quads = true, target = "https://example.org/hours") }
        val s = open(original)
        fun links() = lying(s.currentFile, 1, "Link")
        fun under() = links().map { textUnder(s, 1, it) }
        assertEquals(listOf("Hotel: Costs for", "longer opening hours"), under())
        val before = links()
        val records = (0 until 4).map { record(s, it) }

        // Words put in between the linked words are part of the link; what stands behind them is pushed along.
        val hotel = paragraphWith(s, 1, "Hotel:")
        assertTrue(s.replaceParagraph(hotel, hotel.text.replace("Hotel: Costs for", "Hotel: Costs, as everyone had expected, for")).changed)
        assertEquals(listOf("Hotel: Costs, as everyone had expected, for", "longer opening hours"), under())
        assertEquals(listOf("https://example.org/hotel", "https://example.org/hours"), targets(s.currentFile, 1))
        val grown = links()
        assertEquals("still two links", 2, grown.size)
        assertEquals("the first has its one box", 1, grown[0].size)
        assertEquals("it begins where it began", before[0][0].left, grown[0][0].left, 0.01f)
        assertTrue("and is as much longer as the words are: ${show(grown[0][0])}", grown[0][0].right > before[0][0].right + 100f)
        assertEquals("as high as it was", before[0][0].bottom - before[0][0].top, grown[0][0].bottom - grown[0][0].top, 0.01f)
        // The other's words were pushed along, and the line ends between them now ("… longer
        // opening / hours …"): it is one link still, with a box for each of the two lines.
        assertEquals("a box for each line", 2, grown[1].size)
        assertEquals(2, lineCount(s, 1, grown[1]))
        assertEquals(listOf("longer opening", "hours"), grown[1].map { textUnder(s, 1, listOf(it)) })
        for (box in grown[1]) {
            assertRound(s, 1, box)
            assertEquals("as high as it was", before[1][0].bottom - before[1][0].top, box.bottom - box.top, 0.01f)
        }
        // its outline is round both boxes, with the margin it had
        val outline = outlines(s.currentFile, 1, "Link")[1]
        assertEquals(grown[1].minOf { it.left } - 1f, outline.left, 0.01f)
        assertEquals(grown[1].maxOf { it.right } + 1f, outline.right, 0.01f)
        assertEquals(grown[1].minOf { it.top } - 1f, outline.top, 0.01f)
        assertEquals(grown[1].maxOf { it.bottom } + 1f, outline.bottom, 0.01f)
        publish("links-go-with-their-words", s.currentFile, pages = 4, links = listOf("1>uri", "1>uri"),
            marked = links().flatMap { boxes -> boxes.map { marked(s, 1, "Link", it) } })

        // A line of words more between them: the first link's words stand on two lines now.
        // A box cannot go round the end of a line, so it is two links, both to the same place.
        val longer = paragraphWith(s, 1, "Hotel:")
        val e = editAcross(
            s, longer,
            longer.text.replace("as everyone had expected,", "as everyone who had read the treasurer's notes of the last three years had expected,"),
            "hotel", parted = 1,
        )
        assertTrue(e.result.changed)
        val split = links()
        assertEquals(3, split.size)
        val to = targets(s.currentFile, 1)
        assertEquals(2, to.count { it == "https://example.org/hotel" })
        assertEquals(1, to.count { it == "https://example.org/hours" })
        val parts = split.indices.filter { to[it] == "https://example.org/hotel" }.map { split[it] }
        assertEquals("one box each", listOf(1, 1), parts.map { it.size })
        assertEquals(
            "Hotel: Costs, as everyone who had read the treasurer's notes of the last three years had expected, for",
            parts.sortedBy { it[0].top }.joinToString(" ") { textUnder(s, 1, it) },
        )
        assertEquals("on two lines", 14f, abs(parts[0][0].top - parts[1][0].top), 0.01f)
        // the link that has a box for each line is one link, whatever lines its words stand on
        val hours = split[to.indexOf("https://example.org/hours")]
        assertEquals("longer opening hours", textUnder(s, 1, hours))
        assertEquals("as many boxes as lines", lineCount(s, 1, hours), hours.size)
        for (box in hours) assertRound(s, 1, box)
        publish("link-on-two-lines", s.currentFile, pages = 4, links = listOf("1>uri", "1>uri", "1>uri"),
            marked = split.flatMap { boxes -> boxes.map { marked(s, 1, "Link", it) } })

        // The linked words taken out: no link is left on what stands there now.
        val last = paragraphWith(s, 1, "Hotel:")
        val cut = last.text.substring(0, last.text.indexOf("Hotel:")) + "Fuel" + last.text.substring(last.text.indexOf(" for fuel") + " for fuel".length)
        assertTrue(cut.startsWith("Fuel and insurance rose"))
        assertTrue(s.replaceParagraph(last, cut).changed)
        assertEquals(listOf("https://example.org/hours"), targets(s.currentFile, 1))
        assertEquals(listOf("longer opening hours"), under())

        // And undone, step by step, to what it was.
        repeat(3) { assertNotNull(s.undo()) }
        assertSame(original, s.currentFile)
        assertEquals(listOf("Hotel: Costs for", "longer opening hours"), under())
        for (i in 0 until 4) assertSamePage(records[i], record(s, i))
    }

    // ---- marks made by other programs ---------------------------------------------------------------

    @Test
    fun marksMadeElsewhereFollowTheirWords() {
        // Highlights written in the usual order and in the order the specification's text
        // gives, one with nothing but a box, and an underline; their boxes end in the middle
        // of words, as boxes drawn by hand do.
        val original = fixture("annotated.pdf")
        val s = open(original)
        val before = s.markups(0)
        assertEquals(listOf(MarkupKind.HIGHLIGHT, MarkupKind.HIGHLIGHT, MarkupKind.HIGHLIGHT, MarkupKind.UNDERLINE), before.map { it.kind })
        val words = before.map { textUnder(s, it) }
        assertEquals(listOf("The first paragraph", "third quarter. Sales grew steadily", "expects the trend to", "any major surprises."), words)
        // how far beyond the end of its last word each box went (or how far short of it it ended)
        val pristine = open(original)
        val beyond = before.map { it.quads.last().right - under(pristine, 0, it.quads.last()).last().second.right }
        assertTrue("one ends in the middle of the word after its last, one in the middle of its last word: $beyond", beyond[2] > 5f && beyond[3] < -5f)
        fun sameMarks(label: String, expected: List<String>): List<MarkupInfo> {
            val now = s.markups(0)
            assertEquals(label, before.map { it.kind }, now.map { it.kind })
            assertEquals(label, before.map { it.colorRgb }, now.map { it.colorRgb })
            assertEquals(label, expected, now.map { textUnder(s, it) })
            for ((i, mark) in now.withIndex()) {
                assertEquals("$label: as many boxes as lines", lineCount(s, 0, mark.quads), mark.quads.size)
                // Each begins with its first word and ends as far into its last word as it
                // did – to the letter: a box ends where a letter ends now.
                val first = under(s, 0, mark.quads.first()).first().second
                val last = under(s, 0, mark.quads.last()).last().second
                assertEquals("$label: mark $i begins with its first word", first.left, mark.quads.first().left, 0.6f)
                assertEquals("$label: mark $i ends where it did in its last word", beyond[i], mark.quads.last().right - last.right, 4f)
                assertEquals("$label: mark $i is as high as it was", before[i].quads[0].bottom - before[i].quads[0].top, mark.quads[0].bottom - mark.quads[0].top, 0.01f)
            }
            return now
        }

        // a few words more in the first line, and the paragraph has as many lines as before
        val first = paragraphWith(s, 0, "revenue")
        val result = s.replaceParagraph(first, first.text.replace("talks about revenue", "talks about the revenue and the profit"))
        assertTrue(result.changed)
        assertEquals("nothing had to move", TextFlow.NOT_NEEDED, result.flow)
        val shifted = sameMarks("as many lines", words)
        assertEquals("the first is where it was", before[0].quads[0].left, shifted[0].quads[0].left, 0.5f)
        assertTrue("the others are not", (1..3).all { i -> abs(shifted[i].quads[0].left - before[i].quads[0].left) > 5f || abs(shifted[i].quads[0].top - before[i].quads[0].top) > 5f })
        val again = reopen(s.currentFile)
        assertEquals(words, again.markups(0).map { textUnder(again, it) })
        publish("marks-made-elsewhere", s.currentFile, pages = 2, highlights = highlightBoxes(shifted.filter { it.kind == MarkupKind.HIGHLIGHT }),
            highlightCount = mapOf(0 to 3))

        // two lines more, and what is below moves down
        val longer = paragraphWith(s, 0, "revenue")
        val more = s.replaceParagraph(longer, longer.text.replace("The first paragraph", "The first paragraph, which the board asked for at its meeting in the autumn and which was written by the treasurer and read by two of the members,"))
        assertEquals(TextFlow.MOVED, more.flow)
        assertTrue(more.movedBy > 14f)
        // (the word the first mark ends with has a comma behind it now)
        val moved = sameMarks("two lines more", listOf("The first paragraph,") + words.drop(1))
        // That comma was put in behind the last marked word, as a word might have been: it is
        // beside the mark and not in it.
        val comma = under(s, 0, moved[0].quads[0]).last().second
        assertTrue("the mark ends before the comma: ${show(moved[0].quads[0])} in ${show(comma)}", moved[0].quads[0].right < comma.right - 2f)
        assertEquals("with the letter in front of it", comma.right - 3.3f, moved[0].quads[0].right, 0.6f)
        publish("marks-made-elsewhere-moved", s.currentFile, pages = 2, highlights = highlightBoxes(moved.filter { it.kind == MarkupKind.HIGHLIGHT }),
            highlightCount = mapOf(0 to 3))

        assertNotNull(s.undo())
        assertNotNull(s.undo())
        assertSame(original, s.currentFile)
        assertEquals(before.map { m -> m.quads.map { show(it) } }, s.markups(0).map { m -> m.quads.map { show(it) } })
    }

    @Test
    fun underlinesStrikeOutsAndHiddenMarksFollowAndWhatHangsOnAMarkGoesWithIt() {
        val plain = fixture("flow.pdf")
        val probe = open(plain)
        val struck = wordBox(probe, 0, "busy", "year")
        val wavy = wordBox(probe, 0, "open", "days")
        val under = wordBox(probe, 0, "coaching", "launches")
        val hidden = wordBox(probe, 0, "winter", "rains,")
        val noted = wordBox(probe, 0, "boathouse", "roof")
        var file = withAnnotation(plain, 0) { dict, height -> markup(dict, height, "StrikeOut", struck) }
        file = withAnnotation(file, 0) { dict, height -> markup(dict, height, "Squiggly", wavy, color = floatArrayOf(0f, 0.5f, 0f)) }
        file = withAnnotation(file, 0) { dict, height -> markup(dict, height, "Underline", under, color = floatArrayOf(0f, 0f, 1f)) }
        file = withAnnotation(file, 0) { dict, height ->
            markup(dict, height, "Highlight", hidden)
            dict.setItem(COSName.F, COSInteger.get(2))
        }
        // a highlight with a note: the window the note opens in, and an answer to the note
        file = withAnnotation(file, 0) { dict, height ->
            markup(dict, height, "Highlight", noted, color = floatArrayOf(1f, 1f, 0f))
            dict.setItem(COSName.CONTENTS, COSString("Who paid for this?"))
            val popup = COSDictionary()
            popup.setItem(COSName.TYPE, COSName.ANNOT)
            popup.setItem(COSName.SUBTYPE, COSName.getPDFName("Popup"))
            popup.setItem(COSName.RECT, numbers(400f, 600f, 560f, 700f))
            popup.setItem(COSName.PARENT, dict)
            dict.setItem(COSName.getPDFName("Popup"), popup)
        }
        file = withAnswer(file, 0)
        val s = open(file)
        fun kinds() = listOf("StrikeOut", "Squiggly", "Underline", "Highlight").associateWith { kind -> lying(s.currentFile, 0, kind).map { textUnder(s, 0, it) } }
        val was = mapOf(
            "StrikeOut" to listOf("busy year"), "Squiggly" to listOf("open days"), "Underline" to listOf("coaching launches"),
            "Highlight" to listOf("winter rains,", "boathouse roof"),
        )
        assertEquals(was, kinds())
        assertEquals("five marks, a window and an answer", 7, annotationCounts(s.currentFile, 0..0)[0])
        val struckWas = lying(s.currentFile, 0, "StrikeOut").single().single()

        // Words in front of all of them: each is found on its words again, further along or a line lower.
        val alpha = paragraphWith(s, 0, "Alpha:")
        val e = editAcross(s, alpha, alpha.text.replace("Alpha: The club", "Alpha: As the secretary told the meeting, the club"), "alpha")
        assertEquals(was, kinds())
        assertEquals(7, annotationCounts(s.currentFile, 0..0)[0])
        for (kind in was.keys) for (boxes in lying(s.currentFile, 0, kind)) {
            assertEquals("$kind: as many boxes as lines", lineCount(s, 0, boxes), boxes.size)
            for (box in boxes) assertRound(s, 0, box)
        }
        val struckNow = lying(s.currentFile, 0, "StrikeOut").single().single()
        assertTrue("it went with its words: ${show(struckNow)}", struckNow.left > struckWas.left + 50f)
        // Each is drawn where it is now – a line through its words, a wavy one under them, a
        // straight one under them –, and not left to the viewer to draw or not.
        for (kind in listOf("StrikeOut", "Squiggly", "Underline")) {
            val boxes = lying(s.currentFile, 0, kind).single()
            val drawing = drawings(s.currentFile, 0, kind).single()
            assertNotNull("$kind is drawn", drawing)
            drawing!!
            assertTrue("$kind: what draws it is as large as its box", drawing.fits)
            assertTrue("$kind: in its colour: ${drawing.content}", drawing.content.contains(" RG\n"))
            assertEquals("$kind: a line for each box", boxes.size, drawing.strokes.size)
            for ((n, box) in boxes.withIndex()) {
                val stroke = drawing.strokes[n]
                assertEquals("$kind: from where the box begins", box.left, stroke.first().first, 0.01f)
                assertEquals("$kind: to where it ends", box.right, stroke.last().first, 0.01f)
                // how far down the box: 0 at its top, 1 at its bottom
                val down = stroke.map { (it.second - box.top) / (box.bottom - box.top) }
                when (kind) {
                    "StrikeOut" -> assertTrue("through the middle of the small letters: $down", down.all { it in 0.4f..0.7f })
                    "Underline" -> assertTrue("under the letters: $down", down.all { it in 0.8f..0.95f })
                    else -> {
                        assertTrue("under the letters: $down", down.all { it in 0.8f..1f })
                        assertTrue("up and down: $down", stroke.size >= 4 && down.distinct().size >= 2)
                    }
                }
            }
        }
        assertEquals(listOf(MarkupKind.STRIKEOUT, MarkupKind.SQUIGGLY, MarkupKind.UNDERLINE, MarkupKind.HIGHLIGHT), s.markups(0).map { it.kind })
        assertTrue(e.result.changed)
        publish("other-marks-follow", s.currentFile, pages = 4, highlightCount = mapOf(0 to 1),
            marked = listOf("StrikeOut", "Squiggly", "Underline").flatMap { kind -> lying(s.currentFile, 0, kind).flatMap { boxes -> boxes.map { marked(s, 0, kind, it) } } })

        // The sentence with the note is taken out: the highlight goes, and its window and the answer with it.
        val again = paragraphWith(s, 0, "Alpha:")
        val sentence = "The boathouse roof was repaired before the winter rains, slightly under budget. "
        assertTrue(again.text.contains(sentence))
        assertTrue(s.replaceParagraph(again, again.text.replace(sentence, "")).changed)
        assertEquals(
            mapOf("StrikeOut" to listOf("busy year"), "Squiggly" to listOf("open days"), "Underline" to listOf("coaching launches"), "Highlight" to emptyList()),
            kinds(),
        )
        assertEquals("three marks are left", 3, annotationCounts(s.currentFile, 0..0)[0])
        assertAbsent(reopenedCopy(s), "Who paid for this?", "The city did.")
    }

    /** An answer to the last annotation of a page, as a note that is a reply to it. */
    private fun withAnswer(source: File, page: Int): File {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        val target = File(tmp.newFolder(), source.name)
        PDDocument.load(source).use { doc ->
            val p = doc.getPage(page)
            val old = p.cosObject.getDictionaryObject(COSName.ANNOTS) as COSArray
            val parent = old.getObject(old.size() - 1) as COSDictionary
            val list = COSArray()
            for (i in 0 until old.size()) list.add(old.get(i))
            list.add(parent.getDictionaryObject(COSName.getPDFName("Popup")))
            val answer = COSDictionary()
            answer.setItem(COSName.TYPE, COSName.ANNOT)
            answer.setItem(COSName.SUBTYPE, COSName.getPDFName("Text"))
            answer.setItem(COSName.F, COSInteger.get(28))
            answer.setItem(COSName.RECT, parent.getDictionaryObject(COSName.RECT))
            answer.setItem(COSName.CONTENTS, COSString("The city did."))
            answer.setItem(COSName.getPDFName("IRT"), parent)
            answer.setItem(COSName.P, p.cosObject)
            list.add(answer)
            p.cosObject.setItem(COSName.ANNOTS, list)
            doc.save(target)
        }
        return target
    }

    /** The document as a copy of it has it: written anew, with nothing in it that the document does not show any more. */
    private fun reopenedCopy(s: PdfSession): File {
        val copy = File(tmp.newFolder(), "copy.pdf")
        s.exportTo(copy)
        return copy
    }

    @Test
    fun aBoxThatLiesOnOtherTextAsWellIsNotThisParagraphsAndIsLeftAsItIs() {
        val plain = fixture("flow.pdf")
        val probe = open(plain)
        val end = wordBox(probe, 0, "were", "city.")           // the last line of the first paragraph
        val begin = wordBox(probe, 0, "Bravo:", "crews")       // the first line of the second
        // one box drawn over both lines, and a link around the two paragraphs
        val both = Quad(72f, end.top, 200f, end.top, 200f, begin.bottom, 72f, begin.bottom)
        var file = withAnnotation(plain, 0) { dict, height -> markup(dict, height, "Highlight", both) }
        file = withAnnotation(file, 0) { dict, height ->
            link(dict, height, Quad(70f, 88f, 525f, 88f, 525f, 200f, 70f, 200f), quads = false, target = "https://example.org/both")
        }
        val s = open(file)
        val highlight = lying(s.currentFile, 0, "Highlight")
        val around = lying(s.currentFile, 0, "Link")
        assertTrue(textUnder(s, 0, highlight.single()).contains("Bravo:"))

        // the first paragraph is changed where it stands: neither is touched
        val alpha = paragraphWith(s, 0, "Alpha:")
        assertTrue(s.replaceParagraph(alpha, alpha.text.replace("a busy year", "a very busy year"), reflow = false).changed)
        assertEquals(highlight.map { it.map { q -> show(q) } }, lying(s.currentFile, 0, "Highlight").map { it.map { q -> show(q) } })
        assertEquals(around.map { it.map { q -> show(q) } }, lying(s.currentFile, 0, "Link").map { it.map { q -> show(q) } })
        assertEquals(2, annotationCounts(s.currentFile, 0..0)[0])
    }

    // ---- helpers for marks that this app does not make ----------------------------------------------

    /** Puts an annotation on a page of [source], as another program would have, and gives the new file. */
    private fun withAnnotation(source: File, page: Int, build: (COSDictionary, Float) -> Unit): File {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        val target = File(tmp.newFolder(), source.name)
        PDDocument.load(source).use { doc ->
            val p = doc.getPage(page)
            val dict = COSDictionary()
            dict.setItem(COSName.TYPE, COSName.ANNOT)
            dict.setItem(COSName.F, COSInteger.get(4))
            dict.setItem(COSName.P, p.cosObject)
            build(dict, p.mediaBox.height)
            val list = COSArray()
            (p.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray)?.let { old -> for (i in 0 until old.size()) list.add(old.get(i)) }
            list.add(dict)
            p.cosObject.setItem(COSName.ANNOTS, list)
            doc.save(target)
        }
        return target
    }

    private fun numbers(vararg values: Float): COSArray = COSArray().also { a -> for (v in values) a.add(COSFloat(v)) }

    /** Text markup of [kind] over boxes given as the page shows them (left, top, right, bottom from the top of the page). */
    private fun markup(dict: COSDictionary, height: Float, kind: String, vararg boxes: Quad, color: FloatArray = floatArrayOf(1f, 0f, 0f)) {
        dict.setItem(COSName.SUBTYPE, COSName.getPDFName(kind))
        dict.setItem(COSName.C, numbers(*color))
        val quads = COSArray()
        for (b in boxes) for (v in floatArrayOf(b.left, height - b.top, b.right, height - b.top, b.left, height - b.bottom, b.right, height - b.bottom)) quads.add(COSFloat(v))
        dict.setItem(COSName.getPDFName("QuadPoints"), quads)
        dict.setItem(COSName.RECT, numbers(boxes.minOf { it.left }, height - boxes.maxOf { it.bottom }, boxes.maxOf { it.right }, height - boxes.minOf { it.top }))
    }

    /** The annotations of one kind on a page, as the file has them: each with its boxes (one for each line, or the one it has), as the page shows them. */
    private fun lying(file: File, page: Int, kind: String): List<List<Quad>> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val height = p.mediaBox.height
            val out = ArrayList<List<Quad>>()
            val list = p.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return@use out
            for (i in 0 until list.size()) {
                val dict = list.getObject(i) as? COSDictionary ?: continue
                if (dict.getNameAsString(COSName.SUBTYPE) != kind) continue
                val q = dict.getDictionaryObject(COSName.getPDFName("QuadPoints")) as? COSArray
                val boxes = ArrayList<Quad>()
                fun number(a: COSArray, k: Int) = (a.getObject(k) as com.tom_roush.pdfbox.cos.COSNumber).floatValue()
                if (q != null && q.size() >= 8) {
                    for (n in 0 until q.size() / 8) {
                        val xs = (0 until 4).map { number(q, n * 8 + 2 * it) }
                        val ys = (0 until 4).map { height - number(q, n * 8 + 2 * it + 1) }
                        boxes.add(Quad(xs.min(), ys.min(), xs.max(), ys.min(), xs.max(), ys.max(), xs.min(), ys.max()))
                    }
                } else {
                    val r = dict.getDictionaryObject(COSName.RECT) as COSArray
                    val l = number(r, 0); val b = number(r, 1); val rr = number(r, 2); val t = number(r, 3)
                    boxes.add(Quad(l, height - t, rr, height - t, rr, height - b, l, height - b))
                }
                out.add(boxes)
            }
            out
        }
    }

    /** What draws an annotation: its content, whether it is said to be as large as the annotation's box, and the lines it strokes (points as the page shows them). */
    private class Drawing(val content: String, val fits: Boolean, val strokes: List<List<Pair<Float, Float>>>)

    /** What draws each annotation of one kind on a page; null for one that has nothing of its own to be drawn with. */
    private fun drawings(file: File, page: Int, kind: String): List<Drawing?> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val height = p.mediaBox.height
            val list = p.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return@use emptyList()
            fun numbers(a: Any?): List<Float> =
                (a as? COSArray)?.let { arr -> (0 until arr.size()).map { (arr.getObject(it) as com.tom_roush.pdfbox.cos.COSNumber).floatValue() } } ?: emptyList()
            (0 until list.size()).mapNotNull { list.getObject(it) as? COSDictionary }
                .filter { it.getNameAsString(COSName.SUBTYPE) == kind }
                .map { dict ->
                    val stream = (dict.getDictionaryObject(COSName.AP) as? COSDictionary)?.getDictionaryObject(COSName.N) as? com.tom_roush.pdfbox.cos.COSStream
                        ?: return@map null
                    val content = stream.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) }
                    val box = numbers(stream.getDictionaryObject(COSName.BBOX))
                    val rect = numbers(dict.getDictionaryObject(COSName.RECT))
                    val point = Regex("""(-?\d+(?:\.\d+)?) (-?\d+(?:\.\d+)?) [ml]\b""")
                    val strokes = content.lines().filter { it.trimEnd().endsWith(" S") }.map { line ->
                        point.findAll(line).map { it.groupValues[1].toFloat() to height - it.groupValues[2].toFloat() }.toList()
                    }
                    Drawing(content, box.size == 4 && rect.size == 4 && (0 until 4).all { abs(box[it] - rect[it]) < 0.001f }, strokes)
                }
        }
    }

    /** The outline (/Rect) of each annotation of one kind on a page, as the page shows it. */
    private fun outlines(file: File, page: Int, kind: String): List<Quad> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val height = p.mediaBox.height
            val list = p.cosObject.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: return@use emptyList()
            (0 until list.size()).mapNotNull { list.getObject(it) as? COSDictionary }
                .filter { it.getNameAsString(COSName.SUBTYPE) == kind }
                .map { dict ->
                    val r = dict.getDictionaryObject(COSName.RECT) as COSArray
                    val v = (0 until 4).map { (r.getObject(it) as com.tom_roush.pdfbox.cos.COSNumber).floatValue() }
                    Quad(v[0], height - v[3], v[2], height - v[3], v[2], height - v[1], v[0], height - v[1])
                }
        }
    }

    private fun wordBox(s: PdfSession, page: Int, from: String, to: String): Quad {
        val a = s.wordBoxes(page).first { it.first == from }.second
        val b = s.wordBoxes(page).first { it.first == to && abs(it.second.top - a.top) < 1f && it.second.left >= a.left }.second
        return Quad(a.left, a.top, b.right, a.top, b.right, a.bottom, a.left, a.bottom)
    }

    @Suppress("unused")
    private fun string(value: String) = COSString(value)
}
