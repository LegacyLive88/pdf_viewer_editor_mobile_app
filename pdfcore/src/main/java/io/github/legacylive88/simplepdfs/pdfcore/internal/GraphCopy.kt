package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSDocument
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNull
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import java.util.IdentityHashMap

/**
 * Copies pages of one document, with everything they need, into another document.
 *
 * A page is the root of a web of objects: its content, fonts, pictures, annotations, and from
 * there on to whatever those refer to. The copy follows that web and nothing else:
 *
 * - An object that several pages share is copied once, and the copies share the copy. Links
 *   from one copied page to another keep working, because they end up on the copy.
 * - What was an object of its own stays one, what was written inside another object stays
 *   inside. The copy has the structure of the original.
 * - It stops at the edge of the pages it was asked to copy. References to **anything else that
 *   belongs to the document as a whole** are dropped: other pages (including ones that were
 *   deleted from the document but are still in its file), the page tree, the catalog.
 * - **Digital signatures are not copied.** A signature vouches for the bytes of the file it
 *   was made in; in any other file it can only ever be reported as broken. What a signature
 *   looks like on the page is part of the page and is copied.
 * - The links from pages and annotations into the *structure tree* (the description of a
 *   document for screen readers) are left out, because that tree stays behind.
 *
 * Page attributes that the source page inherits from its place in the page tree – size, crop,
 * rotation, resources – are written into the copy, which will hang somewhere else.
 *
 * The copying is done with a work list, not by recursion: the nesting of objects in a PDF is
 * under the control of whoever made the file.
 */
internal class GraphCopy(private val target: COSDocument, private val pages: Set<COSDictionary>) {

    private val copies = IdentityHashMap<COSBase, COSBase>()
    private val references = IdentityHashMap<COSBase, COSObject>()
    private val unfinished = ArrayDeque<COSBase>()

    /** The copy of [source], if it was copied. */
    fun copyOf(source: COSDictionary): COSDictionary? = copies[source] as? COSDictionary

    /** Copies a page. */
    fun page(source: COSDictionary): COSDictionary {
        val copy = copy(source) as COSDictionary
        copy.isDirect = false
        return copy
    }

    /**
     * Copies [value] – an entry of some object of the source document – and returns what to
     * store in its place, or null when it is something that is not copied.
     */
    fun copy(value: COSBase?): COSBase? {
        val placed = place(value)
        while (true) {
            val source = unfinished.removeLastOrNull() ?: break
            fill(source, copies.getValue(source))
        }
        return placed
    }

    private fun unwanted(dictionary: COSDictionary): Boolean {
        val type = dictionary.getCOSName(COSName.TYPE)
        return when {
            type == COSName.PAGE -> dictionary !in pages
            type == COSName.PAGES || type == COSName.CATALOG -> true
            // a page tree node that does not say what it is
            type == null && dictionary.containsKey(COSName.KIDS) && dictionary.containsKey(COSName.COUNT) -> true
            // a digital signature
            dictionary.containsKey(COSName.BYTERANGE) && dictionary.containsKey(COSName.CONTENTS) -> true
            else -> false
        }
    }

    /** What to store for [value]. Containers are created empty here and filled later. */
    private fun place(value: COSBase?): COSBase? {
        val indirect = value is COSObject
        return when (val actual = if (value is COSObject) value.`object` else value) {
            null -> null
            is COSStream -> copies[actual] ?: target.createCOSStream().also { stream ->
                actual.createRawInputStream().use { input -> stream.createRawOutputStream().use { input.copyTo(it) } }
                remember(actual, stream)
            }
            is COSDictionary -> when {
                unwanted(actual) -> null
                else -> copies[actual] ?: COSDictionary().also {
                    it.isDirect = !indirect
                    remember(actual, it)
                }
            }
            is COSArray -> {
                val copy = copies[actual] ?: COSArray().also { remember(actual, it) }
                // a list that was an object of its own becomes one again
                if (indirect) references.getOrPut(copy) { COSObject(copy) } else copy
            }
            else -> actual // names, numbers, strings, true/false/null: these never change
        }
    }

    private fun remember(source: COSBase, copy: COSBase) {
        copies[source] = copy
        unfinished.addLast(source)
    }

    private fun fill(source: COSBase, copy: COSBase) {
        if (source is COSArray) {
            copy as COSArray
            // a list keeps its length: positions matter
            for (i in 0 until source.size()) copy.add(place(source.get(i)) ?: COSNull.NULL)
            return
        }
        source as COSDictionary
        copy as COSDictionary
        val isPage = source in pages
        for ((key, value) in source.entrySet()) {
            if (key == COSName.STRUCT_PARENT || key == COSName.STRUCT_PARENTS) continue
            // where the page hangs in its own document, and its part in "article threads"
            if (isPage && (key == COSName.PARENT || key == COSName.B)) continue
            // the length was set when the data was copied
            if (source is COSStream && key == COSName.LENGTH) continue
            place(value)?.let { copy.setItem(key, it) }
        }
        if (isPage) {
            for (key in INHERITED) {
                if (source.containsKey(key)) continue
                place(PageTree.attribute(source, key))?.let {
                    // What many pages inherited is written once and referred to by each of
                    // them, not written into every page.
                    if (it is COSDictionary) it.isDirect = false
                    copy.setItem(key, it)
                }
            }
        }
    }

    private companion object {
        val INHERITED = listOf(COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE, COSName.RESOURCES)
    }
}
