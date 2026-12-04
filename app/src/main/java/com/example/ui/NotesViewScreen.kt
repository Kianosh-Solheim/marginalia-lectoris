package com.example.ui

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.example.server.WebServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Asks for the notes view to open at a page of its own (a hash such as "#/notes/n/12"). */
object NotesViewNav {
    val request = MutableStateFlow<String?>(null)
}

/**
 * The notes view on the tablet: the web view's notes (tree, note pages, people, concepts, graph, export) in a
 * WebView signed in with the app's own token. tablet.js makes it a touch and pen place (drawers in portrait,
 * columns in landscape) and talks to the app through [Bridge]: close, open a book at a note, and hand over a
 * finished export to share or save.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun NotesViewScreen(startHash: String, onClose: () -> Unit, onOpenDocument: (docId: Long, highlightId: Long, page: Int) -> Unit) {
    val context = LocalContext.current
    val running by WebServer.running
    var port by remember { mutableStateOf(WebServer.port()) }
    var waited by remember { mutableStateOf(false) }
    var startedHere by remember { mutableStateOf(false) }
    var web by remember { mutableStateOf<WebView?>(null) }
    LaunchedEffect(Unit) {
        if (!WebServer.running.value) { WebServer.start(context); startedHere = true }
        repeat(60) { if (WebServer.port() != null && WebServer.running.value) { port = WebServer.port(); return@LaunchedEffect }; delay(250) }
        waited = true
    }
    // The server was started only for this: stop it again when the notes view closes.
    DisposableEffect(Unit) { onDispose { if (startedHere) WebServer.stop(context) } }
    // Another page asked for while the notes view is open (from the reader's notes panel).
    val asked by NotesViewNav.request.collectAsState()
    LaunchedEffect(asked, web) {
        val h = asked ?: return@LaunchedEffect
        val w = web ?: return@LaunchedEffect
        NotesViewNav.request.value = null
        w.evaluateJavascript("location.hash=" + org.json.JSONObject.quote(h), null)
    }
    BackHandler {
        val w = web
        if (w == null) onClose() else w.evaluateJavascript("window.tabletBack ? (tabletBack(), 1) : MLTablet.close()", null)
    }
    val bridge = remember { Bridge(context.applicationContext, onClose, onOpenDocument) }
    SideEffect { bridge.onClose = onClose; bridge.onOpen = onOpenDocument }
    Box(Modifier.fillMaxSize().background(Color.White).statusBarsPadding().navigationBarsPadding()) {
        val p = port
        if (p == null || !running) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (waited) "The notes view could not start. Close it and try again." else "Opening the notes…", fontSize = 16.sp, color = Color.Black)
            }
        } else {
            val next = URLEncoder.encode(startHash.ifBlank { "#/notes" }, "UTF-8")
            val url = "http://127.0.0.1:$p/api/local-login?t=${WebServer.localToken}&next=$next"
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                        webViewClient = WebViewClient()
                        webChromeClient = WebChromeClient()
                        addJavascriptInterface(bridge, "MLTablet")
                        loadUrl(url)
                        web = this
                    }
                },
                onRelease = { web = null; it.destroy() },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/** What the page may ask of the app. Calls come on a WebView thread; the UI work goes to the main thread. */
private class Bridge(
    private val context: Context,
    var onClose: () -> Unit,
    var onOpen: (Long, Long, Int) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val files = ConcurrentHashMap<String, Pair<File, String>>()   // id → (file being written, mime type)
    private val ids = AtomicInteger()

    @JavascriptInterface fun close() { main.post { onClose() } }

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
