package io.github.legacylive88.simplepdfs.render

import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/**
 * Finds out, by trying, where exactly this device's renderer draws what is on a page whose
 * size is not a whole number of points.
 *
 * Android's renderer counts pages in whole points: A4, 595.28 x 841.89 points, is reported
 * as 595 x 841. What it then does with the fraction differs (see
 * [RenderComparison.placesAsDrawn]): some versions draw the page *fitted* into the size they
 * report, everything a fraction of a percent smaller; others draw it *true to size* and leave
 * the fraction off at the right and at the bottom. Near the far corner of a sheet of A4 the
 * two are close to a whole point apart.
 *
 * For most of what the app does that is neither here nor there: a tap finds the same word
 * either way. It matters where the app has looked at the *picture* of a page and then tells
 * the engine where in the *file* something goes – a tick that is to sit in a box of a few
 * points must not be most of a point off. So the app draws a tiny page of its own once per
 * run, 20.8 points wide and high with a black square on it, and looks where the square ends.
 */
internal object PageFit {

    /**
     * Renderer points for each point of a page as the engine measures it, across the page
     * and down: what a place in the file is multiplied by to get the place in the picture.
     */
    class Scale(val across: Float, val down: Float)

    /**
     * @param shownWidth the size of the page as the renderer reports it
     * @param pageWidth the size of the page as the engine reads it from the file
     * @param fitted what [drawsFitted] says of the renderer
     */
    fun scale(shownWidth: Float, shownHeight: Float, pageWidth: Float, pageHeight: Float, fitted: Boolean): Scale {
        if (!(shownWidth > 0f) || !(shownHeight > 0f) || !(pageWidth > 0f) || !(pageHeight > 0f)) return Scale(1f, 1f)
        if (fitted) return Scale(shownWidth / pageWidth, shownHeight / pageHeight)
        // True to size: a point is a point, unless the two count in different units on
        // purpose (a page with a unit of its own) – the same rule as everywhere else in the app.
        val unit = if (abs(shownWidth - pageWidth) > UNIT_SLACK) shownWidth / pageWidth else 1f
        return Scale(unit, unit)
    }

    /** Sizes further apart than this many points are not a matter of fractions (as in `DocumentViewModel.ratio`). */
    const val UNIT_SLACK = 1.5f

    @Volatile
    private var result: Boolean? = null

    /**
     * Whether this device's renderer draws a page fitted into the whole points it reports
     * (true) or true to size (false). Measured on first use (a few milliseconds, so not on
     * the main thread) and remembered for the life of the process. If the measurement itself
     * fails, or shows neither of the two, the renderer is taken to fit: that is what the
     * renderers of the last years do.
     *
     * @param scratchDir a writable directory for a temporary file
     */
    fun drawsFitted(scratchDir: File): Boolean {
        result?.let { return it }
        synchronized(this) {
            result?.let { return it }
            val measured = try {
                measure(scratchDir)
            } catch (_: Throwable) {
                null
            }
            lastMeasured = measured
            result = measured ?: true
            return measured ?: true
        }
    }

    /** What the measurement itself said, for the tests on devices: null when it could not tell. */
    @Volatile
    internal var lastMeasured: Boolean? = null

    // The probe page: 20.8 x 20.8 points with a black square from 4 to 16 points in both
    // directions, counted from the bottom left as PDF does. Counted from the top, it ends
    // 16.8 points down.
    internal const val SIDE = 20.8f
    private const val FROM = 4
    private const val TO = 16
    internal const val RIGHT = TO.toFloat()
    internal const val BOTTOM = SIDE - FROM

    /** Pixels per point the probe is drawn at. */
    internal const val PIXELS = 8f

    /** How far from where it is expected the edge of the square may be seen, in pixels. */
    private const val GIVE = 1.5f

    private fun measure(dir: File): Boolean? {
        val file = File.createTempFile("probe", ".pdf", dir)
        try {
            file.writeBytes(document())
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try {
                RendererFactory.create(pfd, dir)
            } catch (e: Throwable) {
                pfd.close()
                throw e
            }
            renderer.use {
                renderer.openPage(0).use { page ->
                    // room for the square wherever either way of drawing puts it
                    val side = ((SIDE + 2f) * PIXELS).toInt()
                    val bitmap = createBitmap(side, side)
                    try {
                        bitmap.eraseColor(Color.WHITE)
                        // exactly the call PlatformRasterizer.render makes
                        page.render(bitmap, null, TurnedPages.transform(null, PIXELS, 0f, 0f), PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val pixels = IntArray(side * side)
                        bitmap.getPixels(pixels, 0, side, 0, 0, side, side)
                        return judge(pixels, side, page.width.toFloat(), page.height.toFloat())
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    /**
     * What a picture of the probe page says: fitted (true), true to size (false), or null
     * when the square ends where neither would put it – or where both would.
     *
     * @param pixels the picture, [side] pixels wide and high, drawn at [PIXELS] per point
     * @param reportedWidth the size of the probe page as the renderer reports it
     */
    internal fun judge(pixels: IntArray, side: Int, reportedWidth: Float, reportedHeight: Float): Boolean? {
        // through the middle of the square, which is at the same place either way
        val middle = ((FROM + TO) / 2f * PIXELS).toInt()
        if (middle >= side) return null
        var right = -1
        var bottom = -1
        for (i in 0 until side) {
            if (AnnotationProbe.isDark(pixels[middle * side + i])) right = i + 1
            if (AnnotationProbe.isDark(pixels[i * side + middle])) bottom = i + 1
        }
        if (right < 0 || bottom < 0) return null
        fun which(seen: Int, point: Float, reported: Float): Boolean? {
            val fitted = abs(seen - point * reported / SIDE * PIXELS) <= GIVE
            val trueToSize = abs(seen - point * PIXELS) <= GIVE
            return if (fitted == trueToSize) null else fitted
        }
        val across = which(right, RIGHT, reportedWidth)
        val down = which(bottom, BOTTOM, reportedHeight)
        return if (across == down) across else null
    }

    /** The probe document: one page as described above. */
    internal fun document(): ByteArray {
        val content = "0 g $FROM $FROM ${TO - FROM} ${TO - FROM} re f"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $SIDE $SIDE] /Resources << >> /Contents 4 0 R >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
        )
        val out = ByteArrayOutputStream()
        fun write(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        write("%PDF-1.4\n")
        val offsets = IntArray(objects.size)
        for ((i, body) in objects.withIndex()) {
            offsets[i] = out.size()
            write("${i + 1} 0 obj\n$body\nendobj\n")
        }
        val xref = out.size()
        write("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) write(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", offset))
        write("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }
}
