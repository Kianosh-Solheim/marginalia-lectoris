package com.example.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhysicalBooksTest {
    private fun line(text: String, top: Float, h: Float = 0.02f, left: Float = 0.2f, right: Float = 0.8f) =
        PageNumberFinder.Line(text, left, top, right, top + h)

    private fun body(from: Float = 0.12f, to: Float = 0.86f) =
        generateSequence(from) { it + 0.03f }.takeWhile { it < to }.map { line("Some ordinary line of printed text here", it) }.toList()

    @Test fun pageNumberAtTheFoot() {
        assertEquals("42", PageNumberFinder.find(body() + line("42", 0.92f, left = 0.48f, right = 0.52f)))
    }

    @Test fun pageNumberInRunningHead() {
        assertEquals("43", PageNumberFinder.find(listOf(line("CHAPTER TWO 43", 0.05f)) + body()))
        assertEquals("118", PageNumberFinder.find(listOf(line("118 THE REPUBLIC", 0.05f)) + body()))
    }

    @Test fun romanNumeralAlone() {
        assertEquals("xiv", PageNumberFinder.find(body() + line("xiv", 0.93f, left = 0.48f, right = 0.52f)))
    }

    @Test fun noNumberInTheMiddle() {
        val lines = listOf(line("Heading", 0.05f)) + body(0.12f, 0.5f) + line("42", 0.5f) + body(0.53f, 0.9f)
        assertEquals("", PageNumberFinder.find(lines))
    }

    @Test fun cleanLabels() {
        assertEquals("42", PhysicalBooks.cleanLabel(" 042. "))
        assertEquals("xiv", PhysicalBooks.cleanLabel("XIV"))
        assertEquals("", PhysicalBooks.cleanLabel("  – "))
    }

    @Test fun readingOrderAndSections() {
        fun p(id: String, n: String, t: Long) = PhysicalBooks.Page(id, n, t, 100, 150)
        val pages = PhysicalBooks.ordered(listOf(p("a", "43", 1), p("b", "", 2), p("c", "ix", 3), p("d", "42", 4), p("e", "100", 5)))
        assertEquals(listOf("c", "d", "a", "e", "b"), pages.map { it.id })
        val secs = PhysicalBooks.sectionsFor(pages)
        assertEquals(listOf(PageNumbering.Section(1, 9, true), PageNumbering.Section(2, 42, false), PageNumbering.Section(4, 100, false)), secs)
        assertEquals("43", PageNumbering.label(secs, 3))
        assertEquals("d", PhysicalBooks.samePage(pages, "42")?.id)
        assertNull(PhysicalBooks.samePage(pages, ""))
    }
}
