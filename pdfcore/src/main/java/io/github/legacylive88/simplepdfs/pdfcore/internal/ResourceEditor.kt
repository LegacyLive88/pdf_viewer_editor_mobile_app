package io.github.legacylive88.simplepdfs.pdfcore.internal

import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName

/**
 * A resource dictionary that is about to get new entries.
 *
 * Resource dictionaries are often shared: by all pages of a document through the page tree, or
 * by several forms. Adding a font or a picture to one in place would add it for everyone, and
 * would mean rewriting an object that other things refer to. So nothing is changed in place:
 * [dict] is a copy of the dictionary, and each of its lists (fonts, pictures, graphics states)
 * is copied the first time something is added to it. Whoever asked installs [dict] in place of
 * the original when [modified] says there is a reason to.
 */
internal class ResourceEditor(base: COSDictionary?) {
    val dict: COSDictionary = if (base != null) COSDictionary(base) else COSDictionary()
    private val cloned = HashMap<COSName, COSDictionary>()
    var modified = false
        private set

    init {
        dict.isDirect = true
    }

    /** The list of one kind of resource, as a copy that may be changed. */
    fun sub(kind: COSName): COSDictionary = cloned.getOrPut(kind) {
        val existing = dict.getDictionaryObject(kind) as? COSDictionary
        val copy = if (existing != null) COSDictionary(existing) else COSDictionary()
        copy.isDirect = true
        dict.setItem(kind, copy)
        modified = true
        copy
    }

    /** The name under which [value] is already on the list of [kind], if it is. */
    fun nameOf(kind: COSName, value: COSBase): COSName? {
        val list = dict.getDictionaryObject(kind) as? COSDictionary ?: return null
        for (name in list.keySet()) if (list.getDictionaryObject(name) === value) return name
        return null
    }

    /** Adds [value] to the list of [kind] under a name of its own that starts with [prefix]. */
    fun add(kind: COSName, prefix: String, value: COSBase): COSName {
        val target = sub(kind)
        var i = 1
        var name: COSName
        do {
            name = COSName.getPDFName(prefix + i)
            i++
        } while (target.containsKey(name))
        target.setItem(name, value)
        modified = true
        return name
    }
}
