package io.github.legacylive88.simplepdfs.pdfcore

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import io.github.legacylive88.simplepdfs.pdfcore.internal.AnnotationFlow
import io.github.legacylive88.simplepdfs.pdfcore.internal.BoxMark
import io.github.legacylive88.simplepdfs.pdfcore.internal.BundledFontMapper
import io.github.legacylive88.simplepdfs.pdfcore.internal.Exporter
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowRefusal
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowRefused
import io.github.legacylive88.simplepdfs.pdfcore.internal.FlowSurvey
import io.github.legacylive88.simplepdfs.pdfcore.internal.FontBook
import io.github.legacylive88.simplepdfs.pdfcore.internal.FormBoxes
import io.github.legacylive88.simplepdfs.pdfcore.internal.Glyph
import io.github.legacylive88.simplepdfs.pdfcore.internal.ImageStamp
import io.github.legacylive88.simplepdfs.pdfcore.internal.IncrementWriter
import io.github.legacylive88.simplepdfs.pdfcore.internal.Markup
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageGeometry
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageImport
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageRemoval
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageSummary
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageText
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageTree
import io.github.legacylive88.simplepdfs.pdfcore.internal.ParagraphEditor
import io.github.legacylive88.simplepdfs.pdfcore.internal.ParagraphFlow
import io.github.legacylive88.simplepdfs.pdfcore.internal.TextLayout
import io.github.legacylive88.simplepdfs.pdfcore.internal.WordMarks
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * An open PDF document: text geometry, highlights and paragraph editing.
 *
 * ## Threading
 * A session is **not** thread-safe. Call every method from one thread (the app uses a single
 * background thread per document).
 *
 * ## Files
 * The session never touches the file it was opened from ([originalFile]). Each successful edit
 * writes a new file – the document as it was, byte for byte, followed by one *incremental
 * update* holding just that edit – and publishes it as [currentFile]. [undo] publishes the
 * file as it was before the last edit: the same bytes, cut off where that edit began.
 *
 * So every state of the document in a session is either a longer or a shorter version of the
 * same bytes. A caller that mirrors the document somewhere else (the user's actual file) only
 * ever has to append to it or cut it short; what was there at the start ([unchangedPrefixLength]
 * bytes) is never rewritten.
 *
 * ## What an edit leaves behind
 * Appending means that nothing is ever removed from the file: text that was replaced, a
 * highlight that was removed and a page that was deleted are hidden, not gone. That is what
 * makes [undo] and safe saving possible, and it is why a document is handed on with
 * [exportTo], which writes a file that holds only what the document shows.
 *
 * ## Failure behaviour
 * Every edit is all-or-nothing. If anything goes wrong, including the written file failing
 * verification, the session reloads the last good state and throws [PdfEditException].
 */
class PdfSession private constructor(
    private var doc: PDDocument,
    private var baseFile: File,
    private val workDir: File,
    private val verifier: SaveVerifier?,
    private val fonts: FontBook,
) : Closeable {

    private val dirty = LinkedHashSet<COSDictionary>()
    private var revisions = IntArray(doc.numberOfPages)
    private var generation = 0

    /** One step of the edit history: how long the file was after it, and what the step was. */
    /**
     * @property lastPage the last page the edit changed, as the document was after it
     * @property addedAt where the pages the edit added begin; -1 when it added none in this way
     *   (a paragraph edit; adding a PDF says so by its kind)
     * @property added how many pages it added in this way
     */
    private class State(
        val length: Long,
        val kind: EditKind?,
        val pageIndex: Int,
        val lastPage: Int = pageIndex,
        val addedAt: Int = -1,
        val added: Int = 0,
    )

    /** The document as opened, followed by one entry per edit that has not been undone. */
    private val states = ArrayList<State>().apply { add(State(baseFile.length(), null, 0)) }
    private val textCache = object : LinkedHashMap<Int, PageText>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageText>?): Boolean = size > TEXT_CACHE_PAGES
    }

    /**
     * What moving text needs to know of the pages around the one being edited, by page and the
     * revision it was read at. Holds no part of the document, so it outlives a save.
     */
    private val summaries = HashMap<Int, Pair<Int, PageSummary>>()
    private var closed = false

    /**
     * `/Size` of the file the document was loaded from. Read once after loading: the in-memory
     * trailer is updated by a save and would otherwise report the size of what was just written.
     */
    private var baseTrailerSize = trailerSize(doc)

    /** The file the session was opened from. Never modified. */
    val originalFile: File = baseFile

    /**
     * The file that holds the document as it is now. It is [originalFile] itself as long as
     * nothing has been edited (or everything has been undone).
     */
    var currentFile: File = baseFile
        private set

    /**
     * Number of leading bytes that every value of [currentFile] in this session has in common:
     * the length of the document as it was opened.
     */
    val unchangedPrefixLength: Long = baseFile.length()

    /** True when [undo] has something to take back. */
    val canUndo: Boolean get() = states.size > 1

    /** How many edits [undo] can take back, one after the other. */
    val undoDepth: Int get() = states.size - 1

    /** What the edit was that [undo] would take back next; null when there is none. */
    val lastEditKind: EditKind? get() = states[states.size - 1].kind

    /** The note this app leaves in a file it appends edits to; see [IncrementWriter.HISTORY]. */
    private fun history(): Int = doc.document.trailer?.getInt(IncrementWriter.HISTORY, 0) ?: 0

    /**
     * True when the document's file still holds something that was replaced or removed with
     * this app, in this session or an earlier one: the old text of an edited paragraph, a
     * removed highlight, a deleted page. [exportTo] leaves such things out.
     */
    val holdsRemovedContent: Boolean get() = (history() and IncrementWriter.HOLDS_REMOVED_CONTENT) != 0

    val pageCount: Int get() = doc.numberOfPages

    val capabilities: DocumentCapabilities = run {
        val encrypted = doc.isEncrypted
        val canExtract = try {
            doc.currentAccessPermission.canExtractContent()
        } catch (_: Exception) {
            true
        }
        // Writing back into an encrypted file is deliberately not attempted: getting it subtly
        // wrong would leave the user with a file nothing can open.
        DocumentCapabilities(
            encrypted = encrypted,
            canCopyText = !encrypted || canExtract,
            canAnnotate = !encrypted,
            canEditContent = !encrypted,
        )
    }

    // --- reading ----------------------------------------------------------------------------------

    private fun checkOpen() {
        check(!closed) { "Session is closed" }
    }

    private fun checkPage(pageIndex: Int) {
        require(pageIndex in 0 until pageCount) { "No page $pageIndex" }
    }

    /** Size of the page as displayed, in points. */
    fun pageSize(pageIndex: Int): PageSize {
        checkOpen(); checkPage(pageIndex)
        val g = PageGeometry.of(doc.getPage(pageIndex))
        return PageSize(g.displayWidth.toFloat(), g.displayHeight.toFloat())
    }

    private fun pageText(pageIndex: Int): PageText {
        val cached = textCache[pageIndex]
        if (cached != null && cached.revision == revisions[pageIndex]) return cached
        val page = doc.getPage(pageIndex)
        val fresh = try {
            PageText.extract(page, pageIndex, revisions[pageIndex])
        } catch (e: Exception) {
            // A page whose content cannot be parsed simply has no selectable text.
            PageText.empty(page, pageIndex, revisions[pageIndex])
        }
        textCache[pageIndex] = fresh
        return fresh
    }

    /** The lines of a page and where they are, for comparing pages with each other; null for a page that cannot be read. */
    private fun summaryOf(pageIndex: Int): PageSummary? {
        val revision = revisions[pageIndex]
        summaries[pageIndex]?.let { if (it.first == revision) return it.second }
        val cached = textCache[pageIndex]
        val pt = if (cached != null && cached.revision == revision) {
            cached
        } else {
            // Not through pageText: that would push pages the user is looking at out of its small cache.
            try {
                PageText.extract(doc.getPage(pageIndex), pageIndex, revision)
            } catch (e: Exception) {
                return null
            }
        }
        val summary = FlowSurvey.summarise(pt)
        if (summaries.size >= SUMMARY_CACHE_PAGES) summaries.clear()
        summaries[pageIndex] = revision to summary
        return summary
    }

    /** True when the page has text that can be selected. */
    fun hasText(pageIndex: Int): Boolean {
        checkOpen(); checkPage(pageIndex)
        return pageText(pageIndex).hasText
    }

    /** All text of a page in reading order, paragraphs separated by line breaks. */
    fun pageTextContent(pageIndex: Int): String {
        checkOpen(); checkPage(pageIndex)
        return pageText(pageIndex).layout.paragraphs.joinToString("\n") { it.text }
    }

    /** Every word on the page with its box, in reading order. Used by the tests. */
    internal fun wordBoxes(pageIndex: Int): List<Pair<String, Quad>> {
        checkOpen(); checkPage(pageIndex)
        val pt = pageText(pageIndex)
        val out = ArrayList<Pair<String, Quad>>()
        for (p in pt.layout.paragraphs) for (line in p.lines) for (w in line.words) {
            val a = line.glyphs[w.first]
            val b = line.glyphs[w.last]
            out.add(w.text to line.frame.quad(line.glyphU(a), line.glyphU(b) + b.width, line.top, line.bottom))
        }
        return out
    }

    /**
     * Everything a page draws that is not text – lines and shapes, pictures, shadings – as
     * `[kind, left, top, right, bottom]` in display space, in the order it is drawn. Used by
     * the tests.
     */
    internal fun graphicBoxes(pageIndex: Int): List<FloatArray> {
        checkOpen(); checkPage(pageIndex)
        return pageText(pageIndex).graphics.map { floatArrayOf(it.kind.toFloat(), it.left, it.top, it.right, it.bottom) }
    }

    /** Paragraph texts of a page in reading order. Used by the tests. */
    internal fun paragraphTexts(pageIndex: Int): List<String> {
        checkOpen(); checkPage(pageIndex)
        return pageText(pageIndex).layout.paragraphs.map { it.text }
    }

    /** Human readable description of how a page was segmented; for tests and diagnostics only. */
    fun debugDump(pageIndex: Int): String {
        checkOpen(); checkPage(pageIndex)
        val pt = pageText(pageIndex)
        val sb = StringBuilder()
        for (p in pt.layout.paragraphs) {
            val reason = pt.notEditableReason(p)
            sb.append(String.format(java.util.Locale.US, "P%d [%d lines, %.1fpt, x %.1f..%.1f, y %.1f..%.1f, dir %d]%s\n",
                p.index, p.lines.size, p.lines[0].size, p.left, p.right, p.top, p.bottom, p.bucket,
                if (reason != null) " not editable: $reason" else ""))
            for (line in p.lines) sb.append("    | ").append(line.text).append('\n')
        }
        return sb.toString()
    }

    /**
     * The kinds of annotation in the document other than text markup and links: form fields
     * (with what was typed into them), notes, stamps, drawings. A viewer whose renderer leaves
     * some of these out – Android's does – can use this to tell the reader that something is
     * not being shown.
     *
     * @param withoutTickBoxes leave the form's tick boxes and option buttons out of account:
     *   for a viewer that draws their state itself (from [formBoxes]), they are not missing
     */
    fun otherAnnotationKinds(withoutTickBoxes: Boolean = false): Set<AnnotationKind> {
        checkOpen()
        val kinds = java.util.EnumSet.noneOf(AnnotationKind::class.java)
        for (i in 0 until pageCount) {
            try {
                Markup.otherAnnotationKinds(doc.getPage(i), kinds, withoutTickBoxes)
            } catch (_: Exception) {
                // a damaged annotation list is nothing the reader needs to hear about
            }
            if (kinds.size == AnnotationKind.entries.size) break
        }
        return kinds
    }

    /**
     * The kinds of annotation that draw something over [box] on a page: a filled-in or framed
     * form field, a stamp, a note, a drawing.
     *
     * A picture placed with [placeImage] becomes part of the page, and viewers draw
     * annotations on top of the page. Where one of these lies over the picture it covers it,
     * in every viewer that shows annotations of that kind – which the one the picture was
     * placed with may not.
     */
    fun annotationKindsOver(pageIndex: Int, box: Quad): Set<AnnotationKind> {
        checkOpen(); checkPage(pageIndex)
        val kinds = java.util.EnumSet.noneOf(AnnotationKind::class.java)
        val page = doc.getPage(pageIndex)
        try {
            Markup.kindsDrawnOver(page, PageGeometry.of(page), box, kinds)
        } catch (_: Exception) {
            // a damaged annotation list shows nothing in any viewer
        }
        return kinds
    }

    /** Highlights and other text markup on the page, for drawing on top of the rendered page. */
    fun markups(pageIndex: Int): List<MarkupInfo> {
        checkOpen(); checkPage(pageIndex)
        val page = doc.getPage(pageIndex)
        return try {
            Markup.read(page, pageIndex, PageGeometry.of(page))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Selects the text between two points on a page (whole words, in reading order).
     * Returns null when the page has no text.
     */
    fun select(pageIndex: Int, a: PdfPoint, b: PdfPoint): TextSelection? {
        checkOpen(); checkPage(pageIndex)
        val pt = pageText(pageIndex)
        val range = pt.rangeBetween(a.x, a.y, b.x, b.y) ?: return null
        val text = if (capabilities.canCopyText) pt.textFor(range) else ""
        return TextSelection(pageIndex, text, pt.quadsFor(range), pt.revision, range.startSeq, range.endSeq)
    }

    /**
     * Finds a word or phrase on a page. Whole words are matched, in reading order; a phrase
     * may continue on the next line. Each hit is returned as a selection, so it can be shown,
     * copied or highlighted like one made by tapping.
     */
    fun findText(pageIndex: Int, query: String, ignoreCase: Boolean = true): List<TextSelection> {
        checkOpen(); checkPage(pageIndex)
        val pt = pageText(pageIndex)
        return pt.find(query, ignoreCase).map { range ->
            val text = if (capabilities.canCopyText) pt.textFor(range) else ""
            TextSelection(pageIndex, text, pt.quadsFor(range), pt.revision, range.startSeq, range.endSeq)
        }
    }

    /** The paragraph under a point, or null when the point is not on text. */
    fun paragraphAt(pageIndex: Int, point: PdfPoint): ParagraphInfo? {
        checkOpen(); checkPage(pageIndex)
        val pt = pageText(pageIndex)
        val p = pt.paragraphAt(point.x, point.y) ?: return null
        val reason = if (!capabilities.canEditContent) NotEditableReason.DOCUMENT_PROTECTED else pt.notEditableReason(p)
        val plan = ParagraphEditor(doc, doc.getPage(pageIndex), pt, fonts).plan(p)
        return ParagraphInfo(
            pageIndex = pageIndex,
            text = p.text,
            quads = pt.lineQuads(p),
            editable = reason == null,
            notEditableReason = reason,
            replacementFontName = plan.style.label,
            fontSize = plan.fontSize,
            pageRevision = pt.revision,
            paragraphIndex = p.index,
        )
    }

    /**
     * Characters of [text] that cannot be written into [paragraph] because none of the bundled
     * fonts contains them. Empty when the text is fine.
     */
    fun unsupportedCharacters(paragraph: ParagraphInfo, text: String): String {
        checkOpen()
        val pt = pageText(paragraph.pageIndex)
        if (pt.revision != paragraph.pageRevision) return ""
        val p = pt.layout.paragraphs.getOrNull(paragraph.paragraphIndex) ?: return ""
        val plan = ParagraphEditor(doc, doc.getPage(paragraph.pageIndex), pt, fonts).plan(p)
        return fonts.unsupported(plan.style, text)
    }

    // --- editing ----------------------------------------------------------------------------------

    /**
     * Highlights the selected text and saves. Any highlight already under the selection is
     * replaced, so highlighting the same text twice does not darken it.
     */
    @Throws(PdfEditException::class)
    fun addHighlight(selection: TextSelection, colorRgb: Int = Markup.DEFAULT_HIGHLIGHT_RGB) {
        checkOpen()
        requireAllowed(capabilities.canAnnotate)
        requireFresh(selection.pageIndex, selection.pageRevision)
        transact(EditKind.HIGHLIGHT_ADDED, selection.pageIndex) {
            val page = doc.getPage(selection.pageIndex)
            val geom = PageGeometry.of(page)
            Markup.removeHighlights(doc, page, geom, selection.quads)?.let { dirty.addAll(it) }
            Markup.addHighlight(doc, page, geom, selection.quads, colorRgb, selection.text.ifEmpty { null })
            dirty.add(page.cosObject)
            onPage(Unit, PageChange(selection.pageIndex, pageSize(selection.pageIndex), false, selection.quads))
        }
    }

    /**
     * Removes highlighting from the selected text and saves. Highlights that extend beyond the
     * selection are shortened rather than deleted.
     *
     * @return false when there was no highlight under the selection (nothing was written)
     */
    @Throws(PdfEditException::class)
    fun removeHighlights(selection: TextSelection): Boolean {
        checkOpen()
        requireAllowed(capabilities.canAnnotate)
        requireFresh(selection.pageIndex, selection.pageRevision)
        val page = doc.getPage(selection.pageIndex)
        val geom = PageGeometry.of(page)
        // Dry run first so "nothing to remove" does not cost a save.
        val existing = Markup.read(page, selection.pageIndex, geom).filter { it.kind == MarkupKind.HIGHLIGHT }
        if (existing.none { Markup.subtract(it.quads, selection.quads) != null }) return false
        transact(EditKind.HIGHLIGHT_REMOVED, selection.pageIndex) {
            val modified = Markup.removeHighlights(doc, page, geom, selection.quads)
            if (modified != null) dirty.addAll(modified)
            dirty.add(page.cosObject)
            onPage(Unit, PageChange(selection.pageIndex, pageSize(selection.pageIndex), false, selection.quads))
        }
        return true
    }

    /**
     * Why the last call of [replaceParagraph] left the text below the paragraph where it was,
     * in the engine's own words; null when it moved it or had no reason to. Meant for logs
     * and tests – what to tell the user is in [ParagraphEditResult.flowObstacle].
     */
    var lastFlowNote: String? = null
        private set

    /**
     * Replaces the text of a paragraph and saves.
     *
     * The paragraph's glyphs are removed from the page content and [newText] is typeset in
     * their place: wrapped to the paragraph's width, in the bundled font named by
     * [ParagraphInfo.replacementFontName], with the original size, colour, alignment and line
     * spacing.
     *
     * When the new text takes up more or fewer lines than the old, what is below the paragraph
     * is moved down or up by the difference, as a word processor would do it
     * ([TextFlow.MOVED]): text, lines, pictures, the rows and frames of a table, and the
     * highlights, links and form fields that lie on them. What belongs to the page rather than
     * to its text stays where it is: running heads and feet, page numbers, backgrounds, a
     * column beside the one that was edited.
     *
     * That is only done where it can be done well. Where it cannot ([FlowObstacle] says why),
     * or when [reflow] is false, the paragraph is changed in the room it has
     * ([TextFlow.LEFT_IN_PLACE]): text that is too long is then first scaled down (to 60 % at
     * most) and only then allowed to run over what follows; the result reports both.
     */
    @Throws(PdfEditException::class)
    fun replaceParagraph(paragraph: ParagraphInfo, newText: String, reflow: Boolean = true): ParagraphEditResult {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        requireFresh(paragraph.pageIndex, paragraph.pageRevision)
        if (!paragraph.editable) {
            throw PdfEditException(PdfEditException.Reason.NOT_EDITABLE, "This paragraph cannot be edited")
        }
        val pageIndex = paragraph.pageIndex
        var before = pageText(pageIndex)
        var p = before.layout.paragraphs.getOrNull(paragraph.paragraphIndex)
            ?: throw PdfEditException(PdfEditException.Reason.STALE, "The page has changed")
        lastFlowNote = null
        if (normalise(newText) == normalise(p.text)) return ParagraphEditResult(false, 1f, false, p.lines.size)

        var editor = ParagraphEditor(doc, doc.getPage(pageIndex), before, fonts)
        // Checked up front so this common user error never costs a rollback.
        val missing = fonts.unsupported(editor.plan(p).style, newText)
        if (missing.isNotEmpty()) {
            throw PdfEditException(
                PdfEditException.Reason.UNSUPPORTED_CHARACTERS,
                "The built-in fonts cannot draw: $missing",
            )
        }

        var flow = TextFlow.NOT_NEEDED
        var obstacle: FlowObstacle? = null
        if (!reflow) {
            flow = TextFlow.LEFT_IN_PLACE
            obstacle = FlowObstacle.SWITCHED_OFF
        } else {
            val mover = ParagraphFlow(doc, before, p, fonts, pageCount, ::summaryOf) { other ->
                // Not through pageText: a page that cannot be read must not pass for an empty one.
                try {
                    PageText.extract(doc.getPage(other), other, revisions[other])
                } catch (_: Exception) {
                    null
                }
            }
            // Thinking it through changes nothing, so a "no" at this point costs nothing.
            val prepared = try {
                mover.prepare(newText)
            } catch (e: FlowRefused) {
                obstacle = obstacleOf(e.why)
                lastFlowNote = e.message
                null
            } catch (e: Exception) {
                obstacle = FlowObstacle.FAILED
                lastFlowNote = e.toString()
                null
            }
            if (prepared != null) {
                try {
                    return transact(EditKind.PARAGRAPH_EDITED, pageIndex) {
                        val pagesBefore = pageCount
                        dirty.addAll(mover.apply(prepared))
                        val last = prepared.lastPage(pageIndex)
                        val added = prepared.pageAdded
                        val addedCount = prepared.pagesAdded
                        if (addedCount > 0) {
                            // The pages behind the new ones have new numbers.
                            invalidateHandles()
                            textCache.clear()
                        } else {
                            for (i in pageIndex..last) {
                                revisions[i]++
                                textCache.remove(i)
                            }
                        }
                        // Not through pageText: a page that cannot be read now must not pass for an empty one.
                        val after = HashMap<Int, PageText>()
                        for (i in pageIndex..last) after[i] = PageText.extract(doc.getPage(i), i, revisions[i])
                        mover.verify(prepared) { after.getValue(it) }
                        val pagesAfter = pagesBefore + addedCount
                        // The pages behind pages that were put in must look as they did.
                        val unchanged = if (addedCount == 0) {
                            emptyList()
                        } else {
                            sortedSetOf(last + 1, pagesAfter - 1)
                                .filter { it in last + 1 until pagesAfter }
                                .map { PagePair(before = it - addedCount, after = it) }
                        }
                        val moves = !prepared.flow.nothingMoves || prepared.stages.isNotEmpty()
                        // how far, of what is still on the page: what left it did not move down it
                        val staysOnPage = prepared.flow.stretched.isNotEmpty() || prepared.flow.moved.size > prepared.flow.overflow.size
                        Change(
                            ParagraphEditResult(
                                true, 1f, false, prepared.lines.size,
                                if (moves) TextFlow.MOVED else TextFlow.NOT_NEEDED,
                                null, if (staysOnPage) prepared.flow.shift else 0f,
                                lastPageChanged = last, pageAdded = added,
                                linesOnNextPage = prepared.lines.size - prepared.kept, pagesAdded = addedCount,
                            ),
                            SaveCheck(pagesAfter, changes = mover.changes(prepared, ::pageSize), unchanged = unchanged),
                            lastPage = last, addedAt = added, added = addedCount,
                        )
                    }
                } catch (e: PdfEditException) {
                    // Taken back already, and with it every handle. The paragraph itself can
                    // still be changed the plain way; if that fails too, that is what is reported.
                    obstacle = FlowObstacle.FAILED
                    lastFlowNote = e.message ?: e.toString()
                    before = pageText(pageIndex)
                    p = before.layout.paragraphs.getOrNull(paragraph.paragraphIndex) ?: throw e
                    editor = ParagraphEditor(doc, doc.getPage(pageIndex), before, fonts)
                }
            }
            if (obstacle != null) flow = TextFlow.LEFT_IN_PLACE
        }

        val edited = p
        val oldArea = before.lineQuads(edited)
        return transact(EditKind.PARAGRAPH_EDITED, pageIndex) {
            val outcome = editor.replace(edited, newText)
            val page = doc.getPage(pageIndex)
            // What was marked on the paragraph's words is put on those words where they stand now.
            val marked = ArrayList<Quad>()
            val marks = WordMarks(before, edited, outcome.text, outcome.lines, outcome.measure) { n ->
                WordMarks.Place(null, outcome.plan, outcome.plan.firstBaseline + n * outcome.leading, outcome.size)
            }
            dirty.addAll(AnnotationFlow.follow(doc, page, pageIndex, before.geom, marks) { _, box -> marked.add(box) })
            dirty.add(page.cosObject)
            revisions[pageIndex]++
            textCache.remove(pageIndex)
            val after = pageText(pageIndex)
            verifyUntouchedText(before, edited, after, outcome.originalOperatorCount)
            val area = ArrayList(oldArea)
            val written = after.glyphs.filter { it.ctx == 0 && it.op >= outcome.originalOperatorCount }
            boundsOf(written)?.let { area.add(it) }
            area.addAll(marked)
            val largestType = maxOf(
                edited.lines.maxOf { line -> line.glyphs.maxOfOrNull { it.size } ?: 0f },
                written.maxOfOrNull { it.size } ?: 0f,
            )
            onPage(
                ParagraphEditResult(
                    true, outcome.fontScale, outcome.overflowed, outcome.lineCount, flow, obstacle, lastPageChanged = pageIndex,
                ),
                PageChange(pageIndex, pageSize(pageIndex), true, area, PageChange.overhangFor(largestType)),
            )
        }
    }

    private fun obstacleOf(why: FlowRefusal): FlowObstacle = when (why) {
        FlowRefusal.NOT_BODY_TEXT -> FlowObstacle.NOT_BODY_TEXT
        FlowRefusal.ENTANGLED -> FlowObstacle.ENTANGLED
        FlowRefusal.COLUMN_FULL -> FlowObstacle.COLUMN_FULL
        FlowRefusal.FRAME_FULL -> FlowObstacle.FRAME_FULL
        FlowRefusal.PAGE_FULL -> FlowObstacle.PAGE_FULL
        FlowRefusal.IMMOVABLE -> FlowObstacle.PAGE_LAYOUT
        FlowRefusal.TOO_FAR -> FlowObstacle.TOO_FAR
    }

    /**
     * Removes a page from the document and saves. The other pages keep their order. A
     * document always keeps at least one page.
     *
     * Bookmarks and links that led to the page, and form fields that were only shown on it,
     * go with it; page labels ("iv", "12") stay continuous.
     */
    @Throws(PdfEditException::class)
    fun deletePage(pageIndex: Int) {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        if (pageIndex !in 0 until pageCount) {
            throw PdfEditException(PdfEditException.Reason.STALE, "There is no such page")
        }
        val before = pageCount
        if (before <= 1) {
            throw PdfEditException(PdfEditException.Reason.LAST_PAGE, "A document must keep at least one page")
        }
        transact(EditKind.PAGE_DELETED, pageIndex) {
            val page = doc.getPage(pageIndex).cosObject
            dirty.addAll(PageTree.remove(page))
            dirty.addAll(PageRemoval.detach(doc, listOf(page)))
            PageTree.shiftPageLabels(doc, pageIndex, -1)?.let { dirty.add(it) }
            invalidateHandles()
            // The pages around the gap, and both ends, must look as they did.
            val after = before - 1
            val unchanged = sortedSetOf(0, pageIndex - 1, pageIndex, after - 1)
                .filter { it in 0 until after }
                .map { PagePair(before = if (it < pageIndex) it else it + 1, after = it) }
            Change(Unit, SaveCheck(after, unchanged = unchanged))
        }
    }

    /**
     * Adds all pages of another PDF behind page [afterPageIndex] and saves.
     *
     * The pages come with everything that is part of them: content, annotations, form fields
     * (renamed if a field of that name exists already), links among themselves, and the state
     * of their layers. What describes the other document as a whole stays behind: its
     * bookmarks, its attachments, its structure for screen readers, its scripts. Digital
     * signatures are not carried over, because a signature only holds for the file it was
     * made in; what they look like on the page is.
     *
     * @param sourceFile the PDF to add; it is read but never written
     * @return the number of pages added
     * @throws PdfEditException with [PdfEditException.Reason.SOURCE_PROTECTED] or
     *   [PdfEditException.Reason.SOURCE_UNREADABLE] when the other PDF cannot be used, in which
     *   case nothing has happened to this document
     */
    @Throws(PdfEditException::class)
    fun insertPages(afterPageIndex: Int, sourceFile: File): Int {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        if (afterPageIndex !in 0 until pageCount) {
            throw PdfEditException(PdfEditException.Reason.STALE, "There is no such page")
        }
        val source = try {
            load(sourceFile, workDir)
        } catch (e: InvalidPasswordException) {
            throw PdfEditException(PdfEditException.Reason.SOURCE_PROTECTED, "The PDF to add is password protected", e)
        } catch (e: Exception) {
            throw PdfEditException(PdfEditException.Reason.SOURCE_UNREADABLE, "The PDF to add cannot be read: ${e.message}", e)
        } catch (e: OutOfMemoryError) {
            throw PdfEditException(PdfEditException.Reason.SOURCE_UNREADABLE, "The PDF to add is too large", e)
        } catch (e: LinkageError) {
            // protected with a certificate; see open()
            throw PdfEditException(PdfEditException.Reason.SOURCE_PROTECTED, "The PDF to add is protected", e)
        }
        try {
            // Also when it opens without a password: its author restricted what may be done
            // with it, and taking it apart is not for this app to decide.
            if (source.isEncrypted) {
                throw PdfEditException(PdfEditException.Reason.SOURCE_PROTECTED, "The PDF to add is protected")
            }
            val added = try {
                source.numberOfPages
            } catch (_: Exception) {
                0
            }
            if (added <= 0) throw PdfEditException(PdfEditException.Reason.SOURCE_UNREADABLE, "The PDF to add has no pages")
            val before = pageCount
            return transact(EditKind.PAGES_ADDED, afterPageIndex + 1) {
                val anchor = doc.getPage(afterPageIndex).cosObject
                val copied = PageImport.copyPages(doc, source)
                dirty.addAll(copied.changed)
                dirty.addAll(PageTree.insertAfter(anchor, copied.pages))
                PageTree.shiftPageLabels(doc, afterPageIndex + 1, added)?.let { dirty.add(it) }
                // The added pages may use features newer than this file says it uses. What a
                // file says at its very start cannot be changed by appending to it; the
                // catalog can say it instead.
                val catalog = doc.documentCatalog.cosObject
                val ours = maxOf(doc.document.version, catalog.getNameAsString(COSName.VERSION)?.toFloatOrNull() ?: 0f)
                if (source.version > ours) {
                    catalog.setName(COSName.VERSION, source.version.toString())
                    dirty.add(catalog)
                }
                invalidateHandles()
                // Both ends and the pages on either side of the new ones must look as they did;
                // the new ones must look like the pages they were copied from.
                val after = before + added
                val unchanged = sortedSetOf(0, afterPageIndex, afterPageIndex + added + 1, after - 1)
                    .filter { it in 0 until after && (it <= afterPageIndex || it > afterPageIndex + added) }
                    .map { PagePair(before = if (it <= afterPageIndex) it else it - added, after = it) }
                val copies = spread(added, MAX_PAGE_CHECKS).map { CopiedPage(sourceFile, it, afterPageIndex + 1 + it) }
                Change(added, SaveCheck(after, unchanged = unchanged, copied = copies))
            }
        } finally {
            try {
                source.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Where [placeImage] would put a picture, in display space, without putting it there.
     *
     * @throws PdfEditException with [PdfEditException.Reason.STALE] when there is no such page
     */
    @Throws(PdfEditException::class)
    fun imageBox(pageIndex: Int, center: PdfPoint, maxWidth: Float, maxHeight: Float, image: StampImage): Quad {
        checkOpen()
        if (pageIndex !in 0 until pageCount) {
            throw PdfEditException(PdfEditException.Reason.STALE, "There is no such page")
        }
        return ImageStamp.boxFor(pageSize(pageIndex), center, maxWidth, maxHeight, image.width, image.height)
    }

    /**
     * Puts a picture on a page, on top of what the page shows, and saves.
     *
     * The picture becomes part of the page's content, as if it had been printed there: every
     * PDF viewer shows it, and none offers to move or remove it. It is drawn upright as the
     * page is displayed, as large as fits into [maxWidth] × [maxHeight] with its proportions
     * kept, and with its middle at [center] – or as near to it as the page allows, because the
     * picture is kept on the page whole.
     *
     * The same picture placed again, on this page or another, is stored in the file only once.
     *
     * @return where the picture now is, in display space
     * @throws PdfEditException with [PdfEditException.Reason.PAGE_CONTENT_UNREADABLE] when the
     *   page's content cannot be read well enough to add to it; nothing has happened then
     */
    @Throws(PdfEditException::class)
    fun placeImage(pageIndex: Int, center: PdfPoint, maxWidth: Float, maxHeight: Float, image: StampImage): Quad {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        val box = imageBox(pageIndex, center, maxWidth, maxHeight, image)
        val size = pageSize(pageIndex)
        val before = pageText(pageIndex)
        return transact(EditKind.IMAGE_PLACED, pageIndex) {
            val page = doc.getPage(pageIndex)
            ImageStamp.place(doc, page, PageGeometry.of(page), box, image)
            dirty.add(page.cosObject)
            revisions[pageIndex]++
            textCache.remove(pageIndex)
            verifySameText(before, pageText(pageIndex))
            onPage(box, PageChange(pageIndex, size, true, listOf(box), PICTURE_OVERHANG, PlacedPicture(box, image)))
        }
    }

    // --- boxes to tick ------------------------------------------------------------------------------

    /**
     * The tick boxes and option buttons on a page that are form fields, with their state.
     * A viewer whose renderer does not draw form fields can use this to show which are ticked.
     */
    fun formBoxes(pageIndex: Int): List<FormBox> {
        checkOpen(); checkPage(pageIndex)
        val page = doc.getPage(pageIndex)
        return try {
            FormBoxes.read(page, PageGeometry.of(page)).map {
                FormBox(pageIndex, it.box, it.checked, it.radio, it.locked, it.canBeCleared, it.framed, revisions[pageIndex], it.index)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * The form field box at [point], or the nearest one within [reach] points of it; null when
     * there is none.
     */
    fun formBoxAt(pageIndex: Int, point: PdfPoint, reach: Float): FormBox? {
        var best: FormBox? = null
        var bestDistance = Float.MAX_VALUE
        for (box in formBoxes(pageIndex)) {
            val q = box.box
            val dx = maxOf(q.left - point.x, 0f, point.x - q.right)
            val dy = maxOf(q.top - point.y, 0f, point.y - q.bottom)
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (distance <= reach && distance < bestDistance) {
                best = box
                bestDistance = distance
            }
        }
        return best
    }

    /**
     * Ticks or clears a tick box that is a form field, or chooses an option button, and saves.
     * The form's own state is changed, as any form-filling program would change it; choosing
     * one option of a group switches the others of that group off.
     *
     * @return false when the box was in that state already (nothing was written)
     * @throws PdfEditException with [PdfEditException.Reason.NOT_ALLOWED] when the form does
     *   not let this box be changed that way, and with [PdfEditException.Reason.STALE] when the
     *   box is no longer where [box] says
     */
    @Throws(PdfEditException::class)
    fun setFormBox(box: FormBox, checked: Boolean): Boolean {
        checkOpen()
        requireAllowed(capabilities.canAnnotate)
        requireFresh(box.pageIndex, box.pageRevision)
        val size = pageSize(box.pageIndex)
        fun find(): FormBoxes.Widget {
            val page = doc.getPage(box.pageIndex)
            val widget = FormBoxes.read(page, PageGeometry.of(page)).firstOrNull { it.index == box.annotationIndex }
            if (widget == null || abs(widget.box.left - box.box.left) > 0.5f || abs(widget.box.top - box.box.top) > 0.5f) {
                throw PdfEditException(PdfEditException.Reason.STALE, "The form has changed since this box was found")
            }
            return widget
        }
        if (find().checked == checked) return false
        transact(if (checked) EditKind.BOX_TICKED else EditKind.BOX_CLEARED, box.pageIndex) {
            dirty.addAll(FormBoxes.set(doc, doc.getPage(box.pageIndex), find(), checked))
            onPage(Unit, PageChange(box.pageIndex, size, false, listOf(box.box)))
        }
        return true
    }

    /**
     * Draws a tick into a box that is drawn on a page (and is not a form field), and saves.
     * The tick becomes part of the page's content, like a picture placed with [placeImage].
     *
     * @param box the inside of the box, in display space
     * @return the square the tick is in
     */
    @Throws(PdfEditException::class)
    fun tickBox(pageIndex: Int, box: Quad): Quad {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        val size = requireBox(pageIndex, box)
        val before = pageText(pageIndex)
        return transact(EditKind.BOX_TICKED, pageIndex) {
            val page = doc.getPage(pageIndex)
            BoxMark.tick(doc, page, PageGeometry.of(page), box)
            dirty.add(page.cosObject)
            revisions[pageIndex]++
            textCache.remove(pageIndex)
            verifySameText(before, pageText(pageIndex))
            val square = BoxMark.tickSquare(box)
            onPage(square, PageChange(pageIndex, size, true, listOf(box), PICTURE_OVERHANG, PlacedPicture(square, BoxMark.tickPicture())))
        }
    }

    /**
     * Clears a box that is drawn on a page, and saves.
     *
     * A tick that [tickBox] drew into the box is taken off the page again – also when the
     * box and its tick have since been moved by an edit of the text above them. Anything
     * else in the box is covered with a patch of the colour [paperRgb] (`0xRRGGBB`): what
     * came with the document cannot be told from the rest of the page reliably enough to
     * remove it.
     *
     * @param box the inside of the box, in display space
     * @param cornerRadius how far the corners of the box are rounded, in points; the patch is
     *   rounded the same, so that it does not cover the outline where it curves
     */
    @Throws(PdfEditException::class)
    fun clearBox(pageIndex: Int, box: Quad, paperRgb: Int, cornerRadius: Float = 0f): BoxCleared {
        checkOpen()
        requireAllowed(capabilities.canEditContent)
        val size = requireBox(pageIndex, box)
        val before = pageText(pageIndex)
        return transact(EditKind.BOX_CLEARED, pageIndex) {
            val page = doc.getPage(pageIndex)
            val geom = PageGeometry.of(page)
            val own = BoxMark.ownTick(page, geom, box, before)
            val change: PageChange
            val how: BoxCleared
            if (own != null) {
                BoxMark.removeTick(doc, page, own)
                how = BoxCleared.TICK_REMOVED
                // the tick may have been drawn into a larger box than the one that was found now
                val area = listOf(box, own.square)
                change = PageChange(
                    pageIndex, size, true, area, PICTURE_OVERHANG, PlacedPicture(own.square, BoxMark.tickPicture(), removed = true),
                )
            } else {
                BoxMark.cover(doc, page, geom, box, paperRgb, cornerRadius)
                how = BoxCleared.COVERED
                change = PageChange(
                    pageIndex, size, true, listOf(box), PICTURE_OVERHANG,
                    PlacedPicture(box, BoxMark.coverPicture(paperRgb, box, cornerRadius)),
                )
            }
            dirty.add(page.cosObject)
            revisions[pageIndex]++
            textCache.remove(pageIndex)
            verifySameText(before, pageText(pageIndex))
            onPage(how, change)
        }
    }

    /** A box must be on the page and have a size; returns the page's size. */
    private fun requireBox(pageIndex: Int, box: Quad): PageSize {
        if (pageIndex !in 0 until pageCount) throw PdfEditException(PdfEditException.Reason.STALE, "There is no such page")
        val size = pageSize(pageIndex)
        val ok = box.left.isFinite() && box.top.isFinite() && box.right.isFinite() && box.bottom.isFinite() &&
            box.right - box.left >= MIN_BOX && box.bottom - box.top >= MIN_BOX &&
            box.left >= -0.5f && box.top >= -0.5f && box.right <= size.width + 0.5f && box.bottom <= size.height + 0.5f
        require(ok) { "A box has to be on the page and at least $MIN_BOX points wide and high" }
        return size
    }

    /**
     * Safety net for adding to a page: every glyph must still be there, in the same order and
     * in the same place. What is added goes behind the page's content and must not reach back
     * into it.
     */
    private fun verifySameText(before: PageText, after: PageText) {
        if (before.glyphs.size != after.glyphs.size) {
            throw PdfEditException(
                PdfEditException.Reason.VERIFICATION_FAILED,
                "The change would have altered the text of the page (${before.glyphs.size} glyphs before, ${after.glyphs.size} after)",
            )
        }
        for (i in before.glyphs.indices) {
            val e = before.glyphs[i]
            val a = after.glyphs[i]
            val tol = 0.05f + 1e-4f * (abs(e.ox) + abs(e.oy))
            if (e.text != a.text || abs(e.ox - a.ox) > tol || abs(e.oy - a.oy) > tol) {
                throw PdfEditException(
                    PdfEditException.Reason.VERIFICATION_FAILED,
                    "The change would have moved the text of the page (glyph $i '${e.text}')",
                )
            }
        }
    }

    /** Box around the text an edit has just added. */
    private fun boundsOf(glyphs: List<Glyph>): Quad? {
        var left = Float.MAX_VALUE
        var top = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        var bottom = -Float.MAX_VALUE
        for (g in glyphs) {
            // the four corners of the glyph's box: along the baseline, and up/down from it
            val upX = g.dirY
            val upY = -g.dirX
            for (along in floatArrayOf(0f, g.width)) for (rise in floatArrayOf(g.asc, g.desc)) {
                val x = g.ox + g.dirX * along + upX * rise
                val y = g.oy + g.dirY * along + upY * rise
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
        }
        return if (right < left) null else Quad(left, top, right, top, right, bottom, left, bottom)
    }

    /**
     * Text as it is compared to tell whether a paragraph was changed. How much space stands
     * between two words makes no difference – it is set as one space anyway. A new line that
     * was begun does: it is kept when the text is set.
     */
    private fun normalise(s: String): String =
        TextLayout.sanitize(s).trim('\n', ' ').split('\n').joinToString("\n") { it.trim().replace(Regex(" +"), " ") }

    /**
     * Safety net for the content-stream rewrite: every glyph that was *not* part of the edited
     * paragraph must still be there, in the same order, in the same place.
     */
    private fun verifyUntouchedText(
        before: PageText,
        edited: io.github.legacylive88.simplepdfs.pdfcore.internal.TextParagraph,
        after: PageText,
        originalOperatorCount: Int,
    ) {
        val removed = HashSet<Glyph>()
        for (line in edited.lines) removed.addAll(line.glyphs)
        val expected = before.glyphs.filter { it !in removed }
        val actual = after.glyphs.filter { !(it.ctx == 0 && it.op >= originalOperatorCount) }
        if (expected.size != actual.size) {
            throw PdfEditException(
                PdfEditException.Reason.VERIFICATION_FAILED,
                "Edit would have changed other text (${expected.size} glyphs expected, ${actual.size} found)",
            )
        }
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            val tol = 0.05f + 1e-4f * (abs(e.ox) + abs(e.oy))
            if (e.text != a.text || abs(e.ox - a.ox) > tol || abs(e.oy - a.oy) > tol) {
                throw PdfEditException(
                    PdfEditException.Reason.VERIFICATION_FAILED,
                    "Edit would have moved other text (glyph $i '${e.text}')",
                )
            }
        }
    }

    private fun requireAllowed(allowed: Boolean) {
        if (!allowed) throw PdfEditException(PdfEditException.Reason.NOT_ALLOWED, "This document is protected")
    }

    private fun requireFresh(pageIndex: Int, revision: Int) {
        if (pageIndex !in 0 until pageCount || revisions[pageIndex] != revision) {
            throw PdfEditException(PdfEditException.Reason.STALE, "The page has changed since this was selected")
        }
    }

    /** The value an edit returns to its caller, plus what the written file must satisfy. */
    /**
     * What an edit did, ready to be saved.
     *
     * @property lastPage the last page it changed, where that is not the page it was made on
     * @property addedAt where the pages begin that a paragraph edit added (-1: none), and [added] how many
     */
    private class Change<T>(
        val value: T,
        val check: SaveCheck,
        val lastPage: Int = -1,
        val addedAt: Int = -1,
        val added: Int = 0,
    )

    /** An edit that changed one page and left the number of pages alone. */
    private fun <T> onPage(value: T, change: PageChange) = Change(value, SaveCheck(pageCount, changes = listOf(change)))

    /** Runs a change, saves it, and rolls everything back if any step fails. */
    private inline fun <T> transact(kind: EditKind, pageIndex: Int, change: () -> Change<T>): T {
        try {
            val result = change()
            save(result.check, kind, pageIndex, result)
            return result.value
        } catch (e: PdfEditException) {
            rollback()
            throw e
        } catch (e: Exception) {
            rollback()
            throw PdfEditException(PdfEditException.Reason.FAILED, e.message ?: e.javaClass.simpleName, e)
        } catch (e: OutOfMemoryError) {
            rollback()
            throw PdfEditException(PdfEditException.Reason.FAILED, "Not enough memory for this change", e)
        }
    }

    // --- saving -----------------------------------------------------------------------------------

    /**
     * Writes the document as it was plus one update holding what has changed since, has the
     * result checked, and continues from the written file.
     */
    private fun save(check: SaveCheck, kind: EditKind, pageIndex: Int, change: Change<*>? = null) {
        val tmp = File(workDir, "edited.tmp")
        tmp.delete()
        val history = history() or IncrementWriter.EDITED or when (kind) {
            EditKind.PAGE_DELETED -> IncrementWriter.HOLDS_REMOVED_CONTENT or IncrementWriter.HOLDS_REMOVED_PAGES
            // (a box that was cleared: the tick that was taken off, or the form's earlier state)
            EditKind.PARAGRAPH_EDITED, EditKind.HIGHLIGHT_REMOVED, EditKind.BOX_CLEARED -> IncrementWriter.HOLDS_REMOVED_CONTENT
            else -> 0
        }
        val source = RandomAccessBufferedFileInputStream(baseFile)
        try {
            val writer = IncrementWriter(
                BufferedOutputStream(FileOutputStream(tmp), 1 shl 16),
                source,
                LinkedHashSet(dirty),
                doc.document,
                baseTrailerSize,
                history,
            )
            try {
                writer.write(doc, null)
            } finally {
                writer.close()
            }
        } finally {
            try {
                source.close()
            } catch (_: IOException) {
            }
        }

        val reloaded: PDDocument
        try {
            structuralCheck(tmp)
            verifier?.verify(tmp, currentFile, check)
            // The next edit starts from this file, so the engine itself must be able to read
            // it back, and must find the number of pages it meant to write.
            reloaded = load(tmp, workDir)
            if (reloaded.numberOfPages != check.expectedPageCount) {
                val found = reloaded.numberOfPages
                reloaded.close()
                throw IOException("$found pages were written instead of ${check.expectedPageCount}")
            }
        } catch (e: Exception) {
            tmp.delete()
            throw PdfEditException(
                PdfEditException.Reason.VERIFICATION_FAILED,
                "The saved file did not pass verification: ${e.message}", e,
            )
        }

        val next = File(workDir, "state-${++generation}.pdf")
        // Renaming keeps the file the reloaded document has open; only its name changes.
        if (!tmp.renameTo(next)) {
            reloaded.close()
            tmp.delete()
            throw PdfEditException(PdfEditException.Reason.FAILED, "The saved file could not be put in place")
        }
        continueFrom(reloaded, next)
        val lastPage = if (change != null && change.lastPage >= pageIndex) change.lastPage else pageIndex
        states.add(State(next.length(), kind, pageIndex, lastPage, change?.addedAt ?: -1, change?.added ?: 0))
    }

    /** Makes [file], already loaded as [loaded], the state the session works on. */
    private fun continueFrom(loaded: PDDocument, file: File) {
        try {
            doc.close()
        } catch (_: Exception) {
        }
        if (baseFile != originalFile && baseFile != file) baseFile.delete()
        doc = loaded
        baseFile = file
        currentFile = file
        baseTrailerSize = trailerSize(doc)
        dirty.clear()
        // Cached text refers to objects of the document that was just closed.
        textCache.clear()
    }

    /** Cheap sanity check that does not depend on any PDF parser. */
    private fun structuralCheck(file: File) {
        val base = baseFile.length()
        val length = file.length()
        if (length <= base) throw IOException("Update is empty")
        RandomAccessFile(file, "r").use { raf ->
            val tailSize = minOf(1024L, length).toInt()
            val tail = ByteArray(tailSize)
            raf.seek(length - tailSize)
            raf.readFully(tail)
            val text = String(tail, Charsets.ISO_8859_1)
            val eof = text.lastIndexOf("%%EOF")
            val sx = text.lastIndexOf("startxref")
            if (eof < 0 || sx < 0 || sx > eof) throw IOException("Missing end-of-file marker")
            val offset = text.substring(sx + 9, eof).trim().toLongOrNull() ?: throw IOException("Bad startxref")
            // The new cross-reference section must live in the appended part.
            if (offset < base || offset >= length) throw IOException("Cross-reference offset out of range")
        }
    }

    /** Throws away the in-memory document, which a failed edit has left half changed, and reloads the file. */
    private fun rollback() {
        try {
            doc.close()
        } catch (_: Exception) {
        }
        dirty.clear()
        textCache.clear()
        doc = load(baseFile, workDir)
        baseTrailerSize = trailerSize(doc)
        invalidateHandles()
    }

    /**
     * Makes every [TextSelection] and [ParagraphInfo] handed out so far unusable. Needed when
     * pages may have changed places, and after a failed edit.
     */
    private fun invalidateHandles() {
        val fresh = (revisions.maxOrNull() ?: 0) + 1
        revisions = IntArray(doc.numberOfPages) { fresh }
    }

    // --- undo -------------------------------------------------------------------------------------

    /**
     * Takes back the last edit that has not been taken back yet.
     *
     * Because every edit only added to the end of the file, undoing one means cutting the file
     * off where that edit began: [currentFile] afterwards has exactly the bytes it had before
     * the edit. Edits made before the document was opened in this session cannot be undone.
     *
     * @return what was undone, or null when there is nothing to undo
     */
    @Throws(PdfEditException::class)
    fun undo(): UndoneEdit? {
        checkOpen()
        if (states.size < 2) return null
        val undone = states[states.size - 1]
        val target = states[states.size - 2]
        val file: File
        val loaded: PDDocument
        try {
            if (states.size == 2) {
                // Back to the document as it was opened: that file is still there, untouched.
                file = originalFile
            } else {
                file = File(workDir, "state-${++generation}.pdf")
                copyPrefix(currentFile, file, target.length)
            }
            loaded = try {
                load(file, workDir)
            } catch (e: Exception) {
                if (file != originalFile) file.delete()
                throw e
            }
        } catch (e: Exception) {
            throw PdfEditException(PdfEditException.Reason.FAILED, "Undo failed: ${e.message}", e)
        }
        continueFrom(loaded, file)
        states.removeAt(states.size - 1)
        invalidateHandles()
        val page = when (undone.kind) {
            // the added pages are gone: show the page they had been put behind
            EditKind.PAGES_ADDED -> (undone.pageIndex - 1).coerceIn(0, pageCount - 1)
            // a deleted page is back in its place
            else -> undone.pageIndex.coerceIn(0, pageCount - 1)
        }
        if (undone.kind != EditKind.PARAGRAPH_EDITED) return UndoneEdit(undone.kind!!, page)
        // A paragraph edit may have changed the pages behind its own, and added pages: those
        // are gone again, and the pages before them are as they were.
        val removed = if (undone.addedAt >= 0) undone.added else 0
        val last = (if (removed > 0) undone.addedAt - 1 else undone.lastPage).coerceIn(page, pageCount - 1)
        return UndoneEdit(undone.kind, page, last, removed, if (removed > 0) undone.addedAt else -1)
    }

    private fun copyPrefix(from: File, to: File, length: Long) {
        FileInputStream(from).channel.use { src ->
            FileOutputStream(to).channel.use { dst ->
                var position = 0L
                while (position < length) {
                    val n = src.transferTo(position, length - position, dst)
                    if (n <= 0) throw IOException("Could not copy the document")
                    position += n
                }
            }
        }
        if (to.length() != length) throw IOException("Could not copy the document")
    }

    /**
     * Copies the document's file as it is to [target]: all edits, and with them everything
     * they replaced (see the class description). For keeping the document somewhere; to hand
     * it on, use [exportTo].
     */
    @Throws(IOException::class)
    fun copyTo(target: File) {
        checkOpen()
        currentFile.copyTo(target, overwrite = true)
    }

    /**
     * Writes the document, or a range of its pages, to [target] as a file to hand on.
     *
     * A whole document from which nothing has been taken out is copied byte for byte, so that
     * digital signatures in it stay valid. In every other case the file is written from
     * scratch and holds only what the pages asked for show: no earlier wording of edited
     * text, no removed highlights, no deleted pages, none of the pages outside the range (see
     * [Exporter] for what that means for bookmarks, forms and the like). A file written from
     * scratch is checked like a saved edit before it is handed out, and digital signatures in
     * it are no longer valid.
     *
     * The document itself is not changed, and can be edited and undone as before.
     *
     * @param pages the pages to write (first to last, both included), or null for all
     * @throws PdfEditException if the file could not be written or did not pass verification
     *   ([target] is not left behind then), or with [PdfEditException.Reason.NOT_ALLOWED] when
     *   a range of a protected document is asked for
     */
    @Throws(PdfEditException::class)
    fun exportTo(target: File, pages: IntRange? = null): ExportResult {
        checkOpen()
        val count = pageCount
        if (pages != null) {
            require(pages.first in 0 until count && pages.last in pages.first until count) {
                "No pages ${pages.first}..${pages.last} in a document of $count"
            }
        }
        val range = pages?.takeUnless { it.first == 0 && it.last == count - 1 }
        val history = history()
        if (range == null && (history and IncrementWriter.HOLDS_REMOVED_CONTENT) == 0) {
            try {
                currentFile.copyTo(target, overwrite = true)
            } catch (e: Exception) {
                target.delete()
                throw PdfEditException(PdfEditException.Reason.FAILED, "The copy could not be written: ${e.message}", e)
            }
            return ExportResult(count, exactCopy = true)
        }
        // Protected documents are never rewritten (see capabilities), and never edited, so
        // the only thing that gets here is a request for some of their pages.
        if (capabilities.encrypted) {
            throw PdfEditException(PdfEditException.Reason.NOT_ALLOWED, "A protected document can only be passed on whole")
        }
        val tmp = File(workDir, "export.tmp")
        tmp.delete()
        try {
            val written = try {
                load(currentFile, workDir).use { copy ->
                    Exporter.write(copy, tmp, range, sweep = (history and IncrementWriter.HOLDS_REMOVED_PAGES) != 0)
                }
            } catch (e: Exception) {
                throw PdfEditException(PdfEditException.Reason.FAILED, "The copy could not be written: ${e.message}", e)
            }
            val size = written.pages.size
            try {
                // every page that was touched on the way, and a spread of the others
                val sample = (written.slimmed.sorted().take(MAX_PAGE_CHECKS) + spread(size, MAX_PAGE_CHECKS)).distinct()
                val check = SaveCheck(size, unchanged = sample.map { PagePair(before = written.pages[it], after = it) })
                verifier?.verify(tmp, currentFile, check)
                load(tmp, workDir).use { reloaded ->
                    if (reloaded.numberOfPages != size) throw IOException("${reloaded.numberOfPages} pages were written instead of $size")
                }
            } catch (e: Exception) {
                throw PdfEditException(
                    PdfEditException.Reason.VERIFICATION_FAILED,
                    "The copy did not pass verification: ${e.message}", e,
                )
            }
            try {
                tmp.copyTo(target, overwrite = true)
            } catch (e: Exception) {
                target.delete()
                throw PdfEditException(PdfEditException.Reason.FAILED, "The copy could not be written: ${e.message}", e)
            }
            return ExportResult(size, exactCopy = false)
        } catch (e: OutOfMemoryError) {
            throw PdfEditException(PdfEditException.Reason.FAILED, "Not enough memory to write the copy", e)
        } finally {
            tmp.delete()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            doc.close()
        } catch (_: Exception) {
        }
        fonts.close()
        textCache.clear()
        dirty.clear()
    }

    companion object {
        private const val TEXT_CACHE_PAGES = 6
        private const val SUMMARY_CACHE_PAGES = 32

        /** How many pages of a kind (copied, moved) a verifier is asked to compare at most. */
        private const val MAX_PAGE_CHECKS = 8

        /** A picture is drawn inside its box; only the smoothing of its edges reaches beyond. */
        private const val PICTURE_OVERHANG = 1f

        /** The smallest box that is ticked or cleared, in points: below that there is nothing to see. */
        private const val MIN_BOX = 2f

        /** Up to [limit] of the numbers 0 until [count], evenly spread, with both ends. */
        private fun spread(count: Int, limit: Int): List<Int> =
            if (count <= limit) (0 until count).toList()
            else (0 until limit).map { (it.toLong() * (count - 1) / (limit - 1)).toInt() }.distinct()
        private const val MAIN_MEMORY_BYTES = 24L * 1024 * 1024

        /**
         * Pays one-off start-up costs of the PDF library now (it loads the metrics of the 14
         * standard fonts the first time any Type 1 font is met) instead of on the user's first tap.
         */
        private fun warmUp() {
            try {
                PDType1Font.HELVETICA.name
            } catch (_: Throwable) {
            }
        }

        private fun trailerSize(doc: PDDocument): Long =
            maxOf(doc.document.trailer.getLong(COSName.SIZE, 0L), doc.document.highestXRefObjectNumber + 1)

        private fun load(file: File, workDir: File): PDDocument {
            val memory = MemoryUsageSetting.setupMixed(MAIN_MEMORY_BYTES).setTempDir(workDir)
            return PDDocument.load(file, memory)
        }

        /**
         * Opens [file].
         *
         * @param file a private copy of the PDF; it is read but never written
         * @param workDir a private directory for the session's working files
         * @param verifier independent check applied to every file the session writes
         * @throws PdfPasswordRequiredException if the file needs a password
         * @throws PdfOpenException if the file cannot be read as a PDF
         */
        @JvmStatic
        @Throws(PdfOpenException::class)
        fun open(context: Context, file: File, workDir: File, verifier: SaveVerifier? = null): PdfSession {
            val app = context.applicationContext
            if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(app)
            BundledFontMapper.install { name -> app.assets.open(name) }
            if (!workDir.isDirectory && !workDir.mkdirs()) throw PdfOpenException("Cannot create working directory")
            val doc = try {
                load(file, workDir)
            } catch (e: InvalidPasswordException) {
                throw PdfPasswordRequiredException(e)
            } catch (e: Exception) {
                throw PdfOpenException(e.message ?: "Not a readable PDF", e)
            } catch (e: OutOfMemoryError) {
                throw PdfOpenException("This PDF is too large to open for editing", e)
            } catch (e: LinkageError) {
                // Certificate-encrypted PDFs need a cryptography library that is deliberately
                // not part of the app (see pdfcore/build.gradle.kts).
                throw PdfOpenException("This PDF is protected in a way that is not supported", e)
            }
            val fonts = FontBook { name -> app.assets.open(name) }
            warmUp()
            return PdfSession(doc, file, workDir, verifier, fonts)
        }
    }
}
