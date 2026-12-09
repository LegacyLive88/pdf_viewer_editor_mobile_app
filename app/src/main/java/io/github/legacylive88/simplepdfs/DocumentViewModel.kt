package io.github.legacylive88.simplepdfs

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.core.graphics.createBitmap
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.legacylive88.simplepdfs.doc.DocumentSource
import io.github.legacylive88.simplepdfs.doc.PageRange
import io.github.legacylive88.simplepdfs.doc.RecentDocuments
import io.github.legacylive88.simplepdfs.pdfcore.AnnotationKind
import io.github.legacylive88.simplepdfs.pdfcore.BoxCleared
import io.github.legacylive88.simplepdfs.pdfcore.EditKind
import io.github.legacylive88.simplepdfs.pdfcore.FlowObstacle
import io.github.legacylive88.simplepdfs.pdfcore.FormBox
import io.github.legacylive88.simplepdfs.pdfcore.MarkupInfo
import io.github.legacylive88.simplepdfs.pdfcore.NotEditableReason
import io.github.legacylive88.simplepdfs.pdfcore.PageSize
import io.github.legacylive88.simplepdfs.pdfcore.ParagraphEditResult
import io.github.legacylive88.simplepdfs.pdfcore.ParagraphInfo
import io.github.legacylive88.simplepdfs.pdfcore.PdfEditException
import io.github.legacylive88.simplepdfs.pdfcore.PdfPoint
import io.github.legacylive88.simplepdfs.pdfcore.PdfSession
import io.github.legacylive88.simplepdfs.pdfcore.Quad
import io.github.legacylive88.simplepdfs.pdfcore.SaveVerifier
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.pdfcore.TextFlow
import io.github.legacylive88.simplepdfs.pdfcore.TextSelection
import io.github.legacylive88.simplepdfs.render.BoxFinder
import io.github.legacylive88.simplepdfs.render.PageFit
import io.github.legacylive88.simplepdfs.render.PageRasterizer
import io.github.legacylive88.simplepdfs.render.PasswordProtectedException
import io.github.legacylive88.simplepdfs.render.PlatformRasterizer
import io.github.legacylive88.simplepdfs.sign.PictureReader
import io.github.legacylive88.simplepdfs.sign.SignaturePicture
import io.github.legacylive88.simplepdfs.sign.SignatureStore
import io.github.legacylive88.simplepdfs.view.PdfPagesView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val TAG = "SimplePdfs"

enum class Phase { EMPTY, OPENING, READY, FAILED }

/** Where the user is in the two-tap selection gesture. */
enum class SelectMode { OFF, FIRST_POINT, SECOND_POINT }

/** Everything the screen needs to draw itself. */
data class UiState(
    val phase: Phase = Phase.EMPTY,
    val title: String = "",
    val pageCount: Int = 0,
    @param:StringRes val error: Int = 0,
    /** Feature 3: whether the toolbars are shown. */
    val toolsVisible: Boolean = true,
    val selectMode: SelectMode = SelectMode.OFF,
    /** The word under the first tap while waiting for the second. */
    val anchorPage: Int = -1,
    val anchorQuads: List<Quad> = emptyList(),
    val selection: TextSelection? = null,
    /** The engine has finished reading the document, so text tools work. */
    val textReady: Boolean = false,
    /** An edit or a long operation is running. */
    val working: Boolean = false,
    /** A tap is waiting for the engine (it is still loading, or busy). */
    val textBusy: Boolean = false,
    /** The original location cannot be written; edits live only in the app's copy. */
    val editsNotInOriginal: Boolean = false,
    /** Bumped when page sizes were (re)measured. */
    val layoutVersion: Int = 0,
    /** Bumped when highlights changed. */
    val markupVersion: Int = 0,
    /** There is an edit that Undo can take back. */
    val canUndo: Boolean = false,
    /**
     * Bumped when pages were added or removed; [showPage] is the page to bring into view then:
     * to the top of the screen, or, with [keepPlace], only if it is not in view.
     */
    val structureVersion: Int = 0,
    val showPage: Int = 0,
    /** The reader stays where they are: pages were added or removed behind what they look at. */
    val keepPlace: Boolean = false,
    /** How many pages at the front are where they were: their old pictures may stay up until the new ones are drawn. */
    val keepPictures: Int = 0,
    /** Sign is switched on: a tap on a page puts the signature there. */
    val signMode: Boolean = false,
    /** Which of [DocumentViewModel.SIGNATURE_SIZES] a signature is placed in. */
    val signSize: Int = DocumentViewModel.DEFAULT_SIGNATURE_SIZE,
    /** The box on a page that was tapped last, while it is on offer to be ticked or cleared. */
    val box: BoxChoice? = null,
)

/** What can be done with a box that was tapped. */
enum class BoxAction { TICK, CLEAR, CHOOSE }

/**
 * A box to tick that the reader tapped.
 *
 * @property left where its inside is on the page, in the page view's page coordinates (with
 *   [top], [right] and [bottom])
 * @property marked it looks ticked: there is something in it, or the form says it is on
 * @property form it is a field of the document's form; otherwise it is only drawn on the page
 * @property option it is one of a group of options of which one is chosen at a time
 */
data class BoxChoice(
    val pageIndex: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val marked: Boolean,
    val form: Boolean = false,
    val option: Boolean = false,
) {
    /** What is on offer: a box with something in it is cleared, an empty one ticked, an option chosen. */
    val action: BoxAction
        get() = when {
            marked -> BoxAction.CLEAR
            option -> BoxAction.CHOOSE
            else -> BoxAction.TICK
        }
}

/**
 * What the "Your signature" dialog shows.
 *
 * @property image the signature as it would be placed; null when there is none
 * @property isNew [image] was made from a picture chosen just now and is not kept yet
 * @property canRemovePaper the chosen picture is at hand, so its paper can be taken away or left
 * @property removePaper whether the paper was taken away to make [image]
 * @property busy a picture is being read or worked on
 * @property error what went wrong with the picture that was chosen, or 0
 * @property kept a signature is kept on this device
 */
data class SignatureDraft(
    val image: StampImage? = null,
    val isNew: Boolean = false,
    val canRemovePaper: Boolean = false,
    val removePaper: Boolean = true,
    val busy: Boolean = false,
    @param:StringRes val error: Int = 0,
    val kept: Boolean = false,
)

/** One-off things for the screen to do. */
sealed interface UiEvent {
    /** @property undoable offer "Undo" together with the message */
    data class Message(
        @param:StringRes val text: Int,
        val argument: String? = null,
        val long: Boolean = false,
        val undoable: Boolean = false,
    ) : UiEvent

    /** A message that depends on a number ("Added 3 pages after page 2"). */
    data class Counted(
        @param:PluralsRes val text: Int,
        val quantity: Int,
        val argument: String,
        val undoable: Boolean = false,
    ) : UiEvent
    data class EditParagraph(val paragraph: ParagraphInfo) : UiEvent
    data class CopyToClipboard(val text: String) : UiEvent
    data class Share(val file: File) : UiEvent
    /** The picture of a page is out of date. @property reveal scroll to the page if it is not in view */
    data class PageChanged(val pageIndex: Int, val reveal: Boolean = false) : UiEvent
    /** The pictures of all pages are out of date (a form field can show on more pages than one). */
    data object AllPagesChanged : UiEvent
    /** Scroll to a page if it is not in view (something on it has just changed). */
    data class RevealPage(val pageIndex: Int) : UiEvent
    /** Result of saving a paragraph, for the editor dialog: null means success. */
    data class ParagraphResult(@param:StringRes val error: Int, val argument: String? = null) : UiEvent
}

/**
 * Owns the open document and implements the app's behaviour. The screen (activity + page view)
 * only forwards input and renders [state].
 *
 * Three threads are involved besides the main thread, each with one job:
 *  - *engine*: everything that touches [PdfSession] (text, highlights, edits, saving),
 *  - *render*: everything that touches the [PageRasterizer],
 *  - I/O for copying the document in and mirroring edits back to where it lives.
 */
class DocumentViewModel(
    app: Application,
    private val rasterizers: PageRasterizer.Factory,
    private val verifier: SaveVerifier?,
    private val ioDispatcher: CoroutineDispatcher,
    private val pictures: PictureReader = PictureReader.platform(app),
) : AndroidViewModel(app), PdfPagesView.PageSource {

    /** Used by the framework: the real renderer and verifier. */
    @Suppress("unused")
    constructor(app: Application) : this(app, PlatformRasterizer.FACTORY, PlatformRasterizer.VERIFIER, Dispatchers.IO)

    private val engineThread: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-engine") }.asCoroutineDispatcher()
    private val renderThread: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-render") }.asCoroutineDispatcher()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private val _events = Channel<UiEvent>(Channel.BUFFERED)
    val events: Flow<UiEvent> = _events.receiveAsFlow()

    val recents = RecentDocuments(app)

    /**
     * The size of a page as the renderer displays it, in points. Until the renderer has been
     * asked ([measured]) it is another page's size: the first page's, or a neighbour's for a
     * page that was added. That is good enough to lay the pages out for a moment, and for
     * nothing else.
     */
    private class ShownSize(val size: FloatArray, val measured: Boolean) {
        val width: Float get() = size[0]
        val height: Float get() = size[1]
    }

    /** The open document; only assigned on the main thread. */
    private class OpenDocument(
        var source: DocumentSource,
        val workDir: File,
        val baseFile: File,
        @Volatile var rasterizer: PageRasterizer,
        /** Page sizes as displayed. Replaced as a whole when pages are added or removed. */
        @Volatile var sizes: Array<ShownSize>,
    ) {
        val session = CompletableDeferred<PdfSession?>()

        /** The engine once it has loaded; null before that and when it could not load. */
        @Volatile var loaded: PdfSession? = null
        val markups = ConcurrentHashMap<Int, List<MarkupInfo>>()
        val markupsRequested = HashSet<Int>()

        /** How large the engine says each page is that it has been asked about (see [ratio]). */
        val engineSizes = ConcurrentHashMap<Int, PageSize>()

        /** The tick boxes of the form on each page that has been asked about (see [boxStandIns]). */
        val formBoxes = ConcurrentHashMap<Int, List<FormBox>>()
        val formBoxesRequested = HashSet<Int>()

        /** What is drawn in their place, as worked out last. Main thread only. */
        val standIns = HashMap<Int, StandIns>()
        var writable = false
        var remoteLength = 0L
        val syncLock = Mutex()
        @Volatile var closed = false

        /** Counts changes to the list of pages; work based on an older list must stop. */
        @Volatile var structure = 0

        /**
         * Number of leading bytes the engine's file is known to share with the user's file.
         * Every state of the document is the same bytes cut off somewhere (see [PdfSession]),
         * so this is the shortest the engine's file has been since it was last written back.
         * Engine thread only.
         */
        var shared = 0L

        /** Nothing has been written to the user's file since the document was opened. */
        @Volatile var remoteUntouched = true

        /** Kinds of content the reader has been told are not displayed. */
        val warnedKinds: MutableSet<AnnotationKind> = java.util.Collections.synchronizedSet(HashSet())

        /** The signature that was placed last, for as long as it is the last edit. Engine thread only. */
        var lastSignature: Signed? = null
    }

    /**
     * What the page view draws for the form's tick boxes on a page, and what it was made from:
     * made again when the form's state or the page's measure has changed.
     */
    private class StandIns(val from: List<FormBox>, val across: Float, val down: Float, val list: List<PdfPagesView.BoxStandIn>)

    /**
     * A signature on a page.
     *
     * @property centre where it was asked for, in the engine's page coordinates
     * @property step which of [SIGNATURE_SIZES] it has
     * @property depth [PdfSession.undoDepth] right after it was placed
     * @property warned what the reader was told lies over it
     */
    private class Signed(
        val page: Int,
        val centre: PdfPoint,
        val step: Int,
        val image: StampImage,
        val depth: Int,
        val warned: Set<AnnotationKind>,
    )

    private var doc: OpenDocument? = null
    private var openJob: Job? = null

    /** The state for another document, or none: what belongs to the device rather than to a document stays. */
    private fun UiState.fresh(
        phase: Phase = Phase.EMPTY,
        title: String = "",
        @StringRes error: Int = 0,
        toolsVisible: Boolean = this.toolsVisible,
    ) = UiState(phase = phase, title = title, error = error, toolsVisible = toolsVisible, signSize = signSize)

    /** URI of the open document, for restoring after the process was killed. */
    val currentUri: Uri? get() = doc?.source?.uri

    val displayName: String get() = doc?.source?.displayName ?: ""

    private fun send(event: UiEvent) {
        _events.trySend(event)
    }

    private fun message(@StringRes text: Int, argument: String? = null, long: Boolean = false, undoable: Boolean = false) =
        send(UiEvent.Message(text, argument, long, undoable))

    // ---------------------------------------------------------------------------------------------
    // Opening and closing
    // ---------------------------------------------------------------------------------------------

    /**
     * Opens the document at [uri].
     *
     * @param persist ask the system to keep access across restarts (documents chosen in the picker)
     */
    fun open(uri: Uri, persist: Boolean) {
        openJob?.cancel()
        closeDocument()
        val source = DocumentSource(getApplication(), uri)
        _state.update { it.fresh(phase = Phase.OPENING, title = source.displayName) }

        openJob = viewModelScope.launch {
            val workDir = File(File(getApplication<Application>().cacheDir, "documents"), "doc-" + System.nanoTime())
            madeInThisRun.add(workDir.name)
            var rasterizer: PageRasterizer? = null
            try {
                if (persist) source.persistPermissions()
                val baseFile = File(workDir, "original.pdf")
                val length = withContext(ioDispatcher) {
                    cleanOldWorkDirs(workDir.parentFile)
                    if (!workDir.mkdirs()) throw IOException("Cannot create working directory")
                    source.copyTo(baseFile)
                }
                if (length <= 0L) throw IOException("Empty file")

                val opened = withContext(renderThread) {
                    val r = rasterizers.open(baseFile)
                    if (r.pageCount <= 0) {
                        r.close()
                        throw IOException("No pages")
                    }
                    Pair(r, r.pageSize(0))
                }
                rasterizer = opened.first
                val first = opened.second
                val sizes = Array(rasterizer.pageCount) { ShownSize(floatArrayOf(first[0], first[1]), measured = it == 0) }
                val writable = withContext(ioDispatcher) { source.isWritable() }

                val d = OpenDocument(source, workDir, baseFile, rasterizer, sizes)
                d.writable = writable
                d.remoteLength = length
                d.shared = length
                doc = d
                rasterizer = null // owned by the document from here on
                recents.add(uri, source.displayName)
                _state.update {
                    it.copy(phase = Phase.READY, title = source.displayName, pageCount = d.sizes.size, error = 0)
                }
                launch { measurePages(d) }
                launch { loadEngine(d) }
            } catch (e: PasswordProtectedException) {
                fail(workDir, rasterizer, R.string.err_password, source.displayName)
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(NonCancellable + ioDispatcher) { workDir.deleteRecursively() }
                rasterizer?.let { r -> withContext(NonCancellable + renderThread) { r.close() } }
                throw e
            } catch (e: Exception) {
                logFailure("open", e)
                fail(workDir, rasterizer, R.string.err_open_failed, source.displayName)
                recents.remove(uri)
            }
        }
    }

    private suspend fun fail(workDir: File, rasterizer: PageRasterizer?, @StringRes error: Int, title: String) {
        rasterizer?.let { r -> withContext(renderThread) { r.close() } }
        withContext(ioDispatcher) { workDir.deleteRecursively() }
        _state.update { it.fresh(phase = Phase.FAILED, title = title, error = error, toolsVisible = true) }
    }

    /**
     * Working copies that earlier runs of the app left behind are of no further use. Those of
     * this run are left alone: each goes when its document is closed, and one of them may
     * belong to another screen of the app.
     *
     * Android keeps to one screen for this app, with one exception that is known: a request to
     * view a PDF that also asks for the app's screens to be cleared away first. On Android 7
     * the screen that is about to go is handed that request as well and begins to open the
     * document, while the new screen opens it too. Up to version 1.0.1 each of the two removed
     * every working copy but its own, the other screen's among them.
     */
    private fun cleanOldWorkDirs(parent: File?) {
        parent?.listFiles()?.forEach { if (it.name !in madeInThisRun) it.deleteRecursively() }
    }

    /** Page sizes are only known once a page has been opened; measure them in the background. */
    private suspend fun measurePages(d: OpenDocument, first: Int = 1) {
        val generation = d.structure
        val sizes = d.sizes
        val n = sizes.size
        var index = first
        measuringHeld?.await()
        while (index < n && !d.closed && d.structure == generation) {
            val from = index
            val to = minOf(n, from + 24)
            var moved = false
            var redraw = false
            withContext(renderThread) {
                // The list of pages is only ever replaced on this thread, together with the renderer.
                if (!d.closed && d.structure == generation) {
                    for (i in from until to) {
                        val s = try {
                            d.rasterizer.pageSize(i)
                        } catch (_: Exception) {
                            continue
                        }
                        val was = sizes[i]
                        val other = abs(s[0] - was.width) > 0.01f || abs(s[1] - was.height) > 0.01f
                        if (!other && was.measured) continue
                        val now = ShownSize(s, measured = true)
                        sizes[i] = now
                        if (other) {
                            moved = true
                        } else if (ratio(now, d.engineSizes[i]?.width) != 1f || d.formBoxes[i]?.isNotEmpty() == true) {
                            // The page is where it was taken to be, but what the app draws on
                            // it is now known to be measured in other units than the page – or
                            // can be drawn only now: what stands in for the form's tick boxes
                            // is placed to the fraction of a point (see [exactScale]).
                            redraw = true
                        }
                    }
                }
            }
            index = to
            if (doc === d && d.structure == generation) {
                if (moved) {
                    _state.update { it.copy(layoutVersion = it.layoutVersion + 1) }
                } else if (redraw) {
                    _state.update { it.copy(markupVersion = it.markupVersion + 1) }
                }
            }
        }
    }

    private suspend fun loadEngine(d: OpenDocument) {
        val session = withContext(engineThread) {
            try {
                PdfSession.open(getApplication(), d.baseFile, File(d.workDir, "work"), verifier)
            } catch (e: Exception) {
                logFailure("text engine", e)
                null
            } catch (e: OutOfMemoryError) {
                logFailure("text engine", e)
                null
            }
        }
        if (d.closed) {
            withContext(engineThread) { session?.close() }
            d.session.complete(null)
            return
        }
        d.loaded = session
        d.session.complete(session)
        if (doc === d && session != null) {
            _state.update { it.copy(textReady = true) }
            warnAboutContentThatIsNotShown(d, session)
        }
    }

    /**
     * A filled-in form that looks empty, or a page whose "Approved" stamp is missing, would
     * mislead its reader. When a document contains things the renderer leaves out, name them
     * once: as the document is opened, and again for what pages added later bring with them.
     */
    private suspend fun warnAboutContentThatIsNotShown(d: OpenDocument, session: PdfSession) {
        val present = withContext(engineThread) {
            try {
                // (the form's tick boxes are not among what is missing: where the renderer
                // leaves them out, the app draws them itself – see [boxStandIns])
                session.otherAnnotationKinds(withoutTickBoxes = true)
            } catch (_: Exception) {
                emptySet() // closed in the meantime
            }
        }
        val missing = present - d.rasterizer.drawnAnnotationKinds - d.warnedKinds
        if (doc !== d || missing.isEmpty()) return
        d.warnedKinds.addAll(missing)
        val names = AnnotationKind.entries.filter { it in missing }.map { kind ->
            getApplication<Application>().getString(
                when (kind) {
                    AnnotationKind.FORM_FIELD -> R.string.kind_form_fields
                    AnnotationKind.NOTE -> R.string.kind_notes
                    AnnotationKind.STAMP -> R.string.kind_stamps
                    AnnotationKind.DRAWING -> R.string.kind_drawings
                    AnnotationKind.OTHER -> R.string.kind_other
                },
            )
        }
        val list = if (names.size == 1) {
            names[0]
        } else {
            getApplication<Application>().getString(R.string.list_and, names.dropLast(1).joinToString(", "), names.last())
        }
        message(R.string.msg_annotations_not_shown, list, long = true)
    }

    /** Closes the document and returns to the start screen. */
    fun closeDocument() {
        val d = doc ?: run {
            if (_state.value.phase != Phase.EMPTY) _state.update { it.fresh() }
            return
        }
        doc = null
        d.closed = true
        dismissBox()
        _state.update { it.fresh() }
        release(d)
    }

    private fun release(d: OpenDocument) {
        // The engine and the renderer are closed on their own threads, after whatever they are
        // doing right now; the working copy is deleted last.
        engineScopeLaunch {
            val session = d.session.await()
            withContext(engineThread) { session?.close() }
            withContext(renderThread) { d.rasterizer.close() }
            withContext(ioDispatcher) { d.workDir.deleteRecursively() }
        }
    }

    private fun engineScopeLaunch(block: suspend () -> Unit) {
        // Not tied to viewModelScope: must also run when the view model itself is going away.
        kotlinx.coroutines.CoroutineScope(Dispatchers.Default + NonCancellable).launch {
            try {
                block()
            } catch (_: Exception) {
            }
        }
    }

    override fun onCleared() {
        val d = doc
        doc = null
        if (d != null) {
            d.closed = true
            release(d)
        }
        engineScopeLaunch {
            // Let the release above run first on the single-threaded dispatchers, then stop them.
            withContext(engineThread) {}
            withContext(renderThread) {}
            engineThread.close()
            renderThread.close()
        }
        super.onCleared()
    }

    // ---------------------------------------------------------------------------------------------
    // PageSource (for the page view)
    // ---------------------------------------------------------------------------------------------

    override val pageCount: Int get() = doc?.sizes?.size ?: 0

    override fun pageSize(pageIndex: Int): FloatArray = doc?.sizes?.getOrNull(pageIndex)?.size ?: floatArrayOf(612f, 792f)

    override fun render(
        pageIndex: Int, bitmap: Bitmap, scale: Float, offsetX: Float, offsetY: Float,
        done: (Boolean) -> Unit,
    ): PdfPagesView.Cancellable {
        val d = doc
        if (d == null) {
            done(false)
            return PdfPagesView.Cancellable { }
        }
        val job = viewModelScope.launch {
            var ok = false
            try {
                ok = withContext(renderThread) {
                    if (d.closed) false else {
                        d.rasterizer.render(pageIndex, bitmap, scale, offsetX, offsetY)
                        true
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(NonCancellable) { done(false) }
                throw e
            } catch (_: Exception) {
                ok = false
            }
            done(ok && doc === d)
        }
        return PdfPagesView.Cancellable { job.cancel() }
    }

    override fun markups(pageIndex: Int): List<MarkupInfo> {
        val d = doc ?: return emptyList()
        d.markups[pageIndex]?.let { return it }
        // Not known yet: fetch once, then tell the view to draw again.
        if (_state.value.textReady && d.markupsRequested.add(pageIndex)) {
            viewModelScope.launch {
                val session = d.session.await() ?: return@launch
                val list = withContext(engineThread) {
                    if (d.closed) emptyList() else {
                        coordinateScale(d, session, pageIndex)
                        // Stored here, on the engine thread, so that an edit made in the
                        // meantime (which also runs here) cannot be overwritten by this older view.
                        session.markups(pageIndex).also { d.markups[pageIndex] = it }
                    }
                }
                if (doc === d && list.isNotEmpty()) _state.update { it.copy(markupVersion = it.markupVersion + 1) }
            }
        }
        return emptyList()
    }

    override fun overlayScale(pageIndex: Int): Float {
        val d = doc ?: return 1f
        return ratio(d.sizes.getOrNull(pageIndex), d.engineSizes[pageIndex]?.width)
    }

    /**
     * What to draw where the form has tick boxes and option buttons, on a device whose
     * renderer leaves form fields out: without it, a box that is ticked in the form looks
     * empty, and ticking one changes nothing that can be seen.
     */
    override fun boxStandIns(pageIndex: Int): List<PdfPagesView.BoxStandIn> {
        val d = doc ?: return emptyList()
        if (AnnotationKind.FORM_FIELD in d.rasterizer.drawnAnnotationKinds) return emptyList()
        val boxes = d.formBoxes[pageIndex]
        if (boxes == null) {
            // Not known yet: fetch once, then tell the view to draw again.
            if (_state.value.textReady && d.formBoxesRequested.add(pageIndex)) {
                viewModelScope.launch {
                    val session = d.session.await() ?: return@launch
                    val list = withContext(engineThread) {
                        if (d.closed || pageIndex >= session.pageCount) emptyList() else {
                            coordinateScale(d, session, pageIndex)
                            // (stored on the engine thread, like the highlights and for the same reason)
                            session.formBoxes(pageIndex).also { d.formBoxes[pageIndex] = it }
                        }
                    }
                    if (doc === d && list.isNotEmpty()) _state.update { it.copy(markupVersion = it.markupVersion + 1) }
                }
            }
            return emptyList()
        }
        if (boxes.isEmpty()) return emptyList()
        val k = exactScale(d, pageIndex) ?: return emptyList()
        d.standIns[pageIndex]?.let { if (it.from === boxes && it.across == k.across && it.down == k.down) return it.list }
        val list = boxes.filter { it.checked || it.framed }.map {
            PdfPagesView.BoxStandIn(
                it.box.left * k.across, it.box.top * k.down, it.box.right * k.across, it.box.bottom * k.down,
                checked = it.checked, round = it.radio, framed = it.framed,
            )
        }
        d.standIns[pageIndex] = StandIns(boxes, k.across, k.down, list)
        return list
    }

    /**
     * Ratio between the renderer's page coordinates and the engine's for a page: 1 unless the
     * two disagree about the page size (a PDF `UserUnit`, for instance). Engine thread only.
     */
    private fun coordinateScale(d: OpenDocument, session: PdfSession, pageIndex: Int): Float {
        val engine = d.engineSizes[pageIndex] ?: session.pageSize(pageIndex).also { d.engineSizes[pageIndex] = it }
        return ratio(d.sizes.getOrNull(pageIndex), engine.width)
    }

    /**
     * The same to the fraction of a point, across the page and down: where the renderer puts
     * a page that does not measure whole points is taken into account (see [PageFit]). Used
     * where the app has looked at the picture of a page and tells the engine what it saw, or
     * draws something of its own that has to sit in a box a few points wide.
     *
     * @return null while the renderer's or the engine's size of the page is not known
     */
    private fun exactScale(d: OpenDocument, pageIndex: Int, size: ShownSize? = d.sizes.getOrNull(pageIndex)): PageFit.Scale? {
        val shown = size?.takeIf { it.measured } ?: return null
        val engine = d.engineSizes[pageIndex] ?: return null
        return PageFit.scale(shown.width, shown.height, engine.width, engine.height, d.rasterizer.drawsPagesFitted)
    }

    /**
     * The ratio is worked out afresh every time it is needed, from what is known then, and
     * only from a size the renderer has reported: the size a page is taken to have before
     * that is another page's, and says nothing about this one. (Worked out from such a size
     * and kept, the ratio put taps, highlights and signatures on a page of another size than
     * the first in the wrong place for as long as the document stayed open.)
     */
    private fun ratio(shown: ShownSize?, engineWidth: Float?): Float =
        if (shown != null && shown.measured && engineWidth != null && engineWidth > 0f &&
            abs(shown.width - engineWidth) > 1.5f
        ) shown.width / engineWidth else 1f

    // ---------------------------------------------------------------------------------------------
    // Feature 3: show / hide tools
    // ---------------------------------------------------------------------------------------------

    fun setToolsVisible(visible: Boolean) = _state.update { it.copy(toolsVisible = visible) }

    // ---------------------------------------------------------------------------------------------
    // Feature 5: select, copy, highlight, remove highlight
    // ---------------------------------------------------------------------------------------------

    /** The Select button: starts the two-tap selection, or abandons it. */
    fun toggleSelectMode() {
        val s = _state.value
        if (s.phase != Phase.READY) return
        if (s.selectMode != SelectMode.OFF) {
            _state.update { it.copy(selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList()) }
        } else {
            dismissBox()
            _state.update {
                it.copy(
                    selectMode = SelectMode.FIRST_POINT, selection = null, anchorPage = -1, anchorQuads = emptyList(),
                    signMode = false,
                )
            }
        }
    }

    fun clearSelection() = _state.update {
        it.copy(selection = null, selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList())
    }

    @Volatile
    private var anchorPoint: PdfPoint? = null

    /**
     * A tap on a page, in the page view's page coordinates.
     *
     * What a tap means depends on where the selection gesture stands, and that is decided
     * when the tap is *processed*, in order, on the engine thread – not when it arrives. A
     * second tap that comes in while the first is still being worked on is therefore still
     * understood as the second tap.
     */
    fun onTap(pageIndex: Int, x: Float, y: Float, reach: Float = DEFAULT_REACH) {
        val s = _state.value
        if (s.signMode) {
            placeSignature(pageIndex, x, y)
            return
        }
        if (s.selectMode == SelectMode.OFF) {
            // With neither Select nor Sign switched on, a tap puts a selection away – or, when
            // there is none, asks whether what was tapped is a box to tick.
            if (s.selection != null) clearSelection() else lookForBox(pageIndex, x, y, reach)
            return
        }
        withText { d, session ->
            val now = _state.value
            when (now.selectMode) {
                SelectMode.OFF -> {}
                SelectMode.FIRST_POINT -> {
                    val k = coordinateScale(d, session, pageIndex)
                    val point = PdfPoint(x / k, y / k)
                    val word = session.select(pageIndex, point, point)
                    if (word == null) {
                        message(R.string.msg_no_text_on_page)
                    } else {
                        anchorPoint = point
                        update { it.copy(selectMode = SelectMode.SECOND_POINT, anchorPage = pageIndex, anchorQuads = word.quads) }
                    }
                }
                SelectMode.SECOND_POINT -> {
                    val start = anchorPoint
                    if (pageIndex != now.anchorPage || start == null) {
                        message(R.string.msg_select_same_page)
                    } else {
                        val k = coordinateScale(d, session, pageIndex)
                        val selection = session.select(pageIndex, start, PdfPoint(x / k, y / k))
                        // After the second tap the Select button is no longer active.
                        update {
                            it.copy(selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList(), selection = selection)
                        }
                    }
                }
            }
        }
    }

    fun copySelection() {
        val sel = _state.value.selection ?: return
        if (sel.text.isEmpty()) {
            message(R.string.msg_copy_not_allowed)
            return
        }
        send(UiEvent.CopyToClipboard(sel.text))
    }

    fun highlightSelection() {
        val sel = _state.value.selection ?: return
        edit { session ->
            session.addHighlight(sel)
            update { it.copy(selection = null) }
            Refresh.Highlights(sel.pageIndex)
        }
    }

    fun removeHighlightFromSelection() {
        val sel = _state.value.selection ?: return
        edit { session ->
            if (session.removeHighlights(sel)) {
                update { it.copy(selection = null) }
                Refresh.Highlights(sel.pageIndex)
            } else {
                message(R.string.msg_no_highlight_here)
                null
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Feature 6: edit a paragraph
    // ---------------------------------------------------------------------------------------------

    /** A double tap on a page. While selecting, it simply counts as a tap. */
    fun onDoubleTap(pageIndex: Int, x: Float, y: Float) {
        val s = _state.value
        // while signing, the second of two quick taps is a slip, not another signature
        if (s.signMode) return
        if (s.selectMode != SelectMode.OFF) {
            onTap(pageIndex, x, y)
            return
        }
        dismissBox()
        withText { d, session ->
            val k = coordinateScale(d, session, pageIndex)
            val paragraph = session.paragraphAt(pageIndex, PdfPoint(x / k, y / k))
            when {
                paragraph == null -> message(R.string.msg_no_paragraph)
                !paragraph.editable -> message(reasonText(paragraph.notEditableReason))
                else -> {
                    update { it.copy(selection = null) }
                    send(UiEvent.EditParagraph(paragraph))
                }
            }
        }
    }

    @StringRes
    private fun reasonText(reason: NotEditableReason?): Int = when (reason) {
        NotEditableReason.DOCUMENT_PROTECTED -> R.string.msg_protected
        NotEditableReason.INVISIBLE_TEXT -> R.string.reason_invisible
        NotEditableReason.UNREADABLE_CHARACTERS -> R.string.reason_unreadable
        NotEditableReason.UNSUPPORTED_WRITING_DIRECTION -> R.string.reason_direction
        null -> R.string.msg_edit_failed
    }

    /** Saves new text for a paragraph. The outcome is reported as [UiEvent.ParagraphResult]. */
    fun saveParagraph(paragraph: ParagraphInfo, text: String) {
        edit(reportTo = { error, arg -> send(UiEvent.ParagraphResult(error, arg)) }) { session ->
            val missing = session.unsupportedCharacters(paragraph, text)
            if (missing.isNotEmpty()) {
                throw PdfEditException(PdfEditException.Reason.UNSUPPORTED_CHARACTERS, missing)
            }
            // What is below the paragraph moves down or up with it, on to the next page and to
            // new pages if need be. That goes by page number, so it is only done while the
            // engine and the screen agree on the pages (see requireSamePages); otherwise the
            // paragraph is changed in the room it has.
            val result = session.replaceParagraph(paragraph, text, reflow = session.pageCount == doc?.sizes?.size)
            if (!result.changed) return@edit null
            tellHowItWent(paragraph.pageIndex, result)
            refreshAfter(paragraph.pageIndex, result)
        }
    }

    /** The message after a paragraph was saved: what moved, or why nothing could. */
    private fun tellHowItWent(page: Int, result: ParagraphEditResult) {
        val last = maxOf(page, result.lastPageChanged)
        when {
            result.flow == TextFlow.MOVED && result.pagesAdded > 0 -> send(
                UiEvent.Counted(R.plurals.msg_paragraph_pages_added, result.pagesAdded, (result.pageAdded + 1).toString(), undoable = true),
            )
            result.flow == TextFlow.MOVED && result.linesOnNextPage > 0 ->
                message(R.string.msg_paragraph_continues, (page + 2).toString(), undoable = true)
            result.flow == TextFlow.MOVED && last > page ->
                message(R.string.msg_paragraph_moved_on, (last + 1).toString(), undoable = true)
            result.flow == TextFlow.MOVED && result.movedBy > 0f -> message(R.string.msg_paragraph_moved_down, undoable = true)
            result.flow == TextFlow.MOVED && result.movedBy < 0f -> message(R.string.msg_paragraph_moved_up, undoable = true)
            result.flow == TextFlow.MOVED -> message(R.string.msg_paragraph_saved, undoable = true)
            else -> {
                // Changed in the room it had. Where that made a difference, say why nothing moved.
                val why = whyNothingMoved(result.flowObstacle)
                when {
                    result.overflowed && why != 0 -> message(R.string.msg_paragraph_saved_overflow_kept, getApplication<Application>().getString(why), long = true)
                    result.overflowed -> message(R.string.msg_paragraph_saved_overflow, long = true)
                    result.fontScale < 0.999f && why != 0 -> message(R.string.msg_paragraph_saved_smaller_kept, getApplication<Application>().getString(why), long = true)
                    result.fontScale < 0.999f -> message(R.string.msg_paragraph_saved_smaller, long = true)
                    else -> message(R.string.msg_paragraph_saved)
                }
            }
        }
    }

    /** Why what is below a paragraph stayed where it was, in words; 0 when there is nothing to tell. */
    @StringRes
    private fun whyNothingMoved(obstacle: FlowObstacle?): Int = when (obstacle) {
        null, FlowObstacle.SWITCHED_OFF -> 0
        FlowObstacle.NOT_BODY_TEXT -> R.string.flow_reason_not_body
        FlowObstacle.ENTANGLED -> R.string.flow_reason_entangled
        FlowObstacle.COLUMN_FULL -> R.string.flow_reason_column_full
        FlowObstacle.FRAME_FULL -> R.string.flow_reason_frame_full
        FlowObstacle.PAGE_FULL -> R.string.flow_reason_page_full
        FlowObstacle.PAGE_LAYOUT -> R.string.flow_reason_page_layout
        FlowObstacle.TOO_FAR -> R.string.flow_reason_too_far
        FlowObstacle.FAILED -> R.string.flow_reason_failed
    }

    /**
     * What the screen has to redraw after a paragraph was saved: its page and those that what
     * was below it went on to; where pages were put in, the pages from there on are laid out
     * afresh, and the reader stays where they are.
     */
    private fun refreshAfter(page: Int, result: ParagraphEditResult): Refresh = when {
        // (pages are only ever put in behind the paragraph's own; were it otherwise, the page
        // the reader looks at would no longer be where it was)
        result.pagesAdded > 0 -> Refresh.Structure(at = result.pageAdded.coerceAtLeast(0), showPage = page, keepPlace = result.pageAdded > page)
        else -> Refresh.Content(page, lastPage = maxOf(page, result.lastPageChanged))
    }

    // ---------------------------------------------------------------------------------------------
    // Sign: a picture of a signature, placed where the page is tapped
    // ---------------------------------------------------------------------------------------------

    private val signatureStore = SignatureStore(app)
    private val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** The signature that is placed. Written on the main thread only. */
    @Volatile
    private var signature: StampImage? = null

    /** The picture chosen in the dialog, as it was read, while the dialog is open. */
    private var chosenPicture: StampImage? = null
    private var draftJob: Job? = null

    private val _signatureDraft = MutableStateFlow<SignatureDraft?>(null)

    /** What the "Your signature" dialog shows; null while it is closed. */
    val signatureDraft: StateFlow<SignatureDraft?> = _signatureDraft

    /** What is kept on the device is fetched once, in the background. */
    private val signatureLoaded: Job = viewModelScope.launch {
        val (kept, size) = withContext(ioDispatcher) {
            Pair(signatureStore.load(), settings.getInt(KEY_SIGNATURE_SIZE, DEFAULT_SIGNATURE_SIZE))
        }
        signature = kept
        _state.update { it.copy(signSize = size.coerceIn(0, SIGNATURE_SIZES.lastIndex)) }
    }

    /** The Sign button: starts placing signatures, or stops. Without a signature yet, asks for one first. */
    fun toggleSignMode() {
        val s = _state.value
        if (s.phase != Phase.READY) return
        if (s.signMode) {
            stopSigning()
            return
        }
        viewModelScope.launch {
            signatureLoaded.join()
            if (signature == null) editSignature() else startSigning()
        }
    }

    private fun startSigning() {
        if (_state.value.phase != Phase.READY || signature == null) return
        dismissBox()
        _state.update {
            if (it.phase != Phase.READY || signature == null) {
                it
            } else {
                it.copy(signMode = true, selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList(), selection = null)
            }
        }
    }

    fun stopSigning() = _state.update { it.copy(signMode = false) }

    /** Opens the "Your signature" dialog. */
    fun editSignature() {
        viewModelScope.launch {
            signatureLoaded.join()
            if (_signatureDraft.value == null) {
                chosenPicture = null
                _signatureDraft.value = SignatureDraft(image = signature, kept = signature != null)
            }
        }
    }

    /**
     * A picture was chosen to make the signature from. It is read and worked on in the
     * background; the dialog shows the result, and nothing is kept until it is accepted.
     */
    fun choosePicture(uri: Uri) {
        draftJob?.cancel()
        chosenPicture = null
        // Also reached without the dialog: when Android had to restart the app while the
        // file screen was showing, the chosen picture is all that comes back.
        val before = _signatureDraft.value ?: SignatureDraft(image = signature, kept = signature != null)
        _signatureDraft.value = before.copy(busy = true, error = 0)
        draftJob = viewModelScope.launch {
            signatureLoaded.join()
            var picture: StampImage? = null
            var made: StampImage? = null
            var removePaper = true
            try {
                withContext(ioDispatcher) {
                    val read = pictures.read(uri)
                    picture = read
                    // a picture that is see-through already has no paper to take away
                    removePaper = !SignaturePicture.hasTransparency(read)
                    made = SignaturePicture.make(read, removePaper)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("signature picture", e)
            } catch (e: OutOfMemoryError) {
                logFailure("signature picture", e)
                picture = null
            }
            chosenPicture = picture
            _signatureDraft.update { draft ->
                when {
                    draft == null -> null
                    // nothing could be read: what was there before stays
                    picture == null -> SignatureDraft(
                        image = signature, kept = signature != null, error = R.string.err_picture_unreadable,
                    )
                    else -> SignatureDraft(
                        image = made, isNew = made != null, canRemovePaper = true, removePaper = removePaper,
                        error = if (made == null) R.string.err_signature_empty else 0, kept = signature != null,
                    )
                }
            }
            if (_signatureDraft.value == null) chosenPicture = null
        }
    }

    /** The switch "Remove the paper" in the dialog: makes the signature again from the chosen picture. */
    fun setRemovePaper(remove: Boolean) {
        val picture = chosenPicture ?: return
        val draft = _signatureDraft.value ?: return
        if (draft.busy || draft.removePaper == remove) return
        _signatureDraft.value = draft.copy(busy = true, removePaper = remove, error = 0)
        draftJob = viewModelScope.launch {
            val made = try {
                withContext(ioDispatcher) { SignaturePicture.make(picture, remove) }
            } catch (e: OutOfMemoryError) {
                logFailure("signature picture", e)
                null
            }
            _signatureDraft.update {
                it?.copy(
                    image = made, isNew = made != null, busy = false,
                    error = if (made == null) R.string.err_signature_empty else 0,
                )
            }
        }
    }

    /** "Use": the signature in the dialog is the one that is placed from now on, and placing starts. */
    fun useSignature() {
        val draft = _signatureDraft.value ?: return
        val image = draft.image ?: return
        if (draft.busy) return
        if (!draft.isNew) {
            closeSignatureDraft()
            startSigning()
            return
        }
        _signatureDraft.value = draft.copy(busy = true)
        draftJob = viewModelScope.launch {
            val kept = try {
                withContext(ioDispatcher + NonCancellable) { signatureStore.save(image) }
                true
            } catch (e: Exception) {
                logFailure("keep signature", e)
                false
            }
            // It can be used now even if it could not be kept for next time.
            signature = image
            closeSignatureDraft()
            if (!kept) message(R.string.msg_signature_not_kept, long = true)
            startSigning()
        }
    }

    /** The dialog was closed without accepting what it showed. */
    fun cancelSignature() {
        draftJob?.cancel()
        closeSignatureDraft()
    }

    private fun closeSignatureDraft() {
        chosenPicture = null
        _signatureDraft.value = null
    }

    /** "Remove from this device": the kept signature is forgotten. What was placed in documents stays there. */
    fun removeSignature() {
        draftJob?.cancel()
        chosenPicture = null
        signature = null
        _state.update { it.copy(signMode = false) }
        _signatureDraft.update { if (it == null) null else SignatureDraft() }
        viewModelScope.launch {
            signatureLoaded.join()
            withContext(ioDispatcher + NonCancellable) { signatureStore.clear() }
        }
        message(R.string.msg_signature_removed)
    }

    /**
     * Puts the signature on a page, its middle where the page was tapped ([x], [y] in the
     * page view's page coordinates) – or as near to it as the page's edges allow.
     */
    fun placeSignature(pageIndex: Int, x: Float, y: Float) {
        val image = signature ?: return
        val d = doc ?: return
        val s = _state.value
        if (!s.signMode) return
        val step = s.signSize
        edit { session ->
            val k = coordinateScale(d, session, pageIndex)
            val placed = place(d, session, image, pageIndex, PdfPoint(x / k, y / k), step, emptySet()) ?: return@edit null
            d.lastSignature = placed
            Refresh.Content(pageIndex)
        }
    }

    /**
     * Places [image] and tells the reader what they need to know about the spot. Engine thread.
     *
     * A signature becomes part of the page, and PDF viewers draw form fields, stamps and
     * notes on top of the page. Where one of those lies, the signature is under it. If this
     * device draws it, the reader sees that for themselves – and when it hides the signature
     * altogether, the check of the result refuses the edit. If this device does not draw it,
     * the signature looks fine here and may be covered elsewhere: that has to be said.
     *
     * @param told kinds the reader has been warned about at this spot already
     * @return null when nothing was placed and the reader has been told why
     */
    private fun place(
        d: OpenDocument, session: PdfSession, image: StampImage, page: Int, centre: PdfPoint, step: Int,
        told: Set<AnnotationKind>,
    ): Signed? {
        val size = session.pageSize(page)
        val width = SIGNATURE_SIZES[step] * min(size.width, size.height)
        val height = width * SIGNATURE_HEIGHT
        val box = session.imageBox(page, centre, width, height, image)
        val over = session.annotationKindsOver(page, box)
        val drawn = d.rasterizer.drawnAnnotationKinds
        try {
            session.placeImage(page, centre, width, height, image)
        } catch (e: PdfEditException) {
            val hiding = over.filter { it in drawn }
            if (e.reason == PdfEditException.Reason.VERIFICATION_FAILED && hiding.isNotEmpty()) {
                logFailure("sign (${e.reason})", e)
                message(R.string.msg_sign_hidden, spotNames(hiding), long = true)
                return null
            }
            throw e
        }
        val unseen = over.filter { it !in drawn }
        if (unseen.any { it !in told }) message(R.string.msg_sign_under, spotNames(unseen), long = true, undoable = true)
        return Signed(page, centre, step, image, session.undoDepth, told + unseen)
    }

    /** "a form field and a stamp": what lies at a spot, for a sentence. */
    private fun spotNames(kinds: Collection<AnnotationKind>): String {
        val names = AnnotationKind.entries.filter { it in kinds }.map { kind ->
            getApplication<Application>().getString(
                when (kind) {
                    AnnotationKind.FORM_FIELD -> R.string.spot_form_field
                    AnnotationKind.NOTE -> R.string.spot_note
                    AnnotationKind.STAMP -> R.string.spot_stamp
                    AnnotationKind.DRAWING -> R.string.spot_drawing
                    AnnotationKind.OTHER -> R.string.spot_other
                },
            )
        }
        return if (names.size == 1) {
            names[0]
        } else {
            getApplication<Application>().getString(R.string.list_and, names.dropLast(1).joinToString(", "), names.last())
        }
    }

    /**
     * Smaller or Larger: changes the size signatures are placed in. The signature placed
     * last, if nothing has been done since, is placed again in the new size: this is how its
     * size is adjusted after seeing it on the page.
     */
    fun resizeSignature(larger: Boolean) {
        val s = _state.value
        val step = (s.signSize + if (larger) 1 else -1).coerceIn(0, SIGNATURE_SIZES.lastIndex)
        if (step == s.signSize || s.working) return
        setSignatureSize(step)
        val d = doc ?: return
        edit { session ->
            val last = d.lastSignature
            if (last == null || last.step == step || session.undoDepth != last.depth || session.lastEditKind != EditKind.IMAGE_PLACED) {
                return@edit null
            }
            session.undo()
            cutBack(session)
            // From here on the document has changed, whatever happens next: nothing may leave
            // this block except by its end, where the screen is told to look again.
            var now: Signed? = null
            var failed = false
            try {
                now = place(d, session, last.image, last.page, last.centre, step, last.warned)
            } catch (e: Exception) {
                logFailure("resize signature", e)
                failed = true
            }
            if (now == null) {
                // not in the new size, then: back to the size it had
                now = try {
                    place(d, session, last.image, last.page, last.centre, last.step, last.warned)
                } catch (e: Exception) {
                    logFailure("restore signature", e)
                    null
                }
                setSignatureSize(last.step)
                when {
                    now == null -> message(R.string.msg_sign_lost, long = true)
                    failed -> message(R.string.msg_sign_size_failed, long = true)
                }
            }
            d.lastSignature = now
            Refresh.Content(last.page, reveal = true)
        }
    }

    private fun setSignatureSize(step: Int) {
        _state.update { it.copy(signSize = step) }
        settings.edit { putInt(KEY_SIGNATURE_SIZE, step) }
    }

    // ---------------------------------------------------------------------------------------------
    // Boxes to tick
    // ---------------------------------------------------------------------------------------------

    /**
     * What [UiState.box] stands for. Main thread only.
     *
     * @property form the form's own box, when it is one
     * @property inside the inside of a box that is only drawn on the page, in the engine's page coordinates
     * @property paper the colour of the paper in such a box, `0xRRGGBB`
     * @property corner how far its corners are rounded, in the engine's points
     */
    private class ChosenBox(val choice: BoxChoice, val form: FormBox?, val inside: Quad?, val paper: Int, val corner: Float)

    private var chosenBox: ChosenBox? = null
    private var boxSearch: Job? = null

    /**
     * Whether a tap is still being looked into. Nothing on the screen says so – most taps on
     * a page mean nothing, and the page must not flicker for them – so this is for tests,
     * which have to know when a tap that came to nothing has come to nothing.
     */
    internal val lookingForBox: Boolean get() = boxSearch?.isActive == true

    /** For tests as well: whether what the form has on a page has been read (see [boxStandIns]). */
    internal fun formBoxesKnown(pageIndex: Int): Boolean = doc?.formBoxes?.containsKey(pageIndex) == true

    /** What looking for a box at a tap came to. */
    private sealed interface Looked {
        class Found(val box: ChosenBox) : Looked

        /** There is a box, and this is why it is not on offer. */
        class Refused(@param:StringRes val text: Int) : Looked
    }

    /** A box as [BoxFinder] saw it in the picture of a page, in the page view's page coordinates. */
    private class SeenBox(
        val left: Float, val top: Float, val right: Float, val bottom: Float, val marked: Boolean, val paper: Int, val corner: Float,
    )

    /** Puts the box that is on offer away, and a tap whose box is still being looked for. */
    fun dismissBox() {
        boxSearch?.cancel()
        boxSearch = null
        chosenBox = null
        _state.update { if (it.box == null) it else it.copy(box = null) }
    }

    /**
     * A tap on a page with neither Select nor Sign switched on: if there is a box to tick
     * where the page was tapped, or within [reach] of it, it is put on offer ([UiState.box]).
     * If there is none, nothing happens at all – most taps on a page are meant for nothing.
     *
     * A box can be one of two things. A *form field* is known to the engine: where it is and
     * whether it is on. Any other box is a drawing and nothing more, and the app has to do
     * what the reader does: look at the page, at the picture the renderer makes of it
     * ([BoxFinder]).
     */
    private fun lookForBox(pageIndex: Int, x: Float, y: Float, reach: Float) {
        val d = doc ?: return
        // whatever comes of this tap, the box that was tapped before is no longer what is meant
        dismissBox()
        if (pageIndex !in 0 until d.sizes.size || !(reach >= 0f)) return
        val structure = d.structure
        boxSearch = viewModelScope.launch {
            val looked = try {
                // The page may be about to change: look once that is saved and on the screen.
                state.first { !it.working }
                findBox(d, pageIndex, x, y, min(reach, MAX_REACH), structure)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("look for a box", e)
                null
            } catch (e: OutOfMemoryError) {
                logFailure("look for a box", e)
                null
            }
            val s = _state.value
            if (doc !== d || looked == null || s.signMode || s.selectMode != SelectMode.OFF || s.selection != null || s.working) return@launch
            when (looked) {
                is Looked.Refused -> message(looked.text, long = true)
                is Looked.Found -> {
                    chosenBox = looked.box
                    _state.update { it.copy(box = looked.box.choice) }
                }
            }
        }
    }

    private suspend fun findBox(d: OpenDocument, pageIndex: Int, x: Float, y: Float, reach: Float, structure: Int): Looked? {
        // While the engine is still reading the document, the tap waits for it like any other.
        val waiting = !d.session.isCompleted
        if (waiting) {
            textRequests++
            _state.update { it.copy(textBusy = true) }
        }
        val session = try {
            d.session.await()
        } finally {
            if (waiting) {
                textRequests--
                if (textRequests == 0) _state.update { it.copy(textBusy = false) }
            }
        } ?: return null

        // What the form has on this page, and how the engine measures the page.
        val boxes = withContext(engineThread) {
            if (d.closed || d.structure != structure || pageIndex >= session.pageCount) null else {
                coordinateScale(d, session, pageIndex)
                session.formBoxes(pageIndex).also { d.formBoxes[pageIndex] = it }
            }
        } ?: return null
        val shown = sizeAsShown(d, pageIndex, structure) ?: return null
        val k = exactScale(d, pageIndex, shown) ?: return null
        val tapX = x / k.across
        val tapY = y / k.down
        fun away(q: Quad): Float {
            val dx = max(max(q.left - tapX, tapX - q.right), 0f)
            val dy = max(max(q.top - tapY, tapY - q.bottom), 0f)
            return sqrt(dx * dx + dy * dy)
        }
        fun ofForm(box: FormBox): Looked = when {
            !session.capabilities.canAnnotate -> Looked.Refused(R.string.msg_protected)
            box.locked -> Looked.Refused(R.string.msg_box_locked)
            box.checked && !box.canBeCleared -> Looked.Refused(R.string.msg_option_stays)
            else -> Looked.Found(
                ChosenBox(
                    BoxChoice(
                        pageIndex, box.box.left * k.across, box.box.top * k.down, box.box.right * k.across, box.box.bottom * k.down,
                        marked = box.checked, form = true, option = box.radio,
                    ),
                    box, null, 0, 0f,
                ),
            )
        }
        val ofTheForm = boxes.minByOrNull { away(it.box) }?.takeIf { away(it.box) <= reach / k.across }
        // a box of the form right under the finger is what was meant, whatever else is drawn there
        if (ofTheForm != null && away(ofTheForm.box) <= 0f) return ofForm(ofTheForm)

        val seen = lookAtPage(d, pageIndex, x, y, reach, structure, shown)
        if (seen != null) {
            val left = seen.left / k.across
            val top = seen.top / k.down
            val right = seen.right / k.across
            val bottom = seen.bottom / k.down
            val inside = Quad(left, top, right, top, right, bottom, left, bottom)
            // What is drawn where the form has a box *is* that box: many forms have the outline
            // on the page and a field on top of it, and some renderers draw the field itself.
            val same = boxes.firstOrNull { shared(it.box, inside) >= SAME_BOX * min(area(it.box), area(inside)) }
            if (same != null) return ofForm(same)
            if (ofTheForm == null || away(inside) <= away(ofTheForm.box)) {
                if (!session.capabilities.canEditContent) return Looked.Refused(R.string.msg_protected)
                return Looked.Found(
                    ChosenBox(
                        BoxChoice(pageIndex, seen.left, seen.top, seen.right, seen.bottom, marked = seen.marked),
                        null, inside, seen.paper, seen.corner / k.across,
                    ),
                )
            }
        }
        return ofTheForm?.let { ofForm(it) }
    }

    private fun area(q: Quad): Float = max(0f, q.right - q.left) * max(0f, q.bottom - q.top)

    /**
     * The patch that covers what is in a box whose inside is [inside]: a little smaller than
     * the inside ([PATCH_CLEAR] on every side).
     */
    private fun patchFor(inside: Quad): Quad {
        // (never down to nothing: a box is at least a few points across)
        val dx = min(PATCH_CLEAR, (inside.right - inside.left) / 4f)
        val dy = min(PATCH_CLEAR, (inside.bottom - inside.top) / 4f)
        return Quad(
            inside.left + dx, inside.top + dy, inside.right - dx, inside.top + dy,
            inside.right - dx, inside.bottom - dy, inside.left + dx, inside.bottom - dy,
        )
    }

    /** The area two upright boxes have in common. */
    private fun shared(a: Quad, b: Quad): Float =
        max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))

    /**
     * The size of a page as the renderer reports it, for a tap on that page.
     *
     * Pages are measured in the background after a document is opened, and until a page's
     * turn has come it is laid out in the size of another page. A tap on such a page has it
     * measured here and now. If it is as large as it was taken to be, the tap is where it
     * seems to be. If it is not, the page is about to be laid out afresh, and where on it the
     * finger came down cannot be told: null.
     */
    private suspend fun sizeAsShown(d: OpenDocument, pageIndex: Int, structure: Int): ShownSize? = withContext(renderThread) {
        if (d.closed || d.structure != structure) return@withContext null
        val was = d.sizes.getOrNull(pageIndex) ?: return@withContext null
        if (was.measured) return@withContext was
        if (pageIndex >= d.rasterizer.pageCount) return@withContext null
        val s = try {
            d.rasterizer.pageSize(pageIndex)
        } catch (_: Exception) {
            return@withContext null
        }
        if (abs(s[0] - was.width) > 0.01f || abs(s[1] - was.height) > 0.01f) null else ShownSize(s, measured = true)
    }

    /**
     * Has the renderer draw the part of the page around a tap, as large as a box within
     * [reach] of the tap can be, and looks for a box in that picture.
     *
     * @param size the size of the page as the renderer reports it
     */
    private suspend fun lookAtPage(
        d: OpenDocument, pageIndex: Int, x: Float, y: Float, reach: Float, structure: Int, size: ShownSize,
    ): SeenBox? {
        val scale = BoxFinder.SCALE
        val margin = BoxFinder.margin(reach)
        var width = 0
        var height = 0
        var originX = 0
        var originY = 0
        val pixels = withContext(renderThread) {
            if (d.closed || d.structure != structure) return@withContext null
            val renderer = d.rasterizer
            if (pageIndex >= renderer.pageCount) return@withContext null
            originX = floor(max(0f, x - margin) * scale).toInt()
            originY = floor(max(0f, y - margin) * scale).toInt()
            width = ceil(min(size.width, x + margin) * scale).toInt() - originX
            height = ceil(min(size.height, y + margin) * scale).toInt() - originY
            if (width < 8 || height < 8) return@withContext null
            val bitmap = createBitmap(width, height)
            try {
                renderer.render(pageIndex, bitmap, scale, originX.toFloat(), originY.toFloat())
                IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            } finally {
                bitmap.recycle()
            }
        } ?: return null
        val found = withContext(Dispatchers.Default) {
            BoxFinder.find(pixels, width, height, scale, x * scale - originX, y * scale - originY, reach * scale)
        } ?: return null
        return SeenBox(
            (originX + found.left) / scale, (originY + found.top) / scale, (originX + found.right) / scale, (originY + found.bottom) / scale,
            found.marked, found.paper, found.corner / scale,
        )
    }

    /**
     * The button of the box that is on offer: ticks it, clears it, or chooses the option.
     *
     * A box of the form is switched in the form, as any program for filling in forms does it.
     * A box that is only drawn gets a tick drawn into it; and one that has something in it is
     * cleared by taking that tick off again – or, when what is in it came with the document,
     * by covering it with a patch in the colour of the paper (see [PdfSession.clearBox]).
     */
    fun applyBox() {
        val chosen = chosenBox ?: return
        val d = doc ?: return
        // (while something else is being saved the offer stays, to be taken up after)
        if (_state.value.box != chosen.choice || _state.value.working) return
        val choice = chosen.choice
        val page = choice.pageIndex
        edit { session ->
            val drawn = d.rasterizer.drawnAnnotationKinds
            val form = chosen.form
            val inside = chosen.inside
            when {
                form != null -> {
                    val on = !choice.marked
                    if (!session.setFormBox(form, on)) return@edit null
                    formsChanged(session)
                    message(
                        when {
                            !on -> R.string.msg_box_cleared
                            choice.option -> R.string.msg_option_chosen
                            else -> R.string.msg_box_ticked
                        },
                        undoable = true,
                    )
                    // Where form fields are not drawn, the picture of the page is as it was;
                    // what the app draws in their place is not.
                    if (AnnotationKind.FORM_FIELD in drawn) Refresh.Content(page, allPages = true) else Refresh.Highlights(page)
                }
                inside == null -> null
                choice.marked -> {
                    val how = try {
                        session.clearBox(page, patchFor(inside), chosen.paper, max(0f, chosen.corner - PATCH_CLEAR))
                    } catch (e: PdfEditException) {
                        if (e.reason != PdfEditException.Reason.PAGE_CONTENT_UNREADABLE) throw e
                        logFailure("clear a box (${e.reason})", e)
                        message(R.string.msg_box_page_unreadable, long = true)
                        return@edit null
                    }
                    when (how) {
                        BoxCleared.TICK_REMOVED -> message(R.string.msg_box_cleared, undoable = true)
                        BoxCleared.COVERED -> message(R.string.msg_box_covered, long = true, undoable = true)
                    }
                    Refresh.Content(page)
                }
                else -> {
                    // A tick becomes part of the page, like a signature, and what viewers draw
                    // on top of the page lies on top of it too (see [place]).
                    val over = session.annotationKindsOver(page, inside)
                    try {
                        session.tickBox(page, inside)
                    } catch (e: PdfEditException) {
                        val hiding = over.filter { it in drawn }
                        when {
                            e.reason == PdfEditException.Reason.VERIFICATION_FAILED && hiding.isNotEmpty() ->
                                message(R.string.msg_box_hidden, spotNames(hiding), long = true)
                            e.reason == PdfEditException.Reason.PAGE_CONTENT_UNREADABLE -> message(R.string.msg_box_page_unreadable, long = true)
                            else -> throw e
                        }
                        logFailure("tick a box (${e.reason})", e)
                        return@edit null
                    }
                    val unseen = over.filter { it !in drawn }
                    if (unseen.isNotEmpty()) {
                        message(R.string.msg_box_under, spotNames(unseen), long = true, undoable = true)
                    } else {
                        message(R.string.msg_box_ticked, undoable = true)
                    }
                    Refresh.Content(page)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Undo
    // ---------------------------------------------------------------------------------------------

    /** Takes back the last edit made since the document was opened. */
    fun undo() {
        val d = doc
        edit { session ->
            val undone = session.undo()
            if (undone == null) {
                message(R.string.msg_nothing_to_undo)
                return@edit null
            }
            update { it.copy(selection = null, selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList()) }
            val page = undone.pageIndex
            when (undone.kind) {
                EditKind.HIGHLIGHT_ADDED -> {
                    message(R.string.msg_undone_highlight)
                    Refresh.Highlights(page, reveal = true)
                }
                EditKind.HIGHLIGHT_REMOVED -> {
                    message(R.string.msg_undone_highlight_removed)
                    Refresh.Highlights(page, reveal = true)
                }
                EditKind.PARAGRAPH_EDITED -> {
                    message(R.string.msg_undone_paragraph)
                    // What had moved on to the next pages is back, and pages that were added
                    // for it are gone again.
                    if (undone.pagesRemoved > 0) {
                        Refresh.Structure(at = undone.pagesRemovedAt.coerceAtLeast(0), showPage = page, keepPlace = undone.pagesRemovedAt > page)
                    } else {
                        Refresh.Content(page, reveal = true, lastPage = maxOf(page, undone.lastPageIndex))
                    }
                }
                EditKind.IMAGE_PLACED -> {
                    message(R.string.msg_undone_signature)
                    Refresh.Content(page, reveal = true)
                }
                EditKind.BOX_TICKED, EditKind.BOX_CLEARED -> {
                    message(R.string.msg_undone_box)
                    // (it may have been a box of the form, which can show on more pages than one)
                    formsChanged(session)
                    Refresh.Content(
                        page, reveal = true,
                        allPages = d != null && AnnotationKind.FORM_FIELD in d.rasterizer.drawnAnnotationKinds && d.formBoxes.values.any { it.isNotEmpty() },
                    )
                }
                EditKind.PAGE_DELETED -> {
                    message(R.string.msg_undone_page_deleted, (page + 1).toString())
                    Refresh.Structure(at = page, showPage = page)
                }
                EditKind.PAGES_ADDED -> {
                    message(R.string.msg_undone_pages_added)
                    // the page to show is the one the pages had been put behind
                    Refresh.Structure(at = page + 1, showPage = page)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Pages
    // ---------------------------------------------------------------------------------------------

    /** Removes a page from the document. [pageIndex] is the page as the screen numbers it. */
    fun deletePage(pageIndex: Int) {
        edit { session ->
            requireSamePages(session)
            session.deletePage(pageIndex)
            update { it.copy(selection = null, selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList()) }
            message(R.string.msg_page_deleted, (pageIndex + 1).toString(), undoable = true)
            Refresh.Structure(at = pageIndex, showPage = pageIndex)
        }
    }

    /**
     * Adds all pages of the PDF at [uri] behind page [afterPage] (as the screen numbers pages).
     *
     * The other PDF is first copied into the app's working directory, so that the engine and
     * the verifier read the same bytes however the file's provider behaves.
     */
    fun addPdfAfter(afterPage: Int, uri: Uri) = withDocument { d ->
        val incoming = File(d.workDir, "incoming.pdf")
        edit(
            prepare = {
                val length = try {
                    withContext(ioDispatcher) { DocumentSource(getApplication(), uri).copyTo(incoming) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw PdfEditException(PdfEditException.Reason.SOURCE_UNREADABLE, "The PDF to add could not be fetched", e)
                }
                if (length <= 0L) throw PdfEditException(PdfEditException.Reason.SOURCE_UNREADABLE, "The PDF to add is empty")
            },
            cleanup = { withContext(ioDispatcher) { incoming.delete() } },
        ) { session ->
            requireSamePages(session)
            val added = session.insertPages(afterPage, incoming)
            update { it.copy(selection = null, selectMode = SelectMode.OFF, anchorPage = -1, anchorQuads = emptyList()) }
            send(UiEvent.Counted(R.plurals.msg_pages_added, added, (afterPage + 1).toString(), undoable = true))
            Refresh.Structure(at = afterPage + 1, showPage = afterPage + 1, newContent = true)
        }
    }

    /**
     * Operations on whole pages go by page number, so the engine and the renderer must agree
     * on what the pages are. In a file with a damaged page list they may not.
     */
    private fun requireSamePages(session: PdfSession) {
        if (session.pageCount != doc?.sizes?.size) {
            throw PdfEditException(PdfEditException.Reason.NOT_EDITABLE, "The page list of this document is damaged")
        }
    }

    /**
     * Runs [block] with the open document. If a document is still being opened, waits for that
     * first: this is how a file chosen in a system screen is dealt with when Android had to
     * restart the app while that screen was showing, and the document is only just coming back.
     */
    private fun withDocument(block: (OpenDocument) -> Unit) {
        doc?.let {
            block(it)
            return
        }
        val opening = openJob ?: return
        viewModelScope.launch {
            opening.join()
            // unless yet another document was asked for in the meantime
            if (openJob === opening) doc?.let(block)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Running things on the engine
    // ---------------------------------------------------------------------------------------------

    private var textRequests = 0

    /**
     * Runs [block] on the engine thread once the document's text is available. Requests run
     * strictly in the order they were made.
     */
    private fun withText(block: Scope.(OpenDocument, PdfSession) -> Unit) {
        val d = doc ?: return
        textRequests++
        _state.update { it.copy(textBusy = true) }
        // UNDISPATCHED: reach the engine queue immediately, so two requests made one after the
        // other cannot overtake each other.
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                if (!d.session.isCompleted) message(R.string.msg_preparing_text)
                val session = d.session.await()
                if (session == null) {
                    message(R.string.msg_text_unavailable, long = true)
                } else if (doc === d) {
                    withContext(engineThread) {
                        if (!d.closed) Scope(d).block(d, session)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("text", e)
                message(R.string.msg_edit_failed)
            } finally {
                textRequests--
                if (textRequests == 0) _state.update { it.copy(textBusy = false) }
            }
        }
    }

    /** What code running on the engine thread may do to the UI state. */
    private inner class Scope(private val d: OpenDocument) {
        fun update(change: (UiState) -> UiState) {
            if (doc === d) _state.update(change)
        }

        /**
         * To be called when an edit made the document's file shorter and goes on to add to it:
         * what the user's file has in common with it ends where it was cut (see
         * [OpenDocument.shared]).
         */
        fun cutBack(session: PdfSession) {
            d.shared = minOf(d.shared, session.currentFile.length())
        }

        /**
         * To be called when an edit changed the state of the form: what is known of its tick
         * boxes is read again, here on the engine thread, so that the screen never shows a
         * moment of the old state.
         */
        fun formsChanged(session: PdfSession) {
            for (page in d.formBoxes.keys.toList()) {
                d.formBoxes[page] = try {
                    session.formBoxes(page)
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }
    }

    /** What the screen has to do after an edit. */
    private sealed interface Refresh {
        /** Highlights on a page changed; the picture of the page is still right. */
        class Highlights(val page: Int, val reveal: Boolean = false) : Refresh

        /**
         * What is drawn on a page changed.
         *
         * @property allPages other pages may show the change as well (the state of a form field)
         * @property lastPage the pages up to this one changed as well (what was below an edited
         *   paragraph went on to them)
         */
        class Content(val page: Int, val reveal: Boolean = false, val allPages: Boolean = false, val lastPage: Int = page) : Refresh

        /**
         * Pages were added or removed.
         *
         * @property at number of the first page that was added or removed
         * @property showPage the page to bring into view
         * @property newContent the pages came from elsewhere and may hold things that are not displayed
         * @property keepPlace the reader stays where they are, and [showPage] is only brought
         *   into view if it is not; the pages before [at] keep their pictures until the new ones
         *   are drawn (an edited paragraph whose end, or what followed it, went on to new pages)
         */
        class Structure(val at: Int, val showPage: Int, val newContent: Boolean = false, val keepPlace: Boolean = false) : Refresh
    }

    /**
     * Runs an edit, then refreshes what the screen shows and mirrors the document back to where
     * it came from. [block] returns what has to be refreshed, or null when nothing was written.
     *
     * @param prepare what has to be fetched before the engine can start; may take a while
     * @param cleanup runs when the edit is over, however it ended, if [prepare] was started
     */
    private fun edit(
        reportTo: ((Int, String?) -> Unit)? = null,
        prepare: (suspend () -> Unit)? = null,
        cleanup: (suspend () -> Unit)? = null,
        block: Scope.(PdfSession) -> Refresh?,
    ) {
        val d = doc
        if (d == null || _state.value.working) {
            // Something else is being saved right now; whoever asked must not be left waiting.
            reportTo?.invoke(R.string.msg_stale, null)
            return
        }
        // The page is about to change: a box on it that is on offer may not be what it was.
        dismissBox()
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            var error = 0
            var argument: String? = null
            var reopenNeeded = false
            var prepared = false
            try {
                val session = d.session.await()
                if (session == null) {
                    error = R.string.msg_text_unavailable
                } else if (doc === d) {
                    if (prepare != null) {
                        prepared = true
                        prepare()
                    }
                    val (refresh, canUndo) = withContext(engineThread) {
                        val refresh = Scope(d).block(session)
                        if (refresh != null) {
                            d.shared = minOf(d.shared, session.currentFile.length())
                            val pages = when (refresh) {
                                is Refresh.Highlights -> refresh.page..refresh.page
                                is Refresh.Content -> refresh.page..refresh.lastPage
                                is Refresh.Structure -> IntRange.EMPTY
                            }
                            for (page in pages) {
                                coordinateScale(d, session, page)
                                d.markups[page] = session.markups(page)
                            }
                            // Tick boxes of the form move along with the text they stand in. (After
                            // an edit of the form itself, formsChanged has read them all already.)
                            if (refresh is Refresh.Content && !refresh.allPages) {
                                for (page in pages) {
                                    if (d.formBoxes.containsKey(page)) {
                                        d.formBoxes[page] = try {
                                            session.formBoxes(page)
                                        } catch (_: Exception) {
                                            emptyList()
                                        }
                                    }
                                }
                            }
                        }
                        Pair(refresh, session.canUndo)
                    }
                    if (doc === d) _state.update { it.copy(canUndo = canUndo) }
                    when (refresh) {
                        null -> {}
                        is Refresh.Highlights -> if (doc === d) {
                            _state.update { it.copy(markupVersion = it.markupVersion + 1) }
                            if (refresh.reveal) send(UiEvent.RevealPage(refresh.page))
                        }
                        is Refresh.Content -> {
                            reopenRasterizer(d, session)
                            if (doc === d) {
                                _state.update { it.copy(markupVersion = it.markupVersion + 1) }
                                if (refresh.allPages) send(UiEvent.AllPagesChanged)
                                send(UiEvent.PageChanged(refresh.page, refresh.reveal))
                                for (page in refresh.page + 1..refresh.lastPage) send(UiEvent.PageChanged(page, reveal = false))
                            }
                        }
                        is Refresh.Structure -> {
                            reopenNeeded = !restructure(d, session, refresh)
                            if (!reopenNeeded && refresh.newContent && doc === d) warnAboutContentThatIsNotShown(d, session)
                        }
                    }
                    if (refresh != null) mirrorToSource(d, session)
                }
            } catch (e: PdfEditException) {
                if (e.reason != PdfEditException.Reason.UNSUPPORTED_CHARACTERS) logFailure("edit (${e.reason})", e)
                when (e.reason) {
                    PdfEditException.Reason.UNSUPPORTED_CHARACTERS -> {
                        error = R.string.msg_unsupported_chars
                        argument = e.message?.substringAfter(": ", e.message ?: "")
                    }
                    PdfEditException.Reason.NOT_ALLOWED -> error = R.string.msg_protected
                    PdfEditException.Reason.NOT_EDITABLE -> error = R.string.msg_edit_failed
                    PdfEditException.Reason.STALE -> error = R.string.msg_stale
                    PdfEditException.Reason.LAST_PAGE -> error = R.string.msg_last_page
                    PdfEditException.Reason.SOURCE_UNREADABLE -> error = R.string.msg_add_pdf_unreadable
                    PdfEditException.Reason.SOURCE_PROTECTED -> error = R.string.msg_add_pdf_protected
                    PdfEditException.Reason.PAGE_CONTENT_UNREADABLE -> error = R.string.msg_sign_page_unreadable
                    else -> error = R.string.msg_edit_failed
                }
                // A failed edit rolled the engine back; what the screen shows is still correct,
                // but handles it holds (the selection) are no longer valid.
                if (e.reason != PdfEditException.Reason.UNSUPPORTED_CHARACTERS && doc === d) {
                    _state.update { it.copy(selection = null) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("edit", e)
                error = R.string.msg_edit_failed
            } finally {
                if (prepared && cleanup != null) {
                    withContext(NonCancellable) {
                        try {
                            cleanup()
                        } catch (_: Exception) {
                        }
                    }
                }
                _state.update { it.copy(working = false) }
            }
            if (reopenNeeded && doc === d) {
                // The change is saved, but the screen could not be brought up to date with it.
                closeDocument()
                error = R.string.msg_reopen_needed
            }
            if (reportTo != null) reportTo(error, argument) else if (error != 0) message(error, argument, long = true)
        }
    }

    /** After page content changed, the renderer must read the new file. */
    private suspend fun reopenRasterizer(d: OpenDocument, session: PdfSession) {
        val file = withContext(engineThread) { session.currentFile }
        withContext(renderThread) {
            if (d.closed) return@withContext
            val fresh = try {
                rasterizers.open(file)
            } catch (_: Exception) {
                null
            } ?: return@withContext
            val old = d.rasterizer
            d.rasterizer = fresh
            old.close()
        }
    }

    /**
     * After pages were added or removed: the renderer reads the new file, the list of page
     * sizes is rearranged to match, and everything remembered per page number is forgotten.
     *
     * @return false if the new file could not be opened for display
     */
    private suspend fun restructure(d: OpenDocument, session: PdfSession, change: Refresh.Structure): Boolean {
        val file = withContext(engineThread) { session.currentFile }
        val done = withContext(renderThread) {
            if (d.closed) return@withContext true
            val fresh = try {
                rasterizers.open(file)
            } catch (_: Exception) {
                null
            } ?: return@withContext false
            val old = d.sizes
            val count = fresh.pageCount
            val sizes = splice(old, count, change.at)
            // Pages that are new are measured right away (up to a point), so that they appear
            // in their real shape; the rest follows in the background.
            val added = count - old.size
            for (i in change.at until minOf(count, change.at + added, change.at + MEASURE_AT_ONCE)) {
                try {
                    sizes[i] = ShownSize(fresh.pageSize(i), measured = true)
                } catch (_: Exception) {
                }
            }
            val previous = d.rasterizer
            d.rasterizer = fresh
            d.sizes = sizes
            d.structure++
            previous.close()
            true
        }
        if (!done) return false
        if (doc !== d) return true
        d.markups.clear()
        d.markupsRequested.clear()
        d.engineSizes.clear()
        d.formBoxes.clear()
        d.formBoxesRequested.clear()
        d.standIns.clear()
        val count = d.sizes.size
        _state.update {
            it.copy(
                pageCount = count,
                structureVersion = it.structureVersion + 1,
                showPage = change.showPage.coerceIn(0, maxOf(0, count - 1)),
                keepPlace = change.keepPlace,
                keepPictures = if (change.keepPlace) change.at.coerceIn(0, count) else 0,
                markupVersion = it.markupVersion + 1,
                selection = null,
                selectMode = SelectMode.OFF,
                anchorPage = -1,
                anchorQuads = emptyList(),
            )
        }
        viewModelScope.launch { measurePages(d, first = 0) }
        return true
    }

    /**
     * The list of page sizes after pages were added or removed at [at]: entries are taken out
     * there, or put in as copies of their neighbour until the new pages have been measured.
     */
    private fun splice(old: Array<ShownSize>, count: Int, at: Int): Array<ShownSize> {
        val position = at.coerceIn(0, old.size)
        val list = ArrayList<ShownSize>(count)
        // a page that is new is taken to be as large as its neighbour, and is not measured
        fun like(other: ShownSize?) = ShownSize(other?.size?.clone() ?: floatArrayOf(612f, 792f), measured = false)
        if (count <= old.size) {
            val removed = old.size - count
            for (i in old.indices) if (i < position || i >= position + removed) list.add(old[i])
        } else {
            val guess = old.getOrNull(position) ?: old.lastOrNull()
            for (i in 0 until position) list.add(old[i])
            repeat(count - old.size) { list.add(like(guess)) }
            for (i in position until old.size) list.add(old[i])
        }
        // a list that does not fit (it cannot, but the screen must never be handed one) is rebuilt
        while (list.size > count) list.removeAt(list.size - 1)
        while (list.size < count) list.add(like(list.lastOrNull()))
        return list.toTypedArray()
    }

    // ---------------------------------------------------------------------------------------------
    // "These edits are saved instantly over the same file"
    // ---------------------------------------------------------------------------------------------

    private suspend fun mirrorToSource(d: OpenDocument, session: PdfSession) {
        if (!d.writable) {
            // Nothing can be written to the user's file. It is still the same as the app's
            // copy if it was never written to and every edit has been undone again.
            val same = d.remoteUntouched && !withContext(engineThread) { session.canUndo }
            if (doc === d) _state.update { it.copy(editsNotInOriginal = !same) }
            return
        }
        val ok = withContext(ioDispatcher + NonCancellable) {
            d.syncLock.withLock {
                var prefix = 0L
                try {
                    // A private snapshot, so a later edit cannot swap the file while it is read.
                    val snapshot = withContext(engineThread) {
                        val copy = File(d.workDir, "outgoing.pdf")
                        session.copyTo(copy)
                        prefix = d.shared
                        d.shared = copy.length()
                        copy
                    }
                    d.remoteUntouched = false
                    // Only what follows the shared bytes is written: an edit appends to the
                    // user's file, an undo cuts its end off again.
                    d.source.push(snapshot, prefix, d.remoteLength)
                    d.remoteLength = snapshot.length()
                    snapshot.delete()
                    true
                } catch (e: Exception) {
                    logFailure("write back", e)
                    // What the user's file holds behind the bytes that were left alone is unknown now.
                    withContext(engineThread) { d.shared = minOf(d.shared, prefix) }
                    d.remoteLength = -1L
                    false
                }
            }
        }
        if (doc !== d) return
        if (ok) {
            _state.update { it.copy(editsNotInOriginal = false) }
        } else {
            d.writable = false
            _state.update { it.copy(editsNotInOriginal = true) }
            message(R.string.msg_not_saved_to_original, long = true)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Feature 1: save copy   ·   Feature 2: share
    // ---------------------------------------------------------------------------------------------

    /**
     * Name to suggest for a copy.
     *
     * @param pages the pages the copy will hold (counted from 0), or null for all of them
     */
    fun suggestedCopyName(pages: IntRange? = null): String = PageRange.copyName(displayName, pages)

    /**
     * Writes the document to [target].
     *
     * A copy to hand on holds what the document shows now and nothing that was taken out of
     * it (see [PdfSession.exportTo]). With [adopt], [target] becomes the document's own file
     * instead and gets its bytes exactly as they are, so that later edits can be appended to
     * it and undone.
     *
     * @param adopt continue working on [target] from now on (used when the original location
     *   is read-only: edits are then saved over the newly created file)
     * @param pages the pages to write (counted from 0), or null for all of them; not with [adopt]
     */
    fun saveCopyTo(target: Uri, adopt: Boolean, pages: IntRange? = null) = withDocument { d ->
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            val destination = DocumentSource(getApplication(), target)
            var failure = 0
            val length = try {
                val copy = if (adopt) snapshot(d, "copy.pdf") else export(d, "copy.pdf", pages)
                withContext(ioDispatcher) {
                    try {
                        destination.push(copy, 0L, -1L)
                        copy.length()
                    } finally {
                        copy.delete()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("save copy", e)
                failure = copyFailure(e, R.string.msg_save_copy_failed)
                -1L
            } finally {
                _state.update { it.copy(working = false) }
            }
            if (doc !== d) return@launch
            if (length < 0) {
                message(failure, long = true)
                return@launch
            }
            if (adopt) {
                destination.persistPermissions()
                d.syncLock.withLock {
                    d.source = destination
                    d.remoteLength = length
                    d.writable = true
                    d.remoteUntouched = false
                    // The new file holds the document as it was when the copy was taken; all
                    // that is certain to be shared with later states is the document as opened.
                    withContext(engineThread) { d.shared = d.baseFile.length() }
                }
                recents.add(target, destination.displayName)
                _state.update { it.copy(title = destination.displayName, editsNotInOriginal = false) }
            }
            message(R.string.msg_saved_copy)
        }
    }

    /**
     * Prepares the document for sharing and hands the file to the screen.
     *
     * @param pages the pages to share (counted from 0), or null for all of them
     */
    fun share(pages: IntRange? = null) {
        val d = doc ?: return
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            var failure = 0
            val file = try {
                val copy = export(d, "share.pdf", pages)
                withContext(ioDispatcher) {
                    val dir = File(getApplication<Application>().cacheDir, "shared")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    // the name tells whoever receives it that these are some pages of the document
                    val name = if (pages == null) d.source.displayName else PageRange.copyName(d.source.displayName, pages)
                    val out = File(dir, safeFileName(name))
                    if (!copy.renameTo(out)) {
                        copy.copyTo(out, overwrite = true)
                        copy.delete()
                    }
                    out
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("share", e)
                failure = copyFailure(e, R.string.msg_share_failed)
                null
            } finally {
                _state.update { it.copy(working = false) }
            }
            if (file == null) message(failure, long = true) else send(UiEvent.Share(file))
        }
    }

    /** The document's own file as it is now: every edit, and everything the edits replaced. */
    private suspend fun snapshot(d: OpenDocument, name: String): File {
        val target = File(d.workDir, name)
        val session = d.loaded
        if (session != null) {
            withContext(engineThread) { session.copyTo(target) }
        } else {
            // The engine is still loading, so nothing can have been edited yet.
            withContext(ioDispatcher) { d.baseFile.copyTo(target, overwrite = true) }
        }
        return target
    }

    /**
     * The document, or some of its pages, as a file to hand on: what it shows now, without
     * what was taken out of it. See [PdfSession.exportTo].
     */
    private suspend fun export(d: OpenDocument, name: String, pages: IntRange?): File {
        val target = File(d.workDir, name)
        // Taking pages out needs the engine. The whole document only needs it once it has
        // loaded: before that, nothing can have been edited, and the file is what was opened.
        val session = if (pages != null) d.session.await() else d.loaded
        when {
            session != null -> withContext(engineThread) {
                if (pages != null) {
                    if (session.pageCount != d.sizes.size) {
                        throw PdfEditException(PdfEditException.Reason.NOT_EDITABLE, "The page list of this document is damaged")
                    }
                    if (pages.first < 0 || pages.last < pages.first || pages.last >= session.pageCount) {
                        throw PdfEditException(PdfEditException.Reason.STALE, "The document no longer has these pages")
                    }
                }
                session.exportTo(target, pages)
            }
            pages == null -> withContext(ioDispatcher) { d.baseFile.copyTo(target, overwrite = true) }
            else -> throw PdfEditException(PdfEditException.Reason.NOT_EDITABLE, "The text of this document could not be read")
        }
        return target
    }

    /** What to tell the reader when a copy could not be made. */
    @StringRes
    private fun copyFailure(e: Exception, @StringRes otherwise: Int): Int = when ((e as? PdfEditException)?.reason) {
        PdfEditException.Reason.NOT_ALLOWED -> R.string.msg_range_protected
        PdfEditException.Reason.NOT_EDITABLE -> R.string.msg_range_unavailable
        PdfEditException.Reason.STALE -> R.string.msg_stale
        else -> otherwise
    }

    /**
     * Records why something failed, for bug reports. Only the kind of failure is logged, never
     * document names or content.
     */
    private fun logFailure(what: String, e: Throwable) {
        var cause: Throwable? = e
        val chain = StringBuilder()
        var depth = 0
        while (cause != null && depth < 4) {
            if (depth > 0) chain.append(" <- ")
            chain.append(cause.javaClass.simpleName)
            depth++
            cause = cause.cause
        }
        android.util.Log.w(TAG, "$what failed: $chain")
    }

    companion object {
        /**
         * For tests only: while this is set, no page is measured. Pages are drawn as soon as
         * a document is open and measured in the background, and which of the two comes first
         * for a page is a matter of which thread is quicker. A test sets this to have it the
         * one way that went wrong (see PdfPagesView.onPageSizesChanged, and [ratio]).
         */
        internal var holdMeasuring: Boolean
            get() = measuringHeld != null
            set(hold) {
                if (hold) {
                    if (measuringHeld == null) measuringHeld = CompletableDeferred()
                } else {
                    measuringHeld?.complete(Unit)
                    measuringHeld = null
                }
            }

        @Volatile
        private var measuringHeld: CompletableDeferred<Unit>? = null

        /**
         * The names of the working directories made since the app was started, whichever
         * screen made them (see [cleanOldWorkDirs]). A name is a few characters and there is
         * one for each document opened; nothing is ever taken out.
         */
        private val madeInThisRun: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** How many newly added pages are measured before the screen is updated. */
        private const val MEASURE_AT_ONCE = 40

        /**
         * The widths a signature can be placed in, as shares of the page's shorter side: on a
         * sheet of A4 or Letter from about 2 cm to about 10 cm, each step a quarter more.
         */
        val SIGNATURE_SIZES: FloatArray = floatArrayOf(0.10f, 0.125f, 0.155f, 0.195f, 0.24f, 0.30f, 0.375f, 0.47f)

        /** About 5 cm wide on A4 or Letter: the size of a signature written with a pen. */
        const val DEFAULT_SIGNATURE_SIZE = 4

        /** How high a signature may be for its width; a picture that is higher is placed narrower. */
        private const val SIGNATURE_HEIGHT = 0.45f

        private const val KEY_SIGNATURE_SIZE = "signature_size"

        /** How far from a tap a box to tick may be, in points of the page, when the screen does not say. */
        const val DEFAULT_REACH = 6f

        /** … and the furthest the screen may say: the part of the page that is looked at grows with it. */
        const val MAX_REACH = 24f

        /** A box seen on the page and a box of the form that share this much of the smaller one are the same box. */
        private const val SAME_BOX = 0.5f

        /**
         * How much further than the inside of a box (which [BoxFinder] reports a tenth of a
         * point clear of the lines) a patch stays away from the lines of the box, in points.
         *
         * Where the edge of a patch and the edge of a line fall into the same pixel, a
         * renderer has to make one colour of the two, and the line gets lighter: the nearer
         * the patch, the more. Two tenths of a point in all is where every side of a box
         * keeps at least four fifths of its ink on a phone's screen, lines as fine as a
         * third of a point included, with PDFium (Android, Chrome) and MuPDF; at one tenth
         * it was as little as 72 %. What it costs: of a mark that reaches the lines – a
         * cross from corner to corner – two tenths of a point stay uncovered beside them,
         * 0.07 mm on paper. Measured by the cross check (`check_outlines` in
         * `tools/cross_validate.py`, on the boxes of `BoxTest.aPatchLeavesTheLinesOfTheBoxAlone`).
         */
        private const val PATCH_CLEAR = 0.1f
    }

    private fun safeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifBlank { "document" }
        return if (cleaned.endsWith(".pdf", ignoreCase = true)) cleaned else "$cleaned.pdf"
    }
}
