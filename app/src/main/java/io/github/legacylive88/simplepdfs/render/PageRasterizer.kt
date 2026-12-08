package io.github.legacylive88.simplepdfs.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Turns pages of a PDF file into pixels.
 *
 * The app talks to this small interface rather than to Android's `PdfRenderer` directly so the
 * rest of the code can be exercised in JVM tests, where the platform renderer does not exist.
 * Implementations need not be thread-safe; the caller uses one thread.
 */
interface PageRasterizer : Closeable {
    val pageCount: Int

    /**
     * The kinds of annotation (other than text markup, which the app draws itself) that
     * [render] puts on the page. When a document contains kinds that are not in this set, the
     * app tells the user that there are things it cannot show.
     */
    val drawnAnnotationKinds: Set<AnnotationKind>

    /** Page size in points as displayed (rotation applied). Returns width, height. */
    fun pageSize(pageIndex: Int): FloatArray

    /**
     * Draws part of a page into [bitmap] (ARGB_8888). The page is scaled by [scale] pixels per
     * point and then shifted so that page pixel ([offsetX], [offsetY]) lands on the bitmap's
     * top-left corner. Areas outside the page stay white.
     */
    fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float)

    fun interface Factory {
        @Throws(IOException::class, PasswordProtectedException::class)
        fun open(file: File): PageRasterizer
    }
}

/** The file needs a password, which this version does not support. */
class PasswordProtectedException : Exception("This PDF is password protected")

/**
 * [PageRasterizer] backed by the platform's `PdfRenderer` (PDFium). No PDF rendering code ships
 * inside the app; pages look exactly as they do in other Android apps on the same device.
 */
class PlatformRasterizer private constructor(
    private val renderer: PdfRenderer,
    override val drawnAnnotationKinds: Set<AnnotationKind>,
) : PageRasterizer {

    override val pageCount: Int = renderer.pageCount

    override fun pageSize(pageIndex: Int): FloatArray = renderer.openPage(pageIndex).use { page ->
        floatArrayOf(page.width.toFloat(), page.height.toFloat())
    }

    override fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float) {
        // A PDF page has no background of its own.
        bitmap.eraseColor(Color.WHITE)
        renderer.openPage(pageIndex).use { page ->
            val matrix = Matrix()
            matrix.setScale(scale, scale)
            matrix.postTranslate(-offsetX, -offsetY)
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
    }

    override fun close() {
        try {
            renderer.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        val FACTORY = PageRasterizer.Factory { file -> open(file) }

        @Throws(IOException::class, PasswordProtectedException::class)
        fun open(file: File): PlatformRasterizer {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val scratchDir = file.absoluteFile.parentFile ?: file
            try {
                // On success the renderer owns the descriptor and closes it.
                val renderer = RendererFactory.create(pfd, scratchDir)
                // What this device's renderer draws besides page content is measured, not assumed.
                return PlatformRasterizer(renderer, AnnotationProbe.drawnKinds(scratchDir))
            } catch (e: SecurityException) {
                closeQuietly(pfd)
                throw PasswordProtectedException()
            } catch (e: IOException) {
                closeQuietly(pfd)
                throw e
            } catch (e: Exception) {
                closeQuietly(pfd)
                throw IOException(e.message ?: "Cannot read this PDF", e)
            }
        }

        private fun closeQuietly(pfd: ParcelFileDescriptor) {
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }

        /**
         * Accepts a file written by the engine only if the platform's own PDF implementation
         *  - opens it and agrees on the page count,
         *  - can draw every page that was touched,
         *  - for a page whose content was rewritten, draws it **identically to before outside
         *    the edited area** (see [RenderComparison]), and
         *  - draws pages that were only moved, or copied in from another document, **exactly
         *    like the page they came from**.
         * This is the gate every edit passes before it may replace the user's document.
         */
        val VERIFIER = SaveVerifier { candidate, previous, check ->
            open(candidate).use { after ->
                if (after.pageCount != check.expectedPageCount) {
                    throw IOException("Page count is ${after.pageCount} instead of ${check.expectedPageCount}")
                }
                var before: PlatformRasterizer? = null
                val others = HashMap<File, PlatformRasterizer>()
                try {
                    for (change in check.changes) {
                        val size = after.pageSize(change.pageIndex)
                        if (size[0] <= 0f || size[1] <= 0f) throw IOException("Page ${change.pageIndex + 1} has no size")
                        if (!change.contentChanged) {
                            // Annotations do not alter how page content renders; just prove the page still draws.
                            val probe = createBitmap(48, 48)
                            try {
                                after.render(change.pageIndex, probe, 48f / size[0], 0f, 0f)
                            } finally {
                                probe.recycle()
                            }
                            continue
                        }
                        val old = before ?: open(previous).also { before = it }
                        val pictures = Pictures.of(old, change.pageIndex, after, change.pageIndex)
                        // The engine and the renderer normally agree on the page size; if not (a PDF
                        // "UserUnit"), the change's coordinates are converted.
                        val shown = pictures.pageWidth
                        val unitScale = if (change.pageSize.width > 0f && kotlin.math.abs(change.pageSize.width - shown) > 1.5f) {
                            shown / change.pageSize.width
                        } else {
                            1f
                        }
                        val different = pictures.differingPixels(RenderComparison.mask(change, pictures.scale, unitScale))
                        if (different > pictures.tolerated) {
                            throw IOException("The edit would also change other parts of page ${change.pageIndex + 1} ($different pixels differ)")
                        }
                    }
                    for (pair in check.unchanged) {
                        val old = before ?: open(previous).also { before = it }
                        val pictures = Pictures.of(old, pair.before, after, pair.after)
                        val different = pictures.differingPixels(emptyList())
                        if (different > pictures.tolerated) {
                            throw IOException("Page ${pair.after + 1} would no longer look as it did ($different pixels differ)")
                        }
                    }
                    for (copy in check.copied) {
                        val source = others.getOrPut(copy.source) { open(copy.source) }
                        val pictures = Pictures.of(source, copy.sourcePage, after, copy.page)
                        val different = pictures.differingPixels(emptyList())
                        if (different > pictures.tolerated) {
                            throw IOException("Page ${copy.page + 1} would not look like the page it was copied from ($different pixels differ)")
                        }
                    }
                } finally {
                    before?.close()
                    others.values.forEach { it.close() }
                }
            }
        }

        private const val COMPARE_WIDTH = 520f
        private const val COMPARE_MAX_HEIGHT = 1400f
    }

    /** Small pictures of two pages that are expected to look alike. */
    private class Pictures(
        val before: IntArray,
        val after: IntArray,
        val width: Int,
        val height: Int,
        /** Pixels per point. */
        val scale: Float,
        /** Width of the page in the renderer's points. */
        val pageWidth: Float,
    ) {
        val tolerated: Int get() = RenderComparison.tolerated(width, height)

        fun differingPixels(masked: List<IntArray>): Int = RenderComparison.differingPixels(before, after, width, height, masked)

        companion object {
            @Throws(IOException::class)
            fun of(old: PlatformRasterizer, oldPage: Int, new: PlatformRasterizer, newPage: Int): Pictures {
                if (oldPage !in 0 until old.pageCount) throw IOException("There is no page ${oldPage + 1} to compare with")
                val size = new.pageSize(newPage)
                if (size[0] <= 0f || size[1] <= 0f) throw IOException("Page ${newPage + 1} has no size")
                val oldSize = old.pageSize(oldPage)
                if (oldSize[0] != size[0] || oldSize[1] != size[1]) throw IOException("Page ${newPage + 1} changed size")
                val scale = minOf(COMPARE_WIDTH / size[0], COMPARE_MAX_HEIGHT / size[1])
                val width = maxOf(1, (size[0] * scale).toInt())
                val height = maxOf(1, (size[1] * scale).toInt())
                val a = IntArray(width * height)
                val b = IntArray(width * height)
                val bitmap = createBitmap(width, height)
                try {
                    old.render(oldPage, bitmap, scale, 0f, 0f)
                    bitmap.getPixels(a, 0, width, 0, 0, width, height)
                    new.render(newPage, bitmap, scale, 0f, 0f)
                    bitmap.getPixels(b, 0, width, 0, 0, width, height)
                } finally {
                    bitmap.recycle()
                }
                return Pictures(a, b, width, height, scale, size[0])
            }
        }
    }
}
