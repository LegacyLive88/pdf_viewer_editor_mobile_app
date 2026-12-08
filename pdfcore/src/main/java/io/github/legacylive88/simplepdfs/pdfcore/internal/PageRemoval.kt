package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDNamedDestination
import java.util.Collections
import java.util.IdentityHashMap

/**
 * What has to change outside the page tree when pages leave a document.
 *
 * A PDF refers to its pages from several places. Left alone, those references would point at
 * pages that no longer exist, and viewers disagree about what that means: a bookmark to a
 * deleted page does nothing in one viewer and jumps to the first page in another. So:
 *
 * - **Bookmarks** that led to a removed page are taken out of the outline. One that still has
 *   sub-entries is kept as a heading that leads nowhere, until its last sub-entry goes.
 * - **Links** on the remaining pages that led to a removed page stop doing anything.
 * - The document's **opening action**, if it was "show that page", is dropped.
 * - **Form fields** that were only shown on removed pages are taken out of the form, so what
 *   was typed into them does not stay behind in a field nobody can see.
 * - A form's **second description of itself** (XFA) is dropped. Some forms carry one: a
 *   complete description of all their pages in another format, which certain viewers show
 *   instead of the pages. It would show the removed pages as if nothing had happened.
 *
 * Everything here is best effort on top of a page removal that is already complete: a damaged
 * outline or form is left as it is rather than made worse. All methods return the dictionaries
 * they changed, because an incremental save only writes what it is told has changed.
 */
internal object PageRemoval {

    private val LINK = COSName.getPDFName("Link")
    private val GOTO = COSName.getPDFName("GoTo")
    private const val MAX_OUTLINE_ENTRIES = 100_000
    private const val MAX_FIELD_DEPTH = 32

    private fun identitySet(): MutableSet<COSDictionary> = Collections.newSetFromMap(IdentityHashMap())

    /**
     * @param removed the pages, already taken out of the page tree
     * @return the dictionaries that were changed
     */
    fun detach(doc: PDDocument, removed: Collection<COSDictionary>): Set<COSDictionary> {
        val gone = identitySet().apply { addAll(removed) }
        val changed = identitySet()
        if (gone.isEmpty()) return changed
        val resolver = Resolver(doc, gone)
        val catalog = doc.documentCatalog.cosObject
        try {
            pruneOutline(catalog, resolver, changed)
        } catch (_: Exception) {
        }
        try {
            silenceLinks(doc, resolver, changed)
        } catch (_: Exception) {
        }
        try {
            val action = catalog.getDictionaryObject(COSName.OPEN_ACTION)
            val leads = when (action) {
                is COSDictionary -> resolver.actionLeadsToRemovedPage(action)
                else -> resolver.leadsToRemovedPage(action)
            }
            if (leads) {
                catalog.removeItem(COSName.OPEN_ACTION)
                changed.add(catalog)
            }
        } catch (_: Exception) {
        }
        try {
            pruneFields(catalog, gone, changed)
        } catch (_: Exception) {
        }
        try {
            val form = catalog.getDictionaryObject(COSName.ACRO_FORM) as? COSDictionary
            if (form != null && form.containsKey(COSName.XFA)) {
                form.removeItem(COSName.XFA)
                // the form is either an object of its own or written into the catalog
                changed.add(if (catalog.getItem(COSName.ACRO_FORM) is COSObject) form else catalog)
            }
        } catch (_: Exception) {
        }
        return changed
    }

    /** Answers "does this destination lead to one of the removed pages?". */
    private class Resolver(private val doc: PDDocument, private val gone: Set<COSDictionary>) {
        private val named = HashMap<String, Boolean>()

        /** [destination] is the value of a `/Dest` entry or of the `/D` entry of a go-to action. */
        fun leadsToRemovedPage(destination: COSBase?): Boolean {
            var target: COSBase? = if (destination is COSObject) destination.`object` else destination
            if (target is COSString || target is COSName) {
                // a destination given by name is looked up in the document's list of names
                val name = if (target is COSString) target.string else (target as COSName).name
                return named.getOrPut(name) {
                    val found = try {
                        doc.documentCatalog.findNamedDestinationPage(PDNamedDestination(name))?.cosObject
                    } catch (_: Exception) {
                        null
                    }
                    pageOf(found) in gone
                }
            }
            if (target is COSDictionary) target = target.getDictionaryObject(COSName.D)
            return pageOf(target) in gone
        }

        private fun pageOf(destination: COSBase?): COSDictionary? {
            val array = destination as? COSArray ?: return null
            return if (array.size() == 0) null else array.getObject(0) as? COSDictionary
        }

        fun actionLeadsToRemovedPage(action: COSDictionary): Boolean =
            action.getCOSName(COSName.S) == GOTO && leadsToRemovedPage(action.getDictionaryObject(COSName.D))

        /** [holder] is a bookmark or a link: it has a `/Dest`, or an action `/A`. */
        fun pointsAtRemovedPage(holder: COSDictionary): Boolean {
            if (holder.containsKey(COSName.DEST)) return leadsToRemovedPage(holder.getDictionaryObject(COSName.DEST))
            val action = holder.getDictionaryObject(COSName.A) as? COSDictionary ?: return false
            return actionLeadsToRemovedPage(action)
        }
    }

    // --- bookmarks --------------------------------------------------------------------------------

    private class Entry(val reference: COSBase, val dict: COSDictionary, val parent: Entry?) {
        val children = ArrayList<Entry>()
        /** A positive `/Count` means the entry is shown with its sub-entries unfolded. */
        val open = parent == null || dict.getInt(COSName.COUNT, 0) > 0
        var dead = false
        var keep = true
        var touched = false
        var visible = 0
    }

    /**
     * Reads the outline into a tree, parents before children. Returns null when it is not a
     * well-formed tree of separate objects; such an outline is not touched.
     */
    private fun readOutline(root: COSDictionary, rootReference: COSBase): List<Entry>? {
        val seen = identitySet()
        val all = ArrayList<Entry>()
        all.add(Entry(rootReference, root, null))
        var next = 0
        while (next < all.size) {
            val parent = all[next++]
            var reference = parent.dict.getItem(COSName.FIRST)
            while (reference != null) {
                if (reference !is COSObject) return null
                val dict = reference.`object` as? COSDictionary ?: break // a reference to nothing ends the list
                if (!seen.add(dict) || all.size >= MAX_OUTLINE_ENTRIES) return null
                val entry = Entry(reference, dict, parent)
                parent.children.add(entry)
                all.add(entry)
                reference = dict.getItem(COSName.NEXT)
            }
        }
        return all
    }

    private fun pruneOutline(catalog: COSDictionary, resolver: Resolver, changed: MutableSet<COSDictionary>) {
        val rootReference = catalog.getItem(COSName.OUTLINES) ?: return
        val root = catalog.getDictionaryObject(COSName.OUTLINES) as? COSDictionary ?: return
        val all = readOutline(root, rootReference) ?: return

        // Decide, children before parents. Nothing is changed until everything is decided.
        var anything = false
        for (entry in all.asReversed()) {
            if (entry.parent == null) continue
            entry.dead = resolver.pointsAtRemovedPage(entry.dict)
            val stillHasEntries = entry.children.any { it.keep }
            val leadsNowhere = !entry.dict.containsKey(COSName.DEST) && !entry.dict.containsKey(COSName.A)
            entry.keep = when {
                entry.dead -> stillHasEntries
                // a mere heading is only worth keeping while there is something under it
                leadsNowhere && entry.children.isNotEmpty() -> stillHasEntries
                else -> true
            }
            if (entry.dead || !entry.keep) anything = true
            if (!entry.keep) entry.parent.touched = true
        }
        if (!anything) return
        for (entry in all.asReversed()) {
            if (entry.touched && entry.parent != null) entry.parent.touched = true
        }

        fun set(dict: COSDictionary, key: COSName, to: Entry?) {
            if (dict.getDictionaryObject(key) === to?.dict) return
            if (to == null) dict.removeItem(key) else dict.setItem(key, to.reference)
            changed.add(dict)
        }
        for (entry in all) {
            if (!entry.keep) continue
            if (entry.dead) {
                // still the heading of entries that lead somewhere, but it leads nowhere itself
                entry.dict.removeItem(COSName.DEST)
                entry.dict.removeItem(COSName.A)
                changed.add(entry.dict)
            }
            val kept = entry.children.filter { it.keep }
            if (kept.size == entry.children.size) continue
            set(entry.dict, COSName.FIRST, kept.firstOrNull())
            set(entry.dict, COSName.LAST, kept.lastOrNull())
            for ((i, child) in kept.withIndex()) {
                set(child.dict, COSName.PREV, kept.getOrNull(i - 1))
                set(child.dict, COSName.NEXT, kept.getOrNull(i + 1))
            }
        }
        // `/Count`: how many entries are visible below this one when it is unfolded; negative
        // when it is folded. Only recalculated where entries were taken out below.
        for (entry in all.asReversed()) {
            if (!entry.keep) continue
            entry.visible = entry.children.sumOf { if (!it.keep) 0 else 1 + (if (it.open) it.visible else 0) }
            if (!entry.touched) continue
            val count = if (entry.open) entry.visible else -entry.visible
            if (count == 0) entry.dict.removeItem(COSName.COUNT) else entry.dict.setInt(COSName.COUNT, count)
            changed.add(entry.dict)
        }
    }

    // --- links ------------------------------------------------------------------------------------

    private fun silenceLinks(doc: PDDocument, resolver: Resolver, changed: MutableSet<COSDictionary>) {
        for (page in doc.pages) {
            val pageDict = page.cosObject
            val annotations = pageDict.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: continue
            var changedInPlace = false
            for (i in 0 until annotations.size()) {
                val annotation = annotations.getObject(i) as? COSDictionary ?: continue
                if (annotation.getCOSName(COSName.SUBTYPE) != LINK) continue
                if (!resolver.pointsAtRemovedPage(annotation)) continue
                annotation.removeItem(COSName.DEST)
                annotation.removeItem(COSName.A)
                // An annotation written into the list itself is saved with whatever holds the list.
                if (annotations.get(i) is COSObject) changed.add(annotation) else changedInPlace = true
            }
            if (changedInPlace) {
                if (pageDict.getItem(COSName.ANNOTS) is COSObject) {
                    // the list is an object of its own; only dictionaries can be handed to the writer
                    val copy = COSArray()
                    for (i in 0 until annotations.size()) copy.add(annotations.get(i))
                    pageDict.setItem(COSName.ANNOTS, copy)
                }
                changed.add(pageDict)
            }
        }
    }

    // --- form fields ------------------------------------------------------------------------------

    private fun pruneFields(catalog: COSDictionary, gone: Set<COSDictionary>, changed: MutableSet<COSDictionary>) {
        val form = catalog.getDictionaryObject(COSName.ACRO_FORM) as? COSDictionary ?: return
        // what a field shows on a page is a "widget", an entry in that page's annotation list
        val goneWidgets = identitySet()
        for (page in gone) {
            val annotations = page.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: continue
            for (i in 0 until annotations.size()) (annotations.getObject(i) as? COSDictionary)?.let { goneWidgets.add(it) }
        }
        if (goneWidgets.isEmpty()) return

        val visiting = identitySet()

        /** True when everything this field shows was on removed pages. */
        fun removable(field: COSDictionary, depth: Int): Boolean {
            val kids = field.getDictionaryObject(COSName.KIDS) as? COSArray
            if (kids == null || kids.size() == 0) return field in goneWidgets // field and widget in one
            if (depth > MAX_FIELD_DEPTH || !visiting.add(field)) return false
            try {
                for (i in 0 until kids.size()) {
                    val kid = kids.getObject(i) as? COSDictionary ?: return false
                    // a kid with a name is a field of its own, one without is a widget of this field
                    val kidGone = if (kid.containsKey(COSName.T)) removable(kid, depth + 1) else kid in goneWidgets
                    if (!kidGone) return false
                }
                return true
            } finally {
                visiting.remove(field)
            }
        }

        val removedFields = identitySet()

        /** Takes removable fields out of the list `holder[key]`; returns true if the list changed. */
        fun prune(holder: COSDictionary, key: COSName, depth: Int): Boolean {
            val list = holder.getDictionaryObject(key) as? COSArray ?: return false
            val kept = COSArray()
            for (i in 0 until list.size()) {
                val field = list.getObject(i) as? COSDictionary
                val isField = field != null && (key == COSName.FIELDS || field.containsKey(COSName.T))
                if (isField && removable(field!!, depth)) {
                    removedFields.add(field)
                    continue
                }
                kept.add(list.get(i))
                if (isField && depth < MAX_FIELD_DEPTH && prune(field!!, COSName.KIDS, depth + 1)) changed.add(field)
            }
            if (kept.size() == list.size()) return false
            holder.setItem(key, kept)
            return true
        }

        var formChanged = prune(form, COSName.FIELDS, 0)
        // the order in which fields are recalculated must not keep a removed field alive
        val order = form.getDictionaryObject(COSName.CO) as? COSArray
        if (order != null && removedFields.isNotEmpty()) {
            val kept = COSArray()
            for (i in 0 until order.size()) {
                val field = order.getObject(i) as? COSDictionary
                if (field == null || field !in removedFields) kept.add(order.get(i))
            }
            if (kept.size() != order.size()) {
                if (kept.size() == 0) form.removeItem(COSName.CO) else form.setItem(COSName.CO, kept)
                formChanged = true
            }
        }
        // the form is either an object of its own or written into the catalog
        if (formChanged) changed.add(if (catalog.getItem(COSName.ACRO_FORM) is COSObject) form else catalog)
    }
}
