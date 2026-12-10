package io.github.legacylive88.simplepdfs

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.method.LinkMovementMethod
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.legacylive88.simplepdfs.databinding.ActivityMainBinding
import io.github.legacylive88.simplepdfs.databinding.DialogAboutBinding
import io.github.legacylive88.simplepdfs.databinding.DialogEditParagraphBinding
import io.github.legacylive88.simplepdfs.databinding.DialogLicencesBinding
import io.github.legacylive88.simplepdfs.databinding.DialogPagesBinding
import io.github.legacylive88.simplepdfs.databinding.DialogSignatureBinding
import io.github.legacylive88.simplepdfs.doc.PageRange
import io.github.legacylive88.simplepdfs.pdfcore.ParagraphInfo
import io.github.legacylive88.simplepdfs.pdfcore.StampImage
import io.github.legacylive88.simplepdfs.view.PdfPagesView
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * The single screen of the app: the pages, a title bar, a bar of tools at the bottom and,
 * while no document is open, a start screen. All behaviour lives in [DocumentViewModel].
 */
class MainActivity : AppCompatActivity(), PdfPagesView.Listener {

    private lateinit var b: ActivityMainBinding
    private val vm: DocumentViewModel by viewModels()

    private var systemTop = 0
    private var systemBottom = 0
    private var shown: UiState? = null
    private var attachedDocument: Uri? = null
    private var editor: EditorDialog? = null
    private var pagesDialog: PagesDialog? = null
    private var signatureDialog: SignatureDialog? = null

    /** Whether the question "all pages, or only some?" is on the screen. */
    internal val askingWhichPages: Boolean get() = pagesDialog != null

    /** Whether "Your signature" is on the screen. */
    internal val showingSignature: Boolean get() = signatureDialog != null

    /** What the reader asked for while a change was still being saved; see [onceSaved]. */
    private var whenSaved: (() -> Unit)? = null

    // What the reader asked for before one of the system's file screens was opened. Android may
    // restart the app while such a screen is showing, so these are kept in the saved state.

    /** The copy being saved becomes the document's own file ("Save as…"). */
    internal var saveAsAdopts = false

    /** The pages chosen for the copy being saved (counted from 0); null for all of them. */
    internal var copyPages: IntRange? = null

    /** The page the PDF being chosen will be added after (counted from 0); -1 when none is. */
    internal var addAfterPage = -1

    private val pickDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.open(uri, persist = true)
    }

    private val createCopy = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val pages = copyPages
        copyPages = null
        if (uri != null) vm.saveCopyTo(uri, adopt = saveAsAdopts, pages = if (saveAsAdopts) null else pages)
    }

    private val pickAddition = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val after = addAfterPage
        addAfterPage = -1
        if (uri != null && after >= 0) vm.addPdfAfter(after, uri)
    }

    private val pickSignature = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.choosePicture(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.pages.listener = this
        b.pages.setPageBackgroundColor(MaterialColors.getColor(b.root, R.attr.pageBackdrop))
        setUpInsets()
        setUpControls()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.state.collect { render(it) } }
                launch { vm.events.collect { handle(it) } }
                launch { vm.signatureDraft.collect { showSignature(it) } }
            }
        }

        onBackPressedDispatcher.addCallback(this, backCallback)

        if (savedInstanceState == null) {
            handleIntent(intent)
        } else {
            saveAsAdopts = savedInstanceState.getBoolean(KEY_SAVE_ADOPTS, false)
            copyPages = savedInstanceState.getIntArray(KEY_COPY_PAGES)?.takeIf { it.size == 2 }?.let { it[0]..it[1] }
            addAfterPage = savedInstanceState.getInt(KEY_ADD_AFTER, -1)
            if (vm.state.value.phase == Phase.EMPTY) {
                // The process was killed while a document was open: open it again. A file
                // chosen in the meantime is handed over right after this; the view model
                // holds it back until the document is there.
                val uri = savedInstanceState.getString(KEY_URI)?.let(Uri::parse)
                if (uri != null) vm.open(uri, persist = false)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        }
        if (uri != null) vm.open(uri, persist = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        vm.currentUri?.let { outState.putString(KEY_URI, it.toString()) }
        outState.putBoolean(KEY_SAVE_ADOPTS, saveAsAdopts)
        copyPages?.let { outState.putIntArray(KEY_COPY_PAGES, intArrayOf(it.first, it.last)) }
        outState.putInt(KEY_ADD_AFTER, addAfterPage)
    }

    override fun onDestroy() {
        editor?.dismiss()
        pagesDialog?.dismiss()
        // only the window goes; what it showed stays with the view model and comes back with the next screen
        signatureDialog?.close()
        b.pages.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------------
    // Set-up
    // ---------------------------------------------------------------------------------------------

    private fun setUpInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            systemTop = bars.top
            systemBottom = bars.bottom
            b.statusScrim.updateLayoutParams { height = bars.top }
            b.navigationScrim.updateLayoutParams { height = bars.bottom }
            b.topBar.updatePadding(left = bars.left, top = bars.top, right = bars.right)
            b.bottomArea.updatePadding(left = bars.left, right = bars.right, bottom = bars.bottom)
            b.home.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            b.showTools.updateLayoutParams<android.widget.FrameLayout.LayoutParams> {
                topMargin = bars.top + dp(8)
                rightMargin = bars.right + dp(8)
            }
            updatePageInsets()
            insets
        }
        // The bars sit on top of the pages; tell the page view how much they cover.
        val relayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePageInsets() }
        b.topBar.addOnLayoutChangeListener(relayout)
        b.bottomArea.addOnLayoutChangeListener(relayout)
    }

    private fun updatePageInsets() {
        val top = if (b.topBar.isVisible) b.topBar.height else systemTop
        val bottom = if (b.bottomArea.isVisible) b.bottomArea.height else systemBottom
        b.pages.setContentInsets(top, bottom)
    }

    private fun setUpControls() {
        b.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_open -> openPicker()
                R.id.menu_add_pdf -> onceSaved { pickPdfToAdd() }
                R.id.menu_delete_page -> onceSaved { confirmDeletePage() }
                R.id.menu_close -> vm.closeDocument()
                R.id.menu_about -> showAbout()
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        b.homeOpen.setOnClickListener { openPicker() }

        // Feature 5: select
        b.toolSelect.setOnClickListener { vm.toggleSelectMode() }
        b.toolSign.setOnClickListener { vm.toggleSignMode() }
        b.toolUndo.setOnClickListener { vm.undo() }
        // Feature 1: save copy
        b.toolSaveCopy.setOnClickListener { onceSaved { askWhichPages(forShare = false) } }
        // Feature 2: share
        b.toolShare.setOnClickListener { onceSaved { askWhichPages(forShare = true) } }
        // Feature 3: show / hide tools
        b.toolHide.setOnClickListener { vm.setToolsVisible(false) }
        b.showTools.setOnClickListener { vm.setToolsVisible(true) }

        b.selCopy.setOnClickListener { vm.copySelection() }
        b.selHighlight.setOnClickListener { vm.highlightSelection() }
        b.selRemoveHighlight.setOnClickListener { vm.removeHighlightFromSelection() }
        b.selDone.setOnClickListener { vm.clearSelection() }

        // Sign. A size is changed once the signature that is being placed right now is there.
        b.signSmaller.setOnClickListener { onceSaved { vm.resizeSignature(larger = false) } }
        b.signLarger.setOnClickListener { onceSaved { vm.resizeSignature(larger = true) } }
        b.signUndo.setOnClickListener { vm.undo() }
        b.signPicture.setOnClickListener { vm.editSignature() }
        b.signDone.setOnClickListener { vm.stopSigning() }

        // A box on the page that was tapped: tick it or clear it, or leave it.
        b.boxApply.setOnClickListener { vm.applyBox() }
        b.boxLeave.setOnClickListener { vm.dismissBox() }

        b.bannerSaveAs.setOnClickListener { askWhereToSave(adopt = true, pages = null) }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val s = vm.state.value
            when {
                s.box != null -> vm.dismissBox()
                s.selectMode != SelectMode.OFF || s.selection != null -> vm.clearSelection()
                s.signMode -> vm.stopSigning()
                !s.toolsVisible -> vm.setToolsVisible(true)
            }
        }
    }

    private fun openPicker() {
        try {
            pickDocument.launch(arrayOf("application/pdf"))
        } catch (_: ActivityNotFoundException) {
            snack(getString(R.string.msg_no_app_for_action), true)
        }
    }

    /**
     * Runs [action] now, or as soon as the change that is being saved right now is through.
     *
     * Everything that goes by page numbers is started this way: "this page", "pages 2 to 4".
     * While pages are being deleted, added or brought back by Undo, the numbers on the screen
     * are still the old ones, and an action that took them at their word would hit other pages
     * than the reader meant. Waiting costs a moment and the tap is not lost.
     */
    private fun onceSaved(action: () -> Unit) {
        if (vm.state.value.working) whenSaved = action else action()
    }

    /**
     * Save copy and Share hand on the whole document or some of its pages. With a single page
     * there is nothing to choose.
     */
    private fun askWhichPages(forShare: Boolean) {
        val s = vm.state.value
        if (s.phase != Phase.READY) return
        if (s.pageCount <= 1) {
            handOn(forShare, null)
            return
        }
        pagesDialog?.dismiss()
        pagesDialog = PagesDialog(forShare, s.pageCount, b.pages.currentPage()).also { it.show() }
    }

    private fun handOn(forShare: Boolean, pages: IntRange?) {
        if (forShare) vm.share(pages) else askWhereToSave(adopt = false, pages = pages)
    }

    private fun askWhereToSave(adopt: Boolean, pages: IntRange?) {
        saveAsAdopts = adopt
        copyPages = if (adopt) null else pages
        try {
            createCopy.launch(if (adopt) vm.displayName.ifBlank { "document.pdf" } else vm.suggestedCopyName(pages))
        } catch (_: ActivityNotFoundException) {
            copyPages = null
            snack(getString(R.string.msg_no_app_for_action), true)
        }
    }

    /** "Add a PDF after this page…": this page is the one the title bar names. */
    private fun pickPdfToAdd() {
        val page = b.pages.currentPage()
        if (vm.state.value.phase != Phase.READY || page < 0) return
        addAfterPage = page
        try {
            pickAddition.launch(arrayOf("application/pdf"))
        } catch (_: ActivityNotFoundException) {
            addAfterPage = -1
            snack(getString(R.string.msg_no_app_for_action), true)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Page view callbacks
    // ---------------------------------------------------------------------------------------------

    override fun onTap(pageIndex: Int, x: Float, y: Float) {
        // How near to a box a tap has to be depends on how large the page is on the screen right now.
        val reach = b.pages.tapReach(pageIndex)
        // A tap that comes while the signature before it is still being saved is not lost.
        if (vm.state.value.signMode) onceSaved { vm.onTap(pageIndex, x, y, reach) } else vm.onTap(pageIndex, x, y, reach)
    }

    override fun onDoubleTap(pageIndex: Int, x: Float, y: Float) = vm.onDoubleTap(pageIndex, x, y)

    override fun onViewportChanged(currentPage: Int, zoom: Float) = updateSubtitle()

    private fun updateSubtitle() {
        val s = vm.state.value
        val page = b.pages.currentPage()
        b.toolbar.subtitle = if (s.phase == Phase.READY && page >= 0) {
            getString(R.string.page_indicator, page + 1, s.pageCount)
        } else {
            null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // State -> screen
    // ---------------------------------------------------------------------------------------------

    private fun render(s: UiState) {
        val old = shown
        shown = s
        val ready = s.phase == Phase.READY

        // Document attached to / detached from the page view.
        val uri = if (ready) vm.currentUri else null
        if (uri != attachedDocument) {
            attachedDocument = uri
            b.pages.setSource(if (ready) vm else null)
        } else if (ready && old != null) {
            when {
                // pages were added or removed: everything is laid out afresh
                old.structureVersion != s.structureVersion -> if (s.keepPlace) {
                    b.pages.onDocumentChanged(showPage = -1, keepPictures = s.keepPictures)
                    reveal(s.showPage)
                } else {
                    b.pages.onDocumentChanged(s.showPage)
                }
                old.layoutVersion != s.layoutVersion -> b.pages.onPageSizesChanged()
            }
            if (old.markupVersion != s.markupVersion) b.pages.onMarkupsChanged()
        }
        b.pages.isVisible = ready
        b.home.isVisible = !ready

        // Start screen
        if (!ready) {
            b.homeMessage.text = when {
                s.phase == Phase.FAILED && s.error != 0 -> getString(s.error)
                else -> getString(R.string.home_tagline)
            }
            b.homeMessage.setTextColor(
                MaterialColors.getColor(
                    b.root,
                    if (s.phase == Phase.FAILED) androidx.appcompat.R.attr.colorError
                    else com.google.android.material.R.attr.colorOnSurfaceVariant,
                ),
            )
            b.homeOpen.isEnabled = s.phase != Phase.OPENING
            if (old == null || old.phase != s.phase) showRecents()
        }

        // Title bar
        b.toolbar.title = if (s.title.isNotEmpty()) s.title else getString(R.string.app_name)
        b.toolbar.menu.findItem(R.id.menu_close)?.isVisible = ready
        b.toolbar.menu.findItem(R.id.menu_delete_page)?.isVisible = ready
        b.toolbar.menu.findItem(R.id.menu_add_pdf)?.isVisible = ready
        b.progress.isVisible = s.working || s.textBusy || s.phase == Phase.OPENING
        b.banner.isVisible = ready && s.editsNotInOriginal
        updateSubtitle()

        // Feature 3: tools shown or hidden. Without a document the bars always show.
        val tools = s.toolsVisible || !ready
        val box = if (ready) s.box else null
        b.topBar.isVisible = tools
        // (what is on offer for a box that was tapped shows even while the tools are hidden)
        b.bottomArea.isVisible = ready && (tools || box != null)
        b.showTools.isVisible = !tools
        b.navigationScrim.isVisible = ready

        // Selection: instructions while picking, actions once something is selected.
        // Sign: instructions and its own tools for as long as it is switched on.
        val selecting = s.selectMode != SelectMode.OFF
        val signing = s.signMode
        b.hint.isVisible = selecting || signing
        if (selecting) {
            b.hint.setText(if (s.selectMode == SelectMode.FIRST_POINT) R.string.hint_select_first else R.string.hint_select_second)
        } else if (signing) {
            b.hint.text = getString(R.string.hint_sign, s.signSize + 1, DocumentViewModel.SIGNATURE_SIZES.size)
        }
        b.selectionBar.isVisible = s.selection != null
        b.signBar.isVisible = signing && s.selection == null
        b.toolBar.isVisible = tools && s.selection == null && !signing

        // A box that was tapped: what it looks like, and the one thing to do about it.
        b.boxBar.isVisible = box != null
        if (box != null) {
            b.boxHint.setText(
                when {
                    !box.form -> if (box.marked) R.string.hint_box_marked else R.string.hint_box_empty
                    box.option -> if (box.marked) R.string.hint_form_option_chosen else R.string.hint_form_option
                    else -> if (box.marked) R.string.hint_form_box_ticked else R.string.hint_form_box_empty
                },
            )
            b.boxApply.setText(
                when (box.action) {
                    BoxAction.TICK -> R.string.action_tick
                    BoxAction.CLEAR -> R.string.action_clear_box
                    BoxAction.CHOOSE -> R.string.action_choose
                },
            )
            b.boxApply.setIconResource(if (box.action == BoxAction.CLEAR) R.drawable.ic_close else R.drawable.ic_tick)
            b.pages.setChosenBox(box.pageIndex, box.left, box.top, box.right, box.bottom)
        } else {
            b.pages.setChosenBox(-1, 0f, 0f, 0f, 0f)
        }
        enable(b.boxApply, !s.working)
        markActive(b.toolSelect, selecting)
        b.pages.immediateTaps = selecting || signing
        b.pages.secondTapIgnored = signing
        b.pages.setSelectionAnchor(s.anchorPage, s.anchorQuads)
        val sel = s.selection
        if (sel != null) b.pages.setSelection(sel.pageIndex, sel.quads) else b.pages.setSelection(-1, emptyList())
        // A selection, and the way out of Sign, must stay reachable even if the tools were hidden.
        if (ready && !s.toolsVisible && (selecting || sel != null || signing)) vm.setToolsVisible(true)

        val canUndo = s.canUndo && !s.working
        for (undo in listOf(b.toolUndo, b.signUndo)) enable(undo, canUndo)
        enable(b.signSmaller, s.signSize > 0)
        enable(b.signLarger, s.signSize < DocumentViewModel.SIGNATURE_SIZES.size - 1)
        backCallback.isEnabled = ready && (selecting || sel != null || signing || box != null || !s.toolsVisible)

        b.root.post { updatePageInsets() }

        // What was asked for while a change was being saved (see onceSaved) is done now.
        if (!ready) {
            whenSaved = null
        } else if (!s.working) {
            whenSaved?.let { action ->
                whenSaved = null
                action()
            }
        }
    }

    /** A tool that cannot be used right now is shown faded. */
    private fun enable(button: View, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else DISABLED_ALPHA
    }

    /** Shows a tool as switched on (the Select button while a selection is being made). */
    private fun markActive(button: com.google.android.material.button.MaterialButton, active: Boolean) {
        val container = MaterialColors.getColor(button, com.google.android.material.R.attr.colorSecondaryContainer)
        val onContainer = MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnSecondaryContainer)
        val normal = MaterialColors.getColor(button, com.google.android.material.R.attr.colorOnSurfaceVariant)
        button.backgroundTintList = android.content.res.ColorStateList.valueOf(if (active) container else 0)
        val content = android.content.res.ColorStateList.valueOf(if (active) onContainer else normal)
        button.iconTint = content
        button.setTextColor(content)
        button.isSelected = active
    }

    private fun showRecents() {
        val entries = vm.recents.list()
        b.recentTitle.isVisible = entries.isNotEmpty()
        b.recentList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (entry in entries) {
            val row = inflater.inflate(R.layout.item_recent, b.recentList, false) as TextView
            row.text = entry.name
            row.setOnClickListener { vm.open(entry.uri, persist = false) }
            b.recentList.addView(row)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Events
    // ---------------------------------------------------------------------------------------------

    private fun handle(event: UiEvent) {
        when (event) {
            is UiEvent.Message -> snack(
                if (event.argument != null) getString(event.text, event.argument) else getString(event.text),
                event.long,
                event.undoable,
            )
            is UiEvent.Counted -> snack(
                resources.getQuantityString(event.text, event.quantity, event.quantity, event.argument),
                false,
                event.undoable,
            )
            is UiEvent.CopyToClipboard -> copy(event.text)
            is UiEvent.Share -> share(event.file)
            is UiEvent.PageChanged -> {
                b.pages.invalidatePage(event.pageIndex)
                if (event.reveal) reveal(event.pageIndex)
            }
            UiEvent.AllPagesChanged -> b.pages.invalidateAllPages()
            is UiEvent.RevealPage -> reveal(event.pageIndex)
            is UiEvent.EditParagraph -> {
                editor?.dismiss()
                editor = EditorDialog(event.paragraph).also { it.show() }
            }
            is UiEvent.ParagraphResult -> editor?.onResult(event)
        }
    }

    private fun snack(text: String, long: Boolean, undoable: Boolean = false) {
        val time = when {
            // a warning of several sentences takes longer to read than it would otherwise stay
            text.length > LONG_TEXT -> VERY_LONG_MESSAGE_MS
            long || undoable -> LONG_MESSAGE_MS
            else -> Snackbar.LENGTH_SHORT
        }
        val bar = Snackbar.make(b.root, text, time)
        // Messages are whole sentences, and the last one may be the one that matters: none is
        // cut off after two lines, which is what a message bar does when left to itself.
        bar.setTextMaxLines(MESSAGE_LINES)
        if (undoable) bar.setAction(R.string.action_undo_short) { vm.undo() }
        if (b.bottomArea.isVisible) {
            bar.anchorView = b.bottomArea
            // The bars below a message change while it is showing: switching Select or Sign on
            // brings a strip of instructions up above the tools. The message stays on top of
            // the bars; left where it was put, it would cover the instructions.
            bar.isAnchorViewLayoutListenerEnabled = true
        }
        bar.show()
    }

    /** Brings a page into view if none of it is: something on it has just changed. */
    private fun reveal(pageIndex: Int) {
        if (!b.pages.isPageVisible(pageIndex)) b.pages.scrollToPage(pageIndex)
    }

    // ---------------------------------------------------------------------------------------------
    // Pages
    // ---------------------------------------------------------------------------------------------

    /** "Delete this page": this page is the one the title bar names. */
    private fun confirmDeletePage() {
        val s = vm.state.value
        val page = b.pages.currentPage()
        if (s.phase != Phase.READY || page < 0) return
        if (s.pageCount <= 1) {
            snack(getString(R.string.msg_last_page), true)
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_delete_page_title, (page + 1).toString()))
            .setMessage(getString(R.string.dialog_delete_page_body, (page + 1).toString(), s.pageCount.toString()))
            .setPositiveButton(R.string.action_delete) { _, _ -> vm.deletePage(page) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun copy(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name_short), text))
        // Android 13 and later confirm a copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) snack(getString(R.string.msg_copied), false)
    }

    private fun share(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TITLE, file.name)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.action_share)))
        } catch (_: Exception) {
            snack(getString(R.string.msg_share_failed), true)
        }
    }

    private fun showAbout() {
        val views = DialogAboutBinding.inflate(layoutInflater)
        views.aboutText.text = AboutText.build(this, BuildConfig.VERSION_NAME) { address ->
            // Said in the dialog: a message on the screen behind it would hardly be seen.
            views.aboutLinkError.isVisible = !openWebPage(address)
        }
        // without this a link in a text is only coloured, and a tap on it does nothing
        views.aboutText.movementMethod = LinkMovementMethod.getInstance()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.about_title)
            .setView(views.root)
            .setPositiveButton(R.string.action_ok, null)
            .setNeutralButton(R.string.action_licences) { _, _ -> showLicences() }
            .show()
    }

    /**
     * Hands a web address to whatever the device has for opening web pages. The app itself
     * does not go online, and needs no permission for this.
     *
     * @return false when the device has nothing to open it with
     */
    private fun openWebPage(address: String): Boolean = try {
        startActivity(Intent(Intent.ACTION_VIEW, address.toUri()))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        // an app that claims web addresses and then may not be started is no app for this either
        false
    }

    /** The licence texts of the libraries and fonts the app contains, as their licences require. */
    private fun showLicences() {
        val view = DialogLicencesBinding.inflate(layoutInflater)
        view.licenceText.text = OpenSourceNotices.load(assets)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.licences_title)
            .setView(view.root)
            .setPositiveButton(R.string.action_ok, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------------------------------------
    // Feature 6: the paragraph editor
    // ---------------------------------------------------------------------------------------------

    private inner class EditorDialog(private val paragraph: ParagraphInfo) {
        private val views = DialogEditParagraphBinding.inflate(layoutInflater)
        private val dialog: AlertDialog

        init {
            views.editText.setText(paragraph.text)
            views.editText.setSelection(paragraph.text.length)
            val size = String.format(Locale.getDefault(), "%.1f", paragraph.fontSize).removeSuffix(".0").removeSuffix(",0")
            views.editNote.text = getString(R.string.dialog_edit_note, paragraph.replacementFontName, size)
            dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.dialog_edit_title)
                .setView(views.root)
                .setPositiveButton(R.string.action_save, null) // set below so it does not close the dialog itself
                .setNegativeButton(R.string.action_cancel, null)
                .create()
            dialog.setOnDismissListener { if (editor === this) editor = null }
        }

        fun show() {
            // The point of the dialog is typing, so bring the keyboard up with it.
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save() }
            views.editText.requestFocus()
        }

        private fun save() {
            views.editLayout.error = null
            setBusy(true)
            vm.saveParagraph(paragraph, views.editText.text?.toString().orEmpty())
        }

        /** Called with the outcome of the save: closes on success, shows the problem otherwise. */
        fun onResult(result: UiEvent.ParagraphResult) {
            setBusy(false)
            if (result.error == 0) {
                dialog.dismiss()
                return
            }
            val text = if (result.argument != null) getString(result.error, result.argument) else getString(result.error)
            if (result.error == R.string.msg_unsupported_chars) {
                // The user can fix this one by changing the text.
                views.editLayout.error = text
            } else {
                dialog.dismiss()
                snack(text, true)
            }
        }

        private fun setBusy(busy: Boolean) {
            views.editProgress.visibility = if (busy) View.VISIBLE else View.INVISIBLE
            views.editText.isEnabled = !busy
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = !busy
        }

        fun dismiss() {
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // "Which pages?" before a copy is saved or shared
    // ---------------------------------------------------------------------------------------------

    private inner class PagesDialog(private val forShare: Boolean, private val pageCount: Int, currentPage: Int) {
        private val views = DialogPagesBinding.inflate(layoutInflater)
        private val dialog: AlertDialog

        init {
            views.pagesAll.text = getString(R.string.pages_all, pageCount)
            // "Only these pages" starts out as the page on the screen: the most likely wish,
            // and the quickest to change into any other.
            val here = (currentPage + 1).coerceIn(1, pageCount).toString()
            views.pagesFrom.setText(here)
            views.pagesTo.setText(here)
            // Touching a page number or typing one says which of the two choices is meant.
            for (field in listOf(views.pagesFrom, views.pagesTo)) {
                chooseSomeWhenTouched(field)
                field.doAfterTextChanged {
                    views.pagesSome.isChecked = true
                    views.pagesError.isVisible = false
                }
            }
            views.pagesChoice.setOnCheckedChangeListener { _, _ -> views.pagesError.isVisible = false }
            views.pagesTo.setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE) {
                    confirm()
                    true
                } else {
                    false
                }
            }
            dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(if (forShare) R.string.dialog_pages_title_share else R.string.dialog_pages_title_save)
                .setView(views.root)
                // set below so that a mistake in the page numbers does not close the dialog
                .setPositiveButton(if (forShare) R.string.action_share else R.string.action_save_copy, null)
                .setNegativeButton(R.string.action_cancel, null)
                .create()
            dialog.setOnDismissListener { if (pagesDialog === this) pagesDialog = null }
        }

        /**
         * The touch is only noticed here, not handled: the field goes on to do with it what it
         * always does, clicks included. Activating a field without touching it (a screen
         * reader, a keyboard) arrives as a click and means the same.
         */
        @SuppressLint("ClickableViewAccessibility")
        private fun chooseSomeWhenTouched(field: View) {
            field.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) views.pagesSome.isChecked = true
                false
            }
            field.setOnClickListener { views.pagesSome.isChecked = true }
        }

        fun show() {
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { confirm() }
        }

        private fun confirm() {
            var pages: IntRange? = null
            if (views.pagesSome.isChecked) {
                pages = PageRange.parse(views.pagesFrom.text?.toString().orEmpty(), views.pagesTo.text?.toString().orEmpty(), pageCount)
                if (pages == null) {
                    views.pagesError.text = getString(R.string.pages_invalid, pageCount)
                    views.pagesError.isVisible = true
                    return
                }
                // every page is the whole document
                if (pages.first == 0 && pages.last == pageCount - 1) pages = null
            }
            dialog.dismiss()
            handOn(forShare, pages)
        }

        fun dismiss() {
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // "Your signature"
    // ---------------------------------------------------------------------------------------------

    /** The dialog follows what the view model says it shows; null closes it. */
    private fun showSignature(draft: SignatureDraft?) {
        if (draft == null) {
            signatureDialog?.close()
            return
        }
        val dialog = signatureDialog ?: SignatureDialog().also {
            signatureDialog = it
            it.show()
        }
        dialog.bind(draft)
    }

    private inner class SignatureDialog {
        private val views = DialogSignatureBinding.inflate(layoutInflater)
        private val dialog: AlertDialog
        private var shown: StampImage? = null
        private var bitmap: Bitmap? = null

        /** The switch is being set to what is the case, not flipped by the reader. */
        private var binding = false

        /** The dialog goes because the view model said so, not because the reader gave up. */
        private var closing = false

        init {
            views.signatureChoose.setOnClickListener { choose() }
            views.signatureRemove.setOnClickListener { vm.removeSignature() }
            views.signatureRemovePaper.setOnCheckedChangeListener { _, checked -> if (!binding) vm.setRemovePaper(checked) }
            dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.dialog_signature_title)
                .setView(views.root)
                // set below so that the dialog stays until the signature has been kept
                .setPositiveButton(R.string.action_use_signature, null)
                .setNegativeButton(R.string.action_cancel, null)
                .create()
            dialog.setOnDismissListener {
                if (signatureDialog === this) signatureDialog = null
                views.signaturePreview.setImageDrawable(null)
                bitmap?.recycle()
                bitmap = null
                if (!closing) vm.cancelSignature()
            }
        }

        fun show() {
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { vm.useSignature() }
        }

        /** The system's file screen, for pictures. */
        private fun choose() {
            try {
                pickSignature.launch(arrayOf("image/*"))
            } catch (_: ActivityNotFoundException) {
                // said in the dialog: a message on the screen behind it would hardly be seen
                views.signatureError.setText(R.string.msg_no_app_for_action)
                views.signatureError.isVisible = true
            }
        }

        fun bind(draft: SignatureDraft) {
            val image = draft.image
            if (image !== shown) {
                shown = image
                val old = bitmap
                bitmap = image?.let { Bitmap.createBitmap(it.pixels, it.width, it.height, Bitmap.Config.ARGB_8888) }
                views.signaturePreview.setImageBitmap(bitmap)
                old?.recycle()
            }
            views.signaturePreview.isVisible = image != null
            views.signaturePreview.alpha = if (draft.busy) DISABLED_ALPHA else 1f
            views.signatureNone.isVisible = image == null && !draft.busy
            views.signatureProgress.isVisible = draft.busy
            views.signatureError.isVisible = draft.error != 0
            if (draft.error != 0) views.signatureError.setText(draft.error)
            binding = true
            views.signatureRemovePaper.isVisible = draft.canRemovePaper
            views.signatureRemovePaper.isChecked = draft.removePaper
            views.signatureRemovePaper.isEnabled = !draft.busy
            binding = false
            views.signatureChoose.isEnabled = !draft.busy
            views.signatureRemove.isVisible = draft.kept
            views.signatureRemove.isEnabled = !draft.busy
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = image != null && !draft.busy
        }

        /** Takes the dialog off the screen without telling the view model that the reader gave up. */
        fun close() {
            closing = true
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    private companion object {
        const val KEY_URI = "document_uri"
        const val KEY_SAVE_ADOPTS = "save_as_adopts"
        const val KEY_COPY_PAGES = "copy_pages"
        const val KEY_ADD_AFTER = "add_after_page"

        /** Long messages are a sentence or two; the stock "long" (2.75 s) is too short to read them. */
        const val LONG_MESSAGE_MS = 6000
        const val VERY_LONG_MESSAGE_MS = 10000

        /** Characters from which a message counts as one that takes a while to read. */
        const val LONG_TEXT = 120

        /** Lines a message may take: enough for the longest of them on a narrow phone in large print. */
        const val MESSAGE_LINES = 8

        /** How a tool that cannot be used right now is shown. */
        const val DISABLED_ALPHA = 0.38f
    }
}
