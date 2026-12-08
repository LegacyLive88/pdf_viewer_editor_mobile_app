package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSDocument
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObjectKey
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.RandomAccessRead
import com.tom_roush.pdfbox.pdfparser.PDFXRefStream
import com.tom_roush.pdfbox.pdfwriter.COSWriter
import com.tom_roush.pdfbox.pdfwriter.COSWriterXRefEntry
import java.io.OutputStream
import java.util.Collections
import kotlin.math.max

/**
 * Writes a PDF *incremental update*: the original file byte for byte, followed by only the
 * objects that changed. The original content is never rewritten, which is what makes saving
 * "over the same file" safe – an interrupted save can at worst leave a damaged tail behind an
 * intact document.
 *
 * This subclass corrects two things in PdfBox-Android's writer, both found by checking its
 * output with qpdf:
 *
 * 1. **Trailer `/Size`.** For classic cross-reference tables the library sets `/Size` to
 *    *highest object number written in this update + 1*. That is only right when the update
 *    adds new objects. An update that merely rewrites existing ones (for example deleting a
 *    highlight) would shrink `/Size`, and readers are entitled to ignore every object numbered
 *    at or above it – PDFium does. Here `/Size` is always one more than the highest object
 *    number in the whole file.
 *
 * 2. **Cross-reference streams.** For files that use them, the library writes a new
 *    cross-reference stream that lacks the entry for itself. Most readers tolerate that, strict
 *    ones warn. Here the stream is rebuilt with that entry included.
 *
 * It also leaves a **note in the file** ([HISTORY]) saying what kind of edits this app has
 * appended to it. An appended edit hides what it replaces but does not remove it from the
 * file, and the note is how the app knows, also the next time the file is opened, that a copy
 * to hand on has to be written from scratch ([Exporter]). The note is a private entry in the
 * file's trailer, which other programs ignore; cutting the file back to an earlier length
 * (Undo) brings back the note as it was then.
 */
internal class IncrementWriter(
    output: OutputStream,
    source: RandomAccessRead,
    objects: Set<COSDictionary>,
    private val document: COSDocument,
    /** `/Size` of the file the update is appended to. */
    private val baseSize: Long,
    /** Value of the note [HISTORY] for the file with this update: a combination of the flags below. */
    private val history: Int,
) : COSWriter(output, source, objects) {

    private var writingXrefStream = false

    override fun doWriteTrailer(doc: COSDocument) {
        standardOutput.write(TRAILER)
        standardOutput.writeEOL()

        val trailer = doc.trailer
        Collections.sort(xRefEntries)
        // `number` is the highest object number in use: the highest of the original file, raised
        // by every new object this update added.
        trailer.setLong(COSName.SIZE, max(number + 1, baseSize))
        if (!doc.isXRefStream) trailer.removeItem(COSName.XREF_STM)
        trailer.removeItem(COSName.DOC_CHECKSUM)
        trailer.getCOSArray(COSName.ID)?.isDirect = true
        trailer.setInt(HISTORY, history)
        trailer.accept(this)
    }

    override fun doWriteObject(obj: COSBase) {
        if (!writingXrefStream && obj is COSStream && COSName.XREF == obj.getCOSName(COSName.TYPE)) {
            // The library has just built the cross-reference stream for this update and is about
            // to write it at the current position, as the next free object number. Build it
            // again, this time including the entry that describes the stream itself.
            val rebuilt = PDFXRefStream(document)
            for (entry in xRefEntries) rebuilt.addEntry(entry)
            rebuilt.addEntry(COSWriterXRefEntry(standardOutput.pos, obj, COSObjectKey(number + 1, 0)))
            rebuilt.addTrailerInfo(document.trailer)
            rebuilt.setSize(max(number + 2, baseSize))
            val stream = rebuilt.stream
            // a cross-reference stream is the trailer of such a file
            stream.setInt(HISTORY, history)
            writingXrefStream = true
            try {
                super.doWriteObject(stream)
            } finally {
                writingXrefStream = false
            }
            return
        }
        super.doWriteObject(obj)
    }

    companion object {
        /**
         * Name of the note. Names starting with "XX" are set aside by the PDF standard for
         * private use, so no other program gives this one a meaning.
         */
        val HISTORY: COSName = COSName.getPDFName("XXLegacySimplePdfs")

        /** This app has appended at least one edit. */
        const val EDITED = 1

        /** An appended edit replaced or removed something, which is therefore still in the file. */
        const val HOLDS_REMOVED_CONTENT = 2

        /** An appended edit deleted a page, which is therefore still in the file. */
        const val HOLDS_REMOVED_PAGES = 4
    }
}
