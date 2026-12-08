package io.github.legacylive88.simplepdfs.pdfcore

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.junit.After
import org.junit.Assume
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestName
import java.io.File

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
     * @param highlights expected highlight boxes as `page:left,top,right,bottom` in display space
     * @param untouchedPrefixOf if set, the artifact must start with exactly this file's bytes
     * @param changedAreas `page:left,top,right,bottom` boxes (display space) where an edit put or
     *   removed text; rendered, the page must be identical to the original everywhere else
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
     */
    protected fun publish(
        label: String,
        file: File,
        pages: Int,
        mustContain: Map<Int, List<String>> = emptyMap(),
        mustNotContain: Map<Int, List<String>> = emptyMap(),
        highlights: List<String> = emptyList(),
        highlightCount: Map<Int, Int> = emptyMap(),
        untouchedPrefixOf: File? = null,
        changedAreas: List<String> = emptyList(),
        unchangedPages: List<Int> = emptyList(),
        samePages: Map<Int, Int> = emptyMap(),
        comparedWith: File? = null,
        pagesFrom: Map<Int, Pair<File, Int>> = emptyMap(),
        pageLabels: List<String>? = null,
        pageSizes: List<String>? = null,
        bookmarks: List<String>? = null,
        links: List<String>? = null,
        fields: List<String>? = null,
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
            append(",\"highlights\":" + highlights.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
            append(",\"highlight_count\":" + highlightCount.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" })
            append(",\"changed_areas\":" + changedAreas.joinToString(",", "[", "]") { "\"${esc(it)}\"" })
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
            append("}")
        }
        File(dir, "$label.json").writeText(json)
        expectations.add(json)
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
