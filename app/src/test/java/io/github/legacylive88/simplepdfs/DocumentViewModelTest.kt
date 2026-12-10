package io.github.legacylive88.simplepdfs

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.MarkupInfo
import io.github.legacylive88.simplepdfs.pdfcore.MarkupKind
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
import org.junit.Assert.assertNull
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
 * The app's behaviour, tested without a device: the real engine and the real file handling,
 * with only the pixel renderer replaced. What the user's file contains afterwards is always
 * checked by opening it again from scratch.
 */
@RunWith(RobolectricTestRunner::class)
class DocumentViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var vm: DocumentViewModel
    private lateinit var rasterizers: FakeRasterizer.Factory
    private val events = ArrayList<UiEvent>()
    private var collector: Job? = null
    private lateinit var file: File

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
        DocumentViewModel.holdMeasuring = false
        collector?.cancel()
        vm.closeDocument()
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun fixture(name: String): File {
        val f = File(tmp.newFolder(), name)
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        return f
    }

    private fun open(name: String): File {
        file = fixture(name)
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("document ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        return file
    }

    private fun idle() = awaitMain("idle") { !vm.state.value.working && !vm.state.value.textBusy }

    /** What is in a file right now, read with a brand new engine instance. */
    private fun <T> inspect(f: File, block: (PdfSession) -> T): T {
        val copy = File(tmp.newFolder(), "inspect.pdf")
        f.copyTo(copy)
        val s = PdfSession.open(app, copy, File(copy.parentFile, "work"))
        try {
            return block(s)
        } finally {
            s.close()
        }
    }

    private fun centre(q: Quad) = floatArrayOf((q.left + q.right) / 2f, (q.top + q.bottom) / 2f)

    private fun locate(page: Int, text: String): FloatArray =
        inspect(file) { centre(it.findText(page, text, ignoreCase = false).first().quads[0]) }

    private fun tap(page: Int, text: String) {
        val p = locate(page, text)
        vm.onTap(page, p[0], p[1])
    }

    private fun select(page: Int, from: String, to: String) {
        vm.toggleSelectMode()
        tap(page, from)
        tap(page, to)
        awaitMain("selection") { vm.state.value.selection != null }
    }

    private inline fun <reified T : UiEvent> lastEvent(): T? = events.filterIsInstance<T>().lastOrNull()

    private fun messages(): List<Int> = events.filterIsInstance<UiEvent.Message>().map { it.text }

    // --- opening ----------------------------------------------------------------------------------

    @Test
    fun openingADocumentShowsItAndThenMakesTextToolsAvailable() {
        open("basic.pdf")
        val s = vm.state.value
        assertEquals("basic.pdf", s.title)
        assertEquals(2, s.pageCount)
        assertTrue(s.toolsVisible)
        assertEquals(SelectMode.OFF, s.selectMode)
        assertFalse(s.editsNotInOriginal)
        assertEquals(2, vm.pageCount)
        assertEquals(612f, vm.pageSize(0)[0], 0.01f)
        assertEquals(792f, vm.pageSize(0)[1], 0.01f)
        assertEquals(Uri.fromFile(file), vm.currentUri)
        assertEquals("the document is remembered", "basic.pdf", vm.recents.list().first().name)
    }

    @Test
    fun pagesOfDifferentSizesAreMeasuredInTheBackground() {
        open("rotated.pdf")
        awaitMain("all pages measured") { vm.pageSize(1)[0] == 792f && vm.pageSize(4)[0] == 700f }
        assertEquals(612f, vm.pageSize(1)[1], 0.01f)
        assertEquals(464f, vm.pageSize(4)[1], 0.01f)
        assertTrue("the screen is told to lay pages out again", vm.state.value.layoutVersion > 0)
    }

    @Test
    fun whatIsTappedOnAPageIsFoundThereWhetherOrNotThePageHasBeenMeasured() {
        // The regression test for taps, highlights and signatures landing beside the spot.
        // Until a page has been measured it is taken to be as large as the first. The ratio
        // between the renderer's and the engine's measure of a page used to be worked out
        // from whatever size was at hand, and kept: on a page that lies on its side it came
        // out as 612 / 792 when the page was asked about before it had been measured.
        DocumentViewModel.holdMeasuring = true
        open("rotated.pdf")
        assertEquals("the second page is still taken to be as large as the first", 612f, vm.pageSize(1)[0], 0.01f)
        vm.markups(1) // the screen asks for a page's highlights when it draws the page
        select(1, "Rotated", "one")
        assertEquals("Rotated page text line one", vm.state.value.selection!!.text)
        assertEquals("renderer and engine agree about this page", 1f, vm.overlayScale(1), 0f)
        vm.clearSelection()

        DocumentViewModel.holdMeasuring = false
        awaitMain("the second page measured") { vm.pageSize(1)[0] == 792f }
        assertEquals("and nothing worked out before that is kept", 1f, vm.overlayScale(1), 0f)
        select(1, "second", "below")
        assertEquals("second line below", vm.state.value.selection!!.text)
        vm.highlightSelection()
        idle()
        val quad = inspect(file) { it.markups(1).single { m -> m.kind == MarkupKind.HIGHLIGHT }.quads[0] }
        val words = inspect(file) { it.findText(1, "second line below", ignoreCase = false).first().quads[0] }
        assertEquals("the highlight is on the words", words.left, quad.left, 0.5f)
        assertEquals(words.top, quad.top, 0.5f)
        assertEquals(1f, vm.overlayScale(1), 0f)
    }

    @Test
    fun whereTheRendererCountsAPageInOtherUnitsTapsAndHighlightsAreConverted() {
        // A renderer may count a page in other units than the engine (a PDF can state a
        // "UserUnit"). What the screen draws on the page and what is tapped on it is then
        // converted – by a ratio that only a measured size can give.
        rasterizers.unit = 2f
        DocumentViewModel.holdMeasuring = true
        open("basic.pdf")
        assertEquals(1224f, vm.pageSize(0)[0], 0.01f)
        fun tapTwiceAsFarOut(page: Int, text: String) {
            val p = locate(page, text)
            vm.onTap(page, 2 * p[0], 2 * p[1])
        }
        fun selectTwiceAsFarOut(page: Int, from: String, to: String) {
            vm.toggleSelectMode()
            tapTwiceAsFarOut(page, from)
            tapTwiceAsFarOut(page, to)
            awaitMain("selection") { vm.state.value.selection != null }
        }

        // The first page is measured as the document opens.
        vm.markups(0)
        awaitMain("the engine was asked about the first page") { vm.overlayScale(0) == 2f }
        // The second has not been measured: nothing can be said about it yet …
        vm.markups(1)
        selectTwiceAsFarOut(0, "Quarterly", "Report")
        assertEquals("Quarterly Report", vm.state.value.selection!!.text)
        vm.clearSelection()
        assertEquals(1224f, vm.pageSize(1)[0], 0.01f)
        assertEquals("not measured, no ratio", 1f, vm.overlayScale(1), 0f)

        // … until it has been. It is as large as it was taken to be, so no page moves; but
        // what is drawn on it is drawn in another place, and the screen has to be told.
        val drawn = vm.state.value.markupVersion
        val laidOut = vm.state.value.layoutVersion
        DocumentViewModel.holdMeasuring = false
        awaitMain("the second page measured") { vm.overlayScale(1) == 2f }
        awaitMain("the screen is told to draw again") { vm.state.value.markupVersion > drawn }
        assertEquals("no page has changed its size", laidOut, vm.state.value.layoutVersion)
        selectTwiceAsFarOut(1, "second", "line")
        assertEquals("second page has a single line", vm.state.value.selection!!.text)
        vm.highlightSelection()
        idle()
        val quad = inspect(file) { it.markups(1).single { m -> m.kind == MarkupKind.HIGHLIGHT }.quads[0] }
        val words = inspect(file) { it.findText(1, "second page has a single line", ignoreCase = false).first().quads[0] }
        assertEquals("the highlight is on the words, in the page's own measure", words.left, quad.left, 0.5f)
        assertEquals(words.right, quad.right, 0.5f)
        assertEquals(words.top, quad.top, 0.5f)
    }

    @Test
    fun aFileThatIsNotAPdfIsReportedAndForgotten() {
        file = File(tmp.newFolder(), "notes.pdf")
        file.writeText("not a pdf")
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("failure") { vm.state.value.phase == Phase.FAILED }
        assertEquals(R.string.err_open_failed, vm.state.value.error)
        assertEquals("notes.pdf", vm.state.value.title)
        assertTrue(vm.recents.list().none { it.uri == Uri.fromFile(file) })
        assertNull(vm.currentUri)
    }

    @Test
    fun aPasswordProtectedFileIsExplained() {
        file = fixture("encrypted_user.pdf")
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("failure") { vm.state.value.phase == Phase.FAILED }
        assertEquals(R.string.err_password, vm.state.value.error)
    }

    @Test
    fun aDocumentWithFormFieldsOrStampsNamesWhatCannotBeShown() {
        // Android's renderer draws no annotations before Android 15 (the fake behaves the same)
        open("form_stamp.pdf")
        awaitMain("notice") { messages().contains(R.string.msg_annotations_not_shown) }
        val notices = events.filterIsInstance<UiEvent.Message>().filter { it.text == R.string.msg_annotations_not_shown }
        assertEquals("said once", 1, notices.size)
        assertEquals("filled-in form fields, notes and stamps", notices[0].argument)
        assertTrue("stays up long enough to be read", notices[0].long)

        // highlights are drawn by the app itself and ordinary documents have nothing to miss
        events.clear()
        for (name in listOf("annotated.pdf", "basic.pdf")) {
            open(name)
            // a selection goes through the engine after the check, so the check is over by now
            select(0, "Sales", "trend")
            idle()
            assertFalse(name, messages().contains(R.string.msg_annotations_not_shown))
        }
    }

    @Test
    fun onlyWhatTheRendererLeavesOutIsMentioned() {
        // Android 15 and newer draw form fields, but still no stamps or notes
        rasterizers.drawnAnnotationKinds = setOf(AnnotationKind.FORM_FIELD)
        open("form_stamp.pdf")
        awaitMain("notice") { messages().contains(R.string.msg_annotations_not_shown) }
        assertEquals("notes and stamps", lastEvent<UiEvent.Message>()!!.argument)

        // a renderer that draws everything leaves nothing to say
        events.clear()
        rasterizers.drawnAnnotationKinds = AnnotationKind.entries.toSet()
        open("form_stamp.pdf")
        select(0, "Sales", "trend")
        idle()
        assertFalse(messages().contains(R.string.msg_annotations_not_shown))
    }

    @Test
    fun openingAnotherDocumentReplacesTheFirstAndClosingReturnsToTheStartScreen() {
        open("basic.pdf")
        val first = file
        open("justified.pdf")
        assertEquals("justified.pdf", vm.state.value.title)
        assertEquals(1, vm.state.value.pageCount)
        awaitMain("first document released") { synchronized(rasterizers.log) { rasterizers.log.any { it.startsWith("close ") } } }
        vm.closeDocument()
        assertEquals(Phase.EMPTY, vm.state.value.phase)
        assertNull(vm.currentUri)
        assertEquals(0, vm.pageCount)
        assertTrue(first.exists())
    }

    // --- feature 3 --------------------------------------------------------------------------------

    @Test
    fun toolsCanBeHiddenAndShown() {
        open("basic.pdf")
        vm.setToolsVisible(false)
        assertFalse(vm.state.value.toolsVisible)
        vm.setToolsVisible(true)
        assertTrue(vm.state.value.toolsVisible)
    }

    // --- feature 5 --------------------------------------------------------------------------------

    @Test
    fun selectButtonThenTwoTapsSelectsTheTextBetweenThemAndSwitchesSelectOff() {
        open("basic.pdf")
        vm.toggleSelectMode()
        assertEquals(SelectMode.FIRST_POINT, vm.state.value.selectMode)

        tap(0, "Sales")
        awaitMain("first point") { vm.state.value.selectMode == SelectMode.SECOND_POINT }
        assertEquals(0, vm.state.value.anchorPage)
        assertEquals("the tapped word is marked", 1, vm.state.value.anchorQuads.size)
        assertNull(vm.state.value.selection)

        tap(0, "trend")
        awaitMain("selection") { vm.state.value.selection != null }
        val s = vm.state.value
        assertEquals("Sales grew steadily in every region, and the team expects the trend", s.selection!!.text)
        assertEquals("select is no longer active after the second tap", SelectMode.OFF, s.selectMode)
        assertEquals(-1, s.anchorPage)
        assertEquals(2, s.selection!!.quads.size)
    }

    @Test
    fun twoQuickTapsAreHandledInOrderEvenWhileTheEngineIsStillLoading() {
        file = fixture("basic.pdf")
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("pages shown") { vm.state.value.phase == Phase.READY }
        // no waiting for the text engine here
        vm.toggleSelectMode()
        val a = locate(0, "Sales")
        val b = locate(0, "trend")
        vm.onTap(0, a[0], a[1])
        vm.onTap(0, b[0], b[1])
        awaitMain("selection") { vm.state.value.selection != null }
        assertEquals("Sales grew steadily in every region, and the team expects the trend", vm.state.value.selection!!.text)
    }

    @Test
    fun theSecondTapMustBeOnTheSamePage() {
        open("basic.pdf")
        vm.toggleSelectMode()
        tap(0, "Sales")
        awaitMain("first point") { vm.state.value.selectMode == SelectMode.SECOND_POINT }
        tap(1, "single")
        awaitMain("message") { messages().contains(R.string.msg_select_same_page) }
        assertEquals("still waiting for the second tap", SelectMode.SECOND_POINT, vm.state.value.selectMode)
        assertNull(vm.state.value.selection)
        tap(0, "trend")
        awaitMain("selection") { vm.state.value.selection != null }
    }

    @Test
    fun aPageWithoutTextSaysSo() {
        open("scan.pdf")
        vm.toggleSelectMode()
        vm.onTap(0, 200f, 300f)
        awaitMain("message") { messages().contains(R.string.msg_no_text_on_page) }
        assertEquals(SelectMode.FIRST_POINT, vm.state.value.selectMode)
    }

    @Test
    fun pressingSelectAgainAbandonsTheSelectionAndATapClearsAFinishedOne() {
        open("basic.pdf")
        vm.toggleSelectMode()
        tap(0, "Sales")
        awaitMain("first point") { vm.state.value.selectMode == SelectMode.SECOND_POINT }
        vm.toggleSelectMode()
        assertEquals(SelectMode.OFF, vm.state.value.selectMode)
        assertEquals(-1, vm.state.value.anchorPage)

        select(0, "Sales", "trend")
        vm.onTap(0, 300f, 600f)
        assertNull(vm.state.value.selection)
    }

    @Test
    fun copyHandsTheSelectedTextToTheScreen() {
        open("basic.pdf")
        select(0, "second", "blank")
        vm.copySelection()
        awaitMain("copy event") { lastEvent<UiEvent.CopyToClipboard>() != null }
        assertEquals("second paragraph follows after a blank", lastEvent<UiEvent.CopyToClipboard>()!!.text)
        assertNotNull("copying keeps the selection", vm.state.value.selection)
    }

    @Test
    fun highlightIsSavedInstantlyOverTheSameFile() {
        open("basic.pdf")
        val original = file.readBytes()
        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("saved") { !vm.state.value.working && vm.state.value.markupVersion > 0 }
        awaitMain("written back") { file.length() > original.size }

        assertNull("the selection is done with", vm.state.value.selection)
        assertFalse(vm.state.value.editsNotInOriginal)
        assertEquals("the screen can draw it", 1, vm.markups(0).size)
        // the user's own file now carries the highlight, with its original bytes untouched
        val saved = file.readBytes()
        assertTrue(saved.copyOfRange(0, original.size).contentEquals(original))
        inspect(file) { s ->
            val marks = s.markups(0)
            assertEquals(1, marks.size)
            assertEquals(MarkupKind.HIGHLIGHT, marks[0].kind)
        }
        // highlighting does not change page pixels, so the renderer keeps its file
        assertEquals(1, synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } })
    }

    @Test
    fun workingCopiesAnEarlierRunLeftBehindAreRemovedWhenADocumentOpens() {
        val left = File(File(app.cacheDir, "documents"), "doc-12345")
        assertTrue(left.mkdirs())
        File(left, "original.pdf").writeText("what was open when the app was killed")
        open("basic.pdf")
        assertFalse("what an earlier run left behind is gone", left.exists())
        assertEquals("the working copy of the open document is all there is", 1, File(app.cacheDir, "documents").listFiles()!!.size)
    }

    @Test
    fun aDocumentKeepsItsWorkingCopyWhenAnotherScreenOfTheAppOpensOne() {
        // Android keeps to one screen for this app, with one exception that is known: a
        // request to view a PDF that also asks for the app's screens to be cleared away first.
        // On Android 7 the screen that is about to go is handed that request as well and begins
        // to open the document, while the new screen opens it too. Each has its working copy,
        // and neither may take the other's for something an earlier run left behind.
        open("basic.pdf")
        val original = file.readBytes()
        val documents = File(app.cacheDir, "documents")
        val mine = documents.listFiles()!!.single()
        val other = DocumentViewModel(app, FakeRasterizer.Factory(), reloadVerifier, Dispatchers.IO)
        try {
            other.open(Uri.fromFile(fixture("rotated.pdf")), persist = false)
            awaitMain("the other screen's document ready") { other.state.value.phase == Phase.READY && other.state.value.textReady }
            assertTrue("the working copy of the document that was open first is still there", File(mine, "original.pdf").exists())
            assertEquals("each screen has its own", 2, documents.listFiles()!!.size)
            val theirs = documents.listFiles()!!.single { it != mine }

            // The document that was open first goes on working: a highlight is saved into its file.
            select(0, "Sales", "trend")
            vm.highlightSelection()
            awaitMain("saved") { !vm.state.value.working && vm.state.value.markupVersion > 0 }
            awaitMain("written back") { file.length() > original.size }
            inspect(file) { s -> assertEquals(1, s.markups(0).size) }

            // And the other way round: the first screen opens another document, and the
            // working copy of the other screen stays.
            open("page_tree.pdf")
            assertTrue("the other screen's working copy is still there", File(theirs, "original.pdf").exists())
            awaitMain("the working copy of the document that was closed has gone") { !mine.exists() }
        } finally {
            other.closeDocument()
        }
    }

    @Test
    fun removeHighlightTrimsAndWithoutAHighlightSaysSo() {
        open("basic.pdf")
        select(0, "Sales", "trend")
        vm.removeHighlightFromSelection()
        awaitMain("message") { messages().contains(R.string.msg_no_highlight_here) }
        assertNotNull("nothing happened, the selection stays", vm.state.value.selection)
        val untouched = file.readBytes()

        vm.highlightSelection()
        awaitMain("highlighted") { file.length() > untouched.size && !vm.state.value.working }
        select(0, "steadily", "every")
        vm.removeHighlightFromSelection()
        awaitMain("trimmed") { !vm.state.value.working && vm.state.value.selection == null }
        idle()
        inspect(file) { s ->
            val marks = s.markups(0)
            assertEquals(1, marks.size)
            assertEquals(3, marks[0].quads.size)
        }
    }

    @Test
    fun aProtectedDocumentCanBeViewedAndSelectedButNotChanged() {
        open("encrypted_owner.pdf")
        val original = file.readBytes()
        select(0, "Sales", "trend")
        assertEquals("its author forbids copying", "", vm.state.value.selection!!.text)
        vm.copySelection()
        awaitMain("message") { messages().contains(R.string.msg_copy_not_allowed) }
        vm.highlightSelection()
        awaitMain("message") { messages().contains(R.string.msg_protected) }
        idle()
        assertTrue(file.readBytes().contentEquals(original))
    }

    // --- feature 6 --------------------------------------------------------------------------------

    @Test
    fun doubleTapOnAParagraphOffersItForEditingAndSavingRewritesTheFile() {
        open("basic.pdf")
        val original = file.readBytes()
        val p = locate(0, "follows")
        vm.onDoubleTap(0, p[0], p[1])
        awaitMain("editor requested") { lastEvent<UiEvent.EditParagraph>() != null }
        val paragraph = lastEvent<UiEvent.EditParagraph>()!!.paragraph
        assertTrue(paragraph.text.startsWith("A second paragraph follows after a blank line."))

        val newText = "Rewritten from the app."
        vm.saveParagraph(paragraph, newText)
        awaitMain("result") { lastEvent<UiEvent.ParagraphResult>() != null }
        assertEquals("0 means saved", 0, lastEvent<UiEvent.ParagraphResult>()!!.error)
        awaitMain("written back") { file.length() > original.size && !vm.state.value.working }

        assertEquals("the screen is told which page to draw again", 0, lastEvent<UiEvent.PageChanged>()!!.pageIndex)
        // the new text is shorter by a line: what follows it came up (feature 13)
        assertTrue(messages().contains(R.string.msg_paragraph_moved_up))
        // the renderer was pointed at the new file
        assertEquals(2, synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } })
        val saved = file.readBytes()
        assertTrue(saved.copyOfRange(0, original.size).contentEquals(original))
        inspect(file) { s ->
            val text = s.pageTextContent(0)
            assertTrue(text, text.contains(newText))
            assertFalse(text, text.contains("A second paragraph follows"))
        }
    }

    @Test
    fun doubleTapWhileSelectingCountsAsATap() {
        open("basic.pdf")
        vm.toggleSelectMode()
        val p = locate(0, "follows")
        vm.onDoubleTap(0, p[0], p[1])
        awaitMain("first point") { vm.state.value.selectMode == SelectMode.SECOND_POINT }
        assertNull(lastEvent<UiEvent.EditParagraph>())
    }

    @Test
    fun doubleTapAwayFromTextOrOnAScanExplainsWhyNothingOpens() {
        open("basic.pdf")
        vm.onDoubleTap(0, 300f, 600f)
        awaitMain("message") { messages().contains(R.string.msg_no_paragraph) }
        assertNull(lastEvent<UiEvent.EditParagraph>())

        open("scan.pdf")
        val p = locate(1, "Scanned")
        vm.onDoubleTap(1, p[0], p[1])
        awaitMain("message") { messages().contains(R.string.reason_invisible) }
        assertNull(lastEvent<UiEvent.EditParagraph>())
    }

    @Test
    fun charactersTheFontsLackAreReportedToTheEditorAndNothingIsWritten() {
        open("basic.pdf")
        val original = file.readBytes()
        val p = locate(0, "follows")
        vm.onDoubleTap(0, p[0], p[1])
        awaitMain("editor requested") { lastEvent<UiEvent.EditParagraph>() != null }
        vm.saveParagraph(lastEvent<UiEvent.EditParagraph>()!!.paragraph, "Text with 中文 in it")
        awaitMain("result") { lastEvent<UiEvent.ParagraphResult>() != null }
        val result = lastEvent<UiEvent.ParagraphResult>()!!
        assertEquals(R.string.msg_unsupported_chars, result.error)
        assertEquals("中文", result.argument)
        idle()
        assertTrue(file.readBytes().contentEquals(original))
    }

    @Test
    fun aLongEditGoesOnToANewPageAndWhereNothingMayMoveItReportsThatTheTextOverflows() {
        val huge = (1..60).joinToString(" ") { "Sentence number $it keeps going." }
        fun saveHuge() {
            val p = locate(0, "follows")
            vm.onDoubleTap(0, p[0], p[1])
            awaitMain("editor requested") { lastEvent<UiEvent.EditParagraph>() != null }
            vm.saveParagraph(lastEvent<UiEvent.EditParagraph>()!!.paragraph, huge)
            awaitMain("result") { lastEvent<UiEvent.ParagraphResult>() != null }
            assertEquals(0, lastEvent<UiEvent.ParagraphResult>()!!.error)
            idle()
        }
        // What no longer fits goes on to a page that is added for it (feature 13).
        open("basic.pdf")
        saveHuge()
        val added = events.filterIsInstance<UiEvent.Counted>().singleOrNull()
        assertEquals("${messages()}", R.plurals.msg_paragraph_pages_added, added?.text)
        assertEquals(2 + added!!.quantity, vm.state.value.pageCount)
        assertEquals(2 + added.quantity, inspect(file) { it.pageCount })

        // Where the screen and the engine do not count the same pages (a damaged page list),
        // nothing may move to another page: the paragraph is set smaller in the room it has,
        // runs over what follows when even that is not enough, and the message says so.
        rasterizers.pageLimit = 1
        events.clear()
        open("basic.pdf")
        assertEquals(1, vm.state.value.pageCount)
        saveHuge()
        assertTrue("${messages()}", messages().contains(R.string.msg_paragraph_saved_overflow))
        assertEquals(1, vm.state.value.pageCount)
        assertEquals(2, inspect(file) { it.pageCount })
    }

    @Test
    fun aHighlightStaysOnItsWordsWhenItsParagraphIsEditedAndGoesWithThemWhenTheyAreTakenOut() {
        open("basic.pdf")
        select(0, "Sales", "steadily")
        vm.highlightSelection()
        awaitMain("highlighted") { !vm.state.value.working && vm.state.value.markupVersion > 0 }
        val highlighted = file.length()
        val was = vm.markups(0).single()
        /** The words of the saved file that the screen's highlight lies on: from the word its box begins on to the word it ends on. */
        fun under(mark: MarkupInfo): String = inspect(file) { s ->
            mark.quads.joinToString(" ") { box ->
                val y = (box.top + box.bottom) / 2f
                s.select(0, PdfPoint(box.left + 1f, y), PdfPoint(box.right - 1f, y))!!.text
            }
        }
        /** The box is drawn round those words: it begins and ends where they do. */
        fun assertRound(mark: MarkupInfo) = inspect(file) { s ->
            val words = s.findText(0, "Sales grew steadily", ignoreCase = false).single().quads.single()
            assertEquals(words.left, mark.quads.single().left, 0.6f)
            assertEquals(words.right, mark.quads.single().right, 0.6f)
        }
        assertEquals("Sales grew steadily", under(was))
        assertRound(was)

        // Words are typed in front of them: they stand further along their line.
        fun edit(change: (String) -> String) {
            val seen = events.size
            val p = locate(0, "paragraph")
            vm.onDoubleTap(0, p[0], p[1])
            awaitMain("editor requested") { events.drop(seen).any { it is UiEvent.EditParagraph } }
            val paragraph = lastEvent<UiEvent.EditParagraph>()!!.paragraph
            val text = change(paragraph.text)
            assertTrue(paragraph.text, text != paragraph.text)
            vm.saveParagraph(paragraph, text)
            awaitMain("result") { events.drop(seen).any { it is UiEvent.ParagraphResult } }
            assertEquals(0, lastEvent<UiEvent.ParagraphResult>()!!.error)
            idle()
        }
        edit { it.replace("third quarter.", "third quarter of the year.") }
        awaitMain("written back") { file.length() > highlighted }
        val edited = file.length()
        val now = vm.markups(0).single()
        assertEquals("what the screen draws lies on the same words", "Sales grew steadily", under(now))
        assertRound(now)
        assertEquals(was.colorRgb, now.colorRgb)
        assertTrue("further along the line: ${now.quads[0].left} from ${was.quads[0].left}", now.quads[0].left > was.quads[0].left + 20f)
        inspect(file) { s ->
            assertEquals("and the file says the same", now.quads.map { it.toString() }, s.markups(0).single().quads.map { it.toString() })
        }

        // The sentence they stand in is written anew without them: the highlight goes with them.
        edit { it.replace("Sales grew steadily in every region, and the team", "The team") }
        awaitMain("written back") { file.length() > edited }
        assertEquals("nothing is left for the screen to draw", emptyList<MarkupInfo>(), vm.markups(0))
        inspect(file) { s -> assertEquals(emptyList<MarkupInfo>(), s.markups(0)) }

        // Undo brings the words back, and the highlight on them.
        vm.undo()
        awaitMain("undone") { file.length() == edited && !vm.state.value.working }
        awaitMain("drawn again") { vm.markups(0).size == 1 }
        assertEquals("Sales grew steadily", under(vm.markups(0).single()))
        vm.undo()
        awaitMain("undone") { file.length() == highlighted && !vm.state.value.working }
        awaitMain("where it was") { vm.markups(0).singleOrNull()?.quads?.map { it.toString() } == was.quads.map { it.toString() } }
    }

    // --- saving over the same file ------------------------------------------------------------------

    @Test
    fun aReadOnlyDocumentKeepsEditsInTheAppUntilTheyAreSavedSomewhereElse() {
        val source = fixture("basic.pdf")
        val original = source.readBytes()
        TestDocumentProvider.file = source
        TestDocumentProvider.writable = false
        TestDocumentProvider.displayName = "Attachment.pdf"
        file = source
        vm.open(TestDocumentProvider.uri(), persist = false)
        awaitMain("ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        assertEquals("the provider's name is shown", "Attachment.pdf", vm.state.value.title)

        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("edit applied") { vm.state.value.markupVersion > 0 && !vm.state.value.working }
        awaitMain("flagged") { vm.state.value.editsNotInOriginal }
        assertTrue("the read-only original is untouched", source.readBytes().contentEquals(original))
        assertEquals("the edit is visible in the app", 1, vm.markups(0).size)

        // "Save as…" from the banner: the new file becomes the document from here on
        val target = File(tmp.newFolder(), "Mine.pdf")
        target.createNewFile()
        vm.saveCopyTo(Uri.fromFile(target), adopt = true)
        awaitMain("saved as") { !vm.state.value.editsNotInOriginal && !vm.state.value.working }
        assertEquals("Mine.pdf", vm.state.value.title)
        assertEquals(Uri.fromFile(target), vm.currentUri)
        inspect(target) { assertEquals(1, it.markups(0).size) }

        // and further edits are saved instantly over that new file
        val before = target.length()
        val savedAs = target.readBytes()
        file = target
        select(0, "second", "blank")
        vm.highlightSelection()
        awaitMain("second edit written") { target.length() != before && !vm.state.value.working }
        inspect(target) { assertEquals(2, it.markups(0).size) }
        assertTrue(source.readBytes().contentEquals(original))

        // Undo still reaches back past "Save as…", and it is the new file that follows.
        vm.undo()
        awaitMain("second highlight undone") { target.length() == before && !vm.state.value.working }
        assertTrue("the new file is what was saved as", target.readBytes().contentEquals(savedAs))
        vm.undo()
        awaitMain("first highlight undone") {
            !vm.state.value.canUndo && !vm.state.value.working && target.length() == original.size.toLong()
        }
        assertTrue("the new file is now the document as it was received", target.readBytes().contentEquals(original))
        assertFalse(vm.state.value.editsNotInOriginal)
        assertTrue("the read-only original was never written to", source.readBytes().contentEquals(original))
    }

    @Test
    fun aProviderWithoutRandomAccessGetsTheWholeFileRewritten() {
        val source = fixture("basic.pdf")
        TestDocumentProvider.file = source
        TestDocumentProvider.writable = true
        TestDocumentProvider.seekable = false
        file = source
        vm.open(TestDocumentProvider.uri(), persist = false)
        awaitMain("ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        val before = source.length()
        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("written") { source.length() > before && !vm.state.value.working }
        assertFalse(vm.state.value.editsNotInOriginal)
        inspect(source) { assertEquals(1, it.markups(0).size) }
    }

    // --- undo ---------------------------------------------------------------------------------------

    private fun openThroughProvider(name: String, writable: Boolean = true): File {
        val source = fixture(name)
        TestDocumentProvider.file = source
        TestDocumentProvider.writable = writable
        TestDocumentProvider.displayName = name
        file = source
        vm.open(TestDocumentProvider.uri(), persist = false)
        awaitMain("ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        return source
    }

    private fun message(text: Int): UiEvent.Message? = events.filterIsInstance<UiEvent.Message>().lastOrNull { it.text == text }

    private fun editParagraph(page: Int, word: String, newText: String) {
        val p = locate(page, word)
        events.removeAll { it is UiEvent.EditParagraph || it is UiEvent.ParagraphResult }
        vm.onDoubleTap(page, p[0], p[1])
        awaitMain("editor requested") { lastEvent<UiEvent.EditParagraph>() != null }
        vm.saveParagraph(lastEvent<UiEvent.EditParagraph>()!!.paragraph, newText)
        awaitMain("result") { lastEvent<UiEvent.ParagraphResult>() != null }
        assertEquals(0, lastEvent<UiEvent.ParagraphResult>()!!.error)
        idle()
    }

    @Test
    fun undoTakesEditsBackOneByOneOnTheScreenAndInTheUsersFile() {
        val source = openThroughProvider("basic.pdf")
        val original = source.readBytes()
        assertFalse(vm.state.value.canUndo)
        vm.undo()
        awaitMain("told there is nothing") { message(R.string.msg_nothing_to_undo) != null }
        idle()
        assertTrue(source.readBytes().contentEquals(original))

        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("highlight written") { source.length() > original.size && !vm.state.value.working }
        assertTrue(vm.state.value.canUndo)
        val withHighlight = source.readBytes()

        editParagraph(0, "follows", "Rewritten from the app.")
        awaitMain("edit written") { source.length() > withHighlight.size && !vm.state.value.working }
        val withEdit = source.readBytes()
        assertTrue("each edit is appended to the file as it was", withEdit.copyOf(withHighlight.size).contentEquals(withHighlight))
        val opensBefore = synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } }

        // first undo: the paragraph
        events.clear()
        vm.undo()
        awaitMain("paragraph back in the file") { source.length() == withHighlight.size.toLong() && !vm.state.value.working }
        assertTrue("the file is exactly what it was before the edit", source.readBytes().contentEquals(withHighlight))
        assertNotNull(message(R.string.msg_undone_paragraph))
        val redraw = lastEvent<UiEvent.PageChanged>()!!
        assertEquals(0, redraw.pageIndex)
        assertTrue("the page is brought into view", redraw.reveal)
        assertEquals("the renderer reads the file again", opensBefore + 1, synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } })
        assertTrue(vm.state.value.canUndo)
        inspect(source) { s ->
            assertTrue(s.pageTextContent(0).contains("A second paragraph follows"))
            assertEquals(1, s.markups(0).size)
        }

        // second undo: the highlight
        events.clear()
        vm.undo()
        awaitMain("highlight gone from the file") { source.length() == original.size.toLong() && !vm.state.value.working }
        assertTrue("the file is exactly the file that was opened", source.readBytes().contentEquals(original))
        assertNotNull(message(R.string.msg_undone_highlight))
        assertEquals(0, lastEvent<UiEvent.RevealPage>()!!.pageIndex)
        assertFalse(vm.state.value.canUndo)
        assertTrue(vm.markups(0).isEmpty())
        assertFalse(vm.state.value.editsNotInOriginal)

        // The user's file was never rewritten as a whole: edits were appended and undo cut them off.
        assertEquals("only the first reading and writes in place: ${TestDocumentProvider.modes}",
            emptyList<String>(), TestDocumentProvider.modes.filter { it != "r" && it != "rw" })
    }

    @Test
    fun afterAnUndoTheNextEditContinuesFromThere() {
        val source = openThroughProvider("basic.pdf")
        val original = source.readBytes()
        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("first highlight") { source.length() > original.size && !vm.state.value.working }
        vm.undo()
        awaitMain("undone") { source.length() == original.size.toLong() && !vm.state.value.working }
        assertNull("the selection went with the undo", vm.state.value.selection)

        select(0, "second", "blank")
        vm.highlightSelection()
        awaitMain("second highlight") { source.length() > original.size && !vm.state.value.working }
        assertTrue(source.readBytes().copyOf(original.size).contentEquals(original))
        inspect(source) { s ->
            assertEquals("only the highlight that was not undone", 1, s.markups(0).size)
        }
        assertEquals(1, vm.markups(0).size)
        assertTrue(vm.state.value.canUndo)
        assertEquals(emptyList<String>(), TestDocumentProvider.modes.filter { it != "r" && it != "rw" })
    }

    @Test
    fun undoingEverythingInAReadOnlyDocumentLeavesNothingUnsaved() {
        val source = openThroughProvider("basic.pdf", writable = false)
        val original = source.readBytes()
        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("flagged") { vm.state.value.editsNotInOriginal && !vm.state.value.working }
        select(0, "second", "blank")
        vm.highlightSelection()
        awaitMain("second") { vm.markups(0).size == 2 && !vm.state.value.working }

        vm.undo()
        awaitMain("one undone") { vm.markups(0).size == 1 && !vm.state.value.working }
        assertTrue("one edit is still only in the app", vm.state.value.editsNotInOriginal)
        vm.undo()
        awaitMain("all undone") { !vm.state.value.canUndo && !vm.state.value.working }
        awaitMain("nothing is missing from the original any more") { !vm.state.value.editsNotInOriginal }
        assertTrue(source.readBytes().contentEquals(original))
    }

    // --- pages --------------------------------------------------------------------------------------

    private fun shownSizes(): List<String> = (0 until vm.pageCount).map { "%.0fx%.0f".format(vm.pageSize(it)[0], vm.pageSize(it)[1]) }

    private fun pageWords(f: File): List<String> = inspect(f) { s ->
        (0 until s.pageCount).map { i -> Regex("Tree page \\d (\\w+)").find(s.pageTextContent(i))!!.groupValues[1] }
    }

    @Test
    fun deletingAPageUpdatesTheScreenAndTheUsersFileAndUndoBringsItBack() {
        val source = openThroughProvider("page_tree.pdf")
        val original = source.readBytes()
        awaitMain("pages measured") { shownSizes() == listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792") }
        // a highlight on "delta", the fourth page, and a selection that is still open
        select(3, "delta", "delta")
        vm.highlightSelection()
        awaitMain("highlight written") { source.length() > original.size && !vm.state.value.working }
        val beforeDelete = source.readBytes()
        select(4, "echo", "echo")
        assertNotNull(vm.state.value.selection)

        events.clear()
        vm.deletePage(2) // "charlie"
        awaitMain("deleted on screen") { vm.state.value.pageCount == 5 && !vm.state.value.working }
        awaitMain("deleted in the file") { source.length() > beforeDelete.size }
        val state = vm.state.value
        assertEquals(1, state.structureVersion)
        assertEquals("the page that moved up is shown", 2, state.showPage)
        assertNull("a selection made before the pages moved is dropped", state.selection)
        assertEquals(5, vm.pageCount)
        assertEquals(listOf("612x792", "792x612", "400x600", "500x700", "612x792"), shownSizes())
        val told = message(R.string.msg_page_deleted)!!
        assertEquals("the page is named as the reader counts", "3", told.argument)
        assertTrue("undo is offered with the message", told.undoable)
        assertTrue(state.canUndo)
        assertEquals(listOf("alpha", "bravo", "delta", "echo", "foxtrot"), pageWords(source))
        assertTrue(source.readBytes().copyOf(beforeDelete.size).contentEquals(beforeDelete))
        // highlights are looked up again under the new page numbers
        vm.markups(2)
        awaitMain("highlight follows its page") { vm.markups(2).size == 1 }
        assertTrue(vm.markups(3).isEmpty())

        events.clear()
        vm.undo()
        awaitMain("page back on screen") { vm.state.value.pageCount == 6 && !vm.state.value.working }
        awaitMain("page back in the file") { source.length() == beforeDelete.size.toLong() }
        assertTrue(source.readBytes().contentEquals(beforeDelete))
        assertEquals(2, vm.state.value.structureVersion)
        assertEquals(2, vm.state.value.showPage)
        assertEquals("3", message(R.string.msg_undone_page_deleted)!!.argument)
        awaitMain("sizes measured again") { shownSizes() == listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792") }
        assertEquals(listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot"), pageWords(source))
        vm.markups(3)
        awaitMain("highlight back on the fourth page") { vm.markups(3).size == 1 }
        assertEquals(emptyList<String>(), TestDocumentProvider.modes.filter { it != "r" && it != "rw" })
    }

    @Test
    fun pagesCanBeDeletedDownToOneButNotFurther() {
        val source = openThroughProvider("page_tree.pdf")
        for (remaining in 5 downTo 1) {
            vm.deletePage(0)
            awaitMain("$remaining left") { vm.state.value.pageCount == remaining && !vm.state.value.working }
        }
        idle()
        assertEquals(listOf("foxtrot"), pageWords(source))
        assertEquals(listOf("612x792"), shownSizes())

        events.clear()
        val before = source.readBytes()
        vm.deletePage(0)
        awaitMain("explained") { message(R.string.msg_last_page) != null }
        idle()
        assertEquals(1, vm.state.value.pageCount)
        assertTrue(source.readBytes().contentEquals(before))
    }

    @Test
    fun pagesOfAProtectedDocumentCannotBeDeleted() {
        open("encrypted_owner.pdf")
        val before = file.readBytes()
        vm.deletePage(0)
        awaitMain("explained") { message(R.string.msg_protected) != null }
        idle()
        assertEquals(2, vm.state.value.pageCount)
        assertFalse(vm.state.value.canUndo)
        assertTrue(file.readBytes().contentEquals(before))
    }

    @Test
    fun whenRendererAndEngineDisagreeAboutThePagesNoPageIsDeleted() {
        // as with a damaged page list: the screen shows five pages, the engine finds six
        rasterizers.pageLimit = 5
        open("page_tree.pdf")
        assertEquals(5, vm.state.value.pageCount)
        val before = file.readBytes()
        vm.deletePage(1)
        awaitMain("refused") { message(R.string.msg_edit_failed) != null }
        idle()
        assertEquals(5, vm.state.value.pageCount)
        assertTrue(file.readBytes().contentEquals(before))
    }

    // --- feature 1 and 2 ----------------------------------------------------------------------------

    @Test
    fun saveCopyWritesTheDocumentWithItsEditsAndStaysOnTheOriginal() {
        open("basic.pdf")
        select(0, "Sales", "trend")
        vm.highlightSelection()
        awaitMain("saved") { vm.state.value.markupVersion > 0 && !vm.state.value.working }
        idle()

        assertEquals("basic (copy).pdf", vm.suggestedCopyName())
        val target = File(tmp.newFolder(), "elsewhere.pdf")
        target.createNewFile()
        vm.saveCopyTo(Uri.fromFile(target), adopt = false)
        awaitMain("copy saved") { messages().contains(R.string.msg_saved_copy) }
        assertTrue(target.readBytes().contentEquals(file.readBytes()))
        assertEquals("basic.pdf", vm.state.value.title)
        assertEquals(Uri.fromFile(file), vm.currentUri)
        inspect(target) { assertEquals(1, it.markups(0).size) }
    }

    @Test
    fun saveCopyBeforeTheTextEngineIsReadyCopiesTheOriginal() {
        file = fixture("basic.pdf")
        vm.open(Uri.fromFile(file), persist = false)
        awaitMain("pages shown") { vm.state.value.phase == Phase.READY }
        val target = File(tmp.newFolder(), "early.pdf")
        target.createNewFile()
        vm.saveCopyTo(Uri.fromFile(target), adopt = false)
        awaitMain("copy saved") { messages().contains(R.string.msg_saved_copy) }
        assertTrue(target.readBytes().contentEquals(file.readBytes()))
    }

    @Test
    fun shareProducesACopyNamedLikeTheDocument() {
        open("basic.pdf")
        vm.share()
        awaitMain("share event") { lastEvent<UiEvent.Share>() != null }
        val shared = lastEvent<UiEvent.Share>()!!.file
        assertEquals("basic.pdf", shared.name)
        assertEquals("shared", shared.parentFile!!.name)
        assertTrue(shared.readBytes().contentEquals(file.readBytes()))
    }

    // --- adding a PDF -------------------------------------------------------------------------------

    private fun counted(text: Int): UiEvent.Counted? = events.filterIsInstance<UiEvent.Counted>().lastOrNull { it.text == text }

    /** A file in the working directory of the open document, if it is there. */
    private fun workFile(name: String): File? =
        File(app.cacheDir, "documents").listFiles()?.firstNotNullOfOrNull { dir -> File(dir, name).takeIf { it.exists() } }

    private fun String.isIn(f: File): Boolean = String(f.readBytes(), Charsets.ISO_8859_1).contains(this)

    @Test
    fun aPdfIsAddedBehindAPageAndUndoTakesItOutAgain() {
        val source = openThroughProvider("page_tree.pdf")
        val original = source.readBytes()
        val sizes = listOf("612x792", "792x612", "400x600", "400x600", "500x700", "612x792")
        awaitMain("pages measured") { shownSizes() == sizes }
        select(4, "echo", "echo")
        assertNotNull(vm.state.value.selection)

        vm.addPdfAfter(1, Uri.fromFile(fixture("basic.pdf")))
        awaitMain("added on screen") { vm.state.value.pageCount == 8 && !vm.state.value.working }
        awaitMain("added in the file") { source.length() > original.size }
        val state = vm.state.value
        assertEquals(1, state.structureVersion)
        assertEquals("the first of the new pages is shown", 2, state.showPage)
        assertNull("a selection made before the pages moved is dropped", state.selection)
        assertTrue(state.canUndo)
        val told = counted(R.plurals.msg_pages_added)!!
        assertEquals(2, told.quantity)
        assertEquals("the page is named as the reader counts", "2", told.argument)
        assertTrue("undo is offered with the message", told.undoable)
        assertEquals("Added 2 pages after page 2", app.resources.getQuantityString(told.text, told.quantity, told.quantity, told.argument))
        assertEquals("Added 1 page after page 7", app.resources.getQuantityString(R.plurals.msg_pages_added, 1, 1, "7"))
        // the new pages have their own shape right away, and the ones behind them kept theirs
        assertEquals(listOf("612x792", "792x612", "612x792", "612x792", "400x600", "400x600", "500x700", "612x792"), shownSizes())
        assertTrue("the user's file only had the pages appended", source.readBytes().copyOf(original.size).contentEquals(original))
        inspect(source) { s ->
            assertEquals(8, s.pageCount)
            assertTrue(s.pageTextContent(1).contains("Tree page 2 bravo"))
            assertTrue(s.pageTextContent(2).contains("Quarterly Report"))
            assertTrue(s.pageTextContent(3).contains("The second page has a single line of text."))
            assertTrue(s.pageTextContent(4).contains("Tree page 3 charlie"))
            assertTrue(s.pageTextContent(7).contains("Tree page 6 foxtrot"))
        }
        assertNull("the file that was fetched is removed again", workFile("incoming.pdf"))

        events.clear()
        vm.undo()
        awaitMain("pages gone from the screen") { vm.state.value.pageCount == 6 && !vm.state.value.working }
        awaitMain("pages gone from the file") { source.length() == original.size.toLong() }
        assertTrue(source.readBytes().contentEquals(original))
        assertNotNull(message(R.string.msg_undone_pages_added))
        assertEquals("the page they had been put behind is shown", 1, vm.state.value.showPage)
        assertEquals(sizes, shownSizes())
        assertFalse(vm.state.value.canUndo)
    }

    @Test
    fun whatAnAddedPdfHoldsThatCannotBeShownIsNamedOnce() {
        open("basic.pdf")
        // a selection goes through the engine after the check made on opening, so that is over now
        select(0, "Sales", "trend")
        vm.clearSelection()
        idle()
        assertFalse(messages().contains(R.string.msg_annotations_not_shown))

        vm.addPdfAfter(0, Uri.fromFile(fixture("form_stamp.pdf")))
        awaitMain("added") { counted(R.plurals.msg_pages_added) != null && !vm.state.value.working }
        assertEquals("filled-in form fields, notes and stamps", message(R.string.msg_annotations_not_shown)!!.argument)

        events.clear()
        vm.addPdfAfter(0, Uri.fromFile(fixture("form_stamp.pdf")))
        awaitMain("added again") { counted(R.plurals.msg_pages_added) != null && !vm.state.value.working }
        assertFalse("not said a second time", messages().contains(R.string.msg_annotations_not_shown))
    }

    @Test
    fun aFileThatCannotBeAddedIsExplainedAndNothingChanges() {
        val source = openThroughProvider("basic.pdf")
        val original = source.readBytes()
        val cases = listOf(
            "not a PDF" to (Uri.fromFile(File(tmp.newFolder(), "notes.pdf").apply { writeText("not a pdf") }) to R.string.msg_add_pdf_unreadable),
            "gone" to (Uri.fromFile(File(tmp.newFolder(), "missing.pdf")) to R.string.msg_add_pdf_unreadable),
            "empty" to (Uri.fromFile(File(tmp.newFolder(), "empty.pdf").apply { createNewFile() }) to R.string.msg_add_pdf_unreadable),
            "locked with a password" to (Uri.fromFile(fixture("encrypted_user.pdf")) to R.string.msg_add_pdf_protected),
            "restricted by its author" to (Uri.fromFile(fixture("encrypted_owner.pdf")) to R.string.msg_add_pdf_protected),
        )
        for ((what, case) in cases) {
            val (uri, expected) = case
            events.clear()
            vm.addPdfAfter(0, uri)
            awaitMain("explained: $what") { message(expected) != null && !vm.state.value.working }
            assertTrue(what, message(expected)!!.long)
            assertNull(what, counted(R.plurals.msg_pages_added))
            assertEquals(what, 2, vm.state.value.pageCount)
            assertEquals(what, 0, vm.state.value.structureVersion)
            assertFalse(what, vm.state.value.canUndo)
            assertTrue(what, source.readBytes().contentEquals(original))
            assertNull("$what: the file that was fetched is removed again", workFile("incoming.pdf"))
        }
        // and the document can still be added to
        vm.addPdfAfter(1, Uri.fromFile(fixture("columns.pdf")))
        awaitMain("added") { vm.state.value.pageCount == 3 && !vm.state.value.working }
    }

    @Test
    fun nothingCanBeAddedToAProtectedDocument() {
        open("encrypted_owner.pdf")
        val before = file.readBytes()
        vm.addPdfAfter(0, Uri.fromFile(fixture("basic.pdf")))
        awaitMain("explained") { message(R.string.msg_protected) != null && !vm.state.value.working }
        assertEquals(2, vm.state.value.pageCount)
        assertFalse(vm.state.value.canUndo)
        assertTrue(file.readBytes().contentEquals(before))
    }

    @Test
    fun whenRendererAndEngineDisagreeAboutThePagesNothingIsAdded() {
        rasterizers.pageLimit = 5
        open("page_tree.pdf")
        val before = file.readBytes()
        vm.addPdfAfter(1, Uri.fromFile(fixture("basic.pdf")))
        awaitMain("refused") { message(R.string.msg_edit_failed) != null && !vm.state.value.working }
        assertEquals(5, vm.state.value.pageCount)
        assertTrue(file.readBytes().contentEquals(before))
    }

    @Test
    fun whatWasChosenWhileTheDocumentWasStillComingBackIsDealtWithOnceItIsThere() {
        // Android may restart the app while one of the system's file screens is showing. The
        // document is then opened again, and what was chosen is handed over right behind it.
        file = fixture("page_tree.pdf")
        vm.open(Uri.fromFile(file), persist = false)
        vm.addPdfAfter(5, Uri.fromFile(fixture("basic.pdf")))
        awaitMain("added once the document is there") { vm.state.value.pageCount == 8 && !vm.state.value.working }
        inspect(file) { assertTrue(it.pageTextContent(7).contains("The second page has a single line of text.")) }

        // the same for the place a copy is to be saved to
        events.clear()
        file = fixture("basic.pdf")
        vm.open(Uri.fromFile(file), persist = false)
        val target = File(tmp.newFolder(), "later.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(target), adopt = false, pages = 1..1)
        awaitMain("copy saved") { messages().contains(R.string.msg_saved_copy) && !vm.state.value.working }
        inspect(target) { s ->
            assertEquals(1, s.pageCount)
            assertTrue(s.pageTextContent(0).contains("The second page has a single line of text."))
        }
    }

    // --- some of the pages, and copies that hold nothing that was taken out -----------------------------

    @Test
    fun aCopyOfSomePagesHoldsThosePagesAndNothingOfTheOthers() {
        open("extras.pdf")
        val original = file.readBytes()
        assertEquals("extras (copy).pdf", vm.suggestedCopyName())
        assertEquals("extras (page 2).pdf", vm.suggestedCopyName(1..1))
        assertEquals("extras (pages 1-2).pdf", vm.suggestedCopyName(0..1))

        val target = File(tmp.newFolder(), "part.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(target), adopt = false, pages = 1..1)
        awaitMain("copy saved") { messages().contains(R.string.msg_saved_copy) && !vm.state.value.working }
        inspect(target) { s ->
            assertEquals(1, s.pageCount)
            assertTrue(s.pageTextContent(0).contains("Extras page 2 birch"))
        }
        assertTrue("BIRCHPIXELS!".isIn(target))
        for (word in listOf("amber", "AMBER", "cedar", "CEDAR", "walnut")) assertFalse(word, word.isIn(target))

        // the document itself is as it was
        assertEquals(3, vm.state.value.pageCount)
        assertEquals(0, vm.state.value.structureVersion)
        assertFalse(vm.state.value.canUndo)
        assertTrue(file.readBytes().contentEquals(original))
        assertNull(workFile("copy.pdf"))
    }

    @Test
    fun afterSomethingWasTakenOutACopyDoesNotHoldItButTheDocumentsOwnFileStillDoes() {
        val source = openThroughProvider("extras.pdf")
        val original = source.readBytes()
        vm.deletePage(0)
        awaitMain("deleted") { vm.state.value.pageCount == 2 && !vm.state.value.working }
        awaitMain("written back") { source.length() > original.size }
        assertTrue("the deletion was appended to the user's file, which still holds the page", "Extras page 1 amber".isIn(source))

        val copy = File(tmp.newFolder(), "copy.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(copy), adopt = false)
        awaitMain("copy saved") { messages().contains(R.string.msg_saved_copy) && !vm.state.value.working }
        inspect(copy) { s ->
            assertEquals(2, s.pageCount)
            assertTrue(s.pageTextContent(0).contains("Extras page 2 birch"))
        }
        for (word in listOf("amber", "AMBER")) assertFalse(word, word.isIn(copy))
        assertTrue("CEDARPIXELS!".isIn(copy))

        vm.share()
        awaitMain("share event") { lastEvent<UiEvent.Share>() != null }
        val shared = lastEvent<UiEvent.Share>()!!.file
        assertEquals("extras.pdf", shared.name)
        for (word in listOf("amber", "AMBER")) assertFalse(word, word.isIn(shared))
        inspect(shared) { assertEquals(2, it.pageCount) }

        // Making copies changed nothing: Undo still brings the page back, and with nothing taken
        // out any more, what is handed on is the file itself again.
        vm.undo()
        awaitMain("page back") { vm.state.value.pageCount == 3 && !vm.state.value.working }
        awaitMain("file as it was") { source.length() == original.size.toLong() }
        assertTrue(source.readBytes().contentEquals(original))
        events.clear()
        vm.share()
        awaitMain("share event") { lastEvent<UiEvent.Share>() != null }
        assertTrue(lastEvent<UiEvent.Share>()!!.file.readBytes().contentEquals(original))
    }

    @Test
    fun saveAsKeepsTheFileAsItIsSoThatEditingAndUndoCanGoOnInIt() {
        val source = openThroughProvider("extras.pdf", writable = false)
        val original = source.readBytes()
        vm.deletePage(0)
        awaitMain("deleted") { vm.state.value.pageCount == 2 && !vm.state.value.working }
        awaitMain("flagged") { vm.state.value.editsNotInOriginal }

        val target = File(tmp.newFolder(), "Mine.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(target), adopt = true)
        awaitMain("saved as") { !vm.state.value.editsNotInOriginal && !vm.state.value.working }
        // the new file is the document's own file: what was opened, with the deletion appended
        val saved = target.readBytes()
        assertTrue(saved.size > original.size && saved.copyOf(original.size).contentEquals(original))
        assertTrue("Extras page 1 amber".isIn(target))

        vm.undo()
        awaitMain("undone in the new file") { !vm.state.value.canUndo && !vm.state.value.working && target.length() == original.size.toLong() }
        assertTrue(target.readBytes().contentEquals(original))
    }

    @Test
    fun sharingSomePagesNamesTheFileAfterThem() {
        open("page_tree.pdf")
        vm.share(1..2)
        awaitMain("share event") { lastEvent<UiEvent.Share>() != null && !vm.state.value.working }
        val shared = lastEvent<UiEvent.Share>()!!.file
        assertEquals("page_tree (pages 2-3).pdf", shared.name)
        assertEquals(listOf("bravo", "charlie"), pageWords(shared))

        events.clear()
        vm.share(5..5)
        awaitMain("share event") { lastEvent<UiEvent.Share>() != null && !vm.state.value.working }
        val single = lastEvent<UiEvent.Share>()!!.file
        assertEquals("page_tree (page 6).pdf", single.name)
        assertEquals(listOf("foxtrot"), pageWords(single))
        assertFalse("what was shared before is not kept around", shared.exists())
        assertEquals(6, vm.state.value.pageCount)
    }

    @Test
    fun whenSomePagesCannotBeTakenOutTheReasonIsGiven() {
        // a protected document is only ever handed on whole
        open("encrypted_owner.pdf")
        vm.share(0..0)
        awaitMain("explained") { message(R.string.msg_range_protected) != null && !vm.state.value.working }
        assertNull(lastEvent<UiEvent.Share>())
        events.clear()
        val target = File(tmp.newFolder(), "part.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(target), adopt = false, pages = 1..1)
        awaitMain("explained") { message(R.string.msg_range_protected) != null && !vm.state.value.working }
        assertFalse(messages().contains(R.string.msg_saved_copy))
        assertEquals("nothing was written", 0L, target.length())
        vm.share()
        awaitMain("whole") { lastEvent<UiEvent.Share>() != null && !vm.state.value.working }
        assertTrue(lastEvent<UiEvent.Share>()!!.file.readBytes().contentEquals(file.readBytes()))

        // pages the document does not have
        open("basic.pdf")
        events.clear()
        vm.share(1..4)
        awaitMain("explained") { message(R.string.msg_stale) != null && !vm.state.value.working }
        assertNull(lastEvent<UiEvent.Share>())

        // the screen and the engine do not agree on what the pages are
        rasterizers.pageLimit = 5
        open("page_tree.pdf")
        events.clear()
        vm.share(0..1)
        awaitMain("explained") { message(R.string.msg_range_unavailable) != null && !vm.state.value.working }
        assertNull(lastEvent<UiEvent.Share>())
        vm.share()
        awaitMain("whole") { lastEvent<UiEvent.Share>() != null && !vm.state.value.working }
        assertTrue(lastEvent<UiEvent.Share>()!!.file.readBytes().contentEquals(file.readBytes()))
    }
}
