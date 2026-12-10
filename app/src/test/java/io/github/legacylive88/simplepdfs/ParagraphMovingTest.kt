package io.github.legacylive88.simplepdfs

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.legacylive88.simplepdfs.pdfcore.ParagraphInfo
import io.github.legacylive88.simplepdfs.pdfcore.PdfPoint
import io.github.legacylive88.simplepdfs.pdfcore.PdfSession
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Feature 13 as the app shows it: after a paragraph was saved, what follows it moves with it –
 * down or up its page, on to the next pages, on to pages that are added – and the screen is
 * told which pages to draw again, the reader keeps their place, the message says what
 * happened and offers Undo, and Undo puts everything back. Where nothing could move, the
 * message says why. The engine side of all this is tested in `pdfcore` (FlowOverflowTest
 * and the other Flow tests); here it is the app's part of it.
 *
 * The documents are the shared fixtures `flow.pdf` (four A4 pages: page 1 full and running
 * on to page 2, page 2 ending half way down, page 4 full) and `page_tree.pdf` (six pages, the
 * third the only one of its branch of the page tree).
 */
@RunWith(RobolectricTestRunner::class)
class ParagraphMovingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var vm: DocumentViewModel
    private lateinit var rasterizers: FakeRasterizer.Factory
    private val events = ArrayList<UiEvent>()
    private var collector: Job? = null
    private lateinit var file: File

    /** A sentence that makes a paragraph of body text longer by a few lines (the one the engine's tests use). */
    private val more = " The treasurer added a note about the accounts of the club, which were audited in March and " +
        "found to be in good order by the two members who had been asked to look at them."

    @Before
    fun setUp() {
        rasterizers = FakeRasterizer.Factory()
        vm = DocumentViewModel(app, rasterizers, reloadVerifier, Dispatchers.IO)
        collector = CoroutineScope(Dispatchers.Main.immediate).launch { vm.events.collect { events.add(it) } }
        Robolectric.setupContentProvider(TestDocumentProvider::class.java, TestDocumentProvider.AUTHORITY)
        TestDocumentProvider.writable = true
        TestDocumentProvider.seekable = true
        TestDocumentProvider.modes.clear()
    }

    @After
    fun tearDown() {
        collector?.cancel()
        vm.closeDocument()
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun open(name: String) {
        file = File(tmp.newFolder(), name)
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("document ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
    }

    private fun idle() = awaitMain("idle") { !vm.state.value.working && !vm.state.value.textBusy }

    /** What is in the user's file right now, read with a brand new engine instance. */
    private fun <T> inspect(block: (PdfSession) -> T): T {
        val copy = File(tmp.newFolder(), "inspect.pdf")
        file.copyTo(copy)
        val s = PdfSession.open(app, copy, File(copy.parentFile, "work"))
        try {
            return block(s)
        } finally {
            s.close()
        }
    }

    /** Where [text] is on [page] of the user's file: the box of its first line, or null. */
    private fun find(page: Int, text: String): Quad? = inspect { s ->
        if (page >= s.pageCount) null else s.findText(page, text, ignoreCase = false).firstOrNull()?.quads?.get(0)
    }

    /** Opens the paragraph that holds [text] on [page] the way a double tap does. */
    private fun paragraph(page: Int, text: String): ParagraphInfo {
        val seen = events.size
        val q = find(page, text)!!
        vm.onDoubleTap(page, (q.left + q.right) / 2f, (q.top + q.bottom) / 2f)
        awaitMain("editor requested") { events.drop(seen).any { it is UiEvent.EditParagraph } }
        return events.filterIsInstance<UiEvent.EditParagraph>().last().paragraph
    }

    /** Saves [newText] for [paragraph] and waits until the file has been written back; returns the events it caused. */
    private fun save(paragraph: ParagraphInfo, newText: String): List<UiEvent> {
        val seen = events.size
        val length = file.length()
        vm.saveParagraph(paragraph, newText)
        awaitMain("result") { events.drop(seen).any { it is UiEvent.ParagraphResult } }
        assertEquals("0 means saved", 0, events.drop(seen).filterIsInstance<UiEvent.ParagraphResult>().single().error)
        awaitMain("written back") { file.length() > length && !vm.state.value.working }
        idle()
        return events.drop(seen)
    }

    private fun undo(): List<UiEvent> {
        val seen = events.size
        val length = file.length()
        vm.undo()
        awaitMain("undone") { events.drop(seen).any { it is UiEvent.Message } && !vm.state.value.working }
        awaitMain("written back") { file.length() != length }
        idle()
        return events.drop(seen)
    }

    private fun List<UiEvent>.changedPages(): List<Int> = filterIsInstance<UiEvent.PageChanged>().map { it.pageIndex }

    /** How many lines the paragraph that holds [text] on [page] of the user's file has. */
    private fun linesOf(page: Int, text: String): Int = inspect { s ->
        val q = s.findText(page, text, ignoreCase = false).first().quads[0]
        s.paragraphAt(page, PdfPoint((q.left + q.right) / 2f, (q.top + q.bottom) / 2f))!!.quads.size
    }

    /** True when [distance] is a whole number of lines of flow.pdf's body text (14 pt), one or more. */
    private fun wholeLines(distance: Float): Boolean = distance > 13.5f && kotlin.math.abs(distance - 14f * Math.round(distance / 14f)) < 0.5f

    // --- moving on the page and on to the next ------------------------------------------------------

    @Test
    fun whatFollowsMovesDownTheMessageSaysSoAndUndoPutsItBack() {
        open("flow.pdf")
        val original = file.readBytes()
        val hotel = find(1, "Hotel:")!!
        val golf = paragraph(1, "Golf:")
        val lines = golf.quads.size

        val saved = save(golf, golf.text + more)
        val told = saved.filterIsInstance<UiEvent.Message>().single()
        assertEquals(R.string.msg_paragraph_moved_down, told.text)
        assertTrue("the message offers Undo", told.undoable)
        assertEquals("only the page of the paragraph changed", listOf(1), saved.changedPages())
        assertEquals("no pages were added", 4, vm.state.value.pageCount)
        assertEquals(0, vm.state.value.structureVersion)
        // the next paragraph is as many lines lower in the file as the paragraph grew by
        val grew = linesOf(1, "Golf:") - lines
        assertTrue(grew > 0)
        assertEquals(hotel.top + 14f * grew, find(1, "Hotel:")!!.top, 0.5f)
        assertTrue(file.readBytes().copyOfRange(0, original.size).contentEquals(original))

        val undone = undo()
        assertTrue(undone.filterIsInstance<UiEvent.Message>().any { it.text == R.string.msg_undone_paragraph })
        assertEquals(listOf(1), undone.changedPages())
        assertTrue("and the page is shown", undone.filterIsInstance<UiEvent.PageChanged>().single().reveal)
        assertEquals(hotel.top, find(1, "Hotel:")!!.top, 0.01f)
        assertTrue("the file is what it was", file.readBytes().contentEquals(original))
    }

    @Test
    fun whatFollowsAParagraphThatGotShorterMovesUp() {
        open("flow.pdf")
        val hotel = find(1, "Hotel:")!!
        val golf = paragraph(1, "Golf:")
        // the paragraph keeps its first sentence only: it is a line long now, or two
        val shorter = golf.text.substringBefore(". ") + "."
        assertTrue(shorter.length < golf.text.length / 2)

        val saved = save(golf, shorter)
        assertEquals(R.string.msg_paragraph_moved_up, saved.filterIsInstance<UiEvent.Message>().single().text)
        assertTrue(saved.filterIsInstance<UiEvent.Message>().single().undoable)
        assertEquals(listOf(1), saved.changedPages())
        assertTrue("higher up: ${find(1, "Hotel:")!!.top} from ${hotel.top}", find(1, "Hotel:")!!.top < hotel.top - 13f)
    }

    @Test
    fun whatNoLongerFitsGoesOnToTheNextPageAndBothPagesAreDrawnAgain() {
        open("flow.pdf")
        val bravo = paragraph(0, "Bravo:")
        val golf = find(1, "Golf:")!!
        val highlightsAsked = vm.state.value.markupVersion

        val saved = save(bravo, bravo.text + more)
        val told = saved.filterIsInstance<UiEvent.Message>().single()
        assertEquals(R.string.msg_paragraph_moved_on, told.text)
        assertEquals("as far as page 2", "2", told.argument)
        assertTrue(told.undoable)
        assertEquals("page 1 and page 2 are drawn again, page 1 first", listOf(0, 1), saved.changedPages())
        assertTrue(vm.state.value.markupVersion > highlightsAsked)
        assertEquals(4, vm.state.value.pageCount)
        // page 2 took in lines at its head, so what was on it is that many lines lower
        val lower = find(1, "Golf:")!!.top - golf.top
        assertTrue("$lower", wholeLines(lower))

        val undone = undo()
        assertEquals("Undo draws both pages again", listOf(0, 1), undone.changedPages())
        assertEquals(golf.top, find(1, "Golf:")!!.top, 0.01f)
    }

    // --- pages that are added -----------------------------------------------------------------------

    @Test
    fun aPageAddedAtTheEndKeepsTheReadersPlaceAndUndoTakesItAwayAgain() {
        open("flow.pdf")
        val juliet = paragraph(3, "Juliet:")
        val before = vm.state.value.structureVersion
        // the last word on the page, which is the last word of the paragraph that fills it
        val last = inspect { it.pageTextContent(3) }.lines().single { it.startsWith("Kilo") }.substringAfterLast(' ')

        val saved = save(juliet, juliet.text + more)
        val told = saved.filterIsInstance<UiEvent.Counted>().single()
        assertEquals(R.plurals.msg_paragraph_pages_added, told.text)
        assertEquals("one page", 1, told.quantity)
        assertEquals("page 5", "5", told.argument)
        assertTrue(told.undoable)
        var s = vm.state.value
        assertEquals(5, s.pageCount)
        assertEquals("the pages are laid out again", before + 1, s.structureVersion)
        assertTrue("and the reader stays where they are", s.keepPlace)
        assertEquals("the page of the paragraph is kept in view", 3, s.showPage)
        assertEquals("the four pages before the new one keep their pictures until they are drawn again", 4, s.keepPictures)
        assertNotNull("what no longer fitted is on the new page", find(4, last))
        assertEquals(5, inspect { it.pageCount })

        val undone = undo()
        assertTrue(undone.filterIsInstance<UiEvent.Message>().any { it.text == R.string.msg_undone_paragraph })
        s = vm.state.value
        assertEquals(4, s.pageCount)
        assertEquals(before + 2, s.structureVersion)
        assertTrue(s.keepPlace)
        assertEquals(3, s.showPage)
        assertEquals(4, s.keepPictures)
        assertEquals(4, inspect { it.pageCount })
    }

    @Test
    fun aPageAddedBetweenOthersMovesTheirNumbersOnAndOnlyThePagesBeforeItKeepTheirPictures() {
        open("page_tree.pdf")
        val charlie = paragraph(2, "charlie")
        val saved = save(charlie, charlie.text + more.repeat(3))
        val told = saved.filterIsInstance<UiEvent.Counted>().single()
        assertEquals(1, told.quantity)
        assertEquals("the new page is page 4", "4", told.argument)
        val s = vm.state.value
        assertEquals(7, s.pageCount)
        assertTrue(s.keepPlace)
        assertEquals(2, s.showPage)
        assertEquals("pages 1 to 3 are where they were; page 4 on are other pages now", 3, s.keepPictures)
        assertNotNull("what was page 4 is page 5", find(4, "delta"))

        undo()
        assertEquals(6, vm.state.value.pageCount)
        assertEquals(3, vm.state.value.keepPictures)
        assertNotNull(find(3, "delta"))
    }

    // --- where nothing could move -------------------------------------------------------------------

    @Test
    fun whereNothingCouldMoveTheMessageSaysWhy() {
        open("flow.pdf")
        // the running head at the top of the page is not part of what runs down the page
        val head = paragraph(0, "Riverside")
        val saved = save(head, head.text + " - with the accounts of the year, the minutes of the meetings and the list of members")
        val told = saved.filterIsInstance<UiEvent.Message>().single()
        assertTrue(
            "made smaller, or too long for its room: ${app.getString(told.text)}",
            told.text == R.string.msg_paragraph_saved_smaller_kept || told.text == R.string.msg_paragraph_saved_overflow_kept,
        )
        assertEquals(app.getString(R.string.flow_reason_not_body), told.argument)
        assertFalse("nothing moved, so the message is the plain kind", told.undoable)
        assertEquals(listOf(0), saved.changedPages())
        assertEquals(4, vm.state.value.pageCount)
        // the text of the message reads as one sentence with its reason
        val text = app.getString(told.text, told.argument)
        assertTrue(text, text.endsWith("(a heading or foot of the page, a page number, or text at an angle)."))
    }

    @Test
    fun aParagraphThatKeepsItsLengthMovesNothingAndSaysSoPlainly() {
        open("flow.pdf")
        val golf = paragraph(1, "Golf:")
        val hotel = find(1, "Hotel:")!!
        val saved = save(golf, golf.text.replaceFirst("Golf:", "Golf -"))
        assertEquals(R.string.msg_paragraph_saved, saved.filterIsInstance<UiEvent.Message>().single().text)
        assertEquals(listOf(1), saved.changedPages())
        assertEquals(hotel.top, find(1, "Hotel:")!!.top, 0.01f)
    }
}
