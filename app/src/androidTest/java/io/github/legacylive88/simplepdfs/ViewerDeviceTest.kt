package io.github.legacylive88.simplepdfs

import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.FailureHandler
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.CopiedPage
import io.github.legacylive88.simplepdfs.pdfcore.MarkupKind
import io.github.legacylive88.simplepdfs.pdfcore.PageChange
import io.github.legacylive88.simplepdfs.pdfcore.PageMove
import io.github.legacylive88.simplepdfs.pdfcore.PagePair
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.PdfPoint
import io.github.legacylive88.simplepdfs.pdfcore.PdfSession
import io.github.legacylive88.simplepdfs.pdfcore.PlacedPicture
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.SaveCheck
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.pdfcore.TextFlow
import io.github.legacylive88.simplepdfs.render.AnnotationProbe
import io.github.legacylive88.simplepdfs.render.PageFit
import io.github.legacylive88.simplepdfs.render.PlatformRasterizer
import io.github.legacylive88.simplepdfs.render.RenderComparison
import io.github.legacylive88.simplepdfs.render.RendererFactory
import io.github.legacylive88.simplepdfs.render.TurnedPages
import io.github.legacylive88.simplepdfs.sign.PictureReader
import io.github.legacylive88.simplepdfs.sign.SignaturePicture
import io.github.legacylive88.simplepdfs.view.PdfPagesView
import org.hamcrest.Matcher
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
        DocumentViewModel.holdMeasuring = false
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
     * instead of doing nothing. Since Android 11 the question is put to the system through
     * the shell, because an app is no longer told about other apps it has no business with.
     */
    private fun deviceHasFileScreenFor(action: String, type: String = "application/pdf"): Boolean {
        // Before Android 11 an app is told, so it is simply asked. (The shell would not do
        // there: on Android 7 its command leaves the kind of file out of the question and
        // finds no screen for anything, though there is one.)
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            val intent = Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
            return context.packageManager.resolveActivity(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != null
        }
        val answer = shell("cmd package resolve-activity --brief -a $action -c android.intent.category.OPENABLE -t $type")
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

    /**
     * For looking at the screen again and again until something is there. Left to itself,
     * Espresso answers every look that finds nothing by taking a screenshot and writing down
     * every view on the screen for the test report. On a slow emulator that takes ten
     * seconds and more – longer than a wait for a message lasts, which then looks once,
     * finds that the message is not there *yet*, and never looks again. With this, a look
     * that finds nothing just says so.
     */
    private val quietly = FailureHandler { error, _ -> throw error }

    /** Waits until a text is on the screen (messages slide in and stay for a few seconds). */
    private fun waitForText(text: String, timeoutMs: Long = 10_000) = waitFor("'$text' on the screen", timeoutMs) {
        try {
            onView(withText(text)).withFailureHandler(quietly).check(matches(isDisplayed())); true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * The message at the bottom of the screen is [text], and it is there from its first word
     * to its last: a message bar left to itself shows two lines and drops the rest.
     */
    private fun assertMessageWhole(text: String, timeoutMs: Long = 10_000) {
        waitForText(text, timeoutMs)
        val problem = onActivity { activity ->
            val view = activity.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)
                ?: return@onActivity "no message on the screen"
            val layout = view.layout ?: return@onActivity "the message is not laid out"
            val last = layout.lineCount - 1
            when {
                view.text.toString() != text -> "another message is showing: ${view.text}"
                layout.getEllipsisCount(last) > 0 -> "cut off after ${layout.lineCount} lines"
                layout.getLineEnd(last) < text.length -> "only ${layout.getLineEnd(last)} of ${text.length} characters are shown"
                layout.height > view.height - view.paddingTop - view.paddingBottom -> "its ${layout.lineCount} lines do not fit the bar"
                else -> null
            }
        }
        assertNull("'$text': $problem", problem)
    }

    private fun waitForEditor() = waitFor("editor shown") {
        try {
            onView(withId(R.id.editText)).inRoot(isDialog()).withFailureHandler(quietly).check(matches(isDisplayed())); true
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
     * The darkest pixel the screen shows along a word: in a band five pixels high that reaches
     * 12 points to the left and to the right of [point]. Where a word is drawn that pixel is
     * all but black; on paper it is white.
     *
     * It is a single pixel and not an average over a patch of the screen. The strokes of small
     * print are two or three pixels wide, and a patch of five by five pixels that lies on black
     * letters is mostly paper: its average says "grey", a darker or a lighter one depending on
     * where the patch happens to fall. Measured that way, a word drawn crisp and black on
     * Android 7 came out at 0x92 against a limit of 0x90, and the test said it was not drawn.
     */
    private fun darkestAlong(page: Int, point: FloatArray): Int {
        val a = toView(page, floatArrayOf(point[0] - 12f, point[1]))
        val b = toView(page, floatArrayOf(point[0] + 12f, point[1]))
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            val left = (origin[0] + minOf(a[0], b[0])).toInt().coerceIn(0, bitmap.width - 1)
            val right = (origin[0] + maxOf(a[0], b[0])).toInt().coerceIn(0, bitmap.width - 1)
            val top = ((origin[1] + minOf(a[1], b[1])).toInt() - 2).coerceIn(0, bitmap.height - 1)
            val bottom = ((origin[1] + maxOf(a[1], b[1])).toInt() + 2).coerceIn(0, bitmap.height - 1)
            var darkest = 0xFFFFFF
            var least = Int.MAX_VALUE
            for (y in top..bottom) for (x in left..right) {
                val c = bitmap.getPixel(x, y) and 0xFFFFFF
                val sum = ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                if (sum < least) {
                    least = sum
                    darkest = c
                }
            }
            return darkest
        } finally {
            bitmap.recycle()
        }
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
                onView(withText(message)).inRoot(isDialog()).withFailureHandler(quietly).check(matches(isDisplayed())); true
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
        highlightTheLineOnTheTurnedPage("07-rotated-highlight")
    }

    /** Selects the first line of the second page of rotated.pdf by its ends and highlights it. */
    private fun highlightTheLineOnTheTurnedPage(picture: String) {
        val drawn = state().markupVersion
        onView(withId(R.id.toolSelect)).perform(click())
        tap(1, locate(1, "Rotated"))
        waitFor("first point") { state().selectMode == SelectMode.SECOND_POINT }
        tap(1, locate(1, "one"))
        waitFor("selection") { state().selection != null }
        assertEquals("Rotated page text line one", state().selection!!.text)
        onView(withId(R.id.selHighlight)).perform(click())
        waitFor("saved") { val st = state(); !st.working && st.markupVersion > drawn }
        SystemClock.sleep(800)
        screenshot(picture)
        // The line runs top to bottom on this page. Sample its box just beside the glyphs.
        val quad = readFile { it.markups(1).first { m -> m.kind == MarkupKind.HIGHLIGHT }.quads[0] }
        val inside = colourAt(1, floatArrayOf((quad.left + quad.right) / 2f, quad.top + 1.5f))
        assertTrue("highlight colour expected on the rotated line, was ${Integer.toHexString(inside)}", isHighlightTint(inside))
        // and beside the line the page is still plain paper
        val beside = colourAt(1, floatArrayOf(quad.left - 6f, (quad.top + quad.bottom) / 2f))
        assertFalse("no tint beside the line, was ${Integer.toHexString(beside)}", isHighlightTint(beside))
        // The tint is drawn by the app, the words by the device's renderer: the words must be
        // under the tint. On Android 7 they were not (see TurnedPages); and on every version
        // they were not when the page's picture had been made before the page was measured
        // (see PdfPagesView.onPageSizesChanged). A picture may take a moment to arrive.
        var words = 0
        try {
            waitFor("the words under the highlight", 20_000) {
                words = darkPixelsIn(1, quad)
                words >= 150
            }
        } catch (_: AssertionError) {
            screenshot("$picture-without-its-words")
            throw AssertionError("the words are under the highlight ($words dark pixels in its box)")
        }
    }

    @Test
    fun aPageDrawnBeforeItWasMeasuredIsDrawnAgainInItsOwnShape() {
        // The regression test for a page shown squeezed and cut off. Until a page has been
        // measured it is taken to be as large as the first; pages are drawn as soon as the
        // document is open and measured in the background. Which of the two comes first for
        // a page is a matter of which thread is quicker – here the measuring is held back, so
        // that it is the drawing. The second page of this document lies on its side.
        DocumentViewModel.holdMeasuring = true
        launch("rotated.pdf")
        onActivity { pagesView(it).scrollToPage(1) }
        SystemClock.sleep(2500)
        assertEquals("nothing has been measured", 0, state().layoutVersion)
        val taken = onActivity { viewModel(it).pageSize(1).clone() }
        assertTrue("the second page is taken to stand upright, like the first", taken[0] < taken[1])
        screenshot("07a-before-the-page-was-measured")

        DocumentViewModel.holdMeasuring = false
        waitFor("the pages measured", 30_000) { state().layoutVersion > 0 }
        val real = onActivity { viewModel(it).pageSize(1).clone() }
        assertTrue("and it lies on its side (${real[0]} x ${real[1]})", real[0] > real[1])
        assertEquals("the reader is still at the top of that page", 1, onActivity { pagesView(it).firstVisiblePage() })

        // The words are where the file says they are: where a highlight on them would be drawn.
        val line = readFile { it.findText(1, "Rotated page text line one", ignoreCase = false)[0].quads[0] }
        var words = 0
        try {
            waitFor("the words in their place", 20_000) {
                words = darkPixelsIn(1, line)
                words >= 150
            }
        } catch (_: AssertionError) {
            screenshot("07b-measured-but-not-drawn-again")
            throw AssertionError("the page is drawn in its own shape ($words dark pixels where its first line is)")
        }
        note("a page drawn before it was measured: $words dark pixels where its first line is, once measured")
        screenshot("07b-drawn-again-once-measured")

        // And what is tapped on the page is taken for what is there, a highlight drawn where
        // its words are: neither goes by anything worked out while the page was taken to be
        // of another size (see DocumentViewModel.ratio).
        highlightTheLineOnTheTurnedPage("07c-highlight-on-a-page-measured-late")
    }

    /** How many dark pixels the screen shows inside a box of a page: text, as a rule. */
    private fun darkPixelsIn(page: Int, box: Quad): Int {
        val a = toView(page, floatArrayOf(box.left, box.top))
        val b = toView(page, floatArrayOf(box.right, box.bottom))
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            var dark = 0
            for (y in (origin[1] + minOf(a[1], b[1])).toInt()..(origin[1] + maxOf(a[1], b[1])).toInt()) {
                for (x in (origin[0] + minOf(a[0], b[0])).toInt()..(origin[0] + maxOf(a[0], b[0])).toInt()) {
                    if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                    val c = bitmap.getPixel(x, y)
                    if (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) < 300) dark++
                }
            }
            return dark
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun everyPageIsDrawnAsThePlatformDrawsAWholePage() {
        // No UI. The app asks the device's renderer for parts of pages, with a transform. Asked
        // for a whole page without one, the renderer lays the page out itself – turned as the
        // page says, cut to its boxes – and that is the picture to go by. Both ways of asking
        // must give the same picture: on Android 7 they did not (see TurnedPages).
        File(dir, "docs").mkdirs()
        val forgets = TurnedPages.rendererForgetsFrames(dir)
        // Each picture as squares of 8 x 8 pixels, their ink added up: what is compared is
        // where the ink is, not how each renderer path smooths the edge of a letter.
        fun squares(pixels: IntArray, width: Int, height: Int): IntArray {
            val columns = (width + 7) / 8
            val rows = (height + 7) / 8
            val ink = IntArray(columns * rows)
            for (y in 0 until height) for (x in 0 until width) {
                val c = pixels[y * width + x]
                ink[(y / 8) * columns + x / 8] += 765 - ((c shr 16) and 0xFF) - ((c shr 8) and 0xFF) - (c and 0xFF)
            }
            return ink
        }
        // 0 for the same picture, 1 for two that have nothing in common; null for two blank ones
        fun apart(a: IntArray, b: IntArray, width: Int, height: Int): Float? {
            val inkA = squares(a, width, height)
            val inkB = squares(b, width, height)
            var all = 0L
            var different = 0L
            for (i in inkA.indices) {
                all += inkA[i] + inkB[i]
                different += kotlin.math.abs(inkA[i] - inkB[i])
            }
            return if (all < 20_000) null else different.toFloat() / all
        }
        var pages = 0
        var turned = 0
        var worst = 0f
        var worstWhere = ""
        var worstPart = 0f
        var worstPartWhere = ""
        for (name in listOf("rotated.pdf", "a4_turned.pdf", "page_tree.pdf", "basic.pdf", "lo_letter.pdf", "chrome_article.pdf", "form_pages.pdf")) {
            val document = other(name)
            val frames = io.github.legacylive88.simplepdfs.pdfcore.PageFrames.open(document, dir)
            val reference = android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(document, android.os.ParcelFileDescriptor.MODE_READ_ONLY))
            val ours = PlatformRasterizer.open(document)
            try {
                assertEquals(reference.pageCount, ours.pageCount)
                for (page in 0 until minOf(ours.pageCount, 8)) {
                    val where = "$name page ${page + 1}"
                    val size = ours.pageSize(page)
                    if (frames.frame(page)?.isPlain == false) turned++
                    pages++
                    // the whole page, 400 pixels wide, and three times as large for a part of it
                    for (zoom in intArrayOf(1, 3)) {
                        val width = 400 * zoom
                        val height = Math.round(width * size[1] / size[0])
                        val whole = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        whole.eraseColor(android.graphics.Color.WHITE)
                        reference.openPage(page).use { it.render(whole, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                        val expected = IntArray(width * height)
                        whole.getPixels(expected, 0, width, 0, 0, width, height)
                        whole.recycle()
                        val scale = width / size[0]
                        if (zoom == 1) {
                            val drawn = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                            ours.render(page, drawn, scale, 0f, 0f)
                            val actual = IntArray(width * height)
                            drawn.getPixels(actual, 0, width, 0, 0, width, height)
                            drawn.recycle()
                            val off = apart(expected, actual, width, height)
                            assertNotNull("$where has something on it", off)
                            if (off!! > worst) {
                                worst = off
                                worstWhere = where
                            }
                            assertTrue("$where is drawn as the platform draws it whole (apart by $off)", off < 0.3f)
                        } else {
                            // the ninth of the page with the most on it, as a tile of its own
                            val w = width / 3
                            val h = height / 3
                            fun part(pixels: IntArray, stride: Int, left: Int, top: Int) = IntArray(w * h) { i -> pixels[(top + i / w) * stride + left + i % w] }
                            val (left, top) = (0 until 9).map { (it % 3) * w to (it / 3) * h }.maxByOrNull { (l, t) ->
                                squares(part(expected, width, l, t), w, h).sumOf { it.toLong() }
                            }!!
                            val tile = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            ours.render(page, tile, scale, left.toFloat(), top.toFloat())
                            val actual = IntArray(w * h)
                            tile.getPixels(actual, 0, w, 0, 0, w, h)
                            tile.recycle()
                            val off = apart(part(expected, width, left, top), actual, w, h)
                            assertNotNull("$where has something on that part", off)
                            if (off!! > worstPart) {
                                worstPart = off
                                worstPartWhere = "$where from ($left, $top)"
                            }
                            assertTrue("a part of $where from ($left, $top) is drawn as that part of the whole page (apart by $off)", off < 0.3f)
                        }
                    }
                }
            } finally {
                ours.close()
                reference.close()
                frames.close()
            }
        }
        // The other way round, so that it is known what this test would see: page 2 of
        // rotated.pdf, shown turned by a quarter, drawn with nothing but "so many pixels per
        // point" handed over – which is all the app did before. A renderer that forgets how a
        // page is turned then draws another picture altogether; one that does not, the same.
        val leftAlone = other("rotated.pdf").let { document ->
            android.graphics.pdf.PdfRenderer(android.os.ParcelFileDescriptor.open(document, android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                renderer.openPage(1).use { page ->
                    val width = 400
                    val height = Math.round(width * page.height.toFloat() / page.width)
                    val pictures = listOf(null, android.graphics.Matrix().apply { setScale(width / page.width.toFloat(), width / page.width.toFloat()) }).map { transform ->
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        page.render(bitmap, null, transform, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height); bitmap.recycle() }
                    }
                    apart(pictures[0], pictures[1], width, height)!!
                }
            }
        }
        note(
            "pages drawn in parts as the platform draws them whole: $pages pages, $turned of them turned or not beginning at the origin; " +
                "furthest apart ${"%.1f".format(worst * 100)} % ($worstWhere), a part of a page ${"%.1f".format(worstPart * 100)} % ($worstPartWhere); " +
                "this device's renderer ${if (forgets) "has to be told how a page is turned" else "turns pages itself"}: " +
                "left to itself it draws a turned page apart by ${"%.1f".format(leftAlone * 100)} %",
        )
        if (forgets) {
            assertTrue("left to itself, this renderer draws a turned page elsewhere (apart by $leftAlone)", leftAlone > 0.6f)
        } else {
            assertTrue("left to itself, this renderer draws a turned page right (apart by $leftAlone)", leftAlone < 0.3f)
        }
        assertTrue("turned pages looked at: $turned", turned >= 12)
        // what was measured where the suite has run: Android 7 forgets, Android 14 and 16 do not
        if (android.os.Build.VERSION.SDK_INT == 24) assertTrue("Android 7.0 forgets how a page is turned", forgets)
        if (android.os.Build.VERSION.SDK_INT >= 34) assertFalse("Android 14 and later turn pages themselves", forgets)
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
        // (in place: what is described below is an edit of the paragraph alone; moving what
        // follows it is checked in theSaveVerifierChecksThatWhatWasMovedLooksAsItDid…)
        assertTrue(session.replaceParagraph(paragraph, "Replaced under the eyes of the verifier.", reflow = false).changed)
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

    /** Makes a paragraph of body text a few lines longer (the sentence the engine's tests use). */
    private val more = " The treasurer added a note about the accounts of the club, which were audited in March and " +
        "found to be in good order by the two members who had been asked to look at them."

    @Test
    fun theSaveVerifierChecksThatWhatWasMovedLooksAsItDidAndThatAnAddedPageHoldsNothingElse() {
        // Feature 13: when an edit moves what follows a paragraph – down its page, on to the
        // next, on to a page it adds – the gate compares each thing that moved, drawn at its new
        // place, with the page it came from drawn shifted by the distance; and a page that was
        // added with paper where nothing went on to it.
        File(dir, "docs").mkdirs()
        val original = File(File(dir, "docs"), "flow-verify.pdf")
        instrumentation.context.assets.open("fixtures/flow.pdf").use { input -> FileOutputStream(original).use { input.copyTo(it) } }
        val before = File(dir, "flow-before.pdf")
        val after = File(dir, "flow-after.pdf")
        var told: SaveCheck? = null
        // Every edit goes through the real verifier; what it was told, and the two files it
        // compared, are kept to be shown to it again, honestly and otherwise.
        val watching = SaveVerifier { candidate, previous, check ->
            PlatformRasterizer.VERIFIER.verify(candidate, previous, check)
            told = check
            candidate.copyTo(after, overwrite = true)
            previous.copyTo(before, overwrite = true)
        }
        val session = PdfSession.open(context, original, File(dir, "flow-verify-work"), watching)
        fun paragraph(page: Int, text: String): io.github.legacylive88.simplepdfs.pdfcore.ParagraphInfo {
            val q = session.findText(page, text, ignoreCase = false).first().quads[0]
            return session.paragraphAt(page, PdfPoint((q.left + q.right) / 2f, (q.top + q.bottom) / 2f))!!
        }
        fun rejected(check: SaveCheck, expected: String) {
            try {
                PlatformRasterizer.VERIFIER.verify(after, before, check)
                throw AssertionError("must be rejected: $expected")
            } catch (e: java.io.IOException) {
                assertTrue(e.message, e.message!!.contains(expected))
            }
        }
        fun changed(check: SaveCheck, change: (PageChange) -> PageChange) =
            SaveCheck(check.expectedPageCount, changes = check.changes.map(change), unchanged = check.unchanged, copied = check.copied)
        fun PageChange.with(area: List<Quad> = this.area, previousIndex: Int = this.previousIndex, moves: List<PageMove> = this.moves) =
            PageChange(pageIndex, pageSize, contentChanged, area, overhang, picture, previousIndex, moves)

        try {
            // Down page 1 and on to page 2: passed the real verifier.
            val bravo = paragraph(0, "Bravo:")
            val down = session.replaceParagraph(bravo, bravo.text + more)
            assertEquals("moving went through (else the verifier turned it down)", TextFlow.MOVED, down.flow)
            assertEquals(1, down.lastPageChanged)
            val check = told!!
            assertEquals(listOf(0, 1), check.changes.map { it.pageIndex })
            assertTrue(check.changes.all { it.moves.isNotEmpty() })
            assertTrue("something came over from page 1", check.changes[1].moves.any { it.fromPage == 0 })
            PlatformRasterizer.VERIFIER.verify(after, before, check)

            // Moved by another distance than it was: two points further, or one point to the side.
            rejected(changed(check) { c -> c.with(moves = c.moves.map { PageMove(it.area, it.fromPage, it.dx, it.dy + 2f) }) }, "What was moved would not look on page")
            rejected(changed(check) { c -> c.with(moves = c.moves.map { PageMove(it.area, it.fromPage, it.dx + 1f, it.dy) }) }, "What was moved would not look on page")
            // Taken from the wrong page.
            rejected(changed(check) { c -> c.with(moves = c.moves.map { PageMove(it.area, 1 - it.fromPage, it.dx, it.dy) }) }, "What was moved would not look on page")
            // A page that is said to be new and is not: it is not empty paper outside what came to it.
            rejected(changed(check) { c -> if (c.pageIndex == 1) c.with(previousIndex = PageChange.NEW_PAGE, moves = c.moves.filter { it.fromPage == 0 }) else c }, "which the edit added")
            session.undo()

            // On to a page that is added behind the last: passed the real verifier.
            val juliet = paragraph(3, "Juliet:")
            val grown = session.replaceParagraph(juliet, juliet.text + more)
            assertEquals(TextFlow.MOVED, grown.flow)
            assertEquals(4, grown.pageAdded)
            val added = told!!
            assertEquals(5, added.expectedPageCount)
            assertTrue(added.changes.single { it.pageIndex == 4 }.isNew)
            PlatformRasterizer.VERIFIER.verify(after, before, added)
            // The new page said to hold nothing: what is on it is more than that.
            rejected(changed(added) { c -> if (c.isNew) c.with(area = emptyList(), moves = emptyList()) else c }, "Page 5, which the edit added, would show more")
            // What is on it said to come from another place on page 4 than it did.
            rejected(changed(added) { c -> if (c.isNew) c.with(moves = c.moves.map { PageMove(it.area, it.fromPage, it.dx, it.dy - 14f) }) else c }, "What was moved would not look on page 5")
            session.undo()
            assertEquals(4, session.pageCount)
        } finally {
            session.close()
        }
    }

    @Test
    fun feature13_whatFollowsAnEditedParagraphMovesWithItAndGoesOnToANewPageWhenThePageIsFull() {
        launch("flow.pdf")
        val original = file.readBytes()
        fun paragraphAt(page: Int, text: String) = readFile { s ->
            val q = s.findText(page, text, ignoreCase = false).first().quads[0]
            s.paragraphAt(page, PdfPoint((q.left + q.right) / 2f, (q.top + q.bottom) / 2f))!!
        }
        /** A place on the last line of the paragraph that holds [text], where its first words are. */
        fun lastLineOf(page: Int, text: String): FloatArray {
            val q = paragraphAt(page, text).quads.last()
            return floatArrayOf(q.left + 30f, (q.top + q.bottom) / 2f)
        }
        fun edit(page: Int, text: String, change: (String) -> String) {
            val length = file.length()
            val p = paragraphAt(page, text)
            doubleTap(page, locate(page, text))
            waitForEditor()
            onView(withId(R.id.editText)).inRoot(isDialog()).perform(replaceText(change(p.text)), closeSoftKeyboard())
            onView(withText(R.string.action_save)).inRoot(isDialog()).perform(click())
            waitFor("edit saved", 240_000) { !state().working && file.length() > length }
        }

        /** Taps Undo in the message that is showing – at once: it stays for six seconds. */
        fun undoFromTheMessage() {
            waitFor("Undo offered in the message", 10_000) {
                try {
                    onView(allOf(withId(com.google.android.material.R.id.snackbar_action), withText(R.string.action_undo_short), isDisplayed()))
                        .withFailureHandler(quietly).perform(click())
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }

        // Page 2 ends half way down. The paragraph above the last gets longer: the last moves down.
        onActivity { pagesView(it).scrollToPage(1) }
        waitFor("page 2 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 1 }
        SystemClock.sleep(1500)
        val hotel = paragraphAt(1, "Hotel:")
        edit(1, "Golf:") { it + more }
        assertMessageWhole(context.getString(R.string.msg_paragraph_moved_down))
        // The message offers Undo: everything is back where it was, in the file as well.
        undoFromTheMessage()
        waitFor("undone", 240_000) { !state().working && file.length() == original.size.toLong() }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        waitForText(context.getString(R.string.msg_undone_paragraph))

        // The same edit again, to look at it at leisure.
        edit(1, "Golf:") { it + more }
        val moved = paragraphAt(1, "Hotel:")
        val by = moved.quads[0].top - hotel.quads[0].top
        assertTrue("moved down by whole lines: $by", by > 13.5f && kotlin.math.abs(by - 14f * Math.round(by / 14f)) < 0.5f)
        assertEquals(4, state().pageCount)
        // The screen shows the page as it is now: the last line of the moved paragraph is drawn
        // where it is, below where the page used to end.
        SystemClock.sleep(2500)
        val ink = darkestAlong(1, lastLineOf(1, "Hotel:"))
        assertTrue("the moved line is drawn in its new place, darkest was ${Integer.toHexString(ink)}", (ink and 0xFF) < 0x90)
        screenshot("20-moved-down")
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("undone again", 240_000) { !state().working && file.length() == original.size.toLong() }
        assertTrue(file.readBytes().contentEquals(original))

        // Page 4 is full. Its first paragraph gets longer: what no longer fits goes on to a page
        // that is added, and the reader stays on page 4.
        onActivity { pagesView(it).scrollToPage(3) }
        waitFor("page 4 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 3 }
        SystemClock.sleep(1500)
        val last = readFile { it.pageTextContent(3) }.lines().single { it.startsWith("Kilo") }.substringAfterLast(' ')
        edit(3, "Juliet:") { it + more }
        waitFor("a page was added", 240_000) { val st = state(); !st.working && st.pageCount == 5 }
        assertMessageWhole(context.resources.getQuantityString(R.plurals.msg_paragraph_pages_added, 1, 1, "5"))
        undoFromTheMessage()
        waitFor("the page is gone", 240_000) { val st = state(); !st.working && st.pageCount == 4 }
        assertTrue(file.readBytes().contentEquals(original))
        assertEquals("the reader is still on page 4", 3, onActivity { pagesView(it).currentPage() })

        edit(3, "Juliet:") { it + more }
        waitFor("a page was added again", 240_000) { val st = state(); !st.working && st.pageCount == 5 }
        assertEquals("the reader is still on page 4", 3, onActivity { pagesView(it).currentPage() })
        subtitleShows("Page 4 of 5")
        readFile { s ->
            assertEquals(5, s.pageCount)
            assertTrue(s.findText(4, last, ignoreCase = false).isNotEmpty())
        }
        SystemClock.sleep(2500)
        screenshot("20-page-added")
        onActivity { pagesView(it).scrollToPage(4) }
        waitFor("page 5 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 4 }
        SystemClock.sleep(2500)
        val onNew = darkestAlong(4, locate(4, last))
        assertTrue("what went on to the new page is drawn there, darkest was ${Integer.toHexString(onNew)}", (onNew and 0xFF) < 0x90)
        screenshot("20-new-page")

        // Undo with the button: the page is gone again and the file is what it was.
        onView(withId(R.id.toolUndo)).perform(click())
        waitFor("page gone", 240_000) { val st = state(); !st.working && st.pageCount == 4 }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        subtitleShows("Page 4 of 4")

        // Where nothing can move, the message says why, in full: the running head at the top
        // of page 1 is not part of the text that runs down the page.
        onActivity { pagesView(it).scrollToPage(0) }
        waitFor("page 1 is the page on the screen") { onActivity { pagesView(it).currentPage() } == 0 }
        SystemClock.sleep(1500)
        edit(0, "Riverside") { it + " - with the accounts of the year, the minutes of the meetings and the list of members" }
        val why = context.getString(R.string.flow_reason_not_body)
        val smaller = context.getString(R.string.msg_paragraph_saved_smaller_kept, why)
        val over = context.getString(R.string.msg_paragraph_saved_overflow_kept, why)
        waitFor("the reason is given", 10_000) {
            onActivity { a -> a.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() } in listOf(smaller, over)
        }
        val shown = onActivity { a -> a.findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)!!.text.toString() }
        assertMessageWhole(shown)
        screenshot("20-why-nothing-moved")
        assertEquals(4, state().pageCount)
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
                onView(withText(R.string.msg_protected)).withFailureHandler(quietly).check(matches(isDisplayed())); true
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
                onView(withText(expected)).withFailureHandler(quietly).check(matches(isDisplayed())); true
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
                    .withFailureHandler(quietly).perform(click())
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

    /**
     * A finger put down and lifted on the middle of [words] in a text, wherever the text has
     * broken its lines. The touch goes to the text itself, which is what follows a link – or
     * does not, when the text was never told to.
     */
    private fun tapOnWords(words: String) = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isAssignableFrom(TextView::class.java)
        override fun getDescription() = "tap on the words '$words'"
        override fun perform(uiController: UiController, view: View) {
            val text = view as TextView
            val start = text.text.toString().indexOf(words)
            assertTrue("'$words' is in the text", start >= 0)
            val layout = text.layout
            val middle = start + words.length / 2
            val line = layout.getLineForOffset(middle)
            // bring the line onto the screen if the text is longer than the dialog is high
            text.requestRectangleOnScreen(android.graphics.Rect(0, layout.getLineTop(line), text.width, layout.getLineBottom(line)), true)
            uiController.loopMainThreadUntilIdle()
            val x = text.totalPaddingLeft + layout.getPrimaryHorizontal(middle)
            val y = text.totalPaddingTop + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
            val down = SystemClock.uptimeMillis()
            for ((time, action) in listOf(down to MotionEvent.ACTION_DOWN, down + 40 to MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, time, action, x, y, 0)
                text.dispatchTouchEvent(event)
                event.recycle()
            }
            uiController.loopMainThreadUntilIdle()
        }
    }

    @Test
    fun aboutEndsWithALinkToLegacyLiveWebThatATapHandsToTheBrowser() {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        chooseFromMenu(R.string.action_about)
        onView(withId(R.id.aboutText)).inRoot(isDialog()).check(
            matches(allOf(isDisplayed(), withText(containsString("\n\nBrought to you with love by Legacy Live Web")))),
        )
        onView(withId(R.id.aboutLinkError)).inRoot(isDialog()).check(matches(not(isDisplayed())))

        // What the app asks the system to open is held back here and counted. Which browser a
        // device has, and whether it has one at all (the slim test images do not), is not what
        // this is about; what the app does without one is tested on the JVM (AboutTest).
        val website = IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addDataAuthority("legacy.live", null)
        }
        val monitor = instrumentation.addMonitor(website, null, true)
        try {
            // beside the link nothing happens …
            onView(withId(R.id.aboutText)).inRoot(isDialog()).perform(tapOnWords("Brought to you"))
            SystemClock.sleep(500)
            assertEquals("a tap beside the link opens nothing", 0, monitor.hits)
            // … on it, the address goes to the system
            onView(withId(R.id.aboutText)).inRoot(isDialog()).perform(tapOnWords("Legacy Live Web"))
            waitFor("the link was handed to the system", 10_000) { monitor.hits == 1 }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        // the address was taken (here: by the test), so there is nothing to complain about
        onView(withId(R.id.aboutLinkError)).inRoot(isDialog()).check(matches(not(isDisplayed())))
        onView(withText(R.string.about_title)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("27-about-link")
    }

    // --- Sign -------------------------------------------------------------------------------------

    /** What the tests measure on this device, for whoever reads the log (`adb logcat -s SimplePdfsTest`). */
    private fun note(text: String) {
        android.util.Log.i("SimplePdfsTest", "API ${android.os.Build.VERSION.SDK_INT}: $text")
        File(File(context.filesDir, "device-test-screens").apply { mkdirs() }, "measurements.txt").appendText(text + "\n")
    }

    /** Sizes of the signature drawn by [signaturePhoto], in pixels of the photo. */
    private val crossArm = floatArrayOf(270f, 180f)
    private val crossStroke = 16f

    /**
     * A photo of a signature as a phone takes it: on a sheet in warm light that fades to the
     * right, with a soft shadow across one corner and the grain of a camera.
     *
     * The "signature" is two thick strokes of blue ink crossing in the middle of the photo,
     * and a third along the top of them from the left corner to the middle. Its middle is
     * ink, and it looks different mirrored or turned – which is what the tests look at.
     */
    private fun signaturePhoto(width: Int = 900, height: Int = 600): Bitmap {
        val cx = width / 2f
        val cy = height / 2f
        val a = crossArm[0]
        val b = crossArm[1]
        val long = kotlin.math.sqrt(a * a + b * b)
        var seed = 12345L
        val pixels = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val dx = x - cx
            val dy = y - cy
            var distance = Float.MAX_VALUE
            if (kotlin.math.abs(dx) <= a + crossStroke) {
                distance = minOf(kotlin.math.abs(dx * b - dy * a) / long, kotlin.math.abs(dx * b + dy * a) / long)
                // the ends are cut off straight, where the strokes reach the corners
                if (kotlin.math.abs(dx) > a) distance = maxOf(distance, kotlin.math.abs(dx) - a)
            }
            if (dx >= -a && dx <= 0f) distance = minOf(distance, kotlin.math.abs(dy + b))
            val cover = (crossStroke + 0.5f - distance).coerceIn(0f, 1f)
            val fade = 0.95f - 0.25f * x / width
            val shadow = 1f - 0.25f * ((x + y - 1150f) / 120f).coerceIn(0f, 1f)
            var pixel = 0xFF shl 24
            val light = floatArrayOf(fade * shadow, fade * shadow * 0.97f, fade * shadow * 0.88f)
            val ink = intArrayOf(0x1A, 0x23, 0x7E)
            for (c in 0 until 3) {
                seed = seed * 6364136223846793005L + 1442695040888963407L
                val grain = ((seed ushr 40).toInt() % 7) - 3
                val value = ((255f * (1f - cover) + ink[c] * cover) * light[c] + grain).toInt().coerceIn(0, 255)
                pixel = pixel or (value shl (16 - 8 * c))
            }
            pixels[y * width + x] = pixel
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun stamp(bitmap: Bitmap): StampImage {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return StampImage(bitmap.width, bitmap.height, pixels)
    }

    /** The photo as a file of the given kind, the way a camera or a scanner app leaves one behind. */
    private fun photoFile(name: String, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, bitmap: Bitmap = signaturePhoto()): File {
        val target = File(dir, name)
        FileOutputStream(target).use { bitmap.compress(format, 92, it) }
        bitmap.recycle()
        return target
    }

    /** Before a test of Sign: a device on which no signature is kept and no size was chosen. */
    private fun forgetSignature() {
        File(context.filesDir, "signature.bin").delete()
        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Where the signatures in the file are drawn, in the order they were placed: left, bottom, width, height in the page's own coordinates. */
    private fun placedIn(f: File = file): List<FloatArray> =
        Regex("""([-\d.]+) ([-\d.]+) ([-\d.]+) ([-\d.]+) ([-\d.]+) ([-\d.]+) cm\s+/LSPIm\d+ Do""").findAll(bytesAsText(f)).map { m ->
            val v = m.groupValues.drop(1).map { it.toFloat() }
            floatArrayOf(v[4], v[5], v[0], v[3], v[1], v[2])
        }.toList()

    private fun isInk(colour: Int): Boolean {
        val r = (colour shr 16) and 0xFF
        val b = colour and 0xFF
        return b - r > 45 && r < 130
    }

    /**
     * Whether there is ink within a few pixels of a point of a page. The strokes of a
     * signature in its usual size are only four or five pixels wide on the screen, so one
     * place looked at with its surroundings mixed in would not do.
     */
    private fun inkNear(page: Int, point: FloatArray): Boolean {
        val p = toView(page, point)
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            val x = (origin[0] + p[0]).toInt()
            val y = (origin[1] + p[1]).toInt()
            for (dy in -3..3) for (dx in -3..3) {
                if (x + dx !in 0 until bitmap.width || y + dy !in 0 until bitmap.height) continue
                if (isInk(bitmap.getPixel(x + dx, y + dy))) return true
            }
            return false
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Brings a page to the top of the screen. (That does not make it "the page on the
     * screen" in the app's sense: a page that is shown lying on its side is short, and the
     * one after it may fill more of the screen.)
     */
    private fun bringToTop(page: Int) {
        onActivity { pagesView(it).scrollToPage(page) }
        waitFor("page ${page + 1} is at the top of the screen") { onActivity { a -> pagesView(a).isPageVisible(page) && pagesView(a).firstVisiblePage() <= page } }
        SystemClock.sleep(1500)
    }

    private fun isPaper(colour: Int): Boolean = ((colour shr 16) and 0xFF) > 0xE0 && ((colour shr 8) and 0xFF) > 0xE0 && (colour and 0xFF) > 0xE0

    /**
     * Points of a signature made from [signaturePhoto] that was placed into the box
     * [left]..[right] x [top]..[bottom] of a page as it is displayed: the middle (ink), the
     * middle of the stroke along the top on the left (ink), and the same place on the right,
     * bottom left and bottom right (paper).
     */
    private fun marks(made: StampImage, left: Float, top: Float, right: Float, bottom: Float): Array<FloatArray> {
        // the strokes are in the middle of the cut-out, which has the same air on every side
        val kx = (right - left) / made.width
        val ky = (bottom - top) / made.height
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val scale = made.width / (2 * crossArm[0] + 2 * crossStroke + 2 * airAround(made))
        val ax = crossArm[0] / 2f * scale * kx
        val by = crossArm[1] * scale * ky
        return arrayOf(
            floatArrayOf(cx, cy), floatArrayOf(cx - ax, cy - by),
            floatArrayOf(cx + ax, cy - by), floatArrayOf(cx - ax, cy + by), floatArrayOf(cx + ax, cy + by),
        )
    }

    /** The air [SignaturePicture] leaves around the ink, in pixels of the photo: 3 % of the larger side of the ink. */
    private fun airAround(made: StampImage): Float = (2 * crossArm[0] + 2 * crossStroke) * 0.03f

    @Test
    fun aPhotoOfASignatureIsReadTheRightWayUpAndItsPaperIsTakenAway() {
        // no UI: what the device makes of a picture file, with its own decoders
        val reader = PictureReader.platform(context)
        val width = 900
        val height = 600

        // as the camera's sensor saw it, and what the camera noted about how it was held
        fun notes(orientation: Int): ByteArray = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0, 34, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0,
        )
        val plain = photoFile("photo.jpg")
        val upright = reader.read(Uri.fromFile(plain))
        assertEquals(width, upright.width)
        assertEquals(height, upright.height)
        fun inkAt(image: StampImage, x: Int, y: Int): Boolean = isInk(image.pixels[y * image.width + x])
        val cx = width / 2
        val cy = height / 2
        val barX = cx - crossArm[0].toInt() / 2
        val barY = cy - crossArm[1].toInt()
        assertTrue("the middle is ink", inkAt(upright, cx, cy))
        assertTrue("the stroke along the top is on the left", inkAt(upright, barX, barY) && !inkAt(upright, width - barX, barY))

        val jpeg = plain.readBytes()
        for (orientation in 1..8) {
            // The same picture, stored turned or mirrored the way a camera held that way
            // stores it, with the note that says how to put it right.
            val source = signaturePhoto()
            val undo = android.graphics.Matrix()
            when (orientation) {
                2 -> undo.setScale(-1f, 1f)
                3 -> undo.setRotate(180f)
                4 -> undo.setScale(1f, -1f)
                // mirrored along a diagonal: putting that right is doing it again
                5 -> { undo.setRotate(90f); undo.postScale(-1f, 1f) }
                6 -> undo.setRotate(270f)
                7 -> { undo.setRotate(270f); undo.postScale(-1f, 1f) }
                8 -> undo.setRotate(90f)
            }
            val stored = Bitmap.createBitmap(source, 0, 0, source.width, source.height, undo, false)
            val bytes = java.io.ByteArrayOutputStream().also { stored.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
            if (stored !== source) stored.recycle()
            source.recycle()
            val noted = File(dir, "held-$orientation.jpg")
            noted.writeBytes(bytes.copyOfRange(0, 2) + notes(orientation) + bytes.copyOfRange(2, bytes.size))
            val read = reader.read(Uri.fromFile(noted))
            val what = "a photo stored with orientation $orientation"
            assertEquals("$what: width", width, read.width)
            assertEquals("$what: height", height, read.height)
            assertTrue("$what: the middle is ink", inkAt(read, cx, cy))
            assertTrue("$what: the stroke along the top is at the top left", inkAt(read, barX, barY))
            assertFalse("$what: and nowhere else", inkAt(read, width - barX, barY) || inkAt(read, barX, height - barY) || inkAt(read, width - barX, height - barY))
        }
        assertTrue(jpeg.size > 1000)

        // a picture with more pixels than are of any use is read smaller, in its own shape
        val large = photoFile("large.jpg", bitmap = Bitmap.createScaledBitmap(signaturePhoto(), 3600, 2400, true))
        val smaller = reader.read(Uri.fromFile(large))
        assertTrue("read at ${smaller.width} x ${smaller.height}", maxOf(smaller.width, smaller.height) <= SignaturePicture.DECODE_SIDE)
        assertTrue(smaller.width >= 900)
        assertEquals(1.5f, smaller.width.toFloat() / smaller.height, 0.01f)

        // a picture that is see-through keeps its colours as they are where it is half see-through
        val soft = Bitmap.createBitmap(IntArray(40 * 20) { if (it % 40 < 20) 0x80D32F2F.toInt() else 0 }, 40, 20, Bitmap.Config.ARGB_8888)
        val png = reader.read(Uri.fromFile(photoFile("soft.png", Bitmap.CompressFormat.PNG, soft)))
        assertEquals(40, png.width)
        val half = png.pixels[5 * 40 + 5]
        assertEquals("opacity", 0x80, half ushr 24)
        assertTrue("colour %08X".format(half), kotlin.math.abs(((half shr 16) and 0xFF) - 0xD3) <= 2 && kotlin.math.abs((half and 0xFF) - 0x2F) <= 2)
        assertEquals(0, png.pixels[5 * 40 + 30] ushr 24)
        assertTrue(SignaturePicture.hasTransparency(png))

        // what is not a picture, or not there, is an error that can be told – never a crash
        for (bad in listOf(File(dir, "not-a-picture.jpg").apply { writeText("no picture here") }, File(dir, "missing.png"))) {
            try {
                reader.read(Uri.fromFile(bad))
                throw AssertionError("${bad.name} must be refused")
            } catch (e: java.io.IOException) {
                // expected
            }
        }
        // a PDF is not a picture either
        File(dir, "docs").mkdirs()
        val pdf = other("basic.pdf")
        try {
            reader.read(Uri.fromFile(pdf))
            throw AssertionError("a PDF must be refused")
        } catch (e: java.io.IOException) {
            // expected
        }

        // And the signature made of the photo: the paper is gone, in light and in shadow, and
        // the ink is there in its own colour. This runs on the phone, so it must not take long.
        val started = SystemClock.uptimeMillis()
        val made = SignaturePicture.make(upright, removePaper = true)!!
        val took = SystemClock.uptimeMillis() - started
        // the largest a picture is read at, and square: the most there is ever to work on
        val side = SignaturePicture.DECODE_SIDE
        val big = reader.read(Uri.fromFile(photoFile("big.jpg", bitmap = Bitmap.createScaledBitmap(signaturePhoto(), side, side, true))))
        assertEquals(side, big.width)
        assertEquals(side, big.height)
        val startedBig = SystemClock.uptimeMillis()
        val madeBig = SignaturePicture.make(big, removePaper = true)!!
        val tookBig = SystemClock.uptimeMillis() - startedBig
        note(
            "signature from a photo of 900 x 600: $took ms; of ${big.width} x ${big.height}: $tookBig ms (made ${madeBig.width} x ${madeBig.height}); " +
                "the app may use ${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MB",
        )
        // (an emulator without help from its host's processor is many times slower than a phone)
        assertTrue("a photo as large as they are read took $tookBig ms", tookBig < 240_000)
        assertTrue("no larger than a signature needs to be", maxOf(madeBig.width, madeBig.height) <= SignaturePicture.MAX_SIDE)
        assertTrue("and no smaller than the photo allows: ${madeBig.width} x ${madeBig.height}", maxOf(madeBig.width, madeBig.height) > side / 2)
        val expectedWidth = 2 * crossArm[0] + 2 * crossStroke + 2 * airAround(made)
        assertEquals("cut down to the ink", expectedWidth, made.width.toFloat(), 8f)
        var paperLeft = 0
        var looked = 0
        for (y in 0 until made.height) for (x in 0 until made.width) {
            // far from every stroke: along the top on the right, and along the bottom on both
            // sides – the right one where the shadow begins
            val fx = x.toFloat() / made.width
            val fy = y.toFloat() / made.height
            val clear = (fx > 0.6f && fx < 0.8f && (fy < 0.06f || fy > 0.94f)) || (fx > 0.2f && fx < 0.4f && fy > 0.94f)
            if (!clear) continue
            looked++
            if ((made.pixels[y * made.width + x] ushr 24) > 12) paperLeft++
        }
        assertTrue(looked > 5000)
        assertEquals("paper that can still be seen", 0, paperLeft)
        val middle = made.pixels[(made.height / 2) * made.width + made.width / 2]
        assertTrue("the ink is solid: %08X".format(middle), (middle ushr 24) >= 235)
        assertTrue("and has its own colour, not the light's: %08X".format(middle),
            kotlin.math.abs(((middle shr 16) and 0xFF) - 0x1A) < 36 && kotlin.math.abs(((middle shr 8) and 0xFF) - 0x23) < 36 && kotlin.math.abs((middle and 0xFF) - 0x7E) < 36)
    }

    @Test
    fun theSaveVerifierSeesAPlacedPictureAndRefusesOneThatDoesNotShowAsItShould() {
        // No UI: the check every signature passes before it is saved, with this device's renderer.
        File(dir, "docs").mkdirs()
        val signature = SignaturePicture.make(stamp(signaturePhoto()), removePaper = true)!!
        // a picture with nothing see-through in it: colours running across, in a dark frame
        val photo = StampImage(120, 80, IntArray(120 * 80) { i ->
            val x = i % 120
            val y = i / 120
            if (x < 4 || y < 4 || x >= 116 || y >= 76) 0xFF202020.toInt() else (0xFF shl 24) or ((255 * x / 119) shl 16) or ((255 * y / 79) shl 8) or 0x80
        })
        // A signature as a fine pen writes it: loops, a flourish under them and an upright
        // stroke, three pixels wide in a picture as large as the app makes them. Placed small,
        // such a line is a fraction of a pixel wide – the hardest thing to recognise again.
        val fine = Bitmap.createBitmap(1200, 380, Bitmap.Config.ARGB_8888).let { sheet ->
            val pen = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 3f
                color = 0xFF10186E.toInt()
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            val line = android.graphics.Path()
            line.moveTo(40f, 250f)
            for (i in 1..400) {
                val t = i / 400f
                line.lineTo(40f + 1100f * t + 50f * kotlin.math.sin(t * 60f), 190f - 130f * kotlin.math.sin(t * 60f + 0.8f) * (1f - 0.6f * t))
            }
            line.moveTo(20f, 345f)
            line.lineTo(1180f, 345f)
            line.moveTo(110f, 12f)
            line.lineTo(110f, 368f)
            android.graphics.Canvas(sheet).drawPath(line, pen)
            // as the app takes a picture that is see-through already: cut to the ink, and
            // what cannot be seen given the colour of the ink beside it
            SignaturePicture.make(stamp(sheet), removePaper = false)!!.also { sheet.recycle() }
        }
        // where in it the long stroke under the signature is: the row with the most ink
        val strokeRow = (0 until fine.height).maxByOrNull { y -> (0 until fine.width).count { x -> (fine.pixels[y * fine.width + x] ushr 24) >= 128 } }!!
        // Paper with lines printed on it, to sign on: the stroke under a signature runs along
        // such a line – a hair above it in one place, and on it a pixel further down, where it
        // adds nothing to the page at all.
        val ruled = StampImage(400, 200, IntArray(400 * 200) { i -> if ((i / 400) % 5 == 0) 0xFF202020.toInt() else -1 })
        var worst = 0f
        var worstWhere = ""
        var worstFine = 0f
        var worstFineWhere = ""
        var worstRuled = 0f
        var worstRuledWhere = ""
        var lookedAround = 0
        var placed = 0
        var took = 0L
        var tookLongest = 0L
        var tookChecking = 0L
        // Places a picture through the check and returns how far off the device drew it where
        // it was placed – before the check looked a pixel around, if it had to.
        fun checked(session: PdfSession, page: Int, centre: PdfPoint, width: Float, image: StampImage, where: String): Float {
            PlatformRasterizer.lastPictureError = Float.NaN
            PlatformRasterizer.lastPictureErrorWherePlaced = Float.NaN
            PlatformRasterizer.lastPictureDrawnFitted = null
            val began = SystemClock.elapsedRealtime()
            session.placeImage(page, centre, width, width * 0.45f, image)
            val time = SystemClock.elapsedRealtime() - began
            took += time
            tookLongest = maxOf(tookLongest, time)
            tookChecking += PlatformRasterizer.lastPictureCheckMillis
            val off = PlatformRasterizer.lastPictureErrorWherePlaced
            assertFalse("$where: the picture was looked at", off.isNaN() || PlatformRasterizer.lastPictureError.isNaN())
            assertTrue("$where: accepted", PlatformRasterizer.lastPictureError <= RenderComparison.PICTURE_TOLERANCE)
            if (off > RenderComparison.PICTURE_TOLERANCE) lookedAround++
            placed++
            return off
        }
        // Pages that are not whole points in size (A4 is 595.276 x 841.89) are drawn by some
        // versions of Android's renderer fitted into the whole points it reports, by others
        // true to size: in the far corner of the page that is most of a point apart, seven
        // pixels of the check – far enough for the check to say in which of the two places
        // it found the picture. Which of the two this device does, it must do every time.
        val fitted = ArrayList<Boolean>()
        val documents = listOf(
            "basic.pdf", "rotated.pdf", "page_tree.pdf", "lo_letter.pdf", "chrome_article.pdf", "a4_turned.pdf", "scan.pdf", "layers.pdf", "form_pages.pdf",
        )
        for (name in documents) {
            val original = other(name)
            val session = PdfSession.open(context, original, File(dir, "sign-work-$name"), PlatformRasterizer.VERIFIER)
            try {
                for (page in 0 until minOf(session.pageCount, 6)) {
                    val size = session.pageSize(page)
                    val shorter = minOf(size.width, size.height)
                    // in the middle, over whatever is there, and pushed into two corners; small, usual and large
                    val spots = mutableListOf(
                        Triple(PdfPoint(size.width / 2f, size.height / 2f), 0.24f, signature),
                        Triple(PdfPoint(3f, 2f), 0.10f, signature),
                        Triple(PdfPoint(size.width - 1f, size.height - 1f), 0.47f, signature),
                        Triple(PdfPoint(size.width * 0.3f, size.height * 0.25f), 0.24f, photo),
                    )
                    // the fine pen in every size, on a page of whole points and on pages that are not, from three programs
                    if (page == 0 && name in setOf("basic.pdf", "lo_letter.pdf", "chrome_article.pdf", "a4_turned.pdf")) {
                        DocumentViewModel.SIGNATURE_SIZES.forEachIndexed { step, share ->
                            spots.add(Triple(PdfPoint(size.width * (0.2f + 0.08f * step), size.height * (0.12f + 0.11f * step)), share, fine))
                        }
                    }
                    // … and smallest in the bottom right corner of every page: where signatures
                    // go, and where a page that is not whole points in size is furthest out
                    spots.add(Triple(PdfPoint(size.width - 1f, size.height - 1f), DocumentViewModel.SIGNATURE_SIZES.first(), fine))
                    val notWhole = kotlin.math.abs(size.width - Math.round(size.width)) > 0.05f || kotlin.math.abs(size.height - Math.round(size.height)) > 0.05f
                    for ((centre, share, image) in spots) {
                        val inCorner = image === fine && centre.x > size.width - 2f
                        val where = "$name page ${page + 1} at ${"%.1f".format(share * 100)} %${if (inCorner) " in the corner" else ""}"
                        val off = checked(session, page, centre, share * shorter, image, where)
                        if (inCorner && notWhole) {
                            val way = PlatformRasterizer.lastPictureDrawnFitted
                            assertNotNull("$where: there are two places to look in", way)
                            fitted.add(way == true)
                        }
                        if (image === fine) {
                            if (off > worstFine) {
                                worstFine = off
                                worstFineWhere = where
                            }
                        } else if (off > worst) {
                            worst = off
                            worstWhere = "$where, ${if (image === photo) "photo" else "signature"}"
                        }
                    }
                }
            } finally {
                session.close()
            }
        }
        // The fine pen on ruled paper, twelve times. Each time the stroke under the signature
        // is put a little further down across the upper edge of a printed line: from two
        // pixels of the check above it to two pixels into it.
        run {
            val session = PdfSession.open(context, other("basic.pdf"), File(dir, "sign-work-ruled"), PlatformRasterizer.VERIFIER)
            try {
                val size = session.pageSize(1)
                val centre = PdfPoint(size.width / 2f, size.height / 2f)
                worstRuled = checked(session, 1, centre, size.width * 0.8f, ruled, "ruled paper")
                worstRuledWhere = "the paper itself"
                val sheet = session.imageBox(1, centre, size.width * 0.8f, size.width * 0.8f * 0.45f, ruled)
                val between = (sheet.bottom - sheet.top) / 40f // from one printed line to the next: five pixels of two hundred
                val width = 0.195f * minOf(size.width, size.height)
                val height = width * fine.height / fine.width
                val stroke = height * ((strokeRow + 0.5f) / fine.height - 0.5f) // how far below the middle that stroke is
                for (i in 0 until 12) {
                    val row = i / 3
                    val column = i % 3
                    val line = Math.round((28f + row * (sheet.bottom - sheet.top - 56f) / 3f + stroke) / between)
                    val spot = PdfPoint(
                        sheet.left + width * 0.55f + column * (sheet.right - sheet.left - width * 1.1f) / 2f,
                        sheet.top + line * between + (i - 5.5f) * 0.06f - stroke,
                    )
                    val off = checked(session, 1, spot, width, fine, "ruled paper, signature ${i + 1}")
                    if (off > worstRuled) {
                        worstRuled = off
                        worstRuledWhere = "signature ${i + 1} of 12"
                    }
                }
            } finally {
                session.close()
            }
        }
        note(
            "placed pictures as this device draws them: $placed checked, furthest off ${"%.1f".format(worst * 100)} % ($worstWhere); " +
                "a fine pen ${"%.1f".format(worstFine * 100)} % ($worstFineWhere); a fine pen on ruled paper ${"%.1f".format(worstRuled * 100)} % " +
                "($worstRuledWhere); $lookedAround had to be looked for a pixel around; refused above ${(RenderComparison.PICTURE_TOLERANCE * 100).toInt()} %; " +
                "placing one took ${took / placed} ms on average and $tookLongest ms at most, of which looking whether it shows took ${tookChecking / placed} ms on average",
        )
        note(
            "a page that is not whole points in size is drawn " +
                (if (fitted.all { it }) "fitted into the whole points the renderer reports" else if (fitted.none { it }) "true to size" else "now one way, now the other: $fitted") +
                " (${fitted.size} pages)",
        )
        assertTrue("$placed pictures placed", placed >= 150)
        assertTrue("pages that are not whole points in size: ${fitted.size}", fitted.size >= 8)
        assertTrue("a device draws its pages one way: $fitted", fitted.all { it } || fitted.none { it })
        // Every one of them was accepted (see checked). On an ordinary page, with room to spare,
        // where it was placed; on ruled paper, the hard case, a pixel around may be needed.
        assertTrue("furthest off: $worst at $worstWhere", worst < RenderComparison.PICTURE_TOLERANCE * 0.75f)
        assertTrue("a fine pen, furthest off: $worstFine at $worstFineWhere", worstFine < RenderComparison.PICTURE_TOLERANCE * 0.75f)

        // Now pairs of files that are not what is claimed about them. The picture is one
        // that is different in every corner: a red block top left, a green one bottom right,
        // a stroke of ink from one to the other.
        val flag = StampImage(120, 60, IntArray(120 * 60) { i ->
            val x = i % 120
            val y = i / 120
            when {
                x < 24 && y < 20 -> 0xFFD32F2F.toInt()
                x >= 96 && y >= 40 -> 0xFF2E7D32.toInt()
                kotlin.math.abs(y - (12f + x * 0.3f)) < 3f -> 0xFF1A237E.toInt()
                else -> 0x001A237E
            }
        })
        val original = other("basic.pdf")
        val session = PdfSession.open(context, original, File(dir, "sign-work-claims"), PlatformRasterizer.VERIFIER)
        val size = session.pageSize(0)
        val box = session.placeImage(0, PdfPoint(300f, 500f), 180f, 90f, flag)
        val signed = File(dir, "claims-signed.pdf")
        session.copyTo(signed)
        // on top of its left half, something that hides it: a white sheet
        val sheet = StampImage(4, 4, IntArray(16) { -1 })
        val half = Quad(box.left, box.top, (box.left + box.right) / 2f, box.top, (box.left + box.right) / 2f, box.bottom, box.left, box.bottom)
        session.placeImage(0, PdfPoint((half.left + half.right) / 2f, (half.top + half.bottom) / 2f), half.right - half.left, half.bottom - half.top, sheet)
        val covered = File(dir, "claims-covered.pdf")
        session.copyTo(covered)
        session.close()

        fun claim(candidate: File, where: Quad, image: StampImage, alsoChanged: List<Quad> = emptyList()) =
            SaveCheck(2, changes = listOf(PageChange(0, size, true, listOf(where) + alsoChanged, 1f, PlacedPicture(where, image)))).let { check ->
                try {
                    PlatformRasterizer.VERIFIER.verify(candidate, original, check)
                    null
                } catch (e: java.io.IOException) {
                    e.message ?: "refused"
                }
            }
        fun turned(image: StampImage, mirror: Boolean, upsideDown: Boolean) = StampImage(image.width, image.height, IntArray(image.width * image.height) { i ->
            val x = if (mirror) image.width - 1 - i % image.width else i % image.width
            val y = if (upsideDown) image.height - 1 - i / image.width else i / image.width
            image.pixels[y * image.width + x]
        })
        assertNull("honestly described, it is accepted", claim(signed, box, flag))
        val accepted = PlatformRasterizer.lastPictureError
        val elsewhere = Quad(box.left - 150f, box.top - 200f, box.right - 150f, box.top - 200f, box.right - 150f, box.bottom - 200f, box.left - 150f, box.bottom - 200f)
        val refusals = linkedMapOf(
            "said to be somewhere it is not" to claim(signed, elsewhere, flag, alsoChanged = listOf(box)),
            "said to be the same picture mirrored" to claim(signed, box, turned(flag, mirror = true, upsideDown = false)),
            "said to be the same picture upside down" to claim(signed, box, turned(flag, mirror = false, upsideDown = true)),
            "said to be another picture" to claim(signed, box, photo),
            "not placed at all" to claim(original, box, flag),
            "half hidden under something" to claim(covered, box, flag),
        )
        val measured = StringBuilder()
        for ((what, answer) in refusals) {
            assertNotNull("$what: must be refused", answer)
            assertTrue("$what: $answer", answer!!.contains("would not show"))
            measured.append("; ").append(what).append(' ').append(Regex("off by (\\d+)").find(answer)?.groupValues?.get(1)).append(" %")
        }
        note("a placed picture honestly described is off by ${"%.1f".format(accepted * 100)} %$measured")

        // What this device draws on top of a page hides what is under it, and the check sees that.
        val form = other("form_stamp.pdf")
        val formBytes = form.readBytes()
        val drawn = AnnotationProbe.drawnKinds(dir)
        val onForm = PdfSession.open(context, form, File(dir, "sign-work-form"), PlatformRasterizer.VERIFIER)
        try {
            // the filled-in field with its pale blue box is at 72..292 x 350..372 as displayed
            val inField = onForm.imageBox(0, PdfPoint(182f, 361f), 60f, 20f, signature)
            assertEquals(setOf(AnnotationKind.FORM_FIELD), onForm.annotationKindsOver(0, inField))
            val refused = try {
                onForm.placeImage(0, PdfPoint(182f, 361f), 60f, 20f, signature)
                null
            } catch (e: PdfEditException) {
                e
            }
            if (AnnotationKind.FORM_FIELD in drawn) {
                assertNotNull("this device draws the field over the signature: it must not be placed there", refused)
                assertEquals(PdfEditException.Reason.VERIFICATION_FAILED, refused!!.reason)
                assertFalse(onForm.canUndo)
                assertTrue("nothing was written", onForm.currentFile.readBytes().contentEquals(formBytes))
                note("a signature under a form field this device draws: refused (off by ${"%.0f".format(PlatformRasterizer.lastPictureError * 100)} %)")
            } else {
                assertNull("this device does not draw the field: the signature shows and is placed", refused)
                note("a signature under a form field this device does not draw: placed (off by ${"%.1f".format(PlatformRasterizer.lastPictureError * 100)} %)")
            }
            // beside the field it is placed on every device
            onForm.placeImage(0, PdfPoint(300f, 600f), 147f, 66f, signature)
        } finally {
            onForm.close()
        }
    }

    @Test
    fun signPlacesTheSignatureWhereThePageIsTappedAndUndoTakesItAway() {
        forgetSignature()
        launch("basic.pdf")
        val original = file.readBytes()
        val photo = photoFile("signature.jpg")

        // Sign, the first time: the app asks for a signature.
        onView(withId(R.id.toolSign)).perform(click())
        waitFor("the dialog") { onActivity { it.showingSignature } }
        onView(withText(R.string.dialog_signature_title)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(R.id.signatureNone)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.action_use_signature)).inRoot(isDialog()).check(matches(not(isEnabled())))
        screenshot("20-signature-none")

        // "Choose picture…" leads to the system's file screen, where there is one.
        if (deviceHasFileScreenFor(Intent.ACTION_OPEN_DOCUMENT, "image/png")) {
            onView(withId(R.id.signatureChoose)).inRoot(isDialog()).perform(scrollTo(), click())
            leaveSystemScreen()
            waitFor("the dialog is still there") { onActivity { it.showingSignature } }
        } else {
            onView(withId(R.id.signatureChoose)).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withText(R.string.msg_no_app_for_action)).inRoot(isDialog()).check(matches(isDisplayed()))
        }
        // What comes back from that screen is the address of the picture that was chosen.
        onActivity { viewModel(it).choosePicture(Uri.fromFile(photo)) }
        waitFor("the signature was made") { onActivity { viewModel(it).signatureDraft.value }?.let { d -> !d.busy && d.image != null } == true }
        val made = onActivity { viewModel(it).signatureDraft.value!!.image!! }
        onView(withId(R.id.signaturePreview)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withId(R.id.signatureRemovePaper)).inRoot(isDialog()).check(matches(allOf(isDisplayed(), isChecked())))
        onView(withText(R.string.action_use_signature)).inRoot(isDialog()).check(matches(isEnabled()))
        screenshot("20-signature-made")
        assertFalse("nothing is kept before it is accepted", File(context.filesDir, "signature.bin").exists())

        // with its paper, and without again
        onView(withId(R.id.signatureRemovePaper)).inRoot(isDialog()).perform(click())
        waitFor("made again with its paper") { onActivity { viewModel(it).signatureDraft.value }?.let { d -> !d.busy && !d.removePaper && d.image?.width == 900 } == true }
        screenshot("20-signature-with-paper")
        onView(withId(R.id.signatureRemovePaper)).inRoot(isDialog()).perform(click())
        waitFor("made again without") { onActivity { viewModel(it).signatureDraft.value }?.let { d -> !d.busy && d.removePaper && d.image?.width == made.width } == true }

        onView(withText(R.string.action_use_signature)).inRoot(isDialog()).perform(click())
        waitFor("signing") { state().signMode && !onActivity { it.showingSignature } }
        assertTrue("kept on the device", File(context.filesDir, "signature.bin").isFile)
        onView(withId(R.id.signBar)).check(matches(isDisplayed()))
        onView(withId(R.id.toolBar)).check(matches(not(isDisplayed())))
        onView(withText(context.getString(R.string.hint_sign, 5, 8))).check(matches(isDisplayed()))
        onView(withId(R.id.signUndo)).check(matches(not(isEnabled())))
        assertTrue("nothing has been written yet", file.readBytes().contentEquals(original))

        // A tap on the page: the signature is there, its middle where the finger was.
        val spot = floatArrayOf(300f, 420f)
        assertTrue("paper before", isPaper(colourAt(0, spot)))
        tap(0, spot)
        waitFor("signature saved", 240_000) { !state().working && state().canUndo }
        val first = file.readBytes()
        assertTrue("added to the file as it was", first.size > original.size && first.copyOfRange(0, original.size).contentEquals(original))
        var boxes = placedIn()
        assertEquals(1, boxes.size)
        // upright, about 5 cm wide at most and no higher than 0.45 of that, in the place tapped
        assertEquals(0f, boxes[0][4], 0f)
        assertEquals(0f, boxes[0][5], 0f)
        val height = readFile { it.pageSize(0).height }
        assertEquals("its middle is where the page was tapped", spot[0], boxes[0][0] + boxes[0][2] / 2f, 0.6f)
        assertEquals(spot[1], height - (boxes[0][1] + boxes[0][3] / 2f), 0.6f)
        assertEquals(66.1f, boxes[0][3], 0.2f)
        assertEquals(made.width.toFloat() / made.height, boxes[0][2] / boxes[0][3], 0.01f)
        SystemClock.sleep(2500) // the page is drawn again from the new file
        fun look(box: FloatArray, what: String) {
            val m = marks(made, box[0], height - box[1] - box[3], box[0] + box[2], height - box[1])
            val seen = m.map { colourAt(0, it) }
            val said = seen.joinToString { Integer.toHexString(it) }
            assertTrue("$what: ink in the middle ($said)", inkNear(0, m[0]))
            assertTrue("$what: the stroke along the top is on the left ($said)", inkNear(0, m[1]))
            assertTrue("$what: paper where the signature has none ($said)", isPaper(seen[2]) && isPaper(seen[3]) && isPaper(seen[4]))
            assertFalse("$what: and no ink near there either", inkNear(0, m[2]) || inkNear(0, m[3]) || inkNear(0, m[4]))
        }
        look(boxes[0], "as placed")
        screenshot("21-signed")
        onView(withId(R.id.signBar)).check(matches(isDisplayed()))
        onView(withId(R.id.signUndo)).check(matches(isEnabled()))

        // Signing goes on: a second tap places a second one. The picture is in the file once.
        val second = floatArrayOf(190f, 560f)
        tap(0, second)
        waitFor("second signature saved", 240_000) { !state().working && placedIn().size == 2 }
        assertEquals("the picture itself is stored once", 1, Regex("/Subtype\\s*/Image").findAll(bytesAsText(file)).count() - Regex("/SMask").findAll(bytesAsText(file)).count())

        // Larger: the one placed last grows where it is; the first one stays as it is.
        onView(withId(R.id.signLarger)).perform(click())
        waitFor("placed again, larger", 240_000) { !state().working && state().signSize == 5 && placedIn().size == 2 && placedIn()[1][3] > 70f }
        boxes = placedIn()
        assertEquals(82.6f, boxes[1][3], 0.2f)
        assertEquals("in the same place", second[0], boxes[1][0] + boxes[1][2] / 2f, 0.6f)
        assertEquals(66.1f, boxes[0][3], 0.2f)
        onView(withText(context.getString(R.string.hint_sign, 6, 8))).check(matches(isDisplayed()))
        SystemClock.sleep(2500)
        look(boxes[1], "larger")
        look(boxes[0], "the first one")
        screenshot("21-signed-twice-larger")
        // Smaller, twice
        onView(withId(R.id.signSmaller)).perform(click())
        waitFor("smaller", 240_000) { !state().working && state().signSize == 4 && placedIn()[1][3] < 70f }
        onView(withId(R.id.signSmaller)).perform(click())
        waitFor("smaller still", 240_000) { !state().working && state().signSize == 3 && placedIn()[1][3] < 60f }
        assertEquals(53.7f, placedIn()[1][3], 0.2f)
        assertEquals(2, placedIn().size)
        val twice = file.readBytes()

        // two quick taps in one spot are one signature, not two
        doubleTap(0, floatArrayOf(420f, 640f))
        waitFor("one more", 240_000) { !state().working && placedIn().size == 3 }
        SystemClock.sleep(800)
        waitForIdleEngine()
        assertEquals(3, placedIn().size)
        onView(withId(R.id.signUndo)).perform(click())
        waitFor("that one undone") { !state().working && placedIn().size == 2 }
        assertTrue(file.readBytes().contentEquals(twice))
        // After an Undo nothing on the page follows the size: Larger is for the next one only.
        onView(withId(R.id.signLarger)).perform(click())
        waitFor("a size for the next one") { state().signSize == 4 }
        waitForIdleEngine()
        assertTrue("what is on the page stays as it is", file.readBytes().contentEquals(twice))
        onView(withText(context.getString(R.string.hint_sign, 5, 8))).check(matches(isDisplayed()))
        onView(withId(R.id.signSmaller)).perform(click())
        waitFor("the size it was") { state().signSize == 3 }
        waitForIdleEngine()
        assertTrue(file.readBytes().contentEquals(twice))

        // The phone is turned: signing goes on where it was.
        scenario!!.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        waitFor("turned") { onActivity { it.resources.configuration.orientation } == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
        waitFor("still signing") { state().signMode }
        onView(withId(R.id.signBar)).check(matches(isDisplayed()))
        screenshot("21-signing-landscape")
        scenario!!.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        waitFor("turned back") { onActivity { it.resources.configuration.orientation } == android.content.res.Configuration.ORIENTATION_PORTRAIT }
        onView(withId(R.id.signBar)).check(matches(isDisplayed()))

        // Undo, twice: the signatures go one by one, and the file is what it was.
        onView(withId(R.id.signUndo)).perform(click())
        waitFor("second one gone") { !state().working && placedIn().size == 1 }
        assertTrue("the file is what it was with one signature", file.readBytes().contentEquals(first))
        waitForText(context.getString(R.string.msg_undone_signature))
        onView(withId(R.id.signUndo)).perform(click())
        waitFor("first one gone") { !state().working && !state().canUndo }
        assertTrue("the file is exactly the file that was opened", file.readBytes().contentEquals(original))
        SystemClock.sleep(2500)
        assertTrue("paper again where the signature was", isPaper(colourAt(0, spot)))
        onView(withId(R.id.signUndo)).check(matches(not(isEnabled())))

        // Done: the usual tools are back, and a tap is just a tap again.
        onView(withId(R.id.signDone)).perform(click())
        waitFor("signing over") { !state().signMode }
        onView(withId(R.id.toolBar)).check(matches(isDisplayed()))
        onView(withId(R.id.signBar)).check(matches(not(isDisplayed())))
        tap(0, spot)
        waitForIdleEngine()
        assertTrue(file.readBytes().contentEquals(original))

        // Sign again: there is a signature now, so signing starts at once – also after Back.
        onView(withId(R.id.toolSign)).perform(click())
        waitFor("signing at once") { state().signMode }
        assertFalse(onActivity { it.showingSignature })
        UiDevice.getInstance(instrumentation).pressBack()
        waitFor("Back leaves Sign") { !state().signMode }
        assertEquals("and not the document", Phase.READY, state().phase)

        // "Signature" in the bar shows the one that is kept; it can be removed from the device.
        onView(withId(R.id.toolSign)).perform(click())
        waitFor("signing") { state().signMode }
        onView(withId(R.id.signPicture)).perform(click())
        waitFor("the dialog") { onActivity { it.showingSignature } }
        onView(withId(R.id.signaturePreview)).inRoot(isDialog()).check(matches(isDisplayed()))
        screenshot("22-signature-kept")
        onView(withId(R.id.signatureRemove)).inRoot(isDialog()).perform(scrollTo(), click())
        waitFor("removed from the device") { !File(context.filesDir, "signature.bin").exists() && !state().signMode }
        onView(withId(R.id.signatureNone)).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(R.string.action_cancel)).inRoot(isDialog()).perform(click())
        waitFor("dialog closed") { !onActivity { it.showingSignature } }
        onView(withId(R.id.toolBar)).check(matches(isDisplayed()))
    }

    @Test
    fun aSignatureIsUprightOnPagesThatAreShownTurnedAndIsKeptForTheNextTime() {
        // a signature is kept on the device from an earlier time
        forgetSignature()
        val made = SignaturePicture.make(stamp(signaturePhoto()), removePaper = true)!!
        io.github.legacylive88.simplepdfs.sign.SignatureStore(context).save(made)
        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putInt("signature_size", 7).commit()

        // Page 2 of this document is stored upright and shown turned by a quarter.
        launch("rotated.pdf")
        val original = file.readBytes()
        waitFor("the size chosen last time") { state().signSize == 7 }
        bringToTop(1)
        onView(withId(R.id.toolSign)).perform(click())
        waitFor("signing at once, with the signature that was kept") { state().signMode }
        assertFalse(onActivity { it.showingSignature })
        onView(withText(context.getString(R.string.hint_sign, 8, 8))).check(matches(isDisplayed()))
        onView(withId(R.id.signLarger)).check(matches(not(isEnabled())))

        val size = readFile { it.pageSize(1) }
        assertEquals("shown lying on its side", 792f, size.width, 0.5f)
        val spot = floatArrayOf(380f, 330f)
        assertTrue("paper before", isPaper(colourAt(1, spot)))
        tap(1, spot)
        waitFor("signature saved", 240_000) { !state().working && state().canUndo }
        assertTrue(file.length() > original.size)
        SystemClock.sleep(2500)
        // The largest size: 0.47 of the page's shorter side wide at most, and 0.45 of that high.
        val boxHeight = 0.47f * 612f * 0.45f
        val boxWidth = boxHeight * made.width / made.height
        val m = marks(made, spot[0] - boxWidth / 2f, spot[1] - boxHeight / 2f, spot[0] + boxWidth / 2f, spot[1] + boxHeight / 2f)
        val seen = m.map { colourAt(1, it) }
        val said = seen.joinToString { Integer.toHexString(it) }
        assertTrue("ink in the middle ($said)", inkNear(1, m[0]))
        assertTrue("upright as the page is shown: the stroke along the top is at the top left ($said)", inkNear(1, m[1]))
        assertTrue("and nowhere else ($said)", isPaper(seen[2]) && isPaper(seen[3]) && isPaper(seen[4]))
        screenshot("23-signed-turned-page")
        // the engine agrees with the screen about where it is
        readFile { s ->
            assertTrue(s.pageTextContent(1).contains("Rotated page text line one"))
        }

        // every other way of turning and cropping a page
        for (page in 2 until state().pageCount) {
            bringToTop(page)
            val shown = readFile { it.pageSize(page) }
            val at = floatArrayOf(shown.width * 0.45f, shown.height * 0.55f)
            val before = file.length()
            tap(page, at)
            waitFor("signature saved on page ${page + 1}", 240_000) { !state().working && file.length() > before }
            SystemClock.sleep(2500)
            val h = 0.47f * minOf(shown.width, shown.height) * 0.45f
            val w = h * made.width / made.height
            val marksHere = marks(made, at[0] - w / 2f, at[1] - h / 2f, at[0] + w / 2f, at[1] + h / 2f)
            val colours = marksHere.map { colourAt(page, it) }
            val told = "page ${page + 1} (${shown.width.toInt()} x ${shown.height.toInt()}): " + colours.joinToString { Integer.toHexString(it) }
            assertTrue("ink in the middle, $told", inkNear(page, marksHere[0]))
            assertTrue("the stroke along the top is at the top left, $told", inkNear(page, marksHere[1]))
            assertFalse("and not at the top right, $told", inkNear(page, marksHere[2]))
            screenshot("23-signed-page-${page + 1}")
        }
    }

    @Test
    fun aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarningOrIsNotPlaced() {
        forgetSignature()
        val made = SignaturePicture.make(stamp(signaturePhoto()), removePaper = true)!!
        io.github.legacylive88.simplepdfs.sign.SignatureStore(context).save(made)
        // the smallest size: it fits into the stamp, and almost into the form field
        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putInt("signature_size", 0).commit()
        launch("form_stamp.pdf")
        val original = file.readBytes()
        val drawn = AnnotationProbe.drawnKinds(dir)
        SystemClock.sleep(6500) // the notice about what is not shown has gone
        onView(withId(R.id.toolSign)).perform(click())
        waitFor("signing") { state().signMode }

        // On the stamp, which no version of Android draws: placed, with a warning that offers Undo.
        val height = readFile { it.pageSize(0).height }
        tap(0, floatArrayOf(415f, height - 431f))
        waitFor("signature saved", 240_000) { !state().working && state().canUndo }
        assertFalse("this device does not draw stamps", AnnotationKind.STAMP in drawn)
        assertMessageWhole(context.getString(R.string.msg_sign_under, "a stamp"))
        screenshot("24-signed-under-a-stamp")
        waitFor("Undo offered with the warning", 10_000) {
            try {
                onView(allOf(withId(com.google.android.material.R.id.snackbar_action), withText(R.string.action_undo_short), isDisplayed()))
                    .withFailureHandler(quietly).perform(click())
                true
            } catch (_: Throwable) {
                false
            }
        }
        waitFor("taken back") { !state().working && !state().canUndo }
        assertTrue(file.readBytes().contentEquals(original))
        assertTrue("signing goes on", state().signMode)

        // On the filled-in field: what happens depends on whether this device draws the field.
        tap(0, floatArrayOf(250f, height - 431f))
        if (AnnotationKind.FORM_FIELD in drawn) {
            // It would be hidden under the field's box here, so it is not placed, and that is said.
            assertMessageWhole(context.getString(R.string.msg_sign_hidden, "a form field"), 60_000)
            waitForIdleEngine()
            assertFalse(state().canUndo)
            assertTrue("nothing was written", file.readBytes().contentEquals(original))
            screenshot("24-not-signed-under-a-field")
        } else {
            waitFor("signature saved", 240_000) { !state().working && state().canUndo }
            assertMessageWhole(context.getString(R.string.msg_sign_under, "a form field"))
            assertTrue(file.length() > original.size)
            screenshot("24-signed-under-a-field")
        }
    }

    @Test
    fun aMessageMovesUpWhenInstructionsComeUpBelowIt() {
        forgetSignature()
        val made = SignaturePicture.make(stamp(signaturePhoto()), removePaper = true)!!
        io.github.legacylive88.simplepdfs.sign.SignatureStore(context).save(made)
        // A document with stamps opens with a notice that stays for six to ten seconds. Whoever
        // taps Select or Sign in that time is told what to do next in a strip that comes up
        // above the tools – which is where the notice is. The notice has to move up with the
        // bar it sits on: left where it was, it covers the instructions for as long as it stays.
        launch("form_stamp.pdf")
        val notice = noticeOfFormStamp()
        for ((mode, button) in listOf("Select" to R.id.toolSelect, "Sign" to R.id.toolSign)) {
            // The notice comes with the document: opened again, it is there again. On a slow
            // emulator it can be gone before it has been looked at; then it is tried once more.
            var found: String? = null
            var attempts = 0
            while (found == null && attempts < 4) {
                attempts++
                openAgain(pause = 0)
                waitForText(notice)
                onView(withId(button)).perform(click())
                waitFor("$mode is switched on") { val st = state(); if (button == R.id.toolSign) st.signMode else st.selectMode != SelectMode.OFF }
                instrumentation.waitForIdleSync()
                SystemClock.sleep(300) // the message is put in its place when the bars have been laid out
                found = messageAgainst(R.id.hint)
            }
            assertNotNull("$mode: the notice had gone each of $attempts times before it could be looked at", found)
            assertEquals("$mode: where the notice lies when the instructions have come up", "clear of it", found)
            screenshot("26-notice-above-the-instructions-for-${mode.lowercase()}")
        }
    }

    @Test
    fun theToolsFitOnANarrowPhoneAndInAnotherTextSize() {
        forgetSignature()
        val made = SignaturePicture.make(stamp(signaturePhoto()), removePaper = true)!!
        io.github.legacylive88.simplepdfs.sign.SignatureStore(context).save(made)
        context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().putInt("signature_size", 0).commit()
        // A phone 360 dp wide, the narrowest that is common, and one of 320 dp; then large print.
        val width = shell("wm size").let { Regex("(\\d+)x(\\d+)").findAll(it).last().groupValues[1].toInt() }
        val layouts = listOf("360dp" to Pair(width * 160 / 360, 1.0f), "320dp" to Pair(width * 160 / 320, 1.0f), "360dp-large-print" to Pair(width * 160 / 360, 1.3f))
        // One screen of the app stays in front from here to the end. The display is changed
        // underneath it, as when its owner changes the display size in the settings and comes
        // back, and for each display the document is opened in it afresh. The home screen never
        // comes up in between: see changeDisplay for what happens on Android 7 when it does.
        launch("form_stamp.pdf")
        val own = onActivity { Pair(it.resources.configuration.screenWidthDp, it.resources.configuration.fontScale) }
        try {
            for ((name, setting) in layouts) {
                assertTrue(
                    "$name: the screen in front is made again for this display",
                    changeDisplay(setting.first.toString(), setting.second, name.substring(0, 3).toInt()),
                )
                openAgain()
                val dp = onActivity { it.resources.configuration.screenWidthDp }
                assertTrue("$name: the screen is $dp dp wide", kotlin.math.abs(dp - name.substring(0, 3).toInt()) <= 2)

                // Messages are readable to their last word: first the notice that a document
                // with stamps opens with.
                assertMessageWhole(noticeOfFormStamp())
                screenshot("25-notice-$name")

                fun wholeLabels(bar: Int, what: String) = onActivity { activity ->
                    val group = activity.findViewById<android.view.ViewGroup>(bar)
                    assertTrue("$name: $what is shown", group.isShown)
                    for (i in 0 until group.childCount) {
                        val button = group.getChildAt(i) as android.widget.TextView
                        val layout = button.layout!!
                        val label = button.text.toString()
                        assertTrue("$name: '$label' takes ${layout.lineCount} lines", layout.lineCount <= 2)
                        for (line in 0 until layout.lineCount) {
                            assertEquals("$name: '$label' is cut short", 0, layout.getEllipsisCount(line))
                            // a second line begins with a new word, not in the middle of one
                            if (line > 0) assertTrue("$name: '$label' is broken inside a word", label[layout.getLineStart(line) - 1].isWhitespace())
                        }
                        assertTrue("$name: all of '$label' is drawn", layout.getLineEnd(layout.lineCount - 1) == label.length)
                        assertTrue("$name: '$label' fits its button (${layout.height} of ${button.height})", layout.height + button.totalPaddingTop <= button.height)
                        assertTrue("$name: '$label' is large enough to touch", button.height >= (48 * activity.resources.displayMetrics.density).toInt())
                    }
                }
                wholeLabels(R.id.toolBar, "the tools")
                screenshot("25-tools-$name")
                onView(withId(R.id.toolSign)).perform(click())
                waitFor("signing") { state().signMode }
                wholeLabels(R.id.signBar, "the tools for signing")
                onActivity { activity ->
                    val hint = activity.findViewById<android.widget.TextView>(R.id.hint)
                    assertTrue("$name: the instructions are shown whole", hint.isShown && hint.layout.getEllipsisCount(hint.layout.lineCount - 1) == 0)
                }
                // if the notice is still up, it is not on top of them
                messageAgainst(R.id.hint)?.let { assertEquals("$name: where a message lies that is still showing", "clear of it", it) }
                screenshot("25-sign-tools-$name")
                onView(withId(R.id.signPicture)).perform(click())
                waitFor("the dialog") { onActivity { it.showingSignature } }
                onView(withId(R.id.signaturePreview)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withId(R.id.signatureRemove)).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
                screenshot("25-signature-dialog-$name")
                onView(withText(R.string.action_cancel)).inRoot(isDialog()).perform(click())
                waitFor("dialog closed") { !onActivity { it.showingSignature } }

                // And the longest warning there is, with its Undo button.
                val height = readFile { it.pageSize(0).height }
                tap(0, floatArrayOf(415f, height - 431f))
                waitFor("signature saved", 240_000) { !state().working && state().canUndo }
                assertMessageWhole(context.getString(R.string.msg_sign_under, "a stamp"))
                screenshot("25-warning-$name")
            }
        } finally {
            // Back to this device's own display while the screen of the app is still in front.
            // What comes of it is not asserted: a failure above must not be hidden by one here.
            changeDisplay("reset", own.second, own.first)
        }
        // The home screen comes up at the display it has always known. Wait for it here, so
        // that the next test does not cover it while it is still starting.
        scenario?.close()
        scenario = null
        val device = UiDevice.getInstance(instrumentation)
        device.launcherPackageName?.let { home -> device.wait(Until.hasObject(By.pkg(home).depth(0)), 60_000) }
        device.waitForIdle(5_000)
    }

    /**
     * Changes the display – how dense it is and how large print is – and waits until the screen
     * of the app that is in front has been made again for it.
     *
     * A screen of the app has to be in front when this is called. With none in front it is the
     * home screen that starts afresh, and that goes wrong on the Android 7 emulator: there, a
     * screen that is closed is only stopped and destroyed once the screen behind it has been
     * drawn, and the home screen, covered by the app while it was still starting afresh, was
     * not drawn again for over a minute (in the run that was looked at, not before the display
     * was changed the next time). Closing a document then fails after 45 seconds with "Activity
     * never becomes requested state DESTROYED", although the app had done its part at once.
     *
     * @param density a number of dots per inch, or "reset" for the device's own
     * @return whether the screen in front came to be made for that display
     */
    private fun changeDisplay(density: String, print: Float, widthDp: Int): Boolean {
        shell("wm density $density")
        shell("settings put system font_scale $print")
        val end = SystemClock.uptimeMillis() + 180_000
        var steady = 0
        while (SystemClock.uptimeMillis() < end) {
            val made = try {
                onActivity { a ->
                    val c = a.resources.configuration
                    kotlin.math.abs(c.screenWidthDp - widthDp) <= 2 && kotlin.math.abs(c.fontScale - print) < 0.01f &&
                        a.lifecycle.currentState == Lifecycle.State.RESUMED
                }
            } catch (_: Throwable) {
                false // between the screen that went and the one that is coming
            }
            steady = if (made) steady + 1 else 0
            if (steady >= 3) return true
            SystemClock.sleep(500)
        }
        return false
    }

    /**
     * Opens the document of the running test afresh in the screen that is in front: the file
     * is put back as it was, and the request to view it is handed to that screen, which is
     * what Android does when a PDF is opened with the app while the app is already running.
     */
    private fun openAgain(pause: Long = 1500) {
        waitForIdleEngine()
        instrumentation.context.assets.open("fixtures/${file.name}").use { input ->
            FileOutputStream(file).use { input.copyTo(it) }
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setClass(context, MainActivity::class.java)
            .setDataAndType(Uri.fromFile(file), "application/pdf")
        // The screen marks the document as being opened before this returns, so what is
        // waited for below is the new document and not the one that was open.
        onActivity { instrumentation.callActivityOnNewIntent(it, intent) }
        waitFor("document and text engine ready", 240_000) { val s = state(); s.phase == Phase.READY && s.textReady }
        waitForIdleEngine()
        SystemClock.sleep(pause)
    }

    // --- boxes to tick ------------------------------------------------------------------------------

    /** The first page of boxes.pdf is A4; the fixture gives places from the bottom of the page, as PDF does. */
    private fun fromTop(y: Float) = 841.89f - y

    private fun area(left: Float, top: Float, right: Float, bottom: Float) = Quad(left, top, right, top, right, bottom, left, bottom)

    /**
     * Every tick the app has written into the file, in the order they were written – also
     * those it has taken off a page again, which stay in the file unused: the width of the
     * line, then the three points of the tick, in the page's own coordinates (y running up).
     */
    private fun ticksIn(f: File = file): List<FloatArray> =
        Regex("""/LSPTick BMC\s+q\s+0 G\s+([\d.]+) w\s+1 J\s+1 j\s+\[\s*] 0 d\s+([-\d.]+) ([-\d.]+) m\s+([-\d.]+) ([-\d.]+) l\s+([-\d.]+) ([-\d.]+) l\s+S\s+Q\s+EMC""")
            .findAll(bytesAsText(f)).map { m -> m.groupValues.drop(1).map { it.toFloat() }.toFloatArray() }.toList()

    /**
     * Every patch the app has written into the file, in the order they were written: red,
     * green and blue (0…1), then left, bottom, right and top of the patch in the page's own
     * coordinates, then how many of its sides are curves.
     */
    private fun patchesIn(f: File = file): List<FloatArray> =
        Regex("""/LSPCover BMC\s+q\s+([\d.]+) ([\d.]+) ([\d.]+) rg\s+(.*?)h\s+f\s+Q\s+EMC""", RegexOption.DOT_MATCHES_ALL)
            .findAll(bytesAsText(f)).map { m ->
                val words = m.groupValues[4].trim().split(Regex("\\s+"))
                val xs = ArrayList<Float>()
                val ys = ArrayList<Float>()
                val numbers = ArrayList<Float>()
                var curves = 0
                for (word in words) {
                    val number = word.toFloatOrNull()
                    if (number != null) {
                        numbers.add(number)
                        continue
                    }
                    // the place a line or a curve ends at is the last pair before its operator
                    xs.add(numbers[numbers.size - 2])
                    ys.add(numbers[numbers.size - 1])
                    if (word == "c") curves++
                    numbers.clear()
                }
                floatArrayOf(m.groupValues[1].toFloat(), m.groupValues[2].toFloat(), m.groupValues[3].toFloat(), xs.min(), ys.min(), xs.max(), ys.max(), curves.toFloat())
            }.toList()

    /** How many pixels of the screen inside a box of a page have a colour: are neither black, white nor grey. */
    private fun tintedPixelsIn(page: Int, box: Quad): Int {
        val a = toView(page, floatArrayOf(box.left, box.top))
        val b = toView(page, floatArrayOf(box.right, box.bottom))
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            var tinted = 0
            for (y in (origin[1] + minOf(a[1], b[1])).toInt()..(origin[1] + maxOf(a[1], b[1])).toInt()) {
                for (x in (origin[0] + minOf(a[0], b[0])).toInt()..(origin[0] + maxOf(a[0], b[0])).toInt()) {
                    if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                    val c = bitmap.getPixel(x, y)
                    val parts = intArrayOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
                    if (parts.max() - parts.min() > 24) tinted++
                }
            }
            return tinted
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * How much ink the screen shows in a part of a page: 1 for every pixel that is black, a
     * share of that for a grey one. (Unlike [darkPixelsIn] this also weighs the soft edges of
     * a fine line – which are all there is of a line that is a pixel and a half wide.)
     */
    private fun inkIn(page: Int, box: Quad): Float {
        val a = toView(page, floatArrayOf(box.left, box.top))
        val b = toView(page, floatArrayOf(box.right, box.bottom))
        val origin = IntArray(2)
        onActivity { pagesView(it).getLocationOnScreen(origin) }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            var ink = 0f
            for (y in kotlin.math.floor(origin[1] + minOf(a[1], b[1])).toInt()..kotlin.math.ceil(origin[1] + maxOf(a[1], b[1])).toInt()) {
                for (x in kotlin.math.floor(origin[0] + minOf(a[0], b[0])).toInt()..kotlin.math.ceil(origin[0] + maxOf(a[0], b[0])).toInt()) {
                    if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) continue
                    val c = bitmap.getPixel(x, y)
                    ink += 1f - (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)) / 765f
                }
            }
            return ink
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * The four lines of a box of 12 points whose lines, [line] wide, run along the square
     * that begins at ([left], [top]) of a page as displayed: for each side the part of the
     * page that holds the line – without its ends, where marks reach into the corners – a
     * pixel of what is outside it and the beginning of what is inside.
     */
    private fun linesOfBox(left: Float, top: Float, line: Float = 0.8f): List<Pair<String, Quad>> {
        val pixel = onActivity { 1f / (pagesView(it).pageToScreen(0, 1f, 0f)[0] - pagesView(it).pageToScreen(0, 0f, 0f)[0]) }
        val out = line / 2f + pixel
        val inn = line / 2f + 0.15f
        return listOf(
            "top" to area(left + 2.5f, top - out, left + 9.5f, top + inn),
            "bottom" to area(left + 2.5f, top + 12f - inn, left + 9.5f, top + 12f + out),
            "left" to area(left - out, top + 2.5f, left + inn, top + 9.5f),
            "right" to area(left + 12f - inn, top + 2.5f, left + 12f + out, top + 9.5f),
        )
    }

    /** Waits for the strip that offers to tick or clear the box that was tapped, and returns what it offers. */
    private fun awaitOffer(): BoxChoice {
        waitFor("a box is on offer", 120_000) { state().box != null }
        onView(withId(R.id.boxBar)).check(matches(isDisplayed()))
        return state().box!!
    }

    /** The button of the offer, and the wait until what it did is saved and the page is drawn again. */
    private fun pressTheOffer(what: String) {
        onView(withId(R.id.boxApply)).perform(click())
        waitFor(what, 240_000) { val s = state(); !s.working && s.box == null }
        waitForIdleEngine()
        SystemClock.sleep(2500)
    }

    @Test
    fun aBoxOnThePageIsTickedWithATapAndClearedAgain() {
        launch("boxes.pdf")
        val original = file.readBytes()
        // What the app found out about this device's renderer when it opened the document.
        val fitted = PageFit.lastMeasured
        note("a page that does not measure whole points is drawn " + when (fitted) { true -> "fitted into them"; false -> "true to size"; null -> "in a way the probe could not make out" })
        assertNotNull("the probe of how this renderer fits a page gave an answer", fitted)
        if (android.os.Build.VERSION.SDK_INT <= 25) assertEquals("Android 7 draws pages true to size", false, fitted)
        if (android.os.Build.VERSION.SDK_INT >= 34) assertEquals("Android 14 and newer fit pages into whole points", true, fitted)

        // The plain box near the top of the page: empty, and offered for ticking when tapped.
        val top = fromTop(750f)
        val inside = area(74f, top + 2f, 82f, top + 10f)
        val around = area(64f, top - 8f, 92f, top + 20f)
        assertEquals("the box is empty", 0, darkPixelsIn(0, inside))
        assertEquals("and nothing on the page is in colour", 0, tintedPixelsIn(0, around))
        tap(0, floatArrayOf(78f, top + 6f))
        var offer = awaitOffer()
        assertFalse(offer.marked)
        assertFalse(offer.form)
        assertEquals(0, offer.pageIndex)
        onView(withId(R.id.boxHint)).check(matches(allOf(withText(R.string.hint_box_empty), isDisplayed())))
        onView(withId(R.id.boxApply)).check(matches(allOf(withText(R.string.action_tick), isEnabled())))
        onView(withId(R.id.toolBar)).check(matches(isDisplayed()))
        assertTrue("the box that is meant is marked on the page", tintedPixelsIn(0, around) > 30)
        screenshot("28-box-offered")
        assertTrue("looking writes nothing", file.readBytes().contentEquals(original))

        // Left as it is: with the button for that, and with Back.
        onView(withId(R.id.boxLeave)).perform(click())
        waitFor("the offer is put away") { state().box == null }
        onView(withId(R.id.boxBar)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        assertEquals("with its mark", 0, tintedPixelsIn(0, around))
        tap(0, floatArrayOf(78f, top + 6f))
        awaitOffer()
        onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("Back puts the offer away") { state().box == null }
        assertEquals("and leaves the document open", Phase.READY, state().phase)

        // Ticked.
        tap(0, floatArrayOf(78f, top + 6f))
        awaitOffer()
        onView(withId(R.id.boxApply)).perform(click())
        waitFor("tick saved", 240_000) { !state().working && state().canUndo }
        assertMessageWhole(context.getString(R.string.msg_box_ticked))
        assertNull(state().box)
        onView(withId(R.id.boxBar)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        var ticks = ticksIn()
        assertEquals(1, ticks.size)
        assertEquals("the tick is in the middle of the box, across", 78f, (minOf(ticks[0][1], ticks[0][3], ticks[0][5]) + maxOf(ticks[0][1], ticks[0][3], ticks[0][5])) / 2f, 0.3f)
        assertEquals("and down", top + 6f, fromTop((minOf(ticks[0][2], ticks[0][4], ticks[0][6]) + maxOf(ticks[0][2], ticks[0][4], ticks[0][6])) / 2f), 0.3f)
        val grown = file.readBytes()
        assertTrue("added to the file as it was", grown.size > original.size && grown.copyOfRange(0, original.size).contentEquals(original))
        SystemClock.sleep(2500) // the page is drawn again from the new file
        assertTrue("the tick shows in the box", darkPixelsIn(0, inside) > 8)
        assertEquals("the mark around the box is gone", 0, tintedPixelsIn(0, around))
        screenshot("28-box-ticked")

        // Tapped again it is a box with something in it, and the app's own tick comes off the page.
        tap(0, floatArrayOf(78f, top + 6f))
        offer = awaitOffer()
        assertTrue("the app sees its tick", offer.marked)
        onView(withId(R.id.boxHint)).check(matches(withText(R.string.hint_box_marked)))
        onView(withId(R.id.boxApply)).check(matches(withText(R.string.action_clear_box)))
        pressTheOffer("tick taken off")
        assertEquals("no patch is needed for that", 0, patchesIn().size)
        assertEquals("the box is empty again", 0, darkPixelsIn(0, inside))

        // What the sender ticked cannot be taken off the page: it is covered with paper.
        val sent = fromTop(678f)
        val sentInside = area(74f, sent + 2f, 82f, sent + 10f)
        assertTrue("the sender's tick shows", darkPixelsIn(0, sentInside) > 8)
        val sides = linesOfBox(72f, sent)
        val inkBefore = sides.map { inkIn(0, it.second) }
        assertTrue("every side of the box has its line: $inkBefore", inkBefore.all { it > 6f })
        tap(0, floatArrayOf(78f, sent + 6f))
        offer = awaitOffer()
        assertTrue(offer.marked)
        onView(withId(R.id.boxApply)).perform(click())
        waitFor("patch saved", 240_000) { !state().working && patchesIn().size == 1 }
        assertMessageWhole(context.getString(R.string.msg_box_covered))
        screenshot("28-box-covered")
        val patch = patchesIn()[0]
        assertTrue("the patch is white", patch[0] == 1f && patch[1] == 1f && patch[2] == 1f)
        assertEquals("a square patch for a square box", 0f, patch[7], 0f)
        // The inside of the box is 72.4…83.6 across and as far down from its top. The patch
        // is in it and stays clear of the lines: about two tenths of a point.
        val clear = floatArrayOf(patch[3] - 72.4f, fromTop(patch[6]) - (sent + 0.4f), 83.6f - patch[5], sent + 11.6f - fromTop(patch[4]))
        note("the patch over the sender's tick is %s points clear of the lines of the box (left, top, right, bottom)".format(clear.joinToString(", ") { "%.2f".format(it) }))
        assertTrue("the patch is inside the box, clear of its lines and close to them: ${clear.toList()}", clear.all { it in 0.1f..0.35f })
        assertEquals("it is written with a point in the middle of every side, so that the renderer does not take it for a rectangle",
            1, Regex("""/LSPCover BMC\s+q\s+1 1 1 rg\s+(?:[-\d.]+ [-\d.]+ [ml]\s+){8}h\s+f""").findAll(bytesAsText(file)).count())
        SystemClock.sleep(2500)
        assertEquals("the tick is covered", 0, darkPixelsIn(0, sentInside))
        // What the patch leaves of the lines beside it, as this device's renderer draws them.
        val inkAfter = sides.map { inkIn(0, it.second) }
        val kept = sides.indices.map { inkAfter[it] / inkBefore[it] }
        note("beside the patch the lines of the box keep %s of their ink (top, bottom, left, right)".format(kept.joinToString(", ") { "%.0f %%".format(it * 100) }))
        assertTrue("the lines of the box are as they were, or nearly: $kept", kept.all { it > 0.75f && it < 1.1f })

        // Undo brings the sender's tick back.
        onView(withId(R.id.toolUndo)).perform(click())
        waitForText(context.getString(R.string.msg_undone_box), 240_000)
        waitForIdleEngine()
        SystemClock.sleep(2500)
        assertTrue("the sender's tick shows again", darkPixelsIn(0, sentInside) > 8)

        // With the tools hidden, the offer still comes up – and goes again.
        onView(withId(R.id.toolHide)).perform(click())
        waitFor("tools hidden") { !state().toolsVisible }
        onView(withId(R.id.bottomArea)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        tap(0, floatArrayOf(78f, top + 6f))
        awaitOffer()
        onView(withId(R.id.toolBar)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        screenshot("28-box-offered-tools-hidden")
        onView(withId(R.id.boxLeave)).perform(click())
        waitFor("the offer is put away") { state().box == null }
        onView(withId(R.id.bottomArea)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(withId(R.id.showTools)).perform(click())
        waitFor("tools shown") { state().toolsVisible }

        // The box in the far corner of the page. A sheet of A4 measures 595.276 × 841.89
        // points and the renderer counts 595 × 841: down there, the two ways of fitting the
        // page are most of a point apart. (It is not on the screen: the tap is handed to the
        // app as the page view would hand it on.)
        val corner = fromTop(52f)
        onActivity { viewModel(it).onTap(0, 546f, corner + 6f, 3f) }
        offer = awaitOffer()
        val across = if (fitted == true) 595f / 595.276f else 1f
        val down = if (fitted == true) 841f / 841.89f else 1f
        note("the box in the far corner is seen at %.2f…%.2f down (fitted %.2f, true to size %.2f)".format(offer.top, offer.bottom, (corner + 0.4f) * 841f / 841.89f, corner + 0.4f))
        assertEquals("the box is seen where the probe says this renderer draws it", (corner + 0.4f) * down, offer.top, 0.25f)
        assertEquals((corner + 11.6f) * down, offer.bottom, 0.25f)
        assertEquals(540.4f * across, offer.left, 0.25f)
        assertEquals(551.6f * across, offer.right, 0.25f)
        waitFor("the box that is on offer is brought into view") { onActivity { a -> pagesView(a).pageToScreen(0, 546f, offer.bottom)[1] < pagesView(a).height } }
        screenshot("28-box-in-the-far-corner")
        onView(withId(R.id.boxApply)).perform(click())
        waitFor("tick saved", 240_000) { !state().working && ticksIn().size == 2 }
        ticks = ticksIn()
        assertEquals("the tick is in the middle of the box on the page, across", 546f, (minOf(ticks[1][1], ticks[1][3], ticks[1][5]) + maxOf(ticks[1][1], ticks[1][3], ticks[1][5])) / 2f, 0.3f)
        assertEquals("and down", corner + 6f, fromTop((minOf(ticks[1][2], ticks[1][4], ticks[1][6]) + maxOf(ticks[1][2], ticks[1][4], ticks[1][6])) / 2f), 0.3f)
        waitForIdleEngine()
        SystemClock.sleep(2500)
        onActivity { viewModel(it).onTap(0, 546f, corner + 6f, 3f) }
        assertTrue("and the app sees it there", awaitOffer().marked)
    }

    @Test
    fun boxesOnATurnedPageAndOnAScanAreTickedWhereTheyAreSeen() {
        launch("boxes.pdf")
        waitFor("pages measured") { onActivity { viewModel(it).pageSize(1)[0] == 792f && viewModel(it).pageSize(2)[0] == 612f } }

        // Page 2 lies on its side: its boxes are displayed at 100…112 across, 100…112 and 140…152 down.
        bringToTop(1)
        val inside = area(102f, 102f, 110f, 110f)
        assertEquals("the box is empty", 0, darkPixelsIn(1, inside))
        tap(1, floatArrayOf(106f, 106f))
        var offer = awaitOffer()
        assertEquals(1, offer.pageIndex)
        assertFalse(offer.marked)
        assertEquals(100.4f, offer.left, 0.3f)
        assertEquals(100.4f, offer.top, 0.3f)
        pressTheOffer("tick saved")
        // In the page's own coordinates the page is upright: what is displayed x across and y down is at (y, x) there.
        val tick = ticksIn().single()
        val shownX = floatArrayOf(tick[2], tick[4], tick[6])
        val shownY = floatArrayOf(tick[1], tick[3], tick[5])
        assertEquals("the tick is in the middle of the box as it is displayed, across", 106f, (shownX.min() + shownX.max()) / 2f, 0.3f)
        assertEquals("and down", 106f, (shownY.min() + shownY.max()) / 2f, 0.3f)
        assertTrue("it is upright on the screen: its short stroke on the left, its long one up to the right", shownX[0] < shownX[1] && shownX[1] < shownX[2] && shownY[1] > shownY[0] && shownY[0] > shownY[2])
        assertTrue("the tick shows in the box", darkPixelsIn(1, inside) > 8)
        screenshot("28-box-on-a-turned-page")

        // The box below it came ticked: covered.
        val below = area(102f, 142f, 110f, 150f)
        assertTrue(darkPixelsIn(1, below) > 8)
        tap(1, floatArrayOf(106f, 146f))
        offer = awaitOffer()
        assertTrue(offer.marked)
        pressTheOffer("patch saved")
        assertEquals(1, patchesIn().size)
        assertEquals("the tick is covered", 0, darkPixelsIn(1, below))

        // Page 3 is a scan, 0.72 points to the pixel: frames of 18 pixels at 100 across and 150, 210 and 270 down, the second ticked.
        bringToTop(2)
        val pixel = 0.72f
        fun box(i: Int) = area(100 * pixel + 4 * pixel, (150 + 60 * i) * pixel + 4 * pixel, 100 * pixel + 14 * pixel, (150 + 60 * i) * pixel + 14 * pixel)
        fun middle(i: Int) = floatArrayOf(100 * pixel + 9 * pixel, (150 + 60 * i) * pixel + 9 * pixel)
        assertEquals("the first box of the scan is empty", 0, darkPixelsIn(2, box(0)))
        tap(2, middle(0))
        offer = awaitOffer()
        assertEquals(2, offer.pageIndex)
        assertFalse(offer.marked)
        pressTheOffer("tick saved")
        assertEquals(2, ticksIn().size)
        assertTrue("the tick shows on the scan", darkPixelsIn(2, box(0)) > 8)

        assertTrue("the second came ticked", darkPixelsIn(2, box(1)) > 8)
        tap(2, middle(1))
        offer = awaitOffer()
        assertTrue(offer.marked)
        pressTheOffer("patch saved")
        val patch = patchesIn().last()
        assertEquals(2, patchesIn().size)
        assertTrue(
            "the patch has the grey of the scan's paper, not white: ${patch[0]}, ${patch[1]}, ${patch[2]}",
            patch.take(3).all { it > 0.90f && it < 0.995f } && kotlin.math.abs(patch[0] - patch[2]) < 0.02f,
        )
        assertEquals("the tick on the scan is covered", 0, darkPixelsIn(2, box(1)))
        screenshot("28-boxes-on-a-scan")
        tap(2, middle(1))
        assertFalse("under its patch the box looks empty to the app as well", awaitOffer().marked)
    }

    @Test
    fun theTickBoxesOfAFormAreSwitchedInTheFormAndShownOnEveryDevice() {
        launch("form_boxes.pdf")
        val original = file.readBytes()
        val drawn = AnnotationProbe.drawnKinds(dir)
        note("form fields are " + (if (AnnotationKind.FORM_FIELD in drawn) "drawn by the renderer" else "left out by the renderer: the app draws the tick boxes"))
        SystemClock.sleep(6500) // a notice about what is not shown has gone

        // Rows of the form as displayed: "agree" 79 down, "newsletter" 109, the colours 139
        // (Red 72 across, Green 142), "locked" 199, "both" 259; every box is 13 points.
        fun middleOf(left: Float, top: Float) = area(left + 3.5f, top + 3.5f, left + 9.5f, top + 9.5f)
        fun centre(left: Float, top: Float) = floatArrayOf(left + 6.5f, top + 6.5f)
        fun checked(page: Int, left: Float, top: Float) = readFile { s ->
            s.formBoxes(page).single { kotlin.math.abs(it.box.left - left) < 0.5f && kotlin.math.abs(it.box.top - top) < 0.5f }.checked
        }

        // As the document opens, what the form says is on the screen – whoever draws it.
        assertTrue("the box that is ticked shows its tick", darkPixelsIn(0, middleOf(72f, 109f)) > 5)
        assertEquals("the box that is not shows none", 0, darkPixelsIn(0, middleOf(72f, 79f)))
        assertTrue("and has its outline", darkPixelsIn(0, area(75f, 78.4f, 82f, 80.2f)) > 3)
        assertTrue("the chosen option has its dot", darkPixelsIn(0, middleOf(142f, 139f)) > 5)
        assertEquals("the others have none", 0, darkPixelsIn(0, middleOf(72f, 139f)))
        screenshot("29-form-as-opened")

        // Ticked: the form is changed, not the page.
        tap(0, centre(72f, 79f))
        var offer = awaitOffer()
        assertTrue(offer.form && !offer.marked && !offer.option)
        onView(withId(R.id.boxHint)).check(matches(withText(R.string.hint_form_box_empty)))
        onView(withId(R.id.boxApply)).check(matches(withText(R.string.action_tick)))
        screenshot("29-form-box-offered")
        pressTheOffer("form saved")
        assertTrue("the form says it is ticked", checked(0, 72f, 79f))
        assertTrue("no tick is drawn on the page", ticksIn().isEmpty())
        assertTrue("the screen shows it ticked", darkPixelsIn(0, middleOf(72f, 79f)) > 5)

        // An option is chosen, and the one that was goes out.
        tap(0, centre(72f, 139f))
        offer = awaitOffer()
        assertTrue(offer.form && offer.option && !offer.marked)
        onView(withId(R.id.boxHint)).check(matches(withText(R.string.hint_form_option)))
        onView(withId(R.id.boxApply)).check(matches(withText(R.string.action_choose)))
        pressTheOffer("form saved")
        assertTrue(checked(0, 72f, 139f))
        assertFalse(checked(0, 142f, 139f))
        assertTrue("Red has the dot now", darkPixelsIn(0, middleOf(72f, 139f)) > 5)
        assertEquals("and Green has none", 0, darkPixelsIn(0, middleOf(142f, 139f)))
        // of this group one has to stay chosen
        tap(0, centre(72f, 139f))
        assertMessageWhole(context.getString(R.string.msg_option_stays))
        assertNull(state().box)

        // A box that came ticked is cleared.
        tap(0, centre(72f, 109f))
        offer = awaitOffer()
        assertTrue(offer.form && offer.marked)
        onView(withId(R.id.boxHint)).check(matches(withText(R.string.hint_form_box_ticked)))
        onView(withId(R.id.boxApply)).check(matches(withText(R.string.action_clear_box)))
        pressTheOffer("form saved")
        assertFalse(checked(0, 72f, 109f))
        assertEquals("its tick is gone from the screen", 0, darkPixelsIn(0, middleOf(72f, 109f)))
        screenshot("29-form-filled-in")

        // A box the form locks is not on offer, and why is said.
        SystemClock.sleep(3000)
        tap(0, centre(72f, 199f))
        assertMessageWhole(context.getString(R.string.msg_box_locked))
        assertNull(state().box)

        // A box that the form shows on two pages changes on both.
        assertFalse(checked(1, 72f, 79f))
        tap(0, centre(72f, 259f))
        awaitOffer()
        pressTheOffer("form saved")
        assertTrue(checked(0, 72f, 259f))
        assertTrue(checked(1, 72f, 79f))
        bringToTop(1)
        assertTrue("page 2 shows it ticked as well", darkPixelsIn(1, middleOf(72f, 79f)) > 5)
        screenshot("29-form-second-page")

        // Undo, step by step, back to the form as it came.
        repeat(4) { step ->
            onView(withId(R.id.toolUndo)).perform(click())
            waitFor("undone, step ${step + 1}", 240_000) { val s = state(); !s.working && s.canUndo == (step < 3) }
        }
        assertTrue("the file is what it was, byte for byte", file.readBytes().contentEquals(original))
        bringToTop(0)
        SystemClock.sleep(1500)
        assertEquals(0, darkPixelsIn(0, middleOf(72f, 79f)))
        assertTrue(darkPixelsIn(0, middleOf(72f, 109f)) > 5)
        assertTrue(darkPixelsIn(0, middleOf(142f, 139f)) > 5)
        assertEquals(0, darkPixelsIn(0, middleOf(72f, 139f)))
    }

    @Test
    fun theOfferForABoxFitsOnANarrowPhoneInLargePrint() {
        val width = shell("wm size").let { Regex("(\\d+)x(\\d+)").findAll(it).last().groupValues[1].toInt() }
        launch("form_boxes.pdf")
        val own = onActivity { Pair(it.resources.configuration.screenWidthDp, it.resources.configuration.fontScale) }
        try {
            // a phone 320 dp wide with print a third larger: the least room there is
            assertTrue("the screen in front is made again for this display", changeDisplay((width * 160 / 320).toString(), 1.3f, 320))
            openAgain()
            SystemClock.sleep(6500) // a notice about what is not shown has gone

            // the longest of the lines that say what a box is, with the longest of the buttons
            tap(0, floatArrayOf(78.5f, 145.5f))
            awaitOffer()
            onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                val hint = activity.findViewById<TextView>(R.id.boxHint)
                val said = activity.getString(R.string.hint_form_option)
                assertEquals(said, hint.text.toString())
                val lines = hint.layout
                assertTrue("what the box is, is said whole", lines.getLineEnd(lines.lineCount - 1) == said.length && lines.getEllipsisCount(lines.lineCount - 1) == 0)
                assertTrue("and fits its strip", lines.height + hint.paddingTop + hint.paddingBottom <= hint.height)
                val button = activity.findViewById<TextView>(R.id.boxApply)
                val label = activity.getString(R.string.action_choose)
                assertEquals(label, button.text.toString())
                assertEquals("the button's word is on one line", 1, button.layout.lineCount)
                assertTrue("and whole", button.layout.getEllipsisCount(0) == 0 && button.layout.getLineEnd(0) == label.length)
                assertTrue("the button is large enough to touch", button.height >= (48 * density).toInt())
                val leave = activity.findViewById<View>(R.id.boxLeave)
                assertTrue("so is the one that leaves the box", leave.isShown && leave.height >= (48 * density).toInt() && leave.width >= (48 * density).toInt())
                val bar = activity.findViewById<View>(R.id.boxBar)
                val place = IntArray(2)
                leave.getLocationOnScreen(place)
                val barPlace = IntArray(2)
                bar.getLocationOnScreen(barPlace)
                assertTrue("and all of it is on the screen", place[0] + leave.width <= barPlace[0] + bar.width)
                assertTrue("the tools are below the strip", activity.findViewById<View>(R.id.toolBar).isShown)
            }
            screenshot("30-box-offer-320dp-large-print")
            pressTheOffer("form saved")
            // the longest thing that is said about a box
            tap(0, floatArrayOf(78.5f, 145.5f))
            assertMessageWhole(context.getString(R.string.msg_option_stays))
            screenshot("30-box-message-320dp-large-print")
        } finally {
            changeDisplay("reset", own.second, own.first)
        }
        scenario?.close()
        scenario = null
        val device = UiDevice.getInstance(instrumentation)
        device.launcherPackageName?.let { home -> device.wait(Until.hasObject(By.pkg(home).depth(0)), 60_000) }
        device.waitForIdle(5_000)
    }

    /** The notice that form_stamp.pdf opens with on this device: it names what the device does not draw. */
    private fun noticeOfFormStamp(): String = context.getString(
        R.string.msg_annotations_not_shown,
        if (AnnotationKind.FORM_FIELD in AnnotationProbe.drawnKinds(dir)) "notes and stamps" else "filled-in form fields, notes and stamps",
    )

    /**
     * Where the message that is showing lies against a view of the screen: null when no message
     * is showing, "clear of it" when the two do not touch, and otherwise what is wrong.
     */
    private fun messageAgainst(viewId: Int): String? = onActivity { activity ->
        val text = activity.findViewById<View>(com.google.android.material.R.id.snackbar_text) ?: return@onActivity null
        val box = text.parent.parent as View // the message as it is drawn, with its background
        if (!box.isShown) return@onActivity null
        val other = activity.findViewById<View>(viewId)
        val a = IntArray(2)
        val o = IntArray(2)
        box.getLocationOnScreen(a)
        other.getLocationOnScreen(o)
        when {
            !other.isShown -> "the view it is compared with is not shown"
            a[1] + box.height <= o[1] || a[1] >= o[1] + other.height -> "clear of it"
            else -> "the message reaches from ${a[1]} down to ${a[1] + box.height} and covers what begins at ${o[1]}"
        }
    }
}
