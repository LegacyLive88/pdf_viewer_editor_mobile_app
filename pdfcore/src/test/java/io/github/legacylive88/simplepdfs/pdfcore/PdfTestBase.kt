package io.github.legacylive88.simplepdfs.pdfcore

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.After
import org.junit.Assume
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestName
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Shared plumbing for the engine tests.
 *
 * Every PDF a test writes is also copied to `pdfcore/build/test-artifacts/<Class>/<test>/`
 * together with a small JSON file describing what must be true about it. Those artifacts are
 * then checked by `tools/cross_validate.py` with PDF implementations that share no code with
 * the engine (PDFium, MuPDF, qpdf, Poppler). See docs/TESTING.md.
 */
abstract class PdfTestBase {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val testName = TestName()

    private val sessions = ArrayList<PdfSession>()
    private val expectations = ArrayList<String>()

    protected val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Verifier used in tests: the written file must be loadable by a fresh PDFBox instance. */
    protected val reloadVerifier = SaveVerifier { candidate, previous, check ->
        check(previous.isFile && candidate.length() > 0) { "verifier must be given both files" }
        PDDocument.load(candidate).use { doc ->
            check(doc.numberOfPages == check.expectedPageCount) { "page count ${doc.numberOfPages} != ${check.expectedPageCount}" }
            for (c in check.changes) {
                check(c.area.isNotEmpty()) { "an edit must say where it changed the page" }
                doc.getPage(c.pageIndex).contents.use { it.readBytes() }
            }
            PDDocument.load(previous).use { old ->
                for (pair in check.unchanged) {
                    // a page that only moved still has the very same content
                    val before = old.getPage(pair.before).contents?.use { it.readBytes() } ?: ByteArray(0)
                    val after = doc.getPage(pair.after).contents?.use { it.readBytes() } ?: ByteArray(0)
                    check(before.contentEquals(after)) { "page ${pair.before} -> ${pair.after} changed" }
                }
            }
            for (copy in check.copied) {
                PDDocument.load(copy.source).use { other ->
                    val theirs = other.getPage(copy.sourcePage).contents?.use { it.readBytes() } ?: ByteArray(0)
                    val ours = doc.getPage(copy.page).contents?.use { it.readBytes() } ?: ByteArray(0)
                    check(theirs.contentEquals(ours)) { "page ${copy.page} is not page ${copy.sourcePage} of ${copy.source.name}" }
                }
            }
        }
    }

    protected fun fixtureExists(name: String): Boolean =
        javaClass.classLoader!!.getResource("fixtures/$name") != null

    /** Copies a fixture to a private temp file. Skips the test if the fixture was not generated. */
    protected fun fixture(name: String): File {
        val stream = javaClass.classLoader!!.getResourceAsStream("fixtures/$name")
        Assume.assumeTrue("fixture $name is not available", stream != null)
        val dir = tmp.newFolder()
        val file = File(dir, name)
        stream!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    protected fun open(name: String, verifier: SaveVerifier? = reloadVerifier): PdfSession = open(fixture(name), verifier)

    protected fun open(file: File, verifier: SaveVerifier? = reloadVerifier): PdfSession {
        val session = PdfSession.open(context, file, File(file.parentFile, "work-${sessions.size}"), verifier)
        sessions.add(session)
        return session
    }

    /** Re-opens a written file in a brand new session, as the app would on the next launch. */
    protected fun reopen(file: File): PdfSession {
        val copy = File(tmp.newFolder(), "reopened.pdf")
        file.copyTo(copy)
        return open(copy)
    }

    private fun artifactDir(): File {
        val root = File(System.getProperty("pdfcore.artifacts") ?: "build/test-artifacts")
        val dir = File(File(root, javaClass.simpleName), testName.methodName.replace(Regex("[^A-Za-z0-9_.-]"), "_"))
        dir.mkdirs()
        return dir
    }

    /**
     * Publishes [file] for cross validation.
     *
     * @param mustContain per page index: strings an independent text extractor must find
     * @param mustNotContain per page index: strings that must be gone
     * @param textGone per page index: strings of which the page must hold one occurrence fewer
     *   than the same page of the original – for text that repeats itself, of which "gone"
     *   cannot be asked
     * @param textCome per page index: strings of which the page must hold one occurrence more
     *   than the same page of the original, or just one where the page is one of [newPages]
     * @param highlights expected highlight boxes as `page:left,top,right,bottom` in display space
     * @param untouchedPrefixOf if set, the artifact must start with exactly this file's bytes
     * @param changedAreas `page:left,top,right,bottom` boxes (display space) where an edit put or
     *   removed text; rendered, the page must be identical to the original everywhere else
     * @param movedAreas `page:left,top,right,bottom:down` boxes (display space, as the page was)
     *   whose content an edit moved down by `down` points (up when negative): rendered, the
     *   box must look at its new place as it looked at its old one
     * @param carriedAreas `page:left,top,right,bottom:to:dx,dy` boxes (display space, as the page
     *   was) whose content an edit took to page `to`, where it stands moved by `dx`, `dy` from
     *   where it stood on its own page: rendered, it must look there as it looked here
     * @param newPages pages an edit added to the document: rendered, they must show nothing
     *   but what [carriedAreas] and [changedAreas] put on them
     * @param unchangedPages pages that must render identically to the original
     * @param samePages page of this file to the page of the earlier document it must look like,
     *   for pages that moved; the earlier document is [comparedWith], or [untouchedPrefixOf]
     * @param comparedWith the earlier document, when the file is not that document with
     *   something appended (a rewritten copy)
     * @param pagesFrom page of this file to the page of another file it was copied from
     * @param pageLabels the label other viewers must show for each page ("iv", "12")
     * @param pageSizes `widthxheight` of each page as displayed, in whole points
     * @param bookmarks `title>page` of every bookmark in order, with one dot in front per level
     *   below the first; page -1 for one that does not lead to a page
     * @param links `page>target` of every link: the page it leads to, or `uri` for a web address
     * @param fields the full names of the form's fields, sorted
     * @param absent words that must not be found anywhere in the file, however it is taken apart
     * @param singleRevision true when the file must be one that was written in one go: nothing
     *   appended, and no note of this app's edits
     * @param layers for layers, by name: whether the layer is shown when the document is opened
     * @param attachments the names of the files attached to the document
     * @param tagged whether the document carries a structure for screen readers
     * @param formValues for tick boxes and option groups of the form, by name: the state the
     *   field must be in ("Off", or the name of what is ticked or chosen)
     * @param pictures pictures that were put on pages since the earlier document, in the order
     *   they were placed and with nothing else done in between: the cross check cuts the file
     *   back to what it was before and after each of them, and the later page must look like
     *   the earlier one with the picture on it
     * @param outlines boxes whose inside was covered: the cross check has every renderer draw
     *   their lines before and after, and they must not have got lighter
     * @param marked what is marked on the pages and has to be on its words: "page|kind|left,top,
     *   right,bottom|words", the kind being that of the annotation ("Highlight", "Underline",
     *   "StrikeOut", "Squiggly", "Link"). The cross check has two other programs find an
     *   annotation of that kind with a box at that place, and read the words in the box
     */
    protected fun publish(
        label: String,
        file: File,
        pages: Int,
        mustContain: Map<Int, List<String>> = emptyMap(),
        mustNotContain: Map<Int, List<String>> = emptyMap(),
        textGone: Map<Int, List<String>> = emptyMap(),
        textCome: Map<Int, List<String>> = emptyMap(),
        highlights: List<String> = emptyList(),
        highlightCount: Map<Int, Int> = emptyMap(),
        untouchedPrefixOf: File? = null,
        changedAreas: List<String> = emptyList(),
        movedAreas: List<String> = emptyList(),
        carriedAreas: List<String> = emptyList(),
        newPages: List<Int> = emptyList(),
        unchangedPages: List<Int> = emptyList(),
        samePages: Map<Int, Int> = emptyMap(),
        comparedWith: File? = null,
        pagesFrom: Map<Int, Pair<File, Int>> = emptyMap(),
        pageLabels: List<String>? = null,
        pageSizes: List<String>? = null,
        bookmarks: List<String>? = null,
        links: List<String>? = null,
        fields: List<String>? = null,
        absent: List<String> = emptyList(),
        singleRevision: Boolean = false,
        layers: Map<String, Boolean>? = null,
        attachments: List<String>? = null,
        tagged: Boolean? = null,
        pictures: List<Shown> = emptyList(),
        formValues: Map<String, String>? = null,
        outlines: List<Outline> = emptyList(),
        marked: List<String> = emptyList(),
    ) {
        val dir = artifactDir()
        val target = File(dir, "$label.pdf")
        file.copyTo(target, overwrite = true)
        if (untouchedPrefixOf != null) untouchedPrefixOf.copyTo(File(dir, "$label.original.pdf"), overwrite = true)
        if (comparedWith != null) comparedWith.copyTo(File(dir, "$label.reference.pdf"), overwrite = true)
        val sources = LinkedHashMap<File, String>()
        for ((source, _) in pagesFrom.values) {
            if (source !in sources) {
                val name = "$label.source${sources.size}.pdf"
                source.copyTo(File(dir, name), overwrite = true)
                sources[source] = name
            }
        }

        fun esc(s: String) = buildString {
            for (ch in s) when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch.code < 0x20 || ch.code > 0x7e -> append(String.format("\\u%04x", ch.code))
                else -> append(ch)
            }
        }
        fun mapJson(m: Map<Int, List<String>>) = m.entries.joinToString(",", "{", "}") { (k, v) ->
            "\"$k\":" + v.joinToString(",", "[", "]") { "\"${esc(it)}\"" }
        }
        val json = buildString {
            append("{\"file\":\"${esc(target.name)}\",\"pages\":$pages")
            append(",\"must_contain\":${mapJson(mustContain)}")
            append(",\"must_not_contain\":${mapJson(mustNotContain)}")
            if (textGone.isNotEmpty()) append(",\"text_gone\":${mapJson(textGone)}")
            if (textCome.isNotEmpty()) append(",\"text_come\":${mapJson(textCome)}")
            append(",\"highlights\":" + highlights.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
            append(",\"highlight_count\":" + highlightCount.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" })
            append(",\"changed_areas\":" + changedAreas.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
            if (movedAreas.isNotEmpty()) append(",\"moved_areas\":" + movedAreas.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
            if (carriedAreas.isNotEmpty()) append(",\"carried_areas\":" + carriedAreas.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
            if (newPages.isNotEmpty()) append(",\"new_pages\":" + newPages.joinToString(",", "[", "]"))
            append(",\"unchanged_pages\":" + unchangedPages.joinToString(",", "[", "]"))
            if (untouchedPrefixOf != null) append(",\"original\":\"${esc("$label.original.pdf")}\"")
            if (comparedWith != null) append(",\"reference\":\"${esc("$label.reference.pdf")}\"")
            append(",\"same_pages\":" + samePages.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" })
            append(",\"pages_from\":" + pagesFrom.entries.joinToString(",", "{", "}") { (page, from) ->
                "\"$page\":[\"${esc(sources.getValue(from.first))}\",${from.second}]"
            })
            fun strings(list: List<String>) = list.joinToString(",", "[", "]") { "\"${esc(it)}\"" }
            if (pageLabels != null) append(",\"page_labels\":${strings(pageLabels)}")
            if (pageSizes != null) append(",\"page_sizes\":${strings(pageSizes)}")
            if (bookmarks != null) append(",\"bookmarks\":${strings(bookmarks)}")
            if (links != null) append(",\"links\":${strings(links)}")
            if (fields != null) append(",\"fields\":${strings(fields)}")
            if (absent.isNotEmpty()) append(",\"absent\":${strings(absent)}")
            if (marked.isNotEmpty()) append(",\"marked\":${strings(marked)}")
            if (singleRevision) append(",\"single_revision\":true")
            if (layers != null) append(",\"layers\":" + layers.entries.joinToString(",", "{", "}") { "\"${esc(it.key)}\":${it.value}" })
            if (attachments != null) append(",\"attachments\":${strings(attachments)}")
            if (tagged != null) append(",\"tagged\":$tagged")
            if (formValues != null) {
                append(",\"form_values\":" + formValues.entries.joinToString(",", "{", "}") { "\"${esc(it.key)}\":\"${esc(it.value)}\"" })
            }
            if (pictures.isNotEmpty()) {
                val files = IdentityHashMap<StampImage, String>()
                append(",\"pictures\":" + pictures.joinToString(",", "[", "]") { shown ->
                    val name = files.getOrPut(shown.image) {
                        "$label.picture${files.size}.rgba".also { writePicture(File(dir, it), shown.image) }
                    }
                    "{\"page\":${shown.page},\"box\":[${quadBox(shown.box)}],\"file\":\"${esc(name)}\"}"
                })
            }
            if (outlines.isNotEmpty()) {
                append(",\"outlines\":" + outlines.joinToString(",", "[", "]") { "{\"page\":${it.page},\"box\":[${quadBox(it.box)}],\"line\":${it.line}}" })
            }
            append("}")
        }
        File(dir, "$label.json").writeText(json)
        expectations.add(json)
    }

    /**
     * A box drawn on a page whose lines must be as dark after an edit as they were before:
     * the rectangle its lines run along (display space) and how wide they are, in points.
     */
    protected class Outline(val page: Int, val box: Quad, val line: Float)

    /** A picture that was put on a page: where it is, in display space. */
    protected class Shown(val page: Int, val box: Quad, val image: StampImage)

    /** The picture as the cross check reads it: width and height, then red, green, blue and opacity of every pixel. */
    private fun writePicture(target: File, image: StampImage) {
        val out = java.nio.ByteBuffer.allocate(8 + image.pixels.size * 4)
        out.putInt(image.width).putInt(image.height)
        for (p in image.pixels) {
            out.put((p shr 16).toByte()).put((p shr 8).toByte()).put(p.toByte()).put((p ushr 24).toByte())
        }
        target.writeBytes(out.array())
    }

    /**
     * Everything that can be dug out of [file], whether the document still refers to it or not.
     * Used to show that something is really gone. It holds
     *
     * - the bytes of the file as they are;
     * - whatever follows each `stream` keyword in those bytes, unpacked, without asking the
     *   file's own table what is where. This reaches what an earlier revision of the file held
     *   and what a later one replaced or dropped, which no PDF program shows any more;
     * - every object the document refers to, with streams decoded and text strings and names
     *   read the way a PDF program reads them (PDFBox reads all of them when it opens a file).
     */
    protected fun everythingIn(file: File): String {
        val raw = file.readBytes()
        val all = StringBuilder(String(raw, Charsets.ISO_8859_1))
        unpackedStreams(raw, all)
        fun collect(value: COSBase?, depth: Int) {
            when (value) {
                is COSString -> all.append('\n').append(value.string).append('\n').append(String(value.bytes, Charsets.ISO_8859_1))
                is COSName -> all.append('\n').append(value.name)
                is COSArray -> if (depth < 40) for (i in 0 until value.size()) collect(value.get(i), depth + 1)
                is COSDictionary -> {
                    if (depth < 40) for ((key, entry) in value.entrySet()) {
                        all.append('\n').append(key.name)
                        collect(entry, depth + 1)
                    }
                    if (value is COSStream) {
                        val bytes = try {
                            value.createInputStream().use { it.readBytes() }
                        } catch (_: Exception) {
                            value.createRawInputStream().use { it.readBytes() }
                        }
                        all.append('\n').append(String(bytes, Charsets.ISO_8859_1))
                    }
                }
                else -> Unit // a reference: what it refers to is an object of its own and has its turn
            }
        }
        PDDocument.load(file).use { doc ->
            val cos = doc.document
            val seen: MutableSet<COSObject> = Collections.newSetFromMap(IdentityHashMap())
            while (true) {
                val fresh = cos.objects.filter { seen.add(it) }
                if (fresh.isEmpty()) break
                for (obj in fresh) collect(obj.`object`, 0)
            }
            collect(cos.trailer, 0)
        }
        return all.toString()
    }

    /** See [everythingIn]: streams packed with Flate, with ASCII85, or with both. */
    private fun unpackedStreams(raw: ByteArray, into: StringBuilder) {
        val text = String(raw, Charsets.ISO_8859_1)
        var at = text.indexOf("stream")
        while (at >= 0) {
            var start = at + 6
            if (!text.startsWith("end", at - 3)) {
                if (start < raw.size && raw[start] == '\r'.code.toByte()) start++
                if (start < raw.size && raw[start] == '\n'.code.toByte()) start++
                val inflated = inflate(raw, start)
                if (inflated != null) {
                    into.append('\n').append(String(inflated, Charsets.ISO_8859_1))
                } else {
                    val close = text.indexOf("~>", start)
                    val limit = text.indexOf("endstream", start)
                    val plain = if (close >= 0 && (limit < 0 || close < limit)) ascii85(text, start, close) else null
                    if (plain != null) {
                        into.append('\n').append(String(plain, Charsets.ISO_8859_1))
                        inflate(plain, 0)?.let { into.append('\n').append(String(it, Charsets.ISO_8859_1)) }
                    }
                }
            }
            at = text.indexOf("stream", start)
        }
    }

    private fun inflate(bytes: ByteArray, from: Int): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(bytes, from, bytes.size - from)
            val buffer = ByteArray(1 shl 16)
            val unpacked = ByteArrayOutputStream()
            while (!inflater.finished() && unpacked.size() < (64 shl 20)) {
                val n = inflater.inflate(buffer)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                unpacked.write(buffer, 0, n)
            }
            return if (unpacked.size() > 0) unpacked.toByteArray() else null
        } catch (_: DataFormatException) {
            return null // not packed this way
        } finally {
            inflater.end()
        }
    }

    private fun ascii85(text: String, from: Int, to: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val group = IntArray(5)
        var filled = 0
        fun flush(count: Int) {
            var value = 0L
            for (i in 0 until 5) value = value * 85 + group[i]
            for (i in 0 until count) out.write((value shr (24 - 8 * i)).toInt() and 0xFF)
        }
        for (i in from until to) {
            val c = text[i]
            when {
                c.isWhitespace() -> Unit
                c == 'z' && filled == 0 -> repeat(4) { out.write(0) }
                c in '!'..'u' -> {
                    group[filled++] = c - '!'
                    if (filled == 5) {
                        flush(4)
                        filled = 0
                    }
                }
                else -> return null // not packed this way
            }
        }
        if (filled == 1) return null
        if (filled > 1) {
            for (i in filled until 5) group[i] = 84
            flush(filled - 1)
        }
        return out.toByteArray()
    }

    protected fun assertAbsent(file: File, vararg words: String) {
        val all = everythingIn(file)
        for (word in words) org.junit.Assert.assertFalse("'$word' must not be anywhere in ${file.name}", all.contains(word))
    }

    protected fun assertPresent(file: File, vararg words: String) {
        val all = everythingIn(file)
        for (word in words) org.junit.Assert.assertTrue("'$word' must be somewhere in ${file.name}", all.contains(word))
    }

    /** Checks the page tree of a written file the hard way: every node's count against its leaves. */
    protected fun assertPageTree(file: File, expectedPages: Int) {
        PDDocument.load(file).use { doc ->
            fun leaves(node: COSDictionary, parent: COSDictionary?): Int {
                if (parent != null) org.junit.Assert.assertSame("every node must name its parent", parent, node.getDictionaryObject(COSName.PARENT))
                if (node.getCOSName(COSName.TYPE) == COSName.PAGE) return 1
                val kids = node.getDictionaryObject(COSName.KIDS) as COSArray
                var n = 0
                for (i in 0 until kids.size()) n += leaves(kids.getObject(i) as COSDictionary, node)
                org.junit.Assert.assertEquals("count of a page tree node", n, node.getInt(COSName.COUNT))
                return n
            }
            val root = doc.documentCatalog.cosObject.getDictionaryObject(COSName.PAGES) as COSDictionary
            org.junit.Assert.assertEquals(expectedPages, leaves(root, null))
            org.junit.Assert.assertEquals(expectedPages, doc.numberOfPages)
            org.junit.Assert.assertEquals(expectedPages, doc.pages.count())
        }
    }

    @After
    fun closeSessions() {
        for (s in sessions) try {
            s.close()
        } catch (_: Exception) {
        }
        sessions.clear()
    }

    /** Centre of the [occurrence]-th word equal to [word] on the page. */
    protected fun pointOf(session: PdfSession, page: Int, word: String, occurrence: Int = 0): PdfPoint {
        val hits = session.wordBoxes(page).filter { it.first == word }
        if (occurrence >= hits.size) {
            throw AssertionError("word '$word' #$occurrence not found on page $page; words: " +
                session.wordBoxes(page).joinToString(" ") { it.first })
        }
        val q = hits[occurrence].second
        return PdfPoint((q.x1 + q.x3) / 2f, (q.y1 + q.y3) / 2f)
    }

    protected fun selectWords(session: PdfSession, page: Int, from: String, to: String, fromIndex: Int = 0, toIndex: Int = 0): TextSelection =
        session.select(page, pointOf(session, page, from, fromIndex), pointOf(session, page, to, toIndex))
            ?: throw AssertionError("nothing selected")

    /** The paragraph that contains the first occurrence of [word]. */
    protected fun paragraphWith(session: PdfSession, page: Int, word: String, occurrence: Int = 0): ParagraphInfo =
        session.paragraphAt(page, pointOf(session, page, word, occurrence))
            ?: throw AssertionError("no paragraph at '$word'")

    /** Word boxes of everything except the paragraphs whose text starts with one of [except]. */
    protected fun otherWords(s: PdfSession, page: Int, vararg except: String): List<Pair<String, Quad>> {
        val out = ArrayList<Pair<String, Quad>>()
        val found = HashSet<String>()
        for ((w, q) in s.wordBoxes(page)) {
            val info = s.paragraphAt(page, PdfPoint((q.left + q.right) / 2, (q.top + q.bottom) / 2))
            val prefix = except.firstOrNull { info != null && info.text.startsWith(it) }
            if (prefix != null) found.add(prefix) else out.add(w to q)
        }
        for (e in except) org.junit.Assert.assertTrue("no paragraph starts with '$e' on page $page: ${s.paragraphTexts(page)}", e in found)
        return out
    }

    /** The line boxes of paragraphs as `page:left,top,right,bottom` strings, for [publish]. */
    protected fun areasOf(vararg paragraphs: ParagraphInfo): List<String> =
        paragraphs.flatMap { p -> p.quads.map { "${p.pageIndex}:${quadBox(it)}" } }

    protected fun quadBox(q: Quad) = String.format(java.util.Locale.US, "%.2f,%.2f,%.2f,%.2f", q.left, q.top, q.right, q.bottom)

    protected fun sameBytesPrefix(original: File, updated: File): Boolean {
        val a = original.readBytes()
        val b = updated.readBytes()
        if (b.size < a.size) return false
        for (i in a.indices) if (a[i] != b[i]) return false
        return true
    }
}
