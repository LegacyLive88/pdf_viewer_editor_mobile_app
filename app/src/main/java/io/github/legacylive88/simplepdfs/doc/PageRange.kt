package io.github.legacylive88.simplepdfs.doc

/**
 * "Pages X to Y" of a document the way a reader types and reads it: page numbers start at 1
 * and both ends are included. The engine counts pages from 0, so this is where the two meet.
 */
object PageRange {

    /**
     * What was typed into the two fields of the "which pages" question.
     *
     * @return the pages as the engine counts them, or null when the two entries do not name
     *   pages of a document of [pageCount] pages with the first no further back than the second
     */
    fun parse(from: String, to: String, pageCount: Int): IntRange? {
        val first = number(from) ?: return null
        val last = number(to) ?: return null
        if (first < 1 || last < first || last > pageCount) return null
        return (first - 1)..(last - 1)
    }

    /** Digits only: no sign, no spaces inside, nothing a page number is not written with. */
    private fun number(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 9 || !trimmed.all { it.isDigit() }) return null
        return trimmed.toIntOrNull()
    }

    /**
     * File name to suggest for a copy of the document called [displayName].
     *
     * @param pages the pages the copy holds, or null for all of them
     */
    fun copyName(displayName: String, pages: IntRange?): String {
        val name = displayName.ifBlank { "document.pdf" }
        val stem = if (name.endsWith(".pdf", ignoreCase = true)) name.dropLast(4) else name
        val what = when {
            pages == null -> "copy"
            pages.first == pages.last -> "page ${pages.first + 1}"
            else -> "pages ${pages.first + 1}-${pages.last + 1}"
        }
        return "$stem ($what).pdf"
    }
}
