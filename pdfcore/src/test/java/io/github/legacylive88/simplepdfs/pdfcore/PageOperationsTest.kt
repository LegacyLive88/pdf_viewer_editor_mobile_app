package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Operations on whole pages. The test document `page_tree.pdf` has six pages in a page tree
 * with several levels, inherited page sizes, a rotated page, page labels (i, ii, 1, 2, 3, 4),
 * two bookmarks and a link; see tools/make_fixtures.py.
 */
@RunWith(RobolectricTestRunner::class)
class PageOperationsTest : PdfTestBase() {

    private val words = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot")
    private val sizes = listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792")

    /** Which of the six original pages each page of the document is now, by what is written on it. */
    private fun pagesOf(s: PdfSession): List<Int> = (0 until s.pageCount).map { i ->
        val text = s.pageTextContent(i)
        val hits = words.indices.filter { text.contains("Tree page ${it + 1} ${words[it]}") }
        assertEquals("page $i must be exactly one of the original pages: $text", 1, hits.size)
        assertTrue(text.contains("Only page ${hits[0] + 1} says ${words[hits[0]].uppercase()} here."))
        hits[0]
    }

    private fun sizesOf(s: PdfSession): List<String> =
        (0 until s.pageCount).map { s.pageSize(it).let { size -> "${size.width.toInt()}x${size.height.toInt()}" } }

    /** Checks the page tree of a written file the hard way: every node's count against its leaves. */
    private fun assertTreeConsistent(file: File, expectedPages: Int) {
        PDDocument.load(file).use { doc ->
            fun leaves(node: COSDictionary, parent: COSDictionary?): Int {
                if (parent != null) assertSame("every node must name its parent", parent, node.getDictionaryObject(COSName.PARENT))
                if (node.getCOSName(COSName.TYPE) == COSName.PAGE) return 1
                val kids = node.getDictionaryObject(COSName.KIDS) as COSArray
                var n = 0
                for (i in 0 until kids.size()) n += leaves(kids.getObject(i) as COSDictionary, node)
                assertEquals("count of a page tree node", n, node.getInt(COSName.COUNT))
                assertTrue("a node without pages must not stay in the tree", n > 0 || parent == null)
                return n
            }
            val root = doc.documentCatalog.cosObject.getDictionaryObject(COSName.PAGES) as COSDictionary
            assertEquals(expectedPages, leaves(root, null))
            assertEquals(expectedPages, doc.numberOfPages)
            // walking the tree the library's way reaches the same pages
            assertEquals(expectedPages, doc.pages.count())
        }
    }

    @Test
    fun deletingAPageRemovesExactlyThatPage() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        assertEquals(listOf(0, 1, 2, 3, 4, 5), pagesOf(s))
        assertEquals(sizes, sizesOf(s))

        // "charlie" is the only page of its node, which has to go with it
        s.deletePage(2)
        assertEquals(5, s.pageCount)
        assertEquals(listOf(0, 1, 3, 4, 5), pagesOf(s))
        assertEquals(listOf("612x792", "792x612", "400x600", "500x700", "612x792"), sizesOf(s))
        assertTrue(sameBytesPrefix(original, s.currentFile))
        assertTreeConsistent(s.currentFile, 5)

        val again = reopen(s.currentFile)
        assertEquals(listOf(0, 1, 3, 4, 5), pagesOf(again))
        publish("deleted-middle", s.currentFile, pages = 5,
            mustContain = mapOf(2 to listOf("Tree page 4 delta"), 4 to listOf("Tree page 6 foxtrot")),
            mustNotContain = (0 until 5).associateWith { listOf("charlie", "CHARLIE") },
            untouchedPrefixOf = original,
            samePages = mapOf(0 to 0, 1 to 1, 2 to 3, 3 to 4, 4 to 5),
            pageSizes = listOf("612x792", "792x612", "400x600", "500x700", "612x792"),
            // the numbering continues without a gap: what was page "2" is page "1" now
            pageLabels = listOf("i", "ii", "1", "2", "3"),
            // the chapter's bookmarks went with its page, the others follow their pages
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter delta>2",
                ".Echo inside delta>3", "Chapter foxtrot>4", "Website>-1"),
            // the links to the page (one of them by name) do nothing any more; the others still work
            links = listOf("4>2", "4>uri"))

        // what led to the page is gone from the file as the engine reads it back, too
        PDDocument.load(s.currentFile).use { doc ->
            assertFalse(doc.documentCatalog.cosObject.containsKey(COSName.OPEN_ACTION))
            val outline = doc.documentCatalog.documentOutline
            assertEquals(listOf("Front matter", "Chapter delta", "Chapter foxtrot", "Website"), outline.children().map { it.title })
            // five entries at the top would be wrong: the count is of what is visible
            assertEquals(4 + 2 + 1, outline.cosObject.getInt(COSName.COUNT))
            val firstLink = doc.getPage(0).annotations.single()
            assertFalse(firstLink.cosObject.containsKey(COSName.DEST))
        }

        // undo brings all of it back, because it brings back the very bytes
        s.undo()
        assertSame(original, s.currentFile)
    }

    @Test
    fun aBookmarkWithSubEntriesThatStillLeadSomewhereStaysAsAHeading() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        s.deletePage(3) // "delta": its bookmark has the sub-entry "Echo inside delta"
        publish("heading-kept", s.currentFile, pages = 5, untouchedPrefixOf = original,
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>2",
                ".Charlie details>2", "Chapter delta>-1", ".Echo inside delta>3", "Chapter foxtrot>4", "Website>-1"),
            links = listOf("0>2", "4>uri", "4>2"))

        // deleting the sub-entry's page as well leaves nothing under the heading, so it goes
        s.deletePage(3) // "echo"
        publish("heading-gone", s.currentFile, pages = 4, untouchedPrefixOf = original,
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>2",
                ".Charlie details>2", "Chapter foxtrot>3", "Website>-1"),
            links = listOf("0>2", "3>uri", "3>2"))

        // down to one page: only what never led to a page is left
        s.deletePage(0); s.deletePage(0); s.deletePage(0)
        assertEquals(listOf(5), pagesOf(s))
        publish("only-foxtrot", s.currentFile, pages = 1, untouchedPrefixOf = original,
            bookmarks = listOf("Chapter foxtrot>0", "Website>-1"), links = listOf("0>uri"), pageLabels = listOf("1"))
        PDDocument.load(s.currentFile).use { doc ->
            assertEquals(2, doc.documentCatalog.documentOutline.cosObject.getInt(COSName.COUNT))
        }
    }

    @Test
    fun formFieldsThatWereOnlyOnADeletedPageLeaveTheForm() {
        fun fieldNames(file: File): List<String> = PDDocument.load(file).use { doc ->
            doc.documentCatalog.acroForm.fieldTree.filter { it.cosObject.getDictionaryObject(COSName.KIDS) == null || it.fieldType != null }
                .map { it.fullyQualifiedName }.filter { it != "group" }.sorted()
        }
        val all = listOf("agree", "group.child", "group.other", "name", "notes")
        val expected = mapOf(
            // page 1 had "name" and one of two fields under "group"; "agree" is also on page 2
            0 to listOf("agree", "group.child", "notes"),
            // page 2 had "notes"
            1 to listOf("agree", "group.child", "group.other", "name"),
            // page 3 had the other field under "group"
            2 to listOf("agree", "group.other", "name", "notes"),
        )
        for ((victim, fields) in expected) {
            val original = fixture("form_pages.pdf")
            val s = open(original)
            assertEquals(all, fieldNames(original))
            s.deletePage(victim)
            assertEquals("after deleting page $victim", fields, fieldNames(s.currentFile))
            publish("form-$victim", s.currentFile, pages = 2, untouchedPrefixOf = original, fields = fields,
                samePages = (0 until 3).filter { it != victim }.withIndex().associate { it.index to it.value })
            s.undo()
            assertEquals(all, fieldNames(s.currentFile))
        }

        // two pages gone: a parent whose fields are all gone goes as well
        val original = fixture("form_pages.pdf")
        val s = open(original)
        s.deletePage(2)
        s.deletePage(0)
        assertEquals(listOf("agree", "notes"), fieldNames(s.currentFile))
        PDDocument.load(s.currentFile).use { doc ->
            assertEquals(2, (doc.documentCatalog.acroForm.cosObject.getDictionaryObject(COSName.FIELDS) as COSArray).size())
        }
        publish("form-one-page", s.currentFile, pages = 1, untouchedPrefixOf = original, fields = listOf("agree", "notes"),
            samePages = mapOf(0 to 1))
    }

    @Test
    fun anyPageCanBeDeleted() {
        for (victim in 0 until 6) {
            val original = fixture("page_tree.pdf")
            val s = open(original)
            s.deletePage(victim)
            val expected = (0 until 6).filter { it != victim }
            assertEquals("after deleting page $victim", expected, pagesOf(s))
            assertEquals(expected.map { sizes[it] }, sizesOf(s))
            assertTreeConsistent(s.currentFile, 5)
            assertEquals(expected, pagesOf(reopen(s.currentFile)))
            val labels = when (victim) {
                0, 1 -> listOf("i", "1", "2", "3", "4")
                else -> listOf("i", "ii", "1", "2", "3")
            }
            publish("deleted-$victim", s.currentFile, pages = 5, untouchedPrefixOf = original,
                samePages = expected.withIndex().associate { it.index to it.value },
                pageSizes = expected.map { sizes[it] }, pageLabels = labels)
        }
    }

    @Test
    fun pagesCanBeDeletedUntilOneIsLeftAndUndoBringsThemBackOneByOne() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        val history = ArrayList<List<Int>>()
        // an order that empties nested nodes, the first node and the end of the document
        for (index in listOf(3, 2, 0, 2, 0)) {
            history.add(pagesOf(s))
            s.deletePage(index)
            assertTreeConsistent(s.currentFile, s.pageCount)
        }
        assertEquals(listOf(4), pagesOf(s))
        assertEquals(listOf("500x700"), sizesOf(s))
        publish("one-left", s.currentFile, pages = 1, untouchedPrefixOf = original,
            // its numbering range began at "1" three pages earlier; of two ranges that end up
            // on the same page the later one counts
            samePages = mapOf(0 to 4), pageSizes = listOf("500x700"), pageLabels = listOf("1"),
            bookmarks = listOf("Chapter delta>-1", ".Echo inside delta>0", "Website>-1"), links = emptyList())

        try {
            s.deletePage(0)
            fail("the only page must not be deletable")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.LAST_PAGE, e.reason)
        }
        assertEquals(listOf(4), pagesOf(s))

        for (expected in history.reversed()) {
            val undone = s.undo()!!
            assertEquals(EditKind.PAGE_DELETED, undone.kind)
            assertEquals(expected, pagesOf(s))
            // the page that is back is the one the caller is told to show
            assertFalse(pagesOf(s)[undone.pageIndex] in history.getOrElse(history.indexOf(expected) + 1) { listOf(4) })
        }
        assertSame(original, s.currentFile)
        assertFalse(s.canUndo)
    }

    @Test
    fun aDeletedPageTakesItsHighlightsAlongAndTheOthersKeepTheirs() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 2, "charlie", "charlie"))
        s.addHighlight(selectWords(s, 3, "delta", "delta"))
        val stale = selectWords(s, 4, "echo", "echo")
        val staleParagraph = paragraphWith(s, 4, "echo")

        s.deletePage(2)
        assertEquals(1, s.markups(2).size)
        assertTrue(s.markups(3).isEmpty())
        // what was selected before the pages moved must not be applied to the wrong page
        for (attempt in listOf<() -> Unit>({ s.addHighlight(stale) }, { s.replaceParagraph(staleParagraph, "x") })) {
            try {
                attempt()
                fail("a selection made before the deletion must be refused")
            } catch (e: PdfEditException) {
                assertEquals(PdfEditException.Reason.STALE, e.reason)
            }
        }
        // editing goes on normally on the pages that moved up
        s.replaceParagraph(paragraphWith(s, 3, "echo"), "Echo was rewritten after a page was deleted.")
        assertTrue(s.pageTextContent(3).contains("Echo was rewritten"))
        s.addHighlight(selectWords(s, 3, "rewritten", "rewritten"))

        val again = reopen(s.currentFile)
        assertEquals(5, again.pageCount)
        assertEquals(1, again.markups(2).size)
        assertEquals(1, again.markups(3).size)
        publish("deleted-with-edits", s.currentFile, pages = 5, untouchedPrefixOf = original,
            mustContain = mapOf(3 to listOf("Echo was rewritten after a page was deleted.")),
            highlightCount = mapOf(0 to 0, 1 to 0, 2 to 1, 3 to 1, 4 to 0),
            samePages = mapOf(0 to 0, 1 to 1, 4 to 5))

        // and all of it can be undone, in order
        assertEquals(EditKind.HIGHLIGHT_ADDED, s.undo()!!.kind)
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        val deletion = s.undo()!!
        assertEquals(EditKind.PAGE_DELETED, deletion.kind)
        assertEquals(2, deletion.pageIndex)
        assertEquals(6, s.pageCount)
        assertEquals(1, s.markups(2).size)
        assertEquals(1, s.markups(3).size)
    }

    @Test
    fun deletingIsRefusedWhereItIsNotPossible() {
        val s = open("page_tree.pdf")
        for (index in listOf(-1, 6, 99)) {
            try {
                s.deletePage(index)
                fail("page $index does not exist")
            } catch (e: PdfEditException) {
                assertEquals(PdfEditException.Reason.STALE, e.reason)
            }
        }
        assertEquals(6, s.pageCount)
        assertFalse(s.canUndo)

        val protectedDocument = open("encrypted_owner.pdf")
        try {
            protectedDocument.deletePage(0)
            fail("a protected document must not be changed")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.NOT_ALLOWED, e.reason)
        }

        val single = open("columns.pdf")
        try {
            single.deletePage(0)
            fail("the only page must not be deletable")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.LAST_PAGE, e.reason)
        }
        assertSame(single.originalFile, single.currentFile)
    }

    @Test
    fun aDeletionThatFailsVerificationLeavesTheDocumentAsItWas() {
        var reject = true
        var asked: SaveCheck? = null
        val verifier = SaveVerifier { candidate, previous, check ->
            asked = check
            if (reject) throw IllegalStateException("simulated")
            reloadVerifier.verify(candidate, previous, check)
        }
        val original = fixture("page_tree.pdf")
        val s = open(original, verifier)
        try {
            s.deletePage(1)
            fail("the deletion must fail")
        } catch (e: PdfEditException) {
            assertEquals(PdfEditException.Reason.VERIFICATION_FAILED, e.reason)
        }
        assertEquals(listOf(0, 1, 2, 3, 4, 5), pagesOf(s))
        assertSame(original, s.currentFile)
        assertFalse(s.canUndo)

        // the verifier was told which pages to compare: both ends and both sides of the gap
        val check = asked!!
        assertEquals(5, check.expectedPageCount)
        assertTrue(check.changes.isEmpty())
        assertEquals(listOf(0 to 0, 2 to 1, 5 to 4), check.unchanged.map { it.before to it.after })

        reject = false
        s.deletePage(1)
        assertEquals(listOf(0, 2, 3, 4, 5), pagesOf(s))
    }

    @Test
    fun pagesCanBeDeletedFromEveryFileStructure() {
        for (name in listOf("basic.pdf", "xref_stream.pdf", "linearized.pdf", "incremental.pdf", "cairo.pdf",
            "lo_letter.pdf", "chrome_article.pdf", "form_stamp.pdf", "annotated.pdf")) {
            if (!fixtureExists(name)) continue
            for (victim in 0..1) {
                val original = fixture(name)
                val s = open(original)
                assertEquals(name, 2, s.pageCount)
                val kept = s.pageTextContent(1 - victim)
                s.deletePage(victim)
                assertEquals(name, 1, s.pageCount)
                assertEquals(name, kept, s.pageTextContent(0))
                assertTreeConsistent(s.currentFile, 1)
                assertEquals(name, kept, reopen(s.currentFile).pageTextContent(0))
                publish("${name.removeSuffix(".pdf")}-$victim", s.currentFile, pages = 1, untouchedPrefixOf = original,
                    samePages = mapOf(0 to 1 - victim))
                s.undo()
                assertSame(name, original, s.currentFile)
                assertEquals(name, 2, s.pageCount)
            }
        }
    }

    @Test
    fun aPageInTheMiddleOfALargeDocumentCanBeDeleted() {
        val original = fixture("big.pdf")
        val s = open(original)
        val count = s.pageCount
        val before = s.pageTextContent(150)
        val next = s.pageTextContent(151)
        val last = s.pageTextContent(count - 1)
        assertFalse(before == next)
        s.deletePage(150)
        assertEquals(count - 1, s.pageCount)
        assertEquals(next, s.pageTextContent(150))
        assertEquals(last, s.pageTextContent(count - 2))
        // deleting a page of a big document costs a few hundred bytes, not a copy of the document
        assertTrue(s.currentFile.length() - original.length() < 4000)
        publish("big", s.currentFile, pages = count - 1, untouchedPrefixOf = original,
            samePages = mapOf(0 to 0, 149 to 149, 150 to 151, count - 2 to count - 1))
    }
}
