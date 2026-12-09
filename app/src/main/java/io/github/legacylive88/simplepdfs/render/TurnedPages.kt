package io.github.legacylive88.simplepdfs.render

import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import io.github.legacylive88.simplepdfs.pdfcore.PageFrame
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Makes up for a defect of the platform's PDF renderer on Android 7.
 *
 * A page can say that it is to be shown turned (`/Rotate`), and its boxes need not begin at
 * the origin of its coordinates (a crop box, or a media box such as `[100 100 712 892]`). A
 * renderer has to take both into account. Android 7.0 does so when asked for a whole page –
 * and forgets both when the caller hands it a transform, which is how this app asks for the
 * part of a page that is on the screen. Such a page then comes out not turned, cut
 * off, and shifted; everything the app itself draws over it (highlights, the selection) and
 * every check of an edit against the drawn page is in the right place, and so no longer on
 * the text. Android 14 and 16 do it right; the versions in between have not been run (7.1,
 * which has the renderer of 7.0, among them).
 *
 * So the app does not go by the Android version. It finds out by trying, once per run
 * ([rendererForgetsFrames]): it draws a tiny page of its own that is turned and does not
 * begin at the origin, and looks where a black square on it ends up.
 *
 * Where the renderer forgets, it is told: the transform the app hands over is preceded by
 * what the renderer left out ([correction]), worked out from the page's frame as the engine
 * reads it from the file.
 *
 * Found by the on-device tests for signing on an Android 7.0 emulator; guarded by
 * `ViewerDeviceTest.everyPageIsDrawnAsThePlatformDrawsAWholePage` and `TurnedPagesTest`.
 */
internal object TurnedPages {

    /**
     * What a renderer that forgets a page's frame has to be handed first, as the nine values
     * of an `android.graphics.Matrix`; null for a page that needs nothing.
     *
     * Such a renderer puts a point (x, y) of the page's own coordinates at (x, H − y), H being
     * the height of the page as displayed, and applies the caller's transform to that. It
     * belongs at `frame(x, y)`. So the caller's transform is preceded by the mapping that
     * takes (x, H − y) to `frame(x, y)`.
     */
    fun correction(frame: PageFrame): FloatArray? {
        if (frame.isPlain) return null
        val h = frame.height
        return floatArrayOf(
            frame.a, -frame.c, frame.c * h + frame.e,
            frame.b, -frame.d, frame.d * h + frame.f,
            0f, 0f, 1f,
        )
    }

    /**
     * The transform to hand to the renderer for a part of a page: the page's [correction]
     * first, if it has one, then [scale] pixels per point, then the shift that puts page pixel
     * ([offsetX], [offsetY]) at the top left corner of the bitmap.
     */
    fun transform(correction: FloatArray?, scale: Float, offsetX: Float, offsetY: Float): Matrix {
        val matrix = Matrix()
        if (correction != null) matrix.setValues(correction)
        matrix.postScale(scale, scale)
        matrix.postTranslate(-offsetX, -offsetY)
        return matrix
    }

    @Volatile
    private var result: Boolean? = null

    /**
     * Whether this device's renderer forgets how a page is turned and where it begins when it
     * is handed a transform, and draws the page right once it is told ([correction]).
     * Measured on first use (a few milliseconds, so not on the main thread) and remembered
     * for the life of the process. If the measurement itself fails, or shows anything else
     * than one of the two known behaviours, the renderer is left alone.
     *
     * @param scratchDir a writable directory for a temporary file
     */
    fun rendererForgetsFrames(scratchDir: File): Boolean {
        result?.let { return it }
        synchronized(this) {
            result?.let { return it }
            val measured = try {
                measure(scratchDir)
            } catch (_: Throwable) {
                false
            }
            result = measured
            return measured
        }
    }

    // The probe page: 40 x 20 points beginning at (10, 10), shown turned by a quarter – so 20
    // wide and 40 high – with a black square of 10 points in the corner that is shown top left.
    private const val ORIGIN = 10
    private const val LONG = 40
    private const val SHORT = 20
    private const val SQUARE = 10

    /** The frame of the probe page, as the engine would read it from [document]. */
    internal val PROBE_FRAME = PageFrame(0f, 1f, 1f, 0f, -ORIGIN.toFloat(), -ORIGIN.toFloat(), SHORT.toFloat(), LONG.toFloat())

    private fun measure(dir: File): Boolean {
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
                    val bitmap = createBitmap(SHORT, LONG)
                    try {
                        // Where the square is with nothing said: top left, as displayed – or, the
                        // page neither turned nor moved to its beginning, further down and right.
                        fun squareIsWhereItBelongs(matrix: Matrix): Boolean? {
                            bitmap.eraseColor(Color.WHITE)
                            // exactly the call PlatformRasterizer.render makes
                            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val right = AnnotationProbe.isDark(bitmap[SQUARE / 2, SQUARE / 2])
                            val forgotten = AnnotationProbe.isDark(bitmap[ORIGIN + SQUARE / 2, LONG - ORIGIN - SQUARE / 2])
                            return if (right == forgotten) null else right
                        }
                        if (squareIsWhereItBelongs(transform(null, 1f, 0f, 0f)) != false) return false
                        // and told, the renderer draws it right
                        return squareIsWhereItBelongs(transform(correction(PROBE_FRAME), 1f, 0f, 0f)) == true
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    /** The probe document: one page as described above. */
    internal fun document(): ByteArray {
        val content = "0 g $ORIGIN $ORIGIN $SQUARE $SQUARE re f"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [$ORIGIN $ORIGIN ${ORIGIN + LONG} ${ORIGIN + SHORT}] /Rotate 90 " +
                "/Resources << >> /Contents 4 0 R >>",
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
