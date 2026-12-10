package io.github.legacylive88.simplepdfs.pdfcore

/**
 * Public data model of the PDF engine.
 *
 * ## Coordinate space
 *
 * Everything the engine exposes is expressed in **page display space**:
 *  - units are PDF points (1/72 inch),
 *  - the origin is the top-left corner of the page *as it is displayed* (the page's
 *    `/Rotate` and `/CropBox` are already applied),
 *  - x grows to the right and y grows downwards.
 *
 * This is the same space Android's `PdfRenderer` renders into, so a UI can map between
 * screen pixels and engine coordinates with a single scale factor.
 */

/** A point in page display space. */
data class PdfPoint(val x: Float, val y: Float)

/** Size of a page in display space (points). */
data class PageSize(val width: Float, val height: Float)

/**
 * A four-cornered box in page display space. For upright text this is an axis-aligned
 * rectangle; for rotated text it is the rotated rectangle.
 *
 * Corner order follows the text direction: (x1,y1) start-top, (x2,y2) end-top,
 * (x3,y3) end-bottom, (x4,y4) start-bottom.
 */
data class Quad(
    val x1: Float, val y1: Float,
    val x2: Float, val y2: Float,
    val x3: Float, val y3: Float,
    val x4: Float, val y4: Float,
) {
    val left: Float get() = minOf(minOf(x1, x2), minOf(x3, x4))
    val right: Float get() = maxOf(maxOf(x1, x2), maxOf(x3, x4))
    val top: Float get() = minOf(minOf(y1, y2), minOf(y3, y4))
    val bottom: Float get() = maxOf(maxOf(y1, y2), maxOf(y3, y4))

    /** True when [x],[y] lies inside this quad (convex polygon test). */
    fun contains(x: Float, y: Float): Boolean {
        val xs = floatArrayOf(x1, x2, x3, x4)
        val ys = floatArrayOf(y1, y2, y3, y4)
        var sign = 0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val cross = (xs[j] - xs[i]) * (y - ys[i]) - (ys[j] - ys[i]) * (x - xs[i])
            if (cross != 0f) {
                val s = if (cross > 0f) 1 else -1
                if (sign == 0) sign = s else if (sign != s) return false
            }
        }
        return true
    }
}

/**
 * A range of text on one page, produced by [PdfSession.select].
 *
 * @property text the selected text, ready for the clipboard
 * @property quads one box per selected line (or line fragment), in display space
 */
class TextSelection internal constructor(
    val pageIndex: Int,
    val text: String,
    val quads: List<Quad>,
    internal val pageRevision: Int,
    internal val startSeq: Int,
    internal val endSeq: Int,
)

/** Why a paragraph cannot be edited. */
enum class NotEditableReason {
    /** The document is encrypted or its author has disallowed modification. */
    DOCUMENT_PROTECTED,

    /** The text is invisible (typically the OCR layer of a scanned page). */
    INVISIBLE_TEXT,

    /** The PDF does not say which characters some glyphs are, so they cannot be shown for editing. */
    UNREADABLE_CHARACTERS,

    /** Right-to-left or vertically written text; re-typesetting is not supported yet. */
    UNSUPPORTED_WRITING_DIRECTION,
}

/**
 * A paragraph found on a page, produced by [PdfSession.paragraphAt].
 *
 * @property text the paragraph as one flowing string (line breaks removed)
 * @property quads one box per line, in display space
 * @property editable whether [PdfSession.replaceParagraph] can be used on it
 * @property replacementFontName human readable name of the bundled font the paragraph will be
 *   re-typeset in when edited
 */
class ParagraphInfo internal constructor(
    val pageIndex: Int,
    val text: String,
    val quads: List<Quad>,
    val editable: Boolean,
    val notEditableReason: NotEditableReason?,
    val replacementFontName: String,
    val fontSize: Float,
    internal val pageRevision: Int,
    internal val paragraphIndex: Int,
) {
    val left: Float get() = quads.minOf { it.left }
    val right: Float get() = quads.maxOf { it.right }
    val top: Float get() = quads.minOf { it.top }
    val bottom: Float get() = quads.maxOf { it.bottom }
}

/** Kind of text-markup annotation. Only [HIGHLIGHT] is created or changed by this app. */
enum class MarkupKind { HIGHLIGHT, UNDERLINE, STRIKEOUT, SQUIGGLY }

/**
 * A text-markup annotation on a page (created by this app or any other PDF app).
 *
 * @property colorRgb 0xRRGGBB
 * @property opacity 0..1
 */
class MarkupInfo internal constructor(
    val pageIndex: Int,
    val kind: MarkupKind,
    val colorRgb: Int,
    val opacity: Float,
    val quads: List<Quad>,
)

/**
 * Kinds of annotation, other than text markup, that put something on a page. The engine only
 * reports that they exist ([PdfSession.otherAnnotationKinds]); it does not draw them. A viewer
 * whose renderer leaves some of them out can then tell the reader so.
 */
enum class AnnotationKind {
    /** Form fields, including the values typed into them. */
    FORM_FIELD,

    /** Sticky notes and text typed onto the page. */
    NOTE,

    /** Rubber stamps ("Approved", signatures placed as pictures…). */
    STAMP,

    /** Freehand ink, lines, rectangles, circles, polygons. */
    DRAWING,

    /** Anything else: attachments, media, redaction marks… */
    OTHER,
}

/**
 * A tick box or option button that is a form field of the document, as [PdfSession.formBoxes]
 * lists them.
 *
 * @property box where it is, in display space
 * @property checked it is ticked (chosen) now
 * @property radio it is one of a group of options of which one is chosen at a time
 * @property locked the form does not allow it to be changed
 * @property canBeCleared false for an option of a group in which one has to stay chosen: such
 *   a one is changed by choosing another
 * @property framed the field draws its own outline, so a renderer that leaves form fields out
 *   shows nothing where it is
 */
class FormBox internal constructor(
    val pageIndex: Int,
    val box: Quad,
    val checked: Boolean,
    val radio: Boolean,
    val locked: Boolean,
    val canBeCleared: Boolean,
    val framed: Boolean,
    internal val pageRevision: Int,
    internal val annotationIndex: Int,
)

/** How [PdfSession.clearBox] cleared a box. */
enum class BoxCleared {
    /** A tick this app had drawn was taken off the page: the page is as it was before the tick. */
    TICK_REMOVED,

    /** What was in the box was covered with the colour of the paper. It is still in the file, underneath. */
    COVERED,
}

/** Result of [PdfSession.replaceParagraph]. */
class ParagraphEditResult internal constructor(
    /** False when the text was identical and nothing was written. */
    val changed: Boolean,
    /** Font scale that was applied to make the new text fit (1.0 = original size). */
    val fontScale: Float,
    /** True when the text did not fit even at the smallest allowed size and may overlap what follows. */
    val overflowed: Boolean,
    /** Number of lines the new text was laid out in. */
    val lineCount: Int,
    /** What became of what is below the paragraph. */
    val flow: TextFlow = TextFlow.NOT_NEEDED,
    /** Why what is below the paragraph was left where it is; null unless [flow] is [TextFlow.LEFT_IN_PLACE]. */
    val flowObstacle: FlowObstacle? = null,
    /**
     * How far what is below the paragraph was moved on its page, in points down the page as
     * displayed (negative: up). 0 unless [flow] is [TextFlow.MOVED] – and 0 as well when all
     * that moved went on to the next page (see [lastPageChanged]).
     */
    val movedBy: Float = 0f,
    /**
     * The last page the edit changed: the paragraph's own page, or a later one when what no
     * longer fitted on a page went on to the next. Every page from the paragraph's own to this
     * one may look different now.
     */
    val lastPageChanged: Int = -1,
    /**
     * The number of the first page the edit added to the document to hold what no longer
     * fitted; -1 when it added none. See [pagesAdded].
     */
    val pageAdded: Int = -1,
    /**
     * How many lines of the paragraph itself stand on the pages behind its own – at the head
     * of the next page, and of further pages where they are more than a page holds – because
     * its own page was full.
     */
    val linesOnNextPage: Int = 0,
    /**
     * How many pages the edit added: 0, mostly 1, more where the text that was put in is
     * longer than a page. They follow each other from [pageAdded] to [lastPageChanged], and
     * the pages behind them have each moved on by that many.
     */
    val pagesAdded: Int = 0,
)

/** What became of the things below a paragraph whose text was changed; see [PdfSession.replaceParagraph]. */
enum class TextFlow {
    /**
     * Nothing had to move: the paragraph takes up as many lines as before, or nothing is
     * below it that its new length makes a difference to.
     */
    NOT_NEEDED,

    /** What is below the paragraph was moved down or up by as much as the paragraph became longer or shorter. */
    MOVED,

    /**
     * The paragraph was changed in the room it had and everything else is where it was;
     * [ParagraphEditResult.flowObstacle] says why.
     */
    LEFT_IN_PLACE,
}

/** Why the things below an edited paragraph were not moved. */
enum class FlowObstacle {
    /** The caller asked for the paragraph to be changed in place. */
    SWITCHED_OFF,

    /**
     * The paragraph is not part of the text that runs down the page: a running head or foot,
     * a page number, text written at an angle.
     */
    NOT_BODY_TEXT,

    /**
     * Things on the page overlap in a way that leaves no clean line between what would move
     * and what would stay: other text lies across the paragraph's last line, or something that
     * cannot move begins within it (a picture or a stamp put over the end of the paragraph).
     */
    ENTANGLED,

    /** The paragraph is in a column, or beside something, with no room left below it. */
    COLUMN_FULL,

    /**
     * The paragraph is in a frame or table that would have to grow past what is below or
     * around it, or it stands on a picture or in a shape that cannot be made longer (an oval,
     * a balloon) and would leave it by its foot.
     */
    FRAME_FULL,

    /**
     * The page is full, and what no longer fits cannot go on to another page: light text on a
     * dark page, for one, which would not be seen on a page of its own.
     */
    PAGE_FULL,

    /** The page's content is put together in a way that does not allow parts of it to be moved safely. */
    PAGE_LAYOUT,

    /**
     * What no longer fits on the page would fill more pages than one edit may add (twenty),
     * or holds something that is larger than a page.
     */
    TOO_FAR,

    /** Moving was tried and its result did not pass the checks; it was taken back. */
    FAILED,
}

/** What the document allows, derived from encryption and permission flags. */
class DocumentCapabilities internal constructor(
    /** The file is encrypted (even if it opened without a password). */
    val encrypted: Boolean,
    /** Text may be extracted (copied). */
    val canCopyText: Boolean,
    /** Highlights may be added/removed and written back. */
    val canAnnotate: Boolean,
    /** Page content (paragraph text) may be changed and written back. */
    val canEditContent: Boolean,
)

/** Thrown when the engine cannot open a document. */
open class PdfOpenException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Thrown when the document needs a password to be opened. */
class PdfPasswordRequiredException(cause: Throwable? = null) :
    PdfOpenException("This PDF is password protected", cause)

/**
 * Thrown when an edit could not be applied. The session has been rolled back to the last
 * successfully saved state, so the document on disk and in memory are unchanged.
 */
class PdfEditException(val reason: Reason, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Reason {
        /** The selection/paragraph belongs to an older version of the page. Ask again. */
        STALE,
        /** The document forbids this change. */
        NOT_ALLOWED,
        /** The new text contains characters the bundled fonts cannot draw. */
        UNSUPPORTED_CHARACTERS,
        /** The paragraph cannot be edited (see [ParagraphInfo.notEditableReason]). */
        NOT_EDITABLE,
        /** The change was applied in memory but the result failed verification and was discarded. */
        VERIFICATION_FAILED,
        /** A document must keep at least one page, so its only page cannot be deleted. */
        LAST_PAGE,
        /** The document whose pages were to be added cannot be read as a PDF, or has no pages. */
        SOURCE_UNREADABLE,
        /** The document whose pages were to be added is protected (password or other restrictions). */
        SOURCE_PROTECTED,
        /** The content of the page cannot be read well enough to add something to it safely. */
        PAGE_CONTENT_UNREADABLE,
        /** Anything else (I/O, malformed PDF structures…). */
        FAILED,
    }
}

/**
 * How the coordinates a page's content is written in relate to the page as it is displayed:
 * turned by its `/Rotate`, cut to its crop box, measured from the top left corner with y
 * running down.
 * ```
 * display x = a·x + c·y + e
 * display y = b·x + d·y + f
 * ```
 * A renderer works this out for itself. This is for one that has to be told – see
 * [PageFrames], and `TurnedPages` in the app for the renderer that needs it.
 *
 * @property width width of the page as displayed, in points
 * @property height height of the page as displayed, in points
 */
class PageFrame(
    val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float,
    val width: Float, val height: Float,
) {
    /**
     * True when the page is displayed just as it is written: not turned, and with its bottom
     * left corner where its coordinates begin. Most pages are.
     */
    val isPlain: Boolean get() = a == 1f && b == 0f && c == 0f && d == -1f && e == 0f && f == height

    /** Where a point of the page's own coordinates is on the displayed page. */
    fun displayX(x: Float, y: Float): Float = a * x + c * y + e
    fun displayY(x: Float, y: Float): Float = b * x + d * y + f
}

/**
 * What an edit did to one page, as told to a [SaveVerifier].
 *
 * @property contentChanged true when the page's own content was rewritten (a paragraph edit);
 *   false when only annotations changed (highlights), which never alters how page content renders
 * @property area where the change is, in display space: the old and the new text of an edited
 *   paragraph, or the selection of a highlight. Everything outside it must look exactly as before.
 * @property overhang how far, in points, ink may reach beyond [area]. Glyphs overhang their
 *   boxes (italics, accents, long descenders), and the larger the type the further.
 * @property picture set when the edit put a picture on the page: besides nothing having
 *   changed outside [area], the picture must be there
 * @property previousIndex the number the page had in the document as it was. It differs from
 *   [pageIndex] when the same edit put a page in before this one. [NEW_PAGE] for a page the
 *   edit added: there is nothing to compare it with, and outside [area] it must be empty.
 * @property moves what the edit moved to a new place on this page – down or up the page, or
 *   from another page – and that must look there as it looked where it was. Each lies within
 *   [area] as well.
 */
class PageChange(
    val pageIndex: Int,
    /** Size of the page in the same display space as [area]. */
    val pageSize: PageSize,
    val contentChanged: Boolean,
    val area: List<Quad>,
    val overhang: Float = MIN_OVERHANG,
    val picture: PlacedPicture? = null,
    val previousIndex: Int = pageIndex,
    val moves: List<PageMove> = emptyList(),
) {
    /** True for a page that the edit added to the document. */
    val isNew: Boolean get() = previousIndex == NEW_PAGE

    companion object {
        /** Overhang assumed for ordinary text sizes, in points. */
        const val MIN_OVERHANG = 6f

        /** Upper limit, so that very large type does not exempt half the page from checking. */
        const val MAX_OVERHANG = 24f

        /** Overhang allowed for type of the given em size (points). */
        fun overhangFor(fontSize: Float): Float = (fontSize * 0.35f).coerceIn(MIN_OVERHANG, MAX_OVERHANG)

        /** [previousIndex] of a page that was not there before. */
        const val NEW_PAGE = -1
    }
}

/**
 * Something an edit moved, as told to a [SaveVerifier]: what stands in [area] now (display
 * space of the page of the [PageChange]) stood on page [fromPage] of the document as it was,
 * [dx] points further left and [dy] points further up – and must look the same there.
 *
 * Everything that moves on a page moves by the same distance, so the moves of a page have
 * one [fromPage], [dx] and [dy] for all that moved down or up it, and another for each page
 * that something came from.
 */
class PageMove(val area: Quad, val fromPage: Int, val dx: Float, val dy: Float)

/**
 * A picture to put on a page with [PdfSession.placeImage].
 *
 * @property width number of pixels in a row
 * @property height number of rows
 * @property pixels row by row from the top left, each `0xAARRGGBB`. The colour is as it is,
 *   not multiplied by the opacity (what Android's `Bitmap.getPixels` hands out). The array is
 *   used as it is and must not be changed afterwards.
 */
class StampImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width in 1..MAX_SIDE && height in 1..MAX_SIDE) { "A picture must be 1 to $MAX_SIDE pixels wide and high" }
        require(width.toLong() * height <= MAX_PIXELS) { "A picture may have $MAX_PIXELS pixels at most" }
        require(pixels.size == width * height) { "A picture of $width x $height needs ${width * height} pixels" }
    }

    companion object {
        const val MAX_SIDE = 4096
        const val MAX_PIXELS = 4_000_000
    }
}

/**
 * A picture that an edit has put on a page, as told to a [SaveVerifier]: inside [box] the page
 * must now look like the page as it was with [image] laid over it.
 *
 * @property removed the edit took the picture *off* the page instead: the page as it was must
 *   look like the page as it is now with [image] laid over it
 */
class PlacedPicture(val box: Quad, val image: StampImage, val removed: Boolean = false)

/**
 * Two pages that must look the same: page [before] of the document as it was and page [after]
 * of the newly written file. After a page has been deleted, for example, what was page 5 must
 * now be page 4 and look exactly as it did.
 */
class PagePair(val before: Int, val after: Int)

/**
 * A page of the newly written file that must look like a page of another file: page
 * [sourcePage] of [source] was brought in as page [page].
 */
class CopiedPage(val source: java.io.File, val sourcePage: Int, val page: Int)

/**
 * What a newly written file has to satisfy before the engine accepts it.
 *
 * @property expectedPageCount number of pages the file must have
 * @property changes pages whose own content or annotations were changed, and pages the edit
 *   added (see [PageChange.previousIndex])
 * @property unchanged pages that only moved, or did not change at all, and must look the same
 * @property copied pages that came from another document
 */
class SaveCheck(
    val expectedPageCount: Int,
    val changes: List<PageChange> = emptyList(),
    val unchanged: List<PagePair> = emptyList(),
    val copied: List<CopiedPage> = emptyList(),
)

/**
 * Checks a freshly written file before the engine accepts it as the new document state.
 * The app supplies an implementation backed by an independent PDF implementation (Android's
 * PdfRenderer), so an edit is only ever kept if a second implementation can open the result
 * and agrees that nothing changed except what was meant to.
 */
fun interface SaveVerifier {
    /**
     * @param candidate the newly written file
     * @param previous the document as it was before this edit
     * @param check what the candidate must satisfy
     * @throws Exception if the candidate is not acceptable
     */
    @Throws(Exception::class)
    fun verify(candidate: java.io.File, previous: java.io.File, check: SaveCheck)
}

/**
 * Result of [PdfSession.exportTo].
 *
 * @property pageCount number of pages in the written file
 * @property exactCopy true when the file is byte for byte the document's own file; false when
 *   it was written from scratch so that it holds nothing but the pages asked for
 */
class ExportResult internal constructor(val pageCount: Int, val exactCopy: Boolean)

/** What kind of change an edit made; lets the app say what Undo has taken back. */
enum class EditKind {
    HIGHLIGHT_ADDED, HIGHLIGHT_REMOVED, PARAGRAPH_EDITED, PAGE_DELETED, PAGES_ADDED, IMAGE_PLACED,

    /** A box was ticked: a tick was drawn into it, or a form field was switched on. */
    BOX_TICKED,

    /** A box was cleared: a tick was taken off or covered, or a form field was switched off. */
    BOX_CLEARED,
}

/**
 * An edit that [PdfSession.undo] has taken back.
 *
 * @property pageIndex the page to show the user: where the edit had been made, as a page
 *   number of the document as it is now
 * @property lastPageIndex the last page, numbered as the document is now, that may look
 *   different now: an edited paragraph may have moved what was on the pages behind its own.
 *   Every page from [pageIndex] to this one may have changed. For the other kinds of edit,
 *   [pageIndex].
 * @property pagesRemoved how many pages the undo took out of the document because the
 *   paragraph edit that was taken back had added them; 0 for the other kinds of edit
 *   (deleting and adding pages say what they did by their kind)
 * @property pagesRemovedAt the number the first of those pages had; -1 when there were none
 */
class UndoneEdit(
    val kind: EditKind,
    val pageIndex: Int,
    val lastPageIndex: Int = pageIndex,
    val pagesRemoved: Int = 0,
    val pagesRemovedAt: Int = -1,
)
