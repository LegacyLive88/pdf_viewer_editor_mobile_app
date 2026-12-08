package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.common.PDPageLabels
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.IOException
import java.util.IdentityHashMap

/**
 * Taking pages out of a document's page tree and putting pages into it.
 *
 * A page tree is a tree of `/Pages` nodes whose leaves are the pages; every node carries the
 * number of pages below it in `/Count`. Both operations return the nodes they changed, because
 * an incremental save only writes what it is told has changed.
 *
 * A changed `/Kids` list is always stored as a new array held directly by its node. Some files
 * keep the list as an object of its own; changing that object in place would not be saved,
 * since only dictionaries can be handed to the writer.
 */
internal object PageTree {

    /** The `/Pages` nodes above a page, nearest first. */
    fun ancestorsOf(page: COSDictionary): List<COSDictionary> {
        val out = ArrayList<COSDictionary>()
        val seen = IdentityHashMap<COSDictionary, Boolean>()
        var node = page.getDictionaryObject(COSName.PARENT, COSName.P) as? COSDictionary
        while (node != null && seen.put(node, true) == null) {
            out.add(node)
            node = node.getDictionaryObject(COSName.PARENT, COSName.P) as? COSDictionary
        }
        return out
    }

    /**
     * The value a page has for [key]: its own, or else the one it inherits from the nodes above
     * it. Size, crop, rotation and resources can be given once for many pages that way.
     */
    fun attribute(page: COSDictionary, key: COSName): COSBase? {
        page.getItem(key)?.let { return it }
        for (node in ancestorsOf(page)) node.getItem(key)?.let { return it }
        return null
    }

    /**
     * Takes [page] out of the tree. A node that is left without any page is taken out as well,
     * except the root.
     *
     * @return the nodes that were changed
     */
    @Throws(IOException::class)
    fun remove(page: COSDictionary): List<COSDictionary> {
        val ancestors = ancestorsOf(page)
        if (ancestors.isEmpty()) throw IOException("The page is not part of the page tree")
        var child = page
        for ((depth, node) in ancestors.withIndex()) {
            val kids = node.getDictionaryObject(COSName.KIDS) as? COSArray ?: throw IOException("Damaged page tree")
            val kept = COSArray()
            var found = false
            for (i in 0 until kids.size()) {
                if (!found && kids.getObject(i) === child) found = true else kept.add(kids.get(i))
            }
            if (!found) throw IOException("Damaged page tree")
            node.setItem(COSName.KIDS, kept)
            if (kept.size() > 0 || depth == ancestors.size - 1) break
            child = node
        }
        for (node in ancestors) node.setInt(COSName.COUNT, (node.getInt(COSName.COUNT, 1) - 1).coerceAtLeast(0))
        return ancestors
    }

    /**
     * Puts [pages] into the tree right after the page [anchor], as its siblings.
     *
     * The nodes above a page can set its size, crop, rotation and resources. A page that comes
     * from elsewhere must not pick those up: where it does not say one of them itself and its
     * new place would say it for it, the page is given what it had before – which, since it
     * said nothing, is what PDF assumes when nothing is said.
     *
     * @return the nodes that were changed
     */
    @Throws(IOException::class)
    fun insertAfter(anchor: COSDictionary, pages: List<COSDictionary>): List<COSDictionary> {
        val ancestors = ancestorsOf(anchor)
        if (ancestors.isEmpty()) throw IOException("The page is not part of the page tree")
        val parent = ancestors[0]
        val kids = parent.getDictionaryObject(COSName.KIDS) as? COSArray ?: throw IOException("Damaged page tree")
        val setAbove = INHERITABLE.filter { key -> ancestors.any { it.containsKey(key) } }
        val grown = COSArray()
        var found = false
        for (i in 0 until kids.size()) {
            grown.add(kids.get(i))
            if (!found && kids.getObject(i) === anchor) {
                found = true
                for (page in pages) {
                    for (key in setAbove) if (!page.containsKey(key)) page.setItem(key, unsaid(page, key))
                    page.setItem(COSName.PARENT, parent)
                    grown.add(page)
                }
            }
        }
        if (!found) throw IOException("Damaged page tree")
        parent.setItem(COSName.KIDS, grown)
        for (node in ancestors) node.setInt(COSName.COUNT, node.getInt(COSName.COUNT, 0) + pages.size)
        return ancestors
    }

    /** Size before crop: a page's crop is its size unless it says otherwise. */
    private val INHERITABLE = listOf(COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE, COSName.RESOURCES)

    /** What a page that does not say [key], and has nothing above it that does, is taken to mean. */
    private fun unsaid(page: COSDictionary, key: COSName): COSBase = when (key) {
        COSName.MEDIA_BOX -> PDRectangle.LETTER.cosArray
        COSName.CROP_BOX -> {
            val size = page.getDictionaryObject(COSName.MEDIA_BOX) as? COSArray
            COSArray().also { box -> if (size != null) for (i in 0 until size.size()) box.add(size.getObject(i)) }
                .takeIf { it.size() == 4 } ?: PDRectangle.LETTER.cosArray
        }
        COSName.ROTATE -> COSInteger.ZERO
        else -> COSDictionary()
    }

    /**
     * Keeps page labels (the "iv", "12", "A-3" other viewers show instead of plain page
     * numbers) on the pages they belong to after pages were removed or added.
     *
     * Labels are stored as ranges, each starting at a page position. Ranges that start behind
     * the change move with their pages; pages that were added continue the numbering of the
     * page they were put after.
     *
     * @param from position of the first page removed or added
     * @param delta number of pages added (positive) or removed (negative) there
     * @return the catalog if it was changed, so that it can be saved, else null
     */
    fun shiftPageLabels(doc: PDDocument, from: Int, delta: Int): COSDictionary? {
        if (delta == 0) return null
        val catalog = doc.documentCatalog
        if (!catalog.cosObject.containsKey(COSName.PAGE_LABELS)) return null
        val labels = try {
            catalog.pageLabels
        } catch (_: Exception) {
            null
        } ?: return null
        val pageCount = doc.numberOfPages
        val shifted = PDPageLabels(doc)
        var any = false
        for (start in labels.pageIndices) {
            val range = labels.getPageLabelRange(start) ?: continue
            val moved = when {
                delta > 0 -> if (start >= from) start + delta else start
                // pages [from, from - delta) are gone; a range that began inside them begins at `from` now
                start >= from - delta -> start + delta
                start > from -> from
                else -> start
            }
            // Ascending order: of two ranges that land on the same page the later one stays.
            if (moved in 0 until pageCount) shifted.setLabelItem(moved, range)
            // a range that would begin behind the last page is dropped
            if (moved != start || moved >= pageCount) any = true
        }
        if (!any) return null
        catalog.pageLabels = shifted
        return catalog.cosObject
    }
}
