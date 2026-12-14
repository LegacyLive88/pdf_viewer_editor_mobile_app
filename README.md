# Legacy's Simple PDFs

A simple, free PDF app for Android that views PDFs and has a few tricks up its sleeve.

It is a **native Android app** (Kotlin) – not a web page in a wrapper. Pages are drawn by
Android's own PDF renderer; text selection, highlighting and paragraph editing are done by an
engine module in this repository. It asks for no permissions and never goes online (the one
web link it has, in *About*, opens in your browser).

## What it does

| # | Feature | In short |
|---|---|---|
| 1 | **Save copy** | Writes the document, with your edits, to a place you choose – all pages, or pages X to Y |
| 2 | **Share** | Sends the document, or pages X to Y of it, to another app |
| 3 | **Show / hide tools** | Hides the bars for reading; a small button brings them back |
| 4 | **Zoom in / out** | Pinch with two fingers, 0.5× to 8×, sharp at every level |
| 5 | **Select → copy / highlight / remove highlight** | Tap *Select*, tap the first word, tap the last word on the same page. Then copy the text, highlight it, or remove highlighting from it |
| 6 | **Edit a paragraph** | With Select off, double-tap a paragraph to edit its text in a small editor |
| 7 | **Undo** | Takes back the last change, and the one before, back to the document as it was opened |
| 8 | **Delete this page** | In the menu; removes the page named in the title bar, after asking |
| 9 | **Add a PDF after this page** | In the menu; puts all pages of another PDF behind the page named in the title bar |
| 10 | **Only some pages** | Save copy and Share ask "all pages, or from page … to page …" |
| 11 | **Sign** | Choose a picture of your signature once; then tap *Sign* and tap the page wherever it should go, as often as needed. *Smaller* and *Larger* fit it to its line |
| 12 | **Tick boxes** | With Select and Sign off, tap a box: the app offers to *Tick* it, or to *Clear* it if there is something in it. Works for the boxes of fillable forms and for boxes that are only printed or scanned |
| 13 | **Text moves with an edited paragraph** | When an edited paragraph gets longer or shorter, what is below it moves down or up; what no longer fits on the page goes on to the next page, or to a page that is added for it |

Every change (5 to 9, 11 and 12) is **saved instantly over the same file**. Highlights are standard PDF
annotations, so other PDF apps show them too. Paragraph edits really replace the text in the
PDF – the old text is no longer part of the page, it is not just covered up.

## Things worth knowing

- **Edited paragraphs change font.** They are re-set in Liberation Sans, Serif or Mono
  (whichever matches the original; same character widths as Arial, Times New Roman and Courier
  New), because a PDF's own fonts usually contain only the characters already in the document.
  Size, colour, alignment and line spacing are kept; mixed bold/italic *inside* a paragraph is
  not.
- **A paragraph that gets longer pushes down what is under it**, as in a word processor, and
  what then no longer fits on the page goes on to the next page – or to a new page, where the
  next one begins something else. Highlights, links, signatures and form fields go along
  with the text they are on. Where nothing can be moved – a running head, a full column, a
  frame or table cell, a page in columns at its foot – the paragraph is set in smaller type
  in the room it has (down to 60 %), and the app says why.
- **Text is not pulled back from the next page** when a paragraph gets shorter: what is
  below it on its own page comes up, and the page then ends higher. A page that is added
  has no running head or page number, and printed page numbers are not changed.
- **Double tap edits, so it does not zoom.** Pinch with two fingers.
- **Whole words are selected**, and a tap near text counts as a tap on it.
- **Scanned pages** have no text to select or edit unless they carry an OCR text layer; that
  layer can be selected, copied and highlighted, but not edited.
- **Read-only files** (for example straight from an e-mail): edits are kept in the app and a
  banner offers "Save as…" so they can be stored in a file of your own.
- **Protected PDFs:** files locked with a password or a certificate cannot be opened yet;
  encrypted files that open without a password are view-only.
- **Stamps, notes and form entries.** Android's built-in renderer does not draw stamps,
  sticky notes or drawings that were added on top of a page, and before Android 15 it does not
  draw what was typed into form fields either. The app tells you when a PDF contains something
  it cannot show. Highlights, underlines and strike-outs are always shown, and so are the
  tick boxes and option buttons of a form.
- **Saving is instant; Undo is the way back.** It covers the changes made since the document
  was opened, one at a time, and puts the file back exactly as it was. There is no redo.
- **Your own file keeps its history; what you hand on does not.** Changes are added to the
  end of the file, which is what makes saving safe and Undo exact. So a deleted page, or the
  old text of an edited paragraph, no longer shows in any PDF app but is still inside *that*
  file and can be recovered by someone who goes looking. **Save copy and Share write a clean
  file** once something has been taken out: it holds what the pages show now and nothing
  else – also when only some pages are handed on. To pass a document on without something,
  use those two buttons rather than sending the original file by other means.
- **A clean copy is a new file**, so digital signatures in it are no longer valid. A document
  from which nothing was taken out is handed on byte for byte, signatures intact.
- **Adding a PDF brings its pages, not its bookmarks, attachments or signatures.** Protected
  PDFs cannot be added.
- **Sign places a picture of your signature; it is not a digital signature.** A photo of
  your signature on white paper is enough: the app takes the paper away and keeps the ink.
  The picture becomes part of the page, so every PDF app shows and prints it – and only Undo,
  before the document is closed, takes it off again. It is kept on your phone only, inside
  the app, until you remove it there.
- **Signing under a stamp or a filled-in form field.** Other PDF apps draw those on top of
  the page, and so on top of a signature. The app warns when it places a signature under
  something it cannot show itself, and does not place one that would not be visible.
- **A tap on a box offers; the button does.** Nothing changes until *Tick* or *Clear* is
  pressed, and the strip says what the app takes the thing for – it finds printed boxes by
  looking at the page, and can be wrong.
- **Clearing a box that came ticked covers the mark; it does not remove it.** A tick the app
  drew itself comes off again without a trace. A mark that was printed or scanned with the
  document is covered with a patch in the colour of the paper and is still in the file
  underneath – the app says so when it does it. In a fillable form, ticking and clearing
  change the form itself, as any form-filling program does.

The reasoning behind each of these is in [docs/FEATURES.md](docs/FEATURES.md).

## Install

Requires Android 7.0 or newer. The APK of the current version is in
[releases/](releases/) – `LegacysSimplePDFs-1.2.0.apk`. Download it on the phone (open the
file on GitHub, then *Download*), tap it, and allow installing from that source when Android
asks. If Android says the app is not installed or conflicts with an existing package, an
earlier copy signed with another key is on the phone: uninstall it first
([releases/README.md](releases/README.md) says why). See
[docs/BUILD_AND_RELEASE.md](docs/BUILD_AND_RELEASE.md).

## Build

```bash
./gradlew :app:assembleDebug
```

```bash
./gradlew :pdfcore:testDebugUnitTest :app:testDebugUnitTest
```

Needs JDK 21 and the Android SDK (platform 36). Everything else is downloaded by Gradle.

## Documentation

| Document | Contents |
|---|---|
| [docs/FEATURES.md](docs/FEATURES.md) | Each feature: decisions, assumptions, what should be tested, what is tested |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | How the app and the PDF engine are put together, and why |
| [docs/TESTING.md](docs/TESTING.md) | The four test layers and how to run them |
| [docs/BUILD_AND_RELEASE.md](docs/BUILD_AND_RELEASE.md) | Building, signing, CI, releasing, third-party licences |
| [releases/README.md](releases/README.md) | The APK to install: version, checksum, signing key, what was run on it |

## Layout of the repository

```
app/        the Android app: screen, page view, document handling
pdfcore/    the PDF engine (no UI): text, selection, highlights, paragraph editing, pages,
            pictures on pages, saving, clean copies
tools/      fixture generator, the cross-validation script used by the tests, the
            script that draws the pictures the box finder is tested on, and the check that
            a new release installs over the previous one (upgrade-check.sh), and the
            check of the APK kept in releases/ (check-release-apk.sh)
releases/   the APK of the current version, signed, with its checksum and notes
docs/       documentation
```

## Original specification

> A simple free pdf editor that just views pdfs and has a few tricks up its sleeve. It should be
> built on ReactJS and compiled for Android phones. It has 6 features:
> 1. Save copy
> 2. Share
> 3. Show/hide tools
> 4. Zoom in/out
> 5. Select-highlight (click select button and click somewhere on the page then click somewhere
>    else on the current page and then the text between the two points is selected, one can then
>    copy that text or highlight it or remove highlights -- after second click the select button
>    is no longer active)*
> 6. (When select is off), double clicking on a paragraph opens a simple popup editor for the
>    current paragraph on the current page that allows the user to edit the text and save the
>    changes*
>
> \* these edits are saved instantly over the same file

The one departure: it is written in Kotlin rather than ReactJS, as agreed ("it doesn't have to
be in ReactJS if there is another coding language that would work better, but it mustn't be a
wrapper app"). The PDF engine is a separate module with no UI code, so it could be wrapped as a
React Native native module later.

Asked for afterwards (version 1.1): an Undo button, deleting the current page, adding a PDF
after the current page, saving or sharing only pages X to Y, a signature image that is placed
by tapping the page, and removing the zoom buttons of feature 4 in favour of the pinch
gesture.

Asked for after that (version 1.2): the link to Legacy Live Web at the end
of *About*, ticking and clearing boxes with a tap, and moving the text below an edited
paragraph down or up as the paragraph grows or shrinks – on to the next page, or a page that
is added, when it no longer fits (docs/FEATURES.md → 13).
