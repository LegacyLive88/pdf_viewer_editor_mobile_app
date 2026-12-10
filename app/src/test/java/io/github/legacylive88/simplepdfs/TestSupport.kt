package io.github.legacylive88.simplepdfs

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.render.PageRasterizer
import io.github.legacylive88.simplepdfs.render.PasswordProtectedException
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Stand-in for the platform renderer, which does not exist on the JVM. It reports the real
 * page sizes of the file (read with PDFBox) and "draws" blank pages – or what a test gives it
 * to draw ([Factory.painter]) – and it records what it was asked to do so tests can check the
 * app re-reads the file after an edit.
 */
class FakeRasterizer(
    val file: File,
    private val sizes: List<FloatArray>,
    private val log: MutableList<String>,
    override val drawnAnnotationKinds: Set<AnnotationKind> = emptySet(),
    override val drawsPagesFitted: Boolean = true,
    private val painter: Painter? = null,
) : PageRasterizer {
    /**
     * Draws for a [FakeRasterizer]: what [PageRasterizer.render] is asked for, together with
     * the file that is open, so that a test can show what an edit has done to the page.
     */
    fun interface Painter {
        fun paint(file: File, pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float)
    }

    override val pageCount: Int get() = sizes.size
    override fun pageSize(pageIndex: Int): FloatArray = sizes[pageIndex]
    override fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float) {
        bitmap.eraseColor(Color.WHITE)
        painter?.paint(file, pageIndex, bitmap, scale, offsetX, offsetY)
        synchronized(log) { log.add("render $pageIndex") }
    }
    override fun close() {
        synchronized(log) { log.add("close ${file.name}") }
    }

    class Factory : PageRasterizer.Factory {
        val log: MutableList<String> = ArrayList()

        /** Empty like Android 14 and older; form fields like Android 15 and newer. */
        var drawnAnnotationKinds: Set<AnnotationKind> = emptySet()

        /** Fitted into whole points like Android 14 and 16; false for true to size like Android 7. */
        var drawsPagesFitted = true

        /** What the pages show; null for blank pages. */
        var painter: Painter? = null

        /** Set to make the renderer see fewer pages than the file has, as with a damaged page list. */
        var pageLimit = Int.MAX_VALUE

        /**
         * Set to make the renderer count every page in other units than the engine does, as a
         * renderer may for a PDF that states a `UserUnit`: with 2, a page of 612 points is 1224.
         */
        var unit = 1f

        /** The file that was opened last: after an edit, the app's own copy of the document. */
        @Volatile var lastOpened: File? = null
        override fun open(file: File): PageRasterizer {
            val sizes = try {
                PDDocument.load(file).use { doc ->
                    (0 until doc.numberOfPages).map { i ->
                        val page = doc.getPage(i)
                        val box = page.cropBox
                        val rotated = page.rotation % 180 != 0
                        // the platform renderer reports whole points
                        val w = (if (rotated) box.height else box.width).toInt().toFloat()
                        val h = (if (rotated) box.width else box.height).toInt().toFloat()
                        floatArrayOf(w * unit, h * unit)
                    }
                }
            } catch (e: InvalidPasswordException) {
                throw PasswordProtectedException()
            } catch (e: Exception) {
                throw IOException("not a PDF", e)
            }
            synchronized(log) { log.add("open ${file.name}") }
            lastOpened = file
            return FakeRasterizer(file, sizes.take(pageLimit), log, drawnAnnotationKinds, drawsPagesFitted, painter)
        }
    }
}

/** Like the app's verifier, but using PDFBox to re-read the written file. */
val reloadVerifier = SaveVerifier { candidate, previous, check ->
    fun content(doc: PDDocument, page: Int): ByteArray = doc.getPage(page).contents?.use { it.readBytes() } ?: ByteArray(0)
    PDDocument.load(candidate).use { doc ->
        check(doc.numberOfPages == check.expectedPageCount)
        for (c in check.changes) content(doc, c.pageIndex)
        if (check.unchanged.isNotEmpty()) {
            PDDocument.load(previous).use { old ->
                for (pair in check.unchanged) check(content(old, pair.before).contentEquals(content(doc, pair.after)))
            }
        }
        for (copy in check.copied) {
            PDDocument.load(copy.source).use { other ->
                check(content(other, copy.sourcePage).contentEquals(content(doc, copy.page)))
            }
        }
    }
}

/**
 * A photo of a signature, as a phone takes it: a wave of ink with soft edges on a sheet of
 * paper that is not quite white.
 *
 * @param paper the colour of the sheet, or null for a picture that has no background at all
 *   (see-through wherever there is no ink)
 */
fun signaturePhoto(width: Int = 400, height: Int = 200, paper: Int? = 0xE6E6E6, ink: Int = 0x1A237E): StampImage {
    val pixels = IntArray(width * height)
    val period = width / 3.0
    for (y in 0 until height) for (x in 0 until width) {
        val inside = x >= width / 8 && x < width - width / 8
        val wave = height / 2.0 + height / 4.0 * kotlin.math.sin((x - width / 8) * 2 * Math.PI / period)
        val slope = height / 4.0 * 2 * Math.PI / period * kotlin.math.cos((x - width / 8) * 2 * Math.PI / period)
        val distance = kotlin.math.abs(y - wave) / kotlin.math.sqrt(1 + slope * slope)
        val cover = if (inside) (3.5 - distance).coerceIn(0.0, 1.0) else 0.0
        pixels[y * width + x] = if (paper == null) {
            ((cover * 255).toInt() shl 24) or ink
        } else {
            var pixel = 0xFF shl 24
            for (shift in intArrayOf(16, 8, 0)) {
                val value = ((paper shr shift) and 0xFF) * (1 - cover) + ((ink shr shift) and 0xFF) * cover
                pixel = pixel or (value.toInt() shl shift)
            }
            pixel
        }
    }
    return StampImage(width, height, pixels)
}

/** Runs queued main-thread work until [condition] holds. */
fun awaitMain(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        Thread.sleep(10)
    }
    shadowOf(Looper.getMainLooper()).idle()
    if (!condition()) throw AssertionError("Timed out waiting for: $what")
}

/**
 * A content provider that serves one file and can be told to refuse writing, like a mail
 * attachment or a download handed over read-only.
 */
class TestDocumentProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "io.github.legacylive88.simplepdfs.testdocs"
        @JvmStatic var file: File? = null
        @JvmStatic var writable = true
        @JvmStatic var displayName = "Attachment.pdf"
        @JvmStatic var seekable = true

        /** Every mode the document was opened in, in order ("r", "rw", "wt", ...). */
        @JvmStatic val modes: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        fun uri(): Uri = Uri.parse("content://$AUTHORITY/doc")
    }

    override fun onCreate(): Boolean = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        c.addRow(arrayOf<Any?>(displayName, file?.length() ?: 0L))
        return c
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = file ?: throw FileNotFoundException()
        modes.add(mode)
        if (mode != "r" && !writable) throw SecurityException("read-only document")
        if (mode.contains("rw") && !mode.contains('t') && !seekable) throw FileNotFoundException("no random access")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun getType(uri: Uri): String = "application/pdf"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
