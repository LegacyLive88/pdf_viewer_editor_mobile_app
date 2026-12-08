package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Writes a document, or a range of its pages, as a new file to hand on ("Save copy", "Share").
 *
 * The working file of a session is not fit for that once something has been taken out of the
 * document. Edits are appended to the file, so text that was replaced, a highlight that was
 * removed and a page that was deleted are all still in it, and anyone with the right tool can
 * get them back. The same would be true of the pages a reader chose *not* to pass on.
 *
 * So the file is written from scratch, and only what can be reached from the document as it
 * is now gets written. That alone does not keep removed pages out, because a document refers
 * to its pages from many places besides the page tree. Therefore, when pages are left out:
 *
 * - bookmarks and links to them, the opening action and form fields that were only on them
 *   are dealt with as for "Delete this page" ([PageRemoval]);
 * - names for places on them are taken off the document's list of named places;
 * - what describes the document as a whole and cannot be divided by page is left out: the
 *   structure for screen readers (which holds texts such as picture descriptions) and article
 *   threads when they refer to a removed page, and always the private data of the program
 *   that made the file, because nobody else can tell what is in it;
 * - pictures of removed pages are taken off the lists of the pages that stay. Some programs
 *   give every page the same list, naming all pictures of the document; a page then keeps
 *   only what it draws itself;
 * - and finally the removed pages are emptied, so that a reference nobody thought of leads to
 *   an empty object and not to a page.
 *
 * A page that was deleted earlier and that nothing refers to any more cannot be found, and
 * need not be: it is not written. Only the pictures it left in a shared list have to be
 * looked for without knowing which they are.
 *
 * A **range of pages** is treated as a document of its own: attachments and page templates
 * of the whole document do not go with it either, and it gets an identifier of its own.
 *
 * The file that comes out is an ordinary PDF with a single cross-reference table.
 */
internal object Exporter {

    class Result(
        /** For every page of the written file: which page of the document it is. */
        val pages: List<Int>,
        /** Pages of the written file whose list of pictures was shortened. */
        val slimmed: Set<Int>,
    )

    private val SPIDER_INFO = COSName.getPDFName("SpiderInfo")
    private val AF = COSName.getPDFName("AF")
    private val TEMPLATES = COSName.getPDFName("Templates")
    private val FORM = COSName.getPDFName("Form")
    private val TYPE3 = COSName.getPDFName("Type3")

    /** Describe all pages at once and cannot be cut down to some of them. */
    private val WHOLE_DOCUMENT = listOf(COSName.STRUCT_TREE_ROOT, COSName.MARK_INFO, COSName.THREADS)

    /** Data that only the program that made the file understands. */
    private val PRIVATE_DATA = listOf(COSName.PIECE_INFO, SPIDER_INFO)
    private const val MAX_DEPTH = 32

    private fun identitySet(): MutableSet<COSDictionary> = Collections.newSetFromMap(IdentityHashMap())

    private fun resolve(value: COSBase?): COSBase? = if (value is COSObject) value.`object` else value

    /**
     * @param doc the document, freshly loaded for this purpose; it is taken apart here and
     *   must be closed, not used, afterwards
     * @param range the pages to write, or null for all of them
     * @param sweep true when pages have been deleted from the document and may still be in
     *   its file
     */
    @Throws(IOException::class)
    fun write(doc: PDDocument, target: File, range: IntRange?, sweep: Boolean): Result {
        val catalog = doc.documentCatalog.cosObject
        val all = doc.pages.map { it.cosObject }
        val indices = range?.toList() ?: all.indices.toList()
        val kept = indices.map { all[it] }
        val keptSet = identitySet().apply { addAll(kept) }
        val removed = identitySet()
        for (page in all) {
            if (page in keptSet) continue
            PageTree.remove(page)
            removed.add(page)
        }
        // pages are left out now, or were deleted before and may have left something behind
        val pagesGone = range != null || sweep
        if (pagesGone) removed.addAll(strayPages(doc, keptSet, templatesToo = range != null))

        var slimmed = emptySet<Int>()
        if (removed.isNotEmpty()) {
            PageRemoval.detach(doc, removed)
            pruneNamedPlaces(catalog, removed)
            for (key in WHOLE_DOCUMENT) catalog.removeItem(key)
            for (page in kept) {
                page.removeItem(COSName.STRUCT_PARENTS)
                page.removeItem(COSName.B)
                val annotations = page.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: continue
                for (i in 0 until annotations.size()) (annotations.getObject(i) as? COSDictionary)?.removeItem(COSName.STRUCT_PARENT)
            }
            if (range != null) {
                catalog.removeItem(AF)
                catalog.removeItem(COSName.COLLECTION)
                (catalog.getDictionaryObject(COSName.NAMES) as? COSDictionary)?.let { names ->
                    names.removeItem(COSName.EMBEDDED_FILES)
                    names.removeItem(TEMPLATES)
                    names.removeItem(COSName.PAGES)
                }
                // page labels: first for the pages cut off the front, then for those cut off the end
                if (range.first > 0) PageTree.shiftPageLabels(doc, 0, -range.first)
                if (range.last < all.size - 1) PageTree.shiftPageLabels(doc, kept.size, range.last - (all.size - 1))
            }
        }
        if (pagesGone) {
            for (key in PRIVATE_DATA) catalog.removeItem(key)
            // After an earlier deletion not every page that is gone can still be found, so it
            // is not known which pictures were theirs.
            slimmed = ownResources(kept, if (sweep) null else removed)
        }
        for (page in removed) page.clear()

        freshTrailer(doc, newDocument = range != null)
        BufferedOutputStream(FileOutputStream(target), 1 shl 16).use { doc.save(it) }
        return Result(indices, slimmed)
    }

    /**
     * Page objects that can still be reached although they are not in the page tree: the pages
     * just taken out, and pages deleted earlier that something still refers to.
     */
    private fun strayPages(doc: PDDocument, kept: Set<COSDictionary>, templatesToo: Boolean): Set<COSDictionary> {
        val seen: MutableSet<COSBase> = Collections.newSetFromMap(IdentityHashMap())
        val found = identitySet()
        val open = ArrayDeque<COSBase>()
        fun visit(value: COSBase?) {
            val actual = resolve(value)
            if ((actual is COSDictionary || actual is COSArray) && seen.add(actual)) open.addLast(actual)
        }
        val catalog = doc.documentCatalog.cosObject
        if (!templatesToo) {
            // Pages kept as templates for new pages are outside the page tree on purpose.
            (catalog.getDictionaryObject(COSName.NAMES) as? COSDictionary)?.let { names ->
                for (key in listOf(TEMPLATES, COSName.PAGES)) (names.getDictionaryObject(key) as? COSDictionary)?.let { seen.add(it) }
            }
        }
        visit(catalog)
        visit(doc.document.trailer.getItem(COSName.INFO))
        while (true) {
            when (val node = open.removeLastOrNull() ?: break) {
                is COSDictionary -> {
                    if (node.getCOSName(COSName.TYPE) == COSName.PAGE && node !in kept) found.add(node)
                    for (value in node.values) visit(value)
                }
                is COSArray -> for (i in 0 until node.size()) visit(node.get(i))
                else -> Unit
            }
        }
        return found
    }

    // --- named places -----------------------------------------------------------------------------

    private fun pruneNamedPlaces(catalog: COSDictionary, removed: Set<COSDictionary>) {
        fun leadsToRemovedPage(value: COSBase?): Boolean {
            var place = resolve(value)
            if (place is COSDictionary) place = place.getDictionaryObject(COSName.D)
            val array = place as? COSArray ?: return false
            return array.size() > 0 && (array.getObject(0) as? COSDictionary)?.let { it in removed } == true
        }
        // the old way of listing them: a dictionary in the catalog
        (catalog.getDictionaryObject(COSName.DESTS) as? COSDictionary)?.let { places ->
            for (name in places.keySet().toList()) if (leadsToRemovedPage(places.getItem(name))) places.removeItem(name)
        }
        // the usual way: a sorted tree of names
        val names = catalog.getDictionaryObject(COSName.NAMES) as? COSDictionary ?: return
        val tree = names.getDictionaryObject(COSName.DESTS) as? COSDictionary ?: return
        val entries = ArrayList<Pair<COSBase, COSBase>>()
        // A tree that cannot be read is left alone; the pages it may lead to are emptied anyway.
        if (!readNameTree(tree, entries, identitySet(), 0)) return
        val staying = entries.filter { !leadsToRemovedPage(it.second) }
        if (staying.size == entries.size) return
        val list = COSArray()
        for ((name, place) in staying) {
            list.add(name)
            list.add(place)
        }
        names.setItem(COSName.DESTS, COSDictionary().apply { setItem(COSName.NAMES, list) })
    }

    /** Reads the names and what they stand for, in order. Returns false for a damaged tree. */
    private fun readNameTree(
        node: COSDictionary,
        into: MutableList<Pair<COSBase, COSBase>>,
        seen: MutableSet<COSDictionary>,
        depth: Int,
    ): Boolean {
        if (depth > MAX_DEPTH || !seen.add(node)) return false
        val kids = node.getDictionaryObject(COSName.KIDS) as? COSArray
        if (kids != null) {
            for (i in 0 until kids.size()) {
                val kid = kids.getObject(i) as? COSDictionary ?: return false
                if (!readNameTree(kid, into, seen, depth + 1)) return false
            }
            return true
        }
        val names = node.getDictionaryObject(COSName.NAMES) as? COSArray ?: return true
        if (names.size() % 2 != 0) return false
        for (i in 0 until names.size() step 2) {
            into.add((names.getObject(i) as? COSString ?: return false) to (names.get(i + 1) ?: return false))
        }
        return true
    }

    // --- pictures kept in a shared pool -------------------------------------------------------------

    /**
     * Makes sure that the pages that stay do not carry the pictures of the pages that go.
     *
     * A page names the pictures (and other drawings stored like pictures) it may draw in a
     * list. Some programs give every page the same list, with all pictures of the document,
     * often by hanging one list on the page tree for all pages to inherit. Written as it is,
     * such a list would take every picture of the document along with any single page.
     *
     * So every page that stays gets its resources written into the page itself, no node of the
     * page tree keeps any, and a picture that a removed page lists as well is taken off the
     * list of a page that does not draw it. Nothing is taken off a list when it is not certain
     * what the page draws.
     *
     * @param removed the pages that are left out, or null when they are not all known; every
     *   picture a page lists but does not draw is taken to be theirs then
     * @return positions in [kept] of the pages whose list was shortened
     */
    private fun ownResources(kept: List<COSDictionary>, removed: Set<COSDictionary>?): Set<Int> {
        val theirs: MutableSet<COSBase>? = if (removed == null) null else Collections.newSetFromMap(IdentityHashMap())
        if (removed != null && theirs != null) {
            for (page in removed) {
                val resources = resolve(PageTree.attribute(page, COSName.RESOURCES)) as? COSDictionary ?: continue
                val pictures = resources.getDictionaryObject(COSName.XOBJECT) as? COSDictionary ?: continue
                for (value in pictures.values) resolve(value)?.let { theirs.add(it) }
            }
        }
        val slimmed = HashSet<Int>()
        // a list that several pages inherited is written once and referred to by each of them
        val shared = IdentityHashMap<COSDictionary, COSObject>()
        for ((position, page) in kept.withIndex()) {
            val item = PageTree.attribute(page, COSName.RESOURCES)
            val resources = resolve(item) as? COSDictionary ?: continue
            val pictures = resources.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            val inQuestion = pictures?.entrySet()?.filter { theirs == null || resolve(it.value) in theirs }?.map { it.key }.orEmpty()
            val used = if (inQuestion.isEmpty()) null else try {
                usedPictures(page, resources, pictures!!)
            } catch (_: Exception) {
                null
            }
            val unused = if (used == null) emptyList() else inQuestion.filter { it !in used }
            if (unused.isNotEmpty()) {
                val own = COSDictionary(pictures!!)
                for (name in unused) own.removeItem(name)
                page.setItem(COSName.RESOURCES, COSDictionary(resources).apply { setItem(COSName.XOBJECT, own) })
                slimmed.add(position)
            } else if (!page.containsKey(COSName.RESOURCES)) {
                page.setItem(COSName.RESOURCES, if (item is COSObject) item else shared.getOrPut(resources) { COSObject(resources) })
            }
        }
        for (page in kept) for (node in PageTree.ancestorsOf(page)) node.removeItem(COSName.RESOURCES)
        return slimmed
    }

    /**
     * The names of the pictures a page draws from its own list, or null when that cannot be
     * told for certain.
     */
    private fun usedPictures(page: COSDictionary, resources: COSDictionary, pictures: COSDictionary): Set<COSName>? {
        // Patterns, hand-made fonts, soft masks and the looks of annotations normally bring
        // their own lists. One that does not draws from the page's list, and is not looked
        // into here.
        if (anyWithoutOwnResources(resources.getDictionaryObject(COSName.PATTERN)) { it is COSStream }) return null
        if (anyWithoutOwnResources(resources.getDictionaryObject(COSName.FONT)) { it.getCOSName(COSName.SUBTYPE) == TYPE3 }) return null
        (resources.getDictionaryObject(COSName.EXT_G_STATE) as? COSDictionary)?.let { states ->
            for (value in states.values) {
                val mask = (resolve(value) as? COSDictionary)?.getDictionaryObject(COSName.SMASK) as? COSDictionary ?: continue
                val group = mask.getDictionaryObject(COSName.G) as? COSStream ?: continue
                if (!group.containsKey(COSName.RESOURCES)) return null
            }
        }
        val annotations = page.getDictionaryObject(COSName.ANNOTS) as? COSArray
        if (annotations != null) {
            for (i in 0 until annotations.size()) {
                val looks = (annotations.getObject(i) as? COSDictionary)?.getDictionaryObject(COSName.AP) as? COSDictionary ?: continue
                for (look in looks.values) {
                    when (val actual = resolve(look)) {
                        is COSStream -> if (!actual.containsKey(COSName.RESOURCES)) return null
                        is COSDictionary -> if (anyWithoutOwnResources(actual) { it is COSStream }) return null
                        else -> Unit
                    }
                }
            }
        }

        val used = HashSet<COSName>()
        val scanned = identitySet()
        val waiting = ArrayDeque<List<Any>>()
        waiting.addLast(tokensOf(PDFStreamParser(PDPage(page))))
        while (true) {
            val tokens = waiting.removeLastOrNull() ?: break
            for ((i, token) in tokens.withIndex()) {
                if (token !is Operator || token.name != "Do") continue
                val name = tokens.getOrNull(i - 1) as? COSName ?: return null
                if (!used.add(name)) continue
                // a drawing without a list of its own draws from the page's list as well
                val drawing = pictures.getDictionaryObject(name) as? COSStream ?: continue
                if (drawing.getCOSName(COSName.SUBTYPE) != FORM || drawing.containsKey(COSName.RESOURCES)) continue
                if (!scanned.add(drawing)) continue
                waiting.addLast(tokensOf(PDFStreamParser(drawing)))
            }
        }
        return used
    }

    private fun tokensOf(parser: PDFStreamParser): List<Any> {
        parser.parse()
        return parser.tokens
    }

    private inline fun anyWithoutOwnResources(entries: COSBase?, concerns: (COSDictionary) -> Boolean): Boolean {
        val dictionary = entries as? COSDictionary ?: return false
        for (value in dictionary.values) {
            val entry = resolve(value) as? COSDictionary ?: continue
            if (concerns(entry) && !entry.containsKey(COSName.RESOURCES)) return true
        }
        return false
    }

    // --- the file's own bookkeeping -----------------------------------------------------------------

    /**
     * The file's table of contents is written anew, so everything in the old one that
     * described the old file has to go, including the note this app leaves when it appends an
     * edit ([IncrementWriter.HISTORY]). Only what a file needs is kept: where the document
     * starts, its description, and its identifier.
     */
    private fun freshTrailer(doc: PDDocument, newDocument: Boolean) {
        val cos = doc.document
        val old = cos.trailer
        val trailer = COSDictionary()
        old.getItem(COSName.ROOT)?.let { trailer.setItem(COSName.ROOT, it) }
        old.getItem(COSName.INFO)?.let { trailer.setItem(COSName.INFO, it) }
        // The identifier has two halves: the first says which document this once was, the
        // second changes whenever it is written. A range of pages is a document of its own.
        val fresh = COSString(ByteArray(16).also { SecureRandom().nextBytes(it) })
        val oldId = old.getDictionaryObject(COSName.ID) as? COSArray
        val first = if (newDocument || oldId == null || oldId.size() == 0) null else oldId.getObject(0) as? COSString
        trailer.setItem(COSName.ID, COSArray().apply {
            add(first ?: fresh)
            add(fresh)
        })
        cos.trailer = trailer
        cos.setIsXRefStream(false)
    }
}
