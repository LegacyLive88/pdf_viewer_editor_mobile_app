package io.github.legacylive88.simplepdfs

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.platform.graphics.HardwareRendererCompat
import androidx.test.uiautomator.UiDevice
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.CopiedPage
import io.github.legacylive88.simplepdfs.pdfcore.MarkupKind
import io.github.legacylive88.simplepdfs.pdfcore.PageChange
import io.github.legacylive88.simplepdfs.pdfcore.PagePair
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.PdfPoint
import io.github.legacylive88.simplepdfs.pdfcore.PdfSession
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.SaveCheck
import io.github.legacylive88.simplepdfs.render.AnnotationProbe
import io.github.legacylive88.simplepdfs.render.PlatformRasterizer
import io.github.legacylive88.simplepdfs.render.RendererFactory
import io.github.legacylive88.simplepdfs.view.PdfPagesView
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * The features exercised on a real Android runtime: real platform PDF rendering, real touch
 * events, the real file being written.
 *
 * Each test copies a fixture into the app's storage, opens it through an "Open with" intent and
 * then works the UI. What ended up in the file is checked by reading it back with a fresh
 * engine instance. Screenshots of the key moments are written to
 * `files/device-test-screens/` so a person can look at them (see docs/TESTING.md).
 */
@RunWith(AndroidJUnit4::class)
class ViewerDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val dir = File(context.filesDir, "device-test")
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var file: File

    @Before
    fun setUp() {
        // Slimmed-down test images (ATD) switch UI drawing off; the tests look at pixels.
        HardwareRendererCompat.setDrawingEnabled(true)
        // A slow emulator may be showing a system dialog ("System isn't responding"). It would
        // sit on top of the app and keep its window from ever getting the focus.
        shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        scenario?.close()
    }

    // --- helpers ----------------------------------------------------------------------------------

    /**
     * Runs a shell command and waits for it. Its output has to be read to the end before the
     * pipe is closed: Android 7 kills the test run when a command cannot write its output.
     */
    private fun shell(command: String): String {
        val pipe = instrumentation.uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe).use { String(it.readBytes()) }
    }

    private fun launch(fixture: String) {
        File(dir, "docs").mkdirs()
        file = File(File(dir, "docs"), fixture)
        instrumentation.context.assets.open("fixtures/$fixture").use { input ->
            FileOutputStream(file).use { input.copyTo(it) }
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setClass(context, MainActivity::class.java)
            .setDataAndType(Uri.fromFile(file), "application/pdf")
        scenario = ActivityScenario.launch(intent)
        waitFor("document and text engine ready", 240_000) { val s = state(); s.phase == Phase.READY && s.textReady }
        // the first page has been drawn once its bitmap arrived; give the renderer a moment
        waitForIdleEngine()
        SystemClock.sleep(1500)
    }

    private fun <T> onActivity(block: (MainActivity) -> T): T {
        var result: T? = null
        scenario!!.onActivity { result = block(it) }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun viewModel(activity: MainActivity) = ViewModelProvider(activity)[DocumentViewModel::class.java]

    private fun state(): UiState = onActivity { viewModel(it).state.value }

    private fun waitFor(what: String, timeoutMs: Long = 120_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (condition()) return
            SystemClock.sleep(150)
        }
        throw AssertionError("Timed out waiting for: $what (state: ${state()})")
    }

    private fun waitForIdleEngine() = waitFor("engine idle") { val s = state(); !s.working && !s.textBusy }

    /** A fresh look at what is in the file on disk right now (or in another file the app wrote). */
    private fun <T> readFile(source: File = file, block: (PdfSession) -> T): T {
        val copy = File(dir, "check-${System.nanoTime()}.pdf")
        source.copyTo(copy, overwrite = true)
        val session = PdfSession.open(context, copy, File(dir, "check-work-${System.nanoTime()}"))
        try {
            return block(session)
        } finally {
            session.close()
            copy.delete()
        }
    }

    /** Centre of the first box of the first hit for [text] on a page, in page coordinates. */
    private fun locate(page: Int, text: String, occurrence: Int = 0): FloatArray = readFile { s ->
        val hits = s.findText(page, text, ignoreCase = false)
        assertTrue("'$text' #$occurrence not found on page $page", hits.size > occurrence)
        val q: Quad = hits[occurrence].quads[0]
        floatArrayOf((q.left + q.right) / 2f, (q.top + q.bottom) / 2f)
    }

    private fun pagesView(activity: MainActivity): PdfPagesView = activity.findViewById(R.id.pages)

    /** Screen position (within the page view) of a point on a page. */
    private fun toView(page: Int, point: FloatArray): FloatArray =
        onActivity { pagesView(it).pageToScreen(page, point[0], point[1]) }

    /** Sends touch events with exact timestamps straight to the page view. */
    private fun touch(view: PdfPagesView, x: Float, y: Float, vararg timesAndActions: Pair<Long, Int>) {
        val down = timesAndActions[0].first
        for ((time, action) in timesAndActions) {
            val e = MotionEvent.obtain(down, time, action, x, y, 0)
            view.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    private fun tap(page: Int, point: FloatArray) {
        val p = toView(page, point)
        onActivity {
            val t = SystemClock.uptimeMillis()
            touch(pagesView(it), p[0], p[1], t to MotionEvent.ACTION_DOWN, t + 40 to MotionEvent.ACTION_UP)
        }
        // a single tap is only confirmed once the double-tap window has passed
        SystemClock.sleep(450)
        instrumentation.waitForIdleSync()
    }

    private fun doubleTap(page: Int, point: FloatArray) {
        val p = toView(page, point)
        onActivity {
            val v = pagesView(it)
            val t = SystemClock.uptimeMillis()
            touch(v, p[0], p[1], t to MotionEvent.ACTION_DOWN, t + 40 to MotionEvent.ACTION_UP)
            touch(v, p[0], p[1], t + 140 to MotionEvent.ACTION_DOWN, t + 180 to MotionEvent.ACTION_UP)
        }
        instrumentation.waitForIdleSync()
    }

    /**
     * Two fingers on the pages, moving apart or towards each other along a horizontal line
     * through [centre] (a position in the page view). The touches are handed to the system, so
     * they reach the app the way real ones do.
     */
    private fun pinch(centre: FloatArray, fromSpan: Float, toSpan: Float, steps: Int = 30) {
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val x = origin[0] + centre[0]
        val y = origin[1] + centre[1]
        val fingers = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun at(span: Float) = Array(2) { i ->
            MotionEvent.PointerCoords().apply { this.x = x + (i - 0.5f) * span; this.y = y; pressure = 1f; size = 1f }
        }
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, count: Int, span: Float) {
            val e = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action, count, fingers, at(span),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
            )
            assertTrue("the system accepts the touch", instrumentation.uiAutomation.injectInputEvent(e, true))
            e.recycle()
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, 1, fromSpan)
        send(MotionEvent.ACTION_POINTER_DOWN or second, 2, fromSpan)
        for (i in 1..steps) {
            send(MotionEvent.ACTION_MOVE, 2, fromSpan + (toSpan - fromSpan) * i / steps)
            SystemClock.sleep(10)
        }
        send(MotionEvent.ACTION_POINTER_UP or second, 2, toSpan)
        send(MotionEvent.ACTION_UP, 1, toSpan)
        instrumentation.waitForIdleSync()
    }

    private fun zoom(): Float = onActivity { pagesView(it).zoom }

    /** Puts another fixture next to the open document, as a file the reader might pick. */
    private fun other(fixture: String): File {
        val target = File(File(dir, "docs").apply { mkdirs() }, "other-$fixture")
        instrumentation.context.assets.open("fixtures/$fixture").use { input ->
            FileOutputStream(target).use { input.copyTo(it) }
        }
        return target
    }

    private fun bytesAsText(f: File) = String(f.readBytes(), Charsets.ISO_8859_1)

    /**
     * Whether this device has a screen for choosing a file ([Intent.ACTION_OPEN_DOCUMENT]) or
     * a place to save one ([Intent.ACTION_CREATE_DOCUMENT]). Phones do. The slimmed-down
     * system images made for automated tests come without, and there the app has to say so
     * instead of doing nothing. The question is put to the system through the shell, because
     * an app is not told about other apps it has no business with.
     */
    private fun deviceHasFileScreenFor(action: String): Boolean {
        val answer = shell("cmd package resolve-activity --brief -a $action -c android.intent.category.OPENABLE -t application/pdf")
        return !answer.contains("No activity found")
    }

    /**
     * Some buttons lead to a screen of the system: the file picker, the share sheet. Those
     * screens are the system's to get right, and they look different on every Android version.
     * This waits until one has come in front of the app, lets [whileItShows] look at what the
     * app keeps in mind meanwhile, and leaves the screen with Back, as a reader who changed
     * their mind would.
     */
    private fun leaveSystemScreen(whileItShows: () -> Unit = {}) {
        val running = scenario!!
        waitFor("a system screen in front of the app", 60_000) { running.state != Lifecycle.State.RESUMED }
        whileItShows()
        val device = UiDevice.getInstance(instrumentation)
        for (attempt in 1..5) {
            if (running.state == Lifecycle.State.RESUMED) break
            device.pressBack()
            val end = SystemClock.uptimeMillis() + 6_000
            while (SystemClock.uptimeMillis() < end && running.state != Lifecycle.State.RESUMED) SystemClock.sleep(100)
        }
        assertEquals("back in the app", Lifecycle.State.RESUMED, running.state)
        instrumentation.waitForIdleSync()
    }

    /** Opens the menu behind the three dots in the title bar and chooses an entry. */
    private fun chooseFromMenu(entry: Int) {
        onView(withContentDescription(androidx.appcompat.R.string.abc_action_menu_overflow_description)).perform(click())
        // the menu is a window of its own, which may take a moment to appear
        onView(withText(entry)).inRoot(isPlatformPopup()).perform(click())
    }

    /** Waits until a text is on the screen (messages slide in and stay for a few seconds). */
    private fun waitForText(text: String, timeoutMs: Long = 10_000) = waitFor("'$text' on the screen", timeoutMs) {
        try {
            onView(withText(text)).check(matches(isDisplayed())); true
        } catch (_: Throwable) {
            false
        }
    }

    private fun waitForEditor() = waitFor("editor shown") {
        try {
            onView(withId(R.id.editText)).inRoot(isDialog()).check(matches(isDisplayed())); true
        } catch (_: Throwable) {
            false
        }
    }

    private fun subtitleShows(text: String) =
        onView(allOf(withText(text), isDescendantOfA(withId(R.id.toolbar)))).check(matches(isDisplayed()))

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(700)
        val bitmap: Bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        val out = File(File(context.filesDir, "device-test-screens").apply { mkdirs() }, "$name.png")
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** Average colour of a small square of the screen around a page position. */
    private fun colourAt(page: Int, point: FloatArray): Int {
        val p = toView(page, point)
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        val x = (origin[0] + p[0]).toInt().coerceIn(2, bitmap.width - 3)
        val y = (origin[1] + p[1]).toInt().coerceIn(2, bitmap.height - 3)
        var r = 0; var g = 0; var b = 0; var n = 0
        for (dx in -2..2) for (dy in -2..2) {
            val c = bitmap.getPixel(x + dx, y + dy)
            r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
        }
        bitmap.recycle()
        return ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
    }

    /**
     * The darkest of several samples taken along a word, left and right of [point]. One sample
     * alone can fall between two letters.
     */
    private fun darkestAlong(page: Int, point: FloatArray): Int {
        var darkest = 0xFFFFFF
        for (dx in -12..12 step 3) {
            val c = colourAt(page, floatArrayOf(point[0] + dx, point[1]))
            if ((c and 0xFF) < (darkest and 0xFF)) darkest = c
        }
        return darkest
    }

    /**
     * True for the yellow of a highlight, whether the sampled spot is bare paper under the
     * highlight (bright yellow) or partly covered by a letter (dark yellow): in both cases
     * blue is well below red and green, which is never true of black ink on white paper.
     */
    private fun isHighlightTint(colour: Int): Boolean {
        val r = (colour shr 16) and 0xFF
        val g = (colour shr 8) and 0xFF
        val b = colour and 0xFF
        return r - b > 50 && g - b > 50
    }

    // --- tests ------------------------------------------------------------------------------------

    @Test
    fun opensADocumentAndDrawsItsPages() {
        launch("basic.pdf")
        val s = state()
        assertEquals("basic.pdf", s.title)
        assertEquals(2, s.pageCount)
        onView(withId(R.id.pages)).check(matches(isDisplayed()))
        onView(allOf(withText("basic.pdf"), isDescendantOfA(withId(R.id.toolbar)))).check(matches(isDisplayed()))
        onView(allOf(withText("Page 1 of 2"), isDescendantOfA(withId(R.id.toolbar)))).check(matches(isDisplayed()))

        // The platform renderer really drew the page: white paper, black ink on the title.
        val paper = colourAt(0, floatArrayOf(300f, 400f))
        assertTrue("page background should be white, was ${Integer.toHexString(paper)}",
            (paper shr 16) > 0xF0 && ((paper shr 8) and 0xFF) > 0xF0 && (paper and 0xFF) > 0xF0)
        val darkest = darkestAlong(0, locate(0, "Quarterly"))
        assertTrue("there should be ink on the title, darkest was ${Integer.toHexString(darkest)}", (darkest and 0xFF) < 0x90)
        screenshot("01-opened")
    }

    @Test
    fun feature3_toolsCanBeHiddenAndShownAgain() {
        launch("basic.pdf")
        onView(withId(R.id.toolBar)).check(matches(isDisplayed()))
        onView(withId(R.id.toolHide)).perform(click())
        waitFor("tools hidden") { !state().toolsVisible }
        onView(withId(R.id.topBar)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(withId(R.id.bottomArea)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(withId(R.id.showTools)).check(matches(isDisplayed()))
        screenshot("03-tools-hidden")

        onView(withId(R.id.showTools)).perform(click())
        waitFor("tools shown") { state().toolsVisible }
        onView(withId(R.id.toolBar)).check(matches(isDisplayed()))
        onView(withId(R.id.showTools)).check(matches(withEffectiveVisibility(Visibility.GONE)))
    }

    @Test
    fun feature4_pinchingWithTwoFingersZoomsInAndOut() {
        launch("basic.pdf")
        assertEquals(1f, zoom(), 0.001f)
        // Earlier versions had buttons for this. Two fingers do it, as everywhere else.
        onView(withContentDescription(containsString("oom"))).check(doesNotExist())

        // Android only takes two fingers for a pinch when they are a good way apart (27 mm).
        val metrics = context.resources.displayMetrics
        val width = onActivity { pagesView(it).width }.toFloat()
        val near = 30f / 25.4f * metrics.xdpi
        val far = 0.76f * width
        assertTrue("the screen is wide enough for the gesture ($near to $far)", far > near * 1.3f)

        // Fingers apart, around a word: the page grows and the word stays between the fingers.
        val word = locate(0, "grew")
        val spot = toView(0, word)
        var gestures = 0
        while (zoom() < 1.8f && gestures < 6) {
            val before = zoom()
            pinch(toView(0, word), near, far)
            gestures++
            assertTrue("moving the fingers apart magnifies (from $before to ${zoom()})", zoom() > before * 1.1f)
        }
        assertTrue("zoomed in to ${zoom()} with $gestures gestures", zoom() >= 1.8f)
        val now = toView(0, word)
        assertEquals("the word is still under the fingers (across)", spot[0], now[0], width * 0.04f)
        assertEquals("the word is still under the fingers (down)", spot[1], now[1], width * 0.04f)
        SystemClock.sleep(2500) // let the sharp patch render
        screenshot("04-pinched-in")
        val ink = darkestAlong(0, word)
        assertTrue("the word is drawn where it should be, darkest was ${Integer.toHexString(ink)}", (ink and 0xFF) < 0x90)

        // Text is still where the engine says it is: taps select the words that are tapped.
        onView(withId(R.id.toolSelect)).perform(click())
        tap(0, locate(0, "Sales"))
        waitFor("first point taken") { state().selectMode == SelectMode.SECOND_POINT }
        tap(0, word)
        waitFor("selection made") { state().selection != null }
        assertEquals("Sales grew", state().selection!!.text)
        onView(withId(R.id.selDone)).perform(click())

        // Fingers together: smaller again, down to less than the full width, but not endlessly.
        gestures = 0
        while (zoom() > 0.8f && gestures < 8) {
            val before = zoom()
            pinch(floatArrayOf(width / 2f, spot[1]), far, near)
            gestures++
            assertTrue("moving the fingers together makes it smaller (from $before to ${zoom()})", zoom() < before * 0.95f)
        }
        assertTrue("zoomed out to ${zoom()} with $gestures gestures", zoom() <= 0.8f)
        repeat(3) { pinch(floatArrayOf(width / 2f, spot[1]), far, near) }
        assertEquals("half the width is the smallest", PdfPagesView.MIN_ZOOM, zoom(), 0.001f)
        screenshot("04-pinched-out")
    }

    @Test
    fun feature5_selectThenHighlightAndRemoveHighlightAreSavedInTheFile() {
        launch("basic.pdf")
        val original = file.readBytes()

        // Select button, tap, tap.
        onView(withId(R.id.toolSelect)).perform(click())
        waitFor("select mode") { state().selectMode == SelectMode.FIRST_POINT }
        onView(withText(R.string.hint_select_first)).check(matches(isDisplayed()))
        tap(0, locate(0, "Sales"))
        waitFor("first point taken") { state().selectMode == SelectMode.SECOND_POINT }
        onView(withText(R.string.hint_select_second)).check(matches(isDisplayed()))
        screenshot("05-first-tap")
        tap(0, locate(0, "trend"))
        waitFor("selection made") { state().selection != null }

        val s = state()
        assertEquals("after the second tap the select button is no longer active", SelectMode.OFF, s.selectMode)
        assertEquals("Sales grew steadily in every region, and the team expects the trend", s.selection!!.text)
        onView(withId(R.id.selectionBar)).check(matches(isDisplayed()))
        screenshot("05-selected")

        // Copy puts the text on the clipboard.
        onView(withId(R.id.selCopy)).perform(click())
        instrumentation.waitForIdleSync()
        val clip = onActivity {
            val cm = it.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.primaryClip?.getItemAt(0)?.text?.toString()
        }
        assertEquals("Sales grew steadily in every region, and the team expects the trend", clip)

        // Highlight: shown on screen and written into the very file that was opened.
        val probe = locate(0, "grew")
        val before = colourAt(0, floatArrayOf(probe[0], probe[1] - 5.5f))
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("highlight saved") { val st = state(); !st.working && st.selection == null && st.markupVersion > 0 }
        SystemClock.sleep(800)
        val after = colourAt(0, floatArrayOf(probe[0], probe[1] - 5.5f))
        assertTrue("highlight should tint the page (before ${Integer.toHexString(before)}, after ${Integer.toHexString(after)})",
            isHighlightTint(after) && !isHighlightTint(before))
        screenshot("05-highlighted")

        val saved = file.readBytes()
        assertTrue("the file grew", saved.size > original.size)
        assertTrue("the original bytes were not rewritten", saved.copyOfRange(0, original.size).contentEquals(original))
        readFile { session ->
            val marks = session.markups(0).filter { it.kind == MarkupKind.HIGHLIGHT }
            assertEquals(1, marks.size)
            assertEquals(2, marks[0].quads.size)
        }

        // Remove the highlight from part of it: select two words in the middle.
        onView(withId(R.id.toolSelect)).perform(click())
        tap(0, locate(0, "steadily"))
        waitFor("first point taken") { state().selectMode == SelectMode.SECOND_POINT }
        tap(0, locate(0, "every"))
        waitFor("selection made") { state().selection != null }
        assertEquals("steadily in every", state().selection!!.text)
        val version = state().markupVersion
        onView(withId(R.id.selRemoveHighlight)).perform(click())
        waitFor("highlight trimmed") { val st = state(); !st.working && st.markupVersion > version }
        screenshot("05-highlight-trimmed")
        readFile { session ->
            val marks = session.markups(0).filter { it.kind == MarkupKind.HIGHLIGHT }
            assertEquals("still one highlight", 1, marks.size)
            assertEquals("now in three pieces: before, after, and the next line", 3, marks[0].quads.size)
        }
    }

    @Test
    fun feature6_doubleTapOpensTheParagraphEditorAndSavingRewritesTheFile() {
        launch("basic.pdf")
        val original = file.readBytes()
        doubleTap(0, locate(0, "follows"))
        waitForEditor()
        onView(withId(R.id.editText)).inRoot(isDialog())
            .check(matches(withText(containsString("A second paragraph follows after a blank line."))))
        onView(withId(R.id.editNote)).inRoot(isDialog()).check(matches(withText(containsString("Liberation Sans"))))
        screenshot("06-editor")

        val newText = "This paragraph was edited on the device and saved straight into the PDF."
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText(newText), closeSoftKeyboard())
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        waitFor("edit saved") {
            !state().working && file.length() > original.size
        }
        SystemClock.sleep(2500) // page is re-rendered from the new file
        screenshot("06-edited")

        val saved = file.readBytes()
        assertTrue("the original bytes were not rewritten", saved.copyOfRange(0, original.size).contentEquals(original))
        readFile { session ->
            val text = session.pageTextContent(0)
            assertTrue(text, text.contains(newText))
            assertFalse(text, text.contains("A second paragraph follows"))
            assertTrue(text, text.contains("The first paragraph of this document"))
            assertTrue(text, text.contains("Publish the roadmap"))
        }
        // The old words are gone from the screen as well: where "forecasting." stood is paper now.
        // (The new text is shorter and ends earlier on the second line.)
    }

    @Test
    fun aDocumentOpenedThroughAContentUriIsEditedInPlaceThroughItsProvider() {
        // How documents really arrive: as content:// addresses from the file picker or from
        // another app, not as file paths. The app's own FileProvider plays the other app here.
        val shared = File(context.cacheDir, "shared").apply { mkdirs() }
        file = File(shared, "from-another-app.pdf")
        instrumentation.context.assets.open("fixtures/basic.pdf").use { input ->
            FileOutputStream(file).use { input.copyTo(it) }
        }
        val original = file.readBytes()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW).setClass(context, MainActivity::class.java)
            .setDataAndType(uri, "application/pdf")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        scenario = ActivityScenario.launch(intent)
        waitFor("document and text engine ready", 240_000) { val s = state(); s.phase == Phase.READY && s.textReady }
        waitForIdleEngine()
        SystemClock.sleep(1500)
        assertEquals("the name is the one the provider reports", "from-another-app.pdf", state().title)
        assertFalse("the place can be written to, so edits go into the file itself", state().editsNotInOriginal)

        doubleTap(0, locate(0, "follows"))
        waitForEditor()
        val newText = "Written back through the provider."
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText(newText), closeSoftKeyboard())
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        waitFor("edit written back") { !state().working && file.length() > original.size }

        val saved = file.readBytes()
        assertTrue("only a tail was added: the original bytes are untouched", saved.copyOfRange(0, original.size).contentEquals(original))
        readFile { session ->
            val text = session.pageTextContent(0)
            assertTrue(text, text.contains(newText))
            assertFalse(text, text.contains("A second paragraph follows"))
        }
        assertFalse(state().editsNotInOriginal)

        // Undo takes the tail off again, in the other app's file.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("undo written back") { !state().working && file.length() == original.size.toLong() }
        assertTrue("the other app's file is exactly what it was", file.readBytes().contentEquals(original))
        assertFalse(state().editsNotInOriginal)
        file.delete()
    }

    @Test
    fun feature6_charactersTheFontsLackAreExplainedInTheEditor() {
        launch("basic.pdf")
        val original = file.readBytes()
        doubleTap(0, locate(0, "follows"))
        waitForEditor()
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText("Chinese 中文 text"), closeSoftKeyboard())
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        // The message names the characters; it appears under the text field, in the dialog.
        val message = context.getString(R.string.msg_unsupported_chars, "中文")
        waitFor("error shown") {
            try {
                onView(withText(message)).inRoot(isDialog()).check(matches(isDisplayed())); true
            } catch (_: Throwable) {
                false
            }
        }
        screenshot("06-unsupported-characters")
        assertTrue("nothing was written", file.readBytes().contentEquals(original))
        // the dialog is still open and usable, so the text can be corrected and saved
        onView(withId(R.id.editText)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText("Corrected text."), closeSoftKeyboard())
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        waitFor("corrected text saved") { !state().working && file.length() > original.size }
        readFile { assertTrue(it.pageTextContent(0).contains("Corrected text.")) }
    }

    @Test
    fun feature6_doubleTapWhereThereIsNoTextDoesNothingHarmful() {
        launch("basic.pdf")
        val original = file.readBytes()
        doubleTap(0, floatArrayOf(300f, 500f)) // empty part of the page
        waitForIdleEngine()
        SystemClock.sleep(600)
        assertNull(state().selection)
        assertTrue(file.readBytes().contentEquals(original))
    }

    @Test
    fun feature1_saveCopyWritesTheEditedDocumentAndKeepsWorkingOnTheOriginal() {
        launch("basic.pdf")
        // make an edit first so the copy differs from the fixture
        onView(withId(R.id.toolSelect)).perform(click())
        tap(0, locate(0, "Sales"))
        waitFor("first point") { state().selectMode == SelectMode.SECOND_POINT }
        tap(0, locate(0, "grew"))
        waitFor("selection") { state().selection != null }
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("saved") { val st = state(); !st.working && st.markupVersion > 0 }

        // The save-copy button opens the system's "create document" screen; the write itself
        // is what matters here, so it is driven with a destination directly.
        val target = File(dir, "copy-${System.nanoTime()}.pdf")
        target.createNewFile()
        onActivity { viewModel(it).saveCopyTo(Uri.fromFile(target), adopt = false) }
        waitFor("copy written") { !state().working && target.length() > 0 }
        assertTrue(target.readBytes().contentEquals(file.readBytes()))
        assertEquals("still working on the original", "basic.pdf", state().title)
        assertEquals("basic (copy).pdf", onActivity { viewModel(it).suggestedCopyName() })
    }

    @Test
    fun feature2_shareHandsOutAReadableCopyOfTheDocument() {
        launch("basic.pdf")
        val shared = File(File(context.cacheDir, "shared"), "basic.pdf")
        shared.delete()
        // Tapping Share ends in the system chooser, which belongs to the system; check what the
        // app hands over instead: a file other apps can read through the app's FileProvider.
        onActivity { viewModel(it).share() }
        waitFor("share file prepared") { shared.isFile && shared.length() > 0 && !state().working }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", shared)
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertTrue(bytes.contentEquals(file.readBytes()))
        assertEquals("application/pdf", context.contentResolver.getType(uri))
    }

    @Test
    fun rotatedPagesAndOtherProducersRenderWithOverlaysInPlace() {
        launch("rotated.pdf")
        assertEquals(7, state().pageCount)
        // highlight on the page rotated by 90 degrees and check the tint lands on its text
        onActivity { pagesView(it).scrollToPage(1) }
        SystemClock.sleep(1500)
        onView(withId(R.id.toolSelect)).perform(click())
        tap(1, locate(1, "Rotated"))
        waitFor("first point") { state().selectMode == SelectMode.SECOND_POINT }
        tap(1, locate(1, "one"))
        waitFor("selection") { state().selection != null }
        assertEquals("Rotated page text line one", state().selection!!.text)
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("saved") { val st = state(); !st.working && st.markupVersion > 0 }
        SystemClock.sleep(800)
        screenshot("07-rotated-highlight")
        // The line runs top to bottom on this page. Sample its box just beside the glyphs.
        val quad = readFile { it.markups(1).first { m -> m.kind == MarkupKind.HIGHLIGHT }.quads[0] }
        val inside = colourAt(1, floatArrayOf((quad.left + quad.right) / 2f, quad.top + 1.5f))
        assertTrue("highlight colour expected on the rotated line, was ${Integer.toHexString(inside)}", isHighlightTint(inside))
        // and beside the line the page is still plain paper
        val beside = colourAt(1, floatArrayOf(quad.left - 6f, (quad.top + quad.bottom) / 2f))
        assertFalse("no tint beside the line, was ${Integer.toHexString(beside)}", isHighlightTint(beside))
    }

    @Test
    fun theSaveVerifierAcceptsACleanEditAndRejectsOneThatChangesSomethingElse() {
        // No UI here: this exercises the gate every edit must pass, with the real renderer.
        File(dir, "docs").mkdirs()
        val original = File(File(dir, "docs"), "verify.pdf")
        instrumentation.context.assets.open("fixtures/basic.pdf").use { input -> FileOutputStream(original).use { input.copyTo(it) } }

        // An edit made with the real verifier in place goes through.
        val session = PdfSession.open(context, original, File(dir, "verify-work"), PlatformRasterizer.VERIFIER)
        val hit = session.findText(0, "follows", ignoreCase = false).first().quads[0]
        val paragraph = session.paragraphAt(0, PdfPoint((hit.left + hit.right) / 2f, (hit.top + hit.bottom) / 2f))!!
        assertTrue(session.replaceParagraph(paragraph, "Replaced under the eyes of the verifier.").changed)
        val edited = File(dir, "verify-edited.pdf")
        session.copyTo(edited)
        session.close()

        val size = PageSize(612f, 792f)
        // The same pair of files, honestly described: accepted.
        val honest = PageChange(0, size, true, paragraph.quads + Quad(72f, 200f, 420f, 200f, 420f, 250f, 72f, 250f))
        PlatformRasterizer.VERIFIER.verify(edited, original, SaveCheck(2, changes = listOf(honest)))

        // Now claim the edit was somewhere else on the page. To the verifier this is an edit
        // that changed text outside its area – exactly what collateral damage looks like.
        val elsewhere = PageChange(0, size, true, listOf(Quad(72f, 600f, 300f, 600f, 300f, 640f, 72f, 640f)))
        try {
            PlatformRasterizer.VERIFIER.verify(edited, original, SaveCheck(2, changes = listOf(elsewhere)))
            throw AssertionError("a change outside the declared area must be rejected")
        } catch (e: java.io.IOException) {
            assertTrue(e.message, e.message!!.contains("other parts of page 1"))
        }

        // A wrong page count is rejected, and so is something that is not a PDF at all.
        try {
            PlatformRasterizer.VERIFIER.verify(edited, original, SaveCheck(3, changes = listOf(honest)))
            throw AssertionError("a wrong page count must be rejected")
        } catch (e: java.io.IOException) {
            assertTrue(e.message, e.message!!.contains("Page count"))
        }
        val junk = File(dir, "junk.pdf").apply { writeText("not a pdf") }
        try {
            PlatformRasterizer.VERIFIER.verify(junk, original, SaveCheck(2, changes = listOf(honest)))
            throw AssertionError("junk must be rejected")
        } catch (e: java.io.IOException) {
            // expected
        }
    }

    @Test
    fun theSaveVerifierComparesPagesThatMustStayAsTheyAreAndPagesThatWereCopied() {
        // What deleting and adding pages rely on: pages that were not meant to change, and
        // pages taken over from another file, must look exactly like where they came from.
        File(dir, "docs").mkdirs()
        val original = File(File(dir, "docs"), "pages.pdf")
        instrumentation.context.assets.open("fixtures/page_tree.pdf").use { input -> FileOutputStream(original).use { input.copyTo(it) } }
        val session = PdfSession.open(context, original, File(dir, "pages-work"), PlatformRasterizer.VERIFIER)
        session.deletePage(2) // goes through the real verifier itself
        assertEquals(5, session.pageCount)
        val shorter = File(dir, "pages-shorter.pdf")
        session.copyTo(shorter)
        session.close()

        fun rejected(check: SaveCheck, expected: String) {
            try {
                PlatformRasterizer.VERIFIER.verify(shorter, original, check)
                throw AssertionError("must be rejected: $expected")
            } catch (e: java.io.IOException) {
                assertTrue(e.message, e.message!!.contains(expected))
            }
        }

        // Honestly described: pages 1 and 2 stayed, the old pages 4 to 6 moved up by one.
        val honest = listOf(PagePair(0, 0), PagePair(1, 1), PagePair(3, 2), PagePair(4, 3), PagePair(5, 4))
        PlatformRasterizer.VERIFIER.verify(shorter, original, SaveCheck(5, unchanged = honest))
        // The same described as pages taken from the other file.
        PlatformRasterizer.VERIFIER.verify(
            shorter, original,
            SaveCheck(5, copied = listOf(CopiedPage(original, 0, 0), CopiedPage(original, 3, 2), CopiedPage(original, 5, 4))),
        )

        // Had the wrong page gone, a page would show something else than it did.
        rejected(SaveCheck(5, unchanged = listOf(PagePair(0, 0), PagePair(4, 2))), "Page 3")
        rejected(SaveCheck(5, unchanged = listOf(PagePair(2, 2))), "would no longer look as it did")
        rejected(SaveCheck(5, copied = listOf(CopiedPage(original, 2, 2))), "would not look like the page it was copied from")
        // A page that does not exist cannot be compared with.
        rejected(SaveCheck(5, unchanged = listOf(PagePair(6, 4))), "no page 7")
        rejected(SaveCheck(6, unchanged = honest), "Page count")
    }

    @Test
    fun aFileThatIsNotAPdfShowsAnErrorInsteadOfCrashing() {
        File(dir, "docs").mkdirs()
        file = File(File(dir, "docs"), "broken.pdf")
        file.writeText("this is not a pdf")
        val intent = Intent(Intent.ACTION_VIEW).setClass(context, MainActivity::class.java)
            .setDataAndType(Uri.fromFile(file), "application/pdf")
        scenario = ActivityScenario.launch(intent)
        waitFor("failure reported", 60_000) { state().phase == Phase.FAILED }
        onView(withText(R.string.err_open_failed)).check(matches(isDisplayed()))
        onView(withId(R.id.homeOpen)).check(matches(isDisplayed()))
        screenshot("08-not-a-pdf")
    }

    @Test
    fun aCertificateEncryptedPdfIsRefusedCleanly() {
        // The app carries no cryptography library of its own (Bouncy Castle is excluded from
        // the build); certificate-encrypted PDFs are simply refused.
        try {
            Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
            throw AssertionError("Bouncy Castle is in the app again: add its licence to the notices, or exclude it")
        } catch (_: ClassNotFoundException) {
            // as intended
        }
        File(dir, "docs").mkdirs()
        file = File(File(dir, "docs"), "encrypted_cert.pdf")
        instrumentation.context.assets.open("fixtures/encrypted_cert.pdf").use { input ->
            FileOutputStream(file).use { input.copyTo(it) }
        }
        // the engine on its own: a plain refusal, not a crash for want of the library
        try {
            PdfSession.open(context, file, File(dir, "cert-work")).close()
            throw AssertionError("a certificate-encrypted file must not open")
        } catch (_: io.github.legacylive88.simplepdfs.pdfcore.PdfOpenException) {
            // as intended
        }
        // and the app as a whole
        val intent = Intent(Intent.ACTION_VIEW).setClass(context, MainActivity::class.java)
            .setDataAndType(Uri.fromFile(file), "application/pdf")
        scenario = ActivityScenario.launch(intent)
        waitFor("failure reported", 60_000) { state().phase == Phase.FAILED }
        assertTrue(state().error == R.string.err_password || state().error == R.string.err_open_failed)
        onView(withId(R.id.homeOpen)).check(matches(isDisplayed()))
        screenshot("15-certificate-encrypted")
        // the app is fine afterwards
        scenario?.close()
        launch("basic.pdf")
        assertEquals(2, state().pageCount)
    }

    @Test
    fun afterFilesThatCannotBeOpenedTheNextDocumentStillOpens() {
        // Android 7 miscounts its open documents after a failed open and then crashes in
        // native code on a later, perfectly good document – once the garbage collector has
        // finalized the half-built renderer. See RendererFactory.
        val keptBefore = RendererFactory.keptAliveCount()
        repeat(3) { round ->
            File(dir, "docs").mkdirs()
            file = File(File(dir, "docs"), "broken-$round.pdf")
            file.writeText("this is not a pdf, attempt $round")
            val intent = Intent(Intent.ACTION_VIEW).setClass(context, MainActivity::class.java)
                .setDataAndType(Uri.fromFile(file), "application/pdf")
            scenario = ActivityScenario.launch(intent)
            waitFor("failure reported", 60_000) { state().phase == Phase.FAILED }
            scenario?.close()
            // what used to do the damage
            repeat(2) {
                Runtime.getRuntime().gc()
                System.runFinalization()
                SystemClock.sleep(200)
            }
            launch("basic.pdf")
            assertEquals(2, state().pageCount)
            // and it really draws: there is ink where the title is
            val darkest = darkestAlong(0, locate(0, "Quarterly"))
            assertTrue("the title should be drawn, darkest was ${Integer.toHexString(darkest)}", (darkest and 0xFF) < 0x90)
            scenario?.close()
        }
        val kept = RendererFactory.keptAliveCount() - keptBefore
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            assertTrue("one renderer is kept open for every file that failed ($kept)", kept >= 3)
        } else {
            assertEquals("newer Android versions need no such thing", 0, RendererFactory.keptAliveCount())
        }
    }

    @Test
    fun aLargeDocumentOpensAndCanBeEditedOnALaterPage() {
        launch("big.pdf")
        assertEquals(300, state().pageCount)
        onActivity { pagesView(it).scrollToPage(149) }
        waitFor("page indicator") { onActivity { pagesView(it).firstVisiblePage() } == 149 }
        SystemClock.sleep(2000)
        doubleTap(149, locate(149, "Section"))
        waitForEditor()
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText("Chapter 150"), closeSoftKeyboard())
        val before = file.length()
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        waitFor("edit saved", 240_000) { !state().working && file.length() > before }
        SystemClock.sleep(2000)
        screenshot("09-large-document")
        readFile { assertTrue(it.pageTextContent(149).contains("Chapter 150")) }
        assertNotNull(state())
    }

    @Test
    fun aProtectedDocumentCanBeViewedAndSelectedButNotChanged() {
        // Encrypted with an owner password only: it opens without asking, using the device's
        // own cryptography, and is view-only.
        launch("encrypted_owner.pdf")
        val original = file.readBytes()
        onView(withId(R.id.toolSelect)).perform(click())
        tap(0, locate(0, "Sales"))
        waitFor("first point taken") { state().selectMode == SelectMode.SECOND_POINT }
        tap(0, locate(0, "trend"))
        waitFor("selection made") { state().selection != null }
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("the refusal is explained") {
            try {
                onView(withText(R.string.msg_protected)).check(matches(isDisplayed())); true
            } catch (_: Throwable) {
                false
            }
        }
        screenshot("12-protected")
        waitForIdleEngine()
        assertTrue("a protected file is never written to", file.readBytes().contentEquals(original))
    }

    @Test
    fun aDocumentWithFormFieldsOrStampsNamesWhatCannotBeShown() {
        // Page 1 of the fixture carries a filled-in form field on a pale blue box, a red
        // "APPROVED" stamp and a note.
        launch("form_stamp.pdf")
        // what the app measured about this device's renderer when it opened the document
        val drawn = AnnotationProbe.drawnKinds(dir)
        val expected = context.getString(
            R.string.msg_annotations_not_shown,
            if (AnnotationKind.FORM_FIELD in drawn) "notes and stamps" else "filled-in form fields, notes and stamps",
        )
        waitFor("the notice names what is missing", 5_500) {
            try {
                onView(withText(expected)).check(matches(isDisplayed())); true
            } catch (_: Throwable) {
                false
            }
        }
        screenshot("13-form-and-stamp")

        // What this device's renderer really does, read off the screen.
        val height = readFile { it.pageSize(0).height }
        val inTheField = colourAt(0, floatArrayOf(250f, height - 431f))   // pale blue if the field is drawn
        val onTheStamp = colourAt(0, floatArrayOf(331f, height - 431f))   // red frame if the stamp is drawn
        val fieldDrawn = (inTheField and 0xFF) - ((inTheField shr 16) and 0xFF) > 12
        val stampDrawn = ((onTheStamp shr 16) and 0xFF) - ((onTheStamp shr 8) and 0xFF) > 40
        val what = "API ${android.os.Build.VERSION.SDK_INT}: field ${Integer.toHexString(inTheField)}, stamp ${Integer.toHexString(onTheStamp)}"
        assertEquals("form fields: the probe must agree with what Android draws ($what)", AnnotationKind.FORM_FIELD in drawn, fieldDrawn)
        assertEquals("stamps: the probe must agree with what Android draws ($what)", AnnotationKind.STAMP in drawn, stampDrawn)
    }

    @Test
    fun undoTakesChangesBackOneByOneUntilTheFileIsWhatItWas() {
        launch("basic.pdf")
        val original = file.readBytes()
        val follows = locate(0, "follows")
        val grew = locate(0, "grew")
        val tint = floatArrayOf(grew[0], grew[1] - 5.5f)
        assertFalse(state().canUndo)
        onView(withId(R.id.toolUndo)).check(matches(not(isEnabled())))

        // First change: a highlight.
        onView(withId(R.id.toolSelect)).perform(click())
        tap(0, locate(0, "Sales"))
        waitFor("first point") { state().selectMode == SelectMode.SECOND_POINT }
        tap(0, grew)
        waitFor("selection") { state().selection != null }
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("highlight saved") { val st = state(); !st.working && st.markupVersion > 0 }
        val highlighted = file.readBytes()
        assertTrue("the highlight was added to the file", highlighted.size > original.size)
        onView(withId(R.id.toolUndo)).check(matches(isEnabled()))

        // Second change: another paragraph gets a much shorter text.
        doubleTap(0, follows)
        waitForEditor()
        onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText("Brief."), closeSoftKeyboard())
        onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
        waitFor("edit saved") { !state().working && file.length() > highlighted.size }
        SystemClock.sleep(2500) // the page is drawn again from the new file
        val paper = darkestAlong(0, follows)
        assertTrue("where the old words stood is paper now, was ${Integer.toHexString(paper)}", (paper and 0xFF) > 0xC0)
        screenshot("15-before-undo")

        // Undo once: the paragraph is back, in the file and on the screen. The highlight stays.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("paragraph edit undone") { !state().working && file.length() == highlighted.size.toLong() }
        assertTrue("the file is exactly what it was after the highlight", file.readBytes().contentEquals(highlighted))
        waitForText(context.getString(R.string.msg_undone_paragraph))
        SystemClock.sleep(2500)
        val ink = darkestAlong(0, follows)
        assertTrue("the old words are drawn again, darkest was ${Integer.toHexString(ink)}", (ink and 0xFF) < 0x90)
        assertTrue("the highlight is still shown", isHighlightTint(colourAt(0, tint)))
        assertTrue(state().canUndo)
        screenshot("15-undone-once")

        // Undo again: nothing of what was done is left, and there is nothing more to undo.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("highlight undone") { !state().working && file.length() == original.size.toLong() }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        waitForText(context.getString(R.string.msg_undone_highlight))
        SystemClock.sleep(1500)
        assertFalse("the highlight is gone from the screen", isHighlightTint(colourAt(0, tint)))
        assertFalse(state().canUndo)
        onView(withId(R.id.toolUndo)).check(matches(not(isEnabled())))
        screenshot("15-undone-twice")
    }

    @Test
    fun deleteThisPageRemovesThePageOnTheScreenAndUndoBringsItBack() {
        launch("page_tree.pdf")
        val original = file.readBytes()
        assertEquals(6, state().pageCount)
        // Page 4 measures 400 x 600 and page 5 500 x 700. When page 5 moves up into the place
        // of page 4, a picture left over from page 4 would show its words in other spots.
        onActivity { pagesView(it).scrollToPage(3) }
        waitFor("page 4 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 3 }
        subtitleShows("Page 4 of 6")
        SystemClock.sleep(1500)

        chooseFromMenu(R.string.action_delete_page)
        onView(withText(context.getString(R.string.dialog_delete_page_title, "4"))).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("16-delete-page-question")
        onView(withText(R.string.action_delete)).inRoot(isDialog()).perform(click())
        waitFor("page deleted", 240_000) { val st = state(); !st.working && st.pageCount == 5 }
        waitForText(context.getString(R.string.msg_page_deleted, "4"))
        subtitleShows("Page 4 of 5")

        val saved = file.readBytes()
        assertTrue("the deletion was added to the file; nothing before it was rewritten",
            saved.size > original.size && saved.copyOfRange(0, original.size).contentEquals(original))
        readFile { s ->
            assertEquals(5, s.pageCount)
            assertTrue(s.pageTextContent(2), s.pageTextContent(2).contains("Tree page 3 charlie"))
            assertTrue(s.pageTextContent(3), s.pageTextContent(3).contains("Tree page 5 echo"))
            assertTrue(s.pageTextContent(4), s.pageTextContent(4).contains("Tree page 6 foxtrot"))
            assertEquals(500f, s.pageSize(3).width, 0.01f)
        }
        // The screen shows the new fourth page, drawn afresh: its words are where they belong.
        SystemClock.sleep(2500)
        for (word in listOf("echo", "ECHO")) {
            val ink = darkestAlong(3, locate(3, word))
            assertTrue("'$word' is drawn in its place, darkest was ${Integer.toHexString(ink)}", (ink and 0xFF) < 0x90)
        }
        screenshot("16-page-deleted")

        // Undo with the button: the page is back and the file is what it was, byte for byte.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("page back", 240_000) { val st = state(); !st.working && st.pageCount == 6 }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        waitForText(context.getString(R.string.msg_undone_page_deleted, "4"))
        subtitleShows("Page 4 of 6")
        SystemClock.sleep(2500)
        for (word in listOf("delta", "DELTA")) {
            val ink = darkestAlong(3, locate(3, word))
            assertTrue("'$word' is drawn in its place again, darkest was ${Integer.toHexString(ink)}", (ink and 0xFF) < 0x90)
        }
        assertFalse(state().canUndo)

        // The message about a deleted page offers Undo as well.
        chooseFromMenu(R.string.action_delete_page)
        onView(withText(R.string.action_delete)).inRoot(isDialog()).perform(click())
        waitFor("page deleted again", 240_000) { val st = state(); !st.working && st.pageCount == 5 }
        waitFor("Undo offered in the message", 10_000) {
            try {
                onView(allOf(withId(com.google.android.material.R.id.snackbar_action), withText(R.string.action_undo_short), isDisplayed()))
                    .perform(click())
                true
            } catch (_: Throwable) {
                false
            }
        }
        waitFor("page back again", 240_000) { val st = state(); !st.working && st.pageCount == 6 }
        assertTrue(file.readBytes().contentEquals(original))
        screenshot("16-page-back")
    }

    @Test
    fun theOnlyPageOfADocumentCannotBeDeleted() {
        launch("columns.pdf")
        val original = file.readBytes()
        assertEquals(1, state().pageCount)
        chooseFromMenu(R.string.action_delete_page)
        waitForText(context.getString(R.string.msg_last_page))
        waitForIdleEngine()
        assertEquals(1, state().pageCount)
        assertFalse(state().canUndo)
        assertTrue("nothing was written", file.readBytes().contentEquals(original))
    }

    @Test
    fun addAPdfAfterThisPagePutsItsPagesBehindThePageOnTheScreenAndUndoTakesThemOut() {
        launch("page_tree.pdf")
        val original = file.readBytes()
        val addition = other("basic.pdf")
        // Page 3 measures 400 x 600 and the pages to be added 612 x 792: a picture left over
        // from the page that used to follow would show in the wrong shape.
        onActivity { pagesView(it).scrollToPage(2) }
        waitFor("page 3 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 2 }
        subtitleShows("Page 3 of 6")

        // The menu entry opens the system's file screen. What the app has to keep in mind
        // while that screen shows is the page the reader was on.
        chooseFromMenu(R.string.action_add_pdf)
        if (deviceHasFileScreenFor(Intent.ACTION_OPEN_DOCUMENT)) {
            leaveSystemScreen { assertEquals(2, onActivity { it.addAfterPage }) }
        } else {
            waitForText(context.getString(R.string.msg_no_app_for_action))
        }
        assertEquals("without a choice nothing is added", -1, onActivity { it.addAfterPage })
        waitForIdleEngine()
        assertEquals(6, state().pageCount)
        assertTrue(file.readBytes().contentEquals(original))

        // The choice itself, as the file screen hands it over.
        onActivity { viewModel(it).addPdfAfter(2, Uri.fromFile(addition)) }
        waitFor("pages added", 240_000) { val st = state(); !st.working && st.pageCount == 8 }
        waitForText(context.resources.getQuantityString(R.plurals.msg_pages_added, 2, 2, "3"))
        waitFor("the first new page is the page on the screen") { onActivity { pagesView(it).currentPage() } == 3 }
        subtitleShows("Page 4 of 8")

        val saved = file.readBytes()
        assertTrue("the pages were added to the file; nothing before them was rewritten",
            saved.size > original.size && saved.copyOfRange(0, original.size).contentEquals(original))
        readFile { s ->
            assertEquals(8, s.pageCount)
            assertTrue(s.pageTextContent(2), s.pageTextContent(2).contains("Tree page 3 charlie"))
            assertTrue(s.pageTextContent(3), s.pageTextContent(3).contains("Quarterly Report"))
            assertTrue(s.pageTextContent(4), s.pageTextContent(4).contains("The second page has a single line of text."))
            assertTrue(s.pageTextContent(5), s.pageTextContent(5).contains("Tree page 4 delta"))
            assertEquals(400f, s.pageSize(2).width, 0.01f)
            assertEquals(612f, s.pageSize(3).width, 0.01f)
            assertEquals(400f, s.pageSize(5).width, 0.01f)
        }
        // The new page is drawn in its own shape: its heading is where the file says it is.
        SystemClock.sleep(2500)
        val heading = darkestAlong(3, locate(3, "Quarterly"))
        assertTrue("the heading of the added page is drawn, darkest was ${Integer.toHexString(heading)}", (heading and 0xFF) < 0x90)
        screenshot("17-pdf-added")

        // An added page is a page like any other: its text can be selected and highlighted.
        onView(withId(R.id.toolSelect)).perform(click())
        tap(3, locate(3, "Sales"))
        waitFor("first point") { state().selectMode == SelectMode.SECOND_POINT }
        tap(3, locate(3, "grew"))
        waitFor("selection") { state().selection != null }
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("highlight saved") { val st = state(); !st.working && st.selection == null }
        waitForIdleEngine()
        readFile { s -> assertEquals(1, s.markups(3).size) }

        // Undo, twice: first the highlight, then the pages. The file is what it was, byte for byte.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("highlight undone") { !state().working && file.length() == saved.size.toLong() }
        assertTrue(file.readBytes().contentEquals(saved))
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("pages gone", 240_000) { val st = state(); !st.working && st.pageCount == 6 }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        waitForText(context.getString(R.string.msg_undone_pages_added))
        subtitleShows("Page 3 of 6")
        assertFalse(state().canUndo)
    }

    @Test
    fun saveCopyAndShareAskWhichPagesAndHandOnOnlyThose() {
        launch("page_tree.pdf")
        val original = file.readBytes()
        onActivity { pagesView(it).scrollToPage(2) }
        waitFor("page 3 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 2 }

        // Save copy asks which pages. "All pages" is the answer unless another is given, and
        // "Only these pages" starts out as the page on the screen.
        onView(withId(R.id.toolSaveCopy)).perform(click())
        onView(withText(R.string.dialog_pages_title_save)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(context.getString(R.string.pages_all, 6))).inRoot(isDialog()).check(matches(isChecked()))
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).check(matches(withText("3")))
        onView(withId(R.id.pagesTo)).inRoot(isDialog()).check(matches(withText("3")))
        screenshot("18-which-pages")

        // Typing a page number chooses "Only these pages". Numbers that make no range are
        // explained, and the question stays open.
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).perform(replaceText("5"))
        onView(withId(R.id.pagesTo)).inRoot(isDialog()).perform(replaceText("2"), closeSoftKeyboard())
        onView(withId(R.id.pagesSome)).inRoot(isDialog()).check(matches(isChecked()))
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        onView(withText(context.getString(R.string.pages_invalid, 6))).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("18-which-pages-mistake")
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).perform(replaceText("2"))
        onView(withId(R.id.pagesTo)).inRoot(isDialog()).perform(replaceText("3"), closeSoftKeyboard())
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())

        // Now the system asks where to save. The app keeps the pages in mind meanwhile and
        // suggests a name that says which they are.
        if (deviceHasFileScreenFor(Intent.ACTION_CREATE_DOCUMENT)) {
            leaveSystemScreen {
                assertEquals(1..2, onActivity { it.copyPages })
                assertFalse(onActivity { it.saveAsAdopts })
                assertEquals("page_tree (pages 2-3).pdf", onActivity { viewModel(it).suggestedCopyName(it.copyPages) })
            }
        } else {
            waitForText(context.getString(R.string.msg_no_app_for_action))
            assertEquals("page_tree (pages 2-3).pdf", onActivity { viewModel(it).suggestedCopyName(1..2) })
        }
        assertNull("without a place to save to nothing is saved", onActivity { it.copyPages })

        // The write itself, with a place to save to as the system's screen hands it over.
        val target = File(dir, "part-${System.nanoTime()}.pdf")
        target.createNewFile()
        onActivity { viewModel(it).saveCopyTo(Uri.fromFile(target), adopt = false, pages = 1..2) }
        waitFor("copy written", 240_000) { !state().working && target.length() > 0 }
        waitForText(context.getString(R.string.msg_saved_copy))
        readFile(target) { s ->
            assertEquals(2, s.pageCount)
            assertTrue(s.pageTextContent(0), s.pageTextContent(0).contains("Tree page 2 bravo"))
            assertTrue(s.pageTextContent(1), s.pageTextContent(1).contains("Tree page 3 charlie"))
            assertEquals(792f, s.pageSize(0).width, 0.01f)
            assertEquals(400f, s.pageSize(1).width, 0.01f)
        }
        assertEquals("written in one go", 1, Regex("%%EOF").findAll(bytesAsText(target)).count())
        assertTrue("the document itself was not touched", file.readBytes().contentEquals(original))
        assertEquals(6, state().pageCount)
        assertFalse(state().canUndo)

        // Share asks the same question. All pages of a document nothing was taken out of are
        // the file itself.
        val sharedDir = File(context.cacheDir, "shared")
        sharedDir.deleteRecursively()
        onView(withId(R.id.toolShare)).perform(click())
        // (the title and the button that confirms both say "Share")
        onView(allOf(withId(androidx.appcompat.R.id.alertTitle), withText(R.string.dialog_pages_title_share)))
            .inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(context.getString(R.string.pages_all, 6))).inRoot(isDialog()).check(matches(isChecked()))
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        val whole = File(sharedDir, "page_tree.pdf")
        waitFor("share file prepared", 240_000) { whole.isFile && whole.length() > 0 && !state().working }
        assertTrue(whole.readBytes().contentEquals(original))
        leaveSystemScreen() // the system's share sheet

        // Only the page on the screen: one tap on "Only these pages".
        onView(withId(R.id.toolShare)).perform(click())
        onView(withId(R.id.pagesSome)).inRoot(isDialog()).perform(click())
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        val one = File(sharedDir, "page_tree (page 3).pdf")
        waitFor("share file prepared", 240_000) { one.isFile && one.length() > 0 && !state().working }
        readFile(one) { s ->
            assertEquals(1, s.pageCount)
            assertTrue(s.pageTextContent(0), s.pageTextContent(0).contains("Tree page 3 charlie"))
            assertEquals(400f, s.pageSize(0).width, 0.01f)
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", one)
        assertEquals("application/pdf", context.contentResolver.getType(uri))
        leaveSystemScreen()

        // Turning the phone while the question is open: it stays, with what was entered, and
        // on the low, wide screen everything in it can still be reached.
        onView(withId(R.id.toolShare)).perform(click())
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).perform(replaceText("2"), closeSoftKeyboard())
        onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("landscape", 60_000) { onActivity { val v = pagesView(it); v.width > v.height } }
        SystemClock.sleep(1500)
        assertTrue("the question is still open", onActivity { it.askingWhichPages })
        onView(withId(R.id.pagesSome)).inRoot(isDialog()).check(matches(isChecked()))
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).check(matches(withText("2")))
        screenshot("18-which-pages-landscape")
        onView(withId(R.id.pagesTo)).inRoot(isDialog()).perform(scrollTo(), replaceText("9"), closeSoftKeyboard())
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        onView(withId(R.id.pagesError)).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
        onView(withId(R.id.pagesTo)).inRoot(isDialog()).perform(scrollTo(), replaceText("3"), closeSoftKeyboard())
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        val two = File(sharedDir, "page_tree (pages 2-3).pdf")
        waitFor("share file prepared", 240_000) { two.isFile && two.length() > 0 && !state().working }
        readFile(two) { s -> assertEquals(2, s.pageCount) }
        leaveSystemScreen()
        onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        waitFor("portrait", 60_000) { onActivity { val v = pagesView(it); v.height > v.width } }
        assertTrue(file.readBytes().contentEquals(original))
    }

    @Test
    fun whatGoesByPageNumbersWaitsUntilAChangeToThePagesIsSaved() {
        launch("page_tree.pdf")
        onActivity { pagesView(it).scrollToPage(3) }
        waitFor("page 4 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 3 }
        // Page 4 is being deleted, and before that is through the reader taps Share. The
        // screen still says "Page 4 of 6" at that moment.
        val whileDeleting = onActivity { activity ->
            viewModel(activity).deletePage(3)
            val underWay = viewModel(activity).state.value.working
            activity.findViewById<View>(R.id.toolShare).performClick()
            Pair(underWay, activity.askingWhichPages)
        }
        assertTrue("the deletion was under way when Share was tapped", whileDeleting.first)
        assertFalse("and the question was not asked there and then", whileDeleting.second)
        // The question comes when the page is gone, and speaks of the pages there are now.
        waitFor("the question about the pages", 240_000) { onActivity { it.askingWhichPages } }
        assertEquals(5, state().pageCount)
        assertFalse(state().working)
        onView(withText(context.getString(R.string.pages_all, 5))).inRoot(isDialog()).check(matches(isChecked()))
        onView(withId(R.id.pagesFrom)).inRoot(isDialog()).check(matches(withText("4")))
        onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
        waitFor("the question is gone") { !onActivity { it.askingWhichPages } }

        // The same for "this page": Undo is bringing page 4 back while the reader asks for
        // "Delete this page". Asked once the page is back, the question names the page that
        // is then on the screen, and the count that is then true.
        val whileUndoing = onActivity { activity ->
            viewModel(activity).undo()
            val underWay = viewModel(activity).state.value.working
            activity.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar).menu.performIdentifierAction(R.id.menu_delete_page, 0)
            underWay
        }
        assertTrue("the undo was under way when the menu entry was chosen", whileUndoing)
        waitFor("page back", 240_000) { val st = state(); !st.working && st.pageCount == 6 }
        instrumentation.waitForIdleSync()
        val page = onActivity { pagesView(it).currentPage() } + 1
        onView(withText(context.getString(R.string.dialog_delete_page_title, page.toString()))).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(context.getString(R.string.dialog_delete_page_body, page.toString(), "6"))).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.action_cancel)).inRoot(isDialog()).perform(click())
        assertEquals(6, state().pageCount)
    }

    @Test
    fun aDocumentOfOnePageIsHandedOnWithoutAskingWhichPages() {
        launch("columns.pdf")
        val sharedDir = File(context.cacheDir, "shared")
        sharedDir.deleteRecursively()
        onView(withId(R.id.toolShare)).perform(click())
        val shared = File(sharedDir, "columns.pdf")
        waitFor("share file prepared", 240_000) { shared.isFile && shared.length() > 0 && !state().working }
        assertTrue(shared.readBytes().contentEquals(file.readBytes()))
        leaveSystemScreen()
        // the question is a dialog of its own; it never came up
        onView(withId(R.id.pagesChoice)).check(doesNotExist())
    }

    @Test
    fun aCopyMadeAfterAPageWasDeletedDoesNotHoldThatPage() {
        launch("extras.pdf")
        val original = file.readBytes()
        chooseFromMenu(R.string.action_delete_page)
        onView(withText(R.string.action_delete)).inRoot(isDialog()).perform(click())
        waitFor("page deleted", 240_000) { val st = state(); !st.working && st.pageCount == 2 }
        waitForIdleEngine()
        // Deleting only added to the document's own file, so that Undo can bring the page back.
        assertTrue(file.length() > original.size)
        assertTrue(bytesAsText(file).contains("Extras page 1 amber"))

        // A copy to hand on is written from scratch, and checked by drawing its pages.
        val target = File(dir, "copy-${System.nanoTime()}.pdf")
        target.createNewFile()
        onActivity { viewModel(it).saveCopyTo(Uri.fromFile(target), adopt = false) }
        waitFor("copy written", 240_000) { !state().working && target.length() > 0 }
        waitForText(context.getString(R.string.msg_saved_copy))
        val copy = bytesAsText(target)
        for (word in listOf("amber", "AMBER")) assertFalse("'$word' is not in the copy", copy.contains(word))
        assertEquals("written in one go", 1, Regex("%%EOF").findAll(copy).count())
        readFile(target) { s ->
            assertEquals(2, s.pageCount)
            assertTrue(s.pageTextContent(0), s.pageTextContent(0).contains("Extras page 2 birch"))
            assertTrue(s.pageTextContent(1), s.pageTextContent(1).contains("Extras page 3 cedar"))
        }

        // The document is as it was before the copy: Undo still brings the page back.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("page back", 240_000) { val st = state(); !st.working && st.pageCount == 3 }
        assertTrue(file.readBytes().contentEquals(original))
    }

    @Test
    fun turningThePhoneKeepsTheDocumentAndThePlaceInIt() {
        launch("operators.pdf") // four pages
        onActivity { pagesView(it).scrollToPage(2) }
        waitFor("third page at the top") { onActivity { pagesView(it).firstVisiblePage() } == 2 }

        onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("landscape", 60_000) { onActivity { val v = pagesView(it); v.width > v.height } }
        SystemClock.sleep(1500)
        assertEquals(Phase.READY, state().phase)
        assertEquals("still on the same page", 2, onActivity { pagesView(it).firstVisiblePage() })
        screenshot("14-landscape")
        // the tools still work on that page
        onView(withId(R.id.toolSelect)).perform(click())
        waitFor("select mode") { state().selectMode == SelectMode.FIRST_POINT }

        onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        waitFor("portrait", 60_000) { onActivity { val v = pagesView(it); v.height > v.width } }
        SystemClock.sleep(1000)
        assertEquals(2, onActivity { pagesView(it).firstVisiblePage() })
        assertEquals("turning the phone does not abandon what the user was doing", SelectMode.FIRST_POINT, state().selectMode)
    }

    @Test
    fun aboutShowsTheVersionAndTheOpenSourceLicences() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        onView(withContentDescription(androidx.appcompat.R.string.abc_action_menu_overflow_description)).perform(click())
        // the menu is a window of its own, which may take a moment to appear
        onView(withText(R.string.action_about)).inRoot(isPlatformPopup()).check(matches(isDisplayed()))
        // without a document there is no page to delete or to add a PDF after
        onView(withText(R.string.action_delete_page)).inRoot(isPlatformPopup()).check(doesNotExist())
        onView(withText(R.string.action_add_pdf)).inRoot(isPlatformPopup()).check(doesNotExist())
        onView(withText(R.string.action_about)).inRoot(isPlatformPopup()).perform(click())
        onView(withText(containsString(BuildConfig.VERSION_NAME))).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("10-about")

        onView(withText(R.string.action_licences)).inRoot(isDialog()).perform(click())
        onView(withId(R.id.licenceText)).inRoot(isDialog()).check(
            matches(
                allOf(
                    isDisplayed(),
                    withText(containsString("Apache License")),
                    withText(containsString("PdfBox-Android")),
                    withText(containsString("Material Components for Android")),
                    withText(containsString("SIL OPEN FONT LICENSE")),
                    withText(containsString("DejaVu")),
                ),
            ),
        )
        screenshot("11-licences")
    }
}
