# Testing

There are four layers. Each catches things the others cannot.

| Layer | What it proves | Command | Needs |
|---|---|---|---|
| Engine tests | The PDF engine reads, selects, highlights, edits, removes and adds pages, places pictures, undoes, and writes clean copies correctly, on a corpus from many PDF producers | `./gradlew :pdfcore:testDebugUnitTest` | JDK 21 |
| App tests | The app's behaviour (every feature, saving back) with the real engine and real files | `./gradlew :app:testDebugUnitTest` | JDK 21 |
| Cross-check | Files the engine wrote are valid and say the same thing to *other* PDF software | `python3 tools/cross_validate.py` | Python packages below |
| Device tests | The real app on real Android: platform renderer, touch input, the file on disk | `./gradlew :app:connectedDebugAndroidTest` | emulator or phone |

Everything except the device tests runs on any machine with a JDK, in about two minutes:
160 engine tests and 150 app tests.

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
| `UndoTest` | 6 | every edit taken back to exactly the earlier bytes; editing on after an undo; stale handles; failed edits; edits of earlier sessions; file structures |
| `PageOperationsTest` | 10 | deleting pages anywhere in the page tree; bookmarks, links, form fields and page numbering that referred to them; refusals and rollback; file structures; a large document |
| `PageInsertTest` | 18 | adding the pages of another PDF: where they go, every kind of file on both sides, a long document, a document added to itself, a page listed twice, a place that sets rotation or crop for its pages; what comes along (links, form fields, layers) and what stays behind (bookmarks, attachments, structure, signatures); refusals and rollback |
| `ExportTest` | 17 | files to hand on: byte-for-byte while nothing was taken out; written from scratch after each kind of removal, in this session or an earlier one, with nothing of what was removed left anywhere; ranges of pages as documents of their own; pictures on lists that pages share; protected documents; verification; the document afterwards |
| `ImagePlacementTest` | 19 | putting a picture on a page: where it lands and in which proportions, upright on turned and cropped pages, on pages that leave a transform, a clip, a text object or a layer open, on pages without content; pages that are refused; the picture stored once; colour and opacity kept exactly; what lies on top of a spot; undo; every kind of document; a large picture of fine lines drawn much smaller, in each of the app's eight sizes (what a real signature is); editing text on a signed page; handing a signed document on |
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

Regenerate with `python3 tools/make_fixtures.py` (needs reportlab, pikepdf, fpdf2, matplotlib,
LibreOffice, Chromium via Playwright, and poppler-utils; missing producers are skipped). The
fixtures are committed, so tests do not need any of that. Regenerating everything changes
every fixture (dates, identifiers); to rebuild only some, call their functions, for example
`cd tools && python3 -c "import make_fixtures as m; m.make_page_tree(); m.make_form_pages()"`.

## 2. App tests (`app/src/test`)

| Class | Tests | Covers |
|---|---|---|
| `DocumentViewModelTest` | 47 | opening, pages that are tapped before they have been measured, a renderer that counts pages in other units than the engine, the select gesture, copy/highlight/remove, paragraph editing, undo, deleting pages, adding a PDF, save copy and share (whole, some pages, after something was taken out), "Save as…", read-only sources, error messages, the notice for content that cannot be shown, a choice that arrives while the document is still being re-opened |
| `PageRangeTest` | 3 | what counts as "pages X to Y" (digits of any script, order, limits) and how copies are named (plain JUnit) |
| `DocumentSourceTest` | 9 | writing only the tail vs the whole file, cutting the end off for an undo, read-only detection, recent documents |
| `SigningTest` | 16 | Sign from the first use to removing the signature: choosing a picture, errors, the tap, the user's file, sizes and placing again, warnings for what lies on top, refusals, read-only and protected documents, keeping the signature between sessions |
| `SignaturePictureTest` | 9 | taking the paper out of a photo of a signature: made-up photos with uneven and tinted light, a shadow and grain, compared with the known ink pixel by pixel; see-through pictures; pictures without a signature; size (plain JUnit) |
| `SignatureStoreTest` | 5 | the signature kept on the device: exact, replaced, removed, a damaged file, a full device (plain JUnit) |
| `JpegOrientationTest` | 4 | reading which way up a camera says its photo is, in both byte orders and from every kind of stream; damaged and random files do no harm (plain JUnit) |
| `PdfPagesViewTest` | 26 | page layout, scrolling, pinch zoom (limits, focus, not a tap), render requests, pictures made for a page before its size was known, tap and double-tap reporting (also while signing), which page counts as the current one, pages being removed or added, keeping the reader's place when the phone is turned |
| `RenderComparisonTest` | 17 | the before/after picture comparison used to verify edits, and the check that a placed picture shows: recognised however a renderer scales it and wherever it falls on the pixels – also a signature of thin pen lines, in sixty sizes half a pixel apart, beside a printed line, and in the corner of an A4 page whichever way a renderer lays that page out; measured where it fits best when it would pass in two places; not recognised when missing, misplaced, mirrored, upside down, resized or partly covered (plain JUnit) |
| `TurnedPagesTest` | 5 | what a renderer is told that forgets how a page is turned (Android 7): the defect as arithmetic, and told, every point of every turned or cut fixture page is where it is displayed; the small PDF the app renders to find out whether a device needs it |
| `AnnotationProbeTest` | 3 | the small PDF the app renders to find out which annotations the device's renderer draws |
| `OpenSourceNoticesTest` | 6 | the licences screen names everything the app contains; a new library cannot be added without its licence (plain JUnit) |

The view model tests use the **real engine and real files**; only the pixel renderer is
replaced by `FakeRasterizer`, since Android's `PdfRenderer` does not exist on the JVM. After
each edit the tests open the *user's* file with a fresh engine instance and check its content –
they do not trust the app's own state.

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
- rendered by **PDFium**, an edited page is pixel-identical to the original everywhere outside
  the edited paragraph, and pages that were not edited are identical altogether;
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
every placed picture and every renderer, how far the drawing was from the expected one.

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

**Honest pictures, Android's renderer** (`theSaveVerifierSeesAPlacedPictureAndRefusesOneThatDoesNotShowAsItShould`,
which writes its figures to `measurements.txt`): 200 placements on nine documents; the
furthest off in each group.

| Emulator | Broad signature, photo | Thin pen | Thin pen along printed lines | Needed the pixel's benefit | A page that is not whole points is drawn |
|---|---|---|---|---|---|
| Android 7.0 (API 24) | 5.6 % | 7.4 % | 6.8 % | none of 200 | true to size |
| Android 14 (API 34) | 6.1 % | 9.8 % | 6.8 % | none of 200 | fitted into whole points |

The last column is why the check looks in two places (FEATURES.md → Sign, "Where the phone
draws the page"): the two versions lay out an A4 page differently, by up to seven pixels of
this check.

**Dishonest ones.** The same device test pairs a file with a claim that is not true of it,
and `RenderComparisonTest` makes drawings that are wrong in smaller ways – a thin-pen
signature moved by a thirtieth of its width or a tenth of its height, a fifth larger or
smaller, somebody else's signature, a third of it hidden – and requires each to measure
more than 37 %.

| What the check is told about the file | Android 7.0 | Android 14 |
|---|---|---|
| the picture, where it is (the honest case, for comparison) | 1.0 % | 1.0 % |
| the picture, somewhere it is not | 100 % | 100 % |
| the same picture mirrored | 190 % | 190 % |
| the same picture upside down | 190 % | 190 % |
| another picture | 88 % | 88 % |
| a picture, where none was placed | 100 % | 100 % |
| the picture, when half of it is hidden under something | 47 % | 47 % |

So honest drawings stay under half of the limit, and what is plainly wrong is far above
it. In between, the scale means what it says – the share of the picture that is missing or
misplaced – and the limit is not a fine instrument: a signature with a third of it hidden
is refused, one with a fifth hidden is not. What the check is for are the cases that
happen: a signature that a phone draws something over, or does not draw at all.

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

`ViewerDeviceTest` (37 tests) launches the real activity through an "Open with" intent, sends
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
  whether the bars still fit, and puts both back when it is done – also when it fails.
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

Release 1.0.1 – the signed APK itself, not a debug build – on three emulators:

| Android | Image | Result |
|---|---|---|
| 7.0 (API 24), the oldest supported | `default`, x86_64 | 20 of 20 |
| 14 (API 34) | `aosp_atd`, x86_64 | 20 of 20 |
| 16 (API 36) | `aosp_atd`, x86_64 | 20 of 20 |

It has **not** been run on a physical phone, and not on the versions in between. The runs on
old and new versions were worth their time: Android 7 exposed a crash in the platform's
renderer that newer versions do not have, and Android 16 exposed the rotation problem and
showed that newer renderers draw form fields.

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
- Power loss during a save.
- Very large files (hundreds of MB) and memory pressure.
- Real-world PDFs beyond the fixture corpus. The corpus is broad but synthetic; paragraph
  detection in particular is heuristic and will meet layouts it gets wrong.

## When a feature changes

Update, in this order: the test(s) named for it in [FEATURES.md](FEATURES.md), the entry in
FEATURES.md itself (decisions, assumptions, "tested today"), and this file's tables if tests
were added or removed.
