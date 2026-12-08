package io.github.legacylive88.simplepdfs

import io.github.legacylive88.simplepdfs.doc.PageRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a reader may type into "Only these pages", and what a copy of some pages is called. */
class PageRangeTest {

    @Test
    fun twoPageNumbersInOrderWithinTheDocumentAreARange() {
        assertEquals(0..0, PageRange.parse("1", "1", 1))
        assertEquals(2..4, PageRange.parse("3", "5", 12))
        assertEquals(0..11, PageRange.parse("1", "12", 12))
        assertEquals(11..11, PageRange.parse("12", "12", 12))
        assertEquals("spaces around a number do not matter", 2..4, PageRange.parse(" 3 ", "5\n", 12))
        assertEquals("leading zeros do not matter", 2..4, PageRange.parse("003", "05", 12))
        assertEquals("digits of other scripts are digits", 2..4, PageRange.parse("\u0663", "\u0665", 12))
    }

    @Test
    fun anythingElseIsNotARange() {
        val wrong = listOf(
            "" to "3", "3" to "", " " to " ",
            "0" to "3", "4" to "3", "3" to "13", "13" to "13",
            "-1" to "3", "+1" to "3", "1.5" to "3", "1,5" to "3", "one" to "3", "1 2" to "3", "1-2" to "3",
            "99999999999" to "3", "1" to "99999999999",
        )
        for ((from, to) in wrong) assertNull("'$from' to '$to'", PageRange.parse(from, to, 12))
        assertNull("a document without pages has no ranges", PageRange.parse("1", "1", 0))
    }

    @Test
    fun aCopyIsNamedAfterTheDocumentAndThePagesItHolds() {
        assertEquals("report (copy).pdf", PageRange.copyName("report.pdf", null))
        assertEquals("report (page 3).pdf", PageRange.copyName("report.pdf", 2..2))
        assertEquals("report (pages 3-5).pdf", PageRange.copyName("report.pdf", 2..4))
        assertEquals("report (pages 1-2).pdf", PageRange.copyName("report.PDF", 0..1))
        assertEquals("a.b (copy).pdf", PageRange.copyName("a.b.pdf", null))
        assertEquals("notes (copy).pdf", PageRange.copyName("notes", null))
        assertEquals("document (copy).pdf", PageRange.copyName("", null))
        assertEquals("document (page 1).pdf", PageRange.copyName("   ", 0..0))
    }
}
