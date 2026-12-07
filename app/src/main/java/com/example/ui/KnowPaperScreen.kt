package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.StorageManager
import com.example.reader.Knowledge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Asks for the paper page of a person, concept or freehand note (its kind and name). */
object KnowPaperNav {
    val request = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, String>?>(null)
}

/**
 * Writing in a person, concept or freehand note with the pen, on the tablet: the note's own writing above a
 * sheet of ruled paper ([PaperEditor]). Saved as you go, in the note's Markdown file; the handwriting is kept
 * beside it (p-/k-/f-<name>), as the notes view's pages show it.
 */
@Composable
fun KnowPaperScreen(kind: String, name: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val k = remember(kind) { runCatching { Knowledge.Kind.of(kind) }.getOrNull() }
    var loaded by remember(kind, name) { mutableStateOf<String?>(null) }
    var text by remember(kind, name) { mutableStateOf("") }
    var names by remember { mutableStateOf<List<String>>(emptyList()) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(kind, name) {
        withContext(Dispatchers.IO) {
            val root = StorageManager.getRootDirectory(context)
            val e = k?.let { runCatching { Knowledge.read(root, it, name) }.getOrNull() }
            if (e == null) error = "This note could not be found." else { text = e.writing.trimEnd(); loaded = text }
            names = runCatching { Knowledge.list(root).map { it.name } }.getOrDefault(emptyList())
        }
    }
    suspend fun save() {
        val kk = k ?: return
        if (loaded == null || text == loaded) return
        val t = text
        withContext(Dispatchers.IO) {
            runCatching { Knowledge.update(StorageManager.getRootDirectory(context), kk, name, null, null, t) }
                .onSuccess { loaded = t }.onFailure { error = "Could not save: ${it.message}" }
        }
    }
    LaunchedEffect(text) { delay(900); save() }
    val scope = rememberCoroutineScope()
    var full by remember { mutableStateOf(false) }
    val close = { scope.launch { save(); onClose() }; Unit }
    BackHandler { close() }

    Column(Modifier.fillMaxSize().background(PaperBg).statusBarsPadding().navigationBarsPadding()) {
        if (!full) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                PaperButton("‹ Back") { close() }
            }
            Box(Modifier.fillMaxWidth().height(1.5.dp).background(PaperInk))
        }
        if (loaded == null) {
            Text(error.ifBlank { "Opening…" }, fontSize = 18.sp, color = PaperInk, modifier = Modifier.padding(40.dp))
            return@Column
        }
        val prefix = when (k) { Knowledge.Kind.PERSON -> "p"; Knowledge.Kind.CONCEPT -> "k"; else -> "f" }
        PaperEditor(
            text = text, onText = { text = it }, inkKey = "$prefix-$name",
            suggest = { q -> names.filter { it.contains(q, ignoreCase = true) }.sortedBy { !it.startsWith(q, true) }.take(8) },
            modifier = Modifier.fillMaxWidth().weight(1f),
            onFullScreen = { full = it },
        ) {
            Text(when (k) { Knowledge.Kind.PERSON -> "PERSON"; Knowledge.Kind.CONCEPT -> "CONCEPT"; else -> "FREEHAND NOTE" },
                fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperGrey)
            Text(name, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp, color = PaperInk, modifier = Modifier.padding(top = 6.dp))
            if (error.isNotBlank()) Text(error, fontSize = 14.sp, color = PaperInk, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
