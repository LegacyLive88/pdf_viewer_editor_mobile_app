package io.github.legacylive88.simplepdfs.pdfcore

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.legacylive88.simplepdfs.pdfcore.internal.PageText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * What the tests of moving text share: a way to write down where everything on a page is –
 * every word, and every line, shape and picture – and to compare two such records.
 *
 * The comparison is the heart of these tests. It does not ask whether a handful of chosen
 * words moved: it goes through *everything* that was on the page before an edit and demands
 * that it is either exactly where it was or exactly as much lower as the edit says, and that
 * it is still read in the same order. What is left over must be the new text, to the letter.
 */
abstract class FlowTestBase : PdfTestBase() {

    /** Makes a paragraph of body text about three lines longer. */
    protected val more = " The treasurer added a note about the accounts of the club, which were audited in March and " +
        "found to be in good order by the two members who had been asked to look at them."

    /** Something that is drawn on a page and is not text. */
    protected class Drawn(val kind: Int, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val box: Quad get() = Quad(left, top, right, top, right, bottom, left, bottom)
        val isPicture: Boolean get() = kind == 1 || kind == 2
        override fun toString(): String =
            String.format(Locale.US, "%s %.1f,%.1f–%.1f,%.1f", arrayOf("shape", "picture", "picture", "shading")[kind], left, top, right, bottom)
    }

    /** Where everything on a page is. */
    protected class Record(val words: List<Pair<String, Quad>>, val drawn: List<Drawn>, val paragraphs: List<String>)

    /** What a page draws besides text, read from the file itself with a fresh reader. */
    protected fun drawn(file: File, page: Int): List<Drawn> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            PageText.extract(doc.getPage(page), page, 0).graphics.map { Drawn(it.kind, it.left, it.top, it.right, it.bottom) }
        }
    }

    protected fun record(s: PdfSession, page: Int) = Record(s.wordBoxes(page), drawn(s.currentFile, page), s.paragraphTexts(page))

    /** The same from what the session itself holds of the page: quick, for tests that look at many pages. */
    protected fun recordFromMemory(s: PdfSession, page: Int) = Record(
        s.wordBoxes(page), s.graphicBoxes(page).map { Drawn(it[0].toInt(), it[1], it[2], it[3], it[4]) }, s.paragraphTexts(page),
    )

    protected fun show(q: Quad): String = String.format(Locale.US, "%.1f,%.1f–%.1f,%.1f", q.left, q.top, q.right, q.bottom)

    /** True for what stood wholly between two heights of the page (display space). */
    protected fun between(top: Float, bottom: Float): (Quad) -> Boolean = { it.top >= top && it.bottom <= bottom }

    /** The same, within a part of the page's width. */
    protected fun within(left: Float, top: Float, right: Float, bottom: Float): (Quad) -> Boolean =
        { it.left >= left && it.right <= right && it.top >= top && it.bottom <= bottom }

    protected val nothing: (Quad) -> Boolean = { false }

    protected fun movedArea(page: Int, left: Float, top: Float, right: Float, bottom: Float, down: Float): String =
        String.format(Locale.US, "%d:%.2f,%.2f,%.2f,%.2f:%.2f", page, left, top, right, bottom, down)

    /** For the cross check: what was in a box of [page] is now on page [to], moved by [dx], [dy] from where it stood. */
    protected fun carriedArea(page: Int, left: Float, top: Float, right: Float, bottom: Float, to: Int, dx: Float, dy: Float): String =
        String.format(Locale.US, "%d:%.2f,%.2f,%.2f,%.2f:%d:%.2f,%.2f", page, left, top, right, bottom, to, dx, dy)

    private fun near(a: Quad, b: Quad, down: Float, tolerance: Float): Boolean =
        abs(a.left - b.left) <= tolerance && abs(a.right - b.right) <= tolerance &&
            abs(a.top - b.top - down) <= tolerance && abs(a.bottom - b.bottom - down) <= tolerance

    /**
     * Compares a page with what it was before a paragraph was edited. Every word outside that
     * paragraph, and everything that is drawn, must be where it was – or lower by [down]
     * points where [moves] says so of the place it had – and the words must be read in the
     * order they were read in before.
     *
     * @param edited the paragraph as it was before the edit; null when no paragraph is left out
     * @param stretches for lines and shapes: true when only the lower end is to be lower by [down]
     * @return the words that are new on the page, in the order they are read
     */
    protected fun assertFlowed(
        before: Record, after: Record, edited: ParagraphInfo?, down: Float,
        moves: (Quad) -> Boolean, stretches: (Drawn) -> Boolean = { false },
    ): List<String> {
        val used = BooleanArray(after.words.size)
        var last = -1
        var movedWords = 0
        for ((word, box) in before.words) {
            val cx = (box.left + box.right) / 2
            val cy = (box.top + box.bottom) / 2
            if (edited != null && edited.quads.any { it.contains(cx, cy) }) continue
            val d = if (moves(box)) down else 0f
            if (d != 0f) movedWords++
            var found = -1
            for (i in after.words.indices) {
                if (!used[i] && after.words[i].first == word && near(after.words[i].second, box, d, 0.05f)) {
                    found = i
                    break
                }
            }
            if (found < 0) {
                fail("'$word' at ${show(box)} should be " + (if (d == 0f) "where it was" else "$d lower") +
                    "; it is at " + after.words.filter { it.first == word }.map { show(it.second) })
            }
            used[found] = true
            if (found < last) fail("'$word' at ${show(box)} is read earlier than what was read before it")
            last = found
        }
        if (down != 0f && moves !== nothing) assertTrue("no word was expected to move: the test asks nothing", movedWords > 0)

        assertEquals("number of things drawn: ${after.drawn}", before.drawn.size, after.drawn.size)
        val taken = BooleanArray(after.drawn.size)
        for (g in before.drawn) {
            val stretched = stretches(g)
            val goes = !stretched && moves(g.box)
            val top = if (goes) g.top + down else g.top
            val bottom = if (goes || stretched) g.bottom + down else g.bottom
            val i = after.drawn.indices.firstOrNull {
                val a = after.drawn[it]
                !taken[it] && a.kind == g.kind && abs(a.left - g.left) <= 0.1f && abs(a.right - g.right) <= 0.1f &&
                    abs(a.top - top) <= 0.1f && abs(a.bottom - bottom) <= 0.1f
            }
            if (i == null) {
                fail("$g should be " + (if (goes) "$down lower" else if (stretched) "$down longer" else "where it was") + "; drawn now: ${after.drawn}")
            } else {
                taken[i] = true
            }
        }
        return after.words.filterIndexed { i, _ -> !used[i] }.map { it.first }
    }

    /**
     * The same question as [assertFlowed] where the test does not say what moves: every word
     * outside the edited paragraph and everything drawn is where it was, or lower by [down];
     * a line or shape may also have only its lower end lower by [down]. The words are read
     * in the order they were read in.
     *
     * @param wordsToo false when the new text may lie over other text (it did not fit and no
     *   room could be made), which muddles the words of both; only what is drawn is looked at then
     * @return the words that are new on the page, in the order they are read
     */
    protected fun assertMovedOrStayed(
        label: String, before: Record, after: Record, edited: ParagraphInfo?, down: Float, wordsToo: Boolean = true,
    ): List<String> {
        val used = BooleanArray(after.words.size)
        if (wordsToo) {
            var last = -1
            for ((word, box) in before.words) {
                val cx = (box.left + box.right) / 2
                val cy = (box.top + box.bottom) / 2
                if (edited != null && edited.quads.any { it.contains(cx, cy) }) continue
                var found = -1
                for (i in last + 1 until after.words.size) {
                    val a = after.words[i]
                    if (!used[i] && a.first == word && (near(a.second, box, 0f, 0.05f) || (down != 0f && near(a.second, box, down, 0.05f)))) {
                        found = i
                        break
                    }
                }
                if (found < 0) {
                    fail("$label: '$word' at ${show(box)} should be where it was or $down lower, and read after what was read before it" +
                        "; it is at " + after.words.filter { it.first == word }.map { show(it.second) })
                }
                used[found] = true
                last = found
            }
        }
        assertEquals("$label: number of things drawn", before.drawn.size, after.drawn.size)
        val taken = BooleanArray(after.drawn.size)
        for (g in before.drawn) {
            val i = after.drawn.indices.firstOrNull {
                val a = after.drawn[it]
                !taken[it] && a.kind == g.kind && abs(a.left - g.left) <= 0.1f && abs(a.right - g.right) <= 0.1f &&
                    ((abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom) <= 0.1f) ||
                        (abs(a.top - g.top - down) <= 0.1f && abs(a.bottom - g.bottom - down) <= 0.1f) ||
                        (g.kind == 0 && abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom - down) <= 0.1f))
            }
            if (i == null) fail("$label: $g should be where it was, $down lower or $down longer; drawn now: ${after.drawn}") else taken[i] = true
        }
        return after.words.filterIndexed { i, _ -> !used[i] }.map { it.first }
    }

    /** What became of one page in an edit that went beyond the page of its paragraph; see [assertFlowedAcross]. */
    protected class PageOutcome(
        /** The words that are new on the page, in the order they are read. */
        val newWords: List<String>,
        /** How many of the words the page had stayed where they were, moved down the page, went on to a page behind it. */
        val stayed: Int, val moved: Int, val left: Int,
        /** How far those that moved down moved; 0 when none did. */
        val down: Float,
        /**
         * Where those that left stand on the page they went to – the first of them, where they
         * went to more than one –, measured from where they stood on this one; NaN when none left.
         */
        val dx: Float, val dy: Float,
        /** The same counts for what is drawn; [drawnStretched] are lines and shapes whose lower end alone moved. */
        val drawnStayed: Int, val drawnMoved: Int, val drawnStretched: Int, val drawnLeft: Int,
        /** How many words, and how many things drawn, came to this page from a page before it. */
        val cameIn: Int = 0, val drawnIn: Int = 0,
        /** Where what came in stands, measured from where it stood on the page it is from; NaN when nothing came in. */
        val inDx: Float = Float.NaN, val inDy: Float = Float.NaN,
    ) {
        override fun toString(): String = String.format(
            Locale.US, "words %d stayed, %d moved %.2f, %d left by %.2f, %.2f, %d came in by %.2f, %.2f; " +
                "drawn %d stayed, %d moved, %d stretched, %d left, %d came in; new %s",
            stayed, moved, down, left, dx, dy, cameIn, inDx, inDy, drawnStayed, drawnMoved, drawnStretched, drawnLeft, drawnIn, newWords,
        )
    }

    /**
     * Pairs of numbers that should mostly be the same pair, the ones that are there most
     * often first. Where several are there equally often – text that repeats itself gives
     * more than one answer to "where did this line go" – the one with the smallest second
     * number comes first: the shortest way down a page, the highest place on the next.
     */
    private fun ranked(values: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        val counts = HashMap<Long, Int>()
        val sample = HashMap<Long, Pair<Float, Float>>()
        for (v in values) {
            val key = (Math.round(v.first * 10f).toLong() shl 32) xor (Math.round(v.second * 10f).toLong() and 0xFFFFFFFFL)
            counts[key] = (counts[key] ?: 0) + 1
            if (key !in sample) sample[key] = v
        }
        return counts.keys.sortedWith(compareBy({ -counts.getValue(it) }, { sample.getValue(it).second })).map { sample.getValue(it) }
    }

    private fun commonest(values: List<Pair<Float, Float>>): Pair<Float, Float>? = ranked(values).firstOrNull()

    private fun sameSize(a: Quad, b: Quad): Boolean =
        abs((a.right - a.left) - (b.right - b.left)) <= 0.05f && abs((a.bottom - a.top) - (b.bottom - b.top)) <= 0.05f

    private fun displaced(a: Quad, b: Quad, dx: Float, dy: Float): Boolean =
        abs(a.left - b.left - dx) <= 0.05f && abs(a.right - b.right - dx) <= 0.05f &&
            abs(a.top - b.top - dy) <= 0.05f && abs(a.bottom - b.bottom - dy) <= 0.05f

    /**
     * Compares pages that follow each other with what they were before a paragraph on the
     * first of them was edited – for edits that go beyond their page. As [assertFlowed], it
     * goes through *everything* the pages had and demands of every word outside the edited
     * paragraph, and of everything drawn, that it is
     *  - where it was, or
     *  - lower on its page, by one distance for all of a page that moved, or
     *  - on the next page, and there moved by one and the same distance, measured from where
     *    it stood, for all that went there.
     *
     * Where pages were added, what left the last page that was there may be on any of them:
     * the first of it on the first, what follows on the next, and so on, each page's share
     * moved by one distance.
     *
     * Nothing is told what moves: that follows from the pages. What is found is returned, so
     * that a test can say what it expected. Also demanded: the words a page had are still
     * read in their order, those that came in from the page before in theirs, with nothing of
     * the page's own read between them; and nothing is drawn that was not drawn before.
     *
     * @param before the pages as they were, the page of the edited paragraph first
     * @param after the same pages as they are – and behind them the pages that were added
     * @param edited the paragraph as it was before the edit
     * @param down how far things moved on the first page, as the edit says
     * @return what became of each page of [after]
     */
    protected fun assertFlowedAcross(
        label: String, before: List<Record>, after: List<Record>, edited: ParagraphInfo?, down: Float,
    ): List<PageOutcome> {
        assertTrue("$label: ${before.size} pages before, ${after.size} after", after.size >= before.size)
        val own = 1
        val incoming = 2
        val kind = after.map { IntArray(it.words.size) }
        val taken = after.map { BooleanArray(it.drawn.size) }
        val stayed = IntArray(after.size)
        val moved = IntArray(after.size)
        val left = IntArray(after.size)
        val downs = FloatArray(after.size)
        val dxs = FloatArray(after.size) { Float.NaN }
        val dys = FloatArray(after.size) { Float.NaN }
        val drawnStayed = IntArray(after.size)
        val drawnMoved = IntArray(after.size)
        val drawnStretched = IntArray(after.size)
        val drawnLeft = IntArray(after.size)
        val cameIn = IntArray(after.size)
        val drawnIn = IntArray(after.size)
        val inDx = FloatArray(after.size) { Float.NaN }
        val inDy = FloatArray(after.size) { Float.NaN }

        for (k in before.indices) {
            val on = "$label, page ${k + 1} of those changed"
            val words = before[k].words.filter { (_, box) ->
                val cx = (box.left + box.right) / 2
                val cy = (box.top + box.bottom) / 2
                !(k == 0 && edited != null && edited.quads.any { it.contains(cx, cy) })
            }
            val same = after[k].words
            // where what leaves this page may be: on the next – or, from the last page that was there, on any that was added
            val targets = if (k == before.size - 1) (k + 1 until after.size).toList() else listOf(k + 1)

            // How far things moved down this page: said for the first, to be found for the others.
            var d = down
            if (k > 0) {
                val votes = ArrayList<Pair<Float, Float>>()
                for (strict in listOf(true, false)) {
                    if (votes.isNotEmpty()) break
                    for ((word, box) in words) {
                        if (strict && same.any { it.first == word && near(it.second, box, 0f, 0.05f) }) continue
                        for (a in same) {
                            if (a.first == word && abs(a.second.left - box.left) <= 0.05f && abs(a.second.right - box.right) <= 0.05f &&
                                a.second.top - box.top > 0.05f && sameSize(a.second, box)
                            ) {
                                votes.add(0f to a.second.top - box.top)
                            }
                        }
                    }
                }
                d = commonest(votes)?.second ?: 0f
            }
            downs[k] = d

            // The words the page had, in their order: where they were, or lower.
            var last = -1
            val gone = ArrayList<Pair<String, Quad>>()
            for ((word, box) in words) {
                var found = -1
                var lower = false
                for (i in last + 1 until same.size) {
                    if (kind[k][i] != 0 || same[i].first != word) continue
                    if (near(same[i].second, box, 0f, 0.05f)) {
                        found = i
                        break
                    }
                    if (d != 0f && near(same[i].second, box, d, 0.05f)) {
                        found = i
                        lower = true
                        break
                    }
                }
                if (found < 0) {
                    gone.add(word to box)
                } else {
                    kind[k][found] = own
                    last = found
                    if (lower) moved[k]++ else stayed[k]++
                }
            }

            // Those that are not there any more are on the page behind – or, where pages were
            // added, on those: the first of them on the first, and so on –, on each all moved alike.
            val offsets = HashMap<Int, Pair<Float, Float>>()
            var rest: List<Pair<String, Quad>> = gone
            for (t in targets) {
                if (rest.isEmpty()) break
                val there = after[t].words
                val votes = ArrayList<Pair<Float, Float>>()
                for ((word, box) in rest) for (a in there) {
                    if (a.first == word && sameSize(a.second, box)) votes.add(a.second.left - box.left to a.second.top - box.top)
                }
                // as many of them, in order, as stand on this page moved alike; of the ways they may have moved, the one that explains most
                var best: Pair<Float, Float>? = null
                var bestFound: List<Int> = emptyList()
                for (offset in ranked(votes).take(4)) {
                    val found = ArrayList<Int>()
                    var lastThere = -1
                    for ((word, box) in rest) {
                        var at = -1
                        for (i in lastThere + 1 until there.size) {
                            if (kind[t][i] == 0 && there[i].first == word && displaced(there[i].second, box, offset.first, offset.second)) {
                                at = i
                                break
                            }
                        }
                        if (at < 0) break
                        found.add(at)
                        lastThere = at
                    }
                    if (found.size > bestFound.size) {
                        best = offset
                        bestFound = found
                    }
                }
                if (best == null || bestFound.isEmpty()) continue
                for (i in bestFound) kind[t][i] = incoming
                offsets[t] = best
                cameIn[t] += bestFound.size
                inDx[t] = best.first
                inDy[t] = best.second
                if (dxs[k].isNaN()) {
                    dxs[k] = best.first
                    dys[k] = best.second
                }
                left[k] += bestFound.size
                rest = rest.drop(bestFound.size)
            }
            if (rest.isNotEmpty()) {
                val (word, box) = rest[0]
                fail("$on: '$word' at ${show(box)} should be where it was" + (if (d != 0f) ", $d lower" else "") +
                    (if (targets.isEmpty()) "" else " or on a page behind, moved like the others that went there and read after them") +
                    "; on its page it is at " + same.filter { it.first == word }.map { show(it.second) } +
                    targets.joinToString("") { t -> ", on page ${t + 1} of those changed at " + after[t].words.filter { it.first == word }.map { show(it.second) } } +
                    "; found for the pages behind: $offsets")
            }

            // What is drawn: the same question, without an order to go by. Which of the things
            // drawn now is which of those drawn before is settled for all of them together, so
            // that things that look alike (the lines of a table) cannot take each other's place.
            val drawn = before[k].drawn
            fun how(g: Drawn, a: Drawn): Int = when {
                a.kind != g.kind || abs(a.left - g.left) > 0.1f || abs(a.right - g.right) > 0.1f -> 0
                abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom) <= 0.1f -> 1
                d != 0f && abs(a.top - g.top - d) <= 0.1f && abs(a.bottom - g.bottom - d) <= 0.1f -> 2
                k == 0 && d != 0f && g.kind == 0 && abs(a.top - g.top) <= 0.1f && abs(a.bottom - g.bottom - d) <= 0.1f -> 3
                else -> 0
            }
            for (t in targets) {
                if (t in offsets) continue
                // only things that are drawn went to this page: where they went is to be found from them
                val votes = ArrayList<Pair<Float, Float>>()
                for (g in drawn) {
                    if (after[k].drawn.any { how(g, it) != 0 }) continue
                    for (a in after[t].drawn) {
                        if (a.kind == g.kind && abs((a.right - a.left) - (g.right - g.left)) <= 0.1f && abs((a.bottom - a.top) - (g.bottom - g.top)) <= 0.1f) {
                            votes.add(a.left - g.left to a.top - g.top)
                        }
                    }
                }
                commonest(votes)?.let {
                    offsets[t] = it
                    if (dxs[k].isNaN()) {
                        dxs[k] = it.first
                        dys[k] = it.second
                    }
                }
            }
            fun leaves(g: Drawn, a: Drawn, by: Pair<Float, Float>): Boolean = a.kind == g.kind &&
                abs(a.left - g.left - by.first) <= 0.1f && abs(a.right - g.right - by.first) <= 0.1f &&
                abs(a.top - g.top - by.second) <= 0.1f && abs(a.bottom - g.bottom - by.second) <= 0.1f
            // where a thing may be now: a page (of `after`) and its number among what that page draws
            val slots = ArrayList<IntArray>()
            for (j in after[k].drawn.indices) slots.add(intArrayOf(k, j))
            for (t in targets) for (j in after[t].drawn.indices) slots.add(intArrayOf(t, j))
            val candidates = drawn.map { g ->
                val list = ArrayList<Int>()
                for ((c, slot) in slots.withIndex()) {
                    if (taken[slot[0]][slot[1]]) continue
                    val a = after[slot[0]].drawn[slot[1]]
                    if (slot[0] == k) {
                        if (how(g, a) != 0) list.add(c)
                    } else {
                        val by = offsets[slot[0]] ?: continue
                        if (leaves(g, a, by)) list.add(c)
                    }
                }
                list
            }
            val holder = IntArray(slots.size) { -1 }
            fun place(g: Int, seen: BooleanArray): Boolean {
                for (c in candidates[g]) {
                    if (seen[c]) continue
                    seen[c] = true
                    if (holder[c] < 0 || place(holder[c], seen)) {
                        holder[c] = g
                        return true
                    }
                }
                return false
            }
            for (g in drawn.indices) {
                if (!place(g, BooleanArray(holder.size))) {
                    fail("$on: ${drawn[g]} should be where it was" + (if (d != 0f) ", $d lower" else "") +
                        (if (offsets.isNotEmpty()) " or on a page behind, moved by $offsets" else "") +
                        "; drawn now: ${after[k].drawn}" + targets.joinToString("") { t -> ", on page ${t + 1} of those changed: ${after[t].drawn}" })
                }
            }
            for (c in holder.indices) {
                val g = holder[c]
                if (g < 0) continue
                val slot = slots[c]
                taken[slot[0]][slot[1]] = true
                if (slot[0] == k) {
                    when (how(drawn[g], after[k].drawn[slot[1]])) {
                        1 -> drawnStayed[k]++
                        2 -> drawnMoved[k]++
                        else -> drawnStretched[k]++
                    }
                } else {
                    drawnLeft[k]++
                    drawnIn[slot[0]]++
                    if (inDx[slot[0]].isNaN()) offsets[slot[0]]?.let {
                        inDx[slot[0]] = it.first
                        inDy[slot[0]] = it.second
                    }
                }
            }
        }

        val out = ArrayList<PageOutcome>(after.size)
        for (k in after.indices) {
            val on = "$label, page ${k + 1} of those changed"
            for ((j, t) in taken[k].withIndex()) if (!t) fail("$on: ${after[k].drawn[j]} is drawn now and was not drawn before")
            // what came in is read in one piece
            val firstIn = kind[k].indexOfFirst { it == incoming }
            val lastIn = kind[k].indexOfLast { it == incoming }
            if (firstIn >= 0) {
                for (i in firstIn..lastIn) {
                    if (kind[k][i] == own) {
                        fail("$on: '${after[k].words[i].first}' at ${show(after[k].words[i].second)}, which the page had, is read among what came in from the page before")
                    }
                }
            }
            out.add(
                PageOutcome(
                    after[k].words.filterIndexed { i, _ -> kind[k][i] == 0 }.map { it.first },
                    stayed[k], moved[k], left[k], if (moved[k] > 0 || drawnMoved[k] > 0 || drawnStretched[k] > 0) downs[k] else 0f, dxs[k], dys[k],
                    drawnStayed[k], drawnMoved[k], drawnStretched[k], drawnLeft[k], cameIn[k], drawnIn[k], inDx[k], inDy[k],
                ),
            )
        }
        return out
    }

    /** An edit that went beyond the page of its paragraph, with all that is needed to judge it. */
    protected class Beyond(
        val result: ParagraphEditResult,
        /** Every page of the document as it was, and as it is. */
        val before: List<Record>, val after: List<Record>,
        /** What became of the pages, from the paragraph's own to the last that changed. */
        val pages: List<PageOutcome>,
    )

    /**
     * Replaces the text of [p] and looks at the whole document: the pages from the
     * paragraph's own to the last that the edit says it changed must show everything they
     * showed, where it was, lower, or on the next page; all other pages must be as they were;
     * and nothing that lies on the pages – links, fields – may be lost or be there twice.
     *
     * @param parted how many of the things that lie on the pages – a highlight over several
     *   lines, say – the end of a page parts: each of them is two afterwards, one on each page
     */
    protected fun editAcross(s: PdfSession, p: ParagraphInfo, text: String, label: String, parted: Int = 0): Beyond {
        val count = s.pageCount
        val before = (0 until count).map { record(s, it) }
        val lying = annotationCounts(s.currentFile, 0 until count)
        val depth = s.undoDepth
        val result = s.replaceParagraph(p, text)
        assertTrue(label, result.changed)
        assertEquals("$label: one edit, one step to undo", depth + 1, s.undoDepth)
        val grown = result.pagesAdded
        assertEquals("$label: pages", count + grown, s.pageCount)
        val first = p.pageIndex
        val last = result.lastPageChanged
        assertTrue("$label: last page changed $last", last >= first && last < s.pageCount)
        assertEquals("$label: pages are added from ${result.pageAdded} on", grown > 0, result.pageAdded >= 0)
        if (grown > 0) assertEquals("$label: the pages that are added are the last that change", last, result.pageAdded + grown - 1)
        val after = (0 until s.pageCount).map { record(s, it) }
        val pages = assertFlowedAcross(label, before.subList(first, last - grown + 1), after.subList(first, last + 1), p, result.movedBy)
        for (i in 0 until first) assertSamePage(before[i], after[i])
        for (i in last - grown + 1 until count) assertSamePage(before[i], after[i + grown])
        assertEquals("$label: what lies on the pages", lying.sum() + parted, annotationCounts(s.currentFile, 0 until s.pageCount).sum())
        for (i in first..last) assertFalse("$label: a block of moved content draws another one on page $i", flowBlocks(s.currentFile, i).second)
        return Beyond(result, before, after, pages)
    }

    /** The words of a page that stood between two heights of it, in the order they are read. */
    protected fun wordsBetween(page: Record, top: Float, bottom: Float): List<Pair<String, Quad>> =
        page.words.filter { it.second.top >= top && it.second.bottom <= bottom }

    protected fun textOf(words: List<Pair<String, Quad>>): String = words.joinToString(" ") { it.first }

    /** Undoes the last edit and demands the document to be what it was, to the very file. */
    protected fun assertUndone(s: PdfSession, original: File, before: List<Record>) {
        assertEquals(EditKind.PARAGRAPH_EDITED, s.undo()!!.kind)
        assertSame(original, s.currentFile)
        assertEquals(before.size, s.pageCount)
        for (i in before.indices) assertSamePage(before[i], record(s, i))
        assertFalse(s.canUndo)
    }

    /** Two records of the same page that must not differ at all. */
    protected fun assertSamePage(expected: Record, actual: Record) {
        assertEquals(expected.paragraphs, actual.paragraphs)
        assertEquals(emptyList<String>(), assertFlowed(expected, actual, null, 0f, nothing))
    }

    /** The words of a text as a page would give them. */
    protected fun wordsOf(text: String): List<String> = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

    /** The boxes of the links on a page (display space); for pages that are not turned. */
    protected fun linkBoxes(file: File, page: Int): List<Quad> = annotationBoxes(file, page, "Link")

    /** The boxes of everything of one kind that lies on a page – "Link", "Widget", "Highlight" – in the order of the file. */
    protected fun annotationBoxes(file: File, page: Int, kind: String): List<Quad> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val height = p.mediaBox.height
            p.annotations.filter { it.subtype == kind }.map {
                val r = it.rectangle
                Quad(r.lowerLeftX, height - r.upperRightY, r.upperRightX, height - r.upperRightY,
                    r.upperRightX, height - r.lowerLeftY, r.lowerLeftX, height - r.lowerLeftY)
            }
        }
    }

    /** How many things lie on each of [pages] – links, fields, highlights, notes –, read from the file itself. */
    protected fun annotationCounts(file: File, pages: IntRange): List<Int> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc -> pages.map { doc.getPage(it).annotations.size } }
    }

    /**
     * How a page's content is built after moves: the number of blocks of moved content that
     * the page draws, and whether a block of moved content draws another one. (It must not:
     * however often text is moved, the page stays one level deep.)
     */
    protected fun flowBlocks(file: File, page: Int): Pair<Int, Boolean> {
        if (!PDFBoxResourceLoader.isReady()) PDFBoxResourceLoader.init(context)
        return PDDocument.load(file).use { doc ->
            val p = doc.getPage(page)
            val content = p.contents?.use { String(it.readBytes(), Charsets.ISO_8859_1) } ?: ""
            val blocks = Regex("/LSPFlow\\d*\\s+BMC").findAll(content).count()
            var nested = false
            val forms = p.resources?.cosObject?.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            if (forms != null) {
                for (key in forms.keySet()) {
                    val stream = forms.getDictionaryObject(key) as? COSStream ?: continue
                    if (stream.getNameAsString(COSName.SUBTYPE) != "Form") continue
                    val text = stream.createInputStream().use { String(it.readBytes(), Charsets.ISO_8859_1) }
                    if (text.contains("/LSPFlow")) nested = true
                }
            }
            Pair(blocks, nested)
        }
    }

    protected fun sameBytes(a: File, b: File): Boolean = a.readBytes().contentEquals(b.readBytes())
}
