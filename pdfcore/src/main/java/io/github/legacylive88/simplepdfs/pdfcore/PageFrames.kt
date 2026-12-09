package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageGeometry
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Tells how the pages of a file are turned and cut for display ([PageFrame]), without a
 * session: no text is read, no fonts are loaded and nothing is ever written.
 *
 * It exists for a renderer that does not work this out itself. Android's `PdfRenderer` on
 * Android 7 is one: asked to draw part of a page, it forgets the page's `/Rotate` and where
 * its boxes begin (see `TurnedPages` in the app). The file is read with the engine's own PDF
 * library, so what is said here is what the engine means by "as displayed" everywhere else –
 * the place of a word, of a highlight, of a signature.
 *
 * A page is looked up when it is asked for, not before: a document of thousands of pages
 * costs no more to open than a short one. Not safe for use from several threads at once.
 */
class PageFrames private constructor(private val doc: PDDocument) : Closeable {

    val pageCount: Int = doc.numberOfPages

    /**
     * The frame of a page; null when there is no such page or the file does not say enough
     * about it to tell.
     */
    fun frame(pageIndex: Int): PageFrame? {
        if (pageIndex !in 0 until pageCount) return null
        return try {
            val g = PageGeometry.of(doc.getPage(pageIndex))
            val t = g.userToDisplay
            if (!(g.displayWidth > 0.0) || !(g.displayHeight > 0.0)) return null
            PageFrame(
                t.a.toFloat(), t.b.toFloat(), t.c.toFloat(), t.d.toFloat(), t.e.toFloat(), t.f.toFloat(),
                g.displayWidth.toFloat(), g.displayHeight.toFloat(),
            )
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        try {
            doc.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        /** Reading page boxes needs next to nothing; anything large goes to a temporary file. */
        private const val MEMORY_BYTES = 4L * 1024 * 1024

        /**
         * @param file the PDF; it is only read
         * @param workDir a writable directory for temporary files
         * @throws IOException when the file cannot be read as a PDF, or needs a password
         */
        @JvmStatic
        @Throws(IOException::class)
        fun open(file: File, workDir: File): PageFrames {
            val doc = try {
                PDDocument.load(file, MemoryUsageSetting.setupMixed(MEMORY_BYTES).setTempDir(workDir))
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException(e.message ?: "Not a readable PDF", e)
            } catch (e: OutOfMemoryError) {
                throw IOException("This PDF is too large to read", e)
            } catch (e: LinkageError) {
                // protected in a way that needs a library the app does not carry (see PdfSession.open)
                throw IOException("This PDF is protected in a way that is not supported", e)
            }
            return PageFrames(doc)
        }
    }
}
