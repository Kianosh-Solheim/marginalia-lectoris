package com.example.ui

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.example.server.MiniHttpServer
import com.example.server.NotesServer
import com.example.server.WebServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/** Asks for the notes view to open at a page of its own (a hash such as "#/notes/n/12"). */
object NotesViewNav {
    val request = MutableStateFlow<String?>(null)
}

/**
 * The notes view's page, kept for as long as the app runs: made once (ahead of time, see [prewarm]) and shown
 * again at once on every later open, where it reloads the notes and goes to the page asked for. Its own files
 * (scripts, styles) come straight from the app's assets; only the notes themselves go through [NotesServer].
 */
@SuppressLint("StaticFieldLeak", "SetJavaScriptEnabled")
object NotesWeb {
    private var web: WebView? = null
    var bridge: Bridge? = null
        private set
    /** The native pen pad over the page's handwriting pad, while there is one. */
    var pad: PenPadView? = null
    /** True once the page has loaded and tablet.js answered. */
    val ready = mutableStateOf(false)
    val failed = mutableStateOf("")
    /** Where the page's handwriting pad is (CSS px: x, y, w, h, and the page's width), or null: a native pen pad goes over it. */
    val penRect = mutableStateOf<FloatArray?>(null)

    /** Makes the page in the background, so the first open is quick too. */
    suspend fun prewarm(context: Context) { runCatching { obtain(context.applicationContext) } }

    suspend fun obtain(context: Context): Pair<WebView, Bridge> {
        web?.let { w -> return w to bridge!! }
        val app = context.applicationContext
        val port = try { withContext(Dispatchers.IO) { NotesServer.port(app) } } catch (e: Exception) { failed.value = e.message ?: "The notes could not start."; throw e }
        web?.let { w -> return w to bridge!! }
        val b = Bridge(app)
        val w = WebView(app).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            // The page says how wide it is laid out (800 in portrait, 1067 in landscape) and is scaled to the screen.
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(false)
            // Never darkened by the system: the notes are black on white, as on paper.
            lightOnly(settings)
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    // The page's own files: from the assets, without a trip through the server.
                    val u = request.url
                    if (request.method != "GET" || u.host != "127.0.0.1" || u.port != port) return null
                    val path = (u.path ?: "/").trimStart('/')
                    if (path.startsWith("api/") || path.isEmpty() || path.contains("..")) return null
                    return runCatching {
                        val type = MiniHttpServer.mimeFor(path)
                        WebResourceResponse(type.substringBefore(';').trim(), if (type.contains("charset")) "utf-8" else null, app.assets.open("web/$path"))
                    }.getOrNull()
                }
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) { ready.value = false; penRect.value = null }
            }
            addJavascriptInterface(b, "MLTablet")
            val next = URLEncoder.encode("#/notes", "UTF-8")
            loadUrl("http://127.0.0.1:$port/api/local-login?t=${WebServer.localToken}&next=$next")
        }
        web = w; bridge = b
        return w to b
    }
}

@Suppress("DEPRECATION")
private fun lightOnly(s: WebSettings) {
    if (Build.VERSION.SDK_INT >= 33) s.isAlgorithmicDarkeningAllowed = false
    else if (Build.VERSION.SDK_INT >= 29) s.forceDark = WebSettings.FORCE_DARK_OFF
}

/**
 * The notes view on the tablet: the web view's notes (tree, note pages, people, concepts, graph, export), made
 * a touch and pen place by tablet.js, which talks to the app through [Bridge].
 */
@Composable
fun NotesViewScreen(startHash: String, onClose: () -> Unit, onOpenDocument: (docId: Long, highlightId: Long, page: Int) -> Unit, onOpenNote: (Long) -> Unit = {}) {
    val context = LocalContext.current
    var view by remember { mutableStateOf<WebView?>(null) }
    val ready by NotesWeb.ready
    val failed by NotesWeb.failed
    LaunchedEffect(Unit) {
        val (w, b) = runCatching { NotesWeb.obtain(context) }.getOrNull() ?: return@LaunchedEffect
        b.onClose = onClose; b.onOpen = onOpenDocument; b.onNote = onOpenNote
        view = w
    }
    // Every open: fresh notes, and the page asked for.
    LaunchedEffect(view, ready) {
        val w = view ?: return@LaunchedEffect
        // A blank start: stay on the page it was on (back from a note opened from it).
        if (ready) w.evaluateJavascript("window.tabletResume && tabletResume(" + (if (startHash.isBlank()) "null" else org.json.JSONObject.quote(startHash)) + ")", null)
    }
    val asked by NotesViewNav.request.collectAsState()
    LaunchedEffect(asked, view, ready) {
        val h = asked ?: return@LaunchedEffect
        val w = view ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        NotesViewNav.request.value = null
        w.evaluateJavascript("location.hash=" + org.json.JSONObject.quote(h), null)
    }
    DisposableEffect(Unit) { onDispose { NotesWeb.penRect.value = null } }
    SideEffect { NotesWeb.bridge?.let { it.onClose = onClose; it.onOpen = onOpenDocument; it.onNote = onOpenNote } }
    BackHandler {
        val w = view
        if (w == null || !ready) onClose() else w.evaluateJavascript("window.tabletBack ? (tabletBack(), 1) : MLTablet.close()", null)
    }
    Box(Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding()) {
        val w = view
        if (w != null) AndroidView(
            factory = { (w.parent as? ViewGroup)?.removeView(w); w },
            onRelease = { (it.parent as? ViewGroup)?.removeView(it) },
            modifier = Modifier.fillMaxSize()
        )
        // Writing with the pen on the page: a native pad over the page's own, so the BOOX pen engine draws the ink
        // at once; each stroke goes to the page in its own units, and the page reads it as before (ink.js).
        val pen by NotesWeb.penRect
        val r = pen
        if (w != null && ready && r != null) {
            val k = w.width / r[4]
            AndroidView(
                factory = { ctx -> PenPadView(ctx).also { v ->
                    NotesWeb.pad = v
                    v.onStroke = { s ->
                        val kk = w.width / (NotesWeb.penRect.value?.get(4) ?: r[4])
                        val sb = StringBuilder("window.inkNative&&inkNative([")
                        var i = 0
                        while (i + 2 < s.size) { if (i > 0) sb.append(','); sb.append(Math.round(s[i] / kk * 10) / 10.0).append(',').append(Math.round(s[i + 1] / kk * 10) / 10.0).append(',').append(s[i + 2].toLong()); i += 3 }
                        w.evaluateJavascript(sb.append("])").toString(), null)
                    }
                } },
                onRelease = { if (NotesWeb.pad === it) NotesWeb.pad = null },
                modifier = Modifier
                    .offset { IntOffset((r[0] * k).roundToInt(), (r[1] * k).roundToInt()) }
                    .size(with(LocalDensity.current) { (r[2] * k).toDp() }, with(LocalDensity.current) { (r[3] * k).toDp() }))
        }
        if (w == null || !ready) Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.Center) {
            Text(if (failed.isNotBlank()) "The notes could not open: $failed" else "Opening the notes…", fontSize = 18.sp, color = Color.Black)
        }
    }
}

/** What the page may ask of the app. Calls come on a WebView thread; the UI work goes to the main thread. */
class Bridge(private val context: Context) {
    var onClose: () -> Unit = {}
    var onOpen: (Long, Long, Int) -> Unit = { _, _, _ -> }
    var onNote: (Long) -> Unit = {}
    private val main = Handler(Looper.getMainLooper())
    private val files = ConcurrentHashMap<String, Pair<File, String>>()   // id → (file being written, mime type)
    private val ids = AtomicInteger()

    @JavascriptInterface fun close() { main.post { onClose() } }

    /** The page is drawn: the "Opening…" cover can go. */
    @JavascriptInterface fun ready() { main.post { NotesWeb.ready.value = true } }

    /** A note on a passage: opens the native note page (writing with the pen). */
    @JavascriptInterface fun openNote(highlightId: Long) { main.post { onNote(highlightId) } }

    /** The page's handwriting pad moved or closed ([on] false): the native pen pad follows it. */
    @JavascriptInterface fun penPad(on: Boolean, x: Float, y: Float, w: Float, h: Float, pageWidth: Float) {
        main.post { NotesWeb.penRect.value = if (on && w > 0 && h > 0 && pageWidth > 0) floatArrayOf(x, y, w, h, pageWidth) else null }
    }

    /** The page has read the strokes: the native pad is emptied. */
    @JavascriptInterface fun penPadClear() { main.post { NotesWeb.pad?.clear() } }

    /** Writing in a person, concept or freehand note: opens its paper page. */
    @JavascriptInterface fun openPaper(kind: String, name: String) { main.post { if (NotesWeb.ready.value) { NotesWeb.penRect.value = null; KnowPaperNav.request.value = kind to name } } }

    @JavascriptInterface fun openDoc(docId: Long, highlightId: Long, page: Int) { main.post { onOpen(docId, highlightId, page) } }

    @JavascriptInterface fun fileBegin(name: String, mime: String): String {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }?.forEach { it.delete() }
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]+"), " ").trim().ifBlank { "export" }.take(150)
        val f = File(dir, safe)
        f.delete()
        val id = "f" + ids.incrementAndGet()
        files[id] = f to mime.ifBlank { "application/octet-stream" }
        return id
    }

    @JavascriptInterface fun fileChunk(id: String, base64: String) {
        val (f, _) = files[id] ?: return
        FileOutputStream(f, true).use { it.write(Base64.decode(base64, Base64.DEFAULT)) }
    }

    /** Finishes a file: [mode] "share" opens the share sheet, "save" copies it to Documents/Marginalia. Returns what to tell the reader. */
    @JavascriptInterface fun fileEnd(id: String, mode: String): String {
        val (f, mime) = files.remove(id) ?: return "The file went missing."
        return if (mode == "save") runCatching { save(f, mime) }.getOrElse { "Could not save: ${it.message}" }
        else runCatching {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, f.name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            main.post { context.startActivity(Intent.createChooser(send, "Share ${f.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            ""
        }.getOrElse { "Could not share: ${it.message}" }
    }

    private fun save(f: File, mime: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/Marginalia")
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: error("no place to save")
            context.contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Marginalia").apply { mkdirs() }
            f.copyTo(File(dir, f.name), overwrite = true)
        }
        f.delete()
        return "Saved to Documents/Marginalia/${f.name}"
    }
}
