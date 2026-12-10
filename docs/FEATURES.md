# Features

For each feature: what it does, the decisions and assumptions behind it, what ought to be
tested, and what is tested today. Test names are given so they can be found with a search.
How to run the tests is in [TESTING.md](TESTING.md).

Features 1 to 6 are the original specification (see the README). Those from 7 on were asked for
afterwards: 7 to 11 came with version 1.1, 12 and 13 with version 1.2.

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
- **A working copy is removed by the document it belongs to, when that is closed – and by
  nobody else while the app runs.** What an earlier run left behind (Android ended the app
  with a document open) is removed when the next document is opened. Working copies made in
  the current run are left alone then, whoever made them: one of them may belong to another
  screen of the app (`DocumentViewModel.cleanOldWorkDirs`).
- The app requests **no permissions**. It only ever sees files the user picks or another app
  hands over, and it never goes online. (The one web link it has, in About, is handed to the
  browser when it is tapped.)
- One document at a time (`singleTask`). Opening another replaces the current one; nothing is
  lost because edits are saved as they are made.
- **"Page x" is the page that takes up most of the screen** – not the page whose top edge is
  showing. With the end of one page and most of the next in view, it is the next. This is the
  page the title bar names and the page "Delete this page" means, so the two can never
  disagree.
- Page sizes are measured in the background; until then every page is assumed to be the size of
  the first. For the usual uniform document nothing moves.
- **Nothing that was worked out for the size a page was assumed to have outlives that
  assumption.** Pages are drawn as soon as a document is open, so a page can be drawn – or be
  on its way – before it has been measured. When it turns out to have another size, its
  picture is thrown away and made again, and so are the sharp patches of a zoomed-in view,
  which are remembered by where they lie in the strip of pages (`PdfPagesView.
  onPageSizesChanged`). Kept and stretched into the page's real shape, the picture would show
  the page squeezed and cut off, with highlights beside the words. The same goes for the
  ratio between the renderer's and the engine's measure of a page, which converts taps and
  highlights where the two count a page in different units (a PDF can state a `UserUnit`):
  it is worked out afresh each time it is needed, and only from a measured size – until
  then it is 1 (`DocumentViewModel.ratio`).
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
  underlines and strike-outs are drawn by the app itself and are always shown – and, from
  version 1.2, so are the tick boxes and option buttons of a form (feature 12): a form whose
  only fields are those opens without the notice.
- **A page that is to be shown turned is drawn turned on every Android version.** A page can
  say that it is displayed turned by a quarter or half (a scan fed in sideways, a landscape
  slide), and its boxes need not begin where its coordinates begin. Android 7's renderer takes
  both into account when asked for a whole page – and forgets both when asked for a part of
  one, which is how the app asks. There the app tells the renderer what it left out
  (`TurnedPages`), reading how each page is turned and cut from the file with the engine
  (`PageFrames`). Whether a device needs this is found out by trying, once per run, with a
  tiny turned page the app carries in code – not looked up by Android version.
- **Nothing is backed up or moved to a new phone** (`allowBackup="false"` plus
  `res/xml/data_extraction_rules.xml` for Android 12+). The app's storage holds working copies
  of the user's documents, which are private, and links to recent documents, which only work
  on the device they were made on.

**Assumptions**
- The device has enough free cache space for a copy of the document (two after the first edit).
- **Android keeps to one screen for this app** (`singleTask`), with one exception that is
  known: a request to view a PDF that also asks for the app's screens to be cleared away
  first. On Android 7 the screen that is about to go is handed that request too and begins
  to open the document, while the new screen opens it as well; for a moment there are two.
  Nothing in the app relies on there being only one: each screen has its own document and
  its own working copy. Seen on the Android 7 emulator, in the log of a test that opened
  documents that way; what newer versions do in that case has not been looked into.
- A working copy that the app could not remove when its document was closed (the app was
  ended first) stays until a document is opened in a later run. That can be as large as the
  document, twice over; Android may clear the app's cache itself when the device runs short.
- What the renderer draws is **measured on the device**, not looked up by Android version –
  the renderer is a system component that is updated on its own. Once per run the app renders
  a tiny PDF it carries in code (`AnnotationProbe`: six black squares on a white page, each
  square a different type of annotation) and sees which squares come out. On the emulators
  used for testing, Android 7 and 14 draw none and Android 16 draws form fields only. A device
  test compares the measurement with what is really on the screen for a real document.
- The app only detects that such annotations exist (`PdfSession.otherAnnotationKinds`); it
  does not draw them. The one exception, from version 1.2, are the tick boxes and option
  buttons of a form, which the app draws where the renderer leaves them out (feature 12).
  Drawing the others itself – typed text, stamps, notes – is possible future work.
- Password-protected PDFs are not supported yet and are reported as such. So are PDFs
  encrypted for the holder of a certificate.
- The engine and the device's renderer mean the same by "the page as displayed": the crop box
  cut to the media box, turned by `/Rotate` in quarter turns. For everything a valid PDF can
  say they do; a device test compares the two for every kind of turned and cut page in the
  fixtures. Where the renderer has to be told (Android 7) and the engine cannot read a
  document at all, the pages of that document are drawn as the renderer draws them left to
  itself: a turned page not turned. Such a document cannot be selected from or edited either.
- Android 7.1 has the renderer of 7.0 and is covered by the same measurement on the device,
  but the suite has only been run on 7.0.
- In the moment before a page has been measured, a tap on it is taken for the right spot as
  long as renderer and engine count the page in the same units – which they do unless the PDF
  states a `UserUnit` and the device's renderer goes by it. No such document has been seen;
  the tests imitate one with a renderer that counts every page twice as large.
- **Screen readers:** the bars, buttons, dialogs and messages are labelled, but the pages
  themselves are pictures to TalkBack – the text on them is not read out. Selecting by tapping
  words needs sight.

**Should be tested**
- Opening from each entry point; a file that is not a PDF; an empty file; a password-protected
  file; a very large file; pages of mixed size and rotation; turning the phone; process death
  and return.
- Rendering is correct and sharp at every zoom level; memory stays bounded on long documents.
- A page looks the same whether the renderer is asked for all of it or for a part: turned
  pages in every direction, with and without a crop box, boxes that do not begin at the
  origin, sizes that are not whole points.
- A page that is drawn before it has been measured (the two race when a document opens, and
  a page can be of another size than the first): its picture, a picture still on its way and
  the sharp patches are made again for its real shape; nothing is thrown away when nothing
  turned out different; what is tapped on the page is taken for the right spot, and a
  highlight is stored on the words it is shown on, before the page has been measured and
  after. The same where the renderer counts a page in other units than the engine.
- Working copies: gone when their document is closed or replaced; what an earlier run left
  behind is removed; a document keeps its working copy – and goes on saving – when another
  screen of the app opens a document, whichever of the two opens first.

**Tested today**
- engine `ExtractionTest`: `basicDocumentIsSegmentedIntoItsParagraphs`,
  `pageRotationAndBoxesGiveTheDisplayedSize`, `structuralVariantsOpen`,
  `somethingThatIsNotAPdfIsRejectedCleanly`, `passwordProtectedDocumentAsksForPassword`,
  `aCertificateEncryptedPdfIsRefusedCleanlyAndTheEngineCarriesOn`,
  `aLargeDocumentOpensAndAnyPageCanBeRead`
- app `DocumentViewModelTest`: `openingADocumentShowsItAndThenMakesTextToolsAvailable`,
  `pagesOfDifferentSizesAreMeasuredInTheBackground`, `aFileThatIsNotAPdfIsReportedAndForgotten`,
  `aPasswordProtectedFileIsExplained`,
  `openingAnotherDocumentReplacesTheFirstAndClosingReturnsToTheStartScreen`,
  `whatIsTappedOnAPageIsFoundThereWhetherOrNotThePageHasBeenMeasured` (the measuring is held
  back; a line on a page that lies on its side is selected by its ends before the page has
  been measured and another after, and the highlight in the user's file is on those words),
  `whereTheRendererCountsAPageInOtherUnitsTapsAndHighlightsAreConverted` (a renderer that
  counts every page twice as large: taps and highlights are converted once a page has been
  measured, and the screen is told to draw again although no page moved),
  `workingCopiesAnEarlierRunLeftBehindAreRemovedWhenADocumentOpens`,
  `aDocumentKeepsItsWorkingCopyWhenAnotherScreenOfTheAppOpensOne` (two screens' worth of app
  state side by side: the second opens a document and the first one's working copy is still
  there, a highlight made in the first is saved into its user's file; then the first opens
  another document, and the second's working copy stays while the one that was closed goes)
- app `PdfPagesViewTest`: `pagesAreStackedAtFullWidthAndTheFirstOneIsVisible`,
  `visiblePagesAndTheNextOneAreRenderedAtTheWidthOfTheView`,
  `aRequestThatIsCancelledAndReplacedIsNotMistakenForItsReplacement`, `scrollingStopsAtTheEndsAndReportsThePage`,
  `newPageSizesKeepTheReaderOnTheSamePage`, `withoutADocumentNothingHappens`,
  `theCurrentPageIsTheOneThatFillsMostOfTheScreen`,
  `turningThePhoneKeepsTheTopOfThePageExactlyWhereItWas`,
  `turningThePhoneInTheMiddleOfAPageKeepsTheSameLineAtTheTop`,
  `aPictureMadeForTheSizeAPageWasTakenToHaveGoesWhenItsRealSizeIsKnown` (a picture that has
  arrived and one still on its way; the other pages keep theirs; nothing goes when nothing
  changed), `sharpPatchesAreMadeAgainWhenTheirPageComesToLieElsewhere`
- engine `ExtractionTest.formFieldsStampsAndNotesAreReportedByKind`
- app `DocumentViewModelTest`: `aDocumentWithFormFieldsOrStampsNamesWhatCannotBeShown`,
  `onlyWhatTheRendererLeavesOutIsMentioned`
- app `AnnotationProbeTest` (3 tests): the probe document is strictly well-formed and holds
  one annotation of each type; squares are read as the right kinds
- cross-check: the probe document in qpdf, PDFium (four ways: without annotations, with them,
  with the form module only, with both) and MuPDF
- engine `PageFramesTest` (4 tests): `aPageThatIsNeitherTurnedNorCutIsPlain`,
  `aTurnedOrCutPageIsFramedByItsVisibleBoxAndTheWayItIsTurned` (22 pages of three fixtures:
  each corner of the visible box, read from the file directly, is where the frame says it is
  displayed), `everyQuarterTurnIsThere`, `whatCannotBeToldIsNotMadeUp` (no such page, not a
  PDF, a file that needs a password; nothing is left behind)
- engine `ImagePlacementTest`: every picture placed on a turned or cut page is found, by an
  interpreter of the page's content, where the page's frame says its corners are displayed
- app `TurnedPagesTest` (5 tests): `aPageDisplayedAsItIsWrittenNeedsNothing`,
  `toldTheRendererPutsEveryPointOfATurnedOrCutPageWhereItIsDisplayed` (the defect as
  arithmetic, 12 pages, as a whole page and as a part zoomed in),
  `withoutBeingToldThatRendererDrawsATurnedPageElsewhere`,
  `theProbeIsAStrictlyWellFormedPdfOfOneTurnedPageThatBeginsAwayFromTheOrigin`,
  `theProbeLooksForItsSquareWhereTheEngineAndTheDefectPutIt`
- cross-check: the turned-page probe in qpdf, PDFium, MuPDF and Poppler – all four draw its
  square top left, where the app expects it from a renderer that needs no telling
- device: `everyPageIsDrawnAsThePlatformDrawsAWholePage` (28 pages of seven documents, 12 of
  them turned or not beginning at the origin: each as a whole and, three times as large, the
  ninth of it with the most on it; and the other way round – the renderer left to itself with
  a turned page, which on Android 7 gives another picture altogether),
  `rotatedPagesAndOtherProducersRenderWithOverlaysInPlace` (the words are under the highlight),
  `aPageDrawnBeforeItWasMeasuredIsDrawnAgainInItsOwnShape` (the measuring is held back until
  the page that lies on its side is on the screen, drawn upright; once measured, its first
  line is where the file says it is, a tap on each end of the line selects that line, and
  the words are under the highlight)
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
  memory pressure; two screens of the app on a device (the app test puts two sets of app
  state side by side instead, which is what two screens come to).

> **Regression note.** The first on-device run on Android 7.0 crashed in native code when a
> document was opened after another file had *failed* to open. It is a defect of that Android
> version (fixed in Android 8): a renderer whose creation fails is still closed later by the
> garbage collector, which throws off the platform's count of open documents, and the PDF
> library is then shut down – or not started – at the wrong moment. `RendererFactory` hands
> the lost count back by keeping one small spare renderer open for every failure. Guarded by
> the device test `afterFilesThatCannotBeOpenedTheNextDocumentStillOpens`, which only proves
> something when run on Android 7.

> **Regression note.** Up to version 1.0.1, pages that are displayed turned (`/Rotate`) and
> pages whose boxes do not begin at the origin were drawn wrongly on Android 7: not
> turned, shifted and partly cut off – while highlights and the selection, which the app
> draws, were in the right place and so not on the words. Paragraph edits on such pages were
> refused there ("would also change other parts of page …"), so nothing was written wrongly.
> The cause is that Android version's renderer (see Decisions). Android 14 and 16 do not have
> the fault; the versions in between have not been run, and the app does not go by the
> version – it measures. It went unnoticed because the one device test that opened a turned
> page looked at
> the colour of the highlight, which the app draws, and not at the words under it. Found by
> the on-device tests for signing: on Android 7 all 55 signatures placed on turned and cut
> pages were refused by the check every edit passes. Guarded by the device tests
> `everyPageIsDrawnAsThePlatformDrawsAWholePage` and
> `rotatedPagesAndOtherProducersRenderWithOverlaysInPlace`, which only prove something about
> the defect when run on Android 7, and by `TurnedPagesTest` and `PageFramesTest`.

> **Regression note.** Up to version 1.0.1, a page of another size than the first page could
> be shown squeezed and cut off, with highlights and the selection beside the words – on
> every Android version. Pages are drawn as soon as a document is open and measured in the
> background, and until a page has been measured it is taken to be as large as the first.
> The picture made for that size – or still being made – was kept when the real size
> arrived, and stretched to fit. Which of the two comes first for a page is a matter of
> milliseconds; as a rule the measuring does, so it happened now and then, to the pages on
> the first screen and the one after, in documents whose pages differ in size. Found by the
> run of the release build of 1.1.0 on Android 14, where the device test for turned pages
> found no words under its highlight; no test had made the measuring come second before.
>
> Looking for the same mistake elsewhere found it once more, and worse: the ratio between
> the renderer's and the engine's measure of a page was worked out from whatever size was at
> hand when the page was first asked about, and kept while the document stayed open. Asked
> about before it had been measured, a page of another width than the first got a ratio that
> was not 1. A tap on it was then taken for another spot – another word selected, another
> paragraph opened – and a highlight was stored in the file on other words than the ones it
> was shown on in this app. This needs the text engine to be ready before the page has been
> measured – in practice a document of several hundred pages and a quick jump far into it –
> and it has not been seen to happen outside a test. Highlights made with 1.0 or 1.0.1 on
> such a page in such a document are worth a look in another PDF viewer.
>
> Guarded by `PdfPagesViewTest.aPictureMadeForTheSizeAPageWasTakenToHaveGoesWhenItsRealSizeIsKnown`
> and `sharpPatchesAreMadeAgainWhenTheirPageComesToLieElsewhere`, by
> `DocumentViewModelTest.whatIsTappedOnAPageIsFoundThereWhetherOrNotThePageHasBeenMeasured`,
> and on a device by `aPageDrawnBeforeItWasMeasuredIsDrawnAgainInItsOwnShape`. The last two
> hold the measuring back (`DocumentViewModel.holdMeasuring`, a switch for tests), so that the
> order that went wrong is the order every time. Each of the four was run against the old
> code and failed there.

> **Regression note.** Up to version 1.0.1, opening a document removed every working copy
> in the app's storage but its own – on the understanding that nothing else could be there
> but what an earlier run had left behind. That holds while the app has one screen. On
> Android 7 it can have two for a moment (see Assumptions), and then the screen that opened
> its document second took the working copy of the first away from under it. In the case
> that is known, the first is the screen about to go, and no harm has been seen from it. But
> a document whose file is gone cannot save an edit, and which screen loses its file should
> not depend on which came first. Found by reading the log of a device test that opened
> documents with such a request (the test was changed for other reasons, see TESTING.md →
> Device tests). Guarded by
> `DocumentViewModelTest.aDocumentKeepsItsWorkingCopyWhenAnotherScreenOfTheAppOpensOne`,
> which fails against the old code ("the working copy of the document that was open first
> is still there"), and `workingCopiesAnEarlierRunLeftBehindAreRemovedWhenADocumentOpens`.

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
- Other markup (underline, strike-out, squiggly) is displayed; selecting never changes it.
  (When the paragraph under it is edited it stays on its words, like a highlight: feature 13,
  "What is marked on the paragraph".)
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
  text column, or as far as what stands beside it: a line down a table, the side of the frame
  it stands in, a picture, the field of a form). If it needs more lines than the paragraph
  has room for – see "The room a paragraph has" below – the font is scaled down in steps to
  60 % at most; only then may it run over what follows. Both cases are reported after saving.
  (Feature 13 moves what is below the paragraph to make room, wherever that can be done.
  This is what happens where it cannot, and where moving is switched off.)
- **Characters the fonts lack** (Chinese, emoji, …) are refused *before* anything is written,
  inside the editor, so the text can be corrected. Liberation covers Latin, Greek and
  Cyrillic; DejaVu Sans supplies many symbols.
- Line breaks typed in the editor are kept; tabs become four spaces.
- Saving unchanged text writes nothing. Text that differs only in how many spaces stand
  between two words is unchanged; a line break that was put in or taken out is a change.
  (Up to 1.1 a paragraph in which nothing was typed but a line break counted as unchanged,
  and the line break was lost.)
- An empty text deletes the paragraph.
- Words hyphenated across lines are shown re-joined in the editor.
- Not editable, each with its own message: text of a scan's OCR layer (invisible text);
  paragraphs containing glyphs the PDF does not map to characters; right-to-left and vertical
  text; anything in an encrypted document.
- Text that cannot be seen (outside the page, or clipped by its form's bounding box) is not
  offered for editing or selection.

**Decisions: the room a paragraph has**

A paragraph that is changed where it stands – nothing on the page moves for it – may take up
more lines than it had, as far down as there is room. Up to 1.1 only other text and the
bottom margin ended that room: a longer paragraph ran across the rule under it, over a
picture, out of its frame or its cell, under the field of a form. Now the room ends at
whichever of these comes first:

| What | Where the room ends |
|---|---|
| the next text underneath | 0.15 sizes of the type above its top (as before) |
| what is drawn underneath: a rule, a bar, a picture, a shape, a shading | a quarter of the type size above its top |
| what the paragraph stands in or on: a panel or frame around it, the grid of a table, an oval or balloon, a picture or tint behind it | a quarter of the type size above its lower side |
| what lies underneath as a piece of the document: the field of a form, a stamp, text typed onto the page, a drawing | a quarter of the type size above its top |
| the bottom margin | 24 points above the lower edge of the page (as before) |

- **"Underneath" begins where the descenders of the last line end** – a quarter of the type
  size below its baseline. That is the measure by which feature 13 decides what moves, so
  that both ways of editing a paragraph agree on what is below it. The underline of the last
  line begins higher: it is the paragraph's own, and ends no room.
- **What begins within the last line and reaches below it leaves no room at all** – a
  signature put over the end of the paragraph, a stamp. Nothing can be put between the two;
  a longer text is set smaller, on the lines the paragraph had.
- **What reaches from above the last line to below it** is either what the paragraph stands
  in or on, or a mark on some of its words. It is the first when it is around the whole
  paragraph: it begins at the first line or above it and reaches as far to the left and to
  the right as the paragraph does. Then the room ends at its lower side. Otherwise – a tint
  behind a phrase – it says nothing.
- **The lower side of a shape is looked for in the shape as it is drawn**, not taken from
  its outline: the first of its straight sides that runs along the lines, under the
  paragraph, counted from the edge of the line it is drawn with. So a cell of a table whose
  grid is drawn as one shape ends at the rule under its row and not at the foot of the
  table. A shape that has no such side ends the room at its lowest point when it is bent
  anywhere (an oval), and not at all when it is nothing but lines down the page (the lines
  between columns end no room; beside a single line they are walls, as before). A picture,
  a shading and a shape of more than 6,000 lines end it at their lower edge.
- **Sideways** a thing counts when it shares more than a point of the width the paragraph
  may take up.
- **What points at the page is no piece of it**: a link, the icon of a note, of an attached
  file or of a sound, a caret – and nothing that is hidden. They end no room. Neither do
  highlights and the other marks on words: those are the paragraph's (feature 13).
- **A label beside a field** ("Name" with a field to type in behind it) is a single line
  with a wall beside it: a longer label is broken where the field begins and goes on under
  itself, as it already did beside a line down a table or a picture.
- **Whichever way the text runs.** On pages that are shown turned, and for text that reads up
  or down the page, "underneath" is where the paragraph's lines go on, as the reader sees
  them. Text set at an angle is the exception: nothing that is drawn is looked at for it
  (as before).
- **Where the room is not enough the type is made smaller**, as it always was where other
  text was in the way: the paragraph stays above the rule, on its picture, in its frame.
  Only at 60 % does it run on, and the result says so (`overflowed`).
- **The same room where moving is asked for.** A paragraph that stands on a picture or in an
  oval – things that cannot be made longer – grows there as far as they go; a line more is
  refused (`FRAME_FULL`), and so is any growth of a paragraph over whose last line
  something begins that cannot move (`ENTANGLED`). Both are then changed in the room
  described here, so that the two ways never disagree about where a paragraph may stand.
  (A frame or panel of straight lines is made longer instead: feature 13.)

Limits:
- **A shape in the colour of the paper counts like any other.** A white box drawn behind a
  paragraph – some programs draw one behind every block – ends the room at its lower side
  although nobody sees it; the text is then set smaller where a reader sees white space.
  The colour of what is drawn is not read.
- **A picture as wide as the paragraph that begins above it is taken for what the paragraph
  stands on**: a pale emblem behind the text of a page keeps a paragraph on it from growing
  past its lower edge.
- A shape that is drawn round a paragraph by hand in another program (an annotation) keeps
  the paragraph inside it like a frame of the page itself.
- What is drawn at an angle has no straight sides: it counts by its outline, like a picture.

**Assumptions**
- What counts as "a paragraph" is inferred from geometry (ARCHITECTURE.md → Reading text).
  It is right for ordinary documents and can be wrong for unusual layouts: a table row may be
  taken as one paragraph, or two separate short lines as one. The editor shows exactly what
  will be replaced, so a wrong guess is visible before saving.
- Decorations that are *drawn into the page* separately from the text (an underline that is
  a drawn line, a box drawn round a link, a coloured background) stay where they were. Marks
  that lie *on* the page as annotations – highlights, underlines, strike-outs, squiggly
  lines and links – stay on their words (feature 13, "What is marked on the paragraph").
- In tagged (accessible) PDFs the new text is not added to the structure tree.

**Should be tested**
- Replacement leaves every other glyph exactly in place – for each text operator, for partial
  operators, in nested and shared forms, with leftover graphics state, on rotated and cropped
  pages, for every font type and producer.
- Typesetting: wrapping, alignment, indent, justification, fitting, overflow, manual breaks.
- The room a paragraph has: a rule, a bar and a picture under it; a panel, a frame, a cell of
  a table and an oval around it; a picture and a tint behind it; a field of a form and a
  stamp under it; a field beside a label; what must *not* end the room (an underline, a tint
  behind some words, lines down the page, a note, a link); a picture that begins within the
  last line; text that reads up the page; a page that is shown turned; lines broken by hand;
  no room at all – with everything else on the page exactly where it was, and the same
  answers where moving is asked for.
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
- engine `ParagraphRoomTest` (13), on a document made for it (`room.pdf`) and on a turned
  page of `flow_odd.pdf`:
  `aParagraphTakesTheRoomAboveARuleAPictureOrABarAndStopsThere` (a line more at full size,
  two lines more set smaller and clear of what is under it; six steps undone to the file
  that was opened), `whatIsTheParagraphsOwnEndsNoRoom` (an underline, a tint behind some
  words, lines down the page, the icon of a note, a link: two lines more at full size),
  `aParagraphStaysInItsPanelItsFrameItsCellAndItsBalloon`,
  `aParagraphStopsAtAFieldOfTheFormAndAtAStamp`, `aLabelDoesNotRunUnderTheFieldBesideIt`,
  `aHeadingOnATintStaysOnIt`, `aParagraphThatReadsUpThePageStopsAtTheRuleBesideIt`,
  `onAPageThatIsShownTurnedTheRoomEndsWhereTheReaderSeesTheRule`,
  `aParagraphOnAPictureGoesAsFarAsThePictureDoes`,
  `aPictureThatBeginsWithinTheLastLineLeavesNoRoom`,
  `whereMovingIsAskedForABalloonIsNotLeftByItsFootEither`,
  `whatHasNoRoomAtAllIsSetAtTheSmallestSizeAndSaysSo`,
  `linesThatAreBrokenByHandStopAtTheRuleToo`. After each edit every other word and every
  drawn thing of the page is where it was, and what lies on the pages is counted. Three of
  the tests make the same edits with moving switched off and with moving asked for, a
  fourth asks for moving in the balloon. With the rule switched off for a trial, eleven of
  the thirteen fail (the two that do not are about what ends no room, and about the field
  beside a label, which is another rule)
- engine `FlowPlannerTest`: `aParagraphOnAPictureHasTheRoomThePictureGivesItAndNoMore`,
  `whatBeginsWithinTheLastLineOfTheParagraphLeavesItNoRoom`,
  `aTintBehindSomeWordsOfTheLastLineSaysNothing`,
  `aFrameOfStraightLinesIsNoNarrowerForTheParagraphThanForItsNeighbour`; engine
  `GraphicsTest.theStraightSidesOfAPathAreKnownAsFarAsTheyCanBeSeen` (a panel, a frame, a
  grid drawn as one shape, an oval, open shapes that are filled, lines that are clipped, a
  shape of 6,400 lines)
- engine `TextLayoutTest` (6), `FontBookTest` (4), `ExtractionTest` (paragraph detection per
  producer, clipped and invisible text)
- app: `doubleTapOnAParagraphOffersItForEditingAndSavingRewritesTheFile`,
  `doubleTapWhileSelectingCountsAsATap`,
  `doubleTapAwayFromTextOrOnAScanExplainsWhyNothingOpens`,
  `charactersTheFontsLackAreReportedToTheEditorAndNothingIsWritten`,
  `aLongEditGoesOnToANewPageAndWhereNothingMayMoveItReportsThatTheTextOverflows` (with
  moving, the text goes on to a page that is added – feature 13; with a renderer that counts
  other pages than the engine, the paragraph stays in its room and the message says it runs
  over),
  `PdfPagesViewTest.aDoubleTapIsReportedOnceAndNotAsTaps`,
  `PdfPagesViewTest.anEditedPageIsRenderedAgainWhileTheOldPictureStaysUp`
- device: `feature6_doubleTapOpensTheParagraphEditorAndSavingRewritesTheFile`,
  `feature6_charactersTheFontsLackAreExplainedInTheEditor`,
  `feature6_doubleTapWhereThereIsNoTextDoesNothingHarmful`,
  `aLargeDocumentOpensAndCanBeEditedOnALaterPage`
- cross-check: every edited file – structure (qpdf), new text present and old text gone
  according to PDFium, MuPDF and Poppler, original bytes an untouched prefix, and **rendered
  by PDFium the page is pixel-identical to the original outside the edited paragraph** (other
  pages identical altogether). In the files of `ParagraphRoomTest` the part of the page
  that may differ ends half a point before the rule, picture, frame or field that ends the
  room: drawn by PDFium, that thing and everything beyond it is pixel for pixel what it was.
- **Not automated:** whether the *new* paragraph looks good (font match, spacing). Renders were
  inspected by eye while building (`tools/cross_validate.py --render`).

---

## Saving ("these edits are saved instantly over the same file")

Applies to every feature that changes the document: 5, 6, 8, 9 and 11.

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
  paragraph the two pictures must be identical**. After a signature was placed the same holds
  outside its box, and inside the box the signature must be there (feature 11). Otherwise the
  edit is rolled back and the user is told the document was not changed. This costs two small page renders per edit and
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
- app `RenderComparisonTest` (16 tests): the picture comparison itself, including the margin
  for large type, and the check that a placed picture shows (feature 11)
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
the pages of an added PDF, a signature.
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

## 11. Sign: a picture of your signature

**What it does.** **Sign** in the tool bar puts a picture of the user's signature on the page
wherever the page is tapped, as often as wanted.

- *The first time*, "Your signature" asks for a picture: a photo of the signature on white
  paper, a scan, or an image file, chosen in the system's file screen. The app takes the
  paper away, shows what is left on a white sheet, and **Use** keeps it for next time.
- *While signing*, the tool bar makes room for **Smaller · Larger · Undo · Signature · Done**
  and a line that says "Tap where your signature should go (size 5 of 8)". Every tap on a
  page places the signature with its middle at that spot. Scrolling and pinching work as
  always, so several places on several pages can be signed one after the other.
- **Smaller** and **Larger** change the size for what is placed next – and place the
  signature that was placed last again in the new size, as long as nothing else was done
  since. That is how a signature is fitted to its line: tap, look, adjust.
- **Undo** takes the last signature away again. **Done**, the Sign button or Back end
  signing. **Signature** opens "Your signature" again, to choose another picture or to
  **remove** the kept one **from this device**.

**Decisions**
- **A picture, and it says so.** What was asked for is a signature *image* that is placed by
  tapping. That is not a digital signature made with a certificate, which proves who signed
  and that nothing was changed afterwards; the dialog says so in as many words, so that
  nobody takes one for the other.
- **The signature becomes part of the page**, as if it had been printed there – not a stamp
  or note laid on top (an annotation). Every PDF program shows and prints what is on a page;
  annotations are shown by some, hidden by others (Android's own renderer among them, see
  "Opening and viewing") and can be moved or deleted with a slip of the finger in many
  editors.
- **Nothing that is in the file is rewritten.** The page gets one small addition behind its
  content that draws the picture. The picture itself is stored once per document, however
  often it is placed: a second signature costs a few hundred bytes. This also holds across
  days – the app keeps the signature as the very pixels it places, so the document
  recognises the picture it already has.
- **Whatever the page left open is closed first.** Programs that write PDFs need not tidy up
  at the end of a page, and many leave the page scaled, mirrored, clipped or inside a layer.
  A picture simply added behind that would come out small, upside down, cut off or not at
  all. So unless the page's content demonstrably leaves nothing behind, it is bracketed off
  before the picture is drawn. **A page where that cannot be done safely is not signed**
  ("A signature cannot be added to this page…"): content that is out of balance in a way
  that would make bracketing it change how the page itself looks, or that cannot be read.
- **Upright as the reader sees the page.** On a page that is shown turned (scans often are)
  the signature is upright on the screen, which in the page's own terms means turned the
  other way.
- **Where it goes:** its middle where the page was tapped – or as near to that as the edges
  allow, because a signature is always on the page whole.
- **Eight sizes, measured against the page**, not the screen: from a tenth to just under
  half of the page's shorter side, each step a quarter more; on A4 or Letter from about 2 cm
  to about 10 cm wide. It starts at about 5 cm, the size of a signature written with a pen.
  A picture that is tall for its width (initials, a seal) is limited by its height instead:
  45 % of that width. The size last used is remembered.
- **A size is tried on the page, not in a preview.** Smaller and Larger take the last
  signature back and place it again at the same spot. In the document that is one signature,
  not two, and one Undo removes it. Only the signature placed *last* follows the size, and
  only until something else is done; earlier ones stay as they are.
- **A tap counts at once while signing.** Outside Sign the app waits a moment after a tap to
  see whether a second one follows (double tap edits a paragraph). While signing there is
  nothing to wait for; and the second of two quick taps is taken for a slip, not for a wish
  to sign twice in the same place. Sign and Select switch each other off.
- **A tap that comes while the signature before it is still being saved is not lost**; it is
  dealt with when the save is through.
- **Taking the paper away.** A photo of a signature is a grey sheet under uneven light, not
  black on white. The app works out what the paper looks like at every spot from the
  brightest surroundings, divides the photo by that – which turns shadows and warm lamp light
  into even white – and makes everything see-through that is about as light as its
  surroundings. Ink keeps its own colour (blue stays blue), with the tint of the light taken
  out. The soft edge of a pen stroke becomes ink that covers partly, not a grey rim, so the
  signature sits on coloured or printed ground as ink would. How much unevenness counts as
  "paper" is read off each photo, so a grainy photo taken in poor light loses its grain too.
- **The switch "Remove the paper around it"** is on for photos and scans. A picture that is
  see-through already (a signature saved as a PNG without background) is used as it is and
  the switch starts off. Switching it off for a photo places the photo as a rectangle, paper
  and all – for a stamp on coloured paper, say, where the paper belongs to it.
- **The picture is cut down to the signature** (with a little air around it), so that the
  tap is the middle of the ink and not of a mostly empty photo, and is made no larger than
  1,200 pixels on its longer side: enough for print at every size offered.
- **Photos are read the right way up.** A phone camera stores a photo as its sensor saw it
  and adds a note saying how to turn it. Android 9 and later follow the note themselves; on
  Android 7 and 8 the app reads it (`JpegOrientation`, a few dozen lines of its own rather
  than a library, and not the system's older reader, which Android's tooling warns against).
- **The signature is kept on this device only**: one file in the app's private storage, which
  other apps cannot read and which is in no backup and no transfer to a new phone (see
  "Opening and viewing"). It leaves the device only inside documents the user signs and hands
  on. **Remove from this device** deletes it; signatures already placed in documents stay
  there. If it cannot be kept (storage full), it can still be used for now, and a message
  says so.
- **Checked like every edit, and for being visible.** Before a signature counts as placed
  the engine reads the page again – every letter must be where it was – and Android's
  renderer draws the page before and after: outside the signature's box nothing may differ,
  and **inside the box the page must now look like the page as it was with the signature
  laid over it**. A signature that would be in the file but not on the screen is refused and
  the document is not changed.
- **"Looks like" is measured, with room for how renderers differ.** No two renderers turn a
  picture into the same pixels, and each puts it on whole pixels, up to a pixel from where
  it was asked for. So the part of the page with the signature is drawn large – 800 pixels
  on its longer side, whatever the size of the signature – and what is compared is not
  single pixels but the amount of ink in every square of 16 × 16 pixels, wherever the
  square lies. The answer is a share of the signature: 0 % is exactly as expected, 100 % is
  "not there", more is "something else is there". **30 % is the most that still counts as
  shown** – in plain words, nearly a third of the ink may be missing or misplaced.
  A signature that is drawn as it should be measures 11 % or less with Android's renderer
  on the versions tested, and 14 % or less with the three desktop renderers of the
  cross-check. A signature with a third of it hidden measures 33 % or more; one that is
  mirrored, upside down, in another size or a couple of points off measures far more
  (TESTING.md → "What renderers make of a placed picture").
- **A pixel's benefit.** If a signature is further off than that exactly where it was
  placed, the best fit within one pixel of there counts. That is for one case: a thin stroke
  placed right beside a printed line – signing on the line is what people do. A renderer
  that puts the picture one pixel lower draws that stroke *on* the line, where dark ink
  adds nothing to the page that a comparison could see.
- **Where the phone draws the page, not only where the file says.** Android's renderer
  counts the size of a page in whole points. A4 is 595.28 × 841.89 points; Android calls it
  595 × 841. Android 7 draws the page true to size all the same and leaves the fraction off
  the edge. Android 14 and 16 draw it fitted into those whole points: everything a fraction
  of a percent smaller, which in the bottom right corner of the page is most of a point up
  and to the left of where the file says. Nobody sees that on a screen. A check that looks
  at eight pixels to the point does: it is seven pixels, in the corner where
  signatures go. Which way a given phone draws cannot be asked of it, so the check looks in
  both places – fitted into the size the renderer reports, and true to size – and a
  signature found in either is shown. It is measured in both every time, and the place
  where it fits best is the one that counts.
- **Form fields, stamps and notes lie on top of a page**, in every PDF program that shows
  them, so a signature placed under one is covered there. The app looks at what the
  document has at the spot:
  - *something this device draws* (filled-in form fields on Android 15 and later): the reader
    sees it. If it hides the signature, the check above refuses the edit and the message
    names the reason ("Your signature would not show here: the PDF has a form field at this
    spot. Nothing was placed.");
  - *something this device does not draw* (stamps and notes everywhere, form fields before
    Android 15): the signature looks fine here and may be covered elsewhere. It is placed,
    and a warning with an **Undo** button says so ("Careful: at this spot the PDF has a
    stamp, which this app cannot display. Other PDF apps may show that on top of your
    signature."). Adjusting the size at the same spot does not repeat the warning unless the
    signature now reaches something new.
  - A form field that is empty and has neither frame nor background draws nothing and
    covers nothing; signing on the line of such a field is the normal case and needs no
    warning.
- **Protected (encrypted) documents are not signed** – view-only, as everywhere.
- **A document that cannot be written to** (a mail attachment) is signed in the app's copy;
  the banner says the change is not in the original, and "Save as…" stores it.
- **Handing on.** Adding a signature takes nothing out of the document, so Save copy and
  Share still hand on the file as it is (feature 10). A signature that was undone is not in
  the file any more: Undo cuts it off (feature 7).
- **Adding to a document that carries a digital signature** leaves that signature's bytes
  alone, like every edit here; signing software will report, correctly, that the document
  was changed after it was signed.

**Assumptions**
- The photo shows **dark ink on light paper, and more paper than ink**. Then at least half
  of the picture is paper, and its middle pixel by darkness tells how dark paper gets.
  A picture of light ink on a dark ground gives "No signature was found in that picture" –
  or is used as it is with the switch off.
- **What taking the paper away cannot do:**
  - a pen stroke that runs along the very edge of the photo is lost (the app assumes that
    what touches the edge goes on beyond it – a shadow, the table – which is what keeps the
    edge of a shadow from being taken for ink);
  - where a stroke crosses the *sharp, slanting* edge of a shadow, a few pixels of the
    stroke come out lighter, by no more than the shadow was dark. Shadows in real photos
    have soft edges, where this is too small to see. The tests use a hard edge and count the
    pixels (20 of about 5,100 in the stroke);
  - a filled shape wider *and* taller than roughly a tenth of the photo (a solid logo, a
    block of ink) is taken for a dark patch of paper in its middle and comes out hollow.
    Signatures and stamps are made of lines, however thick the pen;
  - lines printed on the paper (ruled or squared paper) are ink to the app.
- **One signature is kept.** Initials *and* a signature, or the signatures of two people,
  mean choosing another picture in between.
- **A signature can only be taken off again with Undo, in the session it was placed in.**
  Afterwards it is part of the page; this app has no tool that removes page content.
- **Any picture can be placed** – the app does not judge whether it shows a signature. With
  the switch off this also places a coloured stamp or a logo.
- **Drawing a signature with a finger and taking the photo from inside the app are not
  offered.** The first gives a poorer signature than pen and paper; the second would need
  the camera permission, and the app asks for none. The system's file screen shows photos
  already taken.
- Pictures are read at no more than 1,600 pixels on their longer side. Working on one takes
  roughly 50 MB for a moment; if the device cannot give the app that, the picture is
  reported as unreadable and nothing else is affected.
- The app cannot know what *other* programs draw on top of page content beyond what PDF
  defines (form fields, stamps, notes, drawings). A viewer with its own overlays could cover
  a signature without the app having warned.
- A file's identifier (a number PDF keeps in the file's last lines) changes with every
  save. A signature placed again in a size it had before therefore gives the same file *but
  for that number* – which is how the tests compare.
- **The check sees a signature that is missing or largely hidden, not one with an edge
  covered.** With the limit at 30 %, a signature of which a fifth is hidden still counts as
  shown. What is on the screen is what the phone's renderer draws, so the user sees such a
  signature exactly as it is; the check is there for what the user cannot be expected to
  work out – why nothing, or only half of something, appeared.
- **A renderer lays out a page in one of two ways**: true to its size, or fitted into the
  whole points it reports. Those are the two Android has been seen to do. A renderer that
  did a third thing would have small signatures refused near the far corner of pages whose
  size is not whole points ("The picture would not show…") – annoying, and visible at once,
  but no document would be harmed.
- **The check costs time**: the page is drawn four times (twice whole, twice the part with
  the signature) and compared, on a page whose size is not whole points in two places. On
  the emulators used for testing – which run without hardware acceleration and are many
  times slower than a phone – placing a signature took 2.3 seconds on average on Android 7
  (at most 5.7), 3.5 on Android 14 (at most 6.3) and 3.7 on Android 16 (at most 7.4). From
  one run of the suite to the next the averages have moved by up to about a second (the
  runs of release 1.2.0: 2.4, 4.6 and 4.7 seconds; at most 6.2, 9.2 and 8.8), and a single
  placement has taken as long as 12 seconds. No real phone has been timed (see
  "Not automated").

**Should be tested**
- The engine: the picture is where it was asked for, in its proportions, whole on the page,
  upright on turned and cropped pages; nothing else on the page changes, in the file or as
  drawn; pages that leave something open; pages without content; pages that cannot be added
  to; every kind of document; the picture stored once; colour and opacity kept exactly;
  wrong input; undo to the byte; what lies on top is reported; protected documents; text on
  a signed page can still be selected, highlighted and edited.
- Taking the paper away: uneven light, coloured light, shadows, grain, thick and thin
  strokes, light strokes; nothing of the paper left, nothing of the ink lost; the colour of
  the ink; edges; pictures that are see-through already; pictures without a signature; large
  pictures.
- Reading pictures on real devices: every orientation a camera can note, large pictures,
  see-through pictures, files that are no pictures.
- Keeping the signature: comes back exactly; replaced; removed; a damaged file; a full
  device.
- The app: the first use; choosing, the preview, the switch, errors; tapping; the user's
  file after each step; sizes and placing again; warnings and refusals; read-only and
  protected documents; Undo; leaving Sign; the screen (bar, hint, buttons enabled or not) –
  also on a narrow phone and with large text.
- The check that the picture shows: accepted on every kind of page with the device's real
  renderer, in every size, for broad strokes and for the thin lines of a pen, on plain
  paper, over print and along a printed line, in the far corner of pages whose size is not
  a whole number of points; no size and no place on the pixels that stands out; refused
  when the picture is missing, elsewhere, mirrored, upside down, resized, another picture,
  or partly covered.
- The result in other PDF software.

**Tested today**
- engine `ImagePlacementTest` (19 tests): `aPictureIsDrawnWhereItWasPlacedAndNothingElseChanges`,
  `thePictureIsUprightOnPagesThatAreShownTurnedOrCropped` (also on A4 pages, whose size is
  not a whole number of points, and in their far corner),
  `whateverThePageLeftOpenIsClosedBeforeThePictureIsDrawn`, `aPageWithoutAnyContentTakesAPicture`,
  `aPageThatCannotBeAddedToSafelyIsLeftAsItIs`, `theSamePictureIsStoredOnceHoweverOftenItIsPlaced`,
  `colourAndOpacityAreStoredAsTheyWereGiven`, `aPictureStaysOnThePageWhole`,
  `aPictureMustBeWhatItSaysItIs`, `undoTakesThePictureAwayAndTheFileIsAsItWas`,
  `whatAStampOrAFilledInFieldWouldCoverIsReported`, `aFormFieldThatDrawsNothingCoversNothing`,
  `whatLiesOnTopIsFoundOnTurnedPagesAndInDamagedLists`,
  `aProtectedDocumentAndAPageThatIsNotThereAreRefused`,
  `theVerifierIsToldWhereThePictureIsAndCanRefuseIt`, `everyKindOfDocumentTakesAPicture`,
  `aLargePictureOfFineLinesIsDrawnMuchSmallerInEverySize` (a 1,200-pixel picture of thin pen
  lines in each of the app's eight sizes – what a real signature is, and the hard case for
  whoever draws it: the picture is shrunk to between a seventh and two thirds – and twelve
  times on ruled paper, its long stroke a little further across a printed line each time),
  `textOnASignedPageCanStillBeEditedHighlightedAndSignedAgain`,
  `aSignedDocumentIsHandedOnAsItIsAndItsPagesKeepThePicture`
- app `SignaturePictureTest` (9 tests), on made-up photos with a known answer (a stroke of
  known shape and colour under fading, tinted light, a shadow and grain):
  `thePaperGoesAndTheInkStaysWhateverTheLight`, `whatIsMadeLooksLikeThePhotoOnEvenPaper`,
  `aGrainyPhotoLeavesNoSpecks`, `aThickMarkerOnASmallPictureHasNoHoles`,
  `whatCannotBeSeenTakesTheColourOfTheInkBesideIt`, `aPictureThatIsSeeThroughAlreadyIsUsedAsItIs`,
  `aPhotoCanAlsoBeUsedWithItsPaper`, `aPictureWithoutASignatureGivesNone`,
  `aLargePictureIsMadeSmallerAndKeepsItsShape`
- app `JpegOrientationTest` (4 tests): `theOrientationIsReadWhicheverWayTheCameraWroteIt`,
  `aStreamThatDeliversLittleAtATimeIsReadJustTheSame`, `withoutANoteThePictureIsAsItIs`,
  `aFileThatIsNotWhatItClaimsDoesNoHarm` (cut-off files, offsets that lead nowhere, random
  bytes)
- app `SignatureStoreTest` (5 tests): `whatIsKeptComesBackExactly`,
  `aNewSignatureTakesThePlaceOfTheOldOne`, `forgettingRemovesTheFile`,
  `aFileThatIsNotASignatureIsAsGoodAsNone`, `whenItCannotBeKeptThatIsSaidAndWhatWasKeptStays`
- app `SigningTest` (16 tests), with the real engine, the real store and the real paper
  removal: `signAsksForASignatureFirstAndAPhotoOfOneBecomesIt`,
  `aPictureThatIsSeeThroughAlreadyIsTakenAsItIs`,
  `aPictureThatCannotBeReadOrShowsNoSignatureIsExplained`,
  `aPictureChosenWhileTheAppWasComingBackIsShownAllTheSame`,
  `whenTheSignatureCannotBeKeptItCanStillBeUsedNow`,
  `aTapPlacesTheSignatureThereAndItIsSavedInTheUsersFile`,
  `aDocumentThatCannotBeWrittenToKeepsTheSignatureInTheAppUntilItIsSavedElsewhere`,
  `smallerAndLargerPlaceTheLastSignatureAgainInThatSize`, `onlyTheSignaturePlacedLastFollowsTheSize`,
  `aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarning`,
  `whatThisDeviceShowsOnTopNeedsNoWarning`,
  `whereTheSignatureWouldNotShowNothingIsPlacedAndTheReasonIsGiven`,
  `whenASignatureCannotBePlacedAgainInAnotherSizeThatIsSaid`,
  `aProtectedDocumentAndAPageThatCannotBeAddedToAreNotSigned`,
  `theSignatureIsKeptOnTheDeviceUntilItIsRemoved`, `signingAndSelectingTextExcludeEachOther`
- app `RenderComparisonTest`: `aPictureLaidOverAPageMixesWithWhatWasThere`,
  `aPictureDrawnWhereItWasPlacedIsRecognisedHoweverTheRendererScalesIt`,
  `aPictureThatIsMissingMisplacedTurnedOrCoveredIsNot`, `whereNothingCanBeToldNothingIsClaimed`,
  and with a signature as a pen writes it (thin loops, a long stroke underneath):
  `aSignatureOfThinLinesIsRecognisedWhereverItFallsOnThePixels`,
  `aSignatureIsAsCloseInOneSizeAsInTheNext` (60 sizes half a pixel apart, each drawn on whole
  pixels and half a pixel beside), `aLineBesideAPrintedLineIsFoundAPixelFurtherOn`,
  `aPageThatIsNotWholePointsIsLookedAtBothWaysARendererMayDrawIt`,
  `aSignatureInTheCornerOfAnA4PageIsFoundWhicheverWayTheRendererDrawsThePage` (and one that
  is in neither place is not),
  `aPictureIsMeasuredWhereItFitsBestAndNotInTheFirstPlaceThatWillDo` (where the two places
  are two pixels apart and the signature would pass in either; and looking a pixel around
  when it is close enough in neither),
  `aSignatureThatIsTurnedMovedResizedOrPartlyHiddenIsNotThatSignature`
- app `PdfPagesViewTest.whileSigningATapCountsAtOnceAndASecondQuickTapNotAtAll`
- device: `signPlacesTheSignatureWhereThePageIsTappedAndUndoTakesItAway` (the whole way
  through the screen: the dialog, the system's file screen, the switch, Use, two taps, the
  ink and the paper around it read off the screen pixel by pixel, Larger and Smaller, a
  double tap, Larger after an Undo (which leaves the page alone), turning the phone, Undo,
  Done, removing the signature),
  `aSignatureIsUprightOnPagesThatAreShownTurnedAndIsKeptForTheNextTime`,
  `aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarningOrIsNotPlaced`,
  `aPhotoOfASignatureIsReadTheRightWayUpAndItsPaperIsTakenAway` (the device's own picture
  readers with all eight orientations a camera can note, a large photo, a half see-through
  PNG, files that are no pictures; and how long the paper takes),
  `theSaveVerifierSeesAPlacedPictureAndRefusesOneThatDoesNotShowAsItShould` (the real
  renderer on every kind of fixture: a broad signature, a photo, and a signature of thin pen
  lines in all eight sizes, small in the bottom right corner of every page, and across the
  lines of ruled paper. The distances measured are written down and must stay under three
  quarters of the limit; so is how long a placement takes and which way the device lays
  out a page that is not whole points in size – it must be one way throughout. Six false
  claims are refused),
  `theToolsFitOnANarrowPhoneAndInAnotherTextSize`
- cross-check: for every file with a picture placed – qpdf finds no problems; the original
  is an untouched prefix; and the file is cut back to what it was before and after each
  picture, and **PDFium, MuPDF and Poppler each draw the later page, inside the picture's
  box, like the earlier page with the picture laid over it, and outside the box pixel for
  pixel as before** – measured the way the app measures it, so that the figures (printed per
  renderer, and listed in TESTING.md) say something about the app's limit.
- **Not automated:** choosing a picture in the system's file screen (opened and left again
  where the device has one; the choice is then handed to the app as that screen would);
  photos from real cameras – all photos in the tests are made up, with light, shadow and
  grain put in on purpose, so that the right answer is known; picture formats other than
  JPEG and PNG; how a signature *looks* at each size (by eye, from the screenshots the
  device tests write); other apps drawing a stamp over a signature (the warning is tested,
  the other app is not); how long signing takes on a real phone (timed on emulators only,
  which are far slower); how the renderers of the Android versions between those tested
  lay out a page (the check allows for both ways seen, see "Where the phone draws the
  page").

> **Regression note.** The screenshots of the first on-device run showed the warning for a
> signature under a stamp cut off after two lines: "Careful: at this spot the PDF has a
> stamp, which this app cannot display. Other PDF …". Android's message bar does that to any
> text that needs more room, and the sentence it dropped was the one that mattered. The test
> had passed, because it asked whether the text was on the screen, and as far as Android is
> concerned it was. Messages are now shown whole (up to eight lines), and the two longest
> stay for ten seconds instead of six. The notice a document opens with when it has content
> the app cannot show had the same fault since version 1.0.1, unnoticed: where it names
> several kinds ("…filled-in form fields, notes and stamps…") it needs three lines on an
> ordinary phone, and its last words, "a page may look empty", were dropped. Guarded by
> `aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarningOrIsNotPlaced` and
> `theToolsFitOnANarrowPhoneAndInAnotherTextSize`, which now read the message bar's own
> layout: every character laid out, nothing replaced by an ellipsis, all lines inside the
> bar – on an ordinary phone, a narrow one, and in large print.
>
> **Regression note.** The check that a signature shows first compared the two drawings in
> the cells of a fixed grid, 8 × 8 pixels each. A test with a signature as a pen writes it –
> thin loops and a long stroke underneath, which the broad test picture used until then was
> not – measured 23 %, 27 % and 30 % with the three renderers of the cross-check: at the
> limit, for a signature that was drawn perfectly well. The cause was the grid. A renderer
> puts a picture on whole pixels, about half a pixel from where it is expected; a long thin
> line on the border between two rows of cells is then in the upper row for the one and in
> the lower row for the other, and counts as missing here and as something else there.
> Whether a signature hit that case depended on nothing but the size it was drawn in. On a
> phone, a real signature in an unlucky size would have been refused with "The picture
> would not show…". The comparison now sums over every square of 16 pixels, not over the
> cells of a grid, on a drawing of a fixed size. Guarded by
> `RenderComparisonTest.aSignatureIsAsCloseInOneSizeAsInTheNext` (sixty sizes half a pixel
> apart: at most 8 % now; against the old comparison the test fails with "furthest off:
> 0.28 at 495 pixels wide"), `aSignatureOfThinLinesIsRecognisedWhereverItFallsOnThePixels`
> and `aLineBesideAPrintedLineIsFoundAPixelFurtherOn`, by the thin-pen signatures of
> `ImagePlacementTest.aLargePictureOfFineLinesIsDrawnMuchSmallerInEverySize`, which the
> cross-check measures with three renderers, and on devices by `theSaveVerifierSees…`.
>
> **Regression note.** The first run of that device test with the new comparison measured
> 38 % for a thin-pen signature on a page written by Chromium – accepted only because a
> pixel around is looked at – where desktop PDFium, the same renderer, had measured 11 %.
> The page is 595.92 × 842.88 points. Android reports that as 595 × 842 and, on Android 14,
> draws the page fitted into it; at the place of that signature this is 2.6 pixels of the
> check, and in the bottom right corner 7. A small signature in that corner of an A4 page –
> the most likely thing anyone does with this feature – would have been refused. It was
> measured with a black block placed at a known spot, its edges read off Android's drawing:
> 6.2 to 6.8 pixels from where the file says, where "fitted into whole points" predicts 6.1
> to 6.9, and none on a page of 612 × 792 points. The check now also looks where a renderer
> that fits the page draws the signature. Guarded by
> `RenderComparisonTest.aSignatureInTheCornerOfAnA4PageIsFoundWhicheverWayTheRendererDrawsThePage`
> and `aPageThatIsNotWholePointsIsLookedAtBothWaysARendererMayDrawIt`, by a new fixture,
> `a4_turned.pdf` (A4 pages upright, turned each way and cropped), and on devices by
> `theSaveVerifierSees…`, which now signs small in the bottom right corner of every page.
> The first comparison, at two pixels to the point, had been too coarse to show it: its
> largest value, 16 %, had been at just such a spot.
>
> **Regression note.** The first run on Android 7 – once its turned pages were put right
> (see "Opening and viewing") – measured 24 % for thin-pen signatures in the upper half of
> a letter on A4, where Android 14 had measured under 10 % for the same ones. All were
> accepted; the limit is 30 %. Android 7, it turned out, had drawn every one of them exactly
> where the file says. It was the check that looked somewhere else. Android 7 draws a page
> that is not whole points in size true to size, Android 14 fitted into whole points, and
> the check looked in the "fitted" place first and took the first place in which the picture
> was close enough. In the corner of a page the two places are seven pixels apart, and only
> the right one will do. In the middle of a page they are a pixel or two apart, and a
> signature passes in the wrong one, measured as a quarter off. Nothing wrong was accepted
> because of it – but a signature that Android 7 had drawn a little less exactly than these
> would have been refused there for no reason, and the figures the limit rests on were not
> the device's. The check now measures the picture in both places every time and takes the
> one where it fits best, and remembers nothing from one signature to the next; on the same
> pages Android 7 measures at most 7.4 %. Guarded by
> `RenderComparisonTest.aPictureIsMeasuredWhereItFitsBestAndNotInTheFirstPlaceThatWillDo`
> (a thin-pen signature two pixels from the other place: 17 % there, 4 % where it is) and
> on devices by `theSaveVerifierSees…`, whose rule that honest signatures stay under three
> quarters of the limit is what failed.

## 12. Tick boxes: tick and clear with a tap

**What it does.** With neither Select nor Sign switched on, a tap on something that looks
like a box to tick brings up a strip above the tools that says what the app sees and offers
the one thing to do about it:

- "This looks like an empty box" – **Tick**;
- "This box has something in it" – **Clear**;
- for the boxes of a fillable form, "A tick box of the form: not ticked" – **Tick** – or
  "…ticked" – **Clear**; and for its option buttons "An option of the form: not chosen" –
  **Choose**.

The box that is meant is framed on the page in the app's colour. The button does it; the
✕ beside it, Back, or a tap anywhere else on the page leaves the box as it is. A tap on
anything that is not a box does nothing at all – most taps on a page are meant for nothing.

What "tick" and "clear" do depends on what the box is:

| The box is | Tick | Clear |
|---|---|---|
| **drawn on the page** – four lines, a character of a symbol font, a cell of a table, a square on a scan | a tick is drawn into it and becomes part of the page, like a signature | a tick this app drew is taken off again, and the page is as it was. A mark that came with the document is covered with a patch in the colour of the paper |
| **a field of a form** (a real tick box or option button) | the form is switched to "ticked", as any program for filling in forms does it | the form is switched to "not ticked" |

Every step can be taken back with **Undo**.

**Decisions**
- **A tap offers; a button does.** Nothing is changed by tapping a page: a finger that lands
  on a box by accident, while scrolling or on the way to something else, costs a look at a
  strip and nothing more. That the app says what it takes the thing for ("looks like an
  empty box", "has something in it") is part of the same caution – it may be wrong, and the
  reader can see so before anything happens.
- **The app looks at the page, as the reader does.** Most forms that reach a phone are not
  forms in the PDF sense: they were printed to PDF, laid out in a word processor, or
  scanned. Their boxes are four lines, a character, a cell of a table or a white square on
  a tinted band, and nothing in the file says "this is a box". So the part of the page
  around the tap is drawn by the device's own renderer, six pixels to the point, and the
  picture is searched for a box (`BoxFinder`). That is the same whatever the box is made
  of – and it is what the reader sees.
- **What counts as a box:** a patch of paper with a straight edge on each of its four sides
  (a line, or a differently coloured surrounding), 5 to 40 points wide and high, and not
  much longer than it is high (the shorter side at least six tenths of the longer). Its
  corners may be rounded – up to a fifth of the side, a quarter from 8 points up – and it
  may sit a few degrees askew, as on a scan. One corner may be missing (a fold, a label
  printed over it), and so may one side, hidden by what is in the box.
- **What does not:** a circle (print is full of them: O, 0, e), a solid block, a field to
  write a line of text into, a frame larger than 40 points, anything smaller than a letter.
  They are in the test page, next to the boxes.
- **Of several boxes, the one that was tapped.** The box under the finger wins, then the
  nearest within reach; of two that lie inside one another the inner one (a tick box may sit
  in the cell of a table).
- **A finger is not a pen.** A tap counts for a box that is within about 2 mm of it on the
  screen (14 dp), which is between 3 and 18 points of the page depending on how far the page
  is zoomed in. At the size a page opens in, that means a tap on the first letters of a
  label beside a box is taken for the box – and the strip shows which box before anything
  is done.
- **"Something in it"** is ink that covers 8 % of the inside or more, or one connected mark
  that reaches across a fair part of the box however thin it is (a hairline cross). The
  outermost tenth of the inside is not looked at: the lines of a box blur into it, on a
  scan by a pixel or two.
- **A tick is part of the page**, like a signature (feature 11), and for the same reasons:
  page content is shown and printed by every PDF program. It is drawn as two strokes of a
  line – not as a character of a font, which would need the font – black, in the middle of
  the box and as large as the box allows; in a box that is wider than high, as high as it
  is. On a page that is shown turned, it is upright as the reader sees it.
- **The app's own tick comes off again without a trace.** Clearing a box that this app
  ticked removes the tick from the page; nothing is painted over anything. It qualifies as
  "this app's" only if it says, stroke for stroke, what the app writes – a tag alone is not
  taken on trust – so that taking it off takes away a tick and nothing but a tick. This also
  works in a later session, and after the page's text was edited in between.
- **What came with the document is covered, and the app says so.** A tick that was printed
  or drawn by other software cannot be told from the rest of the page with any certainty –
  it may be part of a longer drawing, a character in a line of text, a few pixels of a scan.
  So it is not removed; a patch in the colour of the paper is laid over the inside of the
  box. The message is plain about it: "Box cleared. What was in it is covered with the
  colour of the paper; it is still in the file, underneath." (Somebody with a PDF editor can
  lift the patch off. For a form that is to be filled in, that is as it should be; for
  hiding something it is not the tool.)
- **The colour of the paper is read off the box** – the middle one of its light pixels, per
  colour – so the patch is white on white paper, tinted on a tinted band, and the grey of
  the scan on a scan, where a white patch would stand out more than the tick did.
- **The patch has the shape of the inside**: square for a square box, with rounded corners
  for a rounded one (so that it does not cut the outline off at the corners).
- **The patch leaves the lines of the box alone – which took measuring.** A patch that ends
  exactly where a line begins shares a pixel with it on the screen, and what a renderer
  makes of that pixel is up to the renderer. Two things were found on the first on-device
  run, and both are dealt with:
  - *A patch written as a plain rectangle is drawn on whole pixels* by PDFium – Android's
    renderer, and Chrome's – and made up to a pixel larger on one side for that. The pixel
    it takes is the inner edge of the line; on a phone's screen, where the line of a box is
    a pixel and a half wide, that is most of the line. So the patch is written with a point
    in the middle of each side: the same shape, but no longer a "rectangle" to the renderer,
    which then gives it a soft edge where it is.
  - *The patch stays two tenths of a point clear of the lines.* The nearer its edge, the
    more of the line's ink it takes; at two tenths every side of a box keeps at least four
    fifths of its ink at the size of a phone's screen, lines as fine as a third of a point
    included, in PDFium and MuPDF alike. What that costs: of a mark that reaches the lines
    (a cross from corner to corner) two tenths of a point stay uncovered beside them –
    0.07 mm on paper.

  The figures are in TESTING.md → "What renderers make of a patch", and they are measured on
  every run of the cross-check.
- **A box that was covered can be ticked afterwards**; the tick goes on top of the patch.
  Cleared again, the tick comes off and the patch stays.
- **Where the phone draws the page, not only where the file says** (see the same heading
  under Sign). Android's renderer counts a page in whole points and, depending on its
  version, draws the page fitted into them or true to size; in the far corner of an A4 page
  the two are most of a point apart, which is a good part of a box. The picture the box was
  found in comes from that renderer, so its coordinates have to be turned back into the
  page's with the right one of the two. Which it is cannot be asked of the renderer, so the
  app finds out once per run, by drawing a small page it carries in code and looking where
  the square on it lands (`PageFit`). The tick is then in the middle of the box on every
  device, in the file as on the screen.
- **A tick box that is a form field is switched in the form.** The form keeps the state of
  each box in the file; ticking means changing that, which every viewer that shows form
  fields then displays. Drawing a tick on the page underneath would be wrong twice over: the
  form would still say "not ticked", and the field's own picture, drawn on top of the page,
  might hide the tick.
  - A box that the form shows in several places (on two pages, say) changes in all of them.
  - **Option buttons** share one field: choosing one switches the others off. Where the
    form says that one has to stay chosen, a tap on the chosen one explains that ("One
    option of this group has to stay chosen. To change it, choose another one."); where it
    does not, the chosen one can be cleared.
  - **A box the form locks** is not on offer: "The form does not allow this box to be
    changed".
  - A box without a picture of itself ticked gets one – a plain tick – because without it a
    ticked box shows as an empty one in every viewer that does not make its own.
  - Buttons to press and fields to write in are no boxes, and neither is a field the form
    hides.
  - Some forms carry a second description of themselves in another format (XFA), with its
    own copy of every value, and programs that understand it show *that* copy. It is taken
    out when a box is changed, as other form-filling software does; the first description
    is complete without it.
- **Form fields are shown on every device.** Android's renderer leaves form fields out up to
  Android 14 and draws them from 15 on (see "Opening and viewing"). Where it leaves them
  out, a ticked box of a form would look empty – and stay looking empty after it was
  ticked. So there the app draws the tick boxes and option buttons itself, on top of the
  page: the outline where the field draws one, a tick or a dot where the form says so.
  Where the renderer draws them, that is left to the renderer, and every page in view is
  drawn again after a change (a box may be on more than one). Because the app shows them, a
  form whose only fields are tick boxes no longer opens with the notice that form fields
  cannot be displayed.
- **Where a drawn box and a field are in the same place, it is the field.** Many forms have
  the outline of each box on the page and a field on top of it that draws only the tick. A
  box found in the picture that shares half its area or more with a field of the form *is*
  that field. Of a drawn box and a field next to each other, the one under the finger – or
  nearer to it – is meant.
- **A tick under something that lies on top of the page**, as under Sign: if this device
  draws what is on top and it hides the tick, nothing is changed and the message says why
  ("A tick would not show here: the PDF has a form field at this spot. Nothing was
  changed."); if this device does not draw it, the tick is placed with a warning and an
  Undo ("…Other PDF apps may show that on top of the tick."). A field that is only a place
  to type into, with nothing in it, covers nothing.
- **Checked like every edit, and for being visible.** Before a tick or a patch counts, the
  engine reads the page again – every letter must be where it was – and the device's
  renderer draws the page before and after: outside the box nothing may differ, and inside
  it the page must show what was put there (the check that Sign uses).
- **The offer is put away by whatever makes it stale**: another tap, Select or Sign being
  switched on, Undo, a page being added or deleted, a paragraph being edited, the document
  being closed. A tap that comes while an earlier box is still being saved is looked into
  once that is through and the page is up to date.
- **The strip never hides the box it is about.** When the strip comes up over the box that
  was tapped, the page is moved up just far enough for the box to be seen above it. With the
  tools hidden the strip still appears, alone, and goes again with the offer.
- **Protected (encrypted) documents take no tick** – "This PDF is protected…", as
  everywhere. A document that cannot be written to is ticked in the app's copy, with the
  banner that says so.
- **A page that cannot be added to safely takes neither tick nor patch.** A few pages are
  written so that anything put after their content would come out somewhere else, or not at
  all (content that breaks off, or that undoes a setting it never made; see Sign, where the
  same pages are refused). Their boxes are still seen and offered – whether a page can be
  added to shows only when it is tried – and the button then says "This box cannot be
  changed: the way the page is written does not allow adding to it safely. The document was
  not changed." The offer is put away with it.
- **Handing on.** A tick takes nothing out of the document, and neither does a patch (what
  it covers is still there, and that is said). A tick of the app that was cleared again was
  taken out: Save copy and Share then write the file afresh, without it (feature 10).

**Assumptions**
- **Looking at a page finds most boxes, not all, and sometimes one that is none.** What the
  finder is known not to see, or to see wrongly:
  - a box filled so solidly that no paper is left cannot be told from a block, and is not
    offered; a mark that hides more than one whole side hides the box;
  - a straight stroke from one side to the other is read as a dividing line – two boxes,
    not one box with a mark;
  - a side that is hidden by a black mark may be placed at another line, if there is one
    within about 3 points outside it;
  - letters with square insides, and the light squares of a legend, may be taken for boxes;
    the cells of a table are boxes to the finder, and one with something written in it looks
    like a marked box;
  - circles and option rings that are only drawn, `[ ]` typed with brackets, dashed
    outlines, boxes on dark paper, and outlines fainter than about a tenth of full contrast
    are not found;
  - more than a few degrees of skew, or corners rounded further than said above, and the
    thing is not a box.

  None of these changes a document by itself: the strip says what was found, and the reader
  decides.
- **The finder goes by what this device's renderer draws.** Something the renderer leaves
  out (a box that is the frame of a form field, on Android before 15) is found through the
  form instead; something drawn only by an annotation the renderer does not show is not
  found at all.
- **A patch covers the inside of the box and nothing else.** A tick that sticks out over the
  top of its box keeps the part outside. A rounded box without an outline (a white shape on
  a tinted band) whose mark reaches into all four corners may keep specks there.
- **A patch can be lifted off by whoever has a PDF editor**, and the text of a covered
  character can still be found by a search. The message says the mark is still in the file.
- **What is drawn in place of a form's boxes is the app's drawing, not the form's.** Where
  the renderer leaves form fields out, a box is shown with a plain black outline and the
  app's tick or a dot, whatever the form's own pictures look like (a cross, a filled
  square, a coloured frame). The state is the form's; the look is not.
- **A renderer lays out a page in one of two ways** (fitted into whole points, or true to
  size), as under Sign. A renderer that did a third thing would put ticks beside their
  boxes in the far corner of pages whose size is not whole points, by a fraction of a
  point – visible at once, and Undo takes it back.
- **Renderers the cross-check does not know** may treat the edge of a patch in yet another
  way. The two things found (whole-pixel rectangles; soft edges mixing) are the ones
  PDFium, MuPDF and Poppler show; Acrobat and Apple's Preview were not measured.
- **Poppler draws a line finer than a pixel on whole pixels**, moving it by up to half a
  pixel – into the place of the patch, if it goes that way. At the size of a phone's screen
  a hairline of a third of a point can lose two thirds of its ink on one side in Poppler
  (desktop Linux viewers), whichever way the patch is written; one size up it is as it
  should be. Measured and reported by the cross-check, not judged.
- Looking for a box takes a moment (the part of the page around the tap is drawn large and
  searched); on the emulators used for testing, which are many times slower than a phone,
  the strip appeared within a second or two. No real phone has been timed.

**Should be tested**
- The finder: every kind of box it should see – lines, bars, symbol characters, rounded,
  faint, on tinted ground, cells, on scans, askew, at every size and line width, where it
  falls on the pixels; marked or not for ticks, crosses, dots, hairlines, smudges; what is
  not a box; which of several boxes; taps beside a box; the colour of the paper; the
  rounding of corners.
- The engine: a tick where it was asked for, upright on turned and cropped pages, in the
  far corner of pages that are not whole points; nothing else on the page changed; the
  app's tick found again and removed – also in a file that was not made in this session,
  after an edit of the page's text, and never anything that only resembles one; a patch that is the inside of the box,
  in its colour and shape, written so that renderers do not take it for a rectangle;
  pages that leave something open or cannot be added to; undo to the byte; what lies on
  top; protected documents; handing on.
- The form: every state of tick boxes and option groups, groups that must keep one chosen
  and groups that need not, boxes shown in several places, locked boxes, boxes without
  pictures, hidden fields, buttons and text fields, XFA; undo; what other software reads
  from the file afterwards.
- The app: the offer for each kind of box, and its wording; Tick, Clear, Choose and what
  each writes; the user's file after each step; the offer going away for each reason; taps
  while something is being saved, on pages not yet measured, while selecting or signing;
  both ways a renderer may lay out a page; warnings and refusals; read-only and protected
  documents; what is drawn in place of form fields, and when; the notice for content that
  is not shown.
- The screen: the strip and its texts, also on a narrow phone and in large print; the frame
  around the box; the box kept in view above the strip; with the tools hidden.
- On devices: all of the above with the real renderer on real pages – drawn boxes, turned
  pages, scans, the far corner, forms – and what the renderer leaves of the lines of a box
  beside a patch.
- The result in other PDF software, including what their renderers leave of the lines.

**Tested today**
- engine `BoxTest` (34 tests).
  *Ticks:* `aTickIsDrawnIntoTheBoxAndNothingElseChanges` (also in the far corner of the A4
  page), `aBoxThatIsWiderThanHighGetsATickAsHighAsItIs`,
  `onATurnedPageTheTickIsUprightAsDisplayed`,
  `onEveryQuarterTurnCroppedOrNotTheTickIsUprightInItsBox` (eight pages: each quarter turn,
  whole and cut to a part that does not begin at the corner; the three points of the tick
  are read from the file and turned back into what is seen with arithmetic written out in
  the test), `aTickOnAScanGoesOnTopOfThePicture`,
  `theTickIsWhereItShouldBeHoweverThePageLeftItsState`, `aBoxHasToBeOnThePageAndHaveASize`.
  *The app's own tick:* `aTickOfThisAppIsTakenOffAgainAndThePageIsAsItWas` (found by a box
  that is a few tenths of a point off, as a second look gives it; and a copy handed on
  afterwards is written afresh without it), `ofTwoTicksOnlyTheOneInTheBoxIsTakenOff`,
  `tickingAndClearingAgainAndAgainLeavesNothingBehind`,
  `aStreamThatOnlyLooksLikeATickIsNotTakenOff` (four near misses stay; exactly what the app
  writes comes off, also in a file made elsewhere),
  `aParagraphNextToATickedBoxCanStillBeEdited` (and the tick comes off after the edit).
  *Patches:* `aMarkThatCameWithTheDocumentIsCovered` (the inside of the box to a hundredth
  of a point, written with eight points – not the way a rectangle is),
  `aPatchLeavesTheLinesOfTheBoxAlone` (24 boxes with lines from 1 point down to a third of
  a point, each a little further along the pixels and crossed from corner to corner, for
  the cross-check to measure), `aBoxWithRoundedCornersIsCoveredWithAPatchRoundedTheSame`,
  `thePictureOfARoundedPatchIsClearInItsCorners`, `thePatchHasTheColourOfThePaper`,
  `aCoveredBoxCanBeTickedAndThatTickTakenOffAgain`.
  *Both:* `undoTakesATickAndAPatchBackByteForByte`, `aProtectedDocumentTakesNoTick`,
  `aPageThatCannotBeAddedToSafelyTakesNeitherTickNorPatch`.
  *Forms:* `theBoxesOfAFormAreListedWithTheirState`, `tickingAFormBoxChangesTheFormItself`,
  `clearingAFormBoxSwitchesItOff`, `settingABoxToWhatItIsWritesNothing`,
  `choosingAnOptionSwitchesTheOthersOfItsGroupOff` (a group that must keep one chosen and
  one that need not), `aBoxTheFormLocksIsNotChanged`, `aBoxTheFormHidesIsNotOffered` (both
  ways a form has of hiding a field), `aBoxWithoutPicturesOfItsStatesIsGivenOne`,
  `aBoxThatIsShownTwiceChangesInBothPlaces`,
  `aSecondDescriptionOfTheFormIsTakenOutWhenABoxChanges`,
  `aBoxFoundBeforeThePagesChangedPlacesIsNotChanged`, `aProtectedFormIsNotFilledIn`,
  `tickBoxesCanBeLeftOutOfWhatAViewerDoesNotShow`.
- app `BoxFinderTest` (31 tests), on pictures drawn by PDFium of `boxes.pdf` and on made-up
  ones: every kind of box in the list above, at sizes from 5 to 40 points, line widths from
  a quarter of a point to two points, at every place on the pixels; marks; what is not a
  box; which box a tap means; reach; the colour of the paper (a median: white paper gives
  exactly white); rounded corners.
- app `PageFitTest` (7 tests): the two ways of laying out a page as arithmetic; reading the
  probe's picture (fitted, true to size, hard and soft edges; no answer for a blank, wrong
  or ambiguous picture); the probe document itself.
- app `BoxesTest` (31 tests), with the real engine, the real finder and the user's file,
  against a stand-in for the renderer that shows PDFium's pictures of the pages plus
  whatever the app has added since (read from the file by code that shares nothing with the
  engine), so that the app is shown its own tick:
  `anEmptyBoxIsOfferedForTickingAndTheTickGoesIntoTheFile`,
  `undoTakesTheTickBackAndThePageIsAsItWas`,
  `whatCameWithTheDocumentIsCoveredWithPaperAndTheBoxCanBeTickedAfterThat` (the patch is
  inside the box and two tenths of a point clear of its lines), `aCrossIsClearedLikeATick`,
  `everyKindOfEmptyBoxOnThePageTakesATick`,
  `aBoxWithRoundedCornersIsClearedWithAPatchRoundedTheSame`,
  `onAPageThatIsDisplayedTurnedTheTickIsWhereTheBoxIsSeen`,
  `onAScanTheTickGoesOnTopAndThePatchHasTheGreyOfTheScan`,
  `whereTheRendererSqueezesThePageIntoWholePointsTheTickIsStillInTheMiddleOfTheBox`,
  `whereTheRendererDrawsThePageTrueToSizeTheTickIsInTheMiddleOfTheBox`,
  `aTapOnAnythingThatIsNotABoxDoesNothingAtAll`,
  `aTapBesideABoxMeansTheBoxWhenItIsWithinReachOfTheFinger`,
  `theOfferIsPutAwayByWhateverMakesItStale`, `whileSelectingOrSigningATapIsNotAboutBoxes`,
  `aTapWhileABoxIsBeingSavedIsLookedIntoOnceThePageIsUpToDate`,
  `aDocumentThatMayNotBeChangedTakesNoTickAndSaysSo`,
  `aPageThatCannotBeAddedToSafelyIsLeftAsItIsAndTheReasonIsGiven`,
  `aTickUnderSomethingThisDeviceDoesNotShowComesWithAWarning`,
  `whereTheTickWouldNotShowNothingIsDrawnAndTheReasonIsGiven`,
  `aTapOnAPageThatHasNotBeenMeasuredYetIsNotLost`,
  `aTickBoxOfTheFormIsSwitchedInTheFormAndNothingIsDrawnOnThePage`,
  `theAppDrawsWhatTheFormSaysWhereTheRendererLeavesFormFieldsOut`,
  `tickBoxesTheAppDrawsItselfAreNotAnnouncedAsMissing`,
  `whereTheRendererDrawsFormFieldsItIsLeftToTheRendererAndEveryPageIsDrawnAgain`,
  `aBoxThatIsShownOnTwoPagesChangesOnBoth`, `ofAGroupOfOptionsOneIsChosenAndTheOthersGoOut`,
  `aBoxTheFormLocksIsNotOnOfferAndTheReasonIsGiven`,
  `aFieldWhoseOutlineIsDrawnOnThePageIsTheFormsBoxNotADrawing`,
  `ofADrawnBoxAndABoxOfTheFormTheOneThatWasTappedIsMeant`,
  `aButtonToPressAndAFieldToWriteInAreNoBoxes`, `undoGivesTheFormItsOldStateBack`
- app `PdfPagesViewTest`: `howFarAFingerReachesOnThePageDependsOnHowLargeThePageIsOnTheScreen`,
  `whatStandsInForTheBoxesOfAFormIsDrawnOnThePage`,
  `theBoxThatIsOnOfferIsMarkedAndTheMarkGoesWithIt`,
  `aBoxOnOfferIsNotLeftUnderTheStripThatOffersIt`,
  `whenEveryPageMayHaveChangedEveryPageInViewIsRenderedAgain`
- device: `aBoxOnThePageIsTickedWithATapAndClearedAgain` (real touches on `boxes.pdf`: the
  offer and its frame on the screen, leaving it with ✕ and with Back, the tick in the file
  and in the box on the screen, the app's tick taken off again, the sender's tick covered –
  where the patch is, how it is written, and **how much of each line of the box the
  device's renderer leaves beside it** – Undo, the offer with the tools hidden, and the box
  in the far corner of the A4 page, seen where this device's way of laying out the page
  puts it and ticked in its middle), `boxesOnATurnedPageAndOnAScanAreTickedWhereTheyAreSeen`,
  `theTickBoxesOfAFormAreSwitchedInTheFormAndShownOnEveryDevice` (what the screen shows of
  the form as it opens and after each change, whoever draws it; an option group; a locked
  box; a box on two pages; Undo back to the first byte),
  `theOfferForABoxFitsOnANarrowPhoneInLargePrint`
- cross-check: for every file with a tick or a patch (40 of them, the eight turned and
  cropped pages among them) – qpdf finds no problems, the original is an untouched prefix,
  and PDFium, MuPDF and Poppler each draw the page inside the box as the earlier page with
  the tick or patch laid over it and outside it pixel for pixel as before; for forms, pikepdf and MuPDF read the state of every tick box and option group
  that was set; and **for every covered box the three renderers draw its lines before and
  after, at the size of a phone's screen and zoomed in, and every side must keep three
  quarters of its ink** – with the same patches rewritten as plain rectangles as a control
  (TESTING.md → "What renderers make of a patch").
- **Not automated:** real forms beyond the fixtures – the finder is tuned on one page of
  boxes drawn in the ways the author could think of, and real documents will have others;
  how a tick *looks* in each kind of box (by eye, from the screenshots the device tests
  write); TalkBack reading the strip; how long looking for a box takes on a real phone;
  Acrobat and Apple's renderers; a filled-in form opened afterwards in other form software
  (the values are read back by two libraries, not by a form filler).

> **Regression note (found before release).** The first run on a device ended with "the
> outline of the box is whole" failing: after the sender's tick had been covered, the bottom
> line of the box had lost 39 % of its ink and the left line some of its own. The patch was
> exactly the inside of the box, to a hundredth of a point – every test up to then had asked
> that, and it was true. What none had asked is what a renderer makes of a patch that ends
> where a line begins. PDFium (Android, Chrome) draws a filled shape of four straight sides
> on whole pixels and, for that, up to a pixel larger; the line of a box is a pixel and a
> half wide on a phone. Read off the screenshots pixel by pixel, then measured on the desk in
> three renderers for patches written four ways and at four distances from the line (the
> figures are in TESTING.md → "What renderers make of a patch"). Two changes came of it: the
> patch is written with a point in the middle of each side, and it stays two tenths of a
> point clear of the lines. Guarded on four levels, each of which fails without the change:
> engine `aMarkThatCameWithTheDocumentIsCovered` (eight points, no rectangle operator) and
> `aPatchLeavesTheLinesOfTheBoxAlone`; the cross-check, which measures every side of every
> covered box in three renderers and, as a control, the same patches rewritten as plain
> rectangles (PDFium then leaves 58 % of a line instead of 83 %); app
> `whatCameWithTheDocumentIsCoveredWithPaperAndTheBoxCanBeTickedAfterThat` (the clearance);
> and on devices `aBoxOnThePageIsTickedWithATapAndClearedAgain`, where every line of the box
> must keep more than three quarters of its ink beside the patch (the lowest any side
> measured was 96 % on Android 7.0 and 92 % on Android 14 and 16).

---

## 13. A longer or shorter paragraph moves what is below it, and what no longer fits goes on to the next page

> New in version 1.2. Every paragraph that is saved in the editor of feature 6 goes through
> it; there is nothing to switch on.

**What it does.** When the new text of a paragraph takes up more lines than the old, what is
below it on the page goes down by the difference; when it takes up fewer, what is below comes
up. That is what a word processor does without being asked, and what a PDF has no notion of:
a page of a PDF is a set of things at fixed places, and nothing in it says that one line
follows another.

When what is below would come to stand lower than **the lowest line that text stands on in
the pages of the document**, it does not stay on the page: everything from the first line
that would pass that point goes on to the next page. If the paragraph itself has more lines
than its page has room for, its last lines go on as well. Where the next page carries on
from this one, they are put at its head and what that page had moves down to make room –
and what no longer fits *there* goes on to the page after it, and so on until a page has
room. Where it does not – the document ends, a chapter ends, the next page is a table on
its side – a page is added for it. Text of more than a page gets as many pages as it takes.

Three things are looked after at the foot of a page, where a reader would not think twice:
- **White space is used up first.** What stands at the foot with white space above it – the
  line to sign on under a letter, a signature put low on the page – stays where it is, and
  the text above comes down towards it for as long as an empty line is left between them.
  Only then does it go on to the next page.
- **What stands in the margin belongs to the page.** Initials in a corner, a stamp, a stripe
  across the foot stay where they are, whatever the text above them does.
- **A label is not parted from what stands under it.** Lines to write on, a box for remarks,
  a signature under the closing of a letter and the rule under the last row of a table go on
  to the next page with the short line they stand under, and never without it.

What moves: text, rules, shapes, pictures, the rows of a table, and what lies *on* them – the
highlight on a line, the link on a word, the tick in a box, the field of a form beside its
label. A frame around the text and the lines that run down a table are not moved but made
longer or shorter. What does not move: what every page has (running heads and feet, page
numbers and the rules beside them), what is as large as the page (a ground, a border), text
that runs up the margin, a column beside the one that was edited, a picture the text runs
beside, what stands by itself in the margin at the foot.

**What is marked on the paragraph stays on its words.** A highlight, an underline, a
strike-out, a squiggly line and a link are boxes that lie on a page; nothing in the file ties
them to the words under them. When the paragraph is edited, its words stand elsewhere
afterwards – further along the line, on another line, on the next page – and some of them
are other words. Each mark is put round the same words where they stand now: one box for
each line they stand on, as high as it was and in its colour. Words typed in between marked
words are marked, words typed in front of the first or behind the last are not, and a mark
whose words were all taken out is taken away. This happens in every edit of a paragraph,
whether anything below it moves or not (so also with `reflow = false`).

`PdfSession.replaceParagraph` reports what happened in `ParagraphEditResult.flow`:
`MOVED` (with `movedBy`, in points, down when positive), `NOT_NEEDED` (as many lines as
before, nothing below the paragraph, or everything below it stayed because the paragraph
grew into white space) or `LEFT_IN_PLACE` with the reason in
`flowObstacle`. For an edit that went beyond its page the result also says how far:
`lastPageChanged` (the last page that is not what it was), `pageAdded` and `pagesAdded`
(the first page that was added, and how many; -1 and 0 when none was), and
`linesOnNextPage` (how many lines of the paragraph itself stand on the pages behind its
own).

**Decisions**
- **Nothing is redrawn; things are drawn elsewhere.** The content of a page is a program:
  what an operator draws depends on everything before it – fonts, colours, transforms,
  clipping. Taking operators out and putting them back somewhere else breaks that in more
  ways than can be listed. So the content is kept as it is and drawn twice, through two
  copies that each leave things out: one draws what stays, the other draws what moves and is
  placed lower or higher by the distance (`FlowWriter`; the copy is a form XObject inside an
  `/LSPFlow` block). Every letter and line is drawn by the operators that drew it before, in
  the state they were in. The page stays one level deep however often it is edited: a moved
  block is never drawn inside another.
- **The order of reading is kept.** New text is written at the end of the content, as
  before, but the page is read in the order it had: the reader of the engine counts the
  operators that were there (`rank`) and puts edited and moved text back where it stood
  (`LayoutAnalyzer.restoreEditedOrder`), also beside the other cells of its row. Text that
  an edit wrote is read block by block (`Glyph.editBlock`): it is never taken for one line
  with other text merely because that text happens to come just before it in the content.
- **"Below" is found from where things are** (`FlowPlanner`, which knows nothing of PDF and
  is tested with boxes):
  - a line of text is below when its baseline is below the paragraph's last one; a rule or
    picture when its top is – so the rule under a row moves and the underline of the last
    line does not;
  - **a paragraph is never pulled apart.** Where the cut would run through other text, that
    text is either a taller cell of the same row (then the cut moves down to its end, and
    what is below moves only by as much as the edited cell outgrows it), or another column
    (then only what is below the paragraph in its own column moves). The two are told apart
    by what lies beside what: the cells of a row begin level, the paragraphs of a
    neighbouring column begin wherever the one before ended;
  - **everything that moves, moves by the same distance.** Spacing stays as it was.
- **A row of a table gets no lower than its tallest cell**, and a cell that grows into room
  its row already has moves nothing. A move of less than a tenth of the type size is not
  made.
- **What the paragraph stands in or on.** A frame or panel of straight lines around the
  paragraph is made longer with it. A picture it stands on and a shape that is bent – an
  oval, a balloon – cannot be. The paragraph grows on them as far as they go (its
  descenders stay a quarter of the type size clear of their lower edge), and nothing moves
  for it: what stands below the picture stands below the picture, however long the
  paragraph on it is. A line more than that is refused (`FRAME_FULL`). So is any growth
  where something that does not move begins within the paragraph's last line – a signature
  put over its end (`ENTANGLED`): there is no saying where "below the paragraph" begins.
  In both cases the paragraph is changed in the room it has, which is measured in the same
  way (feature 6, "The room a paragraph has"). A tint behind some words of the last line
  says nothing: what is below moves as if it were not there.
- **In columns**, what stands under both – a rule, a note across the page – makes room only
  when the growing column reaches it, and does not come up while the other column is as
  long as it was. Nothing that moves is brought nearer to something that stays than it was
  to what stood above it before.
- **A deleted paragraph** (empty text) is closed up by the paragraph and the smaller of the
  two spaces it stood between: between paragraphs set alike the next one takes its place; a
  heading that follows keeps the distance it had. What was set well apart from the
  paragraph – more than three empty lines – comes up by the height of the paragraph and no
  more: a line at the foot of a form is not drawn up to the top of the page.
- **What every page has is found by looking at the pages beside it** (`FlowSurvey`): a line
  in the top or bottom 15 % of the page that stands at the same place on a neighbouring
  page, the same but for numbers ("Page 3 of 12"). That goes for whole paragraphs only – the
  first lines of a list that carries on are text. A lone page number at the very foot is
  known without a second page. Such lines are edited in the room they have
  (`NOT_BODY_TEXT`).
- **How far down a page goes** is taken from the document, as asked for: the lowest line
  that text stands on in its pages. The page is compared with the two pages before and
  after it and six pages spread over the document, as far as they are of its size; running
  heads, page numbers and what else every page has do not count. Where two of them end on
  the same line, in the lower 30 % of the page, pages are full there. Otherwise a margin as
  wide as the one at the top is kept at the foot, and never less than the page has already.
  (Not every page of a document is read for this: a document of a thousand pages is edited
  as quickly as one of ten. The price is that the answer can differ by a line between
  two places of a document whose pages do not end alike.)
- **A field of a form that stands free on the page** – a button, a line to write on, with
  nothing drawn under it – is a thing on the page like a picture: it moves when it is below
  the paragraph, is in the way when it is not, and counts when the page is full. A field in
  the bottom margin stays there. (Fields that lie on something – a box drawn for them, a
  label – go with that.)
- **When it is not done.** Moving is only done where it can be done well; otherwise the
  paragraph is changed in the room it has, exactly as feature 6 describes, and the caller is
  told why:

  | `flowObstacle` | When |
  |---|---|
  | `SWITCHED_OFF` | the caller asked for it (`reflow = false`). The app does so only where the engine and the screen do not count the same pages – a file whose list of pages is damaged –, because what moves to another page is told to the screen by page number |
  | `NOT_BODY_TEXT` | the paragraph is a running head or page number, or does not run straight across the page |
  | `ENTANGLED` | other text lies across the paragraph's last line; something that cannot move begins within that line (a picture or a stamp put over the end of the paragraph); or something that stays is where moved things would go |
  | `COLUMN_FULL` | the text is in columns and this one has no room |
  | `COLUMN_FULL` (again) | the page is full and columns of text stand side by side at its foot: their lower ends cannot go to another page together |
  | `FRAME_FULL` | a frame around the text would have to grow out of the part of the page that is in use, or out of what it is clipped to; the paragraph is in a frame or a table with lines down it and would have to go on on the next page; or it stands on a picture or in a shape that cannot be made longer (an oval, a balloon) and would leave it by its foot |
  | `PAGE_FULL` | the page is full and what no longer fits cannot go to another page: light or unseen text, which is only read on the ground it stands on |
  | `TOO_FAR` | what no longer fits would fill more than twenty pages, or holds something larger than a page |
  | `PAGE_LAYOUT` | the page is written in a way that does not allow drawing part of it elsewhere (text used as a clipping path that is never closed, content that cannot be read to its end) |
  | `FAILED` | the move was made, did not pass its own check or the check of the app, and was taken back (see below) |

- **Checked before it is kept.** After writing, every page that was touched is read again
  and compared with the plan: every letter and every line, shape and picture that was there
  is there now – where it was, where it was sent on its page, or where it was sent on
  another page; nothing else is there but the new text, on the lines planned for it
  (`ParagraphFlow.verify`). If not, the whole step is taken back – pages that were added
  included – and the paragraph is changed in place instead.
- **One step for Undo**, like every edit, however many pages it changed or added; and a
  copy handed on holds nothing of the old text.
- **A paragraph that keeps its number of lines moves nothing** and is edited as before,
  without the page being taken apart.

**Decisions: in the app**
- **On for every paragraph that is saved.** The editor has no switch for it: a paragraph that
  gets longer pushing down what follows is what anyone who has used a word processor
  expects. Where nothing can move, the paragraph is changed in the room it has, as before.
- **The message says what happened**, in one sentence, and offers **Undo** whenever something
  besides the paragraph moved – the reader asked to change a paragraph, not the rest of the
  page, and may not have expected that:

  | What happened | Message |
  |---|---|
  | what follows went down its page | "Saved. What follows was moved down to make room." |
  | what follows came up | "Saved. What follows was moved up to close the gap." |
  | it went on to the next page, or through several | "Saved. What follows was moved down to make room, on to page *N*." (the last page it reaches) |
  | the paragraph itself goes on at the head of the next page | "Saved. The paragraph now goes on at the top of page *N*, and what followed it was moved along." |
  | pages were added | "Saved. What no longer fitted went on to a new page, page *N*." / "… went on to *K* new pages, from page *N*." |
  | nothing had to move: as many lines as before, or the paragraph grew into white space | "Paragraph saved" |
  | nothing could move, and the paragraph was made smaller or runs over | the message of feature 6, followed by why: "Saved. The text was made smaller to fit, because what follows could not be moved: *reason*" |

  The reasons, one for each `flowObstacle` (none for `SWITCHED_OFF`, which is the app's own
  doing): "this text is not part of what runs down the page (a heading or foot of the page,
  a page number, or text at an angle).", "other things overlap the end of the paragraph.",
  "the paragraph is in a column, or beside something, with no room left below it.", "the
  paragraph is in a box or table that cannot grow.", "the page is full, and what no longer
  fits would not show on a page of its own.", "this page is put together in a way that does
  not let parts of it be moved safely.", "it would take more new pages than one edit may
  add.", "moving it was tried, but the result did not pass the checks, so it was taken
  back.". A paragraph that fitted where it was gets the plain "Paragraph saved": there is
  nothing to explain.
- **The screen redraws every page that changed**, from the paragraph's page to the last that
  what moved reached, and reads the highlights and boxes of the form on them again (they
  move with the text).
- **Where pages were added, the reader stays where they are.** Pages behind the added ones
  have other numbers now, so the pages are laid out afresh – but the place on the screen is
  kept, and the pages in front of the added ones keep showing their pictures until the new
  ones are drawn, as after any edit of one page. Nothing jumps, and nothing goes white for
  a moment. The page of the paragraph is brought into view if it is not in view. Undo of
  such an edit takes the added pages away in the same way.
- **The app's own check of the save** (the same gate every edit passes before it may
  replace the user's file, feature "Saving") is told what moved where and which pages are
  new, and checks it with the device's own renderer:
  - outside the paragraph, what moved and what came in, every changed page looks exactly as
    it did (as for every edit);
  - **everything that moved looks at its new place exactly as it looked at its old one**:
    the page it came from is drawn shifted by the distance – a fraction of a pixel as much
    as whole ones – so that what stood there lands where it went, and the two pictures are
    compared inside the moved parts (one pixel in from their edges, where the soft border
    of a neighbour that did not move may reach in);
  - **a page that was added is empty paper** but for what went on to it;
  - the pages behind added ones look exactly like the pages they were, one place further on.
  If any of that fails, the moving is taken back and the paragraph is changed in the room
  it has (`FAILED`), and the message says so.

**Decisions: what no longer fits**
- **What leaves the page** is everything from the first thing down that would pass the
  lowest line (for a picture or a rule: whose lower edge would pass where the page's content
  ends). The page is cut at one height, like a sheet of paper – a paragraph may be parted
  there, as it is wherever a text runs from page to page. What is drawn as one goes as one:
  lines and boxes that touch (the grid of a table) are not parted, and when one of them
  leaves, all of them leave, with everything from the highest of them down.
- **An existing page is written on only when it carries on from this one.** That is taken
  to be so when this page was full (its text went down to within three lines of the lowest
  line) and the next page is of the same size, turned the same way, can be taken apart,
  has no ground or picture of its own that fills it, begins at the top (a page whose text
  begins more than three lines lower begins something: a chapter) and has room for what
  comes. A page that ends early ends there for a reason – a chapter is over, a letter is
  signed – and what follows it is something else: nothing is put in front of it.
- **Otherwise a page is added**, right behind the page. It is as large as that page (its
  boxes and the way it is turned are copied, also where they are inherited from a node of
  the page tree, are no whole numbers or do not begin at 0, 0) and holds nothing but what
  went on to it: no running head, no page number. A head could be copied, a page number
  could not be made up – "Page 4 of 4" on a fifth page would be wrong –, and half of what
  every page has is worse than none. In the numbering other viewers show (page labels) the
  added page goes on from the page it follows, and the pages behind it count on; bookmarks
  and links lead to the pages they led to.
- **Where it stands on the page it goes to.** The first line that went on stands on the
  first line of that page, and what follows it keeps its distances. On a page of a book,
  where the text stands nearer the inner edge, it begins at the margin of the page it is on
  now. What the page had moves down by what came in: when the page end had parted a
  paragraph, its text carries on in the paragraph's line spacing; when a paragraph ended
  with the page, the paragraph's distance is kept between what came in and what was there.
- **The paragraph itself goes on.** A paragraph with more lines than fit above the lowest
  line is set as far as it goes; its remaining lines are set at the head of the next page –
  in the same type, as far in, and in the paragraph's own line spacing – and what was below
  it follows them at the distance it had to its last line. Both parts are text of the
  document like any other, and are read as one paragraph on each page.
- **Text of more than a page.** When what no longer fits is more than the next page could
  take in, pages are added right behind the paragraph's page for all of it – the lines of
  the paragraph fill them one after the other, and what was below follows on the last, or
  on one more – and the page that followed is left as it was. One edit adds twenty pages at
  most; beyond that (`TOO_FAR`) the paragraph is changed in the room it has, as it is
  wherever nothing can be moved.
- **How far a change may reach.** An edit changes eight pages at most. Where a line more on
  one page would move a line on every one of thirty full pages that follow, none of them is
  touched: a page is added right behind the paragraph's page instead. An edit stays quick,
  what it did can be seen at a glance, and the check that compares pages has eight to
  compare.
- **What cannot go on.** A frame around the paragraph and a table with lines down it are
  not cut in two (`FRAME_FULL`) – a table that is *below* the paragraph goes on whole. Two
  columns at the foot of a full page are not carried over (`COLUMN_FULL`): what stands in
  the second belongs after the *end* of the first. Light or unseen text that does not sit
  on something that leaves with it stays where its ground is (`PAGE_FULL`): white letters
  on a picture would be white on white on a page of their own, and the unseen text of a
  scanned page belongs to the scan.
- **What lies on the text goes with it**, to the page it goes to: links, highlights, the
  fields of a form. A highlight or link over several lines of which some stay and some go
  becomes two, one on each page, each over its own lines.
- **Nothing is brought back.** When a paragraph gets shorter, what is below it on its page
  comes up, and the page then ends higher; text that stands on the next page stays there. A
  file does not say whether a page ends where it does because it was full or because its
  author wanted it to end there. Text is taken on when it has to be, and never back. (The
  request reads "potentially intelligently moving everything up": what is on the same page
  does move up; pulling text back across pages is the one part that was left out, for this
  reason.)
- **Nothing that is drawn leaves without the words it belongs to.** Where no line of text
  would leave the page – only a rule, a box or a picture that stands lowest and has no room
  to go down, while the text above it has – two things are looked for above it. The *label*
  it stands right under: a paragraph of one or two lines, no more than an empty line above
  it (two sizes of the type from its baseline). It goes on as well: "Remarks:" with the box
  for them, the closing of a letter with the signature under it, a caption with its figure.
  And the *series* it carries on: rules or boxes of one length, one under the other and no
  more than 12 mm apart, go together – lines to write on, and so on up to their label. A
  line to write on alone on a new page says nothing. Running text is no label: a figure
  under the last line of a long paragraph goes on by itself.
- **The same means as within a page.** What goes to another page is not written anew: the
  page it comes from is drawn there once more, with everything else switched off and placed
  where it belongs (`FlowWriter`, a form XObject in an `/LSPFlow` block of the receiving
  page). Every letter keeps its font and every picture its data – nothing is copied but the
  list of operators. Read by this app, what came in stands before the text the page had,
  after its running head.

**Decisions: the foot of the page**
- **White space is used up before anything leaves the page.** Where something would have to
  leave, the page is looked over from there upwards for white space: a place where what
  moves stands more than three empty lines below what is above it (edge to edge, in sizes
  of the type). What stands there was put there – a line to sign on at the foot of a letter,
  a note at the foot of a form, a signature – and not left there by the text. It stays, with
  everything below it; what is above comes down towards it. The lowest such place is taken,
  so that as little as possible stays behind, and one empty line is always left: with less
  the two would read as one paragraph. A page that takes lines in from the page before it
  uses up its white space in the same way before it passes anything on (not the white
  above its first line: that is where the lines come in).
- **… but only then.** While everything still fits, everything below the paragraph moves
  together and keeps its distances, as in a word processor. And where the paragraph itself
  has more lines than the page has room for, what is below goes on with it: white space
  under a paragraph that has left the page is of no use to it. Columns are not held either.
- **Once the white space is used up, what was held goes on like the rest.** From then on it
  is text below the paragraph like any other, and comes up with it when the paragraph gets
  shorter. Nothing is remembered about a page from one edit to the next; Undo is what puts
  a page back exactly.
- **What stands in the margin at the foot belongs to the page.** A picture more than half of
  which is below the lowest line that text may stand on, or a rule or shape that begins more
  than a line (1.2 sizes of the type) below it, is in the margin: initials in a corner, a
  stamp, a rule or a stripe across the foot. It stays where it is when the text gets longer
  and when it gets shorter, and it is in nobody's way: the last line of the text may stand
  beside it as before. This is how it is told from what every page has (see above) where no
  second page shows it – initials are on this page only.
- **Unless it belongs to the text.** It lies on a line of text (by three quarters of the
  line's height) or touches something that is part of the text: a signature on the rule to
  sign on goes with that rule and its label. Or it is a rule or box, within the width of the
  text, right under a label or the next of a series (as above): the lines to write on under
  "Notes:" at the foot of a form, the rule under the last row of a table. Those go down, up
  and on with their label.
- **A picture in the margin is the page's, even right under the last line.** That is where
  initials are put, on every page of a contract, and they must not follow a line of text to
  the next page. A signature put in the margin under "Yours sincerely," on a full page
  cannot be told from them and stays as well (see the known limits). A stripe or bar that
  reaches across the page beyond the text is the page's too, however near the text it is.

**Decisions: what is marked on the paragraph**
- **Which marks.** Text markup – highlight, underline, strike-out, squiggly line – and
  links: the annotations that mean *these words*. Whatever else lies on a paragraph (a note,
  a stamp, a drawing, a field of a form) has a place and no words; it stays, or goes with
  the line it lies on, as before.
- **A box is the paragraph's when it covers letters of the paragraph and of nothing else.**
  A letter counts when its middle is in the box, on a line the box overlaps by half its own
  height or half the line's. A box that also covers other text – one rectangle drawn over
  the end of one paragraph and the beginning of the next, a link round a whole block – is
  not tied to this paragraph's words and is left as it is. A mark with a box for each line,
  some on this paragraph and some on the next, is followed here and moved there.
- **Which words are the same** is found by comparing the old text with the new, word by
  word: the longest run of words that both have, in the same order, are the words that
  stayed (`WordMarks.paired`; what both texts begin with and end with alike is taken first,
  so the usual edit – a change in one place – costs nothing). A word is the same word with
  a comma behind it or without, in a bracket or not, with a capital or without: "costs" is
  "Costs,". From that, as in a word processor:
  - a word that stayed keeps its mark, wherever it stands now;
  - words put in *between* marked words are marked – the mark ran from the one to the
    other, and still does;
  - words put in in front of the first marked word or behind the last are not marked, and
    neither is a comma or a bracket put beside it;
  - words put in *the stead of* marked words are marked. Where several words were replaced
    by others and only some of them were marked, each new word stands for its share of the
    old ones, in their order, and is marked when at least half of that share was: one word
    in the stead of two marked words and a third is marked; one word in the stead of a
    whole sentence that had a marked word in it is not;
  - a mark that began or ended inside a word (a box drawn by hand) begins or ends at the
    same letter.
- **A mark whose words are all gone is taken away**, and with it the window its note opens
  in and the replies to it. Left on the page, it would mark whatever stands there now. Undo
  brings all of it back.
- **One box for each line.** Where the marked words stand on two lines now, the mark has two
  boxes; where they have come to stand on one, one. Text markup stays one annotation. A
  link that has only a rectangle – most links – cannot go round the end of a line: it
  becomes one link for each line, all leading where it led. A link that has a box for each
  line stays one link, and its outline keeps the margin it had round its boxes.
- **Where the page ends between marked words** the mark is parted: an annotation lies on one
  page, so there is one on each – as for marks that go on with lines that were only moved.
- **Height and reach are kept.** How far the box rose above the baseline and dropped below
  it, and how far it reached beyond its first and last letter (up to half the size of the
  type: a box drawn to the edge of the column was not drawn round its words), are taken
  from the boxes it had, and made smaller with the type where that was made smaller.
  Colour, opacity, author and note stay as they are.
- **The mark is drawn anew for the boxes it has**: a highlight as this app draws one (the
  boxes filled in its colour, the text showing through), an underline as a line just under
  the baseline, a strike-out as a line through the middle of the small letters, a squiggly
  line as a zigzag under the baseline – in the mark's colour, a fifteenth of the box's
  height thick. What it looked like before was drawn for the boxes it had. Most viewers
  would draw a mark that has no drawing of its own from its boxes, but not every one does,
  and not all alike; so none is left without.
- **The new boxes are worked out, not measured**: from the lines as they were set – where
  each begins (`TextSetter.startOf`), the widths of its characters in the font they were
  written in, the stretch of a justified line – along the direction the paragraph runs, so
  also on pages that are shown turned. The tests then measure: they read the page again and
  ask which words lie under each box.
- **Where the paragraph's text cannot be tied to its letters one for one** – what the editor
  showed is not what the letters on the page spell out, character for character – nothing
  is followed, and marks stay where they were, as in 1.1. Better no change than a mark on a
  guess.
- **Words parted at the end of a line** ("reno-" / "vation") are one word in the text; the
  hyphen is on the page only. A mark over both parts is one box round the whole word
  afterwards, a mark over one part lies on those letters of it.

**Assumptions**
- A mark means the words under it and not the place on the page: when the words move, the
  reader wants the mark on the words.
- Who types between two marked words wants the new words marked; who types beside a mark
  does not.
- A box that covers letters of two paragraphs was not drawn round the words of either.
- What is told from geometry alone can be wrong. The rules are chosen so that a wrong
  reading leaves things where they are rather than moving the wrong ones.
- What stands more than three empty lines below the text above it was put where it is, not
  left there by the text.
- A picture in the bottom margin is initials or a stamp; a rule or box right under a short
  line is that line's – a line to write on, not decoration.
- A full page that is followed by a page of the same kind which begins at the top carries on
  on that page. (A page break that was put after a full page on purpose cannot be told from
  one that just happened.)
- Nobody types more than twenty pages into one paragraph, and an edit that would change more
  than eight pages is better served by a page of its own.
- A page's own way of spacing lines is the best guide for a line that becomes two: the
  spacing is taken from the nearest paragraph of the same size, then from the page.
- Readers of PDF other than this app read text in the order of the content, where edited
  text comes last. Only this app restores the order. (Selecting and copying in other apps
  is affected; how the page looks is not.)
- A renderer draws a page that is shifted by a distance with every line and letter on the
  same pixels, with the same soft edges, as it draws them on a page where they were moved by
  that distance. Checked on the computer with PDFium, the renderer Android uses: no pixel
  differs at scales from 0.85 to 2 and distances that are fractions of a pixel, where an
  unshifted comparison differs in some 50,000. The device tests check it on Android 7, 14
  and 16.

**Known limits**
- **Where nothing can be moved** (the table above) the paragraph is changed in the room it
  has (feature 6, "The room a paragraph has"): set smaller, to 60 % at most, so that it
  stays above what is under it and inside what is around it, and only then allowed to run
  over what follows – and the result says so (`overflowed`).
- The message names the last page that what moved reached, not every page on the way, and
  says nothing of highlights, links or signatures that went along.
- Something that is drawn half see-through over both what moved and what stayed cannot be
  pictured the same at the new place; the app's check turns such an edit down, and the
  paragraph is changed in the room it has.
- **A panel with rounded corners is made longer between its corners only.** Where the
  paragraph ends beside the rounding of its lower corners, the panel is not cut there: the
  paragraph is changed in the room the panel has and set smaller if need be.
- Something that is drawn over a few words of the last line and reaches below it without
  being a plain tint – a ring round them, a small picture among them – is taken for a
  neighbour in the paragraph's row: what is below moves by as much as the paragraph
  outgrows it, which is a little less than it grew.
- Frames and tables with lines down them are not split between pages, and a column that is
  full is not carried over into the next column.
- **No rules of typesetting are kept at the foot of a page.** A heading may come to stand
  last on a page, and a single line of a paragraph may stand alone on the next (widows and
  orphans). Footnotes are not known as such: they are text at the foot of the page and go on
  like any other.
- **A page that is added has no running head and no page number**, and printed page numbers
  ("Page 2 of 4"), tables of contents and references to pages are not changed. In a book
  whose margins differ between left and right pages, the added page has the margins of the
  page before it, and the pages behind it change sides.
- When more than a page of text is added on a full page, the pages that are added end
  where the text ends, and the page that followed begins where it began – in the middle of
  a paragraph, if it did.
- Bookmarks and links that lead to a *place* on a page lead to that place still, also when
  what stood there has moved down or on to the next page.
- In a tagged (accessible) document, what was moved is not described anew for screen readers.
- When a column gets shorter, what stands under both columns stays where it is.
- **Marks follow words in the edited paragraph only**, and only text markup and links do.
  A note, a stamp, a drawing or a field of a form on the paragraph stays where it was or
  goes down with the line it lay on. An underline or a coloured ground that is drawn into
  the page (not an annotation) stays where it was (feature 6).
- A mark that had a look of its own – an underline twice as thick, a highlight with rounded
  ends – is drawn in the plain look afterwards.
- A link that comes to stand on two lines is two links: a screen reader announces it twice.
- Where a sentence is written anew, marks on single words in it are taken away rather than
  put on a guess (the share rule above); marks on words that stayed are kept.
- In a paragraph of more than some 1,400 words that is changed at both ends at once, the
  words in between are not compared one by one (two million pairs at most): what stands
  between the two changes counts as put in their stead.
- A mark that the end of a page parted stays two when the text gets shorter again: text is
  not brought back from the next page.
- Something that stays and was drawn *after* text that moves (a stamp laid over it) is drawn
  before it afterwards. On pages where things do not lie on each other – nearly all – that
  changes nothing.
- How lines are grouped into paragraphs is worked out anew whenever a page is read. Text
  whose line spacing is unusual for its page may be grouped differently after an edit
  elsewhere on the page changed what is usual (the totals of an invoice, set wider than its
  rows, are read as three lines after a cell above them was edited). Nothing moves by this;
  a later double tap offers a different stretch of text.
- Cells of a table without any lines that are centred on their rows may be read as columns;
  columns whose paragraphs happen to begin level are read as rows.
- Text is never brought back from a later page when a paragraph gets shorter (see the
  decision above).
- **Everything that moves on a page moves by the same distance.** What stands near the foot
  does not go down part of the way: it either stays (white space) or goes with the text. So
  where less than one empty line would be left above it, it goes on to the next page
  although a little white is left on its own.
- What was held at the foot while white space lasted is text like the rest afterwards: it
  comes up when a paragraph above it gets shorter, and so may end a line or two higher than
  it stood before the paragraph was made longer and shorter again. Undo puts it back exactly.
- A signature put *in the margin* right under the last line of a full page ("Yours
  sincerely,") is taken for the page's, like initials, and stays when that line goes on.
  One that lies on the line or on the rule to sign on, or stands under the closing above
  the margin, goes with it.
- A thin rule within the width of the text right under a short last line is taken for that
  line's; if it was decoration, it goes on with the line. (A rule further down, or a stripe
  across the page, stays.) And a paragraph of three lines or more is no label: what stands
  under it goes on without it, and a rule under it in the margin stays.

**Should be tested**
- The rules of the planner one by one, on made-up pages: growth, shrinking, deletion, rows
  and columns, frames, pictures, what stays, refusals.
- A paragraph on a picture, in an oval, in a panel beside a taller cell; something that
  begins within its last line; a tint behind some of its words – on made-up pages and on
  real ones, with the same answer from the edit in place.
- Real pages of each kind: running text with heads and feet, a table with rules, a tinted
  panel, two columns, text beside a picture, labels with text beside them, forms drawn
  twice, pictures written into the content, shadings, a turned page, a page that cannot be
  taken apart.
- That *everything* else on the page is where it was or lower by exactly the distance, in
  the order it was read in, and that other pages are untouched – not only that the things
  expected to move did.
- What lies on the page: links, highlights (also across rows that are pulled apart), ticks,
  form fields.
- Edits one after another on the same page, undo of each, text that was moved being found,
  selected, highlighted and edited again.
- That other PDF software draws moved things at the new place exactly as it drew them at
  the old one.
- Every paragraph of every test document, made longer, shorter and empty.
- What no longer fits: onto the next page that carries on, with that page's content moving
  down; a paragraph parted by the page end, before and after the edit; the paragraph itself
  going on; a page added at the end of the document and between two pages; through several
  full pages until one has room; the distance between paragraphs where a paragraph ended
  with its page; mirrored margins; pages that must not be written on (a chapter opening, a
  page of another size, a plate, columns); the limit of eight pages; text of more than a
  page, and the limit of twenty; light text; columns and tables at the foot of a page.
- The page that is added: its size where that is inherited, fractional or offset; its place
  in the page tree; page labels, bookmarks and links afterwards.
- Highlights and links that go to another page, whole or in part; pictures and rules that
  go on with the text; a picture put on the page with this app (a signature).
- Edits one after another across pages: a page that took text in takes in more, is edited
  on, gives nothing back; undo of each; a saved copy; what happens when the save is turned
  down.
- That other PDF software shows what went to another page exactly as it showed it on the
  page it came from, shows an added page empty but for that, and counts the text once.
- What is marked on the edited paragraph: marks that go along the line, to another line and
  to another page; one box that becomes two and two that become one; words put in between,
  beside and in the stead of marked words; words taken out, and all of them; punctuation
  and capitals changed; a mark that ends inside a word; words parted at the end of a line;
  each kind of markup, a hidden mark, marks made by other programs (boxes in either order
  of corners, nothing but a rectangle); links with a rectangle and with a box for each
  line; a note and a reply on a mark that goes; centred, right-aligned and justified text;
  turned and cropped pages; type that was made smaller; a mark over two paragraphs; a box
  over other text; undo of each step – and that other PDF software reads the same words
  under each mark and draws it there.
- In the app: each message, with Undo where something besides the paragraph moved, and the
  reason where nothing could; the pages that are drawn again; the reader's place and the
  pictures in front of added pages kept; Undo of each; the app's check of a save accepting
  what is told truthfully and turning down a wrong distance, a wrong page of origin and a
  page that is said to be new and is not, or that holds more than what went on to it – on
  devices, with their own renderer.
- The foot of the page. White space: one place, several, none; as many lines as leave one
  empty line, and one more; a frame that grows towards what is held; the paragraph itself
  going on; a page that takes lines in; a line to sign on and a signature on real pages,
  with undo of each step. The margin: a picture and a rule by themselves, a signature that
  lies on its rule, initials put on a full page with this app, a stripe across the page.
  A label and what stands under it: a box, lines to write on (with room for the label and
  without), a signature under a closing, the rule under the last row of a table, running
  text that is no label; the same lines coming up with their label when the text gets
  shorter.

**Tested today**

| Test | Where | Covers |
|---|---|---|
| `FlowPlannerTest` (67) | engine | the rules, with boxes: `everythingBelowTheParagraphMovesByAsMuchAsItGrows`, `inATableTheRowsBelowMoveAndTheCellsOfTheSameRowStay`, `aRowGetsNoLowerThanItsTallestCell`, `inColumnsOnlyTheColumnOfTheParagraphMoves`, `twoLanguagesSideBySideAreRowsAlthoughBothSidesAreRunningText`, `whatLiesAcrossBothColumnsBelowThemMakesRoomOnlyWhenItHasTo`, `aThinRuleBelowBothColumnsIsNotPulledUpThroughTheOtherColumn`, `textBesideAPictureMovesAndThePictureStays`, `aFrameWithRoundedCornersGrowsBetweenItsCornersOnly`, `aHeadingThatFollowsADeletedParagraphKeepsTheDistanceItHad`, `whatIsSetWellApartFromADeletedParagraphComesUpByTheParagraphAndNoMore`, `whatStandsBesideALineAndReachesALittleBelowItKeepsTheRowAsItIs`, `aFullColumnIsRefused`, `otherTextAcrossTheLastLineOfTheParagraphIsRefused` and twenty-six more. What the paragraph stands in or on: `aParagraphOnAPictureHasTheRoomThePictureGivesItAndNoMore` (also in a balloon), `whatBeginsWithinTheLastLineOfTheParagraphLeavesItNoRoom`, `aTintBehindSomeWordsOfTheLastLineSaysNothing`, `aFrameOfStraightLinesIsNoNarrowerForTheParagraphThanForItsNeighbour`. What no longer fits: `whatPassesTheLowestLineOfTextLeavesThePageFromThereDown`, `whatStandsBesideTheFirstThingThatLeavesLeavesWithIt`, `aLineThatBeginsAboveTheFirstThingThatLeavesStays`, `aParagraphThatGoesOnOnTheNextPageTakesAllThatIsBelowItAlong`, `aParagraphInAFrameOrAColumnDoesNotGoOnOnTheNextPage`, `theLowerEndsOfTwoColumnsDoNotLeaveThePage`, `theLastRowsOfATableLeaveThePageTogether`, `aTableWithLinesDownItIsNotPartedByTheEndOfThePage`, `whatIsDrawnAsOneLeavesAsOne`, `aPageThatTakesInLinesMovesItsTextDownAndPassesOnWhatNoLongerFits`, `aPageInColumnsThatIsFullTakesNothingIn`. The foot of the page: `whiteSpaceIsUsedUpBeforeAnythingLeavesThePage`, `theLowestWhiteSpaceIsTheOneThatIsUsed`, `theSpaceBetweenParagraphsIsNotWhiteSpaceToUseUp`, `aFrameThatGrowsComesDownTowardsWhatIsHeldLikeTheTextInIt`, `whenTheParagraphItselfGoesOnEverythingBelowItGoesWithIt`, `aPageThatTakesLinesInUsesUpItsWhiteSpaceToo`, `whatStandsInTheMarginAtTheFootStaysAndIsInNobodysWay`, `aBoxThatHasToLeaveTakesTheLabelItStandsUnderAlong`, `linesToWriteOnLeaveThePageTogetherAndTheirLabelWithThem`, `aSignatureUnderTheClosingOfALetterTakesTheClosingAlong`, `aPictureUnderRunningTextLeavesByItself`, `theRuleUnderTheLastRowLeavesWithItsRowAndTheRuleAboveItStays` |
| `FlowSurveyTest` (7) | engine | `runningHeadsAndPageNumbersAreKnownByStandingOnTheNextPageToo`, `aPageNumberAtTheFootIsKnownWithoutAnotherPageToCompare`, `aLongParagraphThatBeginsAlikeOnEveryPageIsText`, `aPageIsFullWhereThePagesOfTheDocumentEnd`, `textUpTheMarginAndAGroundBelongToThePage`, `whatStandsByItselfInTheMarginAtTheFootBelongsToThePage`, `whatStandsRightUnderALabelBelongsToTheTextAndAStripeAcrossThePageDoesNot` |
| `GraphicsTest` (10) | engine | lines, shapes, pictures, forms and shadings are read where they are drawn, on plain and turned pages; curves and slanted lines; what is clipped away; `textThatIsAlsoAClippingPathMakesAPageImmovable`; `theStraightSidesOfAPathAreKnownAsFarAsTheyCanBeSeen` |
| `ParagraphRoomTest` (13) | engine | where nothing moves (feature 6, "The room a paragraph has"); with moving asked for: `aParagraphOnAPictureGoesAsFarAsThePictureDoes` (`NOT_NEEDED`, then `FRAME_FULL`), `aPictureThatBeginsWithinTheLastLineLeavesNoRoom` (`ENTANGLED`), `whereMovingIsAskedForABalloonIsNotLeftByItsFootEither` (`FRAME_FULL`), `aParagraphThatReadsUpThePageStopsAtTheRuleBesideIt` (`NOT_BODY_TEXT`) – each time the paragraph ends up in the room it has, set smaller |
| `ParagraphFlowTest` (12) | engine | a report of four pages with heads and feet, within a page: `aShorterParagraphPullsUpWhatIsBelowIt`, `aLongerParagraphPushesDownWhatIsBelowItAndALinkGoesWithItsText`, `emptyingAParagraphLetsWhatFollowedItTakeItsPlace`, `theLastParagraphOfAPageGrowsIntoTheRoomBelowIt`, `whatEveryPageHasIsEditedWhereItIs`, `withMovingSwitchedOffEverythingStaysWhereItIs`, `aParagraphOfAsManyLinesAsBeforeMovesNothing`, `editsCanFollowEachOtherAndEachCanBeUndone`, `movedTextCanBeFoundSelectedHighlightedAndEdited`, `highlightsGoWithTheTextTheyAreOn`, `aSavedCopyHoldsNothingOfWhatWasRemoved`, `whenMovingGoesWrongTheParagraphIsEditedInPlace` |
| `FlowLayoutsTest` (25) | engine | pages that are not one column of text. An invoice: `aRowOfATableGrowsAndTheRowsBelowMakeRoom`, `aRowOfATableShrinksAndTheRowsBelowCloseUp`, `aCellGrowsIntoTheRoomItsRowHasAndStaysBetweenTheLinesOfItsColumn`, `aCellThatOutgrowsItsRowMakesTheRowHigher`, `aPanelGrowsWithTheTextInIt`, `anAddressGrowsByTheLinesThatAreTyped`, `aHighlightAcrossRowsIsPulledApartWithThem`, `aTickGoesWithItsBoxAndCanBeTakenOffAgain`, `aTickThatWasAllThatMovedLeavesNothingBehindWhenItIsTakenOff`. Two columns: `inTwoColumnsOnlyTheColumnOfTheParagraphMovesAndWhatIsBelowBothMakesRoom`, `aShorterParagraphInAColumnPullsUpItsColumnOnly`, `theOtherColumnMovesJustTheSame`, `theLastParagraphOfAColumnGrowsIntoTheRoomBelowIt`, `aColumnThatWouldRunOffThePageStaysAsItIs`, `inAnArticleOfTwoColumnsTheOtherColumnIsNotTouched`. Beside a picture: `textBesideAPictureGoesDownAndThePictureStays`, `comingUpBesideAPictureTheTextBelowThePictureStaysWhereItIs`. Labels: `rowsOfLabelsAndTextMoveTogether`, `aRowOfLabelAndTextShrinksAndTheRowsBelowComeUp`, `aLabelGrowsWithoutMovingAnythingAndKeepsToItsSide`. Unusual pages: `formsDrawnTwicePicturesInTheContentAndShadingsMoveAndTextInTheMarginStays`, `onATurnedPageDownIsWhereTheReaderSeesIt`, `aPageThatCannotBeTakenApartIsEditedInPlace`, `aFormThatIsDrawnOnTwoPagesIsChangedOnTheEditedPageOnly`. Forms: `theFieldsOfAFormGoDownWithTheirLabels` |
| `FlowOverflowTest` (18) | engine | what no longer fits, on the report and on other documents. What the app's check is told: `whoeverChecksTheSaveIsToldWhatMovedWhereAndWhichPagesAreNew` (on each changed page, what moved there, from which page and by how far – the words in each part are the words that stood there before; a page that was added; what Undo reports back: the pages it changed and the pages it took away). Onto the page that carries on: `whatNoLongerFitsOnAFullPageGoesOnAtTheHeadOfTheNext`, `aParagraphAtTheFootOfAFullPageGoesOnOnTheNextPage`. A page is added: `atTheEndOfTheDocumentAPageIsAddedForWhatNoLongerFits`, `onAPageThatEndsEarlyAParagraphThatNoLongerFitsGetsAPageOfItsOwn`, `aParagraphThatThePageEndPartsGoesOnOnThePageThatIsAdded`, `theParagraphItselfGoesOnOnThePageThatIsAddedAndWhatFollowedItKeepsItsDistance`, `aParagraphThatGrowsByHalfAPageTakesAPictureAndARuleAlong`. More than a page: `textOfMoreThanAPageGetsAsManyPagesAsItTakes`, `anEditMayAddTwentyPagesAndNoMore`. What lies on the page: `highlightsGoWithTheirLinesToTheNextPage` (one of them parted between two pages; a link), `aSignatureGoesDownWithTheTextAndOnToTheNextPage`. One edit after another: `aPageThatTookTextInTakesInMoreAndCanBeEditedOn`, `aParagraphThatGetsShorterDoesNotBringBackWhatWentOn`, `aSavedCopyOfADocumentThatGrewIsTheDocumentAsItIsShown`. The page that is added: `aPageThatIsAddedIsAsLargeAsThePageBeforeItWhereverThatPageBegins`, `aPageThatIsAddedTakesItsPlaceAmongThePagesTheirNumbersAndTheirBookmarks`. And `whenTheSaveIsTurnedDownNoPageIsAddedAndEveryPageIsAsItWas`. After each edit every page of the document is compared with what it was: each word and each drawn thing stayed, moved by the distance, left for the next page or came from the one before, and nothing else is there; each edit is undone to the byte |
| `FlowBookTest` (7) | engine | a book of 25 pages with wider inner margins, chapters that end early and begin lower, a table on a page on its side, a plate with a white caption, and a page in two columns: `whatNoLongerFitsGoesFromPageToPageUntilAPageHasRoom`, `aParagraphThatEndedWithItsPageKeepsItsDistanceAndAChapterThatDidGetsAPage`, `aPageOfAnotherShapeOrKindIsNotWrittenOn`, `aChangeGoesThroughTheFullPagesThatFollowToTheEndOfTheBook`, `whereMoreThanEightPagesWouldChangeAPageIsAddedRightBehindTheParagraph`, `lightTextOnAPictureStaysOnIt`, `columnsOfAFullPageStayAsTheyAre` |
| `FlowFootTest` (8) | engine | the foot of the page, on real pages. A document made for it (a full page with initials and a rule in the margin; the page it carries on to, which ends with a line to sign on and a signature on it; a letter signed on the last line of its page): `whatStandsInTheMarginStaysAndASignatureGoesWithItsLine`, `whiteSpaceAboveALineToSignOnIsUsedUpBeforeTheLineLeavesThePage` (as many lines as leave an empty line, then one more; each step undone). Put on a page with this app: `aSignatureAtTheFootOfAPageStaysThereWhileThereIsWhiteSpaceAboveIt`, `initialsPutInTheMarginOfAFullPageStayThereWhenItsTextGoesOn`. A form, a letter and a table that end with something under a short line: `linesToWriteOnInTheMarginGoWithTheirLabelAndAStripeAcrossTheFootStays` (and come up with it when the text gets shorter), `linesToWriteOnThatHaveNoRoomLeaveTogetherAndTakeTheirLabelAlong`, `aSignatureUnderTheClosingOfALetterGoesOnWithTheClosing`, `theRuleUnderTheLastRowOfATableGoesOnWithThatRow`. Switched off for a trial, the rules for labels make nine of these and of the planner's and the survey's tests fail |
| `WordMarksTest` (15) | engine | what is marked on the edited paragraph. Every test reads the page again after the edit and asks which words lie under each box of each mark. Which words are the same: `wordsArePairedInTheirOrderAndAsManyAsCanBe`. Highlights: `aHighlightGoesWithItsWordsToAnotherLine`, `aHighlightOverTwoLinesIsOneBoxWhereItsWordsStandOnOneLineAndTwoAgainWhereTheyDoNot`, `wordsPutInBetweenMarkedWordsAreMarkedAndWordsPutInBesideThemAreNot` (also words put in their stead, and one taken out), `aMarkWhoseWordsAreTakenOutIsGoneAndTheOthersStay` (and all text replaced), `aMarkIsPartedWhereThePageEnds`, `aMarkThatRunsOnIntoTheNextParagraphIsFoundOnItsWordsInBoth`, `aMarkFollowsWhereTheParagraphIsNotMovedAndItsTypeIsMadeSmaller` (`reflow = false`), `aMarkOnAWordThatWasPartedAtTheEndOfALineIsOnTheWordWhereItStandsWhole` (and a mark on one part of such a word). However the paragraph is set: `marksFollowInCentredRightAlignedAndJustifiedText`, `marksFollowOnPagesThatAreShownTurned` (every quarter turn, cropped, a page that does not begin at 0, 0; along the line, then parted by its end). Links: `aLinkGoesWithItsWordsAndIsTwoWhereTheyStandOnTwoLines` (a link with a rectangle and one with a box for each line; their targets; the linked words taken out). Other programs' marks: `marksMadeElsewhereFollowTheirWords` (boxes in either order of corners, a rectangle only, an underline; boxes that end inside a word; a comma put behind the last marked word), `underlinesStrikeOutsAndHiddenMarksFollowAndWhatHangsOnAMarkGoesWithIt` (each is drawn where it is now; a highlight with a note window and a reply goes with its sentence), `aBoxThatLiesOnOtherTextAsWellIsNotThisParagraphsAndIsLeftAsItIs`. Steps are undone to the byte |
| `FlowSweepTest` (1) | engine | `everyParagraphOfEveryDocumentCanBeMadeLongerShorterAndEmptyAndThePageStaysInOrder`: in each of 38 test documents (all that open without a password), up to five paragraphs on each of four pages are made longer, shorter and (two of them) empty, and two of them much longer – some thirty lines, which no page has room for; about 910 edits. After each one every other word and every drawn thing of the page is where it was or lower by exactly `movedBy`, in the order it was read in, or has left the page; the page before is untouched; no moved block is drawn inside another; undo gives back the document as it was, page for page; no edit ends as `FAILED`. What each edit came to is written to `pdfcore/build/flow-sweep-edits.txt` |
| `ParagraphEditTest` | engine | the edits in place of feature 6, unchanged; `embeddedUnicodeAndType3FontsCanBeEdited` now also sees a line in a font of the document's own come up |
| `ImagePlacementTest` | engine | `textOnASignedPageCanStillBeEditedHighlightedAndSignedAgain` edits in place (`reflow = false`): it counts what the page's own content draws, and a picture that was moved is drawn from a block |
| cross-check | script | for 50 parts of pages that the tests say were moved, and for 28 parts that went on to another page, PDFium, MuPDF and Poppler each draw the part at its new place pixel for pixel as they drew it at the old one in the document before the edit. Outside the edited paragraph, the moved parts and what came in, the pages are pixel-identical to what they were; a page that was added is empty paper but for what went on to it; pages that were not changed are identical altogether, also when they are one place further on. Words that left a page or came to one are counted on both pages, before and after, in the text PDFium, MuPDF and Poppler read (12 counts). For 44 boxes of marks on edited paragraphs (`marked`): PDFium has an annotation of that kind with a box at that place and MuPDF one whose rectangle holds it; the characters each of the two reads inside the box spell exactly the words the test expects, no letter more and none less; and drawn with and without annotations by both, the box is tinted (a highlight) or has a line along it (underline, strike-out, squiggly line) |

| `ParagraphMovingTest` (7) | app | the app's part, with the real engine: `whatFollowsMovesDownTheMessageSaysSoAndUndoPutsItBack` (the message, its Undo, the page drawn again, the next paragraph lower by as many lines as the paragraph grew, the file byte for byte after Undo), `whatFollowsAParagraphThatGotShorterMovesUp`, `whatNoLongerFitsGoesOnToTheNextPageAndBothPagesAreDrawnAgain` (pages 1 and 2, highlights read again, Undo draws both), `aPageAddedAtTheEndKeepsTheReadersPlaceAndUndoTakesItAwayAgain` (the count and number in the message; the reader's place and the four pages whose pictures stay up; the same for Undo), `aPageAddedBetweenOthersMovesTheirNumbersOnAndOnlyThePagesBeforeItKeepTheirPictures` (`page_tree.pdf`), `whereNothingCouldMoveTheMessageSaysWhy` (a running head: the reason, and the sentence it makes), `aParagraphThatKeepsItsLengthMovesNothingAndSaysSoPlainly` |
| `PdfPagesViewTest` | app | `whenAPageIsPutInBehindThePageBeingEditedTheReaderStaysAndThePicturesBeforeItStayUpUntilTheNewOnesArrive`: drawn pixel for pixel, the page in front of the new one shows its old picture, the new page is paper, both are asked for afresh, the place and the zoom are kept; without pages to keep, every picture goes at once |
| `RenderComparisonTest` | app | the arithmetic of the app's check: `whatWasMovedIsLookedAtAPixelInsideItsEdgesAtTheScaleOfThePictures`, `thePageAThingCameFromIsDrawnShiftedBackByTheDistance`, `whatWasMovedMustLookExactlyAsItDidWhereItWas` |
| device | app | `theSaveVerifierChecksThatWhatWasMovedLooksAsItDidAndThatAnAddedPageHoldsNothingElse`: edits that move text down a page, on to the next and on to a page that is added pass the real check with the device's renderer; told a distance two points off or one point to the side, the wrong page of origin, a page that is not new as new, an added page as holding nothing, or what is on it as coming from a line higher, the check turns them down. `feature13_whatFollowsAnEditedParagraphMovesWithItAndGoesOnToANewPageWhenThePageIsFull`: through the editor on the screen – the message whole, the moved line drawn where it is now, Undo from the message; a page added while the reader stays on page 4, the text on the new page drawn, Undo from the tool bar; the reason why nothing moved, whole |

Also in the app: `DocumentViewModelTest.aHighlightStaysOnItsWordsWhenItsParagraphIsEditedAndGoesWithThemWhenTheyAreTakenOut`
– the highlight the screen draws lies on the same words after an edit made through the
app, is gone from the screen and the file when its words are taken out, and is back after
Undo.

Not tested: the reasons other than "not part of what runs down the page" in the app (each
comes from the engine, whose tests produce every one of them; the app turns each into its
sentence in one place, `DocumentViewModel.whyNothingMoved`); the message for a paragraph
that goes on at the top of the next page and for several pages added (the engine's tests
produce both; the app's tests do not); the check of a save on a page that is shown turned,
on a device.

---

## Messages

Not one of the numbered features either; every one of them speaks through these.

**What it does.** What the app has to say – "Copied", "Added 3 pages after page 2", why
something was not done – is shown for a few seconds as a bar of text just above the tools at
the bottom of the screen. Where there is something to take back, the bar has an **Undo**
button.

**Decisions**
- **A message is shown whole**, on up to eight lines. Android's message bar, left to itself,
  cuts a text off after two; and the last sentence is often the one that matters ("Nothing
  was placed.").
- **How long it stays goes by how much there is to read**: a moment for a short
  confirmation ("Copied"), six seconds for whatever explains something or offers Undo, ten
  for a text of more than 120 characters.
- **A message lies above the bars, not on them – and stays above them when they grow.**
  Switching Select or Sign on brings a line of instructions up above the tools ("Tap the
  first word…", "Tap where your signature should go…"), and a message may be showing at
  that moment: the notice a document opens with stays for six to ten seconds, and tapping
  Sign straight after opening a form is what Sign is for. The message is tied to the bars
  and moves up with them. With the tools hidden there is nothing to stay clear of, and it
  lies at the bottom of the screen.
- **One at a time.** A new message takes the place of the one that is showing.

**Assumptions**
- Eight lines hold every text the app has. The longest have been read whole on a phone of
  ordinary width, on a narrow one (320 dp) and in large print (see the tests); a text that
  needed more than eight lines would lose its end.
- A message is never the only way to what it offers: Undo is in the tool bar as well.
- Nobody needs a message for longer than it stays. Nothing is logged for the user to read
  later; what matters beyond the moment is on the screen in another form (the banner for a
  document that cannot be written to, the title bar, the page itself).

**Should be tested**
- Each long message whole – every character laid out, no ellipsis, all lines inside the bar –
  on an ordinary phone, a narrow one and in large print.
- A message clear of the tools and of the line of instructions: when it appears, and when
  the instructions come up below it while it is showing, for Select and for Sign.
- How long each kind stays; that Undo in a message does what Undo in the tool bar does.

**Tested today**
- device: `aMessageMovesUpWhenInstructionsComeUpBelowIt` – a form is opened, and while its
  notice is showing Select is tapped, then (the document opened afresh) Sign: each time the
  message bar, read from the screen's own layout, lies clear of the instructions.
- device: `theToolsFitOnANarrowPhoneAndInAnotherTextSize` – the notice and the warning for a
  signature under a stamp are whole at 360 dp, at 320 dp and at 360 dp in large print, and
  the notice is clear of the instructions when Sign is tapped under it.
- device: `aSignatureUnderSomethingThisDeviceDoesNotShowComesWithAWarningOrIsNotPlaced` (the
  warning whole on the device's own display),
  `deleteThisPageRemovesThePageOnTheScreenAndUndoBringsItBack` (Undo from the message),
  `theOfferForABoxFitsOnANarrowPhoneInLargePrint` (the longest thing said about a box – why
  the chosen option of a group stays chosen – whole at 320 dp in large print).
- **Not automated:** how long a message stays (the three durations are fixed values in
  `MainActivity`; no test holds a stopwatch); messages read out by TalkBack; a message while
  the tools are hidden.

> **Regression note.** Up to version 1.0.1, a message that was showing when Select was
> switched on covered the line of instructions that came up underneath it, for as long as it
> stayed: the message was put above the bars as they were when it appeared, and stayed
> there when the bars grew. With Sign, new in 1.1, it would have been the usual case – a
> filled-in form opens with a notice that stays six to ten seconds, and the next tap is
> Sign. Found in the screenshots of a device test that was being rewritten for another
> reason; every test up to then had asked whether a message was whole, none where it lay.
> Guarded by `aMessageMovesUpWhenInstructionsComeUpBelowIt`, which fails against the build
> before the change ("the message reaches from 1374 down to 1615 and covers what begins at
> 1533"). The earlier fault of the same bar – texts cut off after two lines – is described
> under Sign.

---

## About and open-source licences

Not one of the numbered features; it is there because the app contains other people's work.

**What it does.** The menu's **About** shows the app's name and version and what it is built
with. Its last line reads **"Brought to you with love by Legacy Live Web"**; the name is a
link to `https://legacy.live/?SRC=pdf_app`, and a tap on it opens that page in the device's
browser. **Open-source licences** opens the full licence texts of every library and font
inside the app.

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
- **The link (version 1.2.0) is opened by the browser, not by the app.** The app still asks
  for no permission and makes no connection of its own: a tap hands the address to Android
  (`Intent.ACTION_VIEW`), which starts whatever the reader uses for web pages. No particular
  browser is asked for, and nothing is opened until the link is tapped.
- **The address is exactly the one that was asked for**, `?SRC=pdf_app` included. That part
  tells the website that a visit came from this app. It is a fixed text: nothing about the
  reader, the device or a document is added to it.
- The line is one text with the link inside it (`about_credit` in `strings.xml`, with an
  `<a href>`), so a translation can put the link where its sentence needs it. `AboutText`
  joins it to the text above and turns the link into one that hands its address to the
  screen, rather than starting something itself.
- **On a device with nothing to open web pages** – rare, but the slim Android images used
  for testing are such devices – a link in a text does nothing at all when left to itself.
  Here a line appears in the dialog instead: "No app on this device can open web pages. The
  address is legacy.live". It is said in the dialog because a message at the bottom of the
  screen would lie behind it, and it goes again once a tap on the link has worked.
- About got a layout of its own (`dialog_about.xml`) for this: the stock dialog text can
  neither follow a link nor show a second line. It scrolls when the text is higher than the
  dialog.

**Assumptions**
- `https://legacy.live/?SRC=pdf_app` is the owner's site and is to be opened as written; the
  website decides what it does with `SRC`.
- A reader who taps a link expects to leave the app for the browser; About is still there
  when they come back.
- The list is maintained by hand when dependencies change (the test above is the reminder).
- Libraries pulled in indirectly by AndroidX and Kotlin are under the same Apache licence as
  their parents.

**Should be tested**
- Every component in the app is named with its licence; reflowing changes no word; the screen
  opens from the menu and shows the text; a new dependency cannot be added unnoticed.
- The last line of About is the sentence asked for, the link covers the name and nothing
  else, and it carries the exact address; a tap on the link – a real touch on the words, on
  a device – hands that address to the system and a tap beside it does not; without an app
  for web pages the dialog says so and gives the address, and nothing crashes; the licences
  are still reached from About.

**Tested today**
- app `OpenSourceNoticesTest` (6 tests): `wrappedLinesAreJoinedAndShortLinesKeepTheirBreak`,
  `copyrightStatementsAndDifferentlyIndentedLinesAreNeverRunTogether`,
  `reflowingTheRealLicencesChangesNoWord`, `everyComponentInTheAppIsNamedWithItsLicence`,
  `everyLibraryTheBuildShipsIsCoveredByTheNotices`,
  `theOneLibraryThatIsLeftOutOnPurposeIsStillLeftOut`
- app `AboutTest` (4 tests, the real screen on the JVM):
  `theLastLineOfAboutNamesLegacyLiveWebAndLinksToIt`,
  `aTapOnTheLinkHandsTheAddressToTheDevicesBrowser` (the address, `SRC=pdf_app`, and that no
  particular app is asked for), `onADeviceWithNothingToOpenWebPagesTheDialogSaysSoAndGivesTheAddress`,
  `theLicencesAreStillReachedFromAbout`
- device: `aboutShowsTheVersionAndTheOpenSourceLicences`,
  `aboutEndsWithALinkToLegacyLiveWebThatATapHandsToTheBrowser` (a touch on "Legacy Live Web"
  makes the app ask the system for a page of `https://legacy.live`; a touch on "Brought to
  you" does not). The test holds the request back and counts it, so it does not depend on
  which browser a device has.
- **Not automated:** whether the list of *indirect* dependencies is complete; the page
  actually loading in a browser (that is the browser's and the website's part).
