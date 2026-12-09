package io.github.legacylive88.simplepdfs.pdfcore.internal

import io.github.legacylive88.simplepdfs.pdfcore.Quad
import kotlin.math.max
import kotlin.math.min

/**
 * Keeps what is marked on the words of a paragraph on those words when the paragraph is
 * written anew.
 *
 * A highlight, an underline and a link are boxes that lie on a page; nothing ties them to
 * the words under them. When a paragraph is edited, its words are set anew – a few of them
 * other words, most of them the same words in other places: further along the line, on the
 * next line, on the next page. Left where they were, the boxes would mark whatever stands
 * there now. So for each box this finds the letters it lay on, finds those letters in the
 * new text, and says where they stand ([rewritten]); [AnnotationFlow] gives the annotation
 * its new boxes.
 *
 * ## Which words are the same
 * The old text and the new are compared word by word: the longest run of words that both
 * have, in the same order, are the words that stayed. (A word is the same word with a comma
 * behind it or without, and with a capital letter or without: "costs" is "Costs," – what
 * changed there is not the word.) The others were taken out, put in, or – where some were
 * taken out and some put in at the same place – put in their stead. What was marked follows
 * from that, as it does in a word processor:
 *  - a word that stayed keeps its mark, wherever it stands now;
 *  - words put in between marked words are marked: the mark ran from the one to the other,
 *    and still does;
 *  - words put in in front of the first marked word or behind the last are not marked;
 *  - words put in the stead of marked words are marked. Where several words were replaced by
 *    others and only some of them were marked, each new word is taken to stand for its share
 *    of the old ones, in their order, and is marked when at least half of that share was:
 *    one word in the stead of two marked words and a third is marked, one word in the stead
 *    of a whole sentence that had a marked word in it is not;
 *  - a mark whose words are all gone is gone ([AnnotationFlow.Rewritten.pieces] is empty).
 *
 * ## What is a mark on this paragraph
 * A box that covers letters of the paragraph (their middles) and no letter of anything else.
 * A box that also covers other text – one highlight across two cells of a table, a link
 * around a whole block – is not tied to this paragraph's words alone and is left as it is.
 *
 * One instance serves one edit. It only reads; nothing is looked at before the first box is
 * asked about.
 */
internal class WordMarks(
    /** The page as it was before the edit, and the paragraph that was edited. */
    private val pt: PageText,
    private val p: TextParagraph,
    /** The new text as it was set, and the lines it was broken into. */
    private val newText: String,
    private val lines: List<TextLayout.Line>,
    /** The width of a character at size 1 in the fonts the new text was set in. */
    private val measure: (Int) -> Float,
    /** Where line `i` of the new text stands; null for a line that was not written. */
    private val placeOf: (Int) -> Place?,
) : AnnotationFlow.Follows {

    /** Where a line of the new text stands. */
    class Place(
        /** The page it stands on, when that is not the paragraph's own. */
        @JvmField val to: AnnotationFlow.Destination?,
        /** How the paragraph is set there. */
        @JvmField val plan: ParagraphEditor.Plan,
        /** The line's baseline, measured as [ParagraphEditor.Plan.firstBaseline] is. */
        @JvmField val baseline: Float,
        /** The size of the type. */
        @JvmField val size: Float,
    )

    /** A letter of the paragraph as it was: which characters of its text it is, and where it stood along its line. */
    private class Letter(@JvmField val from: Int, @JvmField var to: Int, @JvmField val u0: Float, @JvmField val u1: Float)

    /** What a box covers of the paragraph as it was, and how it lay on the lines. */
    private class Cover(
        @JvmField val from: Int, @JvmField val to: Int,
        /** Its top and bottom, measured from the baseline of the line it lay on (the first and the last, where there were several). */
        @JvmField val rise: Float, @JvmField val drop: Float,
        /** How far it reached beyond the letters at either end. */
        @JvmField val padLeft: Float, @JvmField val padRight: Float,
    )

    /** The words of a text: where each begins and ends in it. */
    private class Words(text: String) {
        @JvmField val starts: IntArray
        @JvmField val ends: IntArray

        init {
            val s = ArrayList<Int>()
            val e = ArrayList<Int>()
            var i = 0
            while (i < text.length) {
                while (i < text.length && separates(text[i])) i++
                if (i >= text.length) break
                s.add(i)
                while (i < text.length && !separates(text[i])) i++
                e.add(i)
            }
            starts = s.toIntArray()
            ends = e.toIntArray()
        }

        val count: Int get() = starts.size

        /** The word that holds the character at [pos]; -1 when that is not in a word. */
        fun at(pos: Int): Int {
            var lo = 0
            var hi = starts.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                when {
                    pos < starts[mid] -> hi = mid - 1
                    pos >= ends[mid] -> lo = mid + 1
                    else -> return mid
                }
            }
            return -1
        }
    }

    /** Both texts, read once. */
    private class Reading(
        /** For each line of the paragraph as it was, its letters. */
        @JvmField val letters: List<List<Letter>>,
        @JvmField val oldText: String,
        @JvmField val old: Words,
        @JvmField val now: Words,
        /** For each old word, the new word it is; -1 for a word that is gone. */
        @JvmField val match: IntArray,
        /** For each character of the new text, the line it stands on (-1 for what is between words) and where on it. */
        @JvmField val lineOf: IntArray,
        @JvmField val u0: FloatArray,
        @JvmField val u1: FloatArray,
    )

    private val reading: Reading? by lazy { read() }

    /** What moves on the page is another's to say (see [ParagraphFlow]); this only knows the paragraph. */
    override fun where(left: Float, top: Float, right: Float, bottom: Float): AnnotationFlow.Destination? = null

    override fun rewritten(boxes: List<Quad>): AnnotationFlow.Rewritten? {
        val r = reading ?: return null
        val on = BooleanArray(boxes.size)
        val ranges = ArrayList<IntArray>()
        var rise = 0f
        var drop = 0f
        var padLeft = 0f
        var padRight = 0f
        for ((q, box) in boxes.withIndex()) {
            val cover = covered(r, box) ?: continue
            on[q] = true
            ranges.add(intArrayOf(cover.from, cover.to))
            rise += cover.rise
            drop += cover.drop
            padLeft += cover.padLeft
            padRight += cover.padRight
        }
        if (ranges.isEmpty()) return null
        rise /= ranges.size
        drop /= ranges.size
        padLeft /= ranges.size
        padRight /= ranges.size

        // Boxes on lines that follow each other are one stretch of text: joined, so that it is
        // marked as one where its lines break elsewhere now.
        ranges.sortBy { it[0] }
        val stretches = ArrayList<IntArray>()
        for (range in ranges) {
            val last = stretches.lastOrNull()
            if (last != null && (range[0] <= last[1] || r.oldText.substring(last[1], range[0]).isBlank())) {
                last[1] = max(last[1], range[1])
            } else {
                stretches.add(range)
            }
        }

        val pieces = ArrayList<AnnotationFlow.Placed>()
        for (stretch in stretches) {
            val found = mapped(r, stretch[0], stretch[1]) ?: continue
            var line = -1
            var u0 = 0f
            var u1 = 0f
            fun put() {
                if (line < 0) return
                val place = placeOf(line) ?: return
                val scale = place.size / place.plan.fontSize
                pieces.add(
                    AnnotationFlow.Placed(
                        place.to,
                        place.plan.frame.quad(u0 - padLeft * scale, u1 + padRight * scale, place.baseline + rise * scale, place.baseline + drop * scale),
                    ),
                )
            }
            for (k in found[0] until found[1]) {
                val n = r.lineOf[k]
                if (n < 0) continue
                if (n != line) {
                    put()
                    line = n
                    u0 = r.u0[k]
                    u1 = r.u1[k]
                } else {
                    u0 = min(u0, r.u0[k])
                    u1 = max(u1, r.u1[k])
                }
            }
            put()
        }
        return AnnotationFlow.Rewritten(on, pieces)
    }

    // ---------------------------------------------------------------------------------------------
    // The paragraph as it was
    // ---------------------------------------------------------------------------------------------

    private fun lies(box: FrameBox, line: TextLine): Boolean {
        val overlap = min(box.v1, line.bottom) - max(box.v0, line.top)
        return overlap > 0f && overlap >= 0.5f * min(box.height, line.bottom - line.top)
    }

    /** What [box] covers of the paragraph; null when it covers none of its letters, or letters of other text as well. */
    private fun covered(r: Reading, box: Quad): Cover? {
        var from = Int.MAX_VALUE
        var to = -1
        var rise = 0f
        var drop = 0f
        var padLeft = 0f
        var padRight = 0f
        var first = true
        for ((n, line) in p.lines.withIndex()) {
            val b = FrameBox.of(line.frame, box)
            if (!lies(b, line)) continue
            var u0 = Float.MAX_VALUE
            var u1 = -Float.MAX_VALUE
            for (letter in r.letters[n]) {
                val middle = (letter.u0 + letter.u1) / 2f
                if (middle < b.u0 || middle > b.u1) continue
                u0 = min(u0, letter.u0)
                u1 = max(u1, letter.u1)
                // (The hyphen of a word that was parted at the end of the line is on the page
                // and not in the text: the box reached over it, and it is no letter to follow.)
                if (letter.from >= letter.to) continue
                from = min(from, letter.from)
                to = max(to, letter.to)
            }
            if (u1 < u0) continue
            if (first) {
                first = false
                rise = b.v0 - line.v
                padLeft = max(0f, u0 - b.u0)
            }
            drop = b.v1 - line.v
            padRight = max(0f, b.u1 - u1)
        }
        if (to < 0) return null
        for (line in pt.layout.lines) {
            if (line.paragraph == p.index || line.words.isEmpty()) continue
            val b = FrameBox.of(line.frame, box)
            if (!lies(b, line)) continue
            for (word in line.words) for (i in word.first..word.last) {
                val g = line.glyphs[i]
                if (g.duplicate || g.text.isBlank()) continue
                val middle = line.glyphU(g) + g.width / 2f
                if (middle >= b.u0 && middle <= b.u1) return null
            }
        }
        // (a box drawn to the edge of the column was not drawn around its words)
        val most = PAD * p.lines[0].size
        return Cover(from, to, rise, drop, min(padLeft, most), min(padRight, most))
    }

    private fun read(): Reading? {
        // --- the letters of the paragraph as it was, and which characters of its text they are ---
        // (the text is put together as LayoutAnalyzer.joinLines does it)
        val text = StringBuilder()
        val letters = ArrayList<List<Letter>>(p.lines.size)
        var lastLetter: Letter? = null
        for (line in p.lines) {
            val own = ArrayList<Letter>()
            letters.add(own)
            val words = line.text
            if (words.isEmpty()) continue
            if (words != words.trim()) return null
            var at: Int
            if (text.isEmpty()) {
                at = 0
            } else {
                val n = text.length
                if (n >= 2 && text[n - 1] == '-' && text[n - 2].isLetter() && words[0].isLowerCase()) {
                    // a word parted at the end of the line: its hyphen is not in the text
                    text.setLength(n - 1)
                    lastLetter?.let { it.to = max(it.from, it.to - 1) }
                    at = n - 1
                } else {
                    text.append(' ')
                    at = n + 1
                }
            }
            for ((k, word) in line.words.withIndex()) {
                if (k > 0) at++
                for (i in word.first..word.last) {
                    val g = line.glyphs[i]
                    if (g.duplicate || g.text.isEmpty() || g.text.isBlank()) continue
                    val u = line.glyphU(g)
                    val letter = Letter(at, at + g.text.length, u, u + g.width)
                    own.add(letter)
                    lastLetter = letter
                    at += g.text.length
                }
            }
            text.append(words)
            if (at != text.length) return null
        }
        val oldText = text.toString()
        if (oldText != p.text) return null

        // --- where each character of the new text stands ---
        val lineOf = IntArray(newText.length) { -1 }
        val u0 = FloatArray(newText.length)
        val u1 = FloatArray(newText.length)
        val space = measure(' '.code)
        var at = 0
        for ((index, line) in lines.withIndex()) {
            if (line.words.isEmpty()) continue
            val place = placeOf(index)
            val size = place?.size ?: 0f
            var x = if (place != null) TextSetter.startOf(place.plan, line, index, size) else 0f
            val stretch = if (place != null) TextSetter.stretchOf(place.plan, line, index, size) else 0f
            for ((k, word) in line.words.withIndex()) {
                if (k > 0) x += space * size + stretch
                while (at < newText.length && separates(newText[at])) at++
                if (!newText.startsWith(word, at)) return null
                var i = 0
                while (i < word.length) {
                    val cp = word.codePointAt(i)
                    val n = Character.charCount(cp)
                    val w = measure(cp) * size
                    if (place != null) {
                        for (c in 0 until n) {
                            lineOf[at + i + c] = index
                            u0[at + i + c] = x
                            u1[at + i + c] = x + w
                        }
                    }
                    x += w
                    i += n
                }
                at += word.length
            }
        }

        // --- which words are the same ---
        val old = Words(oldText)
        val now = Words(newText)
        val ids = HashMap<String, Int>()
        val a = IntArray(old.count) { ids.getOrPut(core(oldText, old.starts[it], old.ends[it])) { ids.size } }
        val b = IntArray(now.count) { ids.getOrPut(core(newText, now.starts[it], now.ends[it])) { ids.size } }
        return Reading(letters, oldText, old, now, paired(a, b), lineOf, u0, u1)
    }

    // ---------------------------------------------------------------------------------------------
    // From the old text to the new
    // ---------------------------------------------------------------------------------------------

    /**
     * Where what was the characters [from] until [to] of the old text is in the new: from
     * which character until which. Null when it is gone.
     */
    private fun mapped(r: Reading, from: Int, to: Int): IntArray? {
        val first = r.old.at(from)
        val last = r.old.at(to - 1)
        if (first < 0 || last < 0) return null
        // how far into its word it began, and how far into its word it went
        val begun = from - r.old.starts[first]
        val gone = to - r.old.starts[last]

        val start: Int
        var j = r.match[first]
        if (j >= 0) {
            start = r.now.starts[j] + into(r, first, j, begun, false)
        } else {
            // It began among words that are gone: with those of the words in their stead that
            // are marked – or, where none is, with the word after them, if it went that far.
            val gap = gap(r, first)
            val share = share(gap, first - gap[0], min(last + 1, gap[1]) - gap[0])
            start = when {
                share != null -> r.now.starts[share[0]]
                last < gap[1] -> return null
                else -> r.now.starts[gap[3]]
            }
        }

        val end: Int
        j = r.match[last]
        if (j >= 0) {
            end = r.now.starts[j] + into(r, last, j, gone, true)
        } else {
            // It ended among words that are gone: likewise, or with the word before them.
            val gap = gap(r, last)
            val share = share(gap, max(first, gap[0]) - gap[0], last + 1 - gap[0])
            end = when {
                share != null -> r.now.ends[share[1] - 1]
                first >= gap[0] -> return null
                else -> r.now.ends[gap[2] - 1]
            }
        }
        return if (start < end) intArrayOf(start, end) else null
    }

    /**
     * Which of the new words that stand in the place of old ones ([gap]) are marked, when of
     * the old ones those from [from] until [to] (counted within the gap) were: from which
     * until which, or null when none is. Each new word stands for its share of the old ones,
     * in their order, and is marked when at least half of that share was.
     */
    private fun share(gap: IntArray, from: Int, to: Int): IntArray? {
        val were = gap[1] - gap[0]
        val are = gap[3] - gap[2]
        var first = -1
        var end = -1
        for (k in 0 until are) {
            val lo = k.toDouble() * were / are
            val hi = (k + 1).toDouble() * were / are
            val marked = min(hi, to.toDouble()) - max(lo, from.toDouble())
            if (marked >= 0.5 * (hi - lo) - 1e-9) {
                if (first < 0) first = k
                end = k + 1
            }
        }
        return if (first < 0) null else intArrayOf(gap[2] + first, gap[2] + end)
    }

    /**
     * Where in new word [j] the place is that was [offset] characters into old word [i]:
     * where a mark began in it or – [end] – how far a mark went into it.
     *
     * They are the same word. Where they are not spelt the same to the letter, their letters
     * still are, and the place is counted from those; what stands in front of the letters or
     * behind them (a bracket, a comma) is marked in the new word when it was in the old. So a
     * comma put behind the last marked word is put in beside the mark and not into it, as a
     * word there would be, and a marked full stop that is a comma now is marked.
     */
    private fun into(r: Reading, i: Int, j: Int, offset: Int, end: Boolean): Int {
        if (alike(r, i, j)) return offset
        val whole = r.old.ends[i] - r.old.starts[i]
        val length = r.now.ends[j] - r.now.starts[j]
        val was = letters(r.oldText, r.old.starts[i], r.old.ends[i])
        val now = letters(newText, r.now.starts[j], r.now.ends[j])
        // (capitals and small letters are not always as many characters)
        val same = was[1] - was[0] == now[1] - now[0]
        return if (!end) {
            when {
                offset == 0 -> if (was[0] > 0) 0 else now[0]
                offset <= was[0] -> max(0, now[0] - (was[0] - offset))
                offset < was[1] -> if (same) now[0] + (offset - was[0]) else min(now[0] + (offset - was[0]), now[1] - 1)
                else -> min(now[1] + (offset - was[1]), length)
            }
        } else {
            when {
                offset >= whole -> if (was[1] < whole) length else now[1]
                offset > was[1] -> min(now[1] + (offset - was[1]), length)
                offset == was[1] -> now[1]
                offset > was[0] -> if (same) now[0] + (offset - was[0]) else min(now[0] + (offset - was[0]), now[1])
                else -> min(offset, now[0])
            }
        }
    }

    /** Whether old word [i] and new word [j] are spelt the same, to the letter. */
    private fun alike(r: Reading, i: Int, j: Int): Boolean {
        val length = r.old.ends[i] - r.old.starts[i]
        return length == r.now.ends[j] - r.now.starts[j] && r.oldText.regionMatches(r.old.starts[i], newText, r.now.starts[j], length)
    }

    /**
     * Around old word [i], which is not in the new text: the old words it stands among that
     * are not either (from the first until the second number), and the new words that stand
     * in their place (from the third until the fourth; none when they were only taken out).
     */
    private fun gap(r: Reading, i: Int): IntArray {
        var a = i
        while (a > 0 && r.match[a - 1] < 0) a--
        var b = i + 1
        while (b < r.match.size && r.match[b] < 0) b++
        val c = if (a > 0) r.match[a - 1] + 1 else 0
        val d = if (b < r.match.size) r.match[b] else r.now.count
        return intArrayOf(a, b, c, d)
    }

    companion object {
        /** How far beyond its words a box may reach at either end and still be drawn so afterwards, in sizes of the type. */
        private const val PAD = 0.5f

        /** Up to this many pairs of words are compared one by one; beyond that only what the texts begin and end with alike. */
        private const val MOST_PAIRS = 2_000_000L

        private fun separates(c: Char): Boolean = c == ' ' || c == '\n'

        /**
         * What makes the characters [from] until [to] of [text] the word they are: its
         * letters and figures, without what stands in front of them or behind them (a
         * bracket, a full stop) and without regard to capitals. All of it for something that
         * has no letter or figure (a dash, a bullet).
         */
        fun core(text: String, from: Int, to: Int): String {
            val own = letters(text, from, to)
            val word = text.substring(from + own[0], from + own[1])
            return if (own[0] == 0 && own[1] == to - from && !word.any { it.isLetterOrDigit() }) word else word.lowercase()
        }

        /**
         * Where the letters and figures of the word that is the characters [from] until [to]
         * of [text] begin and end, counted from the beginning of the word; all of it for
         * something that has none.
         */
        fun letters(text: String, from: Int, to: Int): IntArray {
            var a = from
            var b = to
            while (a < b && !text[a].isLetterOrDigit()) a++
            while (b > a && !text[b - 1].isLetterOrDigit()) b--
            return if (a == b) intArrayOf(0, to - from) else intArrayOf(a - from, b - from)
        }

        /**
         * For each of [a], the place in [b] of the one it is the same as, or -1: the longest
         * pairing there is that keeps the order of both.
         */
        fun paired(a: IntArray, b: IntArray): IntArray {
            val out = IntArray(a.size) { -1 }
            // What both begin with and what both end with is paired as it stands; that is
            // all of it but the place of the change, in nearly every edit.
            var head = 0
            while (head < a.size && head < b.size && a[head] == b[head]) {
                out[head] = head
                head++
            }
            var enda = a.size
            var endb = b.size
            while (enda > head && endb > head && a[enda - 1] == b[endb - 1]) {
                enda--
                endb--
                out[enda] = endb
            }
            val m = enda - head
            val n = endb - head
            if (m == 0 || n == 0 || m.toLong() * n > MOST_PAIRS) return out
            // best[i, j]: how many pairs there can be among what follows a[i] and b[j]
            val width = n + 1
            val best = IntArray((m + 1) * width)
            for (i in m - 1 downTo 0) {
                for (j in n - 1 downTo 0) {
                    best[i * width + j] = if (a[head + i] == b[head + j]) {
                        best[(i + 1) * width + j + 1] + 1
                    } else {
                        max(best[(i + 1) * width + j], best[i * width + j + 1])
                    }
                }
            }
            var i = 0
            var j = 0
            while (i < m && j < n) {
                when {
                    a[head + i] == b[head + j] -> {
                        out[head + i] = head + j
                        i++
                        j++
                    }
                    best[(i + 1) * width + j] >= best[i * width + j + 1] -> i++
                    else -> j++
                }
            }
            return out
        }
    }
}
