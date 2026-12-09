package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowItem
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowSurvey
import io.github.legacylive88.simplepdfs.pdfcore.internal.Graphic
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageText
import io.github.legacylive88.simplepdfs.pdfcore.internal.Survey
import io.github.legacylive88.simplepdfs.pdfcore.internal.TextLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Before anything is moved a page is looked at beside its neighbours, to find out what a
 * reader knows without thinking: which lines are the running head and the page number –
 * they stay where they are, whatever is edited – and how far down the text of this document
 * goes on its pages, which is where a page is full.
 */
@RunWith(RobolectricTestRunner::class)
class FlowSurveyTest : PdfTestBase() {

    /** Looks at [page] of a test document with the given other pages beside it. */
    private fun survey(name: String, page: Int, vararg beside: Int): Survey {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(fixture(name)).use { doc ->
            val pt = PageText.extract(doc.getPage(page), page, 0)
            val others = beside.map { FlowSurvey.summarise(PageText.extract(doc.getPage(it), it, 0)) }
            FlowSurvey.survey(pt, FlowSurvey.summarise(pt), others)
        }
    }

    private fun text(item: FlowItem): String? = (item.source as? TextLine)?.text

    private fun lines(s: Survey): List<FlowItem> = s.page.items.filter { it.source is TextLine }

    private fun furniture(s: Survey): List<String> = lines(s).filter { it.furniture }.mapNotNull { text(it) }

    @Test
    fun runningHeadsAndPageNumbersAreKnownByStandingOnTheNextPageToo() {
        val s = survey("flow.pdf", 1, 0, 2)
        val found = furniture(s)
        assertEquals("the running head and the page number: $found", 2, found.size)
        assertTrue(found.toString(), found.any { it.startsWith("Riverside Rowing Club") })
        assertTrue(found.toString(), found.any { it == "Page 2 of 4" })
        // the rule under the running head belongs to it; the rule under a heading of the text does not
        val rules = s.page.items.filter { it.source is Graphic && it.furniture }
        assertEquals("one rule, under the running head: ${rules.map { it.top }}", 1, rules.size)
        assertTrue(rules[0].top < 50f)
        // and the text of the page is text
        assertTrue(lines(s).filter { !it.furniture }.size > 8)
        assertEquals(11f, s.bodySize, 0.01f)
    }

    @Test
    fun aPageNumberAtTheFootIsKnownWithoutAnotherPageToCompare() {
        val s = survey("basic.pdf", 0)
        assertEquals(listOf("Page 1 of 2"), furniture(s))
    }

    @Test
    fun aLongParagraphThatBeginsAlikeOnEveryPageIsText() {
        // Every page of this document begins "Line 1 of page N carries …", "Line 2 of page N
        // …": the same lines at the same height but for a number, as a running head would be.
        // They are the first lines of a paragraph of thirty, though, and that is text.
        val s = survey("big.pdf", 1, 0, 2)
        val found = furniture(s)
        assertEquals("only the heading that every page has: $found", 1, found.size)
        assertTrue(found[0], found[0].startsWith("Section"))
        val body = lines(s).filter { !it.furniture }
        assertEquals(30, body.size)
        assertEquals("all of one paragraph", 1, body.map { it.paragraph }.toSet().size)
    }

    @Test
    fun aPageIsFullWhereThePagesOfTheDocumentEnd() {
        // The second page of the report is half empty; the first and the last are full, and
        // end on the same line: that is how far down text goes in this document.
        val short = survey("flow.pdf", 1, 0, 2, 3)
        assertTrue("the page's own text ends at ${short.ownLast}", short.ownLast < 300f)
        assertEquals(772f, short.page.lastBaseline, 0.6f)
        assertTrue("nothing is drawn below ${short.page.lowestEdge}", short.page.lowestEdge >= short.page.lastBaseline && short.page.lowestEdge < 795f)
        assertEquals("the pages of the report begin at the same line", 72f, short.firstBaseline, 1f)

        // With no page to go by, a margin as wide as the one at the top is kept at the foot.
        val alone = survey("columns.pdf", 0)
        assertTrue("its own text ends at ${alone.ownLast}", alone.ownLast < 200f)
        assertTrue("a page of 792 points is full at ${alone.page.lastBaseline}", alone.page.lastBaseline in 700f..745f)

        // What is on a page already may be there: a page is never fuller than itself.
        val full = survey("flow.pdf", 3, 2)
        assertTrue(full.page.lastBaseline >= full.ownLast)
    }

    @Test
    fun textUpTheMarginAndAGroundBelongToThePage() {
        val s = survey("flow_odd.pdf", 0)
        val sideways = s.page.items.filter { it.source is TextLine && !it.isText }
        assertEquals("one line runs up the margin", 1, sideways.size)
        assertTrue(text(sideways[0])!!, text(sideways[0])!!.startsWith("Printed for the members"))
        assertTrue("it is no part of the text that moves", sideways[0].pageLevel)
        assertFalse(lines(s).any { it.isText && (it.pageLevel || it.furniture) })
    }

    @Test
    fun whatStandsByItselfInTheMarginAtTheFootBelongsToThePage() {
        // Page 1 is full to the last line. Below the text, on this page only: a small picture
        // in the corner (initials) and a short rule.
        val s = survey("flow_foot.pdf", 0, 1, 2)
        assertEquals("text may go as far down as it does", 772f, s.page.lastBaseline, 0.5f)
        val margin = s.page.items.filter { it.margin }
        assertEquals("the picture and the rule: ${margin.map { it.top }}", 2, margin.size)
        assertTrue(margin.all { it.furniture && it.top > 780f })
        assertEquals(1, margin.count { (it.source as Graphic).kind == Graphic.IMAGE })
        assertEquals(1, margin.count { (it.source as Graphic).kind == Graphic.PATH })
        // nothing of the text is taken for it
        assertTrue(lines(s).none { it.furniture })

        // Page 2 ends with a line to sign on. The signature hangs below the rule, most of it
        // in the margin – but it lies on that rule, and the rule is part of the line.
        val t = survey("flow_foot.pdf", 1, 0, 2)
        assertTrue(t.page.items.none { it.margin })
        val picture = t.page.items.single { (it.source as? Graphic)?.kind == Graphic.IMAGE }
        assertTrue("more than half of it is below the last line", (picture.top + picture.bottom) / 2f > t.page.lastBaseline + 3f)
        assertFalse(picture.furniture)

        // Page 3, a letter: the rules beside "Signed" and "Date" are part of their line.
        val u = survey("flow_foot.pdf", 2, 1, 0)
        assertTrue(u.page.items.none { it.margin })
        assertTrue(lines(u).none { it.furniture })
    }

    @Test
    fun whatStandsRightUnderALabelBelongsToTheTextAndAStripeAcrossThePageDoesNot() {
        // Page 1 of a form is full to its last line, the label "Notes:". The three lines to
        // write on are below it, in the margin, and across the very foot of the page is a stripe.
        val s = survey("flow_form.pdf", 0, 1, 2, 3)
        assertEquals(772f, s.page.lastBaseline, 0.5f)
        val below = s.page.items.filter { it.source is Graphic && it.top > s.page.lastBaseline + 1.2f * s.bodySize }
        assertEquals("three lines to write on and the stripe: ${below.map { it.top }}", 4, below.size)
        val margin = s.page.items.filter { it.margin }
        assertEquals("the stripe and nothing else: ${margin.map { it.top }}", 1, margin.size)
        assertTrue(margin[0].left < 1f && margin[0].right > 594f && margin[0].top > 830f)
        assertTrue("the lines to write on belong to their label", below.filter { it !== margin[0] }.none { it.furniture })
        assertTrue(lines(s).none { it.furniture })

        // Page 4 ends with a table without lines down it: the last row stands on the last
        // line of the page and the rule under it in the margin – it is the row's all the same.
        val t = survey("flow_form.pdf", 3, 2, 1, 0)
        assertEquals(772f, t.page.lastBaseline, 0.5f)
        val rule = t.page.items.filter { it.source is Graphic }.maxBy { it.top }
        assertTrue("in the margin: ${rule.top}", rule.top > t.page.lastBaseline + 1.2f * t.bodySize)
        assertFalse(rule.margin)
        assertFalse(rule.furniture)
        assertTrue(t.page.items.none { it.margin })
        assertTrue(lines(t).none { it.furniture })
    }
}
