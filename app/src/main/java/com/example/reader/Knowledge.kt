package com.example.reader

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * Person, concept and freehand notes: plain Markdown files beside the Books and Articles folders,
 * ready for Obsidian.
 *
 *  - Authors/<Full Name>.md   one note per person (every author in the library gets one; so can
 *                             anyone you read about). Photos go in Authors/Photos, as WebP.
 *  - Concepts/<Concept>.md    one note per idea ("Democracy").
 *  - Notes/<Title>.md         freehand notes, not tied to a book; can later become a person or concept.
 *
 * The files are what counts. A note is: front matter (the details), then your own writing, then a
 * part the app keeps: an embedded Obsidian base (a ```base block, not a .base file) that lists the
 * person's works and the passages linked to them, or the passages linked to a concept. Everything
 * from the first heading of that part on ("## Works", "## Literature") is the app's; everything
 * above it is yours.
 *
 * Which passages belong to whom is kept in [KnowledgeLinks] and written into each highlight note's
 * front matter as `people:` and `concepts:` lists, so the bases find them in Obsidian as well.
 */
object Knowledge {
    enum class Kind(val key: String, val folder: String, val tail: String?) {
        PERSON("person", "Authors", "## Works"),
        CONCEPT("concept", "Concepts", "## Literature"),
        NOTE("note", "Notes", null);

        companion object {
            fun of(key: String): Kind = entries.firstOrNull { it.key.equals(key, true) } ?: throw IllegalArgumentException("Unknown kind: $key")
        }
    }

    /** The details kept in the front matter, in the order they are written. Lists are marked. */
    private val PERSON_FIELDS = listOf("first-name", "middle-name", "last-name", "photo", "born", "died", "nationality", "field", "contact", "website", "aliases", "tags")
    private val CONCEPT_FIELDS = listOf("aliases", "tags")
    private val NOTE_FIELDS = listOf("tags")
    private val LIST_FIELDS = setOf("aliases", "tags")
    private const val TYPE_KEY = "type"
    const val ID_KEY = "marginalia-entry"

    private fun fieldsOf(k: Kind) = when (k) { Kind.PERSON -> PERSON_FIELDS; Kind.CONCEPT -> CONCEPT_FIELDS; Kind.NOTE -> NOTE_FIELDS }

    class Entry(
        val kind: Kind,
        /** The file name without .md, which is also the title and what [[links]] point at. */
        val name: String,
        /** Every front-matter key, in file order: a String or a List<String>. Unknown keys are kept as they are. */
        val fields: LinkedHashMap<String, Any>,
        /** Your own writing (the body above the app's part). */
        val writing: String,
        /** The app's part of the body, as found (empty: write the standard one). */
        val tail: String,
        val modified: Long
    ) {
        fun str(k: String): String = (fields[k] as? String).orEmpty()
        @Suppress("UNCHECKED_CAST")
        fun list(k: String): List<String> = when (val v = fields[k]) { is List<*> -> v.mapNotNull { it?.toString() }.filter { it.isNotBlank() }; is String -> if (v.isBlank()) emptyList() else listOf(v); else -> emptyList() }
        /** Every name this note answers to: its title and its aliases. */
        fun names(): List<String> = listOf(name) + list("aliases")
    }

    // ------------------------------------------------------------------------------ files

    fun dir(root: File, k: Kind): File = File(root, k.folder)
    fun photosDir(root: File): File = File(dir(root, Kind.PERSON), "Photos")

    /** A title as a file name Obsidian accepts and links can point to. */
    fun fileName(title: String): String =
        title.replace(Regex("[\\\\/:*?\"<>|#^\\[\\]]+"), " ").replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ').take(140).ifBlank { "Untitled" }

    fun list(root: File): List<Entry> = Kind.entries.flatMap { k ->
        dir(root, k).listFiles { f -> f.isFile && f.name.endsWith(".md", true) && !f.name.startsWith(".") }.orEmpty()
            .mapNotNull { f -> runCatching { parse(k, f) }.getOrNull() }
    }

    fun read(root: File, k: Kind, name: String): Entry? = File(dir(root, k), fileName(name) + ".md").takeIf { it.isFile }?.let { parse(k, it) }

    fun file(root: File, k: Kind, name: String): File = File(dir(root, k), fileName(name) + ".md")

    fun parse(k: Kind, f: File): Entry {
        val (fm, body) = frontMatter(f.readText(Charsets.UTF_8))
        val marker = k.tail?.let { Regex("(?m)^" + Regex.escape(it) + "\\s*$").find(body) }
        val writing = if (marker != null) body.substring(0, marker.range.first) else body
        val tail = if (marker != null) body.substring(marker.range.first) else ""
        return Entry(k, f.name.removeSuffix(".md").removeSuffix(".MD"), fm, writing.trim('\n').trimEnd(), tail.trimEnd(), f.lastModified())
    }

    fun write(root: File, e: Entry): Entry {
        val f = file(root, e.kind, e.name)
        f.parentFile?.mkdirs()
        val text = render(e)
        if (!f.isFile || runCatching { f.readText(Charsets.UTF_8) }.getOrNull() != text) {
            val tmp = File(f.parentFile, "." + f.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(f)) { f.writeText(text, Charsets.UTF_8); tmp.delete() }
        }
        return parse(e.kind, f)
    }

    fun render(e: Entry): String {
        val sb = StringBuilder("---\n")
        val fm = LinkedHashMap<String, Any>()
        fm[TYPE_KEY] = e.kind.key
        // Known fields in their order (empty ones too, so they are there to fill in Obsidian), then the rest as found.
        fieldsOf(e.kind).forEach { k -> fm[k] = e.fields[k] ?: if (k in LIST_FIELDS) emptyList<String>() else "" }
        e.fields.forEach { (k, v) -> if (k !in fm && k != TYPE_KEY) fm[k] = v }
        fm.forEach { (k, v) ->
            when (v) {
                is List<*> -> {
                    val items = v.mapNotNull { it?.toString()?.trim() }.filter { it.isNotBlank() }
                    if (items.isEmpty()) sb.append(k).append(": []\n")
                    else { sb.append(k).append(":\n"); items.forEach { sb.append("  - ").append(yaml(it)).append('\n') } }
                }
                else -> { val s = v.toString().trim(); sb.append(k).append(':'); if (s.isNotEmpty()) sb.append(' ').append(yaml(s)); sb.append('\n') }
            }
        }
        sb.append("---\n\n")
        if (e.writing.isNotBlank()) sb.append(e.writing.trim('\n').trimEnd()).append("\n\n")
        val tail = e.tail.ifBlank { standardTail(e.kind) }
        if (tail.isNotBlank()) sb.append(tail.trimEnd()).append('\n')
        return sb.toString().trimEnd() + "\n"
    }

    /** A YAML scalar: plain when that is safe, otherwise in double quotes. Links are always quoted. */
    fun yaml(s: String): String {
        val plain = s.isNotEmpty() && !s.startsWith("[") && !s.startsWith("{") && !s.startsWith("\"") && !s.startsWith("'") &&
            !s.contains(": ") && !s.contains(" #") && !s.endsWith(":") && !Regex("^[-?!&*%@`|>]").containsMatchIn(s) &&
            !s.matches(Regex("(?i)true|false|yes|no|null|~|[-+]?[0-9.]+(e[0-9]+)?")) || s.matches(Regex("\\d{1,4}"))
        return if (plain && !s.contains('\n')) s else "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    }

    /** Front matter → keys (String or List<String>, quotes taken off, links kept as written) and the body. */
    fun frontMatter(text: String): Pair<LinkedHashMap<String, Any>, String> {
        val t = text.replace("\r\n", "\n")
        val out = LinkedHashMap<String, Any>()
        if (!t.startsWith("---\n")) return out to t
        val end = Regex("(?m)^---\\s*$").find(t, 4) ?: return out to t
        val head = t.substring(4, end.range.first)
        val body = t.substring((end.range.last + 1).coerceAtMost(t.length)).removePrefix("\n")
        var listKey: String? = null
        head.lines().forEach { line ->
            if (line.isBlank()) return@forEach
            val item = Regex("^\\s*-\\s+(.*)$|^\\s*-$").find(line)
            if (item != null && listKey != null) {
                @Suppress("UNCHECKED_CAST")
                (out[listKey!!] as? MutableList<String>)?.add(unquote(item.groupValues.getOrElse(1) { "" }))
                return@forEach
            }
            val kv = Regex("^([^:\\s][^:]*):\\s*(.*)$").find(line) ?: return@forEach
            val key = kv.groupValues[1].trim(); val v = kv.groupValues[2].trim()
            when {
                v.isEmpty() -> { listKey = key; out[key] = mutableListOf<String>() }
                v.startsWith("[") && v.endsWith("]") && !v.startsWith("[[") -> {
                    listKey = null
                    out[key] = v.substring(1, v.length - 1).split(',').map { unquote(it) }.filter { it.isNotBlank() }.toMutableList()
                }
                else -> { listKey = null; out[key] = unquote(v) }
            }
        }
        // A key with nothing under it is an empty text, not a list, unless it is a list field.
        out.keys.toList().forEach { k -> val v = out[k]; if (v is List<*> && v.isEmpty() && k !in LIST_FIELDS) out[k] = "" }
        return out to body
    }

    private fun unquote(v: String): String {
        var s = v.trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s = s.substring(1, s.length - 1).replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\")
        else if (s.length >= 2 && s.startsWith('\'') && s.endsWith('\'')) s = s.substring(1, s.length - 1).replace("''", "'")
        return s
    }

    /** "[[Name]]" or "[[Name|shown]]" → "Name"; anything else as it is. */
    fun linkTarget(v: String): String = v.trim().removePrefix("[[").removeSuffix("]]").substringBefore('|').substringBefore('#').trim()

    // ------------------------------------------------------------------------------ the app's part

    /**
     * The embedded bases. In Obsidian `this` is the note the base sits in, so the same block works in
     * every person or concept note.
     */
    fun standardTail(k: Kind): String = when (k) {
        Kind.PERSON -> """
## Works

```base
filters:
  and:
    - 'list(note["Author(s)"]).contains(this)'
    - 'category == "book" || category == "article"'
views:
  - type: table
    name: Table
    order:
      - year
      - book-title
      - Author(s)
      - category
    sort:
      - property: year
        direction: ASC
  - type: cards
    name: Covers
    image: note.Photo
    order:
      - book-title
      - year
      - Author(s)
    sort:
      - property: year
        direction: ASC
```

## Passages

```base
filters:
  and:
    - 'list(people).contains(this)'
views:
  - type: table
    name: Passages
    order:
      - file.name
      - quote
      - From Book
      - year
      - Locus
    groupBy:
      property: From Book
      direction: ASC
```
""".trimIndent()
        Kind.CONCEPT -> """
## Literature

```base
filters:
  and:
    - 'list(concepts).contains(this)'
views:
  - type: table
    name: By source
    order:
      - file.name
      - quote
      - Author(s)
      - year
      - From Book
      - Locus
    groupBy:
      property: From Book
      direction: ASC
  - type: table
    name: By year
    order:
      - year
      - file.name
      - quote
      - Author(s)
      - From Book
      - Locus
    sort:
      - property: year
        direction: ASC
```
""".trimIndent()
        Kind.NOTE -> ""
    }

    // ------------------------------------------------------------------------------ changes

    /** A new note; the title is made unique within its folder. */
    fun create(root: File, k: Kind, title: String, fields: Map<String, Any> = emptyMap(), writing: String = ""): Entry {
        val name = uniqueName(root, k, fileName(title))
        val fm = LinkedHashMap<String, Any>()
        if (k == Kind.PERSON) {
            val (first, middle, last) = splitName(name)
            fm["first-name"] = first; fm["middle-name"] = middle; fm["last-name"] = last
        }
        fields.forEach { (key, v) -> fm[key] = v }
        if (k != Kind.NOTE && fm["tags"] == null) fm["tags"] = listOf(k.key)
        return write(root, Entry(k, name, fm, writing, "", 0L))
    }

    private fun uniqueName(root: File, k: Kind, base: String): String {
        var name = base; var n = 2
        while (file(root, k, name).exists()) name = "$base ($n)".also { n++ }
        return name
    }

    /** Saves new details and/or writing (null leaves them); a changed title renames the file and the links to it. */
    fun update(root: File, k: Kind, name: String, title: String?, fields: Map<String, Any>?, writing: String?, links: KnowledgeLinks? = null): Entry {
        val e = read(root, k, name) ?: throw NoSuchElementException("No such note.")
        val fm = LinkedHashMap(e.fields)
        fields?.forEach { (key, v) -> if (key != TYPE_KEY) fm[key] = v }
        var newName = e.name
        if (title != null && fileName(title) != e.name) {
            newName = if (fileName(title).equals(e.name, true)) fileName(title) else uniqueName(root, k, fileName(title))
            val from = file(root, k, e.name); val to = file(root, k, newName)
            val tmp = File(from.parentFile, ".rename-" + System.nanoTime())
            if (!(from.renameTo(tmp) && tmp.renameTo(to))) throw IllegalStateException("Could not rename the note.")
            links?.rename(k, e.name, newName)
        }
        return write(root, Entry(k, newName, fm, writing ?: e.writing, e.tail, e.modified))
    }

    /** Moves a note to another kind (a freehand note becomes a person or a concept, and back). */
    fun convert(root: File, k: Kind, name: String, to: Kind, links: KnowledgeLinks? = null): Entry {
        if (k == to) return read(root, k, name) ?: throw NoSuchElementException("No such note.")
        val e = read(root, k, name) ?: throw NoSuchElementException("No such note.")
        val newName = uniqueName(root, to, e.name)
        val fm = LinkedHashMap(e.fields)
        if (to == Kind.PERSON && fm["last-name"] == null) { val (a, b, c) = splitName(newName); fm["first-name"] = a; fm["middle-name"] = b; fm["last-name"] = c }
        val tags = e.list("tags").filterNot { t -> Kind.entries.any { it.key.equals(t, true) } }
        fm["tags"] = if (to == Kind.NOTE) tags else tags + to.key
        // The freehand text stays yours; the app's part is the new kind's.
        val out = write(root, Entry(to, newName, fm, e.writing, "", 0L))
        file(root, k, e.name).delete()
        links?.rename(k, e.name, newName, to)
        return out
    }

    fun delete(root: File, k: Kind, name: String, links: KnowledgeLinks? = null) {
        val f = file(root, k, name)
        if (!f.isFile) throw NoSuchElementException("No such note.")
        f.delete()
        links?.forget(k, name)
    }

    // ------------------------------------------------------------------------------ people

    /** "Harry G. Frankfurt" → (Harry, G., Frankfurt); "Frankfurt, Harry G." the same. Particles stay with the last name. */
    fun splitName(full: String): Triple<String, String, String> {
        var s = full.trim().replace(Regex("\\s+"), " ")
        if (s.count { it == ',' } == 1) { val (a, b) = s.split(','); if (a.isNotBlank() && b.isNotBlank()) s = b.trim() + " " + a.trim() }
        val w = s.split(' ').filter { it.isNotBlank() }
        if (w.isEmpty()) return Triple("", "", "")
        if (w.size == 1) return Triple("", "", w[0])
        val particles = setOf("van", "von", "de", "der", "den", "du", "da", "di", "le", "la", "del", "della", "ter", "ten", "af", "al", "bin", "ibn")
        var lastStart = w.size - 1
        while (lastStart > 1 && w[lastStart - 1].lowercase(Locale.ROOT) in particles) lastStart--
        val suffix = Regex("(?i)^(jr\\.?|sr\\.?|ii|iii|iv)$")
        if (lastStart == w.size - 1 && w.size > 2 && suffix.matches(w.last())) lastStart = w.size - 2
        return Triple(w[0], w.subList(1, lastStart).joinToString(" "), w.subList(lastStart, w.size).joinToString(" "))
    }

    fun key(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** The person note a name belongs to: by title or alias, ignoring case, accents and punctuation. */
    fun findPerson(entries: List<Entry>, name: String): Entry? {
        val k = key(name); if (k.isBlank()) return null
        return entries.firstOrNull { it.kind == Kind.PERSON && it.names().any { n -> key(n) == k } }
    }

    /**
     * Makes sure every author in the library has a person note (the names exactly as the book notes
     * link to them). Returns how many were created. Notes you deleted are made again only if the
     * author is still in the library; that is what "one note per author" means.
     */
    fun ensureAuthors(root: File, authorNames: Collection<String>): Int {
        val existing = list(root).filter { it.kind == Kind.PERSON }.toMutableList()
        var made = 0
        authorNames.map { it.trim() }.filter { it.isNotBlank() && fileName(it) == it }.distinctBy { key(it) }.forEach { name ->
            if (findPerson(existing, name) != null) return@forEach
            if (file(root, Kind.PERSON, name).exists()) return@forEach
            runCatching { existing += create(root, Kind.PERSON, name); made++ }
        }
        return made
    }

    /**
     * [raw] (a list of names as stored: "A; B", "Last, First") with the person called [old] (or one
     * of [aliases]) renamed to [new]. Returns null when the person is not in it.
     */
    fun replaceName(raw: String, old: String, aliases: List<String>, new: String): String? {
        if (raw.isBlank()) return null
        val forms = (listOf(old) + aliases).filter { it.isNotBlank() }.flatMap { n ->
            val (f, m, l) = splitName(n)
            listOf(n, listOf(l, listOf(f, m).filter { it.isNotBlank() }.joinToString(" ")).filter { it.isNotBlank() }.joinToString(", "))
        }.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        for (form in forms) {
            val re = Regex("(?<![\\p{L}])" + Regex.escape(form) + "(?![\\p{L}])", RegexOption.IGNORE_CASE)
            if (re.containsMatchIn(raw)) return re.replace(raw, Regex.escapeReplacement(new))
        }
        return null
    }

    /** [[old]] and [[old|shown]] in a text → [[new]] / [[new|shown]]. Returns null when there is none. */
    fun relink(text: String, olds: List<String>, new: String): String? {
        if (!text.contains("[[")) return null
        val keys = olds.map { key(it) }.toSet()
        var changed = false
        val out = Regex("\\[\\[([^\\[\\]|#]+)((?:#[^\\[\\]|]*)?)(\\|[^\\[\\]]+)?\\]\\]").replace(text) { m ->
            if (key(m.groupValues[1]) in keys) { changed = true; "[[" + new + m.groupValues[2] + m.groupValues[3] + "]]" } else m.value
        }
        return if (changed) out else null
    }

    /** Every note's writing with links to [olds] pointed at [new]. Returns how many files changed. */
    fun relinkAll(root: File, olds: List<String>, new: String, dryRun: Boolean): Int {
        var n = 0
        list(root).forEach { e ->
            val w = relink(e.writing, olds, new) ?: return@forEach
            n++
            if (!dryRun) write(root, Entry(e.kind, e.name, e.fields, w, e.tail, e.modified))
        }
        return n
    }

    // ------------------------------------------------------------------------------ photos

    fun photoFile(root: File, e: Entry): File? {
        val v = linkTarget(e.str("photo")); if (v.isBlank()) return null
        if (v.startsWith("http", true)) return null
        return listOf(File(photosDir(root), v), File(dir(root, Kind.PERSON), v), File(root, v)).firstOrNull { it.isFile }
    }

    /** Saves a picture as the person's photo (Authors/Photos/<Name>.webp) and points the front matter at it. */
    @Suppress("UNUSED_PARAMETER")
    fun setPhoto(root: File, name: String, bytes: ByteArray, ext: String): Entry {
        val e = read(root, Kind.PERSON, name) ?: throw NoSuchElementException("No such person.")
        val webp = toWebp(bytes) ?: throw IllegalArgumentException("Could not read the picture.")
        photoFile(root, e)?.takeIf { it.parentFile?.canonicalPath == photosDir(root).canonicalPath }?.delete()
        val dir = photosDir(root).apply { mkdirs() }
        val f = File(dir, e.name + ".webp")
        f.writeBytes(webp)
        val fm = LinkedHashMap(e.fields); fm["photo"] = "[[" + f.name + "]]"
        return write(root, Entry(e.kind, e.name, fm, e.writing, e.tail, e.modified))
    }

    /** Any picture as WebP, at most 1200 px on its longest side (null if it cannot be read). */
    private fun toWebp(bytes: ByteArray): ByteArray? = runCatching {
        var b = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val max = maxOf(b.width, b.height)
        if (max > 1200) { val k = 1200f / max; b = android.graphics.Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true) }
        val out = java.io.ByteArrayOutputStream()
        @Suppress("DEPRECATION")
        val fmt = if (android.os.Build.VERSION.SDK_INT >= 30) android.graphics.Bitmap.CompressFormat.WEBP_LOSSY else android.graphics.Bitmap.CompressFormat.WEBP
        b.compress(fmt, 85, out)
        out.toByteArray()
    }.getOrNull()

    /** Turns the photos already saved in Authors/Photos in another format into WebP (once; quick when none are left). */
    fun photosToWebp(root: File) {
        val dir = photosDir(root)
        if (dir.listFiles { f -> f.isFile && !f.name.endsWith(".webp", true) }.isNullOrEmpty()) return
        dir(root, Kind.PERSON).listFiles { f -> f.isFile && f.name.endsWith(".md", true) }.orEmpty().forEach { md ->
            runCatching {
                val e = read(root, Kind.PERSON, md.name.removeSuffix(".md").removeSuffix(".MD")) ?: return@runCatching
                val f = photoFile(root, e) ?: return@runCatching
                if (f.extension.equals("webp", true) || f.parentFile?.canonicalPath != dir.canonicalPath) return@runCatching
                val webp = toWebp(f.readBytes()) ?: return@runCatching
                val nf = File(dir, f.nameWithoutExtension + ".webp")
                nf.writeBytes(webp)
                val fm = LinkedHashMap(e.fields); fm["photo"] = "[[" + nf.name + "]]"
                write(root, Entry(e.kind, e.name, fm, e.writing, e.tail, e.modified))
                f.delete()
            }
        }
    }

    // ------------------------------------------------------------------------------ JSON for the web view

    fun json(root: File, e: Entry): JSONObject = JSONObject()
        .put("kind", e.kind.key)
        .put("name", e.name)
        .put("writing", e.writing)
        .put("modified", e.modified)
        .put("photo", photoFile(root, e)?.let { it.lastModified() } ?: 0L)
        .put("photoUrl", e.str("photo").takeIf { it.startsWith("http", true) }.orEmpty())
        .put("fields", JSONObject().apply {
            e.fields.forEach { (k, v) -> put(k, if (v is List<*>) JSONArray(v.map { it.toString() }) else v.toString()) }
        })

    /** Field values from the web view: arrays become lists, the rest text. */
    fun fieldsFrom(o: JSONObject?): Map<String, Any>? {
        o ?: return null
        val out = LinkedHashMap<String, Any>()
        o.keys().forEach { k ->
            val v = o.opt(k)
            out[k] = if (v is JSONArray) (0 until v.length()).map { v.optString(it).trim() }.filter { it.isNotBlank() } else (v?.toString().orEmpty().let { if (it == "null") "" else it })
        }
        return out
    }
}

/**
 * Which highlights are linked to which person and concept notes. Kept by the highlight's uuid
 * (its id when it has none) so a backup restored with new ids still knows them.
 */
class KnowledgeLinks(private val file: File) {
    /** Changes whenever a link is added or removed, so the note files are rewritten. */
    val version = MutableStateFlow(0)
    private var data: JSONObject? = null

    private fun all(): JSONObject = data ?: runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject()).also { data = it }

    private fun save() {
        val d = all()
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp"); tmp.writeText(d.toString())
        if (!tmp.renameTo(file)) { file.writeText(d.toString()); tmp.delete() }
        version.value = version.value + 1
    }

    private fun field(k: Knowledge.Kind) = if (k == Knowledge.Kind.PERSON) "people" else "concepts"

    @Synchronized fun of(key: String): Pair<List<String>, List<String>> {
        val o = all().optJSONObject(key) ?: return emptyList<String>() to emptyList()
        fun l(n: String) = o.optJSONArray(n)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        return l("people") to l("concepts")
    }

    /** Links (or unlinks) one highlight and one note. */
    @Synchronized fun set(key: String, k: Knowledge.Kind, name: String, on: Boolean) {
        require(k != Knowledge.Kind.NOTE) { "Only person and concept notes take passages." }
        val d = all(); val o = d.optJSONObject(key) ?: JSONObject()
        val f = field(k)
        val list = o.optJSONArray(f)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty().toMutableList()
        list.removeAll { Knowledge.key(it) == Knowledge.key(name) }
        if (on) list += name
        if (list.isEmpty()) o.remove(f) else o.put(f, JSONArray(list))
        if (o.length() == 0) d.remove(key) else d.put(key, o)
        save()
    }

    @Synchronized fun rename(k: Knowledge.Kind, from: String, to: String, toKind: Knowledge.Kind = k) {
        if (k == Knowledge.Kind.NOTE && toKind == Knowledge.Kind.NOTE) return
        val d = all(); var changed = false
        d.keys().asSequence().toList().forEach { key ->
            val o = d.optJSONObject(key) ?: return@forEach
            if (k != Knowledge.Kind.NOTE) {
                val a = o.optJSONArray(field(k)) ?: return@forEach
                val list = (0 until a.length()).map { a.getString(it) }
                if (list.none { Knowledge.key(it) == Knowledge.key(from) }) return@forEach
                val rest = list.filter { Knowledge.key(it) != Knowledge.key(from) }
                if (rest.isEmpty()) o.remove(field(k)) else o.put(field(k), JSONArray(rest))
                if (toKind != Knowledge.Kind.NOTE) {
                    val t = o.optJSONArray(field(toKind))?.let { b -> (0 until b.length()).map { b.getString(it) } }.orEmpty()
                    o.put(field(toKind), JSONArray(t + to))
                }
                if (o.length() == 0) d.remove(key)
                changed = true
            }
        }
        if (changed) save()
    }

    @Synchronized fun forget(k: Knowledge.Kind, name: String) {
        if (k == Knowledge.Kind.NOTE) return
        val d = all(); var changed = false
        d.keys().asSequence().toList().forEach { key ->
            val o = d.optJSONObject(key) ?: return@forEach
            val a = o.optJSONArray(field(k)) ?: return@forEach
            val list = (0 until a.length()).map { a.getString(it) }
            val rest = list.filter { Knowledge.key(it) != Knowledge.key(name) }
            if (rest.size == list.size) return@forEach
            if (rest.isEmpty()) o.remove(field(k)) else o.put(field(k), JSONArray(rest))
            if (o.length() == 0) d.remove(key)
            changed = true
        }
        if (changed) save()
    }

    /** Everything, for the web view: highlight key → { people, concepts }. */
    @Synchronized fun snapshot(): JSONObject = JSONObject(all().toString())

    companion object {
        @Volatile private var instance: KnowledgeLinks? = null
        fun get(filesDir: File): KnowledgeLinks = instance ?: synchronized(this) { instance ?: KnowledgeLinks(File(filesDir, "knowledge_links.json")).also { instance = it } }
        /** The instance, if the app has made one (the note export runs without a Context). */
        fun current(): KnowledgeLinks? = instance

        fun keyOf(uuid: String, id: Long): String = uuid.ifBlank { "id:$id" }

        /** The lines a highlight note gets in its front matter: who and what it is about, and (when it is about something) its year and quote. */
        fun frontMatter(uuid: String, id: Long, year: String, quote: String): String {
            val (people, concepts) = current()?.of(keyOf(uuid, id)) ?: return ""
            if (people.isEmpty() && concepts.isEmpty()) return ""
            val sb = StringBuilder()
            if (people.isNotEmpty()) { sb.append("people:\n"); people.forEach { sb.append("  - \"[[").append(it).append("]]\"\n") } }
            if (concepts.isNotEmpty()) { sb.append("concepts:\n"); concepts.forEach { sb.append("  - \"[[").append(it).append("]]\"\n") } }
            if (year.isNotBlank()) sb.append("year: ").append(Knowledge.yaml(year)).append('\n')
            val q = quote.replace(Regex("\\s+"), " ").trim().let { if (it.length > 300) it.take(299).trimEnd() + "…" else it }
            if (q.isNotBlank()) sb.append("quote: ").append("\"" + q.replace("\\", "\\\\").replace("\"", "\\\"") + "\"").append('\n')
            return sb.toString().trimEnd()
        }

        /** Part of a note's signature, so a changed link rewrites its file. */
        fun signature(uuid: String, id: Long): String = current()?.of(keyOf(uuid, id))?.let { (p, c) -> p.joinToString(",") + "|" + c.joinToString(",") }.orEmpty()
    }
}
