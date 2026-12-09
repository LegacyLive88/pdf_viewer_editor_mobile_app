package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import java.util.Locale

/**
 * Puts something behind the content of a page: a picture, a tick, a patch of paper colour.
 *
 * ## What is written
 * Nothing that is in the file is rewritten. The page gets a new list of content streams: the
 * ones it had, in the same order, and behind them one small new stream that draws what is
 * added.
 *
 * ## Starting from a clean state
 * What is added behind the content of a page meets whatever that content left in force (see
 * [ContentEnd]). Something drawn into a coordinate system that the page had scaled down and
 * mirrored would come out small and upside down somewhere else; drawn inside a layer that is
 * switched off it would not come out at all. So unless the content demonstrably leaves nothing
 * behind, it is put between a `q` in a new stream in front of it and a `Q` in a new stream
 * behind it, after everything it left open has been closed. After that `Q` the state is the
 * one a page starts with, whatever the content did.
 *
 * What closes the page's own content is a stream of its own, apart from what is added. So
 * what was added can be taken away again by taking its stream off the list ([remove]), and
 * the page is left in order.
 */
internal object ContentAppend {

    /**
     * Adds [body] behind the content of [page]. It is drawn in the state a page starts with,
     * and has to leave that state as it found it (`q … Q`).
     *
     * Only the page's own dictionary is changed, which the caller has to save; everything
     * else is new. The content streams the page had are neither read into new ones nor changed.
     *
     * @return the stream that was added
     */
    fun behind(doc: PDDocument, page: PDPage, body: String): COSStream {
        val end = ContentEnd.of(page)
        val contents = COSArray()
        if (!end.clean) {
            // One q for the Q below, and one for each surplus Q in the content (see ContentEnd).
            contents.add(stream(doc, "q\n".repeat(end.strayRestores + 1)))
        }
        addAll(contents, page)
        if (!end.clean) {
            val closing = StringBuilder()
            if (end.inText) closing.append("ET\n")
            repeat(end.openMarks) { closing.append("EMC\n") }
            repeat(end.unclosedSaves + 1) { closing.append("Q\n") }
            contents.add(stream(doc, closing.toString()))
        }
        val added = stream(doc, body)
        contents.add(added)
        page.cosObject.setItem(COSName.CONTENTS, contents)

        // Whatever the content was, it must now end in the state a page starts with.
        val now = ContentEnd.of(page)
        if (!now.clean) throw PdfEditException(PdfEditException.Reason.FAILED, "The content of the page could not be closed")
        return added
    }

    /** The content streams of [page] in the order they are drawn; empty when it has none. */
    fun streams(page: PDPage): List<COSStream> {
        val list = ArrayList<COSStream>()
        when (val had = page.cosObject.getDictionaryObject(COSName.CONTENTS)) {
            is COSStream -> list.add(had)
            is COSArray -> for (i in 0 until had.size()) (had.getObject(i) as? COSStream)?.let { list.add(it) }
            else -> Unit
        }
        return list
    }

    /**
     * Takes [stream] off the list of the page's content streams. Only for a stream that draws
     * in a state of its own (`q … Q`, as everything does that [behind] adds): then nothing
     * after it depends on it, and the page ends as it ended with it.
     */
    fun remove(page: PDPage, stream: COSStream) {
        val had = page.cosObject.getDictionaryObject(COSName.CONTENTS) as? COSArray
            ?: throw PdfEditException(PdfEditException.Reason.FAILED, "The page has no list of content to take from")
        val contents = COSArray()
        var found = false
        for (i in 0 until had.size()) {
            if (!found && had.getObject(i) === stream) {
                found = true
                continue
            }
            contents.add(had.get(i))
        }
        if (!found) throw PdfEditException(PdfEditException.Reason.FAILED, "That is not part of the page's content")
        page.cosObject.setItem(COSName.CONTENTS, contents)
    }

    /** What the page has, as references rather than streams, so that they are written as references. */
    private fun addAll(contents: COSArray, page: PDPage) {
        when (val had = page.cosObject.getDictionaryObject(COSName.CONTENTS)) {
            is COSStream -> contents.add(page.cosObject.getItem(COSName.CONTENTS) ?: had)
            is COSArray -> for (i in 0 until had.size()) contents.add(had.get(i))
            else -> Unit
        }
    }

    private fun stream(doc: PDDocument, content: String): COSStream {
        val stream = doc.document.createCOSStream()
        // A few dozen bytes: packing them would make them longer.
        stream.createOutputStream().use { it.write(content.toByteArray(Charsets.US_ASCII)) }
        return stream
    }

    /** A number as content streams take it: plain decimals, no exponent, no needless zeros. */
    fun number(v: Double): String {
        val s = String.format(Locale.US, "%.5f", v)
        val trimmed = if (s.contains('.')) s.trimEnd('0').trimEnd('.') else s
        return if (trimmed.isEmpty() || trimmed == "-" || trimmed == "-0") "0" else trimmed
    }
}
