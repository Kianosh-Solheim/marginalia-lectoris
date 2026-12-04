package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.StorageManager
import com.example.data.local.DocumentEntity
import com.example.data.local.HighlightEntity
import com.example.reader.InkRecognizer
import com.example.reader.Knowledge
import com.example.reader.NoteInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Asks for the native note page of a note on a passage (its highlight id). */
object NoteWriteNav {
    val request = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
}

private val Paper = Color.White
private val InkBlack = Color.Black
private val Grey = Color(0xFF52525B)
private val Rule = Color(0xFFD4D4D8)

/** One line of handwriting as kept: strokes (x, y, t …) in an area w×h, and what it was read as. */
private class InkLine(val strokes: List<FloatArray>, val w: Float, val h: Float, var text: String, var lang: String, val at: Long) {
    fun json(): JSONObject = JSONObject().put("text", text).put("lang", lang).put("w", w.toDouble()).put("h", h.toDouble()).put("at", at)
        .put("strokes", JSONArray(strokes.map { s -> JSONArray(s.map { it.toDouble() }) }))

    companion object {
        fun of(o: JSONObject): InkLine {
            val arr = o.optJSONArray("strokes") ?: JSONArray()
            val strokes = (0 until arr.length()).map { i -> val a = arr.getJSONArray(i); FloatArray(a.length()) { a.getDouble(it).toFloat() } }
            return InkLine(strokes, o.optDouble("w", 800.0).toFloat(), o.optDouble("h", 200.0).toFloat(), o.optString("text"), o.optString("lang", "nb"), o.optLong("at"))
        }
    }
}

/** The last line read, so it can be swapped to the other language or taken back. */
private class LastRead(val line: InkLine, val start: Int, var length: Int, var altText: String, var altLang: String)

/**
 * A note on a passage, native on the tablet, for writing with the pen: the pen writes in the area under the
 * text, each line is read (Norwegian and English) and put into the note at the cursor, and the handwriting is
 * kept with the note to look at again ("Handwriting"). The finger scrolls and taps; the keyboard works too,
 * and [[ suggests notes, people and concepts to link to. Links, mentions and the graph are on the notes
 * view's page for the note ([onOpenWeb]).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun NoteWriteScreen(
    note: HighlightEntity,
    document: DocumentEntity?,
    otherTitles: List<String>,
    onSave: (HighlightEntity) -> Unit,
    onClose: () -> Unit,
    onOpenBook: () -> Unit,
    onOpenWeb: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val key = "h${note.id}"
    var title by remember(note.id) { mutableStateOf(TextFieldValue(note.title)) }
    var body by remember(note.id) { mutableStateOf(TextFieldValue(note.userNotes, TextRange(note.userNotes.length))) }
    var bodyTouched by remember(note.id) { mutableStateOf(false) }
    val saved = remember(note.id) { mutableListOf<InkLine>() }
    var savedCount by remember(note.id) { mutableIntStateOf(0) }
    var showInk by remember(note.id) { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var last by remember(note.id) { mutableStateOf<LastRead?>(null) }
    var knowledgeNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var cover by remember(document?.id) { mutableStateOf<Bitmap?>(null) }

    // What is saved: the title and text in the note; the handwriting beside it (NoteInk).
    fun save() {
        if (title.text != note.title || body.text != note.userNotes) onSave(note.copy(title = title.text.ifBlank { note.title }, userNotes = body.text))
    }
    LaunchedEffect(title.text, body.text) { delay(900); save() }
    BackHandler { save(); onClose() }

    LaunchedEffect(note.id) {
        withContext(Dispatchers.IO) {
            NoteInk.read(context, key)?.optJSONArray("lines")?.let { a -> for (i in 0 until a.length()) runCatching { saved += InkLine.of(a.getJSONObject(i)) } }
            savedCount = saved.size
            knowledgeNames = runCatching { Knowledge.list(StorageManager.getRootDirectory(context)).map { it.name } }.getOrDefault(emptyList())
            if (!InkRecognizer.ready()) status = "The first line you write downloads the handwriting models (Norwegian and English, once, needs Wi‑Fi)."
        }
    }
    LaunchedEffect(document?.id) { cover = document?.let { withContext(Dispatchers.IO) { coverOf(context, it) } } }

    fun storeInk() = scope.launch(Dispatchers.IO) { NoteInk.write(context, key, JSONArray(saved.map { it.json() })) }

    // ---- the pen
    val strokes = remember { mutableStateListOf<FloatArray>() }
    var current by remember { mutableStateOf<List<Float>>(emptyList()) }
    var areaW by remember { mutableFloatStateOf(1f) }
    var areaH by remember { mutableFloatStateOf(1f) }
    var penUpAt by remember { mutableLongStateOf(0L) }
    var reading by remember { mutableStateOf(false) }
    val t0 = remember { System.currentTimeMillis() }

    suspend fun readPending() {
        if (strokes.isEmpty() || reading) return
        reading = true
        val mine = strokes.toList()
        try {
            val before = body.text.substring(0, body.selection.end.coerceIn(0, body.text.length))
            val r = InkRecognizer.recognize(context, mine, areaW, areaH, before)
            strokes.removeAll(mine)
            if (r.text.isBlank()) { status = "Could not read that. Try again a little larger."; return }
            val at = (if (bodyTouched) body.selection.end else body.text.length).coerceIn(0, body.text.length)
            val sep = if (at > 0 && !body.text[at - 1].isWhitespace()) " " else ""
            val piece = sep + r.text
            val text = body.text.substring(0, at) + piece + body.text.substring(at)
            body = TextFieldValue(text, TextRange(at + piece.length))
            val line = InkLine(mine, areaW, areaH, r.text, r.lang, System.currentTimeMillis())
            saved += line; savedCount = saved.size
            last = LastRead(line, at + sep.length, r.text.length, r.altText, r.altLang)
            storeInk()
            status = ""
        } catch (e: Exception) {
            status = "Handwriting could not be read: ${e.message ?: e.javaClass.simpleName}"
        } finally { reading = false }
    }
    LaunchedEffect(penUpAt) {
        if (penUpAt == 0L) return@LaunchedEffect
        delay(1100)
        if (current.isEmpty()) readPending()
    }

    fun swapLanguage() {
        val l = last ?: return
        if (l.altText.isBlank()) return
        val end = (l.start + l.length).coerceAtMost(body.text.length)
        if (body.text.substring(l.start.coerceAtMost(end), end) != l.line.text) { last = null; return }
        val text = body.text.substring(0, l.start) + l.altText + body.text.substring(end)
        val (oldText, oldLang) = l.line.text to l.line.lang
        l.line.text = l.altText; l.line.lang = l.altLang
        l.altText = oldText; l.altLang = oldLang; l.length = l.line.text.length
        body = TextFieldValue(text, TextRange(l.start + l.length))
        InkRecognizer.setPreferred(context, l.line.lang)
        last = LastRead(l.line, l.start, l.length, l.altText, l.altLang)
        storeInk()
    }
    fun undoLast() {
        val l = last ?: return
        val end = (l.start + l.length).coerceAtMost(body.text.length)
        if (body.text.substring(l.start.coerceAtMost(end), end) == l.line.text) {
            var s = l.start
            if (s > 0 && body.text[s - 1] == ' ') s--
            body = TextFieldValue(body.text.substring(0, s) + body.text.substring(end), TextRange(s))
        }
        saved.remove(l.line); savedCount = saved.size
        last = null
        storeInk()
    }

    // ---- [[ links
    val linkQuery = Regex("\\[\\[([^\\[\\]\\n]*)$").find(body.text.substring(0, body.selection.end.coerceIn(0, body.text.length)))?.groupValues?.get(1)
    val suggestions = remember(linkQuery, otherTitles, knowledgeNames) {
        if (linkQuery == null) emptyList() else (knowledgeNames + otherTitles).distinct()
            .filter { it.isNotBlank() && it.contains(linkQuery, ignoreCase = true) }.sortedBy { !it.startsWith(linkQuery, true) }.take(8)
    }
    fun pickLink(t: String) {
        val cur = body.selection.end
        val start = body.text.lastIndexOf("[[", cur)
        if (start < 0) return
        val text = body.text.substring(0, start) + "[[" + t + "]]" + body.text.substring(cur)
        body = TextFieldValue(text, TextRange(start + t.length + 4))
    }

    Column(Modifier.fillMaxSize().background(Paper).statusBarsPadding().navigationBarsPadding()) {
        // Bar
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BarText("‹ Notes") { save(); onClose() }
            Spacer(Modifier.weight(1f))
            BarText("Links & graph", boxed = true) { save(); onOpenWeb() }
            if (document != null) BarText("Show in book", boxed = true) { save(); onOpenBook() }
        }
        Box(Modifier.fillMaxWidth().height(1.5.dp).background(InkBlack))

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 20.dp)) {
            Text(listOfNotNull(note.chapterTitle.ifBlank { null }, note.printedPageLabel.ifBlank { null }?.let { "p. $it" }).joinToString(" · ").ifBlank { document?.title.orEmpty() },
                fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Grey, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(title, { title = it }, textStyle = TextStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 38.sp, color = InkBlack),
                cursorBrush = SolidColor(InkBlack), modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                cover?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.width(72.dp).height(108.dp).border(1.dp, InkBlack).clickable { save(); onOpenBook() }) }
                Column(Modifier.weight(1f)) {
                    Text(document?.title ?: "", fontSize = 17.sp, color = InkBlack)
                    if (!document?.author.isNullOrBlank()) Text(document!!.author, fontSize = 15.sp, color = Grey)
                    if (note.tags.isNotBlank()) Text(note.tags.split(',').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.joinToString("  ") { "#$it" },
                        fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = InkBlack, modifier = Modifier.padding(top = 6.dp))
                }
            }
            if (note.highlightedText.isNotBlank()) Row(Modifier.padding(top = 18.dp).height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(runCatching { Color(android.graphics.Color.parseColor(note.colorHex)) }.getOrDefault(InkBlack)))
                Text(note.highlightedText, fontFamily = FontFamily.Serif, fontStyle = FontStyle.Normal, fontSize = 19.sp, lineHeight = 27.sp, color = InkBlack, modifier = Modifier.padding(start = 12.dp))
            }

            Text("YOUR NOTE", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Grey, modifier = Modifier.padding(top = 22.dp, bottom = 6.dp))
            BasicTextField(body, { body = it; bodyTouched = true },
                textStyle = TextStyle(fontSize = 18.sp, lineHeight = 27.sp, color = InkBlack), cursorBrush = SolidColor(InkBlack),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                decorationBox = { inner -> Box { if (body.text.isEmpty()) Text("Write with the pen below, or type here. Type [[ to link.", fontSize = 18.sp, color = Grey); inner() } })
            if (suggestions.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(top = 6.dp).border(1.5.dp, InkBlack)) {
                suggestions.forEach { s -> Text(s, fontSize = 16.sp, color = InkBlack, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable { pickLink(s) }.padding(horizontal = 12.dp, vertical = 12.dp)) }
            }

            // Where the pen writes: ruled like paper; a pause and the line is read into the note above.
            Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("WRITE WITH THE PEN", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Grey, modifier = Modifier.weight(1f))
                if (reading) Text("Reading…", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = InkBlack)
            }
            Box(Modifier.fillMaxWidth().height(240.dp).border(1.5.dp, InkBlack).onSizeChanged { areaW = it.width.toFloat(); areaH = it.height.toFloat() }
                .pointerInteropFilter { e ->
                    val tool = e.getToolType(0)
                    if (tool != MotionEvent.TOOL_TYPE_STYLUS && tool != MotionEvent.TOOL_TYPE_ERASER) return@pointerInteropFilter false
                    val t = (System.currentTimeMillis() - t0).toFloat()
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> current = listOf(e.x, e.y, t)
                        MotionEvent.ACTION_MOVE -> {
                            val pts = ArrayList(current)
                            for (i in 0 until e.historySize) pts.addAll(listOf(e.getHistoricalX(i), e.getHistoricalY(i), t))
                            pts.addAll(listOf(e.x, e.y, t)); current = pts
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (tool != MotionEvent.TOOL_TYPE_ERASER && current.size >= 3) strokes.add(current.toFloatArray())
                            current = emptyList(); penUpAt = System.currentTimeMillis()
                        }
                    }
                    true
                }) {
                Canvas(Modifier.fillMaxSize()) {
                    var y = 60.dp.toPx()
                    while (y < size.height) { drawLine(Rule, Offset(0f, y), Offset(size.width, y), 1f); y += 60.dp.toPx() }
                    (strokes + listOfNotNull(current.takeIf { it.size >= 3 }?.toFloatArray())).forEach { drawInk(this, it, 1f, 1f) }
                }
                if (strokes.isEmpty() && current.isEmpty()) Text("Write a line here. Pause, and it is added to your note.", fontSize = 15.sp, color = Grey, modifier = Modifier.align(Alignment.Center))
            }
            last?.let { l ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Read as ${if (l.line.lang == "nb") "Norwegian" else "English"}: “${l.line.text}”", fontSize = 14.sp, color = InkBlack, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (l.altText.isNotBlank() && l.altText != l.line.text) BarText("${if (l.altLang == "nb") "Norsk" else "English"}: ${l.altText.take(24)}", boxed = true) { swapLanguage() }
                    BarText("Undo", boxed = true) { undoLast() }
                }
            }
            if (status.isNotBlank()) Text(status, fontSize = 14.sp, color = InkBlack, modifier = Modifier.padding(top = 8.dp))

            // The original handwriting, kept with the note.
            if (savedCount > 0) {
                Row(Modifier.fillMaxWidth().padding(top = 22.dp).border(1.dp, InkBlack).clickable { showInk = !showInk }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (showInk) "▾" else "▸", fontSize = 14.sp, color = InkBlack)
                    Text("  Handwriting · $savedCount line${if (savedCount == 1) "" else "s"}", fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = InkBlack)
                }
                if (showInk) saved.toList().forEach { line ->
                    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                        Canvas(Modifier.fillMaxWidth().aspectRatio((line.w / line.h).coerceIn(1f, 12f))) {
                            val k = size.width / line.w
                            line.strokes.forEach { drawInk(this, it, k, k) }
                        }
                        Text(line.text, fontSize = 13.sp, color = Grey)
                        Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(1.dp).background(Rule))
                    }
                }
            }
            Spacer(Modifier.height(80.dp))
        }
    }
}

private fun drawInk(scope: androidx.compose.ui.graphics.drawscope.DrawScope, s: FloatArray, kx: Float, ky: Float) {
    if (s.size < 3) return
    val p = Path()
    p.moveTo(s[0] * kx, s[1] * ky)
    var i = 3
    while (i + 1 < s.size) { p.lineTo(s[i] * kx, s[i + 1] * ky); i += 3 }
    if (s.size == 3) p.lineTo(s[0] * kx + 0.5f, s[1] * ky + 0.5f)
    scope.drawPath(p, InkBlack, style = Stroke(width = 3.5f * kx.coerceIn(0.6f, 1.5f), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
private fun BarText(label: String, boxed: Boolean = false, onClick: () -> Unit) {
    Text(label, fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = InkBlack, maxLines = 1,
        modifier = Modifier.heightIn(min = 48.dp).then(if (boxed) Modifier.border(1.dp, InkBlack) else Modifier).clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp))
}

/** The book's cover as the library shows it: its own picture, else the cached first page. */
private fun coverOf(context: android.content.Context, d: DocumentEntity): Bitmap? = runCatching {
    d.coverUri?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }?.let { return BitmapFactory.decodeFile(it.absolutePath) }
    val dir = File(StorageManager.getRootDirectory(context), ".covers")
    listOf("pdf", "epub", "daisy", "html", "txt").map { File(dir, "${it}_${d.id}.jpg") }.firstOrNull { it.isFile && it.length() > 0 }?.let { BitmapFactory.decodeFile(it.absolutePath) }
}.getOrNull()
