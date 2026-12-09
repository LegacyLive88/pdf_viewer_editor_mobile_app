package io.github.legacylive88.simplepdfs

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.PdfSession
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.sign.PictureReader
import io.github.legacylive88.simplepdfs.sign.SignaturePicture
import io.github.legacylive88.simplepdfs.sign.SignatureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import kotlin.math.min

/**
 * "Sign", tested without a device: the real engine, the real making and keeping of the
 * signature and the real file handling. Only the pixel renderer and the reading of the chosen
 * picture are replaced (the device does both). What the user's file contains afterwards is
 * read from it with PDFBox, which shares no code with what is tested.
 */
@RunWith(RobolectricTestRunner::class)
class SigningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private lateinit var vm: DocumentViewModel
    private lateinit var rasterizers: FakeRasterizer.Factory
    private val events = ArrayList<UiEvent>()
    private var collector: Job? = null
    private lateinit var file: File

    /** What the device makes of whatever picture is chosen. */
    private var chosen: () -> StampImage = { signaturePhoto() }
    private val pictureUri: Uri = Uri.parse("content://pictures/signature.jpg")
    private val asked = ArrayList<Uri>()

    @Before
    fun setUp() {
        rasterizers = FakeRasterizer.Factory()
        Robolectric.setupContentProvider(TestDocumentProvider::class.java, TestDocumentProvider.AUTHORITY)
        TestDocumentProvider.writable = true
        TestDocumentProvider.seekable = true
        TestDocumentProvider.modes.clear()
        // a device on which the app has not been used yet
        SignatureStore(app).clear()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        start()
    }

    @After
    fun tearDown() {
        collector?.cancel()
        vm.closeDocument()
    }

    // --- helpers ----------------------------------------------------------------------------------

    /** The app as it is after being started (again) on the same device. */
    private fun start(verifier: SaveVerifier = reloadVerifier) {
        collector?.cancel()
        if (::vm.isInitialized) vm.closeDocument()
        events.clear()
        vm = DocumentViewModel(app, rasterizers, verifier, Dispatchers.IO, PictureReader { uri ->
            synchronized(asked) { asked.add(uri) }
            chosen()
        })
        collector = CoroutineScope(Dispatchers.Main.immediate).launch { vm.events.collect { events.add(it) } }
    }

    private fun fixture(name: String): File {
        val f = File(tmp.newFolder(), name)
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.use { input -> f.outputStream().use { input.copyTo(it) } }
        return f
    }

    /** Opens a document the way a file manager hands it over: through a provider, in place. */
    private fun open(source: File, writable: Boolean = true): File {
        TestDocumentProvider.file = source
        TestDocumentProvider.writable = writable
        TestDocumentProvider.displayName = source.name
        file = source
        vm.open(TestDocumentProvider.uri(), persist = false)
        awaitMain("ready") { vm.state.value.phase == Phase.READY && vm.state.value.textReady }
        return source
    }

    private fun open(name: String, writable: Boolean = true): File = open(fixture(name), writable)

    private fun idle() = awaitMain("idle") { !vm.state.value.working && !vm.state.value.textBusy }

    private fun draft() = vm.signatureDraft.value

    private fun message(text: Int): UiEvent.Message? = events.filterIsInstance<UiEvent.Message>().lastOrNull { it.text == text }

    private fun redraws() = events.count { it is UiEvent.PageChanged }

    private fun choose() {
        vm.choosePicture(pictureUri)
        awaitMain("the picture was worked on") { draft()?.busy == false }
    }

    /** Sign, choose a picture, Use: from then on a tap places the signature. Returns it. */
    private fun giveSignature(): StampImage {
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }
        choose()
        val image = draft()!!.image!!
        vm.useSignature()
        awaitMain("signing") { vm.state.value.signMode && draft() == null }
        return image
    }

    /** A tap on a page while signing, and the wait until the page was drawn again. */
    private fun sign(page: Int, x: Float, y: Float) {
        val before = redraws()
        vm.onTap(page, x, y)
        awaitMain("signature placed") { redraws() > before && !vm.state.value.working }
    }

    private fun resize(larger: Boolean) {
        val before = redraws()
        vm.resizeSignature(larger)
        awaitMain("signature placed again") { redraws() > before && !vm.state.value.working }
    }

    /**
     * Where the signatures on a page of [f] are drawn: left, top, right and bottom of each as
     * the page is displayed, in the order they were placed. For pages that are not turned.
     */
    private fun signaturesOn(f: File, page: Int = 0): List<FloatArray> = PDDocument.load(f).use { doc ->
        val p = doc.getPage(page)
        val height = p.cropBox.height
        val parser = PDFStreamParser(p)
        parser.parse()
        val tokens = parser.tokens
        val found = ArrayList<FloatArray>()
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t is Operator && t.name == "Do" && (tokens[i - 1] as COSName).name.startsWith("LSPIm")) {
                // the matrix that was set for it
                var k = i - 1
                while (!(tokens[k] is Operator && (tokens[k] as Operator).name == "cm")) k--
                val m = (k - 6 until k).map { (tokens[it] as COSNumber).floatValue() }
                assertEquals("drawn upright", 0f, m[1], 0f)
                assertEquals("drawn upright", 0f, m[2], 0f)
                found.add(floatArrayOf(m[4], height - m[5] - m[3], m[4] + m[0], height - m[5]))
            }
        }
        found
    }

    /** The pictures a file holds, as "width x height" each; a picture's opacity is part of it, not one of its own. */
    private fun picturesIn(f: File): List<String> = PDDocument.load(f).use { doc ->
        val masks = HashSet<COSBase>()
        val all = doc.document.getObjectsByType(COSName.XOBJECT).mapNotNull { it.`object` as? COSStream }
            .filter { it.getDictionaryObject(COSName.SUBTYPE) == COSName.IMAGE }
        for (p in all) p.getDictionaryObject(COSName.SMASK)?.let { masks.add(it) }
        all.filter { it !in masks }.map { "${it.getInt(COSName.WIDTH)}x${it.getInt(COSName.HEIGHT)}" }.sorted()
    }

    /** Where a signature belongs on a Letter page: as large as its size allows, its middle at the tap, all of it on the page. */
    private fun expected(image: StampImage, x: Float, y: Float, step: Int): FloatArray {
        val width = DocumentViewModel.SIGNATURE_SIZES[step] * 612f
        val k = min(width / image.width, width * 0.45f / image.height)
        val w = image.width * k
        val h = image.height * k
        val left = (x - w / 2f).coerceIn(0f, 612f - w)
        val top = (y - h / 2f).coerceIn(0f, 792f - h)
        return floatArrayOf(left, top, left + w, top + h)
    }

    /**
     * The user's file must be the app's own copy of the document, byte for byte. (The app
     * writes only what differs to the user's file, so this is what shows it kept count.)
     */
    private fun assertMirrored(source: File) {
        assertTrue("the user's file is the app's copy of the document", source.readBytes().contentEquals(rasterizers.lastOpened!!.readBytes()))
    }

    /**
     * Whether two files are the same but for the half of the file identifier that every save
     * of a PDF makes anew (it is made from the time, among other things).
     */
    private fun sameButForTheirIdentifier(a: ByteArray, b: ByteArray): Boolean {
        val id = Regex("/ID \\[<\\p{XDigit}+> <\\p{XDigit}+>]")
        return a.size == b.size && id.replace(String(a, Charsets.ISO_8859_1), "/ID") == id.replace(String(b, Charsets.ISO_8859_1), "/ID")
    }

    private fun assertBox(what: String, expected: FloatArray, actual: FloatArray) {
        for (i in 0 until 4) assertEquals("$what, side $i", expected[i], actual[i], 0.05f)
    }

    /** A document of one page with exactly this content. */
    private fun made(content: String, name: String = "made.pdf"): File {
        val f = File(tmp.newFolder(), name)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.LETTER)
            val stream = PDStream(doc)
            stream.createOutputStream().use { it.write(content.toByteArray(Charsets.ISO_8859_1)) }
            page.setContents(stream)
            doc.addPage(page)
            doc.save(f)
        }
        return f
    }

    // --- the signature itself -----------------------------------------------------------------------

    @Test
    fun signAsksForASignatureFirstAndAPhotoOfOneBecomesIt() {
        open("basic.pdf")
        assertEquals(DocumentViewModel.DEFAULT_SIGNATURE_SIZE, vm.state.value.signSize)
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }
        assertFalse("nothing is placed before there is a signature", vm.state.value.signMode)
        assertEquals(SignatureDraft(), draft())

        // a photo: the paper is taken away
        val photo = signaturePhoto()
        chosen = { photo }
        choose()
        assertEquals(listOf(pictureUri), asked)
        val withoutPaper = draft()!!
        assertEquals(0, withoutPaper.error)
        assertTrue(withoutPaper.isNew && withoutPaper.canRemovePaper && withoutPaper.removePaper && !withoutPaper.kept)
        val image = withoutPaper.image!!
        assertTrue("cut down to the ink: ${image.width} x ${image.height}", image.width < 340 && image.height < 150)
        assertTrue("see-through where the paper was", SignaturePicture.hasTransparency(image))
        assertEquals("the corner is paper", 0, image.pixels[0] ushr 24)
        assertNull("nothing is kept before it is accepted", SignatureStore(app).load())

        // with its paper, if that is what is wanted: then it is the photo
        vm.setRemovePaper(false)
        awaitMain("made again") { draft()?.busy == false && draft()?.removePaper == false }
        val asItIs = draft()!!
        assertEquals(photo.width, asItIs.image!!.width)
        assertArrayEquals(photo.pixels, asItIs.image!!.pixels)
        assertTrue(asItIs.isNew && asItIs.canRemovePaper)
        vm.setRemovePaper(false) // already so: nothing happens
        assertSame(asItIs, draft())
        vm.setRemovePaper(true)
        awaitMain("made again") { draft()?.busy == false && draft()?.removePaper == true }
        assertArrayEquals("the same picture gives the same signature", image.pixels, draft()!!.image!!.pixels)
        assertEquals("the picture was read once", 1, asked.size)

        // Use: kept on the device, and signing begins
        val accepted = draft()!!.image!!
        vm.useSignature()
        awaitMain("signing") { vm.state.value.signMode && draft() == null }
        val kept = SignatureStore(app).load()!!
        assertEquals(accepted.width, kept.width)
        assertArrayEquals(accepted.pixels, kept.pixels)
        assertNull(message(R.string.msg_signature_not_kept))
        assertFalse("the document is as it was until a page is tapped", vm.state.value.canUndo)

        // the button again stops, and the next time there is nothing to ask
        vm.toggleSignMode()
        assertFalse(vm.state.value.signMode)
        vm.toggleSignMode()
        awaitMain("signing again") { vm.state.value.signMode }
        assertNull(draft())
        vm.stopSigning()
        assertFalse(vm.state.value.signMode)
    }

    @Test
    fun aPictureThatIsSeeThroughAlreadyIsTakenAsItIs() {
        open("basic.pdf")
        val cutOut = signaturePhoto(paper = null)
        chosen = { cutOut }
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }
        choose()
        val d = draft()!!
        assertFalse("there is no paper to take away", d.removePaper)
        assertTrue(d.canRemovePaper && d.isNew)
        val image = d.image!!
        // cut to what can be seen, and otherwise the picture's own pixels
        assertTrue(image.width < cutOut.width && image.height < cutOut.height)
        val opaque = image.pixels.count { (it ushr 24) == 255 }
        assertEquals(cutOut.pixels.count { (it ushr 24) == 255 }, opaque)
        assertTrue(image.pixels.all { (it and 0xFFFFFF) == 0x1A237E })
    }

    @Test
    fun aPictureThatCannotBeReadOrShowsNoSignatureIsExplained() {
        open("basic.pdf")
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }

        chosen = { throw IOException("not a picture") }
        choose()
        assertEquals(SignatureDraft(error = R.string.err_picture_unreadable), draft())
        vm.useSignature() // there is nothing to use
        assertNotNull(draft())
        assertFalse(vm.state.value.signMode)

        // a sheet of paper with nothing on it
        chosen = { StampImage(300, 200, IntArray(300 * 200) { 0xFFE0E0E0.toInt() }) }
        choose()
        val empty = draft()!!
        assertEquals(R.string.err_signature_empty, empty.error)
        assertNull(empty.image)
        assertTrue("it can still be taken with its paper", empty.canRemovePaper && empty.removePaper)
        vm.useSignature()
        assertNotNull(draft())
        vm.setRemovePaper(false)
        awaitMain("made again") { draft()?.busy == false && draft()?.removePaper == false }
        assertEquals(0, draft()!!.error)
        assertEquals(300, draft()!!.image!!.width)

        // more than the device has memory for
        chosen = { throw OutOfMemoryError("too large") }
        choose()
        assertEquals(R.string.err_picture_unreadable, draft()!!.error)
        assertNull(draft()!!.image)

        // closing the dialog leaves everything as it was
        vm.cancelSignature()
        assertNull(draft())
        idle()
        assertFalse(vm.state.value.signMode)
        assertNull(SignatureStore(app).load())

        // Once there is a signature, a picture that cannot be read does not take it away.
        chosen = { signaturePhoto() }
        val image = giveSignature()
        vm.editSignature()
        awaitMain("dialog") { draft() != null }
        assertEquals(SignatureDraft(image = image, kept = true), draft())
        chosen = { throw IOException("not a picture") }
        choose()
        assertEquals(SignatureDraft(image = image, kept = true, error = R.string.err_picture_unreadable), draft())
        vm.useSignature() // "Use" then simply goes on with the one there is
        awaitMain("dialog closed") { draft() == null }
        assertTrue(vm.state.value.signMode)
        assertArrayEquals(image.pixels, SignatureStore(app).load()!!.pixels)
    }

    @Test
    fun aPictureChosenWhileTheAppWasComingBackIsShownAllTheSame() {
        // Android may restart the app while the file screen is open; the choice then arrives
        // before anything else has happened.
        open("basic.pdf")
        assertNull(draft())
        vm.choosePicture(pictureUri)
        awaitMain("the dialog is there with the picture") { draft()?.let { !it.busy && it.image != null } == true }
        assertTrue(draft()!!.isNew)
        vm.useSignature()
        awaitMain("signing") { vm.state.value.signMode && draft() == null }
    }

    @Test
    fun whenTheSignatureCannotBeKeptItCanStillBeUsedNow() {
        // the place where it is kept is taken by something that cannot be replaced
        File(File(app.filesDir, "signature.bin"), "in the way").apply { parentFile!!.mkdirs(); writeText("x") }
        val source = open("basic.pdf")
        val before = source.length()
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }
        choose()
        vm.useSignature()
        awaitMain("signing") { vm.state.value.signMode && draft() == null }
        val told = message(R.string.msg_signature_not_kept)!!
        assertTrue(told.long)
        sign(0, 300f, 400f)
        assertTrue(source.length() > before)
        assertEquals(1, signaturesOn(source).size)
        File(app.filesDir, "signature.bin").deleteRecursively()
    }

    // --- placing ------------------------------------------------------------------------------------

    @Test
    fun aTapPlacesTheSignatureThereAndItIsSavedInTheUsersFile() {
        val source = open("basic.pdf")
        val original = source.readBytes()
        val image = giveSignature()
        val step = DocumentViewModel.DEFAULT_SIGNATURE_SIZE
        val opens = synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } }

        sign(0, 300f, 400f)
        assertTrue("signing goes on: the next tap places another", vm.state.value.signMode)
        assertTrue(vm.state.value.canUndo)
        assertFalse(vm.state.value.editsNotInOriginal)
        val change = events.filterIsInstance<UiEvent.PageChanged>().last()
        assertEquals(0, change.pageIndex)
        assertEquals("the renderer reads the file again", opens + 1, synchronized(rasterizers.log) { rasterizers.log.count { it.startsWith("open ") } })
        val first = source.readBytes()
        assertTrue("added to the file as it was", first.size > original.size && first.copyOf(original.size).contentEquals(original))
        var boxes = signaturesOn(source)
        assertEquals(1, boxes.size)
        assertBox("in the middle of the page", expected(image, 300f, 400f, step), boxes[0])
        assertEquals("about 5 cm wide", 146.9f, boxes[0][2] - boxes[0][0], 0.1f)
        assertEquals(listOf("${image.width}x${image.height}"), picturesIn(source))

        // a second and a third one, the third so near the corner that it has to move in
        sign(0, 150f, 700f)
        sign(1, 4f, 6f)
        boxes = signaturesOn(source)
        assertEquals(2, boxes.size)
        assertBox("lower on the page", expected(image, 150f, 700f, step), boxes[1])
        val corner = signaturesOn(source, 1).single()
        assertBox("in the corner", expected(image, 4f, 6f, step), corner)
        assertEquals("kept on the page whole", 0f, corner[0], 0.001f)
        assertEquals(0f, corner[1], 0.001f)
        assertMirrored(source)
        assertEquals("the picture is in the file once, however often it is placed", listOf("${image.width}x${image.height}"), picturesIn(source))
        val third = source.readBytes()
        // nothing else about the pages changed
        PdfSession.open(app, File(tmp.newFolder(), "copy.pdf").also { source.copyTo(it) }, tmp.newFolder()).let { s ->
            try {
                assertTrue(s.pageTextContent(0).contains("A second paragraph follows"))
                assertEquals(2, s.pageCount)
            } finally {
                s.close()
            }
        }

        // the second of two quick taps is a slip, not another signature
        vm.onDoubleTap(0, 300f, 200f)
        idle()
        assertTrue(source.readBytes().contentEquals(third))
        assertNull("and no paragraph is offered for editing", events.filterIsInstance<UiEvent.EditParagraph>().lastOrNull())

        // Undo takes them back one by one, and the file is each time what it was
        events.clear()
        vm.undo()
        awaitMain("third gone") { message(R.string.msg_undone_signature) != null && !vm.state.value.working }
        assertEquals(1, events.filterIsInstance<UiEvent.PageChanged>().last().pageIndex)
        assertTrue("the page is brought into view", events.filterIsInstance<UiEvent.PageChanged>().last().reveal)
        assertEquals(0, signaturesOn(source, 1).size)
        assertEquals(2, signaturesOn(source).size)
        assertTrue(vm.state.value.signMode)
        vm.undo()
        awaitMain("second gone") { signaturesOn(source).size == 1 && !vm.state.value.working }
        assertTrue(source.readBytes().contentEquals(first))
        vm.undo()
        awaitMain("first gone") { !vm.state.value.canUndo && !vm.state.value.working }
        assertTrue("the file is exactly the file that was opened", source.readBytes().contentEquals(original))
        assertEquals("only ever added to and cut back: ${TestDocumentProvider.modes}",
            emptyList<String>(), TestDocumentProvider.modes.filter { it != "r" && it != "rw" })

        // a tap when Sign is off places nothing
        vm.stopSigning()
        vm.onTap(0, 300f, 400f)
        vm.placeSignature(0, 300f, 400f)
        idle()
        assertTrue(source.readBytes().contentEquals(original))
    }

    @Test
    fun aDocumentThatCannotBeWrittenToKeepsTheSignatureInTheAppUntilItIsSavedElsewhere() {
        val source = open("basic.pdf", writable = false)
        val original = source.readBytes()
        val image = giveSignature()
        sign(0, 300f, 400f)
        awaitMain("flagged") { vm.state.value.editsNotInOriginal }
        assertTrue("the original is untouched", source.readBytes().contentEquals(original))

        val target = File(tmp.newFolder(), "Signed.pdf").apply { createNewFile() }
        vm.saveCopyTo(Uri.fromFile(target), adopt = false)
        awaitMain("copy written") { message(R.string.msg_saved_copy) != null && !vm.state.value.working }
        assertBox("the copy has the signature", expected(image, 300f, 400f, DocumentViewModel.DEFAULT_SIGNATURE_SIZE), signaturesOn(target).single())
        assertEquals(listOf("${image.width}x${image.height}"), picturesIn(target))

        // only page 2 is shared: the signature on page 1 does not go with it
        events.clear()
        vm.share(1..1)
        awaitMain("shared") { events.any { it is UiEvent.Share } && !vm.state.value.working }
        val shared = events.filterIsInstance<UiEvent.Share>().last().file
        assertEquals(0, signaturesOn(shared).size)
        assertEquals("nor does its picture", emptyList<String>(), picturesIn(shared))
    }

    @Test
    fun smallerAndLargerPlaceTheLastSignatureAgainInThatSize() {
        val source = open("basic.pdf")
        val original = source.readBytes()
        val image = giveSignature()
        val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

        // nothing placed yet: only the size for what comes changes
        vm.resizeSignature(larger = true)
        idle()
        assertEquals(5, vm.state.value.signSize)
        assertEquals(5, settings.getInt("signature_size", -1))
        assertTrue(source.readBytes().contentEquals(original))
        assertFalse(vm.state.value.canUndo)
        vm.resizeSignature(larger = false)
        idle()
        assertEquals(4, vm.state.value.signSize)

        sign(0, 150f, 650f)
        val withFirst = source.readBytes()
        sign(0, 300f, 400f)
        val placed = source.readBytes()
        assertBox("as placed", expected(image, 300f, 400f, 4), signaturesOn(source)[1])

        // Larger: the one placed last is taken away and placed again, in the same spot
        events.clear()
        resize(larger = true)
        assertEquals(5, vm.state.value.signSize)
        var boxes = signaturesOn(source)
        assertEquals("still two signatures", 2, boxes.size)
        assertBox("the earlier one is as it was", expected(image, 150f, 650f, 4), boxes[0])
        assertBox("the last one is larger", expected(image, 300f, 400f, 5), boxes[1])
        assertEquals(183.6f, boxes[1][2] - boxes[1][0], 0.1f)
        assertTrue("the page is brought into view", events.filterIsInstance<UiEvent.PageChanged>().last().reveal)
        assertEquals(listOf("${image.width}x${image.height}"), picturesIn(source))
        val larger = source.readBytes()
        // The smaller one was cut off the file before the larger one was added to it: the
        // file begins as it did with the first signature only, and is no longer than before
        // by more than the few digits of the new size.
        assertTrue("the file still begins with the first signature", larger.copyOf(withFirst.size).contentEquals(withFirst))
        assertTrue("and does not hold the smaller one any more (${placed.size} then, ${larger.size} now)", larger.size < placed.size + 16)
        assertMirrored(source)

        // Smaller, three times: each time from where it was
        resize(larger = false)
        assertTrue("back at the size it had, the file is what it was then", sameButForTheirIdentifier(placed, source.readBytes()))
        assertMirrored(source)
        resize(larger = false)
        resize(larger = false)
        assertEquals(2, vm.state.value.signSize)
        assertEquals(2, settings.getInt("signature_size", -1))
        boxes = signaturesOn(source)
        assertEquals(2, boxes.size)
        assertBox("smaller", expected(image, 300f, 400f, 2), boxes[1])
        assertMirrored(source)

        // one Undo takes the signature away, not a size back
        vm.undo()
        awaitMain("last one gone") { signaturesOn(source).size == 1 && !vm.state.value.working }
        assertBox("the earlier one is still there", expected(image, 150f, 650f, 4), signaturesOn(source).single())
        // After an Undo nothing is "the last one" any more: the size changes, the document does not.
        val afterUndo = source.readBytes()
        vm.resizeSignature(larger = true)
        idle()
        assertEquals(3, vm.state.value.signSize)
        assertTrue(source.readBytes().contentEquals(afterUndo))
        // and what is placed next has the size that was chosen
        sign(1, 300f, 300f)
        assertBox("in the size chosen", expected(image, 300f, 300f, 3), signaturesOn(source, 1).single())

        // at either end of the sizes there is no further
        repeat(3) { resize(larger = false) }
        assertEquals(0, vm.state.value.signSize)
        assertBox("the smallest", expected(image, 300f, 300f, 0), signaturesOn(source, 1).single())
        assertEquals("about 2 cm wide", 61.2f, signaturesOn(source, 1).single().let { it[2] - it[0] }, 0.1f)
        val smallest = source.readBytes()
        vm.resizeSignature(larger = false)
        idle()
        assertEquals(0, vm.state.value.signSize)
        assertTrue(source.readBytes().contentEquals(smallest))
        repeat(7) { resize(larger = true) }
        assertEquals(7, vm.state.value.signSize)
        val largest = signaturesOn(source, 1).single()
        assertBox("the largest", expected(image, 300f, 300f, 7), largest)
        assertMirrored(source)
        assertTrue("about 10 cm wide", largest[2] - largest[0] > 280f)
        vm.resizeSignature(larger = true)
        idle()
        assertEquals(7, vm.state.value.signSize)

        // everything can still be undone, down to the file that was opened
        vm.undo()
        awaitMain("undone") { signaturesOn(source, 1).isEmpty() && !vm.state.value.working }
        vm.undo()
        awaitMain("all undone") { !vm.state.value.canUndo && !vm.state.value.working }
        assertTrue(source.readBytes().contentEquals(original))
        assertEquals(emptyList<String>(), TestDocumentProvider.modes.filter { it != "r" && it != "rw" })
    }

    @Test
    fun onlyTheSignaturePlacedLastFollowsTheSize() {
        val source = open("basic.pdf")
        val image = giveSignature()
        sign(0, 300f, 400f)
        // something else is done to the document in between
        vm.toggleSelectMode()
        val word = PdfSession.open(app, File(tmp.newFolder(), "copy.pdf").also { source.copyTo(it) }, tmp.newFolder()).let { s ->
            try {
                s.findText(0, "Sales", ignoreCase = false).first().quads[0]
            } finally {
                s.close()
            }
        }
        vm.onTap(0, (word.left + word.right) / 2f, (word.top + word.bottom) / 2f)
        vm.onTap(0, (word.left + word.right) / 2f, (word.top + word.bottom) / 2f)
        awaitMain("selection") { vm.state.value.selection != null }
        vm.highlightSelection()
        awaitMain("highlighted") { vm.markups(0).size == 1 && !vm.state.value.working }
        val highlighted = source.readBytes()

        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        vm.resizeSignature(larger = true)
        idle()
        assertEquals(5, vm.state.value.signSize)
        assertTrue("the highlight is the last edit, so nothing is placed again", source.readBytes().contentEquals(highlighted))
        assertBox("as it was placed", expected(image, 300f, 400f, 4), signaturesOn(source).single())

        // another document: what was placed in the first is none of its business
        sign(0, 200f, 200f)
        val other = open("page_tree.pdf")
        val untouched = other.readBytes()
        assertFalse("signing ends with the document", vm.state.value.signMode)
        assertEquals("the size stays", 5, vm.state.value.signSize)
        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        vm.resizeSignature(larger = false)
        idle()
        assertTrue(other.readBytes().contentEquals(untouched))
        assertFalse(vm.state.value.canUndo)
        sign(0, 300f, 300f)
        assertBox("placed in the size chosen", expected(image, 300f, 300f, 4), signaturesOn(other).single())
    }

    // --- what lies where the signature goes -----------------------------------------------------------

    @Test
    fun aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarning() {
        // page 1 has a filled-in field at 72..292 x 350..372 (as displayed), a stamp at
        // 330..500 x 345..377 and a note at 520..540 x 132..152; the renderer draws none of them
        val source = open("form_stamp.pdf")
        awaitMain("told what is not shown") { message(R.string.msg_annotations_not_shown) != null }
        giveSignature()

        events.clear()
        sign(0, 230f, 361f)
        val warning = message(R.string.msg_sign_under)!!
        assertEquals("a form field", warning.argument)
        assertTrue("long enough to read, and with Undo at hand", warning.long && warning.undoable)
        assertEquals("it is placed all the same: where to sign is the signer's decision", 1, signaturesOn(source).size)

        // Larger, in the same spot: this has been said
        events.clear()
        resize(larger = true)
        assertNull(message(R.string.msg_sign_under))
        // but when it grows under something else as well, that is news
        resize(larger = true)
        val grown = message(R.string.msg_sign_under)!!
        assertEquals("a form field and a stamp", grown.argument)
        // and smaller again there is nothing new
        events.clear()
        repeat(2) { resize(larger = false) }
        assertNull(message(R.string.msg_sign_under))

        // where nothing lies, nothing is said
        events.clear()
        sign(0, 300f, 600f)
        assertNull(message(R.string.msg_sign_under))
        // every signature in such a spot is at risk, so every one is warned about
        sign(0, 415f, 361f)
        assertEquals("a stamp", message(R.string.msg_sign_under)!!.argument)
        events.clear()
        sign(0, 530f, 142f)
        assertEquals("a note", message(R.string.msg_sign_under)!!.argument)
        assertEquals(4, signaturesOn(source).size)
        // page 2 has a link and a hidden stamp: neither draws anything
        events.clear()
        sign(1, 136f, 85f)
        sign(1, 350f, 477f)
        assertNull(message(R.string.msg_sign_under))
    }

    @Test
    fun whatThisDeviceShowsOnTopNeedsNoWarning() {
        // Android 15 and newer draw form fields: the signer sees the field over the signature
        rasterizers.drawnAnnotationKinds = setOf(AnnotationKind.FORM_FIELD)
        val source = open("form_stamp.pdf")
        giveSignature()
        events.clear()
        sign(0, 230f, 361f)
        assertNull(message(R.string.msg_sign_under))
        repeat(2) { resize(larger = true) }
        assertEquals("only what cannot be seen here is named", "a stamp", message(R.string.msg_sign_under)!!.argument)
        assertEquals(1, signaturesOn(source).size)
    }

    @Test
    fun whereTheSignatureWouldNotShowNothingIsPlacedAndTheReasonIsGiven() {
        // a device that draws form fields, and a check of the result that finds the picture hidden
        rasterizers.drawnAnnotationKinds = setOf(AnnotationKind.FORM_FIELD)
        var hidden = true
        start(SaveVerifier { candidate, previous, check ->
            if (hidden && check.changes.any { it.picture != null }) throw IOException("The picture would not show")
            reloadVerifier.verify(candidate, previous, check)
        })
        val source = open("form_stamp.pdf")
        val original = source.readBytes()
        giveSignature()

        events.clear()
        vm.onTap(0, 182f, 361f)
        awaitMain("explained") { message(R.string.msg_sign_hidden) != null && !vm.state.value.working }
        assertEquals("a form field", message(R.string.msg_sign_hidden)!!.argument)
        assertNull("one explanation, not two", message(R.string.msg_edit_failed))
        assertFalse(vm.state.value.canUndo)
        assertTrue(source.readBytes().contentEquals(original))
        assertTrue("signing goes on: another spot can be tapped", vm.state.value.signMode)

        // Under the stamp, which this device does not draw, nothing can be said to hide it:
        // the check failed for a reason that is not known.
        events.clear()
        vm.onTap(0, 415f, 361f)
        awaitMain("explained") { message(R.string.msg_edit_failed) != null && !vm.state.value.working }
        assertNull(message(R.string.msg_sign_hidden))
        assertNull(message(R.string.msg_sign_under))
        assertTrue(source.readBytes().contentEquals(original))

        // once the check finds it shown, it is placed
        hidden = false
        sign(0, 182f, 361f)
        assertEquals(1, signaturesOn(source).size)
        assertNull("the field is seen on this device: no warning", message(R.string.msg_sign_under))
    }

    @Test
    fun whenASignatureCannotBePlacedAgainInAnotherSizeThatIsSaid() {
        // a check of the result that can be told which pictures to refuse, counting them
        var checks = 0
        var refuse: (Int) -> Boolean = { false }
        start(SaveVerifier { candidate, previous, check ->
            if (check.changes.any { it.picture != null } && refuse(checks++)) throw IOException("The picture would not show")
            reloadVerifier.verify(candidate, previous, check)
        })
        val source = open("basic.pdf")
        val original = source.readBytes()
        val image = giveSignature()
        sign(0, 300f, 400f)
        val placed = source.readBytes()

        // The larger size is refused, the size it had is not: it is back where and as it was.
        checks = 0
        refuse = { it == 0 }
        events.clear()
        resize(larger = true)
        assertNotNull(message(R.string.msg_sign_size_failed))
        assertNull(message(R.string.msg_sign_lost))
        assertEquals("the size is the one it has", DocumentViewModel.DEFAULT_SIGNATURE_SIZE, vm.state.value.signSize)
        assertEquals(DocumentViewModel.DEFAULT_SIGNATURE_SIZE, app.getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("signature_size", -1))
        assertBox("as it was", expected(image, 300f, 400f, 4), signaturesOn(source).single())
        assertTrue("the file is what it was before the attempt", sameButForTheirIdentifier(placed, source.readBytes()))
        assertMirrored(source)
        // and it is still the one placed last: the next attempt works
        refuse = { false }
        events.clear()
        resize(larger = true)
        assertNull(message(R.string.msg_sign_size_failed))
        assertEquals(5, vm.state.value.signSize)
        assertBox("larger now", expected(image, 300f, 400f, 5), signaturesOn(source).single())
        assertMirrored(source)

        // Nothing can be placed any more, in no size: the signature is gone. That is said,
        // the screen draws the page again, and the user's file is the document without it.
        refuse = { true }
        events.clear()
        resize(larger = false)
        val lost = message(R.string.msg_sign_lost)!!
        assertTrue(lost.long)
        assertNull(message(R.string.msg_sign_size_failed))
        assertEquals("the size is the one it had", 5, vm.state.value.signSize)
        assertEquals(0, signaturesOn(source).size)
        assertTrue("the file is the document as it was opened", source.readBytes().contentEquals(original))
        assertFalse(vm.state.value.canUndo)
        assertEquals(0, events.filterIsInstance<UiEvent.PageChanged>().last().pageIndex)
        // Smaller and Larger have nothing to work on now
        refuse = { false }
        vm.resizeSignature(larger = false)
        idle()
        assertEquals(4, vm.state.value.signSize)
        assertTrue(source.readBytes().contentEquals(original))
        // and the page can simply be tapped again
        sign(0, 300f, 400f)
        assertBox("placed again", expected(image, 300f, 400f, 4), signaturesOn(source).single())
        assertMirrored(source)
    }

    @Test
    fun aProtectedDocumentAndAPageThatCannotBeAddedToAreNotSigned() {
        val locked = open("encrypted_owner.pdf")
        val before = locked.readBytes()
        giveSignature()
        vm.onTap(0, 300f, 400f)
        awaitMain("explained") { message(R.string.msg_protected) != null && !vm.state.value.working }
        assertTrue(locked.readBytes().contentEquals(before))
        assertFalse(vm.state.value.canUndo)

        // A page whose content brings back a state it never put aside: what is drawn after
        // that would change if anything were put in front of or behind it.
        val odd = open(made("0.5 0 0 0.5 0 0 cm 0 0 1 rg 100 100 200 100 re f Q 1 0 0 rg 300 300 200 100 re f"))
        val bytes = odd.readBytes()
        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        events.clear()
        vm.onTap(0, 300f, 400f)
        awaitMain("explained") { message(R.string.msg_sign_page_unreadable) != null && !vm.state.value.working }
        assertTrue(message(R.string.msg_sign_page_unreadable)!!.long)
        assertTrue(odd.readBytes().contentEquals(bytes))
        assertFalse(vm.state.value.canUndo)
        assertTrue(vm.state.value.signMode)

        // a page the engine does not know (the page list is damaged): refused, nothing written
        rasterizers.pageLimit = 5
        val tree = open("page_tree.pdf")
        val treeBytes = tree.readBytes()
        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        events.clear()
        vm.onTap(7, 100f, 100f)
        awaitMain("refused") { events.any { it is UiEvent.Message } && !vm.state.value.working }
        assertTrue(tree.readBytes().contentEquals(treeBytes))
    }

    // --- kept on the device ---------------------------------------------------------------------------

    @Test
    fun theSignatureIsKeptOnTheDeviceUntilItIsRemoved() {
        val source = open("basic.pdf")
        val original = source.readBytes()
        val image = giveSignature()
        sign(0, 300f, 400f)
        resize(larger = true)
        resize(larger = true)
        assertEquals(6, vm.state.value.signSize)

        // the app is started again
        start()
        open(source)
        awaitMain("the size is remembered") { vm.state.value.signSize == 6 }
        vm.toggleSignMode()
        awaitMain("signing at once") { vm.state.value.signMode }
        assertNull("there is nothing to ask", draft())
        assertTrue("no picture had to be read", asked.size == 1)
        sign(1, 300f, 300f)
        assertBox("in the size used last", expected(image, 300f, 300f, 6), signaturesOn(source, 1).single())
        // It is the same picture, bit for bit: the document holds it once although it was
        // placed in two different runs of the app.
        assertEquals(listOf("${image.width}x${image.height}"), picturesIn(source))

        // the dialog shows it, and "Use" has nothing to do
        vm.editSignature()
        awaitMain("dialog") { draft() != null }
        val shown = draft()!!
        assertTrue(shown.kept && !shown.isNew && !shown.canRemovePaper && !shown.busy)
        assertArrayEquals(image.pixels, shown.image!!.pixels)
        vm.setRemovePaper(false) // there is no picture at hand to make it from again
        assertSame(shown, draft())
        vm.editSignature() // already open
        idle()
        assertSame(shown, draft())
        vm.useSignature()
        assertNull(draft())
        assertTrue(vm.state.value.signMode)

        // another picture takes its place, once it is accepted
        vm.editSignature()
        awaitMain("dialog") { draft() != null }
        chosen = { signaturePhoto(500, 180, ink = 0x101010) }
        choose()
        val other = draft()!!.image!!
        assertFalse(other.pixels.contentEquals(image.pixels))
        assertTrue(draft()!!.kept && draft()!!.isNew)
        vm.cancelSignature()
        assertArrayEquals("not accepted: the old one stays", image.pixels, SignatureStore(app).load()!!.pixels)
        vm.editSignature()
        awaitMain("dialog") { draft() != null }
        choose()
        vm.useSignature()
        awaitMain("accepted") { draft() == null }
        awaitMain("kept") { SignatureStore(app).load()?.pixels?.contentEquals(other.pixels) == true }
        sign(1, 300f, 600f)
        assertEquals("two different pictures now", 2, picturesIn(source).size)

        // "Remove from this device"
        vm.editSignature()
        awaitMain("dialog") { draft() != null }
        events.clear()
        vm.removeSignature()
        assertNotNull(message(R.string.msg_signature_removed))
        assertEquals("the dialog shows that there is none", SignatureDraft(), draft())
        assertFalse("and nothing more can be placed", vm.state.value.signMode)
        awaitMain("gone from the device") { SignatureStore(app).load() == null }
        assertFalse(File(app.filesDir, "signature.bin").exists())
        vm.cancelSignature()
        // what was signed stays signed
        assertEquals(1, signaturesOn(source).size)
        assertEquals(2, signaturesOn(source, 1).size)
        assertTrue(source.length() > original.size)
        vm.onTap(0, 100f, 100f)
        idle()
        assertEquals(1, signaturesOn(source).size)

        // and after the next start there is none
        start()
        open(source)
        vm.toggleSignMode()
        awaitMain("asked for a signature") { draft() != null }
        assertEquals(SignatureDraft(), draft())
        assertFalse(vm.state.value.signMode)
    }

    // --- and the rest of the app ----------------------------------------------------------------------

    @Test
    fun signingAndSelectingTextExcludeEachOther() {
        // without a document there is nothing to sign
        vm.toggleSignMode()
        idle()
        assertFalse(vm.state.value.signMode)
        assertNull(draft())

        val source = open("basic.pdf")
        giveSignature()
        vm.toggleSelectMode()
        assertEquals(SelectMode.FIRST_POINT, vm.state.value.selectMode)
        assertFalse("Select switches Sign off", vm.state.value.signMode)
        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        assertEquals("Sign switches Select off", SelectMode.OFF, vm.state.value.selectMode)

        // a finished selection goes when signing starts
        vm.stopSigning()
        vm.toggleSelectMode()
        val word = PdfSession.open(app, File(tmp.newFolder(), "copy.pdf").also { source.copyTo(it) }, tmp.newFolder()).let { s ->
            try {
                s.findText(0, "Sales", ignoreCase = false).first().quads[0]
            } finally {
                s.close()
            }
        }
        vm.onTap(0, (word.left + word.right) / 2f, (word.top + word.bottom) / 2f)
        vm.onTap(0, (word.left + word.right) / 2f, (word.top + word.bottom) / 2f)
        awaitMain("selection") { vm.state.value.selection != null }
        vm.toggleSignMode()
        awaitMain("signing") { vm.state.value.signMode }
        assertNull(vm.state.value.selection)

        // closing the document ends it; the size chosen belongs to the device and stays
        vm.resizeSignature(larger = false)
        idle()
        vm.closeDocument()
        assertFalse(vm.state.value.signMode)
        assertEquals(3, vm.state.value.signSize)
        vm.resizeSignature(larger = false) // also without a document: it is a setting
        assertEquals(2, vm.state.value.signSize)
        vm.placeSignature(0, 10f, 10f)
        idle()
    }
}
