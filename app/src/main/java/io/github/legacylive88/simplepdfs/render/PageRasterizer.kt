package io.github.legacylive88.simplepdfs.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.PageFrames
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.PlacedPicture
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

    /**
     * Where [render] puts what is on a page whose size is not a whole number of the points
     * [pageSize] counts in: fitted into that size (true), or true to size with the fraction
     * left off (false). See [PageFit].
     */
    val drawsPagesFitted: Boolean get() = true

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
    /**
     * How each page is turned and cut for display, where the renderer has to be told
     * (Android 7, see [TurnedPages]); null where it works that out itself.
     */
    private val frames: PageFrames?,
    override val drawsPagesFitted: Boolean,
) : PageRasterizer {

    override val pageCount: Int = renderer.pageCount

    /** What the renderer is told about each page that was drawn so far; null for "nothing". */
    private val told = HashMap<Int, FloatArray?>()

    override fun pageSize(pageIndex: Int): FloatArray = renderer.openPage(pageIndex).use { page ->
        floatArrayOf(page.width.toFloat(), page.height.toFloat())
    }

    override fun render(pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float) {
        // A PDF page has no background of its own.
        bitmap.eraseColor(Color.WHITE)
        val turned = correction(pageIndex)
        renderer.openPage(pageIndex).use { page ->
            page.render(bitmap, null, TurnedPages.transform(turned, scale, offsetX, offsetY), PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
    }

    @Synchronized
    private fun correction(pageIndex: Int): FloatArray? {
        val frames = frames ?: return null
        if (told.containsKey(pageIndex)) return told[pageIndex]
        // A page the engine cannot make out is drawn as the renderer draws it left to itself.
        val made = frames.frame(pageIndex)?.let { TurnedPages.correction(it) }
        told[pageIndex] = made
        return made
    }

    override fun close() {
        try {
            renderer.close()
        } catch (_: Exception) {
        }
        frames?.close()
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
                // What this device's renderer draws besides page content is measured, not assumed;
                // and so is whether it has to be told how a page is turned, and where exactly
                // it puts a page that does not measure whole points.
                return PlatformRasterizer(
                    renderer, AnnotationProbe.drawnKinds(scratchDir), framesFor(file, scratchDir, renderer.pageCount),
                    PageFit.drawsFitted(scratchDir),
                )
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

        /**
         * The page frames of [file] as the engine reads them, on a device whose renderer has
         * to be told ([TurnedPages.rendererForgetsFrames]); null everywhere else, and when the
         * engine cannot read the file or counts other pages than the renderer: then pages are
         * drawn as the renderer draws them left to itself.
         */
        private fun framesFor(file: File, scratchDir: File, pageCount: Int): PageFrames? {
            if (!TurnedPages.rendererForgetsFrames(scratchDir)) return null
            val frames = try {
                PageFrames.open(file, scratchDir)
            } catch (_: Throwable) {
                return null
            }
            if (frames.pageCount != pageCount) {
                frames.close()
                return null
            }
            return frames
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
         *    the edited area** (see [RenderComparison]) – before being the page it was
         *    ([PageChange.previousIndex]); a page that the edit added must be **empty paper**
         *    outside it,
         *  - draws **what was moved at its new place as it drew it at the old one**, on the
         *    same page or on the page it came from ([PageChange.moves]), and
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
                        val pictures = if (change.isNew) {
                            // nothing to compare with: the page was not there
                            Pictures.ofNew(after, change.pageIndex)
                        } else {
                            val old = before ?: open(previous).also { before = it }
                            Pictures.of(old, change.previousIndex, after, change.pageIndex)
                        }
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
                            throw IOException(
                                if (change.isNew) {
                                    "Page ${change.pageIndex + 1}, which the edit added, would show more than what went on to it ($different pixels differ)"
                                } else {
                                    "The edit would also change other parts of page ${change.pageIndex + 1} ($different pixels differ)"
                                },
                            )
                        }
                        if (change.moves.isNotEmpty()) {
                            val old = before ?: open(previous).also { before = it }
                            var moved = 0
                            for ((from, group) in change.moves.groupBy { Triple(it.fromPage, it.dx, it.dy) }) {
                                val offset = RenderComparison.offsetFor(group[0], pictures.scale, unitScale)
                                val there = pictures.drawn(old, from.first, offset[0], offset[1])
                                moved += RenderComparison.differingPixelsInside(
                                    there, pictures.after, pictures.width, pictures.height,
                                    RenderComparison.movedRects(group, pictures.scale, unitScale),
                                )
                            }
                            if (moved > pictures.tolerated) {
                                throw IOException("What was moved would not look on page ${change.pageIndex + 1} as it looked where it was ($moved pixels differ)")
                            }
                        }
                        val picture = change.picture
                        if (picture != null) {
                            val old = before ?: open(previous).also { before = it }
                            // Something that was taken off the page is looked for the other way
                            // round: the page as it was is the page as it is now with that on it.
                            val off = if (picture.removed) {
                                pictureError(after, old, change.pageIndex, picture, change.pageSize, unitScale)
                            } else {
                                pictureError(old, after, change.pageIndex, picture, change.pageSize, unitScale)
                            }
                            lastPictureError = off
                            // (written so that a figure that is no number does not pass either)
                            if (!(off <= RenderComparison.PICTURE_TOLERANCE)) {
                                throw IOException(
                                    if (picture.removed) {
                                        "What was taken off page ${change.pageIndex + 1} would still show, or more than that would be gone (off by ${(off * 100).toInt()}%)"
                                    } else {
                                        "The picture would not show on page ${change.pageIndex + 1} as it should (off by ${(off * 100).toInt()}%)"
                                    },
                                )
                            }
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

        /**
         * Draws the part of the page where a picture was placed, before and after, in the
         * same number of pixels whatever its size on the page ([PICTURE_SIDE]), and measures
         * how far the result is from the picture laid over what was there (see
         * [RenderComparison.pictureError]).
         *
         * Where on the drawing that is depends on how the renderer lays out a page whose size
         * is not a whole number of points ([RenderComparison.placesAsDrawn]): the picture
         * counts as shown if it is in either place. At the scale of this check the two are up
         * to seven pixels apart, in the corner where most signatures go.
         */
        @Throws(IOException::class)
        private fun pictureError(
            old: PlatformRasterizer, new: PlatformRasterizer, pageIndex: Int, picture: PlacedPicture, pageSize: PageSize, unitScale: Float,
        ): Float {
            // ([old] is the page without the picture and [new] the page with it, whichever of the two was written last)
            val began = SystemClock.elapsedRealtime()
            val size = new.pageSize(pageIndex)
            val box = picture.box
            // as fitted into whole points and as true to size – or the one place there is
            val places = RenderComparison.placesAsDrawn(
                box.left, box.top, box.right, box.bottom, pageSize.width, pageSize.height, size[0], size[1], unitScale,
            )
            // the part to draw: the picture, wherever it may be, and a little around it, as far as the page goes
            val fromX = maxOf(0f, places.minOf { it[0] } - PICTURE_MARGIN)
            val fromY = maxOf(0f, places.minOf { it[1] } - PICTURE_MARGIN)
            val toX = minOf(size[0], places.maxOf { it[2] } + PICTURE_MARGIN)
            val toY = minOf(size[1], places.maxOf { it[3] } + PICTURE_MARGIN)
            if (toX - fromX < 1f || toY - fromY < 1f) throw IOException("The picture is not on page ${pageIndex + 1}")
            val scale = minOf(PICTURE_SCALE_MAX, PICTURE_SIDE / maxOf(toX - fromX, toY - fromY))
            val width = maxOf(1, kotlin.math.ceil((toX - fromX) * scale).toInt())
            val height = maxOf(1, kotlin.math.ceil((toY - fromY) * scale).toInt())
            val before = IntArray(width * height)
            val after = IntArray(width * height)
            val bitmap = createBitmap(width, height)
            try {
                old.render(pageIndex, bitmap, scale, fromX * scale, fromY * scale)
                bitmap.getPixels(before, 0, width, 0, 0, width, height)
                new.render(pageIndex, bitmap, scale, fromX * scale, fromY * scale)
                bitmap.getPixels(after, 0, width, 0, 0, width, height)
            } finally {
                bitmap.recycle()
            }
            val seen = RenderComparison.lookForPicture(
                before, after, width, height, picture.image,
                places.map { floatArrayOf((it[0] - fromX) * scale, (it[1] - fromY) * scale, (it[2] - fromX) * scale, (it[3] - fromY) * scale) },
            )
            lastPictureErrorWherePlaced = seen.offWherePlaced
            lastPictureDrawnFitted = if (places.size > 1) seen.place == 0 else null
            lastPictureCheckMillis = SystemClock.elapsedRealtime() - began
            return seen.off
        }

        /**
         * What the last check of a placed picture measured, for the tests that calibrate
         * [RenderComparison.PICTURE_TOLERANCE] on real devices.
         */
        @Volatile
        internal var lastPictureError = Float.NaN

        /** The same before a pixel around the place was looked at; equal to it when that was not needed. */
        @Volatile
        internal var lastPictureErrorWherePlaced = Float.NaN

        /** How long that check took, in milliseconds: drawing the part of the page twice and comparing. */
        @Volatile
        internal var lastPictureCheckMillis = 0L

        /**
         * Where that check found the picture, on a page whose size is not a whole number of
         * points: where a renderer that fits the page into whole points draws it (true), or
         * where one that draws the page true to size does (false). Null where the two are the
         * same place. This is how the tests learn which of the two a device does; the check
         * itself looks in both places every time and keeps nothing from one time to the next.
         */
        @Volatile
        internal var lastPictureDrawnFitted: Boolean? = null

        private const val COMPARE_WIDTH = 520f
        private const val COMPARE_MAX_HEIGHT = 1400f

        /** Points drawn around a placed picture when it is checked. */
        private const val PICTURE_MARGIN = 4f

        /**
         * Pixels the part of the page with a placed picture is drawn on, along its longer
         * side, when it is checked. Sizes are relative to the page, so a small signature on a
         * small page may be a few points wide; drawn at a fixed scale it would be a few
         * pixels of thinned-out lines, where one pixel more or less is a large share. Every
         * picture is looked at in about the same number of pixels instead.
         */
        private const val PICTURE_SIDE = 800f

        /** … but no finer than this many pixels per point, which is past what the screen shows zoomed in. */
        private const val PICTURE_SCALE_MAX = 8f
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

        /**
         * Page [pageIndex] of [r] drawn at the scale and in the size of these pictures, with
         * page pixel ([offsetX], [offsetY]) on the top left.
         */
        @Throws(IOException::class)
        fun drawn(r: PlatformRasterizer, pageIndex: Int, offsetX: Float, offsetY: Float): IntArray {
            if (pageIndex !in 0 until r.pageCount) throw IOException("There is no page ${pageIndex + 1} to compare with")
            val out = IntArray(width * height)
            val bitmap = createBitmap(width, height)
            try {
                r.render(pageIndex, bitmap, scale, offsetX, offsetY)
                bitmap.getPixels(out, 0, width, 0, 0, width, height)
            } finally {
                bitmap.recycle()
            }
            return out
        }

        companion object {
            /** A page that was added, and what it would be if it were empty paper. */
            @Throws(IOException::class)
            fun ofNew(new: PlatformRasterizer, newPage: Int): Pictures {
                val size = new.pageSize(newPage)
                if (size[0] <= 0f || size[1] <= 0f) throw IOException("Page ${newPage + 1} has no size")
                val scale = minOf(COMPARE_WIDTH / size[0], COMPARE_MAX_HEIGHT / size[1])
                val width = maxOf(1, (size[0] * scale).toInt())
                val height = maxOf(1, (size[1] * scale).toInt())
                val paper = IntArray(width * height) { Color.WHITE }
                val b = IntArray(width * height)
                val bitmap = createBitmap(width, height)
                try {
                    new.render(newPage, bitmap, scale, 0f, 0f)
                    bitmap.getPixels(b, 0, width, 0, 0, width, height)
                } finally {
                    bitmap.recycle()
                }
                return Pictures(paper, b, width, height, scale, size[0])
            }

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
