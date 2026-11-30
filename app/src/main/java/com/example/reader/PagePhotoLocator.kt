package com.example.reader

import kotlin.math.abs

/**
 * Finds where a photographed page of a printed book begins in an audiobook's sentence map.
 *
 * Plain Kotlin (no Android), so it can be tested on its own: [PagePhoto] reads the photo with ML Kit
 * and hands the lines here.
 *
 * 1. **Lines:** bare page numbers, the running head (a short first line set apart from the text) and small
 *    print at the foot (notes) are dropped. When the photo shows both pages of an open book, the page
 *    nearest the middle of the photo is used.
 * 2. **Words:** the page's words, with words broken over lines joined again.
 * 3. **Anchors:** runs of four words that occur only once in the book (three when four find too little).
 *    The anchors that agree on one place in the book, the most of them, win; ties go to the place nearest
 *    the current listening place.
 * 4. **Page start:** from the first anchor back towards the top of the page, word by word (an OCR slip or
 *    a missing word is allowed). The first word reached is the top of the page.
 * 5. **Sentence:** the one holding that word. A sentence that began on the page before is played from its
 *    beginning.
 */
object PagePhotoLocator {

    /** One line of text found in the photo, with its box in the photo's pixels. */
    data class Line(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val height get() = bottom - top
        val centerX get() = (left + right) / 2
    }

    /**
     * Where the page begins.
     * [sentence] is the map's sentence to play from; [wordInSentence] is how far into it the page's first
     * word is (above 0: the sentence began on the page before). [confidence] is 0–1.
     */
    data class Result(val sentence: Int, val wordInSentence: Int, val anchors: Int, val confidence: Double, val pageWords: List<String>)

    /** The words of a map, indexed once per map: every word with its sentence. */
    class BookIndex(texts: Array<String>) {
        val words: Array<String>
        val sentenceOf: IntArray
        val offsetInSentence: IntArray
        private val grams4 = HashMap<String, Any>()   // Int (one place) or MutableList<Int>
        private val grams3 = HashMap<String, Any>()

        init {
            val w = ArrayList<String>(texts.size * 18); val s = ArrayList<Int>(texts.size * 18); val o = ArrayList<Int>(texts.size * 18)
            for ((i, t) in texts.withIndex()) {
                val parts = normalize(t).split(' ').filter { it.isNotEmpty() }
                for ((k, p) in parts.withIndex()) { w += p; s += i; o += k }
            }
            words = w.toTypedArray(); sentenceOf = s.toIntArray(); offsetInSentence = o.toIntArray()
            for (i in 0..words.size - 3) {
                add(grams3, gram(words, i, 3), i)
                if (i <= words.size - 4) add(grams4, gram(words, i, 4), i)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun add(m: HashMap<String, Any>, k: String, i: Int) {
            when (val v = m[k]) {
                null -> m[k] = i
                is Int -> m[k] = mutableListOf(v, i)
                else -> { val l = v as MutableList<Int>; if (l.size < 8) l += i }
            }
        }

        /** The places a run of [n] words occurs; empty when it does not, or occurs too often to help. */
        @Suppress("UNCHECKED_CAST")
        fun places(g: String, n: Int): List<Int> = when (val v = (if (n == 4) grams4 else grams3)[g]) {
            null -> emptyList()
            is Int -> listOf(v)
            else -> (v as List<Int>).takeIf { it.size < 8 } ?: emptyList()
        }
    }

    fun normalize(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun gram(w: Array<String>, i: Int, n: Int): String { val b = StringBuilder(); for (k in i until i + n) { if (k > i) b.append(' '); b.append(w[k]) }; return b.toString() }

    // ---------- 1. Lines ----------

    /** The page's lines, top to bottom, without page numbers, the running head or the notes at the foot. */
    fun pageLines(all: List<Line>, imageWidth: Float): List<Line> {
        var lines = all.filter { normalize(it.text).isNotEmpty() }
        if (lines.isEmpty()) return lines
        lines = oneColumn(lines, imageWidth)
        lines = lines.sortedBy { it.top }
        // Bare page numbers (arabic or roman), anywhere.
        lines = lines.filterNot { isPageNumber(it.text) }
        if (lines.size < 4) return lines
        val heights = lines.map { it.height }.sorted()
        val medianHeight = heights[heights.size / 2]
        val gaps = lines.zipWithNext { a, b -> b.top - a.bottom }.sorted()
        val medianGap = gaps[gaps.size / 2].coerceAtLeast(medianHeight * 0.15f)
        // The running head: a short first line with a wider gap below it than between the lines of text.
        val first = lines[0]; val second = lines[1]
        if (wordCount(first.text) <= 8 && second.top - first.bottom > medianGap + medianHeight * 0.6f) lines = lines.drop(1)
        // Notes at the foot: from the first line, in the lower third, set apart and in smaller print, to the end.
        val pageTop = lines.first().top; val pageBottom = lines.last().bottom
        for (i in 1 until lines.size) {
            val l = lines[i]
            if (l.top < pageTop + (pageBottom - pageTop) * 0.66f) continue
            val apart = l.top - lines[i - 1].bottom > medianGap + medianHeight * 0.5f
            val small = lines.drop(i).map { it.height }.average() < medianHeight * 0.85f
            if (apart && small) { lines = lines.take(i); break }
        }
        return lines
    }

    private fun wordCount(s: String) = normalize(s).split(' ').count { it.isNotEmpty() }

    private fun isPageNumber(s: String): Boolean {
        val t = s.trim().trim('—', '–', '-', '·', ' ', '.', '[', ']', '(', ')')
        return t.isNotEmpty() && (t.all { it.isDigit() } && t.length <= 4 || t.lowercase().matches(Regex("[ivxlc]{1,7}")))
    }

    /**
     * Both pages of an open book in one photo: they are split where no line crosses, and the page whose
     * middle is nearest the middle of the photo is kept (the one being pointed at).
     */
    private fun oneColumn(lines: List<Line>, imageWidth: Float): List<Line> {
        val minX = lines.minOf { it.left }; val maxX = lines.maxOf { it.right }
        val span = maxX - minX
        if (span <= 0f) return lines
        var bestCut = -1f; var bestScore = 0
        val steps = 40
        for (s in (steps * 3 / 10)..(steps * 7 / 10)) {
            val x = minX + span * s / steps
            if (lines.any { it.left < x && it.right > x }) continue
            val leftN = lines.count { it.right <= x }; val rightN = lines.size - leftN
            if (leftN < 4 || rightN < 4) continue
            val score = minOf(leftN, rightN)
            if (score > bestScore) { bestScore = score; bestCut = x }
        }
        if (bestCut < 0) return lines
        val left = lines.filter { it.right <= bestCut }; val right = lines.filter { it.left >= bestCut }
        val mid = if (imageWidth > 0) imageWidth / 2 else (minX + maxX) / 2
        fun middle(l: List<Line>) = (l.minOf { it.left } + l.maxOf { it.right }) / 2
        return if (abs(middle(left) - mid) <= abs(middle(right) - mid)) left else right
    }

    // ---------- 2. Words ----------

    /** The page's words in reading order; a word broken with a hyphen at a line end is joined again. */
    fun pageWords(lines: List<Line>): List<String> {
        val out = ArrayList<String>()
        var carry = ""
        for (l in lines) {
            val raw = l.text.trim()
            val broken = raw.endsWith("-") || raw.endsWith("‐") || raw.endsWith("¬")
            val ws = normalize(raw).split(' ').filter { it.isNotEmpty() }.toMutableList()
            if (carry.isNotEmpty()) { if (ws.isNotEmpty() && ws[0][0].isLowerCase()) ws[0] = carry + ws[0] else ws.add(0, carry); carry = "" }
            if (broken && ws.isNotEmpty()) carry = ws.removeAt(ws.size - 1)
            out += ws
        }
        if (carry.isNotEmpty()) out += carry
        return out
    }

    // ---------- 3–5. Place ----------

    /**
     * Where [lines] (the photo's lines) begin in [book]. [near] is the sentence being listened to now,
     * which settles a tie between two places. Null when the page is not in the book.
     */
    fun locate(book: BookIndex, lines: List<Line>, imageWidth: Float, near: Int = -1): Result? {
        val pw = pageWords(pageLines(lines, imageWidth))
        if (pw.size < 6) return null
        var anchors = anchors(book, pw, 4)
        if (anchors.size < 3) anchors = anchors + anchors(book, pw, 3)
        if (anchors.isEmpty()) return null

        // The anchors that agree on one place (the book's words minus the page's, give or take 40 words).
        val sorted = anchors.sortedBy { it.second - it.first }
        var best: List<Pair<Int, Int>> = emptyList(); var bestKey = Double.NEGATIVE_INFINITY
        var j = 0
        for (i in sorted.indices) {
            val d = sorted[i].second - sorted[i].first
            while (sorted[j].second - sorted[j].first < d - 40) j++
            var k = i
            while (k + 1 < sorted.size && sorted[k + 1].second - sorted[k + 1].first <= d) k++
            val group = sorted.subList(j, k + 1).distinctBy { it.first }
            val nearPenalty = if (near >= 0) abs(book.sentenceOf[sorted[i].second] - near) / 1e7 else 0.0
            val key = group.size - nearPenalty
            if (key > bestKey) { bestKey = key; best = group }
        }
        val needed = if (anchors.size >= 3) 2 else 1
        if (best.size < needed) return null

        // From the first anchor back to the top of the page.
        val first = best.minByOrNull { it.first }!!
        var p = first.first; var m = first.second
        var topM = m
        while (p > 0 && m > 0) {
            when {
                same(pw[p - 1], book.words[m - 1]) -> { p--; m--; topM = m }
                p >= 2 && same(pw[p - 2], book.words[m - 1]) -> { p -= 2; m--; topM = m }      // an extra word in the photo
                m >= 2 && same(pw[p - 1], book.words[m - 2]) -> { p--; m -= 2; topM = m }      // a word OCR missed
                p >= 2 && m >= 2 && same(pw[p - 2], book.words[m - 2]) -> { p -= 2; m -= 2; topM = m } // one word misread
                else -> break
            }
        }
        val possible = (pw.size - 3).coerceAtLeast(1)
        val confidence = (best.size.toDouble() / possible * 2).coerceIn(0.0, 1.0)
        return Result(book.sentenceOf[topM], book.offsetInSentence[topM], best.size, confidence, pw)
    }

    private fun anchors(book: BookIndex, pw: List<String>, n: Int): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        val arr = pw.toTypedArray()
        for (i in 0..pw.size - n) {
            val pl = book.places(gram(arr, i, n), n)
            if (pl.size in 1..3) pl.forEach { out += i to it }
        }
        return out
    }

    /** The same word, allowing one wrong letter in a longer word (an OCR slip). */
    fun same(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length < 4 || b.length < 4 || abs(a.length - b.length) > 1) return false
        return editDistance(a, b) <= 1
    }

    private fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (k in 1..b.length) cur[k] = minOf(prev[k] + 1, cur[k - 1] + 1, prev[k - 1] + if (a[i - 1] == b[k - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
}
