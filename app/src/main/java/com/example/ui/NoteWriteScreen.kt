package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.StorageManager
import com.example.data.local.DocumentEntity
import com.example.data.local.HighlightEntity
import com.example.reader.Knowledge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** Asks for the native note page of a note on a passage (its highlight id). */
object NoteWriteNav {
    val request = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
}

/**
 * A note on a passage, native on the tablet: its text above a sheet of ruled paper to write on with the pen
 * ([PaperEditor]: Convert to text adds the page to the note; the handwriting is kept, one tap away). The
 * keyboard opens only on Type. Links, mentions and the graph are on the notes view's page ([onOpenWeb]).
 */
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
    var title by remember(note.id) { mutableStateOf(TextFieldValue(note.title)) }
    var body by remember(note.id) { mutableStateOf(note.userNotes) }
    var knowledgeNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var cover by remember(document?.id) { mutableStateOf<Bitmap?>(null) }
    var full by remember { mutableStateOf(false) }

    fun save() {
        if (title.text != note.title || body != note.userNotes) onSave(note.copy(title = title.text.ifBlank { note.title }, userNotes = body))
    }
    LaunchedEffect(title.text, body) { delay(900); save() }
    BackHandler { save(); onClose() }

    LaunchedEffect(note.id) {
        knowledgeNames = withContext(Dispatchers.IO) { runCatching { Knowledge.list(StorageManager.getRootDirectory(context)).map { it.name } }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(document?.id) { cover = document?.let { withContext(Dispatchers.IO) { coverOf(context, it) } } }

    Column(Modifier.fillMaxSize().background(PaperBg).statusBarsPadding().navigationBarsPadding()) {
        if (!full) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PaperButton("‹ Notes") { save(); onClose() }
                Spacer(Modifier.weight(1f))
                PaperButton("Links & graph", boxed = true) { save(); onOpenWeb() }
                if (document != null) PaperButton("Show in book", boxed = true) { save(); onOpenBook() }
            }
            Box(Modifier.fillMaxWidth().height(1.5.dp).background(PaperInk))
        }
        PaperEditor(
            text = body, onText = { body = it }, inkKey = "h${note.id}",
            suggest = { q -> (knowledgeNames + otherTitles).distinct().filter { it.isNotBlank() && it.contains(q, ignoreCase = true) }.sortedBy { !it.startsWith(q, true) }.take(8) },
            modifier = Modifier.fillMaxWidth().weight(1f),
            onFullScreen = { full = it },
        ) {
            Text(listOfNotNull(note.chapterTitle.ifBlank { null }, note.printedPageLabel.ifBlank { null }?.let { "p. $it" }).joinToString(" · ").ifBlank { document?.title.orEmpty() },
                fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperGrey, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(title, { title = it }, textStyle = TextStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 30.sp, lineHeight = 36.sp, color = PaperInk),
                cursorBrush = SolidColor(PaperInk), modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.Top) {
                cover?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.width(60.dp).height(90.dp).border(1.dp, PaperInk).clickable { save(); onOpenBook() }) }
                Column(Modifier.weight(1f)) {
                    Text(document?.title ?: "", fontSize = 16.sp, color = PaperInk)
                    if (!document?.author.isNullOrBlank()) Text(document!!.author, fontSize = 14.sp, color = PaperGrey)
                    if (note.tags.isNotBlank()) Text(note.tags.split(',').map { it.trim().removePrefix("#") }.filter { it.isNotEmpty() }.joinToString("  ") { "#$it" },
                        fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = PaperInk, modifier = Modifier.padding(top = 6.dp))
                }
            }
            if (note.highlightedText.isNotBlank()) Row(Modifier.padding(top = 14.dp).height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(runCatching { Color(android.graphics.Color.parseColor(note.colorHex)) }.getOrDefault(PaperInk)))
                Text(note.highlightedText, fontFamily = FontFamily.Serif, fontSize = 18.sp, lineHeight = 26.sp, color = PaperInk, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
}

/** The book's cover as the library shows it: its own picture, else the cached first page. */
private fun coverOf(context: android.content.Context, d: DocumentEntity): Bitmap? = runCatching {
    d.coverUri?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }?.let { return BitmapFactory.decodeFile(it.absolutePath) }
    val dir = File(StorageManager.getRootDirectory(context), ".covers")
    listOf("pdf", "epub", "daisy", "html", "txt").map { File(dir, "${it}_${d.id}.jpg") }.firstOrNull { it.isFile && it.length() > 0 }?.let { BitmapFactory.decodeFile(it.absolutePath) }
}.getOrNull()
