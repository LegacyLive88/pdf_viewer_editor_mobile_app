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
 * Brings the pages of another document into a document ("add a PDF").
 *
 * [GraphCopy] copies the pages themselves. A few things that pages rely on live outside them,
 * in the document as a whole, and are looked after here:
 *
 * - **Links by name.** A link can say "go to the place called *chapter2*", and the list of
 *   such names belongs to the document. Those links are turned into ordinary "go to this
 *   page" links before copying. A link to a place that is not on one of the copied pages
 *   stops doing anything.
 * - **Form fields.** A viewer only treats a field as part of the form when the document's
 *   list of fields names it. The fields shown on the copied pages are added to the receiving
 *   document's list, and renamed when a field of that name is already there, because two
 *   fields with one name are one field with one value.
 * - **Layers.** Content can belong to a layer, and whether a layer is shown is recorded in
 *   the document. The layers the copied pages use are added to the receiving document's list
 *   in the state they are in, so that what was hidden stays hidden.
 *
 * Not brought along, because they describe the other document as a whole: its bookmarks, its
 * structure for screen readers, its attachments and its scripts.
 */
internal object PageImport {

    class Result(
        /** The copied pages, in order, not yet part of the page tree. */
        val pages: List<COSDictionary>,
        /** Objects of the receiving document that were changed and have to be saved. */
        val changed: Set<COSDictionary>,
    )

    private val GOTO = COSName.getPDFName("GoTo")
    private val EVENT = COSName.getPDFName("Event")
    private val CATEGORY = COSName.getPDFName("Category")
    private const val MAX_DEPTH = 32

    private fun identitySet(): MutableSet<COSDictionary> = Collections.newSetFromMap(IdentityHashMap())

    /**
     * Copies every page of [source] into [target]. [source] is changed in memory in the
     * process and must not be saved or used for anything else afterwards.
     */
    fun copyPages(target: PDDocument, source: PDDocument): Result {
        val originals = source.pages.map { it.cosObject }
        val listed = identitySet().apply { addAll(originals) }
        resolveLinks(source, listed)

        val copier = GraphCopy(target.document, listed)
        val used = identitySet()
        val pages = originals.map { original ->
            val copy = copier.page(original)
            // a page that the source lists twice becomes two pages
            if (used.add(copy)) copy else COSDictionary(copy)
        }
        val changed = identitySet()
        mergeForm(target, source, originals, copier, changed)
        mergeLayers(target, source, copier, changed)
        return Result(pages, changed)
    }

    // --- links ------------------------------------------------------------------------------------

    private fun resolveLinks(source: PDDocument, pages: Set<COSDictionary>) {
        val catalog = source.documentCatalog

        /** The destination as "this page, shown like this", or null if it does not lead to a copied page. */
        fun explicit(destination: COSBase?): COSArray? {
            var target: COSBase? = if (destination is COSObject) destination.`object` else destination
            if (target is COSString || target is COSName) {
                val name = if (target is COSString) target.string else (target as COSName).name
                target = try {
                    catalog.findNamedDestinationPage(PDNamedDestination(name))?.cosObject
                } catch (_: Exception) {
                    null
                }
            }
            if (target is COSDictionary) target = target.getDictionaryObject(COSName.D)
            val array = target as? COSArray ?: return null
            val page = (if (array.size() > 0) array.getObject(0) else null) as? COSDictionary ?: return null
            return if (page in pages) array else null
        }

        for (page in pages) {
            val annotations = page.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: continue
            for (i in 0 until annotations.size()) {
                val annotation = annotations.getObject(i) as? COSDictionary ?: continue
                if (annotation.containsKey(COSName.DEST)) {
                    val to = explicit(annotation.getDictionaryObject(COSName.DEST))
                    if (to == null) annotation.removeItem(COSName.DEST) else annotation.setItem(COSName.DEST, to)
                }
                val action = annotation.getDictionaryObject(COSName.A) as? COSDictionary ?: continue
                if (action.getCOSName(COSName.S) != GOTO) continue
                val to = explicit(action.getDictionaryObject(COSName.D))
                if (to == null) annotation.removeItem(COSName.A) else action.setItem(COSName.D, to)
            }
        }
    }

    // --- form fields ------------------------------------------------------------------------------

    private fun mergeForm(
        target: PDDocument,
        source: PDDocument,
        originals: List<COSDictionary>,
        copier: GraphCopy,
        changed: MutableSet<COSDictionary>,
    ) {
        val theirs = source.documentCatalog.cosObject.getDictionaryObject(COSName.ACRO_FORM) as? COSDictionary ?: return
        val theirFields = identitySet()
        (theirs.getDictionaryObject(COSName.FIELDS) as? COSArray)?.let { list ->
            for (i in 0 until list.size()) (list.getObject(i) as? COSDictionary)?.let { theirFields.add(it) }
        }
        if (theirFields.isEmpty()) return

        // The fields that show something on the copied pages, in the order of the pages. What a
        // field shows on a page is a "widget" in that page's list of annotations; the field
        // itself is the top of the chain of parents above it.
        val seen = identitySet()
        val fields = ArrayList<COSDictionary>()
        for (page in originals) {
            val annotations = page.getDictionaryObject(COSName.ANNOTS) as? COSArray ?: continue
            for (i in 0 until annotations.size()) {
                val widget = annotations.getObject(i) as? COSDictionary ?: continue
                if (widget.getCOSName(COSName.SUBTYPE) != COSName.WIDGET) continue
                var field: COSDictionary = widget
                for (step in 0 until MAX_DEPTH) field = field.getDictionaryObject(COSName.PARENT) as? COSDictionary ?: break
                if (field !in theirFields || !seen.add(field)) continue
                copier.copyOf(field)?.let {
                    it.isDirect = false
                    fields.add(it)
                }
            }
        }
        if (fields.isEmpty()) return

        val catalog = target.documentCatalog.cosObject
        val ours = catalog.getDictionaryObject(COSName.ACRO_FORM) as? COSDictionary
        if (ours == null) {
            val form = COSDictionary()
            form.setItem(COSName.FIELDS, COSArray().also { list -> fields.forEach { list.add(it) } })
            // how the fields are drawn when a viewer draws them itself
            for (key in listOf(COSName.DA, COSName.DR, COSName.Q, COSName.NEED_APPEARANCES)) {
                copier.copy(theirs.getItem(key))?.let { form.setItem(key, it) }
            }
            catalog.setItem(COSName.ACRO_FORM, form)
            changed.add(catalog)
            return
        }

        val names = HashSet<String>()
        val all = COSArray()
        (ours.getDictionaryObject(COSName.FIELDS) as? COSArray)?.let { list ->
            for (i in 0 until list.size()) {
                all.add(list.get(i))
                (list.getObject(i) as? COSDictionary)?.getString(COSName.T)?.let { names.add(it) }
            }
        }
        for (field in fields) {
            val name = field.getString(COSName.T)
            if (name != null && !names.add(name)) {
                var n = 2
                while (!names.add("$name ($n)")) n++
                field.setString(COSName.T, "$name ($n)")
            }
            all.add(field)
        }
        ours.setItem(COSName.FIELDS, all)
        mergeDefaultResources(ours, theirs, copier)
        // the form is either an object of its own or written into the catalog
        changed.add(if (catalog.getItem(COSName.ACRO_FORM) is COSObject) ours else catalog)
    }

    /**
     * Fields name the font they are drawn in ("/Helv"), and the form says which font that is.
     * Names the receiving form does not know are added to it; names it knows keep their meaning.
     */
    private fun mergeDefaultResources(ours: COSDictionary, theirs: COSDictionary, copier: GraphCopy) {
        val theirResources = theirs.getDictionaryObject(COSName.DR) as? COSDictionary ?: return
        val ourResources = ours.getDictionaryObject(COSName.DR) as? COSDictionary
        if (ourResources == null) {
            copier.copy(theirs.getItem(COSName.DR))?.let { ours.setItem(COSName.DR, it) }
            return
        }
        val combined = COSDictionary(ourResources).apply { isDirect = true }
        var added = false
        for ((kind, value) in theirResources.entrySet()) {
            val theirEntries = (if (value is COSObject) value.`object` else value) as? COSDictionary ?: continue
            val ourEntries = ourResources.getDictionaryObject(kind) as? COSDictionary
            if (ourEntries == null) {
                copier.copy(value)?.let {
                    combined.setItem(kind, it)
                    added = true
                }
                continue
            }
            val both = COSDictionary(ourEntries).apply { isDirect = true }
            for ((name, entry) in theirEntries.entrySet()) {
                if (both.containsKey(name)) continue
                copier.copy(entry)?.let { both.setItem(name, it) }
            }
            if (both.size() != ourEntries.size()) {
                combined.setItem(kind, both)
                added = true
            }
        }
        if (added) ours.setItem(COSName.DR, combined)
    }

    // --- layers -----------------------------------------------------------------------------------

    private fun dictionaries(list: COSBase?, into: MutableList<COSDictionary>, depth: Int = 0) {
        val array = (if (list is COSObject) list.`object` else list) as? COSArray ?: return
        for (i in 0 until array.size()) {
            when (val entry = array.getObject(i)) {
                is COSDictionary -> into.add(entry)
                // the list shown to the user can be nested
                is COSArray -> if (depth < MAX_DEPTH) dictionaries(entry, into, depth + 1)
                else -> Unit
            }
        }
    }

    private fun mergeLayers(target: PDDocument, source: PDDocument, copier: GraphCopy, changed: MutableSet<COSDictionary>) {
        val theirs = source.documentCatalog.cosObject.getDictionaryObject(COSName.OCPROPERTIES) as? COSDictionary ?: return
        val theirDefault = theirs.getDictionaryObject(COSName.D) as? COSDictionary
        fun members(key: COSName) = identitySet().apply {
            addAll(ArrayList<COSDictionary>().also { dictionaries(theirDefault?.getItem(key), it) })
        }
        val on = members(COSName.ON)
        val off = members(COSName.OFF)
        val allOff = theirDefault?.getCOSName(COSName.BASE_STATE) == COSName.OFF

        // Only the layers that the copied pages use have been copied.
        val layers = ArrayList<COSDictionary>()
        val hidden = ArrayList<COSDictionary>()
        val shown = ArrayList<COSDictionary>()
        for (layer in ArrayList<COSDictionary>().also { dictionaries(theirs.getItem(COSName.OCGS), it) }) {
            val copy = copier.copyOf(layer) ?: continue
            copy.isDirect = false
            layers.add(copy)
            (if (layer in off || (allOff && layer !in on)) hidden else shown).add(copy)
        }
        if (layers.isEmpty()) return
        val order = ArrayList<COSDictionary>().also { dictionaries(theirDefault?.getItem(COSName.ORDER), it) }
            .mapNotNull { copier.copyOf(it) }
        // "show this layer on screen only", "print it only": rules that viewers apply by themselves
        val rules = ArrayList<COSDictionary>()
        for (rule in ArrayList<COSDictionary>().also { dictionaries(theirDefault?.getItem(COSName.AS), it) }) {
            val affected = COSArray()
            ArrayList<COSDictionary>().also { dictionaries(rule.getItem(COSName.OCGS), it) }
                .mapNotNull { copier.copyOf(it) }.forEach { affected.add(it) }
            if (affected.size() == 0) continue
            val copy = COSDictionary().apply { isDirect = true }
            rule.getItem(EVENT)?.let { copy.setItem(EVENT, it) }
            copier.copy(rule.getItem(CATEGORY))?.let { copy.setItem(CATEGORY, it) }
            copy.setItem(COSName.OCGS, affected)
            rules.add(copy)
        }

        val catalog = target.documentCatalog.cosObject
        val ours = catalog.getDictionaryObject(COSName.OCPROPERTIES) as? COSDictionary
        val ourDefault = ours?.getDictionaryObject(COSName.D) as? COSDictionary

        fun extended(holder: COSDictionary?, key: COSName, more: List<COSDictionary>): COSArray {
            val list = COSArray()
            (holder?.getDictionaryObject(key) as? COSArray)?.let { for (i in 0 until it.size()) list.add(it.get(i)) }
            more.forEach { list.add(it) }
            return list
        }

        // Both are written anew, inside the catalog: lists can only be saved with what holds them.
        val properties = (if (ours == null) COSDictionary() else COSDictionary(ours)).apply { isDirect = true }
        val default = (if (ourDefault == null) COSDictionary() else COSDictionary(ourDefault)).apply { isDirect = true }
        properties.setItem(COSName.OCGS, extended(ours, COSName.OCGS, layers))
        if (hidden.isNotEmpty()) default.setItem(COSName.OFF, extended(ourDefault, COSName.OFF, hidden))
        val ourAllOff = ourDefault?.getCOSName(COSName.BASE_STATE) == COSName.OFF
        if (shown.isNotEmpty() && ourAllOff) default.setItem(COSName.ON, extended(ourDefault, COSName.ON, shown))
        if (order.isNotEmpty()) default.setItem(COSName.ORDER, extended(ourDefault, COSName.ORDER, order))
        if (rules.isNotEmpty()) default.setItem(COSName.AS, extended(ourDefault, COSName.AS, rules))
        properties.setItem(COSName.D, default)
        catalog.setItem(COSName.OCPROPERTIES, properties)
        changed.add(catalog)
    }
}
