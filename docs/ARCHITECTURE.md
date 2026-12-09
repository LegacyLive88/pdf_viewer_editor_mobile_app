# Architecture

Legacy's Simple PDFs is a native Android app written in Kotlin. There is no WebView and no
JavaScript: pages are drawn by Android's own PDF renderer onto a custom view, and everything
that reads or changes the *content* of a PDF is done by an engine module that has no UI code.

```
┌──────────────────────────── app ────────────────────────────┐
│ MainActivity          one screen: title bar, pages, tools     │
│ DocumentViewModel     all behaviour; owns the open document   │
│ view/PdfPagesView     scroll · zoom · taps · overlays         │
│ render/PageRasterizer pixels (Android PdfRenderer)            │
│ doc/DocumentSource    reads the document, writes edits back   │
│ sign/                 the signature picture: read, freed of   │
│                       its paper, kept on the device           │
└───────────────┬─────────────────────────────────────────────┘
                │ public Kotlin API (PdfSession, data classes)
┌───────────────▼────────────────── pdfcore ───────────────────┐
│ PdfSession            one open document                       │
│ GlyphExtractor        every glyph + where it comes from       │
│ LayoutAnalyzer        glyphs → lines → words → paragraphs     │
│ Markup                highlight annotations                   │
│ ParagraphEditor       content-stream rewrite + typesetting    │
│ PageTree, PageRemoval taking pages out, and what pointed at   │
│                       them                                    │
│ GraphCopy, PageImport bringing in the pages of another PDF    │
│ Exporter              a clean file to hand on (all or some    │
│                       pages)                                  │
│ ContentEnd, ImageStamp a picture put on a page                │
│ IncrementWriter       incremental save                        │
└──────────────────────────────────────────────────────────────┘
        PdfBox-Android (Apache 2.0) · Liberation & DejaVu fonts
```

## Why these choices

| Decision | Reason |
|---|---|
| **Kotlin, native views** instead of ReactJS | The README asked for React but allowed another language "if it would work better", and ruled out wrapper apps. The hard parts here – pixel rendering, gesture handling and byte-level PDF surgery – are all native work on Android; a React Native shell would only add a bridge in front of the same native code. |
| **Two modules** | `pdfcore` knows nothing about screens. That keeps it testable on a plain JVM and means it can later be wrapped as a React Native native module (or reused in another app) without untangling UI code. |
| **Android `PdfRenderer` for pixels** | It is PDFium, maintained by Google and updated with the system. Nothing to bundle, so the APK stays small, and pages look the same as in other apps on the device. |
| **PdfBox-Android for content** | The only mature, permissively licensed (Apache 2.0) library that exposes PDF internals at the level needed to edit text. MuPDF and iText are AGPL. |
| **Edits are incremental updates, one per edit** | The original bytes of the user's file are never rewritten, and every earlier state of the document is the same file cut off at an earlier point. That is all Undo needs – see [Saving](#saving). |
| **Every save is verified by a second PDF implementation** | The engine writes with PdfBox; the result is only accepted if Android's PDFium opens it, can draw the changed pages and – after a paragraph edit – draws the page *identically to before* everywhere outside the edited paragraph. After pages were removed or added, the pages around them must look exactly as they did, and added pages exactly like the pages they were copied from. After a picture was placed, the page must look like the page as it was with the picture laid over it. |
| **A signature is page content, not an annotation** | Page content is shown and printed by every PDF program. Annotations are not: Android's own renderer leaves stamps out, and editors let them be dragged away. The price – nothing but Undo removes it again – is the point of a signature. See [Putting a picture on a page](#putting-a-picture-on-a-page-contentend-imagestamp). |
| **The file that is edited and the file that is handed on are two things** | Appending makes saving safe and Undo exact, but leaves everything that was removed inside the file. So "Save copy" and "Share" write a new file from scratch once something has been taken out (`Exporter`), while the document's own file keeps its history. See [Copies to hand on](#copies-to-hand-on-exporter). |
| **The release build is not code-shrunk** | With R8 on, the on-device tests cannot run against the release APK. Unshrunk, the APK that ships is the one the whole device suite ran against. Costs 3.5 MB. See BUILD_AND_RELEASE.md → Size. |
| **All platform renderers are created in one place** (`RendererFactory`) | Android 7 crashes some time after a renderer fails to open a file. The workaround – one spare renderer kept open per failure – only works if every creation goes through it. |
| **What a device's renderer does is measured, not looked up** (`AnnotationProbe`, `TurnedPages`) | The renderer is a system component with a history: it draws no annotations on one Android version and form fields on another, and on Android 7 it forgets how a page is turned when it is handed a transform. Each is found out once per run by drawing a tiny PDF the app carries in code and looking at the result. A table of versions would be wrong for the versions nobody tested. |
| **No Bouncy Castle** | The PDF library's cryptography dependency (2 MB) is only used for certificate-encrypted PDFs, which Android's renderer cannot open anyway. It is excluded from the build. |

## The document life cycle

1. **Open.** The app is given a `content://` URI (file picker, "Open with", "Share to"). It
   copies the document into its private cache – PDF libraries need a real, seekable file, and
   many providers only offer streams – and remembers whether the URI can be written. Every
   open gets a working folder of its own (`cache/documents/doc-…`), which goes when the
   document is closed. Folders that an earlier run of the app left behind are removed at the
   next open; those made in the current run are never touched by anyone but their owner,
   because another screen of the app may be working in one (FEATURES.md → Opening and
   viewing).
2. **Show.** `PlatformRasterizer` opens the copy and the first page appears. Sizes of the other
   pages are measured in the background; until a page has been measured it is taken to be as
   large as the first. Drawing does not wait for that, so whatever is worked out for a page
   before it has been measured is provisional. The page view throws away a picture made for
   a size that turned out wrong (`PdfPagesView.onPageSizesChanged`), and each size says
   whether it was measured (`DocumentViewModel.ShownSize`), so that nothing lasting is
   derived from one that was not.
3. **Text engine.** In parallel `PdfSession.open` parses the copy. Until it is ready the
   document can be read, zoomed, shared and copied; taps that need text are queued.
4. **Edit.** An edit runs on the engine thread: change in memory → write `file so far +
   update` to a new file → verify → load that file and carry on from it. If any step fails the
   session reloads the last good file, so memory and disk never disagree.
5. **Mirror back.** The app writes the new tail over the original URI (see below).
6. **Undo.** The engine's file is cut back to its length before the last edit and loaded
   again; the user's file is cut back the same way.
7. **Pages added or removed.** The renderer opens the new file, the list of page sizes is
   rearranged, everything remembered per page number (highlights, the engine's page widths,
   bitmaps) is dropped, and the page view lays the pages out afresh.
8. **Hand on.** "Save copy" and "Share" ask the engine for a file (`PdfSession.exportTo`):
   the working file itself, or a new one written from scratch. The document is not changed by
   it.

### Results that arrive from a system screen

The file screens and the share sheet are other apps. While one is open Android may end this
app, and it starts it again to deliver what was chosen. Two things make that safe:

- what the app has to remember across such a screen is kept in the activity's saved state:
  the page a PDF is to be added behind, the pages a copy is to hold, whether a save is a
  "Save as…";
- a result that arrives before the document is open again waits for it
  (`DocumentViewModel.withDocument`) instead of being dropped.

The chosen PDF is copied into the document's working folder (`incoming.pdf`) before the
engine sees it, for the same reason the document itself is: PDF libraries need a real file.

The picture chosen for a signature needs nothing remembered: if it arrives in an app that
was started afresh, "Your signature" opens with it (`DocumentViewModel.choosePicture`).

## Threads

| Thread | Does | Why |
|---|---|---|
| main | UI, state | |
| `pdf-engine` (1) | everything touching `PdfSession` | PdfBox is not thread-safe; one thread also gives edits a strict order |
| `pdf-render` (1) | everything touching `PdfRenderer` | only one page may be open at a time |
| I/O pool | copying in, mirroring back | |

`DocumentViewModel` is the only class that crosses threads. Taps are *processed* on the engine
thread in arrival order, so a second tap that arrives while the first is still being worked on
is still understood as the second tap.

## Coordinates

All engine results are in **page display space**: points (1/72 in), origin at the top-left of
the page as displayed (rotation and crop box applied), y downwards. This is exactly the space
`PdfRenderer` draws in, so the view converts with one scale factor. `PageGeometry` holds the
conversion to and from PDF user space; it is the only place page rotation is handled.

Should renderer and engine disagree about how large a page is (a PDF can state a `UserUnit`,
which a renderer may or may not go by), taps are divided and overlays multiplied by the ratio
of the two widths. The ratio is not stored: it is worked out from the page's measured size
whenever it is needed, and is 1 for a page that has not been measured
(`DocumentViewModel.ratio`).

One renderer has to be helped into that space. Asked for a whole page, Android 7's
`PdfRenderer` lays the page out as every renderer does. Handed a transform – the only way to
ask for the part of a page that is on the screen – it leaves out the page's own matrix: a
point (x, y) of the page's coordinates is put at (x, H − y), H being the displayed height,
whatever `/Rotate` and the boxes say. `TurnedPages` finds out by trying whether the device's
renderer does this (one page of 20 × 40 points, turned, beginning at (10, 10), with a black
square that belongs top left), and if so `PlatformRasterizer` puts in front of its transform
the mapping from (x, H − y) to where the point belongs. That mapping comes from `PageFrames`
in `pdfcore`: `PageGeometry` for one page, read from the file without a session, page by page
as pages are drawn. A page displayed as it is written needs nothing and gets nothing, so the
common case is untouched.

## Reading text (`GlyphExtractor`, `LayoutAnalyzer`)

A PDF page has no lines or paragraphs, only positioned glyphs. The extractor walks the content
(including nested form XObjects) and records for every glyph both its geometry and its *origin*:
which stream, which operator, which glyph within that operator. The origin is what makes real
editing possible later.

Glyphs become lines, words and paragraphs using two signals:

- **content order** – producers write text in reading order, so glyphs that are adjacent in the
  stream and on one baseline form a line, even across wide gaps;
- **geometry** – fragments that are *not* adjacent in the stream are only joined when about a
  word space apart, which keeps columns and table cells apart.

Lines with one rhythm in one column form a block; inside a block paragraphs are split at
indents, list markers and "short last lines" (the previous line stopped although the next word
would have fitted). These are heuristics: see the limits in [FEATURES.md](FEATURES.md).

Text that cannot be seen is ignored: outside the page, or clipped by the bounding box of a form
it is drawn in.

## Highlights (`Markup`)

A highlight is a standard `/Highlight` annotation with `/QuadPoints` and an appearance stream
(multiply blend), so every other viewer shows it and any PDF editor can remove it. On screen
the app draws markup itself on top of the page bitmap, because Android's renderer does not draw
highlights (on any version, unless asked to on Android 15+; the app never asks, so a highlight
is never drawn twice).

Other annotations – form fields, stamps, notes, drawings – are not drawn by the app. The engine
reports which kinds a document contains and the app tells the user about those the device's
renderer leaves out (see FEATURES.md → Opening and viewing).

## Editing a paragraph (`ParagraphEditor`)

This is a real edit, not white paint over old text.

1. Every text-showing operator (`Tj`, `TJ`, `'`, `"`) that drew part of the paragraph is
   rewritten so that the removed glyphs become an equivalent pen movement. Whatever else the
   operator – or anything after it – draws stays exactly where it was.
2. If the text lives in a form XObject, that form (and enclosing forms) is copied first, so
   other pages sharing it keep their text.
3. The new text is wrapped to the paragraph's width and written in a bundled font that is
   embedded as a subset: Liberation Sans/Serif/Mono (metric-compatible with Arial/Helvetica,
   Times and Courier), with DejaVu Sans for characters Liberation lacks. Size, colour,
   alignment (left, centred, right, justified), first-line indent and line spacing are taken
   from the original.
4. The block is tagged (`/LSPEdit BMC … EMC`) so that, when the page is read again, the
   paragraph is put back in its place in reading order although it sits at the end of the
   content stream.
5. Two safety nets, either of which rejects the edit and rolls it back:
   - *inside the engine:* the page is extracted again and every glyph that was not part of the
     paragraph must still be there, in order, in the same place;
   - *outside the engine* (`RenderComparison`, in the app): Android's renderer draws the page
     before and after, and outside the edited area the two pictures must be the same. This does
     not depend on the engine being right about anything – it also catches a lost image, a
     shifted line or a clipping change that text extraction would never notice.

A bundled font is used because PDFs normally embed only the glyphs they use; the original font
simply cannot draw newly typed characters.

## Removing pages (`PageTree`, `PageRemoval`)

A PDF lists its pages in a tree whose inner nodes carry counts and attributes that their pages
inherit (size, rotation, fonts). `PageTree.remove` takes a page out of its node, removes nodes
that are left empty, corrects the counts up to the root, and always writes the changed list of
children as a new array inside its node – a list that was an object of its own, or shared, is
never edited in place. The page object itself is left alone: it is merely no longer listed.

`PageRemoval.detach` then deals with what pointed at the page: bookmarks, links on other pages,
the document's open action and form fields (FEATURES.md → Delete this page). It first works out
everything it is going to change and only then changes it, and whatever it cannot make sense of
in a damaged file it leaves alone. `PageTree.shiftPageLabels` keeps page numbering continuous.

Each of these returns the dictionaries it changed; they are what the incremental save writes.

## Adding the pages of another PDF (`GraphCopy`, `PageImport`)

A page is the root of a web of objects: its content, fonts, pictures, annotations, and on to
whatever those refer to. `GraphCopy` follows that web from the pages of the other document
and copies it into this one:

- an object several pages share is copied once and the copies share the copy, so links from
  one copied page to another end up on the copy, and a font used on every page is in the file
  once;
- it stops at the edge of the pages: references to anything that belongs to the other
  document as a whole (its page tree, its catalog, pages that were deleted from it but are
  still in its file) are dropped;
- digital signatures – objects with both `/ByteRange` and `/Contents` – are not copied. (That
  also keeps PdfBox's writer out of its signing mode, which it enters for any such object.)
- what a page inherits from its place in the other page tree (size, crop, rotation,
  resources) is written into the copy, which will hang somewhere else. A list of resources
  that many pages inherited stays one object that they all name;
- it works through a list of open objects rather than by recursion: how deeply objects are
  nested is up to whoever made the file.

PdfBox has a class for this (`PDFCloneUtility`, used by its `PDFMergerUtility`). It is not
used because it follows *every* reference, and a page refers to its parent: the whole page
tree of the other document would come along, with all the pages one meant to leave behind.
That matters here, where a file can hold deleted pages.

`PageImport` looks after what pages rely on but do not contain: links to named places are
turned into links to pages before copying; form fields shown on the pages are added to this
document's form (renamed when the name is taken, with the fonts their text needs); layers are
added to this document's list in the state they are in. `PageTree.insertAfter` puts the pages
into the node of the page they follow and corrects the counts up to the root. Size, crop,
rotation and resources that the nodes above that place set for their pages are overridden in
every new page that does not set them itself, with what PDF assumes when nothing is said
(upright, uncropped, no resources) – otherwise the page would inherit them.

Nothing here writes to the other file, and nothing of this document is rewritten: the new
objects and the changed nodes go into one incremental update, like any other edit.

## Putting a picture on a page (`ContentEnd`, `ImageStamp`)

`PdfSession.placeImage` draws a picture on top of what a page shows. It is used for
signatures, and knows nothing about them: it takes pixels, a place and a size.

**What is written.** The page's list of content streams gets one more entry at its end, a
stream of a few dozen bytes: `q`, a matrix that lays the unit square onto the wanted box,
`/LSPIm1 Do`, `Q`. The streams the page had are neither changed nor copied. The picture is
an image object with its colours (three bytes per pixel) and, unless every pixel is opaque,
a second one with its opacity (a soft mask), which is how PDF stores see-through pictures.

**Stored once.** Before a picture is written the document is searched for one that is the
same, sample for sample. "One of ours" is not taken on trust from a name: a candidate
qualifies only if its dictionary says nothing beyond what this code writes and its data
unpacks to exactly the bytes to be placed.

**The state at the end of a page.** What is added behind the content of a page meets
whatever that content left in force: a coordinate system that was scaled or flipped and
never set back (Chromium writes every page that way), a clipping area, a layer that was
begun and not ended. `ContentEnd` reads the page's operators – without interpreting them –
and reports what is still open: unclosed `q`, surplus `Q`, an unfinished text object, open
marked content, and whether anything outside every `q … Q` pair changed the graphics state.
Unless the content is clean, `ImageStamp` puts it between a `q` in a new stream *in front*
and, in the new stream behind it, whatever closes what was left open followed by `Q`. After
that the state is the one a page starts with, whatever the content did, and this is checked
by reading the page again.

One imbalance cannot be closed from outside: a surplus `Q` (which viewers ignore) *after*
the state was changed and *before* something is drawn. The `q` put in front would be closed
by it, and the rest of the page would be drawn in another state than before. Such a page is
refused (`PAGE_CONTENT_UNREADABLE`), as is one whose content cannot be parsed.

**On a turned page** the box is upright as the page is displayed; the matrix is worked out
by sending the corners of the box through `PageGeometry`, so it carries the turn.

**What lies on top.** `Markup.kindsDrawnOver` reports the kinds of annotation that draw
something over a box: stamps, notes, drawings, and form fields that have a value, a frame
or a background. The app uses it to warn (FEATURES.md → Sign).

**Safety nets.** Inside the engine, the page's text is extracted before and after and must
be the same glyphs in the same places. Outside it, the save verifier gets the box and the
pixels (`PageChange.picture`) and checks two things with Android's renderer: outside the
box the page looks exactly as before, and inside it like the page as it was with the picture
laid over it.

For the second, the part of the page with the picture is drawn before and after, 800 pixels
on its longer side (but no finer than 8 pixels to a point), so that a signature is looked at
in about the same number of pixels whatever its size on the page.
`RenderComparison.pictureError` builds what should be there from the old drawing and the
picture alone and compares that with the new drawing. Not pixel by pixel: renderers scale
pictures in different ways, and they put them on whole pixels, up to a pixel from where they
were asked for. And not cell by cell of a grid either, which is how it was first written (see
the regression note in FEATURES.md → Sign): a thin line on the border between two cells is in
one cell for one renderer and in the next cell for another. What is compared are the sums
over *every* square of 16 × 16 pixels, wherever it lies. The result is a share of what the
picture should have added: 0 for exactly right, 1 for "not there", more for "somewhere
else". A drawing may be off by 0.3. If it is further off where it was placed, the best fit
within one pixel of there counts (`pictureErrorNearby`): a thin stroke placed right beside a
printed line is drawn *on* that line by a renderer that moves the picture by a pixel, where
it adds nothing to the page. TESTING.md has what real renderers measure.

*Where* on the drawing the picture should be is less obvious than it sounds. Android's
`PdfRenderer` reports the size of a page in whole points (595 × 841 for A4, which is
595.276 × 841.89), and depending on its version draws the page fitted into that size or
true to size with the fraction left off. Fitted, everything is up to most of a point nearer
the top left corner than the engine's coordinates say – at the scale of this check up to
seven pixels. The renderer offers no way to ask which it does, so
`RenderComparison.placesAsDrawn` gives both places and the picture counts as shown in
either. `RenderComparison.lookForPicture` measures it in *both* every time and takes the
place where it fits best; nothing is remembered from one check to the next. (While this was
being built the first place that was close enough was taken. In the middle of a page the two
are only a pixel or two apart, so a picture passed where it was not, with little room left –
see the regression note in FEATURES.md → Sign.) The engine itself always works with the
page's true size; desktop renderers draw true to size, which the cross-check confirms for
the same pages.

## The signature picture (`app`, package `sign`)

Everything about *signatures* is in the app; the engine only places pictures.

- `PictureReader` reads what the user chose into plain pixels: the right way up, in sRGB,
  at most 1,600 pixels on the longer side. Android 9 and later do all of that in
  `ImageDecoder`; on Android 7 and 8 `BitmapFactory` reads the pixels and `JpegOrientation`
  reads the camera's note about which way is up (the EXIF orientation: a small, bounded
  parser that reads the segments before the picture data and nothing else).
- `SignaturePicture` turns a photo into ink on nothing (see FEATURES.md → Sign for what it
  does and cannot do). It works on arrays of pixels and has no Android in it, so it is
  tested on the JVM against made-up photos whose right answer is known. In short: per colour
  channel the paper is estimated by a grey-scale *closing* (the brightest value nearby, then
  the darkest of those – one pass per row and column with a sliding-window queue, whatever
  the window), after a 3-pixel median against bright specks, with the picture's edges drawn
  out so that a shadow at the edge is not taken for a stroke; the photo is divided by the
  paper; a threshold taken from the photo's own unevenness decides what is ink; opacity is
  how dark a pixel is compared to full ink, and its colour is worked back from that.
  Pixels that cannot be seen get the colour of the ink beside them, because a viewer that
  scales the picture blends colour and opacity separately and would otherwise mix white
  into the edges.
- `SignatureStore` keeps the result as one file in the app's private storage: a short
  header and the pixels, deflated. Written to a new file that then takes the old one's
  place, so the kept signature is whole or the previous one.

`DocumentViewModel` holds the signature and a `SignatureDraft` that "Your signature" shows;
`placeSignature` turns a tap into `PdfSession.placeImage` through the same `edit { }` path
as every other change, so saving, mirroring to the user's file, Undo and errors need
nothing of their own. Smaller and Larger are `undo()` followed by `placeImage` inside one
such block.

## Copies to hand on (`Exporter`)

`PdfSession.exportTo(target, pages)` decides between two ways of making the file:

| Asked for | Document | Result |
|---|---|---|
| all pages | nothing was ever taken out by this app | the working file, byte for byte |
| all pages | something was taken out | written from scratch |
| some pages | not protected | written from scratch |
| some pages | protected (encrypted) | refused |

"Something was taken out" is read from the note the saves leave in the file (see
[Saving](#saving)), so it also covers what was done in earlier sessions.

Writing from scratch means: load the working file a second time, take out of that copy
whatever must not travel, and let PdfBox write it as a new file. Such a full save writes only
the objects that can be reached from the document's root – which is the whole point, and also
the difficulty, because a page can be reached from many places besides the list of pages. So
`Exporter`:

1. takes the pages that are not wanted off the page tree, and looks for pages that are in the
   file but not on the tree (deleted earlier) through everything that can still lead to one;
2. deals with what pointed at them – bookmarks, links, the opening action, form fields
   (`PageRemoval.detach`, the same code as for "Delete this page"), and names for places;
3. leaves out what describes all pages at once and cannot be divided (structure tree,
   article threads) and the private data of the producing program;
4. gives every remaining page its own list of resources and takes pictures off it that the
   page does not draw. A page's content is read for that; when it is not certain what a page
   draws – a pattern, a Type 3 font, an annotation's appearance or a transparency mask that
   draws with the page's list, or a picture named in an unusual way – the list is left as it
   is, because a missing picture damages a page;
5. empties the removed page objects, so that a reference nobody thought of leads to an empty
   object and not to a page;
6. writes the file with a single cross-reference table and a fresh trailer (no note, no
   pointers to earlier revisions; a new identifier for a range of pages).

The result is verified like a saved edit before it is handed out: Android's renderer must
open it with the right page count and draw pages of it exactly like the pages they are in the
document. The working file is not touched by any of this; the copy is taken apart in memory
and thrown away.

A page that was deleted earlier and that nothing refers to any more is not found by step 1
and need not be: it is not reachable, so it is not written. Only the pictures it left on a
list shared with other pages have to be looked for without knowing which they are – step 4
then judges every picture on such a list by whether the page draws it.

## Saving

`IncrementWriter` appends a PDF *incremental update*: the file so far, byte for byte, then
only the objects that changed. **Every edit is one update**, and after writing it the engine
loads the written file and carries on from there. So the engine never holds a document that
differs from a file on disk, and the history of a session is simply a list of file lengths:

```
[ document as opened ][ edit 1 ][ edit 2 ][ edit 3 ]
                      ^         ^         ^         ^
                      lengths the session remembers; Undo cuts back to the previous one
```

The price is that changing the same paragraph five times leaves five versions of it in the
file (until the document is next written out in full). Earlier versions of the app rewrote one
update per session instead; that kept files slightly smaller but had no way back.

Two defects of PdfBox-Android's writer are corrected in this subclass (both found by checking
its output with qpdf): the trailer `/Size` could shrink below the document's object count, and
cross-reference streams lacked the entry for themselves.

A side effect worth knowing: because updates are only ever appended, **everything the document
ever contained is still inside the file** – the text a paragraph had before it was edited, a
page that was deleted. Cutting the file off at an earlier length gives the earlier document
back, and PDF tools that understand revisions can do the same. That is why a file to hand on
is made differently (see [Copies to hand on](#copies-to-hand-on-exporter)).

So that the app can tell later whether a file holds such leftovers, every update carries a
note in its trailer, `/XXLegacySimplePdfs`, a number made of flags: the document was edited by
this app (1), content was removed – replaced text, a removed highlight (2) –, pages were
removed (4). The flags of an update include those of the updates before it. The trailer is
the natural place: it is rewritten with every update anyway, readers ignore keys they do not
know (the `XX` prefix is the one PDF sets aside for private names), and cutting the file back
for an Undo brings back the note that was true before.

`DocumentSource.push` then makes the user's file identical to the engine's. The view model
keeps track of how many leading bytes the two are known to share (`OpenDocument.shared`: the
shortest the engine's file has been since the last successful write):

- if the provider gives a seekable descriptor and the remote file still has the expected
  length, **only what follows the shared bytes** is written and the file is cut to its new
  length. After an edit that is an appended tail; after an undo nothing is written at all, the
  end is just cut off. An interrupted save cannot damage the part of the document that was
  already there;
- otherwise the whole file is rewritten (`wt`, then `rwt`, and plain `w` only when the new
  content is not shorter);
- if the location cannot be written at all (a mail attachment, say) the edit stays in the
  app's copy, a banner says so, and "Save as…" makes a new file the document's home.

## Where a community feature would attach

Deferred, but the seams exist: `PdfSession.findText` and `TextSelection` already describe
"a passage in a document" independent of the UI, and highlights are plain annotations. Shared
highlights or comments would be a new module talking to `DocumentViewModel`; nothing in
`pdfcore` would need to know about accounts or networking. The app currently requests **no
permissions** and never goes online, and that should stay true unless a community feature is
deliberately added. The link to Legacy Live Web in About does not change that: its address
is handed to the device's browser (`MainActivity.openWebPage`), and the app makes no
connection itself.
