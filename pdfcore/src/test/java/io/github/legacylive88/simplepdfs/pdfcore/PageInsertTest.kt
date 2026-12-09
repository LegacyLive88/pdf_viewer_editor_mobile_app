package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.math.roundToInt

/**
 * Adding the pages of another PDF behind a page ("Add a PDF after this page").
 *
 * The documents used are described in tools/make_fixtures.py: `page_tree.pdf` (pages that
 * inherit size, rotation and fonts from their place in the page tree), `form_pages.pdf`,
 * `layers.pdf`, `extras.pdf` (referred to from every place a PDF can refer to pages from) and
 * `signed.pdf`.
 */
@RunWith(RobolectricTestRunner::class)
class PageInsertTest : PdfTestBase() {

    private fun textsOf(s: PdfSession): List<String> = (0 until s.pageCount).map { s.pageTextContent(it) }

    private fun sizesOf(s: PdfSession): List<String> =
        (0 until s.pageCount).map { s.pageSize(it).let { size -> "${size.width.roundToInt()}x${size.height.roundToInt()}" } }

    private fun marksOf(s: PdfSession): List<Int> = (0 until s.pageCount).map { s.markups(it).size }

    private class Recorder(private val inner: SaveVerifier) : SaveVerifier {
        var last: SaveCheck? = null
        override fun verify(candidate: File, previous: File, check: SaveCheck) {
            last = check
            inner.verify(candidate, previous, check)
        }
    }

    /**
     * Adds [source] behind page [after] and checks what must hold whatever the two documents
     * are: the new pages are the other document's pages, in order and complete; every page
     * that was there before is still what it was; the file only grew.
     *
     * @param compare the added pages to have compared by rendering, or null for all of them
     * @param firstEdit false when the document was changed before, so that its pages no longer
     *   line up with those of [original]
     */
    private fun addAndCheck(
        s: PdfSession, original: File, after: Int, source: File, label: String,
        compare: List<Int>? = null, firstEdit: Boolean = true,
    ): Int {
        val before = textsOf(s)
        val beforeSizes = sizesOf(s)
        val beforeMarks = marksOf(s)
        val other = open(source, null)
        val theirs = textsOf(other)

        val added = s.insertPages(after, source)

        assertEquals("$label: every page of the other document is added", other.pageCount, added)
        assertEquals(before.size + added, s.pageCount)
        fun <T> spliced(mine: List<T>, new: List<T>) = mine.subList(0, after + 1) + new + mine.subList(after + 1, mine.size)
        assertEquals("$label: text of every page", spliced(before, theirs), textsOf(s))
        assertEquals("$label: size of every page", spliced(beforeSizes, sizesOf(other)), sizesOf(s))
        assertEquals("$label: highlights on every page", spliced(beforeMarks, marksOf(other)), marksOf(s))
        assertTrue("$label: what was in the file is still there, byte for byte", sameBytesPrefix(original, s.currentFile))
        assertPageTree(s.currentFile, s.pageCount)
        assertEquals("$label: the file reads the same when opened afresh", textsOf(s), textsOf(reopen(s.currentFile)))

        publish(label, s.currentFile, pages = s.pageCount,
            untouchedPrefixOf = original,
            samePages = if (firstEdit) {
                (0..after).associateWith { it } + ((after + 1 + added) until s.pageCount).associateWith { it - added }
            } else emptyMap(),
            pagesFrom = (compare ?: (0 until added).toList()).associate { (after + 1 + it) to (source to it) },
            pageSizes = sizesOf(s))
        return added
    }

    // --- the pages arrive ---------------------------------------------------------------------------

    @Test
    fun allPagesOfTheOtherDocumentArePutBehindTheChosenPage() {
        val original = fixture("basic.pdf")
        val other = fixture("page_tree.pdf")
        val s = open(original)

        assertEquals(6, addAndCheck(s, original, 0, other, "after-first"))

        // sizes, rotation and fonts that the pages inherited from their place in the other
        // document's page tree have come with them
        assertEquals(listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792"), sizesOf(s).subList(1, 7))
        for ((i, word) in listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot").withIndex()) {
            assertTrue(s.pageTextContent(1 + i).contains("Tree page ${i + 1} $word"))
        }
        assertTrue(s.canUndo)
        assertFalse("adding pages takes nothing away", s.holdsRemovedContent)

        publish("links-and-bookmarks", s.currentFile, pages = 8, untouchedPrefixOf = original,
            // links among the added pages lead to the added pages, also the one that named its
            // target; the web link is still a web link
            links = listOf("1>3", "6>4", "6>3", "6>uri"),
            // the other document's bookmarks are not brought along
            bookmarks = emptyList())

        // Undo takes all of them away again
        val undone = s.undo()!!
        assertEquals(EditKind.PAGES_ADDED, undone.kind)
        assertEquals("the page the others had been put behind is shown", 0, undone.pageIndex)
        assertEquals(2, s.pageCount)
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
    }

    @Test
    fun pagesCanBeAddedBehindTheLastPageAndInTheMiddle() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        assertEquals(1, addAndCheck(s, original, 5, fixture("columns.pdf"), "after-last"))
        assertEquals(7, s.pageCount)
        assertEquals(2, addAndCheck(s, original, 2, fixture("basic.pdf"), "in-the-middle", firstEdit = false))
        assertEquals(9, s.pageCount)

        // one step back at a time
        assertEquals(2, s.undo()!!.pageIndex)
        assertEquals(7, s.pageCount)
        assertEquals(5, s.undo()!!.pageIndex)
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
    }

    @Test
    fun everyKindOfDocumentCanBeAdded() {
        val sources = listOf(
            "page_tree.pdf", "rotated.pdf", "annotated.pdf", "scan.pdf", "form_shared.pdf", "form_stamp.pdf",
            "lo_letter.pdf", "chrome_article.pdf", "matplotlib_type3.pdf", "fpdf_unicode.pdf", "xref_stream.pdf",
            "linearized.pdf", "incremental.pdf", "cairo.pdf", "operators.pdf", "justified.pdf", "tight.pdf",
            "layers.pdf", "extras.pdf", "signed.pdf",
        )
        for (name in sources) {
            if (!fixtureExists(name)) continue
            val original = fixture("basic.pdf")
            val s = open(original)
            addAndCheck(s, original, 0, fixture(name), name.removeSuffix(".pdf"))
            s.undo()
            assertArrayEquals("$name: undo", original.readBytes(), s.currentFile.readBytes())
        }
    }

    @Test
    fun pagesCanBeAddedToEveryKindOfDocument() {
        val targets = listOf(
            "xref_stream.pdf", "incremental.pdf", "linearized.pdf", "lo_letter.pdf", "cairo.pdf", "chrome_article.pdf",
            "annotated.pdf", "rotated.pdf", "scan.pdf", "form_pages.pdf", "matplotlib_type3.pdf", "extras.pdf", "signed.pdf",
        )
        for (name in targets) {
            if (!fixtureExists(name)) continue
            val original = fixture(name)
            val s = open(original)
            val last = s.pageCount - 1
            addAndCheck(s, original, last, fixture("columns.pdf"), "to-" + name.removeSuffix(".pdf"))
            addAndCheck(s, original, 0, fixture("page_tree.pdf"), "again-to-" + name.removeSuffix(".pdf"), firstEdit = false)
            s.undo()
            s.undo()
            assertArrayEquals("$name: undo", original.readBytes(), s.currentFile.readBytes())
        }
    }

    @Test
    fun aLongDocumentCanBeAdded() {
        val original = fixture("basic.pdf")
        val long = fixture("big.pdf")
        val recorder = Recorder(reloadVerifier)
        val s = open(original, recorder)
        assertEquals(300, addAndCheck(s, original, 0, long, "long", compare = listOf(0, 1, 150, 299)))

        // what the verifier was asked to look at: both ends and both neighbours of the new
        // pages, and a spread of the new pages with the first and the last
        val check = recorder.last!!
        assertEquals(302, check.expectedPageCount)
        assertEquals(listOf(0 to 0, 1 to 301), check.unchanged.map { it.before to it.after })
        assertEquals(8, check.copied.size)
        assertEquals(0, check.copied.first().sourcePage)
        assertEquals(1, check.copied.first().page)
        assertEquals(299, check.copied.last().sourcePage)
        assertEquals(300, check.copied.last().page)
        assertTrue(check.copied.all { it.source == long && it.page == it.sourcePage + 1 })
        assertTrue(check.changes.isEmpty())
    }

    @Test
    fun aDocumentCanBeAddedToItself() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        val copy = File(tmp.newFolder(), "same.pdf")
        original.copyTo(copy)
        assertEquals(6, addAndCheck(s, original, 1, copy, "itself"))
        assertEquals(12, s.pageCount)
    }

    @Test
    fun addedPagesCanBeEditedLikeAnyOther() {
        val original = fixture("columns.pdf")
        val s = open(original)
        s.insertPages(0, fixture("basic.pdf"))
        assertEquals(3, s.pageCount)

        s.addHighlight(selectWords(s, 1, "Sales", "grew"))
        assertEquals(1, s.markups(1).size)
        val paragraph = paragraphWith(s, 1, "Sales")
        assertTrue(paragraph.editable)
        assertTrue(s.replaceParagraph(paragraph, "Rewritten on an added page.").changed)
        assertTrue(s.pageTextContent(1).contains("Rewritten on an added page."))
        s.deletePage(2)
        assertEquals(2, s.pageCount)
        assertTrue(s.holdsRemovedContent)
        publish("edited-after-adding", s.currentFile, pages = 2, untouchedPrefixOf = original,
            mustContain = mapOf(1 to listOf("Rewritten on an added page.")), unchangedPages = listOf(0))

        repeat(4) { assertNotNull(s.undo()) }
        assertNull(s.undo())
        assertArrayEquals(original.readBytes(), s.currentFile.readBytes())
        assertFalse(s.holdsRemovedContent)
    }

    @Test
    fun addedPagesDoNotTakeOnWhatTheirNewPlaceSetsForItsPages() {
        // A document whose page list says once, for all its pages: turned by a quarter, cut
        // down to this window, drawn with these fonts. Its own pages say none of that
        // themselves. A page that is put among them must not start doing as they do.
        val receiver = File(tmp.newFolder(), "receiver.pdf")
        PDDocument.load(fixture("basic.pdf")).use { doc ->
            val list = doc.pages.cosObject
            list.setInt(COSName.ROTATE, 90)
            list.setItem(COSName.CROP_BOX, COSArray().apply { for (n in listOf(36L, 36L, 500L, 700L)) add(COSInteger.get(n)) })
            list.setItem(COSName.RESOURCES, doc.getPage(0).cosObject.getItem(COSName.RESOURCES))
            for (page in doc.pages) {
                page.cosObject.removeItem(COSName.ROTATE)
                page.cosObject.removeItem(COSName.CROP_BOX)
            }
            doc.save(receiver)
        }
        val s = open(receiver)
        assertEquals(listOf("664x464", "664x464"), sizesOf(s))

        // the pages of layers.pdf say nothing about rotation or crop: they are upright and whole
        addAndCheck(s, receiver, 0, fixture("layers.pdf"), "among-pages-that-inherit")
        assertEquals(listOf("664x464", "612x792", "612x792", "664x464"), sizesOf(s))

        // and a page that says nothing at all but its size
        val bare = File(tmp.newFolder(), "bare.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle(300f, 200f)))
            doc.save(bare)
        }
        assertEquals(1, s.insertPages(3, bare))
        assertEquals(listOf("664x464", "612x792", "612x792", "664x464", "300x200"), sizesOf(s))
        PDDocument.load(s.currentFile).use { doc ->
            val page = doc.getPage(4).cosObject
            assertEquals("it says itself that it is upright", 0, page.getInt(COSName.ROTATE, -1))
            assertTrue("and whole", page.containsKey(COSName.CROP_BOX))
            assertEquals("and that it draws with nothing", 0, (page.getDictionaryObject(COSName.RESOURCES) as COSDictionary).size())
            // the pages that were there keep to what their list says
            assertFalse(doc.getPage(0).cosObject.containsKey(COSName.ROTATE))
            assertEquals(90, doc.getPage(3).rotation)
        }
        publish("bare-page-among-pages-that-inherit", s.currentFile, pages = 5, untouchedPrefixOf = receiver,
            samePages = mapOf(0 to 0, 3 to 1), pagesFrom = mapOf(1 to (fixture("layers.pdf") to 0), 4 to (bare to 0)),
            pageSizes = sizesOf(s))
    }

    @Test
    fun aPageTheOtherDocumentListsTwiceBecomesTwoPages() {
        // Allowed, and it happens: a document that shows the same page in two places.
        val twice = File(tmp.newFolder(), "twice.pdf")
        PDDocument.load(fixture("columns.pdf")).use { doc ->
            val list = doc.pages.cosObject
            val kids = list.getDictionaryObject(COSName.KIDS) as COSArray
            kids.add(kids.get(0))
            list.setInt(COSName.COUNT, 2)
            doc.save(twice)
        }
        val original = fixture("basic.pdf")
        val s = open(original)
        assertEquals(2, s.insertPages(0, twice))
        assertEquals(4, s.pageCount)
        assertPageTree(s.currentFile, 4)
        for (page in 1..2) assertTrue(s.pageTextContent(page), s.pageTextContent(page).contains("The left column is written first"))
        PDDocument.load(s.currentFile).use { doc ->
            assertTrue("two pages, not one page in two places", doc.getPage(1).cosObject !== doc.getPage(2).cosObject)
        }
        publish("page-listed-twice", s.currentFile, pages = 4, untouchedPrefixOf = original,
            samePages = mapOf(0 to 0, 3 to 1), pagesFrom = mapOf(1 to (twice to 0), 2 to (twice to 1)))

        // so that one of them can be changed, or go, without the other
        s.addHighlight(selectWords(s, 1, "left", "column"))
        assertEquals(listOf(0, 1, 0, 0), marksOf(s))
        s.deletePage(1)
        assertEquals(3, s.pageCount)
        assertTrue(s.pageTextContent(1).contains("The left column is written first"))
        assertEquals(listOf(0, 0, 0), marksOf(s))
        assertPageTree(s.currentFile, 3)
    }

    // --- what belongs to the pages comes along, what belongs to the other document does not -------

    @Test
    fun pageLabelsAndBookmarksOfTheReceivingDocumentStayWithTheirPages() {
        val original = fixture("page_tree.pdf")
        val s = open(original)
        // behind "ii": the added page continues that numbering, and "1" still is the page it was
        s.insertPages(1, fixture("columns.pdf"))
        publish("labels-front", s.currentFile, pages = 7, untouchedPrefixOf = original,
            pageLabels = listOf("i", "ii", "iii", "1", "2", "3", "4"),
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>3",
                ".Charlie details>3", "Chapter delta>4", ".Echo inside delta>5", "Chapter foxtrot>6", "Website>-1"),
            links = listOf("0>3", "6>4", "6>3", "6>uri"))
        s.undo()

        s.insertPages(3, fixture("columns.pdf"))
        publish("labels-back", s.currentFile, pages = 7, untouchedPrefixOf = original,
            pageLabels = listOf("i", "ii", "1", "2", "3", "4", "5"),
            bookmarks = listOf("Front matter>0", ".Alpha section>0", ".Bravo section>1", "Chapter charlie>2",
                ".Charlie details>2", "Chapter delta>3", ".Echo inside delta>5", "Chapter foxtrot>6", "Website>-1"))
    }

    @Test
    fun formFieldsOfAddedPagesBecomePartOfTheForm() {
        val original = fixture("basic.pdf")
        val s = open(original)
        s.insertPages(1, fixture("form_pages.pdf"))
        PDDocument.load(s.currentFile).use { doc ->
            val form = doc.documentCatalog.acroForm
            assertEquals("Alice Example", form.getField("name").valueAsString)
            assertEquals("Typed on page three", form.getField("group.child").valueAsString)
            // what the fields need to be drawn came with them, the order of calculation did not
            val dictionary = form.cosObject
            assertTrue(dictionary.containsKey(COSName.DA))
            assertTrue(dictionary.containsKey(COSName.DR))
            assertFalse(dictionary.containsKey(COSName.CO))
        }
        publish("form-new", s.currentFile, pages = 5, untouchedPrefixOf = original,
            fields = listOf("agree", "group.child", "group.other", "name", "notes"))
    }

    @Test
    fun aFieldWhoseNameIsTakenIsRenamed() {
        val original = fixture("form_pages.pdf")
        val s = open(original)
        s.insertPages(2, fixture("form_pages.pdf"))
        s.insertPages(5, fixture("form_pages.pdf"))
        PDDocument.load(s.currentFile).use { doc ->
            val form = doc.documentCatalog.acroForm
            assertEquals(12, form.fields.size)
            // two fields with one name would be one field with one value
            for (name in listOf("name", "name (2)", "name (3)")) assertEquals("Alice Example", form.getField(name).valueAsString)
            assertEquals("Typed on page one", form.getField("group (3).other").valueAsString)
        }
        publish("form-renamed", s.currentFile, pages = 9, untouchedPrefixOf = original,
            fields = listOf("", " (2)", " (3)").flatMap { n -> listOf("agree$n", "group$n.child", "group$n.other", "name$n", "notes$n") })
    }

    @Test
    fun whatIsHiddenOnALayerStaysHidden() {
        val layers = fixture("layers.pdf")
        val original = fixture("basic.pdf")
        val s = open(original)
        s.insertPages(0, layers)
        PDDocument.load(s.currentFile).use { doc ->
            val catalog = doc.documentCatalog.cosObject
            val properties = catalog.getDictionaryObject(COSName.OCPROPERTIES) as COSDictionary
            val default = properties.getDictionaryObject(COSName.D) as COSDictionary
            assertEquals(2, (properties.getDictionaryObject(COSName.OCGS) as COSArray).size())
            val off = default.getDictionaryObject(COSName.OFF) as COSArray
            assertEquals(1, off.size())
            assertEquals("Hidden draft", (off.getObject(0) as COSDictionary).getString(COSName.NAME))
            assertEquals(2, (default.getDictionaryObject(COSName.ORDER) as COSArray).size())
            assertEquals(1, (default.getDictionaryObject(COSName.AS) as COSArray).size())
            // the file says it needs a reader for the newer of the two documents
            assertEquals("1.5", catalog.getNameAsString(COSName.VERSION))
        }
        publish("layers-new", s.currentFile, pages = 4, untouchedPrefixOf = original,
            pagesFrom = mapOf(1 to (layers to 0), 2 to (layers to 1)),
            layers = mapOf("Hidden draft" to false, "Shown notes" to true))

        // into a document that has layers of its own
        val withLayers = fixture("layers.pdf")
        val t = open(withLayers)
        t.insertPages(1, layers)
        PDDocument.load(t.currentFile).use { doc ->
            val properties = doc.documentCatalog.cosObject.getDictionaryObject(COSName.OCPROPERTIES) as COSDictionary
            val default = properties.getDictionaryObject(COSName.D) as COSDictionary
            assertEquals(4, (properties.getDictionaryObject(COSName.OCGS) as COSArray).size())
            assertEquals(2, (default.getDictionaryObject(COSName.OFF) as COSArray).size())
            assertEquals(4, (default.getDictionaryObject(COSName.ORDER) as COSArray).size())
            assertEquals(2, (default.getDictionaryObject(COSName.AS) as COSArray).size())
        }
        publish("layers-merged", t.currentFile, pages = 4, untouchedPrefixOf = withLayers,
            samePages = mapOf(0 to 0, 1 to 1), pagesFrom = mapOf(2 to (layers to 0), 3 to (layers to 1)),
            // two layers of each name now, and both of a name start out the same way
            layers = mapOf("Hidden draft" to false, "Shown notes" to true))
    }

    @Test
    fun whatDescribesTheOtherDocumentAsAWholeStaysBehind() {
        val original = fixture("basic.pdf")
        val s = open(original)
        s.insertPages(0, fixture("extras.pdf"))
        PDDocument.load(s.currentFile).use { doc ->
            val catalog = doc.documentCatalog.cosObject
            val pages = (1..3).map { doc.getPage(it).cosObject }
            // the pool of resources all three pages draw from was copied once
            assertSame(pages[0].getDictionaryObject(COSName.RESOURCES), pages[1].getDictionaryObject(COSName.RESOURCES))
            assertSame(pages[0].getDictionaryObject(COSName.RESOURCES), pages[2].getDictionaryObject(COSName.RESOURCES))
            for (page in pages) {
                assertTrue("the size is written into the page", page.containsKey(COSName.MEDIA_BOX))
                assertFalse(page.containsKey(COSName.STRUCT_PARENTS))
                assertFalse(page.containsKey(COSName.B))
            }
            for (key in listOf(COSName.STRUCT_TREE_ROOT, COSName.THREADS, COSName.PIECE_INFO, COSName.NAMES, COSName.DESTS)) {
                assertFalse("$key", catalog.containsKey(key))
            }
            // links by name now name their page: the copy of the page they led to
            val links = pages[0].getDictionaryObject(COSName.ANNOTS) as COSArray
            val byName = links.getObject(0) as COSDictionary
            assertSame(pages[2], (byName.getDictionaryObject(COSName.DEST) as COSArray).getObject(0))
            val byAction = (links.getObject(1) as COSDictionary).getDictionaryObject(COSName.A) as COSDictionary
            assertSame(pages[1], (byAction.getDictionaryObject(COSName.D) as COSArray).getObject(0))
            // the field came, with what was typed into it; the form's second description did not
            val form = doc.documentCatalog.acroForm
            assertEquals("typed birchvalue", form.getField("remark").valueAsString)
            assertFalse(form.cosObject.containsKey(COSName.XFA))
        }
        assertPresent(s.currentFile, "birchform", "AMBERPIXELS!", "BIRCHPIXELS!", "CEDARPIXELS!")
        assertAbsent(s.currentFile, "maple", "walnut", "teak", "threadtitle", "amberalt", "amberbook", "cedarplace", "oldamberplace")
        publish("extras", s.currentFile, pages = 5, untouchedPrefixOf = original,
            links = listOf("1>3", "1>2", "3>1"), bookmarks = emptyList(), fields = listOf("remark"),
            attachments = emptyList(), tagged = false,
            absent = listOf("maple", "walnut", "teak", "threadtitle", "amberalt", "amberbook", "cedarplace"))
    }

    @Test
    fun aDigitalSignatureIsNotCarriedOverButWhatItLooksLikeIs() {
        val original = fixture("basic.pdf")
        val signed = fixture("signed.pdf")
        val s = open(original)
        s.insertPages(1, signed)
        PDDocument.load(s.currentFile).use { doc ->
            val field = doc.documentCatalog.acroForm.getField("Signature1").cosObject
            assertFalse("the signature itself", field.containsKey(COSName.V))
            assertTrue("what it looks like", field.containsKey(COSName.AP))
        }
        assertPresent(s.currentFile, "Signed by signame")
        assertAbsent(s.currentFile, "Signer signame", "adbe.pkcs7.detached")
        publish("signed-source", s.currentFile, pages = 4, untouchedPrefixOf = original,
            pagesFrom = mapOf(2 to (signed to 0), 3 to (signed to 1)), fields = listOf("Signature1"))

        // a signed document can receive pages; its signature is left exactly as it is
        val target = fixture("signed.pdf")
        val t = open(target)
        t.insertPages(1, fixture("columns.pdf"))
        assertTrue(sameBytesPrefix(target, t.currentFile))
        PDDocument.load(t.currentFile).use { doc ->
            assertTrue(doc.documentCatalog.acroForm.getField("Signature1").cosObject.containsKey(COSName.V))
        }
    }

    // --- what is refused ------------------------------------------------------------------------------

    private fun refused(reason: PdfEditException.Reason, vararg others: PdfEditException.Reason, block: () -> Unit) {
        try {
            block()
            fail("must be refused")
        } catch (e: PdfEditException) {
            assertTrue("refused for ${e.reason}: ${e.message}", e.reason == reason || e.reason in others)
        }
    }

    @Test
    fun aDocumentThatCannotBeUsedIsRefusedAndNothingHappens() {
        val original = fixture("basic.pdf")
        val s = open(original)
        val selection = selectWords(s, 0, "Sales", "grew")

        refused(PdfEditException.Reason.SOURCE_PROTECTED) { s.insertPages(0, fixture("encrypted_user.pdf")) }
        // opens without a password, but its author restricted what may be done with it
        refused(PdfEditException.Reason.SOURCE_PROTECTED) { s.insertPages(0, fixture("encrypted_owner.pdf")) }
        if (fixtureExists("encrypted_cert.pdf")) {
            refused(PdfEditException.Reason.SOURCE_PROTECTED, PdfEditException.Reason.SOURCE_UNREADABLE) {
                s.insertPages(0, fixture("encrypted_cert.pdf"))
            }
        }
        val notAPdf = File(tmp.newFolder(), "notes.pdf").apply { writeText("This is not a PDF at all.\n".repeat(50)) }
        refused(PdfEditException.Reason.SOURCE_UNREADABLE) { s.insertPages(0, notAPdf) }
        val empty = File(tmp.newFolder(), "empty.pdf").apply { writeBytes(ByteArray(0)) }
        refused(PdfEditException.Reason.SOURCE_UNREADABLE) { s.insertPages(0, empty) }
        refused(PdfEditException.Reason.SOURCE_UNREADABLE) { s.insertPages(0, File(tmp.root, "missing.pdf")) }
        refused(PdfEditException.Reason.STALE) { s.insertPages(2, fixture("columns.pdf")) }
        refused(PdfEditException.Reason.STALE) { s.insertPages(-1, fixture("columns.pdf")) }

        assertEquals(2, s.pageCount)
        assertFalse(s.canUndo)
        assertSame(s.originalFile, s.currentFile)
        // nothing was disturbed: what was selected before can still be used
        s.addHighlight(selection)
        assertEquals(1, s.markups(0).size)
    }

    @Test
    fun nothingCanBeAddedToAProtectedDocument() {
        val s = open("encrypted_owner.pdf")
        refused(PdfEditException.Reason.NOT_ALLOWED) { s.insertPages(0, fixture("columns.pdf")) }
        assertFalse(s.canUndo)
    }

    @Test
    fun pagesThatFailVerificationAreNotKept() {
        val original = fixture("basic.pdf")
        var reject = true
        val s = open(original, SaveVerifier { candidate, previous, check ->
            if (reject && check.copied.isNotEmpty()) throw IllegalStateException("Page 2 would not look like the page it was copied from")
            reloadVerifier.verify(candidate, previous, check)
        })
        refused(PdfEditException.Reason.VERIFICATION_FAILED) { s.insertPages(0, fixture("page_tree.pdf")) }
        assertEquals(2, s.pageCount)
        assertFalse(s.canUndo)
        assertSame(s.originalFile, s.currentFile)
        assertFalse("the rejected file is not left lying around", File(File(original.parentFile, "work-0"), "edited.tmp").exists())

        // and the document is as usable as before
        reject = false
        assertEquals(6, s.insertPages(0, fixture("page_tree.pdf")))
        assertEquals(8, s.pageCount)
        s.addHighlight(selectWords(s, 0, "Sales", "grew"))
    }
}
