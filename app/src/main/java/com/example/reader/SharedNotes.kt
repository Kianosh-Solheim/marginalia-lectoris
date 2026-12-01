package com.example.reader

import android.content.Context
import com.example.data.local.DocumentEntity
import com.example.data.local.HighlightEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * One note, every edition: a book's PDF and its EPUB (made from it, or given its printed pages) share their
 * notes. The book's page map (.marginalia-pages.json: printed page ↔ PDF page ↔ place in the EPUB) says where
 * a note made in one edition stands in the other; the reader then finds its words there. The note itself is
 * not changed: it keeps the place in the edition it was made in.
 */
object SharedNotes {
    data class Page(val label: String, val pdfPage: Int?, val file: String)
    data class PageMap(val pdf: String, val epub: String, val pages: List<Page>)

    /** The notes as one edition shows them: with the other edition's notes placed in this one. */
    class View(val notes: List<HighlightEntity>, val hrefs: Map<Long, String>, val shared: Set<Long>) {
        companion object { val EMPTY = View(emptyList(), emptyMap(), emptySet()) }
    }

    private fun base(s: String) = s.substringBefore('#').substringAfterLast('/')

    fun parse(j: JSONObject): PageMap? {
        val pdf = j.optJSONObject("pdf")?.let { base(it.optString("name").ifBlank { it.optString("rel") }) }.orEmpty()
        val epub = j.optJSONObject("epub")?.let { base(it.optString("name").ifBlank { it.optString("rel") }) }.orEmpty()
        val arr = j.optJSONArray("pages") ?: return null
        if (pdf.isBlank() || epub.isBlank()) return null
        val pages = (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            val n = if (p.isNull("pdfPage")) null else p.optInt("pdfPage", 0).takeIf { it > 0 }
            Page(p.optString("label"), n, base(p.optString("href")))
        }
        return PageMap(pdf, epub, pages)
    }

    suspend fun load(ctx: Context, d: DocumentEntity): PageMap? = withContext(Dispatchers.IO) {
        runCatching {
            val f = ItemFiles.pageMap(ctx, d)
            if (f.isFile) parse(JSONObject(f.readText())) else null
        }.getOrNull()
    }

    private fun current(d: DocumentEntity) = File(d.filePath).name

    /** The other edition of the book open now: (its file name, "PDF" or "EPUB"), when the map links the two and it is there. */
    fun otherEdition(d: DocumentEntity, map: PageMap?): Pair<String, String>? {
        map ?: return null
        val here = current(d)
        val dir = File(d.filePath).parentFile ?: return null
        val other = when (here) { map.pdf -> map.epub to "EPUB"; map.epub -> map.pdf to "PDF"; else -> return null }
        return if (File(dir, other.first).isFile) other else null
    }

    /** "45", from "45", "45–46", "p. 45" or "pp. 45–46". */
    private fun firstLabel(s: String) = s.trim().removePrefix("pp.").removePrefix("p.").trim().split('–', '-', ',').first().trim()

    fun pdfPageFor(map: PageMap, label: String): Int? {
        val l = firstLabel(label); if (l.isBlank()) return null
        return map.pages.firstOrNull { it.label.equals(l, true) && it.pdfPage != null }?.pdfPage
    }

    fun labelFor(map: PageMap, pdfPage: Int): String? = map.pages.filter { it.pdfPage != null && it.pdfPage <= pdfPage }.maxByOrNull { it.pdfPage!! }?.label

    /** The notes for the edition open now: its own, and the other edition's placed in it (those that cannot be placed are left out). */
    fun view(ctx: Context, d: DocumentEntity, all: List<HighlightEntity>, map: PageMap?): View {
        val here = current(d)
        val linked = map != null && (here == map.pdf || here == map.epub)
        val out = ArrayList<HighlightEntity>(all.size); val hrefs = HashMap<Long, String>(); val shared = HashSet<Long>()
        for (h in all) {
            val made = ItemFiles.noteFile(ctx, d.id, h.id)
            if (made == null || made == here) { out += h; continue }
            if (!linked || map == null || (made != map.pdf && made != map.epub)) continue   // made in a file that is no edition of this one
            if (here == map.epub) {
                // made in the PDF: the chapter file its PDF page begins in; the words are looked for there
                val p = map.pages.filter { it.pdfPage != null && it.pdfPage <= h.pageNumber && it.file.isNotBlank() }.maxByOrNull { it.pdfPage!! } ?: continue
                hrefs[h.id] = p.file; shared += h.id
                out += if (h.printedPageLabel.isBlank()) h.copy(printedPageLabel = p.label) else h
            } else {
                // made in the EPUB: its printed page gives the PDF page; the words are looked for on it (and the next)
                val n = pdfPageFor(map, h.printedPageLabel.ifBlank { h.pageEquivalent }) ?: continue
                shared += h.id
                out += h.copy(pageNumber = n)
            }
        }
        return View(out, hrefs, shared)
    }

    /** A shared note edited in the other edition: what was changed, on the note as it was made (its own place kept). */
    fun restorePlace(edited: HighlightEntity, original: HighlightEntity?): HighlightEntity = original?.let {
        edited.copy(pageNumber = it.pageNumber, printedPageLabel = it.printedPageLabel, epubCfi = it.epubCfi, pageEquivalent = it.pageEquivalent,
            chapterTitle = it.chapterTitle, paragraphCitation = it.paragraphCitation)
    } ?: edited
}
