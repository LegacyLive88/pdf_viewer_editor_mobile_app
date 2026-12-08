# Testing

There are four layers. Each catches things the others cannot.

| Layer | What it proves | Command | Needs |
|---|---|---|---|
| Engine tests | The PDF engine reads, selects, highlights, edits, removes pages and undoes correctly, on a corpus from many PDF producers | `./gradlew :pdfcore:testDebugUnitTest` | JDK 21 |
| App tests | The app's behaviour (every feature, saving back) with the real engine and real files | `./gradlew :app:testDebugUnitTest` | JDK 21 |
| Cross-check | Files the engine wrote are valid and say the same thing to *other* PDF software | `python3 tools/cross_validate.py` | Python packages below |
| Device tests | The real app on real Android: platform renderer, touch input, the file on disk | `./gradlew :app:connectedDebugAndroidTest` | emulator or phone |

Everything except the device tests runs on any machine with a JDK, in about a minute:
102 engine tests and 81 app tests.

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
| `lo_letter` | LibreOffice | embedded subset TrueType, kerned `TJ` arrays, lists, tables |
| `chrome_article` | Chromium (Skia) | flipped, scaled top-level transform; composite fonts |
| `cairo` | Cairo | cross-reference streams, object streams |
| `fpdf_unicode` | fpdf2 | Identity-H TrueType with accents, Cyrillic, Greek |
| `matplotlib_type3` | matplotlib | Type 3 fonts |
| `xref_stream`, `linearized`, `incremental`, `encrypted_owner`, `encrypted_user`, `encrypted_cert`, `annotated`, `form_stamp` | qpdf / by hand | file-structure variants; encryption by password and by certificate; highlights "from another app"; a filled-in form field, a stamp and a note |
| `page_tree`, `form_pages` | hand-written | for page operations. `page_tree`: six pages in a nested page list, with inherited and individual sizes, a rotated page, page numbering in two styles, bookmarks of every kind (nested, folded, by name, through an action, to a web address), links between pages and an "open at page 3" setting. `form_pages`: a form whose fields sit on one page, on two pages and in a group |

Regenerate with `python3 tools/make_fixtures.py` (needs reportlab, pikepdf, fpdf2, matplotlib,
LibreOffice, Chromium via Playwright, and poppler-utils; missing producers are skipped). The
fixtures are committed, so tests do not need any of that. Regenerating everything changes
every fixture (dates, identifiers); to rebuild only some, call their functions, for example
`cd tools && python3 -c "import make_fixtures as m; m.make_page_tree(); m.make_form_pages()"`.

## 2. App tests (`app/src/test`)

| Class | Tests | Covers |
|---|---|---|
| `DocumentViewModelTest` | 34 | opening, the select gesture, copy/highlight/remove, paragraph editing, undo, deleting pages, save copy, share, read-only sources, error messages, the notice for content that cannot be shown |
| `DocumentSourceTest` | 9 | writing only the tail vs the whole file, cutting the end off for an undo, read-only detection, recent documents |
| `PdfPagesViewTest` | 23 | page layout, scrolling, pinch zoom (limits, focus, not a tap), render requests, tap and double-tap reporting, which page counts as the current one, pages being removed or added, keeping the reader's place when the phone is turned |
| `RenderComparisonTest` | 6 | the before/after picture comparison used to verify edits (plain JUnit) |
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
- **page numbering** (MuPDF and PDFium), **bookmarks** with their nesting and targets (MuPDF
  and PDFium, which resolve them independently), **links** (MuPDF) and **form fields**
  (pikepdf and MuPDF) are what the test expects – nothing still points at a deleted page;
- the app's renderer self-test document (written by `AnnotationProbeTest`) is valid and each
  of its squares appears exactly when a renderer draws that type of annotation.

```bash
pip install pypdfium2 pymupdf pikepdf numpy pillow
```

```bash
python3 tools/cross_validate.py --render /tmp/renders
```

`--render` additionally writes a PNG of each page for looking at.

This layer has found real defects that the engine's own tests could not see: a trailer `/Size`
that shrank (PDFium then ignores objects), a cross-reference stream without its own entry,
"selectable" text that no viewer displays because its form's bounding box clips it, and – when
deleting pages was added – bookmarks to a deleted page that MuPDF sent to page 1 instead.

## 4. Device tests (`app/src/androidTest`)

`ViewerDeviceTest` (24 tests) launches the real activity through an "Open with" intent, sends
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
- The system file picker, "create document" screen and share sheet are *not* driven: they
  belong to the system and differ per device. What the app hands to them is tested instead.
- Before each test, stray system dialogs are dismissed. On a slow emulator a "System isn't
  responding" dialog otherwise sits on top of the app and every test fails for lack of focus.
- All tests of a run share one app process. That is deliberate: it is how the Android 7 crash
  after a failed open was found (see FEATURES.md → Opening and viewing).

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
