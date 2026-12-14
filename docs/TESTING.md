# Testing

There are four layers. Each catches things the others cannot. A fifth check is about the
file that is handed out rather than the code: the APK kept in `releases/`.

| Layer | What it proves | Command | Needs |
|---|---|---|---|
| Engine tests | The PDF engine reads, selects, highlights, edits, moves what is below an edited paragraph, removes and adds pages, places pictures, ticks and clears boxes, undoes, and writes clean copies correctly, on a corpus from many PDF producers | `./gradlew :pdfcore:testDebugUnitTest` | JDK 21 |
| App tests | The app's behaviour (every feature, saving back) with the real engine and real files | `./gradlew :app:testDebugUnitTest` | JDK 21 |
| Cross-check | Files the engine wrote are valid and say the same thing to *other* PDF software | `python3 tools/cross_validate.py` | Python packages below |
| Device tests | The real app on real Android: platform renderer, touch input, the file on disk | `./gradlew :app:connectedDebugAndroidTest` | emulator or phone |
| APK check | The APK in `releases/` is the release of the version in the sources, signed with the release key, unchanged, and what the sources build | `tools/check-release-apk.sh` | Android build-tools |

Everything except the device tests runs on any machine with a JDK, in a few minutes:
377 engine tests and 242 app tests.

```bash
./gradlew :pdfcore:testDebugUnitTest :app:testDebugUnitTest
```

```bash
python3 tools/cross_validate.py
```

## 1. Engine tests (`pdfcore/src/test`)

JVM tests using Robolectric, because PdfBox-Android needs Android classes.

| Class | Tests | Covers |
|---|---|---|
| `ExtractionTest` | 17 | opening; lines and paragraphs for every producer; rotation and page boxes; invisible, clipped and scanned text; encrypted files; pages with form fields, stamps or notes |
| `SelectionTest` | 11 | two-point selection, word snapping, reading order, columns, hyphenation, search |
| `HighlightTest` | 11 | writing, trimming and deleting highlights; foreign highlights; rollback |
| `ParagraphEditTest` | 25 | replacing paragraphs: operators, forms, transforms, rotation, alignment, fitting, fonts, repeated edits, file structures, rollback |
| `ParagraphRoomTest` | 13 | the room a paragraph has where nothing moves for it: it grows as far as the rule, bar or picture under it, the lower side of the panel, frame, cell or balloon around it, the picture or tint behind it, the field of a form or stamp under it, and is set smaller to stay there; a label is broken where the field beside it begins; an underline, a tint behind some words, lines down the page, a note and a link end no room; a picture that begins within the last line leaves none; text that reads up the page; a page that is shown turned; lines broken by hand; the smallest size; the same answers where moving is asked for and refused. After each edit every other word and drawn thing of the page is where it was |
| `FlowPlannerTest` | 67 | what moves when a paragraph gets longer or shorter, on pages made of boxes (no PDF involved): rows and columns, tables, frames that grow, pictures, what stays, deleted paragraphs, full columns, refusals; a paragraph on a picture or in a balloon, something that begins within its last line, a tint behind some of its words; what no longer fits and leaves the page – where the page is cut, what is drawn as one, tables and columns at its foot, a paragraph that goes on itself, a page that takes lines in; the foot of the page – white space that is used up before anything leaves, what stands in the margin, a label and what stands under it (a box, lines to write on, a signature, the rule under a row) |
| `FlowSurveyTest` | 7 | what a page is seen to be beside its neighbours: running heads and page numbers, a long paragraph that only looks like one, how far down text goes, text up the margin; what stands by itself in the margin at the foot, and what there belongs to a label instead |
| `GraphicsTest` | 10 | what a page draws besides text – lines, shapes, pictures, forms, shadings – read where it is drawn, on plain and turned pages; what is clipped away; pages that cannot be taken apart; the straight sides of a shape, as far as they can be seen (a panel, a frame, a grid drawn as one shape, an oval, open shapes that are filled, clipped lines, a shape of 6,400 lines) |
| `ParagraphFlowTest` | 12 | editing a paragraph of a report with running heads and feet, within its page: what is below goes down or comes up, links and highlights go along, edits follow each other and are undone, moved text is found, selected, highlighted and edited again; furniture, the switch; a failed move falls back to an edit in place |
| `FlowLayoutsTest` | 25 | the same on an invoice (rows, cells, a panel, an address, a highlight across rows, a tick in a box), in two columns, beside a picture, in rows of labels, on pages with forms drawn twice, pictures in the content and shadings, on a turned page, on a page that cannot be taken apart, and in older fixtures (two columns, a form drawn on two pages, the fields of a fillable form) |
| `FlowOverflowTest` | 18 | what the app's check of a save is told (what moved where, from which page; pages that are new; what Undo changed back and took away); what no longer fits on its page: on to the head of the page that carries on, which makes room; on to a page that is added – at the end of the document, between two pages, for a paragraph the page end parts, for the paragraph's own last lines, with a picture and a rule; text of more than a page and the limit of twenty; highlights and a link that go on, one highlight parted between two pages; a signature that goes down with the text and on; edits one after another, undo of each, nothing brought back; a saved copy; the added page's size, its place among the pages, page labels, bookmarks and links; a save that is turned down |
| `FlowFootTest` | 8 | the foot of a page, on real pages: white space above a line to sign on is used up before that line leaves the page, and a signature put low on a page stays while there is white above it; initials, a rule and a stripe in the margin stay, a signature on its rule goes with it; lines to write on, a signature under the closing of a letter and the rule under the last row of a table go on with the short line they stand under, and come up with it; undo of each |
| `FlowBookTest` | 7 | the same through a book of 25 pages: from page to page until a page has room, the margins of left and right pages, the end of a chapter, pages that are not written on (another size, a plate, a chapter opening, columns), through nine pages to the end of the book, the limit of eight pages, light text on a picture, columns at the foot of a full page |
| `WordMarksTest` | 15 | what is marked on an edited paragraph stays on its words: highlights, underlines, strike-outs, squiggly lines and links that go along the line, to another line (one box becoming two, two becoming one) and to another page (parted where the page ends); words put in between, beside and in the stead of marked words; words taken out and marks that go with them, with their note window and replies; punctuation put beside a marked word; marks that end inside a word; words parted by a hyphen at the end of a line; centred, right-aligned and justified text; turned and cropped pages; type made smaller; marks made by other programs; a box over other text; how the other kinds are drawn afterwards; undo. Each test asks which words lie under each box after the edit |
| `FlowSweepTest` | 1 | every test document: paragraphs made longer, shorter, empty and much longer than their page has room for, about 910 edits, each checked against everything else on its page and undone; writes `build/flow-sweep.txt` and `build/flow-sweep-edits.txt` |
| `UndoTest` | 6 | every edit taken back to exactly the earlier bytes; editing on after an undo; stale handles; failed edits; edits of earlier sessions; file structures |
| `PageOperationsTest` | 10 | deleting pages anywhere in the page tree; bookmarks, links, form fields and page numbering that referred to them; refusals and rollback; file structures; a large document |
| `PageInsertTest` | 18 | adding the pages of another PDF: where they go, every kind of file on both sides, a long document, a document added to itself, a page listed twice, a place that sets rotation or crop for its pages; what comes along (links, form fields, layers) and what stays behind (bookmarks, attachments, structure, signatures); refusals and rollback |
| `ExportTest` | 17 | files to hand on: byte-for-byte while nothing was taken out; written from scratch after each kind of removal, in this session or an earlier one, with nothing of what was removed left anywhere; ranges of pages as documents of their own; pictures on lists that pages share; protected documents; verification; the document afterwards |
| `ImagePlacementTest` | 19 | putting a picture on a page: where it lands and in which proportions, upright on turned and cropped pages, on pages that leave a transform, a clip, a text object or a layer open, on pages without content; pages that are refused; the picture stored once; colour and opacity kept exactly; what lies on top of a spot; undo; every kind of document; a large picture of fine lines drawn much smaller, in each of the app's eight sizes (what a real signature is); editing text on a signed page; handing a signed document on |
| `BoxTest` | 34 | boxes to tick. Drawn boxes: a tick where it was asked for – upright on every quarter turn, cropped or not, on a scan, in the far corner of an A4 page, on pages that leave something open – and nothing else changed; the app's own tick found again and taken off, and nothing that only resembles one; a mark that came with the document covered with a patch of the inside's size, colour and rounding, written so that no renderer takes it for a rectangle; pages that cannot be added to; undo to the byte; protected documents. Form fields: every state of tick boxes and option groups, groups that must keep one chosen, boxes shown in several places, locked and hidden boxes, boxes without pictures of their states, a second (XFA) description, boxes found before the pages changed places |
| `PageFramesTest` | 4 | how each page is turned and cut for display, as told to a renderer that has to be told (Android 7): plain pages, every quarter turn, crop boxes, boxes that do not begin at the origin; what cannot be read is not made up |
| `TextLayoutTest` | 6 | word wrapping and text clean-up (plain JUnit) |
| `GeometryTest` | 11 | page transforms, text frames, highlight trimming geometry (plain JUnit) |
| `FontBookTest` | 4 | which bundled font replaces which document font; character coverage |
| `LayoutDumpTest` | 1 | not an assertion: writes `build/test-artifacts/dumps/*.txt`, a readable dump of how each fixture is segmented |

### The fixture corpus

`pdfcore/src/test/resources/fixtures/` holds small PDFs from independent producers, because
each has its own habits:

| Fixture | Producer | Why it is there |
|---|---|---|
| `basic`, `justified`, `columns`, `form_shared`, `big` | reportlab | plain text; justification by word spacing; two columns; nested and shared form XObjects, clipped text; 300 pages |
| `operators`, `rotated`, `scan`, `tight` | hand-written | every text operator, leftover transforms, split streams; all rotations, crop/media box offsets; scans with and without OCR layer; tables and centred blocks |
| `hyphen` | hand-written | a paragraph whose words are parted at the ends of lines ("reno-" / "vation", "con-" / "gratulated") – the hyphen is on the page and not in the word – and one line that ends with a hyphen which belongs to its word ("Anglo-" / "Saxon") |
| `a4_turned` | hand-written | pages whose size is not a whole number of points – A4 is 595.276 × 841.89 – upright, turned each way, cropped, and with a media box that starts elsewhere. Android's renderer counts in whole points and, depending on its version, draws such pages a fraction of a percent smaller than they are; whatever is checked against its drawing by coordinates has to allow for that |
| `lo_letter` | LibreOffice | embedded subset TrueType, kerned `TJ` arrays, lists, tables |
| `chrome_article` | Chromium (Skia) | flipped, scaled top-level transform; composite fonts |
| `cairo` | Cairo | cross-reference streams, object streams |
| `fpdf_unicode` | fpdf2 | Identity-H TrueType with accents, Cyrillic, Greek |
| `matplotlib_type3` | matplotlib | Type 3 fonts |
| `xref_stream`, `linearized`, `incremental`, `encrypted_owner`, `encrypted_user`, `encrypted_cert`, `annotated`, `form_stamp` | qpdf / by hand | file-structure variants; encryption by password and by certificate; highlights "from another app"; a filled-in form field, a stamp and a note |
| `page_tree`, `form_pages` | hand-written | for page operations. `page_tree`: six pages in a nested page list, with inherited and individual sizes, a rotated page, page numbering in two styles, bookmarks of every kind (nested, folded, by name, through an action, to a web address), links between pages and an "open at page 3" setting. `form_pages`: a form whose fields sit on one page, on two pages and in a group |
| `extras` | hand-written | three pages that the document refers to from **every place a PDF can refer to a page from**: bookmarks, named places (both ways of storing them), links by name and through actions, a structure tree with picture descriptions, an article thread, an attachment, a form field with a typed value and an XFA description, private data of the producing program, page labels, the opening action. Every piece carries a word that occurs nowhere else (`amber`, `birchalt`, `walnut` …), so a test can ask "is anything of page 1 left?" by looking for words |
| `pool` | hand-written | three pages that all name one shared list of resources holding every picture of the document, and that nothing but the page list refers to – the way many invoice and report programs write files. After a page is deleted nothing in the document shows that it was there, and its picture is still on every other page's list |
| `layers` | hand-written | content on a layer that is switched off and on one that is switched on, with a "print only" rule; says its PDF version in the catalog only |
| `signed` | hand-written | a signature field holding something built like a digital signature (it would not verify): must be left exactly alone in a copy, left out when its pages are added elsewhere |
| `boxes` | hand-written | boxes to tick that are only drawn. Page 1 (A4): a box of four lines, one of four thin bars, one ticked and one crossed by the sender, one that is a character of a symbol font, one with rounded corners, a faint one, a white one on a tinted band, the cells of a table, a box in the far corner of the page – and next to them what is *not* a box: letters and circles, a solid block, a field for a line of text, a large frame, a tiny square. Page 2 is displayed turned and has an empty and a ticked box. Page 3 is a scan (a picture, grey paper, grain) with three boxes, one ticked on paper |
| `flow` | hand-written | a report of four pages as a word processor would print it: a running head with a rule and "Page N of 4" at the foot of every page, paragraphs of 11 on 14 points, a picture with a caption, a heading with a rule, bullets, a link on a word, a first and a last page that are full to the last line and a second that is half empty |
| `flow_table` | hand-written | four pages that are not one column of text: an invoice (a table with rules and lines down it, cells of one and two lines, totals, a tinted panel with text, a box to tick, a line to sign on, a footer), an article in two columns with a rule and a note under both, text beside a picture, and rows of labels with text beside them |
| `flow_odd` | hand-written | pages written in unusual ways: a form drawn twice, a picture written into the content, a shading, text running up the margin; a page displayed turned; a page that draws through a clipping path in the shape of letters which is never closed |
| `flow_book` | hand-written | a book of 25 pages for text that goes from page to page: left and right pages with the wider margin inside, three chapters whose last pages end early and whose first pages begin lower, a table on a page that lies on its side, a plate (a picture as large as the page, with a caption in white), a page in two columns, and eleven pages that are full to the last line. Every paragraph begins with a word of its own (`R01` … `R93`) |
| `flow_foot` | hand-written | three pages with something at the foot: a full page with a small picture (initials) and a short rule in the margin below the text, on that page only; the page it carries on to, whose last line is a line to sign on – a label, a rule and a picture that hangs below the rule; a letter that begins lower, ends half way down and has "Signed" and "Date" with their rules on the last line of the page |
| `flow_form` | hand-written | four pages that end with something drawn right under a short line of text: a form that is full to its last line, the label "Notes:", with three lines to write on below it in the margin and a coloured stripe across the foot; a page that begins lower and ends with "Remarks:" and three lines to write on that reach as far down as a page goes; a letter that ends with "Yours faithfully," and room for a signature; a table without lines down it whose last row stands on the last line of the page, with its rule in the margin |
| `room` | hand-written | five pages for the room a paragraph has where nothing moves for it. Paragraphs of two lines, each beginning with a word of its own, with something under, around or behind them. Page 1: a rule, a picture, a bar (a thin filled rectangle), the paragraph's own underline, a tint behind some words. Page 2: a tinted panel, a frame, a table whose grid is one shape (a cell beside a taller one, a second row), an oval, two lines down the page. Page 3, what lies on a page: a field of a form, a stamp, the icon of a note, a label with a field beside it, a link, a heading on a tint. Page 4: a paragraph that reads up the page beside a rule, a paragraph on a picture, a picture that begins within the last line of a paragraph. Page 5 (compressed): shapes for reading the sides of paths – open shapes that are filled and stroked, lines cut by a clip, a shape of 6,400 lines |
| `form_boxes`, `form_xfa` | hand-written | a fillable form of two pages: tick boxes off and on, a group of options one of which must stay chosen and one that can be left empty, a box the form locks, a box without pictures of its states, a box shown on both pages, and – to be left alone – a button to press and a field with a name typed into it. `form_xfa` is the same form with a second description of itself in XFA |

Regenerate with `python3 tools/make_fixtures.py` (needs reportlab, pikepdf, fpdf2, matplotlib,
LibreOffice, Chromium via Playwright, and poppler-utils; missing producers are skipped). The
fixtures are committed, so tests do not need any of that. Regenerating everything changes
every fixture (dates, identifiers); to rebuild only some, call their functions, for example
`cd tools && python3 -c "import make_fixtures as m; m.make_page_tree(); m.make_form_pages()"`.

## 2. App tests (`app/src/test`)

| Class | Tests | Covers |
|---|---|---|
| `DocumentViewModelTest` | 50 | opening, working copies (what an earlier run left behind; a document's own while another screen of the app opens one), pages that are tapped before they have been measured, a renderer that counts pages in other units than the engine, the select gesture, copy/highlight/remove, paragraph editing (and a highlight that stays on its words through it, goes with them and comes back with Undo; a long edit that goes on to a new page, and stays in its room where the renderer counts other pages than the engine), undo, deleting pages, adding a PDF, save copy and share (whole, some pages, after something was taken out), "Save as…", read-only sources, error messages, the notice for content that cannot be shown, a choice that arrives while the document is still being re-opened |
| `PageRangeTest` | 3 | what counts as "pages X to Y" (digits of any script, order, limits) and how copies are named (plain JUnit) |
| `DocumentSourceTest` | 9 | writing only the tail vs the whole file, cutting the end off for an undo, read-only detection, recent documents |
| `SigningTest` | 16 | Sign from the first use to removing the signature: choosing a picture, errors, the tap, the user's file, sizes and placing again, warnings for what lies on top, refusals, read-only and protected documents, keeping the signature between sessions |
| `SignaturePictureTest` | 9 | taking the paper out of a photo of a signature: made-up photos with uneven and tinted light, a shadow and grain, compared with the known ink pixel by pixel; see-through pictures; pictures without a signature; size (plain JUnit) |
| `SignatureStoreTest` | 5 | the signature kept on the device: exact, replaced, removed, a damaged file, a full device (plain JUnit) |
| `JpegOrientationTest` | 4 | reading which way up a camera says its photo is, in both byte orders and from every kind of stream; damaged and random files do no harm (plain JUnit) |
| `PdfPagesViewTest` | 32 | page layout, scrolling, pinch zoom (limits, focus, not a tap), render requests, pictures made for a page before its size was known, tap and double-tap reporting (also while signing), how far a finger reaches on the page at each zoom, which page counts as the current one, pages being removed or added – also behind the page being edited, where the place and the pictures in front of the new page are kept –, keeping the reader's place when the phone is turned; what stands in for the tick boxes of a form and the frame around a box on offer, as drawn; a box on offer kept in view above the strip that offers it; every page in view rendered again when all may have changed |
| `BoxFinderTest` | 31 | finding a box to tick in the picture of a page (plain JUnit): on PDFium's pictures of `boxes.pdf` and on made-up ones – boxes of lines, bars and symbol characters, rounded, faint, on tinted ground, cells, on scans, askew, from 5 to 40 points, with lines from a quarter of a point to two points, at every place on the pixels; marked or not; what is not a box; which of several boxes a tap means and how far it reaches; the colour of the paper; the rounding of corners |
| `BoxesTest` | 31 | ticking and clearing from the tap to the user's file: the offer for each kind of box, Tick, Clear and Choose and what each writes, Undo, the offer going away for each reason, taps while something is being saved or before a page is measured, both ways a renderer may lay out a page, warnings and refusals, read-only and protected documents, pages that cannot be added to; the boxes of a form switched in the form, drawn by the app where the renderer leaves them out and by the renderer where it does not |
| `PageFitTest` | 7 | whether the device's renderer draws a page that is not whole points fitted into them or true to size: the two as arithmetic, reading the picture of the small page the app renders to find out (also blank, wrong and ambiguous pictures), and that page itself |
| `RenderComparisonTest` | 20 | the before/after picture comparison used to verify edits; what was moved, compared with the page it came from drawn shifted (where to look, by how much to shift, what counts as a difference); and the check that a placed picture shows: recognised however a renderer scales it and wherever it falls on the pixels – also a signature of thin pen lines, in sixty sizes half a pixel apart, beside a printed line, and in the corner of an A4 page whichever way a renderer lays that page out; measured where it fits best when it would pass in two places; not recognised when missing, misplaced, mirrored, upside down, resized or partly covered (plain JUnit) |
| `TurnedPagesTest` | 5 | what a renderer is told that forgets how a page is turned (Android 7): the defect as arithmetic, and told, every point of every turned or cut fixture page is where it is displayed; the small PDF the app renders to find out whether a device needs it |
| `AnnotationProbeTest` | 3 | the small PDF the app renders to find out which annotations the device's renderer draws |
| `OpenSourceNoticesTest` | 6 | the licences screen names everything the app contains; a new library cannot be added without its licence (plain JUnit) |
| `ParagraphMovingTest` | 7 | feature 13 through the app, with the real engine: the message for what moved (down, up, on to the next page, on to a page added at the end and between two pages) and its Undo; the pages drawn again; the reader's place and the pictures that stay up; Undo of each, to the byte; the reason given where nothing could move; a paragraph that keeps its length |
| `AboutTest` | 4 | About on the real screen: its last line and the link in it, the address a tap hands to the browser, what the dialog says on a device without one, the way to the licences |

The view model tests use the **real engine and real files**; only the pixel renderer is
replaced by `FakeRasterizer`, since Android's `PdfRenderer` does not exist on the JVM. After
each edit the tests open the *user's* file with a fresh engine instance and check its content –
they do not trust the app's own state.

**Where the app has to see the page** – it finds boxes to tick by looking at the picture of
a page, and it keeps a tick only if the renderer shows it – a blank stand-in will not do.
`BoxesTest` gives the app a renderer that shows something (`PagePainter`):

- the pages of `boxes.pdf` as **PDFium drew them**, stored as pictures in
  `app/src/test/resources/pictures/` (`tools/render_boxes.py` makes them, six pixels to the
  point, from the parts of the pages that have boxes; run it again after changing the
  fixture);
- on top of that, **whatever the app has added to the page since** – read from the user's
  file by `DrawnShapes`, a small reader of page content written for the tests that shares
  no code with the engine – so that the app is shown its own tick, or its own patch, where
  the file really has it;
- where a test says so, the tick boxes of a form as a renderer that draws form fields shows
  them, and boxes drawn on otherwise empty pages of other fixtures.

It lays a page out in either of the two ways Android's renderers do (fitted into whole
points, or true to size), so both are tested on the JVM.

Tests that look at what the *view* draws (the frame around a box on offer, what stands in
for a form's boxes) run with Robolectric's native graphics (`@GraphicsMode(NATIVE)`), which
really draws; the default mode records calls and leaves every pixel as it was.

## 3. Cross-check (`tools/cross_validate.py`)

The engine tests copy every PDF they write to `pdfcore/build/test-artifacts/` with a small
JSON file stating what must be true of it. The script then checks each file with four
implementations that share no code with the engine:

- **qpdf** opens it *without recovery* and reports no structural problems, and can tokenise
  every page's content;
- the **original file is a byte-for-byte prefix** (the save really was incremental) – or,
  after an undo, the file *is* the earlier file;
- **PDFium, MuPDF and Poppler** agree on the page count, find the new text and no longer find
  the old;
- **PDFium** reports each highlight at the expected place – computed with PDFium's own
  page-to-device mapping, which independently verifies rotation and crop-box handling – and
  when the page is rendered the box is tinted while the text in it is still dark;
- a mark that must lie on certain words after the paragraph under it was edited (`marked`:
  the kind of mark, its box, the words): **PDFium** has an annotation of that kind with a
  box at that place, **MuPDF** one whose rectangle holds it, and the characters each of the
  two reads *inside the box* – those whose middle is in it, placed with the program's own
  mapping of the page, so turned and cropped pages are checked apart from the engine's
  geometry – spell exactly those words: no letter of a neighbouring word and none missing.
  Drawn with and without annotations by both, the box is tinted (a highlight) or has a line
  along it (an underline, a strike-out, a squiggly line);
- rendered by **PDFium**, an edited page is pixel-identical to the original everywhere outside
  the edited paragraph, and pages that were not edited are identical altogether. (Six
  points are allowed around each part that a test says may differ. Where the point of a
  test is that a paragraph stops short of something – `ParagraphRoomTest` – the part it
  names ends six and a half points before that thing, so that the thing itself is compared);
- where an edit **moved what is below the paragraph**, **PDFium, MuPDF and Poppler** each draw
  the moved part at its new place pixel for pixel as they drew it at the old place in the
  document before the edit (`moved_areas`; the pages are drawn two pixels to the point, so
  the distance has to be a whole number of pixels – the tests that hand a move over use
  line spacings that are);
- where what no longer fitted **went on to another page**, the same three each draw it there
  pixel for pixel as they drew it on the page it came from (`carried_areas`: the part, the
  page it went to and how far across and down); a page that was **added** is empty paper
  outside what went on to it (`new_pages`); and words that left a page or came to one are
  counted on both pages, before and after, in the text each of the three reads
  (`text_gone`, `text_come`) – so text is neither lost between two pages nor there twice;
- after a page was deleted, every remaining page is drawn by **PDFium** pixel for pixel like
  the page it was before, and has the size it had (PDFium and MuPDF);
- after pages were added, every earlier page is drawn pixel for pixel as before and **every
  added page pixel for pixel like the page of the file it came from**;
- a file written from scratch is **one revision** (one cross-reference table, no note of this
  app, no leftover trailer entries), its pages are drawn pixel for pixel like the pages they
  are in the document, and **what was left out is nowhere in it**: the words that belong to
  removed pages or replaced text are looked for in the raw bytes, in every data stream after
  unpacking (found by scanning the file, so also streams nothing refers to), in every object
  qpdf and MuPDF can list, as plain text and as UTF-16, and in the text PDFium, MuPDF and
  Poppler show for each page;
- after a picture was placed, **PDFium, MuPDF and Poppler** each draw the page, inside the
  picture's box, like the page as it was with the picture laid over it, and outside the box
  pixel for pixel as before. "As it was" is the file just before that picture: every edit is
  one addition to the file, so the script cuts the file back to each earlier state and
  compares state with state, as the app does when it checks an edit. The comparison is the
  one the app's save check uses, written a second time in Python (`check_picture`,
  `lay_over`, `shows_picture`, `picture_off`), on a drawing of the same size; what the
  renderers measure is printed at the end of a run and listed below;
- a **tick** and a **patch** over a box are placed pictures like any other and are checked
  in the same way by all three renderers, on every kind of page (turned, cropped, scans);
- after a tick box or an option of a **form** was changed, the value of each field is what
  the test expects as **pikepdf** reads it from the file and as **MuPDF** presents it;
- beside every **patch**, the three renderers leave the lines of the box standing – measured,
  see "What renderers make of a patch" below;
- **layers** – their names and whether they are shown – as MuPDF presents them and as qpdf
  reads them from the file, **attachments** (MuPDF and pikepdf) and whether the file is
  **tagged**;
- **page numbering** (MuPDF and PDFium), **bookmarks** with their nesting and targets (MuPDF
  and PDFium, which resolve them independently), **links** (MuPDF) and **form fields**
  (pikepdf and MuPDF) are what the test expects – nothing still points at a deleted page;
- the app's renderer self-test document (written by `AnnotationProbeTest`) is valid and each
  of its squares appears exactly when a renderer draws that type of annotation;
- the app's turned-page self-test document (written by `TurnedPagesTest`) is valid, and
  **PDFium, MuPDF and Poppler** draw its page 20 × 40 points with the black square in the top
  left corner and nothing anywhere else – which is what the app takes for the answer of a
  renderer that needs no telling how a page is turned.

```bash
pip install pypdfium2 pymupdf pikepdf numpy pillow
```

```bash
python3 tools/cross_validate.py --render /tmp/renders
```

`--render` additionally writes a PNG of each page for looking at. `--pictures` prints, for
every placed picture and every renderer, how far the drawing was from the expected one, and
for every covered box how much of each of its four lines is left.

### What renderers make of a placed picture

The app keeps a signature only if the phone's renderer shows it (FEATURES.md → Sign): the
drawing may be off by at most 30 % of what the picture adds to the page. Where honest and
dishonest drawings fall on that scale is measured on every run, not assumed.

**Honest pictures, three desktop renderers** (the cross-check; `--pictures` lists each one):
163 pictures placed by the engine tests – broad strokes, photos, see-through pictures, thin
pen lines in all eight sizes, on turned and cropped pages, on A4 pages and in their far
corner, over print and along the lines of ruled paper.

| Renderer | Half are within | Nine in ten within | Furthest off |
|---|---|---|---|
| PDFium | 4.2 % | 5.9 % | 11.2 % |
| MuPDF | 4.0 % | 5.5 % | 7.9 % |
| Poppler | 10.1 % | 12.1 % | 13.5 % |

None needed the pixel's benefit (looking one pixel around the place).

From version 1.2 the same check also covers 40 **ticks and patches** in boxes (a tick or a
patch is small and simple: half of them are within 0.1 to 0.2 % in every renderer, nine in
ten within 0.6 % in PDFium, 0.9 % in MuPDF and 1.6 % in Poppler). The furthest off is the
patch with rounded corners – 7.2 % in PDFium, 10.8 % in MuPDF, 20.0 % in Poppler, which
draws the edge of a curve harder than the others – so the summary line of a run now ends
"furthest off … MuPDF 10.8%, PDFium 11.2%, Poppler 20.0%" for 203 pictures.

**Honest pictures, Android's renderer** (`theSaveVerifierSeesAPlacedPictureAndRefusesOneThatDoesNotShowAsItShould`,
which writes its figures to `measurements.txt`): 200 placements on nine documents; the
furthest off in each group.

| Emulator | Broad signature, photo | Thin pen | Thin pen along printed lines | Needed the pixel's benefit | A page that is not whole points is drawn |
|---|---|---|---|---|---|
| Android 7.0 (API 24) | 5.6 % | 7.4 % | 6.8 % | none of 200 | true to size |
| Android 14 (API 34) | 6.1 % | 9.8 % | 6.8 % | none of 200 | fitted into whole points |
| Android 16 (API 36) | 6.2 % | 10.8 % | 6.9 % | none of 200 | fitted into whole points |

(Releases 1.1.0 and 1.2.0 measured the same, in the runs listed under "Where the suite has been run".) The last column is
why the check looks in two places (FEATURES.md → Sign, "Where the phone draws the page"):
Android 7 lays out an A4 page differently from the other two, by up to seven pixels of this
check.

**Dishonest ones.** The same device test pairs a file with a claim that is not true of it,
and `RenderComparisonTest` makes drawings that are wrong in smaller ways – a thin-pen
signature moved by a thirtieth of its width or a tenth of its height, a fifth larger or
smaller, somebody else's signature, a third of it hidden – and requires each to measure
more than 37 %.

| What the check is told about the file | Android 7.0 | Android 14 | Android 16 |
|---|---|---|---|
| the picture, where it is (the honest case, for comparison) | 1.0 % | 1.0 % | 1.0 % |
| the picture, somewhere it is not | 100 % | 100 % | 100 % |
| the same picture mirrored | 190 % | 190 % | 190 % |
| the same picture upside down | 190 % | 190 % | 190 % |
| another picture | 88 % | 88 % | 88 % |
| a picture, where none was placed | 100 % | 100 % | 100 % |
| the picture, when half of it is hidden under something | 47 % | 47 % | 47 % |

One more line of the same test differs by design. A signature placed under a filled-in form
field is kept where the device does not draw the field (Android 7 and 14: placed, measured
1.9 % on both, with a warning that other apps may show the field on top) and refused where
it does (Android 16: 100 %, "would not show").

So honest drawings stay under half of the limit, and what is plainly wrong is far above
it. In between, the scale means what it says – the share of the picture that is missing or
misplaced – and the limit is not a fine instrument: a signature with a third of it hidden
is refused, one with a fifth hidden is not. What the check is for are the cases that
happen: a signature that a phone draws something over, or does not draw at all.

### What renderers make of a patch

When a box has a mark in it that came with the document, the app covers the inside of the
box with a patch in the colour of the paper (FEATURES.md → Tick boxes). The patch ends where
the lines of the box begin, and what happens to a line there is up to the renderer. The
first on-device run showed that it matters: the bottom line of a box had lost 39 % of its
ink. So it is measured on every run.

**How.** For each covered box a test publishes (26 of them: `outlines` in the JSON beside
the file; 24 come from `BoxTest.aPatchLeavesTheLinesOfTheBoxAlone` – lines of 1, 0.8, 0.5
and 0.35 points, six boxes each, every one a little further along the pixels and crossed
from corner to corner so that the patch has something to cover right up to the lines) the
script draws the page before and after the patch with PDFium, MuPDF and Poppler, at 1.764
pixels to the point – an A4 page across a phone's screen – and at 3. For each of the four
sides it adds up the ink in a band along the line (the line without its ends, a pixel
outside it, 0.15 points inside it) before and after. A side must keep **75 %**. Lines
thinner than 0.85 pixels at the size drawn are measured and reported but not judged: a
renderer has to decide which pixel such a line goes on, and Poppler decides differently
from the others (below).

**What is asked, and what the three renderers leave** (the least any side keeps; in
brackets the average over all sides):

| | MuPDF | PDFium | Poppler |
|---|---|---|---|
| the patches as the app writes them, lines of 0.85 pixels or more | 82 % (97 %) | 83 % (98 %) | 82 % (99 %) |
| the same patches rewritten as plain rectangles (the control) | 82 % (98 %) | **58 %** (96 %) | 100 % (100 %) |
| lines finer than a pixel (not judged) | 82 % (91 %) | 82 % (90 %) | **35 %** (90 %) |

By width of line, at the size of a phone's screen (least kept / average):

| Line | MuPDF | PDFium | Poppler |
|---|---|---|---|
| 1 pt | 94 % / 98 % | 94 % / 97 % | 94 % / 99 % |
| 0.8 pt | 82 % / 95 % | 83 % / 95 % | 82 % / 96 % |
| 0.5 pt | 88 % / 95 % | 88 % / 95 % | 88 % / 98 % |
| 0.35 pt | 82 % / 91 % | 82 % / 90 % | 35 % / 90 % |

(The 0.8-point row includes the two boxes of the other tests, one of them with rounded
corners; its least figures are theirs. The six of this test keep 92 % or more.) At 3 pixels
to the point every side of every box keeps 88 % or more in all three.

**The control is the point of the second row.** The script rewrites every straight-sided
patch as four corners (`patches_as_rectangles`) and measures again. PDFium – Android's
renderer and Chrome's – draws a filled shape of four straight sides on whole pixels, up to
a pixel larger than it is, and takes the inner edge of a line with it; given a point in the
middle of each side it draws the same shape where it is, with a soft edge. That is why the
app writes eight points. If a later PDFium treated the eight-point shape as a rectangle
too, the first row would fall to the second and the run would fail.

**That has happened (14 December 2026).** With the PDFium that `pip install pypdfium2` brings
now – pypdfium2 5.15.2, PDFium 159.0.8149.0 – the first row has fallen to the second: PDFium
keeps 58 % (on average 96 %) of a line beside the patch as the app writes it, the same as for
a plain rectangle. Twelve sides fail – lines of 0.8 and 0.5 points, at the size of a phone's
screen, between 58 and 73 % – and the run fails on them; everything else in the cross-check
passes (356 files). CI failed on this on 10 December, at the merge of version 1.2.0. Which
PDFium the figures in the tables came from was not recorded, so it is not known from which
version on it draws the shape this way. What it means: in a PDFium this new – Chrome's today,
Android's own renderer whenever the phone's system takes it up – clearing a mark that came
with the document can take the inner edge of the box's line with it, up to about two fifths of
a thin line's ink on a phone-sized page. MuPDF and Poppler are unchanged. The app has not been
changed for it: how to write the patch so that this PDFium leaves the lines alone (further
from them, or another shape) is still to be decided, and the device test on Android's own
renderer passed on Android 7.0, 14 and 16 (below).

**How far from the line.** The other thing that was measured is the distance between patch
and line – what the least-kept side keeps at 1.764 pixels to the point, with the patch
written as eight points:

| Clear of the line by | 1 pt line | 0.8 pt | 0.5 pt | 0.35 pt |
|---|---|---|---|---|
| 0.1 pt (MuPDF / PDFium / Poppler) | 90 / 90 / 82 % | 87 / 88 / 82 % | 80 / 80 / 65 % | 72 / 75 / 35 % |
| **0.2 pt** | 93 / 94 / 94 % | 92 / 93 / 94 % | 88 / 88 / 87 % | 82 / 82 / 35 % |
| 0.3 pt | 96 / 97 / 100 % | 96 / 96 / 100 % | 94 / 93 / 87 % | 89 / 89 / 65 % |

The app uses 0.2 points: a tenth where the finder reports the inside of a box
(`BoxFinder.INSET`) and a tenth where the patch is made (`DocumentViewModel.PATCH_CLEAR`).
More would leave more of a mark showing beside the lines; of a cross that reaches into the
corners, two tenths of a point – 0.07 mm – stay uncovered as it is. (These figures are from
boxes placed as in the test; the first table is what a run prints today.)

**Poppler and hairlines.** A line of 0.35 points is 0.6 pixels wide on a phone-sized
drawing. Poppler puts such a line on whole pixels, moving it by up to half a pixel, and
where that takes it into the place of the patch most of it is gone – 35 % kept at worst,
whatever the distance and however the patch is written. One size up (3 pixels to the point)
Poppler keeps 100 %. Poppler is what desktop Linux viewers use; it is not what a phone
uses. It is reported so that it is known, and not judged because no way of writing the
patch changes it.

**On the device.** `aBoxOnThePageIsTickedWithATapAndClearedAgain` does the same with
Android's own renderer and the screen: it takes a screenshot before and after the sender's
tick is covered, adds up the ink along each line of the box, and requires every side to
keep more than three quarters (and not to gain any). It writes what it measures to
`measurements.txt`:

| Emulator | Patch clear of the lines by (left, top, right, bottom) | Ink kept (top, bottom, left, right) |
|---|---|---|
| Android 7.0 (API 24) | 0.19, 0.21, 0.19, 0.20 pt | 96 %, 100 %, 97 %, 100 % |
| Android 14 (API 34) | 0.19, 0.21, 0.21, 0.19 pt | 100 %, 94 %, 92 %, 100 % |
| Android 16 (API 36) | 0.19, 0.21, 0.21, 0.19 pt | 100 %, 94 %, 92 %, 100 % |

(Release 1.2.0; a development build measured 95 % for the bottom line on Android 16, the
rest the same.) Before the change the same box kept 61 % of its bottom line on
the Android 14 emulator. Android 7.0 draws the page a fraction of a pixel differently from
the other two – true to size, where they fit a page that does not measure whole points into
whole points – and so it is other sides that lose a little there.

This layer has found real defects that the engine's own tests could not see: a trailer `/Size`
that shrank (PDFium then ignores objects), a cross-reference stream without its own entry,
"selectable" text that no viewer displays because its form's bounding box clips it, and – when
deleting pages was added – bookmarks to a deleted page that MuPDF sent to page 1 instead.

It can also be wrong itself. When clean copies were added it reported two problems that were
mistakes in the script, not in the files: MuPDF's short table of contents gives page 0 for
bookmarks that lead to a named place, and its list of layers reports every layer as shown
unless asked the right way. Both are noted in the script where they were corrected. And
because "the word is nowhere" is only worth something if the search would find it, the same
search is run on the working files, where the removed words must still be found.

### "Is it really gone?" in the engine tests

`PdfTestBase.assertAbsent` and `assertPresent` answer with the same strictness without
needing Python: the raw bytes of the file; every data stream in it, found by scanning for the
`stream` keyword and unpacked (Flate, ASCII85, and one inside the other) whether or not any
object still refers to it; and every object and string the PDF library can reach, as text
and as bytes. This was written after a test kept failing for a reason that turned out to be
the helper: the library only reads what the document still refers to, so it could not see a
deleted page at all – it would have reported "gone" for a page that was plainly in the file.

## 4. Device tests (`app/src/androidTest`)

`ViewerDeviceTest` (45 tests) launches the real activity through an "Open with" intent, sends
real touch events and checks pixels on screen, the clipboard and the file on disk. Screenshots
of the key moments are written to the app's `files/device-test-screens/`.

```bash
./gradlew :app:connectedDebugAndroidTest
```

The same suite against the release build – the APK that is actually handed out:

```bash
./gradlew -PtestRelease :app:connectedReleaseAndroidTest
```

To look at the screenshots of a debug run:

```bash
adb exec-out run-as io.github.legacylive88.simplepdfs.debug tar c files/device-test-screens | tar x
```

Notes:
- The tests enable UI drawing themselves, so they also work on slimmed-down "ATD" emulator
  images, which switch drawing off.
- Touches are sent with exact timestamps so that double taps are recognised even on a slow
  emulator.
- The pinch is two fingers injected through the system (`UiAutomation.injectInputEvent`), so
  it passes through Android's own gesture recognition. Android only starts a pinch when the
  fingers are far enough apart (27 mm), so the test measures its finger distances in
  millimetres of the screen it runs on.
- The system file picker, "create document" screen and share sheet are *opened but not
  driven*: they belong to the system and differ per device. A test taps the app's button,
  waits until the system's screen is in front (the app's activity is then no longer the
  resumed one), checks what the app keeps in mind meanwhile, and leaves with Back. What the
  screen would have handed back – a file, a place to save to – is then given to the app
  directly, and what the app hands *to* the share sheet is read from where it put it.
- **Not every device has file screens.** The slimmed-down "ATD" emulator images do not, and
  some locked-down devices will not either. The tests ask the system which kind of device
  they are on and, where there is no file screen, check that the app says "No app is
  available for this" instead of doing nothing.
- Before each test, stray system dialogs are dismissed. On a slow emulator a "System isn't
  responding" dialog otherwise sits on top of the app and every test fails for lack of focus.
- **Measurements are written down, not only asserted.** Tests that calibrate something on
  the device – how far the platform's renderer is from the expected drawing of a placed
  picture, how long taking the paper out of a photo takes – add a line to
  `files/device-test-screens/measurements.txt` (and to the log under the tag
  `SimplePdfsTest`), so that a limit can be compared with what devices really do.
- One test makes the screen narrower and the text larger (`wm density`, `font_scale`) to see
  whether the bars still fit, and puts both back when it is done – also when it fails. It
  keeps one screen of the app in front throughout: the display is changed underneath it, as
  when its owner changes the display size in the settings and comes back, and for each
  display the document is opened in that screen afresh, the way Android does it when a PDF
  is opened with the app while the app is already running. Done the obvious way – close the
  document, change the display, open the next – the test failed on the Android 7 emulator
  in two runs out of three, with `Activity never becomes requested state "[DESTROYED]"`. Every
  change of the display makes the home screen start afresh, and Android 7 stops and destroys
  a screen that was closed only once the screen behind it has been drawn. The home screen,
  covered by the app while it was still starting, was then not drawn for over a minute; the
  test tools give up after 45 seconds. The app had done its part at once: the log shows its
  screen paused within 30 ms of the request, and stopped and destroyed within a second of
  the home screen being reported as displayed at last.
- Whether a word is drawn where it should be is read from the darkest pixel along it. The
  first version of that check took the average over squares of five by five pixels at nine
  spots. The strokes of small print are two or three pixels wide, so such a square is mostly
  paper even where it lies on black letters, and how grey its average is depends on where it
  happens to fall: a word drawn crisp and black on Android 7 measured 0x92 against a limit
  of 0x90, and the test said it was not there.
- Where a message lies is read from the screen's own layout – the box of the message bar
  against the box of the line of instructions – and not from a screenshot. A message stays
  for seconds only, so the test that looks at one opens the document afresh, which brings
  its notice back, taps, and looks; on a slow emulator the notice can be gone by then, and
  the test tries up to four times before it says that it never saw the message. "Never saw
  it" is a failure, not a pass.
- **A wait must not pay for every look.** The tests wait for something on the screen by
  looking again and again until it is there. Espresso, asked whether a view is there, does
  more than answer when it is not: by default it takes a screenshot and writes out the
  whole view tree, for the report of a failure – 7 to 17 seconds each time on these
  emulators. A wait of ten seconds therefore looked exactly once, usually a moment too
  early, and then reported that the text never came; two tests for tick boxes failed that
  way while the app had done everything right (the log showed the message being sent, and
  one failed look followed by the files of a failure report). Every wait now asks with a
  failure handler that does nothing but pass the answer on (`quietly` in the test class).
- **Undo in a message is tapped at once.** A message that offers Undo stays for six seconds.
  The first version of the test for moving text read the file, looked at the screen and took
  a screenshot before it reached for the message's Undo – on the emulator that took longer
  than six seconds, and the message was gone. It now taps Undo first and makes the edit a
  second time to look at it.
- All tests of a run share one app process. That is deliberate: it is how the Android 7 crash
  after a failed open was found (see FEATURES.md → Opening and viewing).
- **A race is tested by fixing its order.** Pages are drawn as soon as a document is open
  and measured in the background; which comes first for a page depends on which thread is
  quicker. The order that went wrong (drawn first) came up once in dozens of runs. The app
  has a switch for tests, `DocumentViewModel.holdMeasuring`: while it is set no page is
  measured, so a test can have a page drawn, then measured, every time. Nothing in the app
  sets it. A test that passes only because the usual order happened to occur proves nothing
  about the other one.

### Where the suite has been run

Release 1.2.0 – the signed APK itself (`LegacysSimplePDFs-1.2.0.apk`), not a debug build – on
three emulators:

| Android | Image | Screen | Result |
|---|---|---|---|
| 7.0 (API 24), the oldest supported | `default`, x86_64 | 1080 × 1920 | 45 of 45 (second run; see below) |
| 14 (API 34) | `aosp_atd`, x86_64 | 1080 × 2340 with a camera cut-out at the top | 45 of 45 |
| 16 (API 36) | `aosp_atd`, x86_64 | 1080 × 2340 | 45 of 45 |

The 45 are the 38 tests of 1.1.0 and seven new ones: the link at the end of About
(`aboutEndsWithALinkToLegacyLiveWebThatATapHandsToTheBrowser`), four for tick boxes
(`aBoxOnThePageIsTickedWithATapAndClearedAgain`,
`boxesOnATurnedPageAndOnAScanAreTickedWhereTheyAreSeen`,
`theTickBoxesOfAFormAreSwitchedInTheFormAndShownOnEveryDevice`,
`theOfferForABoxFitsOnANarrowPhoneInLargePrint`) and two for moving text
(`theSaveVerifierChecksThatWhatWasMovedLooksAsItDidAndThatAnAddedPageHoldsNothingElse`,
`feature13_whatFollowsAnEditedParagraphMovesWithItAndGoesOnToANewPageWhenThePageIsFull`).
The tick-box tests show both ways a form's tick boxes reach the screen: Android 7.0 and 14
leave form fields out and the app draws the boxes, Android 16 draws them itself. The
figures in the tables above are those of these runs; those of placed pictures and of drawing
came out exactly as they had for 1.1.0. Only times differ from run to run (FEATURES.md →
Sign, "The check costs time"). A run took 32 minutes on Android 7.0, 47 on Android 14 and 57
on Android 16.

**The first run on Android 7.0 did not finish.** After 28 tests the test runner reported
"INSTRUMENTATION_ABORTED: System has crashed": Android's own system process had died – a
null pointer in a copy of a full-screen picture (1080 × 1920) on its display thread, in
`libc` (`memcpy`), as the log shows. It happened while
`theOfferForABoxFitsOnANarrowPhoneInLargePrint` was closing the app's screen, right after it
had put the display density and print size back. The app's process was not the one that
failed, and none of the app's code runs in the system process; Android 7 makes a small
picture of a screen that goes to the background (for the list of recent apps) on that
thread, and the display had just been made again at another size. On a freshly started
emulator the whole suite was run again and passed, that test included; the same test had
also passed on Android 7.0 in the earlier runs of the tick-box tests. It is recorded here as
a fault of the platform on that emulator, seen once. If it is seen again, the test can wait
for the display to settle before it closes the screen; the app has nothing to change.

**Installing 1.2.0 over 1.1.0** (`tools/upgrade-check.sh`, BUILD_AND_RELEASE.md → Releasing
a version): passed on the Android 7.0 emulator, and on the Android 14 emulator with an earlier
form of the script (see "What is not covered" below).

Release 1.1.0 was run the same way: 38 of 38 on each of the three emulators.

**The APK in `releases/`** (1.2.0, built on 14 December 2026, BUILD_AND_RELEASE.md → The APK
in the repository) **has not been through the device suite**: it was built on a machine where
no emulator can run (no hardware virtualisation). It is built from the same app and engine
code as the 1.2.0 above – nothing under `app/`, `pdfcore/` or in the build files has changed
since the commit that made 1.2.0 (`1503f9d`) – but it is signed with another key
(BUILD_AND_RELEASE.md → Signing → Which key signs the app), so it is not the same file. A key
decides whether Android installs an APK, and over what; it does not change what the app does.
Still, the file itself has not been started anywhere yet: run the suite against it on a
machine with the key and an emulator (`./gradlew -PtestRelease :app:connectedReleaseAndroidTest`),
or install it on a phone and try it.

The suite has **not** been run on a physical phone, and not on the versions in between. The runs on
old and new versions were worth their time. Android 7 exposed a crash in the platform's
renderer that newer versions do not have, and that its renderer draws turned pages wrongly
when asked for a part of one. Android 16 exposed the rotation problem and showed that newer
renderers draw form fields. And one run on Android 14 lost a race the others had always
won – a page was drawn before it had been measured – which is how the faults in the
regression note "Up to version 1.0.1, a page of another size than the first…" (FEATURES.md →
Opening and viewing) were found: an earlier build of 1.1.0 had passed all its tests on
Android 16 and then failed one on Android 14.

For 1.1.0, the build that followed passed on Android 14 and 16 and failed two tests on Android 7.
Both were faults of the tests (the notes above on the display test and on the darkest
pixel); the app had done what it should both times. Reading the logs and screenshots of
those two failures all the same turned up two things in the app that no test had asked
about: a message lying over the line of instructions, and the working copy of one screen
being removed by another (FEATURES.md → Messages; Opening and viewing). Both were put
right, each with a test that fails without the change. **The results of 1.1.0 are from the
build after that – the APK that was handed out – and every run was done again with it.**

**The emulators ran without hardware acceleration** – none is available on the machine this
was done on – so everything a virtual phone does runs on one thread of the host, many times
slower than a real phone. Two things follow. The times in this document are emulator times
and say nothing about a phone. And Android 16 does not always get through its own start-up
at that speed: a system service that is allowed 20 seconds to start takes longer, Android
ends it, the system process goes down with it and everything starts over, again and again.
That happened before the run of 1.1.0, twice in a row, with no app of ours installed yet.
Android has a setting for hardware this slow, `ro.hw_timeout_multiplier`, which stretches
the system's own time limits. For the run of 1.1.0 on Android 16 it was set to 5 (as
root on the test image: `setprop ro.hw_timeout_multiplier 5`, then `stop` and `start`, so
that Android's framework starts again and reads it). It was also written to
`/data/local.prop` on that emulator, which its debuggable image reads at every start: a fresh
start reports 5, so the run of 1.2.0 had the same setting. It
changes how long Android waits before it gives up on a process, and nothing about how an
app runs. Android would also have waited five times as long before calling this app
unresponsive; the suite does not rely on that, and on Android 7 and 14 the same suite ran
with the ordinary limits. Earlier builds had been run on the same Android 16 emulator
without the setting, when it happened to start up in time.

The "ATD" images have no status bar. In the screenshots of the Android 16 runs the app's
title bar therefore begins at the very top of the screen. The Android 14 emulator imitates a
phone with a camera cut-out, and there the app keeps a strip as high as the cut-out free
above its title bar – empty in the screenshots, where a phone shows the clock.

## 5. The APK in the repository (`tools/check-release-apk.sh`)

The APK in `releases/` is what people install (BUILD_AND_RELEASE.md → The APK in the
repository). The check makes sure it is the right file:

```bash
tools/check-release-apk.sh --rebuilt app/build/outputs/apk/release/app-release.apk
```

| Check | Fails when |
|---|---|
| one APK in `releases/`, named `LegacysSimplePDFs-<versionName>.apk` | none, two, or one named after another version |
| application ID, `versionCode`, `versionName` as in `app/build.gradle.kts`; minSdk 24, targetSdk 36; not debuggable | a debug build (`….debug`, debuggable), or the sources have moved on to another version and the APK was not replaced |
| the signature verifies (scheme v2 or later), one signer, the certificate in `releases/release-cert.sha256` | a changed byte, an unsigned APK, an APK signed with a debug key or any other key |
| SHA-256 as in `releases/<apk>.sha256` | the file is not the one recorded, or the record is missing |
| with `--rebuilt`: every file inside it identical to a fresh `assembleRelease` of the current sources (signature files aside) | the APK was built from other code, or changed after the build |

The commit each APK was built from is read from inside it and printed; when only that
differs (the sources moved on, the app did not), it is not judged.

**The check is itself tested.** `tools/check-release-apk-selftest.sh [<debug.apk>]` makes
copies of `releases/` in a temporary folder – a byte of `classes.dex` changed, another
certificate recorded, the checksum missing, the APK named after another version, the build
file at another `versionCode`, two APKs, none, and with a debug APK given: the debug build in
place of the release, and `--rebuilt` against it – and requires the check to fail each one
with the reason for it, and to pass the real APK and `--rebuilt` against itself. 14 cases;
9 without a debug APK.

**What was run, 14 December 2026** (version 1.2.0, the first APK in `releases/`, built from
commit `dcdd9ce`): the check passed, with `--rebuilt` against a build of the same commit made
from nothing (`--rerun-tasks`, no build cache, unsigned): all 1055 files identical. The
self-test passed 14 of 14. Writing the self-test found a fault in the self-test itself (two
cases passed their arguments wrongly and so did not test `--rebuilt`); the check was not at
fault.

**Not covered:** whether the APK installs and runs on a phone – that is the device suite
(4.), which ran on the code of 1.2.0 but not on this APK (Where the suite has been run). The
check reads the file; it does not start it.

## What is not covered by any automated test

- Whether a re-typeset paragraph *looks good* – checked by eye from renders. (That nothing
  *else* on the page changed is checked automatically, by pixel comparison.)
- A pinch by real fingers on real hardware; the system picker and share sheet; cloud storage
  providers; physical phones; Android versions other than 7.0, 14 and 16.
- Photos of signatures from real cameras. Every photo in the tests is made up – ink of a
  known shape and colour, with uneven light, a shadow and grain put in on purpose – because
  only then is the right answer known pixel by pixel. How the result *looks* for a real
  photo is a matter for the eye.
- Returning to the app after Android has killed it in the background. The document is
  re-opened from its remembered address; this was checked by hand on the Android 14 emulator
  (`am kill`, then back to the app: same document, same screen) but has no automated test.
- Installing a new version over an older one is not part of any suite; it is a step of each
  release, done with `tools/upgrade-check.sh` (BUILD_AND_RELEASE.md → Releasing a version):
  the older APK installed, a document opened in it; the newer one installed over it (same
  signing key); the app must start, still list the document among the recent documents and
  open it from there. Done for 1.1.0 over 1.0.1 on the Android 16 emulator (by hand, the
  steps the script now takes), and for 1.2.0 over 1.1.0 on the Android 14 emulator (with an
  earlier form of the script, which found the document in the list but tapped beside it; the
  tap was done by hand) and on the Android 7.0 emulator with the script as it is. What the app keeps between sessions – that list – is stored as 1.0.1 stored it;
  the code that reads and writes it has not changed since. The 1.2.0 in `releases/`
  is signed with a new key and cannot be installed over the 1.1.0 or 1.2.0 of the first key at
  all; the next upgrade that can be checked is from it to the next version.
- Power loss during a save.
- Very large files (hundreds of MB) and memory pressure.
- Real-world PDFs beyond the fixture corpus. The corpus is broad but synthetic; paragraph
  detection in particular is heuristic and will meet layouts it gets wrong.
- Moving what is below an edited paragraph, on real documents. The rules were worked out on
  pages made for the purpose and swept over every fixture, and they prefer leaving things
  where they are to moving the wrong ones; real layouts will still be read wrongly now and
  then (FEATURES.md → 13 lists what is known). The same goes, more so, for text that goes on
  to the next page: whether a page "carries on" from the one before is a judgement, and the
  book it was tried on was made for the purpose. On a device it is tested on the report
  (`flow.pdf`) only: down a page, on to a page that is added, and the app's check of both
  with the device's renderer.
- The room a paragraph has where nothing moves, through the app and on a device: tested for
  a running head only (the reason in the message). No test has a shape drawn round a
  paragraph by hand in another program, or a shape in the colour of the paper (FEATURES.md
  → 6 says what happens).
- Real forms. The finder of boxes to tick is tuned on one page of boxes drawn in the ways
  that came to mind, and on made-up pictures; real documents will have boxes it does not
  see and things it takes for boxes (FEATURES.md → Tick boxes lists the known ones). It
  never changes anything by itself – it offers, and the reader decides.
- What Acrobat and Apple's viewers make of the edge of a patch (the three renderers of the
  cross-check and Android's own are measured), and a filled-in form opened in other
  form-filling software (its values are read back by two libraries).

## When a feature changes

Update, in this order: the test(s) named for it in [FEATURES.md](FEATURES.md), the entry in
FEATURES.md itself (decisions, assumptions, "tested today"), and this file's tables if tests
were added or removed.
