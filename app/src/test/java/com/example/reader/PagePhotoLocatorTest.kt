package com.example.reader

import com.example.reader.PagePhotoLocator.Line
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Start from a photo of the page": finding a photographed page in a sync map's sentences. Plain JVM. */
class PagePhotoLocatorTest {

    // A made-up book: ordinary small words mixed with rarer ones, as in real prose.
    private val common = "the a of and to in it was he she that his her with as on for at by had not but they".split(' ')
    private fun book(seed: Long, sentences: Int): Array<String> {
        val r = java.util.Random(seed)
        val syl = listOf("mar", "gin", "lo", "ve", "tra", "son", "del", "ka", "ri", "bel", "mon", "ta", "fer", "ul", "gra", "ne", "pos", "di", "sel", "an")
        fun rare() = (1..(2 + r.nextInt(2))).joinToString("") { syl[r.nextInt(syl.size)] }
        return Array(sentences) {
            val n = 8 + r.nextInt(18)
            val ws = (0 until n).map { if (r.nextInt(5) < 2) common[r.nextInt(common.size)] else rare() }
            ws.joinToString(" ").replaceFirstChar { it.uppercase() } + "."
        }
    }

    private val text = book(7, 2500)
    private val index = PagePhotoLocator.BookIndex(text)

    /** The page as a photo's lines: [words] set in lines of ten, 40 px high, from [x]. */
    private fun page(words: List<String>, x: Float = 100f, top: Float = 200f, lineH: Float = 40f, gap: Float = 14f): MutableList<Line> =
        words.chunked(10).mapIndexed { i, ws -> val y = top + i * (lineH + gap); Line(ws.joinToString(" "), x, y, x + 900f, y + lineH) }.toMutableList()

    /** The book's words from sentence [s], word [w] on, [n] of them (as printed, with capitals and stops). */
    private fun printed(s: Int, w: Int, n: Int): List<String> = text.drop(s).flatMap { it.split(' ') }.drop(w).take(n)

    @Test
    fun pageStartingMidSentence_playsThatSentenceFromItsStart() {
        val r = PagePhotoLocator.locate(index, page(printed(1200, 5, 260)), 1100f)
        assertNotNull(r); r!!
        assertEquals(1200, r.sentence)
        assertEquals(5, r.wordInSentence)
    }

    @Test
    fun pageStartingWithASentence() {
        val r = PagePhotoLocator.locate(index, page(printed(800, 0, 260)), 1100f)!!
        assertEquals(800, r.sentence)
        assertEquals(0, r.wordInSentence)
    }

    @Test
    fun runningHeadPageNumberFootnotesAndOcrSlips_areHandled() {
        val words = printed(1500, 3, 250).toMutableList()
        words[0] = words[0].replace('e', 'c').replace('a', 'o')    // the first word misread
        words.removeAt(20)                                         // a word OCR missed
        words[40] = words[40] + "-"; words.add(41, "x")            // a broken word (joined again below)
        val lines = page(words)
        lines.add(0, Line("THE MADE-UP BOOK", 400f, 100f, 700f, 130f))           // running head, set apart
        lines.add(Line("143", 500f, lines.last().bottom + 80f, 540f, lines.last().bottom + 110f))
        val foot = lines.last().bottom + 60f
        lines.add(Line("1 See the note on the margins of the previous edition", 100f, foot, 800f, foot + 28f))
        val r = PagePhotoLocator.locate(index, lines.shuffled(java.util.Random(3)), 1100f)!!
        assertEquals(1500, r.sentence)
    }

    @Test
    fun twoPagesInOnePhoto_thePageInTheMiddleIsUsed() {
        val left = page(printed(300, 0, 200), x = 50f)
        val right = page(printed(1900, 2, 200), x = 1050f).map { it.copy(left = it.left, right = it.left + 650f) }
        val leftNarrow = left.map { it.copy(right = it.left + 650f) }
        // The photo is centred on the right-hand page.
        val r = PagePhotoLocator.locate(index, leftNarrow + right, imageWidth = 2700f)!!
        assertEquals(1900, r.sentence)
    }

    @Test
    fun aPageFromAnotherBook_isNotFound() {
        val other = book(99, 300)
        val words = other.drop(100).flatMap { it.split(' ') }.take(250)
        assertNull(PagePhotoLocator.locate(index, page(words), 1100f))
    }

    @Test
    fun tooLittleText_isNotFound() {
        assertNull(PagePhotoLocator.locate(index, page(printed(100, 0, 4)), 1100f))
    }

    @Test
    fun brokenWordsAreJoined() {
        val ws = PagePhotoLocator.pageWords(listOf(Line("it was a mar-", 0f, 0f, 1f, 1f), Line("gin note", 0f, 2f, 1f, 3f)))
        assertEquals(listOf("it", "was", "a", "margin", "note"), ws)
    }

    @Test
    fun oneSlipIsTheSameWord() {
        assertTrue(PagePhotoLocator.same("margin", "rnargin".drop(1).let { "m$it" }))
        assertTrue(PagePhotoLocator.same("houses", "houscs"))
        assertTrue(!PagePhotoLocator.same("the", "tho"))
    }
}
