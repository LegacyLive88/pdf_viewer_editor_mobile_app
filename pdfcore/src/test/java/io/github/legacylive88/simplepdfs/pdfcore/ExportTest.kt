package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.math.roundToInt

/**
 * Writing a document, or a range of its pages, as a file to hand on ("Save copy", "Share").
 *
 * The point of most of these tests is what the written file does **not** contain. They use
 * `extras.pdf` (see tools/make_fixtures.py), in which every page, picture, bookmark, form
 * value and so on carries a word that occurs nowhere else, and look for those words in
 * everything that can be dug out of the file.
 */
@RunWith(RobolectricTestRunner::class)
class ExportTest : PdfTestBase() {

    private val note = "XXLegacySimplePdfs"

    private fun textsOf(s: PdfSession): List<String> = (0 until s.pageCount).map { s.pageTextContent(it) }

    private fun sizeOf(s: PdfSession, page: Int): String =
        s.pageSize(page).let { "${it.width.roundToInt()}x${it.height.roundToInt()}" }

    private fun target(name: String = "copy.pdf") = File(tmp.newFolder(), name)

    private fun raw(file: File) = String(file.readBytes(), Charsets.ISO_8859_1)

    /**
     * Checks a file that was written from scratch: it holds exactly [pages] of [s], it was
     * written in one go, and it carries no trace of having been edited.
     */
    private fun assertCleanCopy(s: PdfSession, copy: File, pages: List<Int>, vararg absent: String) {
        val again = open(copy, null)
        assertEquals(pages.size, again.pageCount)
        assertEquals("text of every page", pages.map { s.pageTextContent(it) }, textsOf(again))
        assertEquals("size of every page", pages.map { sizeOf(s, it) }, (0 until again.pageCount).map { sizeOf(again, it) })
        assertEquals("highlights on every page", pages.map { s.markups(it).size }, (0 until again.pageCount).map { again.markups(it).size })
        assertFalse(again.holdsRemovedContent)
        assertFalse(again.canUndo)
        val bytes = raw(copy)
        assertEquals("written in one go", 1, Regex("%%EOF").findAll(bytes).count())
        assertEquals(1, Regex("startxref").findAll(bytes).count())
        assertFalse("no note of this app's edits", bytes.contains(note))
        assertPageTree(copy, pages.size)
        assertAbsent(copy, *absent)
    }

    private fun refused(reason: PdfEditException.Reason, block: () -> Unit) {
        try {
            block()
            fail("must be refused")
        } catch (e: PdfEditException) {
            assertEquals(e.message, reason, e.reason)
        }
    }

    private fun pictureNames(doc: PDDocument, page: Int): Set<String> =
        doc.getPage(page).resources.xObjectNames.map { it.name }.toSet()

    // --- when the file itself is handed on ------------------------------------------------------------

    @Test
    fun aDocumentFromWhichNothingWasTakenIsCopiedByteForByte() {
        for (name in listOf("basic.pdf", "xref_stream.pdf", "incremental.pdf", "encrypted_owner.pdf", "signed.pdf", "extras.pdf")) {
            val original = fixture(name)
            val s = open(original)
            val copy = target()
            val result = s.exportTo(copy)
            assertTrue(name, result.exactCopy)
            assertEquals(name, s.pageCount, result.pageCount)
            assertArrayEquals(name, original.readBytes(), copy.readBytes())
            // naming all pages is the same as naming none
            val again = target()
            assertTrue(name, s.exportTo(again, 0 until s.pageCount).exactCopy)
            assertArrayEquals(name, original.readBytes(), again.readBytes())
        }
    }

    @Test
    fun addingToADocumentTakesNothingOutOfIt() {
        val original = fixture("basic.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
        s.insertPages(1, fixture("columns.pdf"))
        assertFalse(s.holdsRemovedContent)
        val copy = target()
        assertTrue(s.exportTo(copy).exactCopy)
        assertArrayEquals(s.currentFile.readBytes(), copy.readBytes())
        // the app's note is in the file all the same: it says that there is nothing to leave out
        assertTrue(raw(copy).contains(note))
        assertFalse(reopen(copy).holdsRemovedContent)
    }

    // --- when something was taken out of the document -------------------------------------------------

    @Test
    fun afterAParagraphWasEditedTheCopyDoesNotHoldItsOldWording() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        s.replaceParagraph(paragraphWith(s, 0, "ALPHA"), "Changed line.")
        assertTrue(s.holdsRemovedContent)
        // in the file the app works on, the old wording is hidden, not gone
        assertPresent(s.currentFile, "ALPHA")

        val copy = target()
        val result = s.exportTo(copy)
        assertFalse(result.exactCopy)
        assertEquals(6, result.pageCount)
        assertCleanCopy(s, copy, (0..5).toList(), "ALPHA")
        assertTrue(open(copy, null).pageTextContent(0).contains("Changed line."))
        // nothing else about the document is different
        publish("paragraph-edited", copy, pages = 6, comparedWith = s.currentFile, samePages = (0..5).associateWith { it },
            mustContain = mapOf(0 to listOf("Changed line.")), mustNotContain = mapOf(0 to listOf("ALPHA")),
            absent = listOf("ALPHA"), singleRevision = true,
            pageSizes = listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792"),
            pageLabels = listOf("i", "ii", "1", "2", "3", "4"),
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>2",
                ".Charlie details>2", "Chapter delta>3", ".Echo inside delta>4", "Chapter foxtrot>5", "Website>-1"),
            links = listOf("0>2", "5>3", "5>2", "5>uri"))

        // the document itself was not touched by making the copy
        assertTrue(s.canUndo)
        assertTrue(sameBytesPrefix(original, s.currentFile))
    }

    @Test
    fun afterAHighlightWasRemovedTheCopyDoesNotHoldIt() {
        val original = fixture("basic.pdf")
        val s = open(original)
        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
        assertFalse(s.holdsRemovedContent)
        assertTrue(s.removeHighlights(selectWords(s, 0, "Sales", "grew")))
        assertTrue(s.holdsRemovedContent)
        assertPresent(s.currentFile, "Highlight")

        val copy = target()
        assertFalse(s.exportTo(copy).exactCopy)
        assertCleanCopy(s, copy, listOf(0, 1), "Highlight")
        publish("highlight-removed", copy, pages = 2, comparedWith = original, samePages = mapOf(0 to 0, 1 to 1),
            highlightCount = mapOf(0 to 0), absent = listOf("Highlight"), singleRevision = true)
    }

    @Test
    fun afterAPageWasDeletedTheCopyHoldsNothingOfIt() {
        val original = fixture("extras.pdf")
        val s = open(original)
        s.deletePage(0)
        assertTrue(s.holdsRemovedContent)
        assertPresent(s.currentFile, "Extras page 1 amber", "AMBERPIXELS!", "amberalt", "amberplace")

        val copy = target()
        assertFalse(s.exportTo(copy).exactCopy)
        assertCleanCopy(s, copy, listOf(0, 1),
            // the page, its picture, its bookmark, the names of places on it, its description
            // for screen readers
            "amber", "AMBER",
            // what described all pages at once and cannot be cut down to two of them
            "maple", "teak", "threadtitle", "birchalt", "cedaralt")
        // everything about the pages that are left is still there, and so is the attachment:
        // the whole document is handed on, only without what was deleted
        assertPresent(copy, "Extras page 2 birch", "Extras page 3 cedar", "BIRCHPIXELS!", "CEDARPIXELS!", "birchform",
            "birchvalue", "birchbook", "cedarbook", "birchplace", "cedarplace", "oldcedarplace", "walnut", "Extras fixture")
        PDDocument.load(copy).use { doc ->
            val catalog = doc.documentCatalog.cosObject
            for (key in listOf(COSName.STRUCT_TREE_ROOT, COSName.MARK_INFO, COSName.THREADS, COSName.PIECE_INFO)) {
                assertFalse("$key", catalog.containsKey(key))
            }
            assertFalse(doc.documentCatalog.acroForm.cosObject.containsKey(COSName.XFA))
            for (page in doc.pages) {
                assertFalse(page.cosObject.containsKey(COSName.STRUCT_PARENTS))
                assertFalse(page.cosObject.containsKey(COSName.B))
            }
            // each page lists the pictures it draws, no longer all pictures of the document;
            // the drawing Fm2 has no list of its own, so what it draws counts for its page
            assertEquals(setOf("Im2", "Fm2", "Fm3"), pictureNames(doc, 0))
            assertEquals(setOf("Im3"), pictureNames(doc, 1))
        }
        publish("page-deleted", copy, pages = 2, comparedWith = s.currentFile, samePages = mapOf(0 to 0, 1 to 1),
            absent = listOf("amber", "AMBER", "maple", "teak", "threadtitle", "birchalt"), singleRevision = true,
            pageLabels = listOf("A-1", "A-2"), bookmarks = listOf("Chapter birchbook>0", "Chapter cedarbook>1"),
            links = emptyList(), fields = listOf("remark"), attachments = listOf("note.txt"), tagged = false)
    }

    @Test
    fun aPictureOfADeletedPageDoesNotStayOnAListAllPagesShare() {
        // Every page of this document names the same list, which holds all pictures. Nothing
        // but the page tree refers to the pages, so once a page is deleted nothing in the
        // document shows that it was ever there, and its picture is still on everyone's list.
        val original = fixture("pool.pdf")
        val s = open(original)
        s.deletePage(1)
        assertPresent(s.currentFile, "Pool page 2 nickel", "NICKELPIXEL!")

        val copy = target()
        assertFalse(s.exportTo(copy).exactCopy)
        assertCleanCopy(s, copy, listOf(0, 1), "nickel", "NICKEL")
        assertPresent(copy, "Pool page 1 copper", "Pool page 3 silver", "COPPERPIXEL!", "SILVERPIXEL!")
        PDDocument.load(copy).use { doc ->
            assertEquals(setOf("Im1"), pictureNames(doc, 0))
            // the last page draws the picture of the first page as well as its own
            assertEquals(setOf("Im1", "Im3"), pictureNames(doc, 1))
        }
        publish("deleted", copy, pages = 2, comparedWith = original, samePages = mapOf(0 to 0, 1 to 2),
            absent = listOf("nickel", "NICKEL"), singleRevision = true)

        // the same in a later session, when all that is known is that some page was deleted
        val later = reopen(s.currentFile)
        val laterCopy = target()
        assertFalse(later.exportTo(laterCopy).exactCopy)
        assertCleanCopy(later, laterCopy, listOf(0, 1), "nickel", "NICKEL")
        assertPresent(laterCopy, "COPPERPIXEL!", "SILVERPIXEL!")

        // and a single page of what is left: now the picture of the page left out goes too,
        // except where the page that is kept draws it itself
        val first = target()
        later.exportTo(first, 0..0)
        assertCleanCopy(later, first, listOf(0), "nickel", "NICKEL", "silver", "SILVER")
        assertPresent(first, "COPPERPIXEL!")
        val last = target()
        later.exportTo(last, 1..1)
        assertCleanCopy(later, last, listOf(1), "nickel", "NICKEL", "Pool page 1 copper")
        assertPresent(last, "COPPERPIXEL!", "SILVERPIXEL!")
        publish("last-of-the-rest", last, pages = 1, comparedWith = original, samePages = mapOf(0 to 2),
            absent = listOf("nickel", "NICKEL", "Pool page 1 copper"), singleRevision = true)

        // a range of the untouched document, where the pages left out are known
        val fresh = open(original)
        val middle = target()
        fresh.exportTo(middle, 1..1)
        assertCleanCopy(fresh, middle, listOf(1), "copper", "COPPER", "silver", "SILVER")
        assertPresent(middle, "NICKELPIXEL!")
        publish("middle", middle, pages = 1, comparedWith = original, samePages = mapOf(0 to 1),
            absent = listOf("copper", "COPPER", "silver", "SILVER"), singleRevision = true)
    }

    @Test
    fun aPageDeletedInAnEarlierSessionIsLeftOutAsWell() {
        for (name in listOf("extras.pdf", "xref_stream.pdf", "incremental.pdf", "linearized.pdf", "lo_letter.pdf", "cairo.pdf")) {
            if (!fixtureExists(name)) continue
            val earlier = open(name)
            earlier.deletePage(0)

            // the next time the file is opened, nothing can be undone, but the file says what it holds
            val later = reopen(earlier.currentFile)
            assertFalse(name, later.canUndo)
            assertTrue(name, later.holdsRemovedContent)
            val copy = target()
            assertFalse(name, later.exportTo(copy).exactCopy)
            assertCleanCopy(later, copy, (0 until later.pageCount).toList())
            when (name) {
                "extras.pdf" -> assertAbsent(copy, "amber", "AMBER")
                "xref_stream.pdf", "incremental.pdf", "linearized.pdf" -> {
                    assertPresent(earlier.currentFile, "Quarterly Report")
                    assertAbsent(copy, "Quarterly Report")
                }
            }
            publish("deleted-earlier-" + name.removeSuffix(".pdf"), copy, pages = later.pageCount,
                comparedWith = earlier.currentFile, samePages = (0 until later.pageCount).associateWith { it }, singleRevision = true)
        }
    }

    @Test
    fun whenEverythingTakenOutIsBackTheFileItselfIsHandedOnAgain() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        s.deletePage(1)
        assertTrue(s.holdsRemovedContent)
        s.undo()
        assertFalse(s.holdsRemovedContent)
        val copy = target()
        assertTrue(s.exportTo(copy).exactCopy)
        assertArrayEquals(original.readBytes(), copy.readBytes())

        // step by step: the file says what it holds at each point
        s.addHighlight(selectWords(s, 0, "Tree", "alpha"))
        assertFalse(s.holdsRemovedContent)
        s.replaceParagraph(paragraphWith(s, 0, "ALPHA"), "Changed.")
        assertTrue(s.holdsRemovedContent)
        s.addHighlight(selectWords(s, 2, "Tree", "charlie"))
        assertTrue(s.holdsRemovedContent)
        s.undo()
        assertTrue(s.holdsRemovedContent)
        s.undo()
        assertFalse(s.holdsRemovedContent)
        val withHighlight = target()
        assertTrue(s.exportTo(withHighlight).exactCopy)
        assertArrayEquals(s.currentFile.readBytes(), withHighlight.readBytes())
    }

    // --- a range of pages ---------------------------------------------------------------------------

    @Test
    fun aRangeOfPagesIsADocumentOfItsOwn() {
        val original = fixture("extras.pdf")
        val s = open(original)
        val copy = target()
        val result = s.exportTo(copy, 1..1)
        assertFalse(result.exactCopy)
        assertEquals(1, result.pageCount)
        assertCleanCopy(s, copy, listOf(1),
            // the other two pages and everything that led to them or belonged to them
            "amber", "AMBER", "cedar", "CEDAR",
            // what belonged to the whole document: its attachment, the form's second
            // description, private data, the article thread, the structure for screen readers
            "walnut", "maple", "teak", "threadtitle", "birchalt")
        assertPresent(copy, "Extras page 2 birch", "BIRCHPIXELS!", "birchform", "birchvalue", "birchbook", "birchplace", "Extras fixture")
        PDDocument.load(copy).use { doc ->
            assertEquals(setOf("Im2", "Fm2", "Fm3"), pictureNames(doc, 0))
            assertEquals("Extras fixture", doc.documentInformation.title)
            assertEquals("typed birchvalue", doc.documentCatalog.acroForm.getField("remark").valueAsString)
            val id = doc.document.trailer.getDictionaryObject(COSName.ID) as COSArray
            assertEquals(2, id.size())
            // nothing but the document's start, description and identifier is in the trailer
            assertEquals(setOf("Root", "Info", "ID", "Size"), doc.document.trailer.keySet().map { it.name }.toSet())
        }
        publish("middle-page", copy, pages = 1, comparedWith = original, samePages = mapOf(0 to 1),
            absent = listOf("amber", "AMBER", "cedar", "CEDAR", "walnut", "maple", "teak", "threadtitle", "birchalt"),
            singleRevision = true, pageLabels = listOf("A-1"), bookmarks = listOf("Chapter birchbook>0"),
            links = emptyList(), fields = listOf("remark"), attachments = emptyList(), tagged = false)

        // the first two pages: what led to the third is gone, what leads to the second still works
        val two = target()
        assertEquals(2, s.exportTo(two, 0..1).pageCount)
        assertCleanCopy(s, two, listOf(0, 1), "cedar", "CEDAR", "walnut", "maple")
        publish("first-two", two, pages = 2, comparedWith = original, samePages = mapOf(0 to 0, 1 to 1),
            absent = listOf("cedar", "CEDAR", "walnut"), singleRevision = true,
            pageLabels = listOf("A-1", "A-2"), bookmarks = listOf("Chapter amberbook>0", "Chapter birchbook>1"),
            links = listOf("0>1"), fields = listOf("remark"), attachments = emptyList(), tagged = false)

        // the document itself is as it was: nothing was edited, nothing can be undone
        assertSame(original, s.currentFile)
        assertFalse(s.canUndo)
        assertFalse(s.holdsRemovedContent)
        assertEquals(3, s.pageCount)
    }

    @Test
    fun rangesOfADocumentWhosePagesInheritFromThePageTree() {
        val original = fixture("page_tree.pdf")
        val s = open(original)

        // the only page of its node; it gets its size from two levels up
        val charlie = target()
        s.exportTo(charlie, 2..2)
        assertCleanCopy(s, charlie, listOf(2), "alpha", "bravo", "delta", "echo", "foxtrot", "Front matter")
        PDDocument.load(charlie).use { doc ->
            // the document opened on this page, and still does
            assertTrue(doc.documentCatalog.cosObject.containsKey(COSName.OPEN_ACTION))
        }
        publish("charlie", charlie, pages = 1, comparedWith = original, samePages = mapOf(0 to 2), singleRevision = true,
            pageSizes = listOf("400x600"), pageLabels = listOf("1"),
            bookmarks = listOf("Chapter charlie>0", ".Charlie details>0", "Website>-1"), links = emptyList())

        val lastTwo = target()
        s.exportTo(lastTwo, 4..5)
        assertCleanCopy(s, lastTwo, listOf(4, 5), "alpha", "bravo", "charlie", "Tree page 4 delta", "DELTA")
        PDDocument.load(lastTwo).use { doc ->
            assertFalse("what the document opened on is not in the copy", doc.documentCatalog.cosObject.containsKey(COSName.OPEN_ACTION))
        }
        publish("last-two", lastTwo, pages = 2, comparedWith = original, samePages = mapOf(0 to 4, 1 to 5), singleRevision = true,
            pageSizes = listOf("500x700", "612x792"),
            // the numbering starts over with the first page of the copy
            pageLabels = listOf("1", "2"),
            // a chapter whose own page is not in the copy stays as a heading for what is
            bookmarks = listOf("Chapter delta>-1", ".Echo inside delta>0", "Chapter foxtrot>1", "Website>-1"),
            links = listOf("1>uri"))

        val firstTwo = target()
        s.exportTo(firstTwo, 0..1)
        assertCleanCopy(s, firstTwo, listOf(0, 1), "charlie", "delta", "echo", "foxtrot")
        publish("first-two", firstTwo, pages = 2, comparedWith = original, samePages = mapOf(0 to 0, 1 to 1), singleRevision = true,
            pageSizes = listOf("612x792", "792x612"), pageLabels = listOf("i", "ii"),
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Website>-1"), links = emptyList())
    }

    @Test
    fun everyKindOfDocumentCanBeWrittenFromScratch() {
        val names = listOf(
            "basic.pdf", "xref_stream.pdf", "incremental.pdf", "linearized.pdf", "lo_letter.pdf", "cairo.pdf",
            "chrome_article.pdf", "scan.pdf", "rotated.pdf", "annotated.pdf", "form_shared.pdf", "form_stamp.pdf",
            "operators.pdf", "form_pages.pdf", "layers.pdf", "signed.pdf",
        )
        for (name in names) {
            if (!fixtureExists(name)) continue
            val original = fixture(name)
            val s = open(original)
            val last = s.pageCount - 1
            val short = name.removeSuffix(".pdf")

            val lastPage = target()
            s.exportTo(lastPage, last..last)
            assertCleanCopy(s, lastPage, listOf(last))
            publish("last-of-$short", lastPage, pages = 1, comparedWith = original, samePages = mapOf(0 to last), singleRevision = true)

            val firstPage = target()
            s.exportTo(firstPage, 0..0)
            assertCleanCopy(s, firstPage, listOf(0))
            publish("first-of-$short", firstPage, pages = 1, comparedWith = original, samePages = mapOf(0 to 0), singleRevision = true)

            // and the whole document after something was taken out of it
            s.deletePage(0)
            val rest = target()
            s.exportTo(rest)
            assertCleanCopy(s, rest, (0 until s.pageCount).toList())
            publish("rest-of-$short", rest, pages = last, comparedWith = original,
                samePages = (0 until last).associateWith { it + 1 }, singleRevision = true)
        }
    }

    @Test
    fun aRangeOfALongDocument() {
        val original = fixture("big.pdf")
        var seen: SaveCheck? = null
        val s = open(original, SaveVerifier { candidate, previous, check ->
            seen = check
            reloadVerifier.verify(candidate, previous, check)
        })
        val copy = target()
        assertEquals(100, s.exportTo(copy, 150..249).pageCount)
        assertCleanCopy(s, copy, (150..249).toList())
        // the verifier is asked to compare a spread of the pages with the first and the last
        val check = seen!!
        assertEquals(100, check.expectedPageCount)
        assertEquals(8, check.unchanged.size)
        assertEquals(150 to 0, check.unchanged.first().let { it.before to it.after })
        assertEquals(249 to 99, check.unchanged.last().let { it.before to it.after })
        assertTrue(check.unchanged.all { it.before == it.after + 150 })
        assertTrue(copy.length() < original.length() / 2)
    }

    @Test
    fun aPoolOfPicturesIsLeftAloneWhenItIsNotCertainWhatAPageUses() {
        // The same document, but its pool also holds a pattern that draws with the page's
        // list of pictures instead of bringing its own. What such a pattern draws is not
        // looked into, so no picture may be taken off the list.
        val variant = File(tmp.newFolder(), "variant.pdf")
        PDDocument.load(fixture("extras.pdf")).use { doc ->
            val root = doc.documentCatalog.cosObject.getDictionaryObject(COSName.PAGES) as COSDictionary
            val pool = root.getDictionaryObject(COSName.RESOURCES) as COSDictionary
            val pattern = doc.document.createCOSStream()
            pattern.createOutputStream().use { it.write("/Im1 Do\n".toByteArray()) }
            pattern.setInt(COSName.getPDFName("PatternType"), 1)
            pool.setItem(COSName.PATTERN, COSDictionary().apply { setItem(COSName.getPDFName("P1"), pattern) })
            doc.save(variant)
        }
        val s = open(variant)
        val copy = target()
        s.exportTo(copy, 1..1)
        assertPresent(copy, "AMBERPIXELS!", "CEDARPIXELS!")
        // everything else still applies
        assertCleanCopy(s, copy, listOf(1), "Extras page 1 amber", "amberbook", "cedarplace", "walnut")
    }

    // --- what is refused, and what happens when something goes wrong ------------------------------------

    @Test
    fun aProtectedDocumentCanOnlyBeHandedOnWhole() {
        val original = fixture("encrypted_owner.pdf")
        val s = open(original)
        val copy = target()
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.exportTo(copy, 0..0) }
        assertFalse(copy.exists())
        assertTrue(s.exportTo(copy).exactCopy)
        assertArrayEquals(original.readBytes(), copy.readBytes())
    }

    @Test
    fun aRangeThatDoesNotExistIsAMistakeOfTheCaller() {
        val s = open("basic.pdf")
        for (range in listOf(1..0, -1..0, 0..2, 2..2, 5..9)) {
            val copy = target()
            try {
                s.exportTo(copy, range)
                fail("$range must not be accepted")
            } catch (_: IllegalArgumentException) {
            }
            assertFalse(copy.exists())
        }
    }

    @Test
    fun aCopyThatFailsVerificationIsNotHandedOut() {
        val original = fixture("extras.pdf")
        var reject = false
        var seen: SaveCheck? = null
        val s = open(original, SaveVerifier { candidate, previous, check ->
            seen = check
            if (reject) throw IllegalStateException("Page 1 would no longer look as it did")
            reloadVerifier.verify(candidate, previous, check)
        })
        val copy = target()
        reject = true
        refused(PdfEditException.Reason.VERIFICATION_FAILED) { s.exportTo(copy, 1..2) }
        assertFalse(copy.exists())
        assertFalse(File(File(original.parentFile, "work-0"), "export.tmp").exists())
        // what the verifier was asked: two pages, each of which must look like the page it is
        assertEquals(2, seen!!.expectedPageCount)
        assertEquals(listOf(1 to 0, 2 to 1), seen!!.unchanged.map { it.before to it.after })
        assertTrue(seen!!.changes.isEmpty() && seen!!.copied.isEmpty())

        // the document is as usable as before, and the next copy is made
        reject = false
        assertSame(original, s.currentFile)
        s.deletePage(0)
        assertEquals(2, s.exportTo(copy).pageCount)
        assertCleanCopy(s, copy, listOf(0, 1), "amber")
    }

    @Test
    fun theDocumentCanBeEditedAndUndoneAfterACopyWasMade() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        s.deletePage(5)
        val before = s.currentFile.readBytes()
        val first = target()
        s.exportTo(first)
        assertArrayEquals("making a copy does not change the document", before, s.currentFile.readBytes())

        val selection = selectWords(s, 0, "Tree", "alpha")
        val part = target()
        s.exportTo(part, 0..2)
        // what was selected before the copy can still be used
        s.addHighlight(selection)
        s.replaceParagraph(paragraphWith(s, 1, "BRAVO"), "Second page, changed.")
        val second = target()
        s.exportTo(second)
        assertCleanCopy(s, second, (0..4).toList(), "foxtrot", "FOXTROT", "BRAVO")
        assertNotEquals(first.length(), second.length())

        repeat(3) { s.undo() }
        assertSame(original, s.currentFile)
        assertArrayEquals(original.readBytes(), target().also { s.exportTo(it) }.readBytes())
    }
}
