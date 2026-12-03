package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.local.DocumentEntity
import com.example.reader.PhysicalBooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PbGrey = Color(0xFF52525B)
private val PbNotice = Color(0xFFFEF3C7)

/** Adding a printed book from the shelf: its title, author and where it is kept. Pages come from the phone. */
@Composable
fun NewPhysicalBookDialog(onDismiss: () -> Unit, onMade: (DocumentEntity) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var room by remember { mutableStateOf("") }
    var shelf by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(Modifier.fillMaxWidth().background(Color.White).border(2.dp, Color.Black).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("New physical book", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Text("A printed book on your shelf. Photograph a page with the phone (Photograph a page) and it appears here, with its text ready to select, highlight and take notes on.", fontSize = 13.sp, color = PbGrey)
            PbField("TITLE", title, "The book's title") { title = it }
            PbField("AUTHOR", author, "Who wrote it") { author = it }
            PbField("ROOM", room, "e.g. Living room") { room = it }
            PbField("SHELF", shelf, "e.g. Bookcase by the window, shelf 3") { shelf = it }
            PbField("NOTE", note, "Anything else (optional)") { note = it }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.weight(1f))
                InkButton("Cancel", onClick = onDismiss, enabled = !busy)
                InkButton(if (busy) "Adding…" else "Add the book", filled = true, enabled = title.isNotBlank() && !busy, onClick = {
                    busy = true
                    scope.launch {
                        runCatching { PhysicalBooks.create(context, title, author, PhysicalBooks.Location(room.trim(), shelf.trim(), note.trim())) }
                            .onSuccess { onMade(it) }
                            .onFailure { busy = false; Toast.makeText(context, it.message ?: "Could not add the book.", Toast.LENGTH_LONG).show() }
                    }
                })
            }
        }
    }
}

/**
 * A physical book's own page: where it is kept, the photos waiting for a decision (a page taken again, shown
 * side by side with the earlier photo), and the pages photographed so far, whose numbers can be corrected.
 */
@Composable
fun PhysicalBookDialog(document: DocumentEntity, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changes by PhysicalBooks.changes.collectAsState()
    val book by produceState<PhysicalBooks.Book?>(null, document.id, changes) { value = withContext(Dispatchers.IO) { PhysicalBooks.read(document) } }
    var busy by remember { mutableStateOf(false) }
    fun act(what: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { what() }.onFailure { Toast.makeText(context, it.message ?: "That did not work.", Toast.LENGTH_LONG).show() }
            busy = false
        }
    }
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.92f).background(Color.White).border(2.dp, Color.Black).verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("PHYSICAL BOOK", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp)
                    Text(document.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                }
                InkButton("Close", onClick = onDismiss, enabled = !busy)
            }
            val b = book
            if (b == null) { Text("Reading…", color = PbGrey); return@Column }

            // Where it is kept
            var room by remember(b.location) { mutableStateOf(b.location.room) }
            var shelf by remember(b.location) { mutableStateOf(b.location.shelf) }
            var note by remember(b.location) { mutableStateOf(b.location.note) }
            Text("Where it is kept", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { PbField("ROOM", room, "e.g. Living room") { room = it } }
                Box(Modifier.weight(1f)) { PbField("SHELF", shelf, "e.g. Shelf 3") { shelf = it } }
            }
            PbField("NOTE", note, "Anything else (optional)") { note = it }
            val changed = room != b.location.room || shelf != b.location.shelf || note != b.location.note
            if (changed) InkButton("Save the place", filled = true, enabled = !busy, onClick = {
                act { PhysicalBooks.setLocation(context, document, PhysicalBooks.Location(room.trim(), shelf.trim(), note.trim())) }
            })

            // Photos waiting for a decision
            if (b.pending.isNotEmpty()) {
                Text("Taken again? ${b.pending.size} photo${if (b.pending.size == 1) "" else "s"} to decide on", fontWeight = FontWeight.Bold, fontSize = 16.sp,
                    modifier = Modifier.fillMaxWidth().background(PbNotice).padding(8.dp))
                Text("These pages have the number of a page already in the book. The number is read from the photo and may be wrong, so compare them first.", fontSize = 13.sp, color = PbGrey)
                b.pending.forEach { p ->
                    val existing = b.pages.firstOrNull { it.id == p.duplicateOf }
                    var other by remember(p.id) { mutableStateOf("") }
                    Column(Modifier.fillMaxWidth().border(1.dp, Color.Black).padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Page ${p.printed}", fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("IN THE BOOK", fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                if (existing != null) PageThumb(document, existing.id, Modifier.fillMaxWidth().height(380.dp))
                                else Text("(no longer in the book)", fontSize = 12.sp, color = PbGrey)
                            }
                            Column(Modifier.weight(1f)) {
                                Text("NEW PHOTO", fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                PageThumb(document, p.id, Modifier.fillMaxWidth().height(380.dp))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Replace (notes stay)", filled = true, enabled = !busy, onClick = { act { PhysicalBooks.resolve(context, document, p.id, "replace") } })
                            InkButton("Keep both", enabled = !busy, onClick = { act { PhysicalBooks.resolve(context, document, p.id, "both") } })
                            InkButton("Discard the new one", danger = true, enabled = !busy, onClick = { act { PhysicalBooks.resolve(context, document, p.id, "discard") } })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("It is another page, number", fontSize = 13.sp)
                            Box(Modifier.width(110.dp)) { PbField(null, other, "e.g. 43") { other = it } }
                            InkButton("Save as that page", enabled = other.isNotBlank() && !busy, onClick = { act { PhysicalBooks.resolve(context, document, p.id, "renumber", other) } })
                        }
                    }
                }
            }

            // The pages
            Text(if (b.pages.isEmpty()) "No pages yet" else "${b.pages.size} page${if (b.pages.size == 1) "" else "s"} photographed", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            if (b.pages.isEmpty()) Text("On the phone: Library → the camera button (Photograph a page), then choose this book.", fontSize = 13.sp, color = PbGrey)
            PhysicalBooks.ordered(b.pages).forEachIndexed { i, p ->
                var num by remember(p.id, p.printed) { mutableStateOf(p.printed) }
                Row(Modifier.fillMaxWidth().border(0.5.dp, Color.Black).padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PageThumb(document, p.id, Modifier.width(70.dp).height(100.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (p.printed.isBlank()) "No page number" else "Page ${p.printed}", fontWeight = FontWeight.SemiBold)
                        Text("Page ${i + 1} in the file · taken " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(p.capturedAt)), fontSize = 12.sp, color = PbGrey)
                    }
                    Box(Modifier.width(90.dp)) { PbField(null, num, "number") { num = it } }
                    if (num.trim() != p.printed) InkButton("Save", enabled = !busy, onClick = { act { PhysicalBooks.renumber(context, document, p.id, num) } })
                    InkButton("Remove", danger = true, quiet = true, enabled = !busy, onClick = { act { PhysicalBooks.removePage(context, document, p.id) } })
                }
            }
        }
    }
}

@Composable
private fun PageThumb(document: DocumentEntity, pageId: String, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(null, document.id, pageId) {
        value = withContext(Dispatchers.IO) { PhysicalBooks.thumbnail(document, pageId, 600)?.let { runCatching { BitmapFactory.decodeFile(it.path) }.getOrNull() } }
    }
    Box(modifier.border(0.5.dp, Color.Black), contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), contentDescription = "Photo of the page", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun PbField(label: String?, value: String, placeholder: String, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label != null) Text(label, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp)
        BasicTextField(value, onChange, singleLine = true, textStyle = TextStyle(fontSize = 15.sp, color = Color.Black), cursorBrush = SolidColor(Color.Black),
            modifier = Modifier.fillMaxWidth().border(1.5.dp, Color.Black).padding(horizontal = 10.dp, vertical = 9.dp),
            decorationBox = { inner -> Box { if (value.isEmpty()) Text(placeholder, fontSize = 15.sp, color = Color(0xFF71717A)); inner() } })
    }
}
