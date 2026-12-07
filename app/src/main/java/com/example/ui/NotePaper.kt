package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val PaperBg = Color.White
internal val PaperInk = Color.Black
internal val PaperGrey = Color(0xFF52525B)
internal val PaperRule = Color(0xFFD4D4D8)

/** A page (or line) of handwriting as kept before the page stayed: strokes (x, y, t …) in an area w×h, and what it was read as. */
internal class InkLine(val strokes: List<FloatArray>, val w: Float, val h: Float, var text: String, var lang: String, val at: Long) {
    companion object {
        fun of(o: JSONObject): InkLine {
            val arr = o.optJSONArray("strokes") ?: JSONArray()
            val strokes = (0 until arr.length()).map { i -> val a = arr.getJSONArray(i); FloatArray(a.length()) { a.getDouble(it).toFloat() } }
            return InkLine(strokes, o.optDouble("w", 800.0).toFloat(), o.optDouble("h", 200.0).toFloat(), o.optString("text"), o.optString("lang", "nb"), o.optLong("at"))
        }
    }
}

/**
 * The handwritten page of a note, kept with it ([NoteInk]) as one entry marked "page": the strokes as written
 * (x, y, t …, so the web view can still show them), each stroke's colour, width and pen in "styles", the pen
 * pressure in "pr", and [text], what the whole page was last converted to.
 */
internal object PaperPage {
    class Loaded(val strokes: List<PenStroke>, val text: String)

    /** The page, at a paper [width] pixels wide. Handwriting kept the old way (converted line by line) is laid out one piece under the other. */
    fun load(context: android.content.Context, key: String, width: Float, rule: Float, defaultWidth: Float): Loaded {
        val lines = NoteInk.read(context, key)?.optJSONArray("lines") ?: return Loaded(emptyList(), "")
        for (i in 0 until lines.length()) {
            val o = lines.optJSONObject(i) ?: continue
            if (!o.optBoolean("page")) continue
            val k = width / o.optDouble("w", width.toDouble()).toFloat().coerceAtLeast(1f)
            val arr = o.optJSONArray("strokes") ?: JSONArray(); val st = o.optJSONArray("styles"); val pr = o.optJSONArray("pr")
            val list = (0 until arr.length()).mapNotNull { j ->
                runCatching {
                    val a = arr.getJSONArray(j)
                    val pts = FloatArray(a.length()) { n -> a.getDouble(n).toFloat().let { v -> if (n % 3 == 2) v else v * k } }
                    val sty = st?.optJSONArray(j)
                    val p = pr?.optJSONArray(j)?.let { q -> FloatArray(q.length()) { n -> q.getDouble(n).toFloat() } }
                    PenStroke(pts, sty?.optLong(0, 0xFF000000)?.toInt() ?: android.graphics.Color.BLACK,
                        ((sty?.optDouble(1, defaultWidth.toDouble()) ?: defaultWidth.toDouble()).toFloat()) * k, sty?.optInt(2, 0) ?: 0, p)
                }.getOrNull()
            }
            return Loaded(list, o.optString("text"))
        }
        // Older handwriting: one piece per conversion, stacked down the page.
        val out = ArrayList<PenStroke>(); var y = 0f
        for (i in 0 until lines.length()) {
            val l = runCatching { InkLine.of(lines.getJSONObject(i)) }.getOrNull() ?: continue
            val k = width / l.w.coerceAtLeast(1f)
            l.strokes.forEach { s -> out += PenStroke(FloatArray(s.size) { n -> when (n % 3) { 0 -> s[n] * k; 1 -> s[n] * k + y; else -> s[n] } }, android.graphics.Color.BLACK, defaultWidth, PenPadView.BALLPOINT) }
            y += (l.h * k / rule).toInt().plus(1) * rule
        }
        return Loaded(out, "")
    }

    fun save(context: android.content.Context, key: String, strokes: List<PenStroke>, width: Float, height: Float, text: String, lang: String) {
        if (strokes.isEmpty()) { NoteInk.write(context, key, JSONArray()); return }
        val o = JSONObject().put("page", true).put("text", text).put("lang", lang).put("w", width.toDouble()).put("h", height.toDouble()).put("at", System.currentTimeMillis())
            .put("strokes", JSONArray(strokes.map { s -> JSONArray(s.p.map { (Math.round(it * 10) / 10.0) }) }))
            .put("styles", JSONArray(strokes.map { s -> JSONArray().put(s.color.toLong() and 0xFFFFFFFFL).put(s.width.toDouble()).put(s.kind) }))
            .put("pr", JSONArray(strokes.map { s -> s.pr?.let { p -> JSONArray(p.map { Math.round(it * 100) / 100.0 }) } ?: JSONArray() }))
        NoteInk.write(context, key, JSONArray().put(o))
    }
}

/** The last conversion, so it can be swapped to the other language or taken back. */
private class Converted(val before: String, val convertedBefore: String, val whole: Boolean, var text: String, var lang: String, var altText: String, var altLang: String)

private fun String.replaceLast(old: String, new: String): String { val i = lastIndexOf(old); return if (i < 0) this else substring(0, i) + new + substring(i + old.length) }

private val PenColors = listOf(0xFF000000.toInt(), 0xFF1D4ED8.toInt(), 0xFFC62828.toInt(), 0xFF2E7D32.toInt())
private val HighlightYellow = 0xFFF5C400.toInt()

/**
 * A note's text above a sheet of ruled paper. The handwritten page stays as it is written (with the note,
 * [inkKey]); "Convert to text" reads the whole page and puts what it says into the note's text (replacing what
 * the page was converted to last time, so typed text stays where it is), and the lasso can convert just a
 * selection, which is added. The keyboard opens only on Type. Pens: ballpoint, fountain pen, highlighter, in
 * colours and widths; eraser; lasso to move, resize, delete, copy or recolour. "Full screen" leaves only the
 * paper and its tools ([onFullScreen] lets the page hide its own top bar). [top] is shown above the text (the
 * note's title, its passage…); [suggest] gives names for [[ links.
 */
@Composable
fun PaperEditor(
    text: String,
    onText: (String) -> Unit,
    inkKey: String,
    suggest: (String) -> List<String>,
    modifier: Modifier = Modifier,
    onFullScreen: (Boolean) -> Unit = {},
    top: @Composable ColumnScope.() -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val density = context.resources.displayMetrics.density
    val rule = 64f * density
    val prefs = remember { context.getSharedPreferences("paper", android.content.Context.MODE_PRIVATE) }

    var typing by remember { mutableStateOf(false) }
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    LaunchedEffect(text) { if (field.text != text) field = TextFieldValue(text, TextRange(text.length)) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    var pad by remember { mutableStateOf<PenPadView?>(null) }
    var hasInk by remember { mutableStateOf(false) }
    var canUndo by remember { mutableStateOf(false) }
    var selCount by remember { mutableStateOf(0) }
    var tool by remember { mutableStateOf(PenPadView.TOOL_PEN) }
    var penKind by remember { mutableStateOf(prefs.getInt("kind", PenPadView.BALLPOINT)) }
    var penColor by remember { mutableStateOf(prefs.getInt("color", PenColors[0])) }
    var penSize by remember { mutableStateOf(prefs.getInt("size", 1)) }
    var full by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var last by remember { mutableStateOf<Converted?>(null) }
    var converted by remember(inkKey) { mutableStateOf("") }   // what the whole page was last converted to
    var convertedLang by remember(inkKey) { mutableStateOf("") }
    var loaded by remember(inkKey) { mutableStateOf(false) }
    var rev by remember { mutableStateOf(0) }

    LaunchedEffect(penKind, penColor, penSize) { prefs.edit().putInt("kind", penKind).putInt("color", penColor).putInt("size", penSize).apply() }
    LaunchedEffect(full) { onFullScreen(full) }
    BackHandler(enabled = full) { full = false }

    // ---- the page, kept with the note
    LaunchedEffect(inkKey, pad) {
        val p = pad ?: return@LaunchedEffect
        var n = 0; while (p.width <= 0 && n++ < 100) delay(30)
        val w = p.width.toFloat().coerceAtLeast(1f)
        val l = withContext(Dispatchers.IO) { runCatching { PaperPage.load(context, inkKey, w, rule, 2.4f * density) }.getOrNull() }
        if (l != null) { p.setStrokes(l.strokes); converted = l.text }
        hasInk = !p.isEmpty(); canUndo = false; loaded = true
        if (!InkRecognizer.ready()) status = "The first conversion downloads the handwriting models (Norwegian and English, once, needs the internet)."
    }
    fun snapshot(): (() -> Unit)? {
        val p = pad ?: return null
        if (!loaded) return null
        val strokes = p.strokes().map { it.copy() }; val w = p.width.toFloat(); val h = p.pageHeight(); val t = converted; val lg = convertedLang
        val key = inkKey; val app = context.applicationContext
        return { runCatching { PaperPage.save(app, key, strokes, w, h, t, lg) } }
    }
    LaunchedEffect(rev) { if (rev > 0) { delay(1200); snapshot()?.let { job -> withContext(Dispatchers.IO) { job() } } } }
    DisposableEffect(inkKey) { onDispose { if (rev > 0) snapshot()?.let { job -> Thread { job() }.start() } } }

    fun convert(selection: Boolean) {
        val p = pad ?: return
        p.disarm()
        val list = (if (selection) p.selected() else p.strokes()).filter { !it.isHighlight }.map { it.p }
        if (reading || list.isEmpty()) return
        reading = true; status = ""
        scope.launch {
            try {
                val r = InkRecognizer.recognizePage(context, list, p.width.toFloat(), rule, if (selection) text.takeLast(20) else "")
                if (r.text.isBlank()) { status = "Could not read that. Try writing a little larger, on the lines."; return@launch }
                val before = text; val prev = converted
                val now = when {
                    !selection && prev.isNotBlank() && before.contains(prev) -> before.replaceLast(prev, r.text)
                    before.isBlank() -> r.text
                    else -> before.trimEnd() + "\n\n" + r.text
                }
                onText(now)
                if (!selection) { converted = r.text; convertedLang = r.lang; rev++ }
                last = Converted(before, prev, !selection, r.text, r.lang, r.altText, r.altLang)
                if (selection) { p.clearSelection(); tool = PenPadView.TOOL_PEN; p.tool = tool }
            } catch (e: Exception) {
                status = "Handwriting could not be read: ${e.message ?: e.javaClass.simpleName}"
            } finally { reading = false }
        }
    }
    fun undoConvert() {
        val l = last ?: return
        onText(l.before)
        if (l.whole) { converted = l.convertedBefore; rev++ }
        last = null
    }
    fun swapLanguage() {
        val l = last ?: return
        if (l.altText.isBlank() || !text.contains(l.text)) { last = null; return }
        onText(text.replaceLast(l.text, l.altText))
        if (l.whole) { converted = l.altText; convertedLang = l.altLang; rev++ }
        val (t, lg) = l.text to l.lang
        l.text = l.altText; l.lang = l.altLang; l.altText = t; l.altLang = lg
        InkRecognizer.setPreferred(context, l.lang)
        last = Converted(l.before, l.convertedBefore, l.whole, l.text, l.lang, l.altText, l.altLang)
    }

    // The pen engine freezes the rest of the screen while it is on, so it steps aside whenever the page changes
    // or is touched outside the paper, and comes back a moment later (as Notable does).
    LaunchedEffect(text, status, reading, last, typing, tool, penKind, penColor, penSize, selCount, full) { pad?.holdOff() }
    LaunchedEffect(typing, pad) { pad?.paused = typing }
    LaunchedEffect(tool, penKind, penColor, penSize, pad) { pad?.let { it.tool = tool; it.penKind = penKind; it.penColor = penColor; it.penSize = penSize } }
    val stepAside = Modifier.pointerInput(Unit) {
        awaitPointerEventScope { while (true) { awaitPointerEvent(PointerEventPass.Initial); pad?.holdOff() } }
    }

    Column(modifier) {
        // ---- the text (what the note is)
        if (!full) Column(Modifier.fillMaxWidth().weight(0.34f).then(stepAside).verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 16.dp)) {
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
                    Text("Read as ${if (l.lang == "nb") "Norwegian" else "English"}", fontSize = 14.sp, color = PaperGrey, modifier = Modifier.weight(1f))
                    if (l.altText.isNotBlank() && l.altText != l.text) PaperButton(if (l.altLang == "nb") "Read as Norwegian" else "Read as English", boxed = true) { swapLanguage() }
                    PaperButton("Undo convert", boxed = true) { undoConvert() }
                }
            }
            if (status.isNotBlank()) Text(status, fontSize = 14.sp, color = PaperInk, modifier = Modifier.padding(top = 8.dp))
        }

        // ---- the tools: pens on the first row; eraser, lasso, undo and converting on the second
        Box(Modifier.fillMaxWidth().height(1.5.dp).background(PaperInk))
        Row(Modifier.fillMaxWidth().then(stepAside).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(PenPadView.BALLPOINT to "Pen", PenPadView.FOUNTAIN to "Fountain", PenPadView.HIGHLIGHTER to "Highlighter").forEach { (k, label) ->
                PaperButton(label, boxed = true, on = tool == PenPadView.TOOL_PEN && penKind == k) {
                    tool = PenPadView.TOOL_PEN
                    if (k == PenPadView.HIGHLIGHTER && penKind != k && penColor == PenColors[0]) penColor = HighlightYellow
                    if (k != PenPadView.HIGHLIGHTER && penColor == HighlightYellow) penColor = PenColors[0]
                    penKind = k
                }
            }
            Spacer(Modifier.width(6.dp))
            (if (penKind == PenPadView.HIGHLIGHTER) PenColors + HighlightYellow else PenColors).forEach { c ->
                Swatch(c, on = penColor == c) { penColor = c; if (tool != PenPadView.TOOL_PEN) tool = PenPadView.TOOL_PEN }
            }
            Spacer(Modifier.width(6.dp))
            (0..2).forEach { z -> SizeChip(z, on = penSize == z) { penSize = z; if (tool != PenPadView.TOOL_PEN) tool = PenPadView.TOOL_PEN } }
            Spacer(Modifier.weight(1f))
            PaperButton(if (full) "Exit full screen" else "Full screen", boxed = true) { full = !full }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(PaperRule))
        Row(Modifier.fillMaxWidth().then(stepAside).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (selCount > 0) {
                Text("$selCount selected", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperInk)
                PaperButton("Delete", boxed = true) { pad?.deleteSelection() }
                PaperButton("Copy", boxed = true) { pad?.copySelection() }
                PenColors.forEach { c -> Swatch(c, on = false) { pad?.recolorSelection(c) } }
                Spacer(Modifier.weight(1f))
                if (reading) Text("Reading…", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperInk)
                PaperButton("Convert selection", boxed = true, on = true, enabled = !reading) { convert(true) }
                PaperButton("Done", boxed = true) { pad?.clearSelection() }
            } else {
                PaperButton("Eraser", boxed = true, on = tool == PenPadView.TOOL_ERASER) { tool = PenPadView.TOOL_ERASER }
                PaperButton("Lasso", boxed = true, on = tool == PenPadView.TOOL_LASSO) { tool = PenPadView.TOOL_LASSO }
                PaperButton("Undo", boxed = true, enabled = canUndo) { pad?.undo() }
                PaperButton("Clear", boxed = true, enabled = hasInk) { pad?.clear() }
                Spacer(Modifier.weight(1f))
                if (reading) Text("Reading…", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperInk)
                PaperButton("Convert to text", boxed = true, on = true, enabled = hasInk && !reading) { convert(false) }
            }
        }

        // ---- the paper
        AndroidView(
            factory = { ctx -> PenPadView(ctx).also { v ->
                pad = v
                v.ruleEvery = rule
                v.hint = "Write here with the pen · two fingers scroll and zoom, your hand can rest on the paper"
                v.onChanged = { hasInk = !v.isEmpty(); canUndo = v.canUndo(); rev++ }
                v.onSelection = { n -> selCount = n }
            } },
            onRelease = { if (pad === it) pad = null },
            modifier = Modifier.fillMaxWidth().weight(if (full) 1f else 0.66f).clipToBounds().border(1.dp, PaperRule))
    }
}

/** A colour to pick: a dot, ringed when chosen. */
@Composable
private fun Swatch(color: Int, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(if (on) 34.dp else 26.dp).then(if (on) Modifier.border(2.5.dp, PaperInk, CircleShape).padding(5.dp) else Modifier).background(Color(color), CircleShape))
    }
}

/** A line width to pick: a short line that thick, boxed when chosen. */
@Composable
private fun SizeChip(size: Int, on: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).then(if (on) Modifier.border(1.5.dp, PaperInk) else Modifier).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.width(22.dp).height(listOf(2.dp, 4.dp, 7.dp)[size]).background(PaperInk))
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
