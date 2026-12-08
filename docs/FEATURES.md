# Features

For each feature: what it does, the decisions and assumptions behind it, what ought to be
tested, and what is tested today. Test names are given so they can be found with a search.
How to run the tests is in [TESTING.md](TESTING.md).

Features 1 to 6 are the original specification (see the README). Those from 7 on were asked for
afterwards and came with version 1.1.

Test locations:

| Short name | Path | Runs on |
|---|---|---|
| **engine** | `pdfcore/src/test/…/pdfcore/` | JVM (Robolectric) |
| **app** | `app/src/test/…/simplepdfs/` | JVM (Robolectric) |
| **device** | `app/src/androidTest/…/ViewerDeviceTest.kt` | emulator or phone |
| **cross-check** | `tools/cross_validate.py` | qpdf, PDFium, MuPDF, Poppler |

---

## Opening and viewing

Not one of the numbered features, but everything else stands on it.

**What it does.** A PDF is opened from the start screen (system file picker), from the list of
recent documents, through "Open with" in another app, or by sharing a PDF to the app. Pages are
shown as one continuous vertical strip; the title bar shows the file name and "Page x of n".

**Decisions**
- Pages are drawn by Android's `PdfRenderer`. No renderer is bundled.
- The app works on a private copy of the document (see ARCHITECTURE.md → life cycle).
- The app requests **no permissions**. It only ever sees files the user picks or another app
  hands over, and it never goes online.
- One document at a time (`singleTask`). Opening another replaces the current one; nothing is
  lost because edits are saved as they are made.
- **"Page x" is the page that takes up most of the screen** – not the page whose top edge is
  showing. With the end of one page and most of the next in view, it is the next. This is the
  page the title bar names and the page "Delete this page" means, so the two can never
  disagree.
- Page sizes are measured in the background; until then every page is assumed to be the size of
  the first. For the usual uniform document nothing moves.
- Each visible page has a bitmap at screen width; when zoomed in, the visible part is rendered
  again at the exact zoom. Memory use therefore does not grow with zoom or page count.
- **Turning the phone keeps the reader's place**: whatever was at the top of the visible area
  (below the title bar) is at the top afterwards, although the pages are then a different
  size and the bars a different height. The document stays open and a selection in progress
  is kept (the activity is not restarted).
- **The app says when it cannot show something.** Android's renderer leaves out things that
  were added on top of a page: stamps, sticky notes and drawings on every Android version,
  and before Android 15 also whatever was typed into form fields. A filled-in form that looks
  empty, or a page missing its "Approved" stamp, would mislead its reader. So when a PDF
  contains such things, a message names them as it opens ("This PDF contains notes and
  stamps, which this app cannot display. Parts of a page may look empty."). Highlights,
  underlines and strike-outs are drawn by the app itself and are always shown.
- **Nothing is backed up or moved to a new phone** (`allowBackup="false"` plus
  `res/xml/data_extraction_rules.xml` for Android 12+). The app's storage holds working copies
  of the user's documents, which are private, and links to recent documents, which only work
  on the device they were made on.

**Assumptions**
- The device has enough free cache space for a copy of the document (two after the first edit).
- What the renderer draws is **measured on the device**, not looked up by Android version –
  the renderer is a system component that is updated on its own. Once per run the app renders
  a tiny PDF it carries in code (`AnnotationProbe`: six black squares on a white page, each
  square a different type of annotation) and sees which squares come out. On the emulators
  used for testing, Android 7 and 14 draw none and Android 16 draws form fields only. A device
  test compares the measurement with what is really on the screen for a real document.
- The app only detects that such annotations exist (`PdfSession.otherAnnotationKinds`); it
  does not draw them. Drawing them itself is possible future work.
- Password-protected PDFs are not supported yet and are reported as such. So are PDFs
  encrypted for the holder of a certificate.
- **Screen readers:** the bars, buttons, dialogs and messages are labelled, but the pages
  themselves are pictures to TalkBack – the text on them is not read out. Selecting by tapping
  words needs sight.

**Should be tested**
- Opening from each entry point; a file that is not a PDF; an empty file; a password-protected
  file; a very large file; pages of mixed size and rotation; turning the phone; process death
  and return.
- Rendering is correct and sharp at every zoom level; memory stays bounded on long documents.

**Tested today**
- engine `ExtractionTest`: `basicDocumentIsSegmentedIntoItsParagraphs`,
  `pageRotationAndBoxesGiveTheDisplayedSize`, `structuralVariantsOpen`,
  `somethingThatIsNotAPdfIsRejectedCleanly`, `passwordProtectedDocumentAsksForPassword`,
  `aCertificateEncryptedPdfIsRefusedCleanlyAndTheEngineCarriesOn`,
  `aLargeDocumentOpensAndAnyPageCanBeRead`
- app `DocumentViewModelTest`: `openingADocumentShowsItAndThenMakesTextToolsAvailable`,
  `pagesOfDifferentSizesAreMeasuredInTheBackground`, `aFileThatIsNotAPdfIsReportedAndForgotten`,
  `aPasswordProtectedFileIsExplained`,
  `openingAnotherDocumentReplacesTheFirstAndClosingReturnsToTheStartScreen`
- app `PdfPagesViewTest`: `pagesAreStackedAtFullWidthAndTheFirstOneIsVisible`,
  `visiblePagesAndTheNextOneAreRenderedAtTheWidthOfTheView`,
  `aRequestThatIsCancelledAndReplacedIsNotMistakenForItsReplacement`, `scrollingStopsAtTheEndsAndReportsThePage`,
  `newPageSizesKeepTheReaderOnTheSamePage`, `withoutADocumentNothingHappens`,
  `theCurrentPageIsTheOneThatFillsMostOfTheScreen`,
  `turningThePhoneKeepsTheTopOfThePageExactlyWhereItWas`,
  `turningThePhoneInTheMiddleOfAPageKeepsTheSameLineAtTheTop`
- engine `ExtractionTest.formFieldsStampsAndNotesAreReportedByKind`
- app `DocumentViewModelTest`: `aDocumentWithFormFieldsOrStampsNamesWhatCannotBeShown`,
  `onlyWhatTheRendererLeavesOutIsMentioned`
- app `AnnotationProbeTest` (3 tests): the probe document is strictly well-formed and holds
  one annotation of each type; squares are read as the right kinds
- cross-check: the probe document in qpdf, PDFium (four ways: without annotations, with them,
  with the form module only, with both) and MuPDF
- device: `opensADocumentAndDrawsItsPages` (checks real pixels: white paper, ink on the title),
  `aFileThatIsNotAPdfShowsAnErrorInsteadOfCrashing`,
  `aLargeDocumentOpensAndCanBeEditedOnALaterPage`,
  `aProtectedDocumentCanBeViewedAndSelectedButNotChanged`,
  `aCertificateEncryptedPdfIsRefusedCleanly`,
  `afterFilesThatCannotBeOpenedTheNextDocumentStillOpens`,
  `aDocumentWithFormFieldsOrStampsNamesWhatCannotBeShown` (also reads off the screen whether
  this Android version really draws the form field and the stamp),
  `turningThePhoneKeepsTheDocumentAndThePlaceInIt`
- **Not automated:** the system file picker and "Open with" from other apps (they belong to
  the system); return after process death (checked by hand, see TESTING.md); behaviour under
  memory pressure.

> **Regression note.** The first on-device run on Android 7.0 crashed in native code when a
> document was opened after another file had *failed* to open. It is a defect of that Android
> version (fixed in Android 8): a renderer whose creation fails is still closed later by the
> garbage collector, which throws off the platform's count of open documents, and the PDF
> library is then shut down – or not started – at the wrong moment. `RendererFactory` hands
> the lost count back by keeping one small spare renderer open for every failure. Guarded by
> the device test `afterFilesThatCannotBeOpenedTheNextDocumentStillOpens`, which only proves
> something when run on Android 7.

> **Regression note.** The first on-device rotation test (Android 16) found that turning the
> phone left the end of the previous page showing above the page being read: the place was
> remembered as a fraction of the page's height even when it lay in the gap *above* the page,
> and the title bar changes height in the same layout pass. Guarded by the two
> `turningThePhone…` tests in `PdfPagesViewTest` and by the device test.

---

## 1. Save copy

**What it does.** Writes the document, including every edit made so far, to a place the user
chooses in the system's "create document" screen. A document of more than one page is first
asked about: **all pages, or only some** (feature 10). The suggested name is
`<name> (copy).pdf`, or `<name> (pages 3-5).pdf` for some of the pages. The app keeps working
on the original.

**Decisions**
- **A copy is a file to hand on, so it holds what the document shows now and nothing else**
  (since version 1.1). While nothing has been taken out of the document, that is the
  document's own file, byte for byte. Once text was replaced, a highlight removed or a page
  deleted, the copy is written from scratch instead, because the document's own file still
  holds what was removed (see "Saving"). How that is done, and what it means for signatures,
  bookmarks and the like, is described under feature 10.
- The copy is made on the engine thread, so the document cannot change while it is written.
- **"Save as…"** (in the read-only banner, see "Saving") ends in the same system screen but is
  a different operation: it always writes the file exactly as it is, all pages, and that file
  then becomes the document being edited. It has to be exact, because the next edit is added
  to the end of that very file and Undo cuts it back.

**Assumptions**
- The chosen location accepts a truncating write (`wt`). Every storage provider that offers
  "create document" does.

**Should be tested**
- The copy equals the document as shown, including edits; the original is unaffected and stays
  the document being edited; saving before the text engine has loaded; a location that fails.
- After something was taken out: the copy does not hold it, the document's own file still
  does, and Undo still works. "Save as…" stays exact.

**Tested today**
- app: `saveCopyWritesTheDocumentWithItsEditsAndStaysOnTheOriginal`,
  `saveCopyBeforeTheTextEngineIsReadyCopiesTheOriginal`,
  `afterSomethingWasTakenOutACopyDoesNotHoldItButTheDocumentsOwnFileStillDoes`,
  `saveAsKeepsTheFileAsItIsSoThatEditingAndUndoCanGoOnInIt`
- engine `HighlightTest.copyToWritesTheCurrentDocument`, and `ExportTest` (see feature 10)
- device: `feature1_saveCopyWritesTheEditedDocumentAndKeepsWorkingOnTheOriginal`,
  `aCopyMadeAfterAPageWasDeletedDoesNotHoldThatPage`,
  `saveCopyAndShareAskWhichPagesAndHandOnOnlyThose` (the button, the question, the system's
  screen coming up with the pages kept in mind and a name that says which they are)
- **Not automated:** choosing a place in the system's "create document" screen (the tests
  open it and leave it again); a destination that fails part-way (the error message path is
  exercised only by code review).

---

## 2. Share

**What it does.** Opens Android's share sheet with the document (including edits) attached.
A document of more than one page is first asked about: **all pages, or only some** (feature
10).

**Decisions**
- What is shared is a copy made as for "Save copy" – the document's own file while nothing
  has been taken out of it, a file written from scratch otherwise – placed in
  `cache/shared/<file name>` and handed out through a `FileProvider` with read permission for
  the receiving app only. The folder is emptied before each share, so at most one shared copy
  exists.
- The shared file keeps the document's own name (characters illegal in file names replaced).
  Some of the pages are called `<name> (pages 3-5).pdf` or `<name> (page 3).pdf`, so that
  whoever receives the file can see that it is not the whole document.

**Assumptions**
- The receiving app reads the file reasonably promptly; the copy is replaced at the next share.

**Should be tested**
- The shared file equals the current document, has the right name and MIME type, and is
  readable through the provider URI; sharing after edits; sharing before the engine is ready;
  sharing some of the pages.

**Tested today**
- app: `shareProducesACopyNamedLikeTheDocument`, `sharingSomePagesNamesTheFileAfterThem`
- device: `feature2_shareHandsOutAReadableCopyOfTheDocument` (reads the bytes back through the
  real `FileProvider` and checks the MIME type),
  `saveCopyAndShareAskWhichPagesAndHandOnOnlyThose` (the button, the question, the file handed
  over for all pages and for one page, the share sheet coming up),
  `aDocumentOfOnePageIsHandedOnWithoutAskingWhichPages`
- **Not automated:** choosing something in the share sheet (the tests open it and leave it
  again), and the receiving app.

---

## 3. Show / hide tools

**What it does.** "Hide" removes the title bar and the tool bar so the pages get the whole
screen. A small round button in the top corner brings them back; so does the Back button.

**Decisions**
- The bars lie on top of the pages rather than beside them. Hiding them therefore does not
  resize or re-render anything, and the page under the reader's eye does not jump.
- One control stays on screen while tools are hidden – otherwise there would be no way back.
- Tools re-appear automatically while a selection is in progress or exists, because the
  selection's actions live in the tool bar.
- The system status bar stays; only the app's own bars hide.

**Should be tested**
- Hide and show; the page position is kept; first and last page can still be scrolled clear of
  the bars in both states; Back restores the tools.

**Tested today**
- app: `toolsCanBeHiddenAndShown`,
  `PdfPagesViewTest.toolbarsThatCoverThePagesMoveTheContentClearOfThem`,
  `PdfPagesViewTest.barsThatOnlyHideOrShowDoNotMoveThePages`
- device: `feature3_toolsCanBeHiddenAndShownAgain`
- **Not automated:** Back-button handling; appearance with gesture vs. three-button navigation.

---

## 4. Zoom in / out

**What it does.** Two fingers pinch the pages larger or smaller, around the spot between the
fingers. Range 0.5× to 8×, where 1× means "page fills the width".

**Decisions**
- **There are no zoom buttons** (since version 1.1; before, two buttons stepped the
  magnification). The owner asked for them to go: everyone who uses a phone pinches, and the
  room in the tool bar is needed for Undo.
- **Double tap does not zoom**, because the README assigns double tap to editing a paragraph.
  Double-tap-and-drag zooming is switched off for the same reason.
- While a gesture is in progress the existing bitmap is scaled; a sharp patch for the visible
  area follows 140 ms after things settle.

**Assumptions**
- The reader can put two fingers on the screen. Who cannot has Android's own magnifier
  (Settings → Accessibility → Magnification), which enlarges any app, though without drawing
  the page again at the larger size.

**Should be tested**
- The limits; the spot between the fingers stays put; text is sharp after settling; taps still
  land on the right text at any zoom; horizontal scrolling when zoomed in; centred when zoomed
  out; a pinch is not mistaken for a tap or a scroll.

**Tested today**
- app `PdfPagesViewTest`: `pinchingZoomsWithinLimitsAndKeepsTheSpotBetweenTheFingersInPlace`,
  `aPinchIsNotATapAndDoesNotScrollAway`, `whenZoomedInTheVisiblePartIsRenderedSharply`,
  `screenPositionsMapBackToPagePositions`
- device: `feature4_pinchingWithTwoFingersZoomsInAndOut` – two fingers sent through Android's
  own touch handling: the page grows around a word, the word stays between the fingers and is
  drawn there, taps then select exactly the words tapped, and pinching the other way stops at
  half the width. It also checks that no zoom button is left.
- **Not automated:** a pinch by real fingers on real glass (uneven movement, a resting palm).

---

## 5. Select → copy, highlight, remove highlight

**What it does.** Tap **Select**, tap the first word, tap the last word *on the same page*. The
text between is selected and the Select button switches itself off. The tool bar then offers
**Copy**, **Highlight**, **Remove highlight** and **Done**. Highlighting and removing are saved
into the file immediately.

**Decisions**
- **Whole words are selected.** A finger cannot reliably hit one letter, and the README
  describes selecting text between two points, not characters.
- **Taps snap to the nearest text**, counting distance along a row far less than across rows:
  a tap in the margin beside a line means that line.
- "Between" means **reading order** (content order, paragraph by paragraph), not a rectangle.
  In a two-column document a selection stays in its column.
- The first tapped word is outlined so it is clear the tap registered, and a line of
  instructions shows what to do next.
- A second tap on a *different* page is ignored with a message, as the README restricts the
  gesture to one page.
- While selecting, a double tap counts as two taps – it does not open the editor.
- **Copy** joins the lines of a paragraph with spaces, re-joins words hyphenated across a line
  break, and separates paragraphs with a line break. Copying keeps the selection.
- **Highlight** writes a standard PDF highlight annotation (yellow `#FFEB3B`, multiply blend)
  with an appearance stream, so other viewers show it. Highlighting text that is already
  highlighted replaces the overlap instead of stacking a second layer.
- **Remove highlight** removes highlighting *from the selected text only*: a longer highlight
  is trimmed or split, not deleted. It also works on highlights made in other apps. Leftovers
  thinner than a character (padding of other apps' highlights) are dropped.
- Other markup (underline, strike-out, squiggly) is displayed but never changed.
- If the document's author disallowed copying, the selection can be shown but Copy explains
  why it does nothing. Encrypted documents cannot be highlighted (see "Saving").

**Assumptions**
- The PDF contains real text. Scanned pages without a text layer have nothing to select, and
  the app says so. Scans *with* an OCR layer can be selected, copied and highlighted.
- Text is written in roughly reading order in the file, which is true of all common producers.
- Right-to-left text is selected geometrically; copied text may come out in visual order.

**Should be tested**
- The gesture: button → tap → tap → selection; button off afterwards; order of taps
  irrelevant; same word twice; taps in empty space; second tap on another page; abandoning.
- Text: across lines, paragraphs, columns; hyphenation; every producer; rotated pages.
- Highlight: appears in other viewers at the right place, including rotated/cropped pages;
  no stacking; survives reopening; original bytes untouched.
- Remove: whole, part, split in the middle; foreign highlights in every quad-point order;
  nothing to remove; other markup untouched.
- A tap is acted on exactly once (see the regression note below).

**Tested today**
- engine `SelectionTest` (11 tests), e.g. `selectsTheTextBetweenTwoPointsInReadingOrder`,
  `theOrderOfTheTwoTapsDoesNotMatter`, `wholeWordsAreSelectedEvenWhenTheTapHitsTheMiddleOfAWord`,
  `aTapInEmptySpaceSnapsToTheNearestText`, `selectionInsideAColumnStaysInThatColumn`,
  `selectionOnRotatedPagesHasBoxesOnTheText`, `wordsBrokenAcrossLinesAreRejoined`,
  `wordsAndPhrasesCanBeFound`
- engine `HighlightTest` (11 tests), e.g.
  `highlightIsWrittenAsAStandardAnnotationAndSurvivesReopening`,
  `highlightingTheSameTextTwiceDoesNotStackHighlights`,
  `removingAHighlightFromPartOfItTrimsIt`,
  `removingAllHighlightedTextDeletesTheAnnotationAndKeepsTheFileValid`,
  `highlightsFromOtherApplicationsAreShownAndCanBeRemoved`,
  `highlightsOnRotatedAndOffsetPagesLandOnTheText`, `highlightsWorkOnEveryFileStructure`
- engine `GeometryTest`: the trimming geometry, including sideways text
- app `DocumentViewModelTest`: `selectButtonThenTwoTapsSelectsTheTextBetweenThemAndSwitchesSelectOff`,
  `twoQuickTapsAreHandledInOrderEvenWhileTheEngineIsStillLoading`,
  `theSecondTapMustBeOnTheSamePage`, `aPageWithoutTextSaysSo`,
  `pressingSelectAgainAbandonsTheSelectionAndATapClearsAFinishedOne`,
  `copyHandsTheSelectedTextToTheScreen`, `highlightIsSavedInstantlyOverTheSameFile`,
  `removeHighlightTrimsAndWithoutAHighlightSaysSo`,
  `aProtectedDocumentCanBeViewedAndSelectedButNotChanged`
- app `PdfPagesViewTest`: `whileSelectingEveryTapCountsImmediatelyAndOnlyOnce`,
  `aDoubleTapWhileSelectingIsTwoTaps`,
  `tapsBetweenPagesGoToTheNearerPageAndTapsBesideAPageAreClamped`
- device: `feature5_selectThenHighlightAndRemoveHighlightAreSavedInTheFile` (real touches,
  clipboard content, tinted pixels on screen, the file on disk), and
  `rotatedPagesAndOtherProducersRenderWithOverlaysInPlace`
- cross-check: every highlighted file – annotation count, position as PDFium maps it, the box
  really tinted and the text under it still dark when rendered.

> **Regression note.** The first on-device run found that a selection vanished right after it
> was made: Android's gesture detector reports a tap immediately *and* confirms it ~300 ms
> later, and the confirmation was treated as a new tap. Guarded by
> `whileSelectingEveryTapCountsImmediatelyAndOnlyOnce`.

---

## 6. Double tap → edit paragraph

**What it does.** With Select off, double-tapping a paragraph opens a small editor holding that
paragraph's text. **Save** replaces the paragraph in the PDF, immediately and in the same file.

**Decisions**
- **The text is really replaced** – removed from the page content and typeset anew – not
  painted over. Copying or searching the edited file finds the new text only.
- **The paragraph is re-set in a bundled font**: Liberation Sans, Serif or Mono, whichever
  matches the original (by name, then by the font's own flags), in the matching bold/italic.
  The editor says which font and size will be used. This is unavoidable in general: PDFs embed
  only the glyphs they use, so the original font usually cannot draw new characters. The
  Liberation fonts have the same character widths as Arial/Helvetica, Times New Roman and
  Courier New, so paragraphs in those very common fonts keep their line breaks.
- **Kept from the original:** position, size, colour, line spacing, alignment (left, centred,
  right, justified), first-line indent or hanging indent, and text direction on rotated pages.
- **Mixed formatting inside a paragraph is not kept**: the new text uses the paragraph's
  dominant font and colour. A bold word in the middle becomes regular.
- **Fitting.** Text wraps at the paragraph's width (a single line may grow to the edge of the
  text column). If it needs more lines than there is room before the next text or the bottom
  margin, the font is scaled down in steps to 60 % at most; only then may it overlap what
  follows. Both cases are reported after saving.
- **Characters the fonts lack** (Chinese, emoji, …) are refused *before* anything is written,
  inside the editor, so the text can be corrected. Liberation covers Latin, Greek and
  Cyrillic; DejaVu Sans supplies many symbols.
- Line breaks typed in the editor are kept; tabs become four spaces.
- Saving unchanged text writes nothing.
- An empty text deletes the paragraph.
- Words hyphenated across lines are shown re-joined in the editor.
- Not editable, each with its own message: text of a scan's OCR layer (invisible text);
  paragraphs containing glyphs the PDF does not map to characters; right-to-left and vertical
  text; anything in an encrypted document.
- Text that cannot be seen (outside the page, or clipped by its form's bounding box) is not
  offered for editing or selection.

**Assumptions**
- What counts as "a paragraph" is inferred from geometry (ARCHITECTURE.md → Reading text).
  It is right for ordinary documents and can be wrong for unusual layouts: a table row may be
  taken as one paragraph, or two separate short lines as one. The editor shows exactly what
  will be replaced, so a wrong guess is visible before saving.
- Decorations drawn separately from the text (underlines, link boxes, coloured backgrounds)
  stay where they were.
- In tagged (accessible) PDFs the new text is not added to the structure tree.

**Should be tested**
- Replacement leaves every other glyph exactly in place – for each text operator, for partial
  operators, in nested and shared forms, with leftover graphics state, on rotated and cropped
  pages, for every font type and producer.
- Typesetting: wrapping, alignment, indent, justification, fitting, overflow, manual breaks.
- Characters: accents, symbols, other alphabets, unsupported ones.
- Repeated edits in one session and across sessions; file size does not balloon.
- The edited paragraph stays in its place in reading order.
- Failure leaves the document exactly as it was.
- The result opens and reads correctly in other PDF software.

**Tested today**
- engine `ParagraphEditTest` (25 tests), e.g.
  `replacesAParagraphAndLeavesEverythingElseExactlyWhereItWas`,
  `everyKindOfTextOperatorCanBeEdited`, `partOfATextOperatorCanBeRemovedWithoutMovingTheRest`,
  `textInsideASharedFormIsEditedOnThisPageOnly`,
  `pagesWithALeftoverCoordinateTransformGetUprightTextInTheRightPlace`,
  `paragraphsOnRotatedPagesKeepTheirPlaceAndDirection`, `justifiedParagraphsAreJustifiedAgain`,
  `aCentredTitleStaysCentredAndARightAlignedLineStaysRightAligned`,
  `longerTextWrapsWithinTheParagraphWidthAndShrinksOnlyWhenItRunsOutOfRoom`,
  `textThatCannotFitIsReportedAsOverflowing`, `aParagraphCanBeDeletedByEmptyingIt`,
  `charactersTheBuiltInFontsLackAreRefusedBeforeAnythingIsChanged`,
  `accentsSymbolsAndOtherAlphabetsAreWritten`,
  `aParagraphCanBeEditedAgainInTheSameSessionAndInALaterOne`,
  `documentsFromOtherProducersCanBeEdited`, `embeddedUnicodeAndType3FontsCanBeEdited`,
  `everyFileStructureCanBeEditedAndSaved`, `aFailedVerificationLeavesTheDocumentAsItWas`,
  `editingAPageDeepInsideALargeDocumentIsQuick`
- engine `TextLayoutTest` (6), `FontBookTest` (4), `ExtractionTest` (paragraph detection per
  producer, clipped and invisible text)
- app: `doubleTapOnAParagraphOffersItForEditingAndSavingRewritesTheFile`,
  `doubleTapWhileSelectingCountsAsATap`,
  `doubleTapAwayFromTextOrOnAScanExplainsWhyNothingOpens`,
  `charactersTheFontsLackAreReportedToTheEditorAndNothingIsWritten`,
  `aLongEditReportsThatTheTextWasShrunkOrOverflows`,
  `PdfPagesViewTest.aDoubleTapIsReportedOnceAndNotAsTaps`,
  `PdfPagesViewTest.anEditedPageIsRenderedAgainWhileTheOldPictureStaysUp`
- device: `feature6_doubleTapOpensTheParagraphEditorAndSavingRewritesTheFile`,
  `feature6_charactersTheFontsLackAreExplainedInTheEditor`,
  `feature6_doubleTapWhereThereIsNoTextDoesNothingHarmful`,
  `aLargeDocumentOpensAndCanBeEditedOnALaterPage`
- cross-check: every edited file – structure (qpdf), new text present and old text gone
  according to PDFium, MuPDF and Poppler, original bytes an untouched prefix, and **rendered
  by PDFium the page is pixel-identical to the original outside the edited paragraph** (other
  pages identical altogether).
- **Not automated:** whether the *new* paragraph looks good (font match, spacing). Renders were
  inspected by eye while building (`tools/cross_validate.py --render`).

---

## Saving ("these edits are saved instantly over the same file")

Applies to every feature that changes the document: 5, 6, 8 and 9.

**Decisions**
- Each edit is written as a PDF incremental update of its own – the file as it was, followed
  by what the edit changed – and then mirrored to the document's real location; where the
  provider allows, only the bytes after the part both files share are written. Details in
  ARCHITECTURE.md → Saving.
- **What an edit removes is still inside the document's own file.** Saving only ever adds to
  the end of the file; nothing that was there is overwritten. That is what makes saving safe
  and Undo exact, but it also means that replaced text, a removed highlight or a deleted page
  can be dug out of that file again with the right tools. **Save copy and Share therefore do
  not pass that file on** once something has been taken out of the document: they write a
  fresh one (feature 10). The file that was opened and is edited in place keeps its history.
- **The file remembers that something was taken out of it.** Each save adds a small private
  note to the end of the file (`/XXLegacySimplePdfs` in the trailer; PDF software ignores
  entries it does not know). It says whether, in this or an earlier session, text was
  replaced, a highlight removed or a page deleted. That is how the app knows when a copy
  must be written from scratch, also for a document that was edited last week. Undo takes
  the note back with the edit it belongs to.
- **Nothing is kept unless it verifies.** After writing, the file must open in Android's own
  PDF implementation with the same page count, and the changed pages must render. After a
  paragraph edit the page is additionally drawn before and after, and **outside the edited
  paragraph the two pictures must be identical**. Otherwise the edit is rolled back and the
  user is told the document was not changed. This costs two small page renders per edit and
  means an edit can be refused on a page where it would have been harmless – the safe side to
  err on with someone's document.
- "Outside the edited paragraph" allows a margin around the old and the new text, because
  letters overhang their boxes (italics, accents, long descenders): 6 points for ordinary
  text, growing with the size of the type (35 % of it) up to 24 points for headlines.
- **Read-only locations** (mail attachments, some downloads): the edit is applied to the app's
  copy, a banner explains that it is not in the original, and "Save as…" stores it in a new
  file that then becomes the document.
- **Encrypted documents are view-only**, even when they open without a password. Writing into
  an encrypted file is easy to get subtly wrong, and the result of getting it wrong is a file
  nothing can open.
- Saving is instant, so there is no "close without saving". **Undo** (feature 7) takes edits
  back instead.

**Assumptions**
- Nobody else changes the file while it is open. If its length is not what the app left, the
  whole file is rewritten with the app's version (last writer wins).

**Should be tested**
- Tail-only writing when possible, full rewrite otherwise, clean failure when impossible.
- Verification failure → rollback → session still usable.
- Every cross-reference flavour (classic table, streams, hybrid/linearised, earlier updates).
- Power loss in the middle of a write.

**Tested today**
- app `DocumentSourceTest` (9 tests): `onlyTheChangedTailIsWrittenWhenTheRemoteCopyIsAsWeLeftIt`,
  `theWholeFileIsWrittenWhenTheRemoteCopyChangedBehindOurBack`,
  `aShorterDocumentLeavesNoLeftoverBytes`, `undoingAnEditCutsTheEndOffAndRewritesNothing`,
  `anEditAfterAnUndoReplacesOnlyWhatFollowsTheSharedPart`,
  `providersWithoutRandomAccessGetAFullRewrite`,
  `aReadOnlyLocationIsDetectedAndWritingToItFailsCleanly`
- app: `aReadOnlyDocumentKeepsEditsInTheAppUntilTheyAreSavedSomewhereElse`,
  `aProviderWithoutRandomAccessGetsTheWholeFileRewritten`
- engine: `aFailedVerificationRollsTheEditBack`, `aFailedVerificationLeavesTheDocumentAsItWas`,
  `everyFileStructureCanBeEditedAndSaved`, `highlightsWorkOnEveryFileStructure`
- app `RenderComparisonTest` (6 tests): the picture comparison itself, including the margin
  for large type
- device: `theSaveVerifierAcceptsACleanEditAndRejectsOneThatChangesSomethingElse` – the real
  verifier with the real renderer, including a change outside the declared area being refused
- device: `theSaveVerifierComparesPagesThatMustStayAsTheyAreAndPagesThatWereCopied` – the
  checks that page operations rely on: a page that moved must look as it did, a page that
  differs or changed size is refused
- device: both feature tests check that the file on disk grew and that its original bytes are
  an untouched prefix.
- device: `aDocumentOpenedThroughAContentUriIsEditedInPlaceThroughItsProvider` – the way
  documents really arrive (a `content://` address with read and write permission): the name
  comes from the provider, the edit is written back through it as an appended tail, and Undo
  cuts that tail off again.
- cross-check: qpdf opens every written file *without recovery* and reports no problems.
- **Not tested:** power loss during a write (the design limits the damage to the appended
  tail, but this has not been exercised); real cloud storage providers.

---

## 7. Undo

**What it does.** The **Undo** button in the tool bar takes back the last change made since
the document was opened: a highlight, a removed highlight, a paragraph edit, a deleted page,
the pages of an added PDF.
Pressing it again takes back the one before, and so on until the document is as it was when it
was opened. A message says what was undone, and the page it happened on is brought into view
if it is not showing.

**Decisions**
- **Undo cuts the file back; it does not "edit in reverse".** Every edit only adds to the end
  of the file (see "Saving"), so taking an edit back means cutting the file off where that edit
  began. There is no separate reverse operation per kind of edit that could be subtly wrong,
  and the result is not *like* the earlier document, it *is* the earlier document: after
  undoing everything the file is byte for byte the file that was opened.
- The user's own file follows in the same way: its end is cut off, nothing else in it is
  written. (Where a storage provider cannot do that, the file is rewritten in full, as for any
  other save.)
- **Only changes made since the document was opened** can be undone. What was done in an
  earlier session – or in another app – is part of the document as it was opened. Closing the
  document, opening another one, or Android ending the app in the background all end the
  session. Reason: only for its own, current changes does the app know exactly where each
  began.
- **There is no redo.** A change that was undone is made again by making it again. One button
  with one meaning suits an app that is meant to be simple; a redo could be added later
  without changing how files are written.
- The button is greyed out when there is nothing to undo and while something is being saved.
- A selection is cleared by an undo: it may refer to text that has just changed.
- In a **read-only document** the changes live in the app's copy only. Undoing all of them
  also removes the "not in the original" banner, because there is then nothing left to save.
- **"Save as…" does not end the session.** The new file is an exact copy, so Undo keeps
  working across it and the new file follows.
- Undo does not ask for confirmation. It only ever returns to a state the document was in a
  moment ago; the cost of a slip is making one change again.

**Assumptions**
- Nobody else changes the file while it is open (as for all saving).
- Storage: the app keeps one working file besides its copy of the original, however many
  edits are made, plus up to two more for the moment a change is being saved or undone.

**Should be tested**
- Each kind of edit undone, alone and in sequence; the bytes after each undo; editing again
  after an undo; undo when there is nothing to undo; undo after a failed edit; edits from
  earlier sessions are out of reach.
- The user's file after each step, for providers with and without random access; read-only
  documents; after "Save as…".
- The screen: the page is drawn again, the highlight disappears, deleted pages reappear, the
  button's state, the page is brought into view.
- Handles from before the undo (a selection, an open paragraph editor) cannot be used after.

**Tested today**
- engine `UndoTest` (6 tests): `undoGoesBackToExactlyTheBytesBeforeEachEdit`,
  `afterAnUndoTheDocumentCanBeEditedAgain`,
  `whatWasSelectedBeforeAnUndoCannotBeUsedAfterwards`, `aFailedEditIsNotSomethingToUndo`,
  `editsMadeBeforeTheDocumentWasOpenedCannotBeUndone`, `undoWorksOnEveryFileStructure`
- engine `PageOperationsTest.pagesCanBeDeletedUntilOneIsLeftAndUndoBringsThemBackOneByOne`
- app `DocumentViewModelTest`: `undoTakesEditsBackOneByOneOnTheScreenAndInTheUsersFile`,
  `afterAnUndoTheNextEditContinuesFromThere`,
  `undoingEverythingInAReadOnlyDocumentLeavesNothingUnsaved`,
  `aReadOnlyDocumentKeepsEditsInTheAppUntilTheyAreSavedSomewhereElse` (undo across
  "Save as…"), `deletingAPageUpdatesTheScreenAndTheUsersFileAndUndoBringsItBack`
- app `DocumentSourceTest`: `undoingAnEditCutsTheEndOffAndRewritesNothing`,
  `anEditAfterAnUndoReplacesOnlyWhatFollowsTheSharedPart`
- device: `undoTakesChangesBackOneByOneUntilTheFileIsWhatItWas` (the button, the bytes of the
  file after each step, the old words and the highlight on the screen),
  `deleteThisPageRemovesThePageOnTheScreenAndUndoBringsItBack`,
  `aDocumentOpenedThroughAContentUriIsEditedInPlaceThroughItsProvider` (undo through another
  app's provider)
- cross-check: the files the undo tests end with are checked like every other written file.
- **Not automated:** power loss while the end of the user's file is being cut off; real cloud
  storage providers.

---

## 8. Delete this page

**What it does.** The menu (⋮) has **Delete this page**. It asks "Delete page 4?" and then
removes the page the title bar names. The message that follows offers **Undo**.

**Decisions**
- **It asks first.** A page is a lot to lose to a slip of the finger, and the question names
  the page number, so there is no doubt which page is meant. Undo is the second safety net.
- **"This page" is the page that takes up most of the screen**, the one the title bar names
  (see "Opening and viewing").
- **What goes by page numbers waits until the pages are at rest.** While a page is being
  deleted, added or brought back by Undo, the screen still shows the old numbering for a
  moment. "Delete this page", "Add a PDF after this page" and the question which pages to
  save or share are therefore not started in that moment but right after it, when "page 4"
  means on the screen what it means in the file. The tap is not lost; the reader notices at
  most a short wait.
- **The only page of a document cannot be deleted.** A PDF without pages is not a PDF. The app
  says so instead of asking.
- **What pointed at the page is tidied up**, so that other PDF software is not led astray:
  - bookmarks that led to the page are removed – but one that still has sub-entries leading
    elsewhere stays, as a heading;
  - links on other pages that jumped to the page stay where they are but no longer do
    anything (better than jumping to the wrong page);
  - "open the document at this page" is dropped if it named the page;
  - form fields that were only shown on the page leave the form (also from its calculation
    order), so that a form cannot require an entry nobody can make; a field that is also shown
    on another page stays;
  - page numbering defined in the document ("i, ii, 1, 2 …") stays continuous: the pages after
    the gap move up, each range of numbering keeps its style.
- **Highlights, notes and everything else on the page go with it**; other pages keep theirs.
- **Verified like every edit.** Before the deletion counts, Android's renderer must open the
  new file, find one page fewer, and draw the pages on both sides of the gap and the first and
  last page **exactly as before**. Otherwise nothing is changed.
- **The page is taken out of the document, not scrubbed from the document's own file.** Like
  every edit, the deletion is added to the end of the file. PDF software no longer shows the
  page, counts it or finds its text – but its data is still in the earlier part of the file
  and can be recovered by someone who goes looking. This is how the app keeps saving safe and
  Undo exact (see "Saving"). **To hand the document on without the page, use Save copy or
  Share:** since version 1.1 they write a new file that does not contain it (feature 10).
  The file that was opened – in the Downloads folder, say – still does, so that one should
  not be passed on by other means (a file manager, as an e-mail attachment) when the page
  was confidential.
- **A form's second description of itself is dropped** (XFA; rare, from older form software).
  It describes all pages of the form once more, in another format, and viewers that prefer it
  would go on showing the deleted page. The ordinary form stays and works.
- Protected (encrypted) documents are view-only here as everywhere.
- A document whose page list the engine and Android's renderer read differently (a damaged
  file) is not touched: page commands go by page number, and the two must agree on what
  "page 4" is.

**Assumptions**
- Other software treats a page that is no longer in the page list as gone. The four
  independent implementations of the cross-check do.
- In tagged (accessible) PDFs the entries of the structure tree that describe the deleted
  page are left in place in the document's own file. They refer to a page that is no longer
  listed; readers skip them. (A copy written from scratch leaves the structure tree out, see
  feature 10.)

**Should be tested**
- Any page: first, last, middle, the only page of its branch of the page list, pages with
  inherited size or rotation; down to one page and no further; every file structure; a large
  document.
- What pointed at the page: bookmarks (with and without sub-entries, folded, by name, through
  an action), links (also ones written directly into the page's list), the open action, form
  fields (on one page, on several, grouped), numbering.
- The other pages: content, size, rotation, highlights, order – unchanged.
- Refusals: last page, protected document, verification failure (document untouched).
- The app: the page on the screen is the one that goes; the screen afterwards (pages, their
  sizes, the title bar, fresh pictures); the user's file; undo; the question and the message.
- The result in other PDF software.

**Tested today**
- engine `PageOperationsTest` (10 tests): `deletingAPageRemovesExactlyThatPage`,
  `aBookmarkWithSubEntriesThatStillLeadSomewhereStaysAsAHeading`,
  `formFieldsThatWereOnlyOnADeletedPageLeaveTheForm`, `anyPageCanBeDeleted`,
  `pagesCanBeDeletedUntilOneIsLeftAndUndoBringsThemBackOneByOne`,
  `aDeletedPageTakesItsHighlightsAlongAndTheOthersKeepTheirs`,
  `deletingIsRefusedWhereItIsNotPossible`,
  `aDeletionThatFailsVerificationLeavesTheDocumentAsItWas`,
  `pagesCanBeDeletedFromEveryFileStructure`, `aPageInTheMiddleOfALargeDocumentCanBeDeleted`
- app `DocumentViewModelTest`: `deletingAPageUpdatesTheScreenAndTheUsersFileAndUndoBringsItBack`,
  `pagesCanBeDeletedDownToOneButNotFurther`, `pagesOfAProtectedDocumentCannotBeDeleted`,
  `whenRendererAndEngineDisagreeAboutThePagesNoPageIsDeleted`
- app `PdfPagesViewTest`: `theCurrentPageIsTheOneThatFillsMostOfTheScreen`,
  `whenPagesAreRemovedTheRestIsLaidOutAgainAndOldPicturesAreNotReused`
- device: `deleteThisPageRemovesThePageOnTheScreenAndUndoBringsItBack` (menu, question,
  message, title bar, the file, the next page drawn in its place, Undo by button and from the
  message), `theOnlyPageOfADocumentCannotBeDeleted`,
  `theSaveVerifierComparesPagesThatMustStayAsTheyAreAndPagesThatWereCopied`,
  `aboutShowsTheVersionAndTheOpenSourceLicences` (no page commands without a document),
  `whatGoesByPageNumbersWaitsUntilAChangeToThePagesIsSaved` (Share tapped while a page is
  being deleted, "Delete this page" chosen while Undo is bringing one back: each question
  comes afterwards and speaks of the pages there are then)
- cross-check: for every file with a page deleted – qpdf finds no problems; PDFium, MuPDF and
  Poppler agree on the page count and the text of each page; **PDFium draws every remaining
  page pixel for pixel like the page it was before**; page sizes, page numbering, bookmarks
  (titles, nesting and targets, by MuPDF and by PDFium), links and form fields are as
  expected.
- **Not automated:** how screen readers treat the leftover structure-tree entries; a form
  shown from its XFA description by a viewer that supports it (the tests check that the
  description is gone, with `extras.pdf`).

---

## 9. Add a PDF after this page

**What it does.** The menu (⋮) has **Add a PDF after this page…**. The system's file screen
opens; the PDF chosen there is added to the document, all its pages, behind the page the title
bar names. The first new page is brought into view, and a message says "Added 3 pages after
page 2" and offers **Undo**.

**Decisions**
- **All pages of the other PDF, behind the page on the screen** – what was asked for. To add
  a PDF at the end, go to the last page first. To add only some of its pages, add all and
  delete the others, or first save those pages as a file of their own (feature 10). Putting
  pages *before* page 1 is not offered.
- **"This page" is the page the title bar named when the menu entry was chosen**, not the
  page showing when the file screen closes. The app remembers it while that screen is open –
  also when Android ends the app in the meantime, which it may do when memory is short. The
  chosen file is then added once the document is open again. (If a change to the pages was
  still being saved when the entry was chosen, the file screen opens when that is through;
  see "Delete this page".)
- **The pages are copied into the document.** The other file is only read; it can be moved or
  deleted afterwards. A document can also be added to itself.
- **What comes with the pages** is what is part of them: text, pictures and fonts; their size
  and rotation, also where the other document set these for all pages at once; highlights,
  notes and stamps; links from one added page to another (a link "to the place called
  *chapter2*" becomes an ordinary link to that page); form fields with what was typed into
  them; and layers in the state they are in, so that what was hidden stays hidden.
- **An added page looks as it did where it came from, whatever its new neighbours do.** A
  PDF can say once, for a whole group of pages, "turned by a quarter", "cut down to this
  window" or "drawn with these fonts". A page put into such a group would start doing the
  same. So an added page that does not say these things itself is made to say them: upright,
  whole, with nothing but its own fonts.
- **Form fields join the document's form.** A field whose name is already taken is renamed
  ("name (2)"), because two fields with one name are one field with one value – typing into
  one would change the other.
- **What stays behind** is what describes the other document as a whole: its bookmarks, its
  attachments, its description for screen readers (structure tree), its scripts, its title
  and author, its own page numbering, and the order in which a form calculates its fields.
- **Page numbering of the receiving document** (where it defines one: "i, ii, 1, 2 …") stays
  with its pages. The added pages continue the numbering of the page they were put behind.
  Bookmarks and links of the receiving document still lead to the pages they led to.
- **Digital signatures are not carried over; what they look like on the page is.** A
  signature vouches for the bytes of the file it was made in. In another file it could only
  ever be reported as broken, which is worse than its not being there. A signed document can
  *receive* pages: its signature is left as it is, and a viewer will say, correctly, that the
  document was changed after signing.
- **Protected PDFs cannot be added**, also those that open without a password. Their author
  restricted what may be done with them, and taking them apart is not for this app to decide.
  Nothing can be added *to* a protected document either (view-only, as everywhere).
- **Verified like every edit.** Before the pages count as added, Android's renderer must open
  the new file and find the right number of pages; the first page, the last page and the
  pages on either side of the new ones must look **exactly as before**; and the new pages
  must look **exactly like the pages of the other file** (all of them up to eight; of more,
  eight spread evenly from the first to the last). Otherwise nothing is changed.
- **One Undo takes all added pages out again**, and the file is byte for byte what it was.
- **The app says again what it cannot show**, if the added pages bring something of a kind
  the document did not have before (a filled-in form field, a stamp; see "Opening and
  viewing"). Each kind is mentioned once per document.
- If the file says at its start that it is, for example, PDF 1.4 and the added pages need
  1.7, the document says so in its catalog – the first line of a file cannot be changed by
  adding to its end.

**Assumptions**
- The device has cache space for a copy of the other PDF while it is being added
  (`incoming.pdf` in the document's working folder, deleted afterwards), and for the document
  growing by about the other PDF's size.
- Nothing is merged between the two documents: a font that both contain is in the file twice.
- In a tagged (accessible) document the added pages have no description for screen readers.
- Scripts of the other document do not come along, so a form that calculates totals with
  them no longer does on the added pages. The values it showed are kept.
- Layers of the same name in both documents stay two layers, each with its own state.

**Should be tested**
- Behind the first, a middle and the last page; every kind of file as the source and as the
  receiving document; a long document; a document added to itself; pages whose size, rotation
  or resources are inherited – in the other document, and in the place they are put; a page
  the source lists twice.
- What comes along (links, form fields and their values, renamed fields, layers, annotations)
  and what stays behind (bookmarks, attachments, structure, private data, signatures).
- The receiving document: its pages, numbering, bookmarks, links and form are as before.
- Added pages can be selected, highlighted, edited and deleted like any other.
- Undo: the bytes, the page shown afterwards; edits made to the added pages are undone first.
- Refusals with the document untouched: not a PDF, an empty file, a PDF without pages, a
  protected source, a protected receiving document, verification failure, a document whose
  pages the engine and the renderer count differently.
- The app: the page is the one named when the menu entry was chosen; the file screen left
  without a choice; the choice arriving while the document is still being re-opened; the
  screen afterwards (pages, sizes, title bar, the new page drawn); the user's file; the
  notice for content that cannot be shown.
- The result in other PDF software.

**Tested today**
- engine `PageInsertTest` (18 tests): `allPagesOfTheOtherDocumentArePutBehindTheChosenPage`,
  `pagesCanBeAddedBehindTheLastPageAndInTheMiddle`, `everyKindOfDocumentCanBeAdded`,
  `pagesCanBeAddedToEveryKindOfDocument`, `aLongDocumentCanBeAdded`,
  `aDocumentCanBeAddedToItself`, `addedPagesCanBeEditedLikeAnyOther`,
  `addedPagesDoNotTakeOnWhatTheirNewPlaceSetsForItsPages`,
  `aPageTheOtherDocumentListsTwiceBecomesTwoPages`,
  `pageLabelsAndBookmarksOfTheReceivingDocumentStayWithTheirPages`,
  `formFieldsOfAddedPagesBecomePartOfTheForm`, `aFieldWhoseNameIsTakenIsRenamed`,
  `whatIsHiddenOnALayerStaysHidden`, `whatDescribesTheOtherDocumentAsAWholeStaysBehind`,
  `aDigitalSignatureIsNotCarriedOverButWhatItLooksLikeIs`,
  `aDocumentThatCannotBeUsedIsRefusedAndNothingHappens`,
  `nothingCanBeAddedToAProtectedDocument`, `pagesThatFailVerificationAreNotKept`
- app `DocumentViewModelTest`: `aPdfIsAddedBehindAPageAndUndoTakesItOutAgain`,
  `whatAnAddedPdfHoldsThatCannotBeShownIsNamedOnce`,
  `aFileThatCannotBeAddedIsExplainedAndNothingChanges`,
  `nothingCanBeAddedToAProtectedDocument`,
  `whenRendererAndEngineDisagreeAboutThePagesNothingIsAdded`,
  `whatWasChosenWhileTheDocumentWasStillComingBackIsDealtWithOnceItIsThere`
- app `PdfPagesViewTest.whenPagesAreRemovedTheRestIsLaidOutAgainAndOldPicturesAreNotReused`
  (the page view after the list of pages changed)
- device: `addAPdfAfterThisPagePutsItsPagesBehindThePageOnTheScreenAndUndoTakesThemOut` (the
  menu entry, the system's file screen coming up with the page kept in mind, the message, the
  title bar, the file on the device, the new page drawn in its own size, a highlight on it,
  Undo twice back to the bytes that were opened),
  `theSaveVerifierComparesPagesThatMustStayAsTheyAreAndPagesThatWereCopied` (the real
  renderer comparing a copied page with its source), `aboutShowsTheVersionAndTheOpenSourceLicences`
  (no page commands without a document)
- cross-check: for every file with pages added – qpdf finds no problems; the original file is
  an untouched prefix; PDFium, MuPDF and Poppler agree on the page count and the text of each
  page; **PDFium draws every earlier page pixel for pixel as before and every added page
  pixel for pixel like the page of the other file**; page numbering, bookmarks, links, form
  fields, layers (their names and whether they are shown, by MuPDF and from the file by
  qpdf) and attachments are as expected; words that belong to what stayed behind are nowhere
  in what was added.
- **Not automated:** choosing a file in the system's file screen. Where the device has one,
  the test opens it and leaves it again, and then hands the app a choice the way that screen
  would; the emulator images for Android 14 and 16 are slimmed-down ones without file
  screens, and there the test checks that the app says so ("No app is available for this").
  Also not automated: return after Android ended the app while the file screen was open (the
  code that waits for the document is tested, the ending itself is not); real cloud storage
  providers as the source.

> **Regression note.** Found while this section was being written, by asking what the tests
> did not cover: pages added to a document whose page list sets a rotation or a crop for all
> its pages came out rotated and cropped too. The save check caught it – the new pages did not
> look like the pages they were copied from, so the edit was refused – which made the feature
> useless on such documents rather than harmful. Guarded by
> `addedPagesDoNotTakeOnWhatTheirNewPlaceSetsForItsPages`, which fails without the fix.

---

## 10. Only some pages, and copies that hold nothing else

Two things that belong together: handing on pages X to Y, and making sure that a file handed
on holds only what was meant to be handed on.

**What it does.** For a document of more than one page, **Save copy** and **Share** first ask
which pages:

- **All pages (n)** – chosen unless something else is;
- **Only these pages**, *From page* … *To page* … – both start out as the page on the screen,
  so one tap gives "just this page".

Tapping or typing in a page number chooses "Only these pages"; so does activating one of the
fields with a screen reader or a keyboard. Numbers that do not make a range (no number, zero,
beyond the last page, the first larger than the second) are explained under the fields and
the question stays open. A line at the bottom says what the copy will hold. The question
stays open when the phone is turned, and scrolls where the screen is too low to show all of
it (a phone held sideways with the keyboard up). A document of one page is not asked about.

**Decisions**
- **The question is asked every time**, with "All pages" as the answer, rather than adding a
  second pair of buttons ("Save pages…", "Share pages…"): the tool bar stays as it is, and
  handing on the whole document costs one more tap.
- **The question is asked when the pages are at rest** (see "Delete this page"): tapped while
  a page is being deleted or added, Share and Save copy ask a moment later, with the page
  count and the page numbers that are then true. Handing on the wrong pages is the mistake
  this feature must not make.
- **The pages are those between two page numbers**, as asked for ("from pages X to Y"). Lists
  such as "1, 3, 7-9" are not offered. Pages that are not next to each other can be handed
  on by making a copy, opening it and deleting pages there.
- **A range naming every page is the whole document.**
- **The document itself is not changed** by a copy of some of its pages; nothing is to undo.
- **Names say what is inside:** `report (pages 3-5).pdf`, `report (page 3).pdf`,
  `report (copy).pdf`.
- **A copy holds what its pages show now, and nothing else.** There are two ways a copy is
  made, and the app chooses:
  - *the file as it is*, byte for byte – when all pages are wanted and nothing was ever taken
    out of the document by this app. Digital signatures in it stay valid;
  - *written from scratch* – for some of the pages, and for all pages once text was replaced,
    a highlight removed or a page deleted (in this session or an earlier one; see "Saving"
    for how the file remembers). Only what can be reached from the pages that are wanted is
    written; the file has no history. **Digital signatures in a file written from scratch are
    no longer valid**, because it is another file than the one that was signed.
- Undoing everything that was taken out makes the document's own file fit to hand on again,
  and it is handed on as it is.
- **What goes with pages that are left out** (deleted pages, and pages outside the range):
  - bookmarks and links that led to them, the "open at this page" setting, and form fields
    that were only on them – as for "Delete this page";
  - names for places on them;
  - their pictures, also where the document keeps one list of pictures for all pages (many
    invoice and report programs do): each remaining page keeps only the pictures it draws;
  - what describes the document as a whole and cannot be divided by page: the description
    for screen readers (it contains texts, such as descriptions of pictures) and article
    threads, when they refer to a page that is left out; and always the private data that the
    program which made the file stored in it, because nobody else can tell what it holds.
- **A range of pages is a document of its own:** the attachments of the whole document do not
  go with it, and it gets an identifier of its own. Where the document defines page numbers
  of its own ("i, ii, 1, 2 …"), the numbering closes up as it does after a deletion: each
  style of numbering begins at its first number again, so pages "7, 8" of the document are
  pages "1, 2" of the copy. (The numbers printed on the pages are part of their content and
  stay what they are.) A copy of all pages keeps the attachments.
- **A protected (encrypted) document can only be handed on whole**, as the file it is. It is
  never rewritten by this app; asking for some of its pages is answered with a message.
- **Verified before it is handed out.** A file written from scratch must open in Android's
  renderer with the right number of pages, and its pages must look **exactly like the pages
  they are** in the document: every page whose list of pictures was shortened (up to eight),
  and eight more spread evenly from the first to the last. Otherwise no file is handed out
  and a message says so.
- **"Save as…" is not a copy in this sense** (see feature 1): it stays exact, history
  included, because editing goes on in that file.
- If the pages cannot be told apart reliably (the engine and the renderer count them
  differently – a damaged file), a range is refused; the whole document can still be handed
  on.

**Assumptions – what may still travel in a file written from scratch**
- **Fonts, colour definitions, patterns and shadings on a list that pages share** are not
  sorted out per page, only pictures are. A page that is left out can thus leave a font
  behind that only it used – a set of letter shapes, not its text.
- **Pictures stay on a page's list when it is not certain what the page draws**: when
  something on the page (a pattern, a special kind of font, a note's appearance, a
  transparency mask) draws with the page's list instead of one of its own, or names its
  picture in an unusual way. Leaving a picture out that is needed would damage the page;
  that is the worse mistake.
- **Lists that drawings inside a page name for themselves** (a letterhead drawn as a "form")
  are left as they are.
- **Documents edited with version 1.0 of this app** carry no note that something was taken
  out. All their pages are handed on as the file is, as version 1.0 did. Some of their pages
  are written from scratch like any others.
- **What other programs took out** before the document came to this app is not known to it.
  A copy of all pages is then the file as it is, with whatever history it has; a copy of
  some pages is written from scratch and has none.
- **The document's own file keeps its history** (see "Saving"). Only Save copy and Share
  produce a file without it.
- The title, author and other properties of the document go into every copy, also of one
  page.

**Should be tested**
- The question: not asked for one page; the default; the fields start at the page on the
  screen; choosing by tapping or typing; every kind of wrong entry; a range naming all pages;
  the name suggested and the name of the shared file; turning the phone with the question
  open.
- A whole document nothing was taken from is the file itself; after each kind of removal it
  is not, and holds none of what was removed – as bytes, packed or unpacked, and as text any
  viewer can find; after undoing the removal it is the file itself again; adding (highlights,
  pages) does not count as taking out.
- Removals of an earlier session count as well.
- Ranges: first page, last page, a middle run, one page; pages that inherit size, rotation
  and resources; every kind of file; a long document; nothing of the other pages is in the
  file, wherever a PDF can refer to a page from.
- Pictures on shared lists: taken off when the page does not draw them, kept when it does,
  left alone when uncertain.
- What stays: the pages' content, size, rotation, highlights, links among them, bookmarks to
  them, form fields on them; page numbering.
- Refusals: a range of a protected document; an impossible range; verification failure (no
  file left behind); a document whose pages cannot be told apart.
- The document afterwards: unchanged, can be edited and undone.
- The result in other PDF software, including that it is one clean file without history.

**Tested today**
- engine `ExportTest` (17 tests): `aDocumentFromWhichNothingWasTakenIsCopiedByteForByte`,
  `addingToADocumentTakesNothingOutOfIt`, `afterAParagraphWasEditedTheCopyDoesNotHoldItsOldWording`,
  `afterAHighlightWasRemovedTheCopyDoesNotHoldIt`, `afterAPageWasDeletedTheCopyHoldsNothingOfIt`,
  `aPictureOfADeletedPageDoesNotStayOnAListAllPagesShare`,
  `aPageDeletedInAnEarlierSessionIsLeftOutAsWell`,
  `whenEverythingTakenOutIsBackTheFileItselfIsHandedOnAgain`, `aRangeOfPagesIsADocumentOfItsOwn`,
  `rangesOfADocumentWhosePagesInheritFromThePageTree`, `everyKindOfDocumentCanBeWrittenFromScratch`,
  `aRangeOfALongDocument`, `aPoolOfPicturesIsLeftAloneWhenItIsNotCertainWhatAPageUses`,
  `aProtectedDocumentCanOnlyBeHandedOnWhole`, `aRangeThatDoesNotExistIsAMistakeOfTheCaller`,
  `aCopyThatFailsVerificationIsNotHandedOut`, `theDocumentCanBeEditedAndUndoneAfterACopyWasMade`
- "Is it really gone" is asked strictly in these tests: a word must not be in the file's
  bytes, not in any of its data streams after unpacking them (whether or not anything still
  refers to them), and not in any object the PDF library can reach, as plain text or as
  UTF-16. The same helper must *find* the word in the document's own file, which shows that
  it would notice.
- app `PageRangeTest` (3 tests): `twoPageNumbersInOrderWithinTheDocumentAreARange`,
  `anythingElseIsNotARange`, `aCopyIsNamedAfterTheDocumentAndThePagesItHolds`
- app `DocumentViewModelTest`: `aCopyOfSomePagesHoldsThosePagesAndNothingOfTheOthers`,
  `afterSomethingWasTakenOutACopyDoesNotHoldItButTheDocumentsOwnFileStillDoes`,
  `saveAsKeepsTheFileAsItIsSoThatEditingAndUndoCanGoOnInIt`,
  `sharingSomePagesNamesTheFileAfterThem`, `whenSomePagesCannotBeTakenOutTheReasonIsGiven`
- device: `saveCopyAndShareAskWhichPagesAndHandOnOnlyThose` (the question for both buttons,
  its default, a wrong entry explained, the pages and the suggested name kept in mind while
  the system's screen is open, the files written for a range, for all pages and for the page
  on the screen, opened again on the device), `aDocumentOfOnePageIsHandedOnWithoutAskingWhichPages`,
  `aCopyMadeAfterAPageWasDeletedDoesNotHoldThatPage` (with the real renderer as the verifier;
  Undo afterwards), `whatGoesByPageNumbersWaitsUntilAChangeToThePagesIsSaved`. The first of
  these also turns the phone on its side with the question open: the question is still
  there, a wrong entry is explained after scrolling to it, and a range is shared from there.
- cross-check: every file written from scratch – qpdf finds no problems and **one revision
  only** (one cross-reference table, no note, no leftover trailer entries); PDFium, MuPDF and
  Poppler agree on the page count and the text of each page; PDFium draws every page pixel
  for pixel like the page it is in the document; page sizes, numbering, bookmarks, links,
  form fields, attachments and whether the file is tagged are as expected; and **the words
  of what was left out are nowhere**: not in the bytes, not in any stream qpdf or MuPDF can
  unpack (including objects nothing refers to), not in the text PDFium, MuPDF or Poppler
  show for any page.
- **Not automated:** the page numbers chosen with a screen reader (the code path is the
  click on a field; it was not driven by TalkBack); whether a signature in a byte-for-byte
  copy still verifies in signing software (the bytes are equal, which is what a signature
  needs; no real signature is among the fixtures); files from programs that keep page
  content in places PDF does not define.

---

## About and open-source licences

Not one of the numbered features; it is there because the app contains other people's work.

**What it does.** The menu's **About** shows the app's name and version and what it is built
with. **Open-source licences** opens the full licence texts of every library and font inside
the app.

**Decisions**
- The licences are shown **in the app**, not only shipped as files inside it. The Apache
  licence (PDF library, AndroidX, Kotlin) asks that recipients are given a copy, and the Open
  Font License asks that the font licence can be "easily viewed by the user".
- The texts are kept **verbatim** in the repository: `app/src/main/assets/licenses/
  THIRD_PARTY_NOTICES.txt` (assembled from the `LICENSE` and `NOTICE` files inside the Apache
  PDFBox and FontBox 2.0.27 jars) and `pdfcore/src/main/assets/fonts/LICENSE.txt` beside the
  fonts.
- Bouncy Castle, which the PDF library would normally bring along, is **not in the app** (see
  BUILD_AND_RELEASE.md → Size), so its licence is not listed. A test guards the exclusion.
- For display the hard line breaks inside paragraphs are removed (`OpenSourceNotices.reflow`),
  because text wrapped at 78 columns breaks a second time on a phone. No word is changed.
- A test fails when a library is added to the build without being added to the notices.

**Assumptions**
- The list is maintained by hand when dependencies change (the test above is the reminder).
- Libraries pulled in indirectly by AndroidX and Kotlin are under the same Apache licence as
  their parents.

**Should be tested**
- Every component in the app is named with its licence; reflowing changes no word; the screen
  opens from the menu and shows the text; a new dependency cannot be added unnoticed.

**Tested today**
- app `OpenSourceNoticesTest` (6 tests): `wrappedLinesAreJoinedAndShortLinesKeepTheirBreak`,
  `copyrightStatementsAndDifferentlyIndentedLinesAreNeverRunTogether`,
  `reflowingTheRealLicencesChangesNoWord`, `everyComponentInTheAppIsNamedWithItsLicence`,
  `everyLibraryTheBuildShipsIsCoveredByTheNotices`,
  `theOneLibraryThatIsLeftOutOnPurposeIsStillLeftOut`
- device: `aboutShowsTheVersionAndTheOpenSourceLicences`
- **Not automated:** whether the list of *indirect* dependencies is complete.
