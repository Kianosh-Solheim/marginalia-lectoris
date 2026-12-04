package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.reader.PageCapture
import com.example.reader.TabletLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val CInk = Color.Black
private val CGrey = Color(0xFF52525B)
private val CNotice = Color(0xFFFEF3C7)

/** A physical book to put a page in: on the tablet, or made on this phone and not sent yet. */
private data class CaptureBook(val uuid: String, val title: String, val location: String, val waiting: Boolean)

private sealed class CaptureStep {
    object Choose : CaptureStep()
    object NewBook : CaptureStep()
    object Reading : CaptureStep()
    class Check(val p: PageCapture.Processed) : CaptureStep()
    class Compare(val p: PageCapture.Processed, val printed: String, val earlier: PageCapture.Earlier) : CaptureStep()
    class Saved(val printed: String) : CaptureStep()
    class Failed(val message: String) : CaptureStep()
}

/**
 * "Photograph a page": choose the physical book (or make one), take the photo, check the page number read
 * off it, and keep it for the tablet. A page taken before (the same number) is shown side by side with the
 * earlier photo first, since the number may have been misread: replace it (its notes stay), keep both, or
 * give the right number. [bookUuid]: start with this book chosen.
 */
@Composable
fun PageCaptureFlow(bookUuid: String? = null, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val remote by TabletLink.remoteBooks
    val queueChanges by PageCapture.changes.collectAsState()
    val prefs = remember { context.getSharedPreferences("page_capture", android.content.Context.MODE_PRIVATE) }
    val books = remember(remote, queueChanges) {
        PageCapture.newBooks(context).map { CaptureBook(it.uuid, it.title, listOf(it.room, it.shelf).filter { s -> s.isNotBlank() }.joinToString(", "), true) } +
            remote.filter { it.physical }.map { CaptureBook(it.uuid, it.title, it.location, false) }
    }
    val waitingPages = remember(queueChanges) { PageCapture.queued(context).size }
    var chosen by remember { mutableStateOf(bookUuid ?: prefs.getString("lastBook", null)?.takeIf { u -> books.any { it.uuid == u } }) }
    var step by remember { mutableStateOf<CaptureStep>(if (bookUuid != null) CaptureStep.Reading else CaptureStep.Choose) }
    val book = books.firstOrNull { it.uuid == chosen }

    val photoFile = remember { File(File(context.cacheDir, "page-capture").apply { mkdirs() }, "camera.jpg") }
    var photoUri by remember { mutableStateOf<Uri?>(null) }
    val read: (Uri) -> Unit = { uri ->
        step = CaptureStep.Reading
        scope.launch {
            step = runCatching { PageCapture.process(context, uri) }.fold(
                onSuccess = { p -> if (p.lineCount < 2) CaptureStep.Failed("Little or no text was found in the photo. Hold the phone over the page in good light, with the whole page in view.") else CaptureStep.Check(p) },
                onFailure = { CaptureStep.Failed("The photo could not be read: ${it.message ?: it.javaClass.simpleName}") })
            runCatching { photoFile.delete() }
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = photoUri
        if (ok && u != null) { read(u) } else if (step is CaptureStep.Reading) { step = CaptureStep.Choose }
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) { read(uri) } else if (step is CaptureStep.Reading) { step = CaptureStep.Choose }
    }
    val takePhoto: () -> Unit = {
        runCatching {
            photoFile.delete()
            val u = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photoFile)
            photoUri = u
            step = CaptureStep.Reading
            camera.launch(u)
        }.onFailure { Toast.makeText(context, "No camera app could be opened. Choose a photo already taken instead.", Toast.LENGTH_LONG).show(); step = CaptureStep.Choose }
    }
    // Straight to the camera when the book was given.
    LaunchedEffect(Unit) { if (bookUuid != null) takePhoto() }

    fun keep(p: PageCapture.Processed, printed: String, mode: String) {
        val b = book ?: return
        PageCapture.enqueue(context, p, b.uuid, b.title, printed, mode)
        prefs.edit().putString("lastBook", b.uuid).apply()
        TabletLink.syncSoon(context, 500)
        step = CaptureStep.Saved(com.example.reader.PhysicalBooks.cleanLabel(printed))
    }
    fun save(p: PageCapture.Processed, printed: String) {
        val b = book ?: return
        val earlier = PageCapture.earlier(context, b.uuid, printed)
        if (earlier != null) step = CaptureStep.Compare(p, printed, earlier) else keep(p, printed, "ask")
    }

    Dialog(onDismissRequest = { if (step !is CaptureStep.Reading) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Color.White) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Photograph a page", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = CInk, modifier = Modifier.weight(1f))
                    if (step !is CaptureStep.Reading) InkButton("Close", onClick = onDismiss, minHeight = 44.dp)
                }
                book?.let { b ->
                    Text(b.title + if (b.location.isNotBlank()) "  ·  ${b.location}" else "", fontSize = 14.sp, color = CGrey)
                }
                when (val s = step) {
                    CaptureStep.Choose -> {
                        Text("Which book is it?", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        if (books.isEmpty()) Text("No physical books yet. Add the book first: a printed book on your shelf, with where it is kept.", fontSize = 14.sp, color = CGrey)
                        books.forEach { b ->
                            val on = b.uuid == chosen
                            Row(Modifier.fillMaxWidth().border(if (on) 2.dp else 1.dp, CInk).background(if (on) Color(0xFFF4F4F5) else Color.White).clickable { chosen = b.uuid }.padding(12.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(b.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = CInk)
                                    val sub = listOfNotNull(b.location.ifBlank { null }, if (b.waiting) "made on this phone, goes to the tablet at the next sync" else null).joinToString(" · ")
                                    if (sub.isNotBlank()) Text(sub, fontSize = 12.sp, color = CGrey)
                                }
                                if (on) Text("✓", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        InkButton("+ New physical book…", onClick = { step = CaptureStep.NewBook }, minHeight = 44.dp)
                        if (waitingPages > 0) Text("$waitingPages page${if (waitingPages == 1) "" else "s"} waiting to go to the tablet (sent when it is in reach).", fontSize = 13.sp, color = CInk, modifier = Modifier.fillMaxWidth().background(CNotice).padding(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Take the photo", filled = true, enabled = book != null, onClick = takePhoto, minHeight = 48.dp)
                            InkButton("Choose a photo", enabled = book != null, onClick = { step = CaptureStep.Reading; gallery.launch("image/*") }, minHeight = 48.dp)
                        }
                    }
                    CaptureStep.NewBook -> NewPhysicalBookForm(
                        onCancel = { step = CaptureStep.Choose },
                        onMade = { uuid -> chosen = uuid; step = CaptureStep.Choose }
                    )
                    CaptureStep.Reading -> {
                        Text("Reading the page…", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("The words and the page number are read on this phone.", fontSize = 13.sp, color = CGrey)
                    }
                    is CaptureStep.Check -> {
                        var printed by remember(s) { mutableStateOf(s.p.printed) }
                        PhotoBox(s.p.photo, Modifier.fillMaxWidth().heightIn(max = 380.dp))
                        Text("${s.p.words.length()} words read.", fontSize = 13.sp, color = CGrey)
                        Text(if (s.p.printed.isBlank()) "No page number was found. Type the number printed on the page:" else "Page number read off the page (correct it if it is wrong):", fontSize = 14.sp)
                        NumberField(printed) { printed = it }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Save page", filled = true, onClick = { save(s.p, printed) }, minHeight = 48.dp)
                            InkButton("Take it again", onClick = takePhoto, minHeight = 48.dp)
                        }
                    }
                    is CaptureStep.Compare -> {
                        var other by remember(s) { mutableStateOf("") }
                        Text("Page ${s.printed} is in the book already", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text("Compare the two photos: the page number is read from the photo and may be wrong.", fontSize = 13.sp, color = CGrey)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("TAKEN BEFORE", fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                val before = s.earlier.queued?.let { PageCapture.photo(it) } ?: s.earlier.tabletPageId?.let { PageCapture.cachedThumb(context, book!!.uuid, it) }
                                if (before != null) PhotoBox(before, Modifier.fillMaxWidth().height(300.dp))
                                else Box(Modifier.fillMaxWidth().height(300.dp).border(1.dp, CInk).padding(8.dp), contentAlignment = Alignment.Center) {
                                    Text("The earlier photo is on the tablet and not on this phone yet.", fontSize = 12.sp, color = CGrey)
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("NOW", fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                PhotoBox(s.p.photo, Modifier.fillMaxWidth().height(300.dp))
                            }
                        }
                        InkButton("Replace the earlier photo (its notes stay)", filled = true, minHeight = 48.dp, onClick = {
                            val q = s.earlier.queued
                            if (q != null) { PageCapture.remove(context, q); keep(s.p, s.printed, q.mode) }
                            else keep(s.p, s.printed, "replace:${s.earlier.tabletPageId}")
                        })
                        InkButton("Keep both", minHeight = 48.dp, onClick = { keep(s.p, s.printed, "add") })
                        Text("It is another page; its number is:", fontSize = 14.sp)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.weight(1f)) { NumberField(other) { other = it } }
                            InkButton("Save as that page", enabled = other.isNotBlank(), minHeight = 48.dp, onClick = { save(s.p, other) })
                        }
                        InkButton("Don't keep the new photo", quiet = true, onClick = { step = CaptureStep.Choose })
                    }
                    is CaptureStep.Saved -> {
                        Text(if (s.printed.isBlank()) "Page saved." else "Page ${s.printed} saved.", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        val reach = TabletLink.reachable.value
                        Text(if (reach == false) "It goes to the tablet when you are back on its Wi‑Fi. There you can read it, select the text, highlight and take notes, on the tablet and in the web view."
                            else "It is on its way to the tablet. There you can read it, select the text, highlight and take notes, on the tablet and in the web view.", fontSize = 14.sp, color = CGrey)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Photograph the next page", filled = true, onClick = takePhoto, minHeight = 48.dp)
                            InkButton("Done", onClick = onDismiss, minHeight = 48.dp)
                        }
                    }
                    is CaptureStep.Failed -> {
                        Text(s.message, fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Try again", filled = true, onClick = takePhoto, minHeight = 48.dp)
                            InkButton("Back", onClick = { step = CaptureStep.Choose }, minHeight = 48.dp)
                        }
                    }
                }
            }
        }
    }
}

/** Title, author and where the book is kept. Made on the tablet at once when it is in reach, else at the next sync. */
@Composable
private fun NewPhysicalBookForm(onCancel: () -> Unit, onMade: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var author by remember { mutableStateOf("") }
    var room by remember { mutableStateOf("") }
    var shelf by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Text("New physical book", fontWeight = FontWeight.Bold, fontSize = 17.sp)
    LabeledField("TITLE", title, "The book's title") { title = it }
    LabeledField("AUTHOR", author, "Who wrote it") { author = it }
    LabeledField("ROOM", room, "e.g. Living room") { room = it }
    LabeledField("SHELF", shelf, "e.g. Bookcase by the window, shelf 3") { shelf = it }
    LabeledField("NOTE", note, "Anything else (optional)") { note = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        InkButton(if (busy) "Adding…" else "Add the book", filled = true, enabled = title.isNotBlank() && !busy, minHeight = 48.dp, onClick = {
            busy = true
            scope.launch {
                val b = PageCapture.addNewBook(context, title, author, room, shelf, note)
                // Made on the tablet now if it can be reached; otherwise it waits with the pages.
                if (TabletLink.link(context) != null) withContext(Dispatchers.IO) { TabletLink.createPhysicalNow(context, b) }
                busy = false
                onMade(b.uuid)
            }
        })
        InkButton("Cancel", onClick = onCancel, minHeight = 48.dp)
    }
}

@Composable
private fun LabeledField(label: String, value: String, placeholder: String, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp)
        BasicTextField(value, onChange, singleLine = true, textStyle = TextStyle(fontSize = 16.sp, color = CInk), cursorBrush = SolidColor(CInk),
            modifier = Modifier.fillMaxWidth().border(1.5.dp, CInk).padding(horizontal = 12.dp, vertical = 12.dp),
            decorationBox = { inner -> Box { if (value.isEmpty()) Text(placeholder, fontSize = 16.sp, color = Color(0xFF71717A)); inner() } })
    }
}

@Composable
private fun NumberField(value: String, onChange: (String) -> Unit) {
    BasicTextField(value, { onChange(it.take(12)) }, singleLine = true, textStyle = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold, color = CInk),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text), cursorBrush = SolidColor(CInk),
        modifier = Modifier.widthIn(min = 120.dp).border(1.5.dp, CInk).padding(horizontal = 12.dp, vertical = 8.dp),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text("e.g. 42 or xiv", fontSize = 16.sp, color = Color(0xFF71717A)); inner() } })
}

@Composable
private fun PhotoBox(file: File, modifier: Modifier) {
    val bmp by produceState<Bitmap?>(null, file.path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= 900) sample *= 2
                BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
    }
    Box(modifier.border(1.dp, CInk), contentAlignment = Alignment.Center) {
        bmp?.let { Image(it.asImageBitmap(), contentDescription = "Photo of the page", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
    }
}
