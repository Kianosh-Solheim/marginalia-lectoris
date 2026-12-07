package com.example.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.reader.InkRecognizer
import com.example.reader.NoteInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val PaperBg = Color.White
internal val PaperInk = Color.Black
internal val PaperGrey = Color(0xFF52525B)
internal val PaperRule = Color(0xFFD4D4D8)

/** A page (or line) of handwriting as kept: strokes (x, y, t …) in an area w×h, and what it was read as. */
internal class InkLine(val strokes: List<FloatArray>, val w: Float, val h: Float, var text: String, var lang: String, val at: Long) {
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

/** The last conversion, so it can be swapped to the other language or taken back. */
private class Converted(val before: String, val page: List<FloatArray>, val line: InkLine, var altText: String, var altLang: String)

/**
 * A note's text above a sheet of ruled paper. The pen writes on the paper (the BOOX pen engine draws it at
 * once); Eraser and Undo work on the paper; "Convert to text" reads the whole page and adds it to the text
 * (or replaces the text), then the paper is clean again and the handwriting is kept with the note
 * ([inkKey]), one tap away under "Handwriting". The text is what the note shows; the keyboard opens only on
 * Type. [top] is shown above the text (the note's title, its passage…); [suggest] gives names for [[ links.
 */
@Composable
fun PaperEditor(
    text: String,
    onText: (String) -> Unit,
    inkKey: String,
    suggest: (String) -> List<String>,
    modifier: Modifier = Modifier,
    top: @Composable ColumnScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = context.resources.displayMetrics.density
    val rule = 64f * density

    var typing by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    LaunchedEffect(text) { if (field.text != text) field = TextFieldValue(text, TextRange(text.length)) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    var pad by remember { mutableStateOf<PenPadView?>(null) }
    var hasInk by remember { mutableStateOf(false) }
    var canUndo by remember { mutableStateOf(false) }
    var erasing by remember { mutableStateOf(false) }
    var replace by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var last by remember { mutableStateOf<Converted?>(null) }

    val kept = remember(inkKey) { mutableStateListOf<InkLine>() }
    var showKept by remember(inkKey) { mutableStateOf(false) }
    LaunchedEffect(inkKey) {
        withContext(Dispatchers.IO) {
            val list = ArrayList<InkLine>()
            NoteInk.read(context, inkKey)?.optJSONArray("lines")?.let { a -> for (i in 0 until a.length()) runCatching { list += InkLine.of(a.getJSONObject(i)) } }
            withContext(Dispatchers.Main) { kept.clear(); kept.addAll(list) }
            if (!InkRecognizer.ready()) status = "The first conversion downloads the handwriting models (Norwegian and English, once, needs the internet)."
        }
    }
    fun storeKept() { val copy = kept.map { it.json() }; scope.launch(Dispatchers.IO) { NoteInk.write(context, inkKey, JSONArray(copy)) } }

    fun convert() {
        val p = pad ?: return
        p.disarm()
        if (reading || p.isEmpty()) return
        val page = p.strokes()
        reading = true; status = ""
        scope.launch {
            try {
                val r = InkRecognizer.recognizePage(context, page, p.width.toFloat(), rule, if (replace) "" else text.takeLast(20))
                if (r.text.isBlank()) { status = "Could not read that. Try writing a little larger, on the lines."; return@launch }
                val before = text
                val now = if (replace || before.isBlank()) r.text else before.trimEnd() + "\n\n" + r.text
                onText(now)
                val line = InkLine(page, p.width.toFloat(), p.pageHeight(), r.text, r.lang, System.currentTimeMillis())
                kept += line; storeKept()
                last = Converted(before, page, line, r.altText, r.altLang)
                p.clear(); p.resetView()
            } catch (e: Exception) {
                status = "Handwriting could not be read: ${e.message ?: e.javaClass.simpleName}"
            } finally { reading = false }
        }
    }
    fun undoConvert() {
        val l = last ?: return
        onText(l.before)
        kept.remove(l.line); storeKept()
        pad?.setStrokes(l.page); hasInk = true; canUndo = false
        last = null
    }
    fun swapLanguage() {
        val l = last ?: return
        if (l.altText.isBlank() || !text.endsWith(l.line.text)) { last = null; return }
        onText(text.dropLast(l.line.text.length) + l.altText)
        val (t, lg) = l.line.text to l.line.lang
        l.line.text = l.altText; l.line.lang = l.altLang; l.altText = t; l.altLang = lg
        InkRecognizer.setPreferred(context, l.line.lang)
        storeKept()
        last = Converted(l.before, l.page, l.line, l.altText, l.altLang)
    }

    // The pen engine freezes the rest of the screen while it is on, so it steps aside whenever the page changes
    // or is touched outside the paper, and comes back a moment later (as Notable does).
    LaunchedEffect(text, status, reading, last, kept.size, showKept, erasing, replace, typing) { pad?.holdOff() }
    LaunchedEffect(typing, pad) { pad?.paused = typing }
    val stepAside = Modifier.pointerInput(Unit) {
        awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); pad?.holdOff() } }
    }

    Column(modifier) {
        // ---- the text (what the note is)
        Column(Modifier.fillMaxWidth().weight(0.34f).then(stepAside).verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 16.dp)) {
            top()
            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("YOUR NOTE", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = PaperGrey, modifier = Modifier.weight(1f))
                if (typing) PaperButton("Done", boxed = true) { typing = false; keyboard?.hide(); focusManager.clearFocus() }
                else PaperButton("Type", boxed = true) { typing = true }
            }
            if (typing) {
                BasicTextField(field, { field = it; if (it.text != text) onText(it.text) },
                    textStyle = TextStyle(fontSize = 19.sp, lineHeight = 28.sp, color = PaperInk), cursorBrush = SolidColor(PaperInk),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).focusRequester(focus))
                LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                // [[ links
                val q = Regex("\\[\\[([^\\[\\]\\n]*)$").find(field.text.substring(0, field.selection.end.coerceIn(0, field.text.length)))?.groupValues?.get(1)
                val names = remember(q) { if (q == null) emptyList() else suggest(q) }
                if (names.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(top = 6.dp).border(1.5.dp, PaperInk)) {
                    names.forEach { s -> Text(s, fontSize = 16.sp, color = PaperInk, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().clickable {
                            val cur = field.selection.end; val start = field.text.lastIndexOf("[[", cur)
                            if (start >= 0) { val t = field.text.substring(0, start) + "[[" + s + "]]" + field.text.substring(cur); field = TextFieldValue(t, TextRange(start + s.length + 4)); onText(t) }
                        }.padding(horizontal = 12.dp, vertical = 12.dp)) }
                }
            } else {
                Text(text.ifBlank { "Write on the paper below, then Convert to text. Or press Type." }, fontSize = 19.sp, lineHeight = 28.sp,
                    color = if (text.isBlank()) PaperGrey else PaperInk, modifier = Modifier.fillMaxWidth())
            }
            last?.let { l ->
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Read as ${if (l.line.lang == "nb") "Norwegian" else "English"}", fontSize = 14.sp, color = PaperGrey, modifier = Modifier.weight(1f))
                    if (l.altText.isNotBlank() && l.altText != l.line.text) PaperButton(if (l.altLang == "nb") "Read as Norwegian" else "Read as English", boxed = true) { swapLanguage() }
                    PaperButton("Undo convert", boxed = true) { undoConvert() }
                }
            }
            if (status.isNotBlank()) Text(status, fontSize = 14.sp, color = PaperInk, modifier = Modifier.padding(top = 8.dp))
            // The handwriting already converted, one tap away.
            if (kept.isNotEmpty()) {
                Text((if (showKept) "▾ " else "▸ ") + "Handwriting · ${kept.size} page${if (kept.size == 1) "" else "s"}", fontFamily = FontFamily.Monospace, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold, color = PaperInk, modifier = Modifier.padding(top = 14.dp).clickable { showKept = !showKept }.padding(vertical = 10.dp))
                if (showKept) kept.toList().forEach { line ->
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Canvas(Modifier.fillMaxWidth().aspectRatio((line.w / line.h).coerceIn(0.5f, 12f))) {
                            val k = size.width / line.w
                            line.strokes.forEach { drawInk(this, it, k) }
                        }
                        Text(line.text, fontSize = 13.sp, color = PaperGrey, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.fillMaxWidth().padding(top = 6.dp).height(1.dp).background(PaperRule))
                    }
                }
            }
        }

        // ---- the tools
        Box(Modifier.fillMaxWidth().height(1.5.dp).background(PaperInk))
        Row(Modifier.fillMaxWidth().then(stepAside).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PaperButton("Pen", boxed = true, on = !erasing) { erasing = false; pad?.erasing = false }
            PaperButton("Eraser", boxed = true, on = erasing) { erasing = true; pad?.erasing = true }
            PaperButton("Undo", boxed = true, enabled = canUndo) { pad?.undo() }
            PaperButton("Clear", boxed = true, enabled = hasInk) { pad?.clear() }
            Spacer(Modifier.weight(1f))
            if (reading) Text("Reading…", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperInk)
            PaperButton(if (replace) "Replace text" else "Add to text", boxed = true) { replace = !replace }
            PaperButton("Convert to text", boxed = true, on = true, enabled = hasInk && !reading) { convert() }
        }

        // ---- the paper
        AndroidView(
            factory = { ctx -> PenPadView(ctx).also { v ->
                pad = v
                v.ruleEvery = rule
                v.hint = "Write here with the pen · two fingers scroll and zoom, your hand can rest on the paper"
                v.onChanged = { hasInk = !v.isEmpty(); canUndo = v.canUndo() }
            } },
            onRelease = { if (pad === it) pad = null },
            modifier = Modifier.fillMaxWidth().weight(0.66f).clipToBounds().border(1.dp, PaperRule))
    }
}

internal fun drawInk(scope: DrawScope, s: FloatArray, k: Float) {
    if (s.size < 3) return
    val p = Path()
    p.moveTo(s[0] * k, s[1] * k)
    var i = 3
    while (i + 1 < s.size) { p.lineTo(s[i] * k, s[i + 1] * k); i += 3 }
    if (s.size == 3) p.lineTo(s[0] * k + 0.5f, s[1] * k + 0.5f)
    scope.drawPath(p, PaperInk, style = Stroke(width = 3.5f * k.coerceIn(0.4f, 1.5f), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** A plain word button: black on white, boxed when [boxed], filled black when [on]. */
@Composable
internal fun PaperButton(label: String, boxed: Boolean = false, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val fg = if (!enabled) PaperGrey else if (on && boxed) PaperBg else PaperInk
    Text(label, fontFamily = FontFamily.Monospace, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = fg, maxLines = 1,
        modifier = Modifier.heightIn(min = 48.dp)
            .then(if (boxed) Modifier.border(1.dp, if (enabled) PaperInk else PaperRule) else Modifier)
            .then(if (on && boxed && enabled) Modifier.background(PaperInk) else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp))
}
