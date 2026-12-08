package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBoolean
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.PdfPoint
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import java.util.Locale
import kotlin.math.min

/**
 * Puts a picture on a page, on top of what the page shows.
 *
 * The picture becomes part of the page's content, as if it had been printed there. It is not
 * an annotation: every PDF viewer shows page content, prints it, and offers no way to move or
 * remove it by accident.
 *
 * ## What is written
 * Nothing that is in the file is rewritten. The page gets a new list of content streams: the
 * ones it had, in the same order, and behind them one small new stream that draws the
 * picture. The picture itself is stored once per document and drawn from wherever it is
 * placed, so a second signature costs a few hundred bytes.
 *
 * ## Starting from a clean state
 * What is added behind the content of a page meets whatever that content left in force (see
 * [ContentEnd]). A picture drawn into a coordinate system that the page had scaled down and
 * mirrored would come out small and upside down somewhere else; one drawn inside a layer that
 * is switched off would not come out at all. So unless the content demonstrably leaves nothing
 * behind, it is put between a `q` in a new stream in front of it and a `Q` in the new stream
 * behind it, after everything it left open has been closed. After that `Q` the state is the
 * one a page starts with, whatever the content did.
 */
internal object ImageStamp {

    /** Prefix of the names under which pictures are added to a page's resources. */
    const val IMAGE_PREFIX = "LSPIm"

    /**
     * Where a picture of [imageWidth] × [imageHeight] pixels goes on a page of size [page]: as
     * large as fits into [maxWidth] × [maxHeight] with its proportions kept, with its middle
     * at [center] – or as near to it as possible, because the picture stays on the page whole.
     */
    fun boxFor(page: PageSize, center: PdfPoint, maxWidth: Float, maxHeight: Float, imageWidth: Int, imageHeight: Int): Quad {
        require(maxWidth > 0f && maxHeight > 0f && maxWidth.isFinite() && maxHeight.isFinite()) { "A picture needs room" }
        require(center.x.isFinite() && center.y.isFinite()) { "A picture needs a place" }
        val limitW = min(maxWidth, page.width)
        val limitH = min(maxHeight, page.height)
        val aspect = imageWidth.toFloat() / imageHeight.toFloat()
        var w = limitW
        var h = w / aspect
        if (h > limitH) {
            h = limitH
            w = h * aspect
        }
        val left = (center.x - w / 2f).coerceIn(0f, page.width - w)
        val top = (center.y - h / 2f).coerceIn(0f, page.height - h)
        return Quad(left, top, left + w, top, left + w, top + h, left, top + h)
    }

    /**
     * Draws [image] into [box] (display space) on [page].
     *
     * Only the page's own dictionary is changed, which the caller has to save; everything else
     * is new. The content streams the page had are neither read into new ones nor changed.
     */
    fun place(doc: PDDocument, page: PDPage, geom: PageGeometry, box: Quad, image: StampImage) {
        val end = ContentEnd.of(page)

        // 1. The picture, and a name for it on this page.
        val picture = pictureObject(doc, image)
        val resources = ResourceEditor(page.resources?.cosObject)
        val name = resources.nameOf(COSName.XOBJECT, picture)
            ?: resources.add(COSName.XOBJECT, IMAGE_PREFIX, picture)

        // 2. What the new stream says: close what was left open, then draw. The picture's own
        //    space is the unit square, bottom left to top right; the matrix lays that square
        //    onto the box. The box is upright as the page is displayed, which on a page that
        //    is shown turned means turned the other way in the page's own coordinates.
        val d2u = geom.displayToUser
        fun ux(x: Float, y: Float) = d2u.x(x.toDouble(), y.toDouble())
        fun uy(x: Float, y: Float) = d2u.y(x.toDouble(), y.toDouble())
        val ox = ux(box.x4, box.y4)
        val oy = uy(box.x4, box.y4)
        val matrix = doubleArrayOf(
            ux(box.x3, box.y3) - ox, uy(box.x3, box.y3) - oy, // along the bottom edge
            ux(box.x1, box.y1) - ox, uy(box.x1, box.y1) - oy, // up the left edge
            ox, oy,
        )
        val text = StringBuilder()
        if (!end.clean) {
            if (end.inText) text.append("ET\n")
            repeat(end.openMarks) { text.append("EMC\n") }
            repeat(end.unclosedSaves + 1) { text.append("Q\n") }
        }
        text.append("q\n")
        for (v in matrix) text.append(number(v)).append(' ')
        text.append("cm\n/").append(name.name).append(" Do\nQ\n")

        // 3. The page's content: what it had, between the two new streams.
        val contents = COSArray()
        if (!end.clean) {
            // One q for the Q above, and one for each surplus Q in the content (see ContentEnd).
            contents.add(stream(doc, "q\n".repeat(end.strayRestores + 1)))
        }
        val had = page.cosObject.getDictionaryObject(COSName.CONTENTS)
        when (had) {
            // the reference rather than the stream, so that it is written as a reference
            is COSStream -> contents.add(page.cosObject.getItem(COSName.CONTENTS) ?: had)
            is COSArray -> for (i in 0 until had.size()) contents.add(had.get(i))
            else -> Unit
        }
        contents.add(stream(doc, text.toString()))
        page.cosObject.setItem(COSName.CONTENTS, contents)
        if (resources.modified) page.setResources(PDResources(resources.dict))

        // 4. Whatever the content was, it must now end in the state a page starts with.
        val now = ContentEnd.of(page)
        if (!now.clean) throw PdfEditException(PdfEditException.Reason.FAILED, "The content of the page could not be closed")
    }

    private fun stream(doc: PDDocument, content: String): COSStream {
        val stream = doc.document.createCOSStream()
        // A few dozen bytes: packing them would make them longer.
        stream.createOutputStream().use { it.write(content.toByteArray(Charsets.US_ASCII)) }
        return stream
    }

    /** A number as content streams take it: plain decimals, no exponent, no needless zeros. */
    private fun number(v: Double): String {
        val s = String.format(Locale.US, "%.5f", v)
        val trimmed = s.trimEnd('0').trimEnd('.')
        return if (trimmed.isEmpty() || trimmed == "-" || trimmed == "-0") "0" else trimmed
    }

    // ---------------------------------------------------------------------------------------------
    // The picture
    // ---------------------------------------------------------------------------------------------

    /**
     * The picture as an object of the document: the one that is there already if this very
     * picture was placed before, a new one otherwise.
     *
     * Colour and opacity are stored apart, as PDF wants them: three bytes of colour per pixel,
     * and a second picture of the same size, one byte per pixel, that says how opaque each
     * pixel is. The second one is left out when every pixel is opaque.
     */
    private fun pictureObject(doc: PDDocument, image: StampImage): COSStream {
        val count = image.width * image.height
        val rgb = ByteArray(count * 3)
        val alpha = ByteArray(count)
        var opaque = true
        val pixels = image.pixels
        for (i in 0 until count) {
            val p = pixels[i]
            val a = p ushr 24
            if (a != 0xFF) opaque = false
            alpha[i] = a.toByte()
            rgb[i * 3] = (p shr 16).toByte()
            rgb[i * 3 + 1] = (p shr 8).toByte()
            rgb[i * 3 + 2] = p.toByte()
        }
        val mask = if (opaque) null else alpha
        existing(doc, image.width, image.height, rgb, mask)?.let { return it }

        val picture = samples(doc, image.width, image.height, COSName.DEVICERGB, rgb)
        if (mask != null) picture.setItem(COSName.SMASK, samples(doc, image.width, image.height, COSName.DEVICEGRAY, mask))
        return picture
    }

    private fun samples(doc: PDDocument, width: Int, height: Int, colorSpace: COSName, data: ByteArray): COSStream {
        val stream = doc.document.createCOSStream()
        stream.setItem(COSName.TYPE, COSName.XOBJECT)
        stream.setItem(COSName.SUBTYPE, COSName.IMAGE)
        stream.setInt(COSName.WIDTH, width)
        stream.setInt(COSName.HEIGHT, height)
        stream.setItem(COSName.COLORSPACE, colorSpace)
        stream.setInt(COSName.BITS_PER_COMPONENT, 8)
        // Asks viewers to smooth the picture when it is shown larger than it is.
        stream.setItem(COSName.INTERPOLATE, COSBoolean.TRUE)
        stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(data) }
        return stream
    }

    /**
     * A picture in the document that is, sample for sample, the one to be placed. Being "one
     * of ours" is not taken on trust from a name or a mark: a picture qualifies only if it
     * says nothing but what [samples] writes, and unpacks to exactly these bytes.
     */
    private fun existing(doc: PDDocument, width: Int, height: Int, rgb: ByteArray, alpha: ByteArray?): COSStream? {
        val candidates = try {
            doc.document.getObjectsByType(COSName.XOBJECT)
        } catch (_: Exception) {
            return null
        }
        for (candidate in candidates) {
            val picture = candidate.`object` as? COSStream ?: continue
            if (!plainSamples(picture, width, height, COSName.DEVICERGB, mayHaveMask = true)) continue
            val mask = picture.getDictionaryObject(COSName.SMASK)
            if ((mask == null) != (alpha == null)) continue
            if (mask != null && (mask !is COSStream || !plainSamples(mask, width, height, COSName.DEVICEGRAY, mayHaveMask = false))) continue
            if (!holds(picture, rgb)) continue
            if (mask != null && !holds(mask as COSStream, alpha!!)) continue
            return picture
        }
        return null
    }

    private val SAMPLE_KEYS = hashSetOf(
        COSName.TYPE, COSName.SUBTYPE, COSName.WIDTH, COSName.HEIGHT, COSName.COLORSPACE,
        COSName.BITS_PER_COMPONENT, COSName.INTERPOLATE, COSName.LENGTH, COSName.FILTER,
    )

    /** True when the stream describes its samples exactly as [samples] does, and adds nothing. */
    private fun plainSamples(stream: COSStream, width: Int, height: Int, colorSpace: COSName, mayHaveMask: Boolean): Boolean {
        for (key in stream.keySet()) {
            if (key in SAMPLE_KEYS) continue
            if (mayHaveMask && key == COSName.SMASK) continue
            // anything else may change what the samples mean, or when they are shown
            return false
        }
        return stream.getDictionaryObject(COSName.SUBTYPE) == COSName.IMAGE &&
            stream.getInt(COSName.WIDTH, -1) == width &&
            stream.getInt(COSName.HEIGHT, -1) == height &&
            stream.getDictionaryObject(COSName.COLORSPACE) == colorSpace &&
            stream.getInt(COSName.BITS_PER_COMPONENT, -1) == 8 &&
            stream.getDictionaryObject(COSName.FILTER) == COSName.FLATE_DECODE
    }

    /** True when the stream unpacks to exactly [expected]. */
    private fun holds(stream: COSStream, expected: ByteArray): Boolean = try {
        stream.createInputStream().use { input ->
            val buffer = ByteArray(1 shl 14)
            var position = 0
            var same = true
            while (same) {
                val n = input.read(buffer)
                if (n < 0) break
                if (position + n > expected.size) {
                    same = false
                } else {
                    for (i in 0 until n) {
                        if (buffer[i] != expected[position + i]) {
                            same = false
                            break
                        }
                    }
                    position += n
                }
            }
            same && position == expected.size
        }
    } catch (_: Exception) {
        false
    }
}
