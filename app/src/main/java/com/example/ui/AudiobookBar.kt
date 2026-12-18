package com.example.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookPlayer
import com.example.reader.Audiobooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

/**
 * The audiobook bar at the bottom of the reader (e-ink style: black on white, few redraws):
 * play/pause, 30 s back/forward, chapter back/forward, the place, speed, sleep timer, and the files.
 * Without audio yet it offers to add the files.
 */
@Composable
fun AudiobookBar(document: DocumentEntity, onClose: () -> Unit, onUseTts: (() -> Unit)?, modifier: Modifier = Modifier, onBeforePlay: () -> Unit = {}, slim: Boolean = false) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changes by Audiobooks.changes.collectAsState()
    var has by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf("") }
    LaunchedEffect(document.id, changes) {
        has = withContext(Dispatchers.IO) { Audiobooks.migrate(context, document); Audiobooks.has(context, document.id) }
        if (has == true) AudiobookPlayer.load(context, document.id, document.title)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var n = 0; var err = ""
            for (u in uris) {
                busy = "Copying ${++n} of ${uris.size}…"
                withContext(Dispatchers.IO) {
                    runCatching {
                        val name = context.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "audio.mp3"
                        val tmp = Audiobooks.incoming(context)
                        context.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 256 * 1024) } }
                        try { Audiobooks.add(context, document, tmp, name) } finally { tmp.delete() }
                    }.onFailure { err = it.message ?: "Could not add the file" }
                }
            }
            busy = ""
            if (err.isNotBlank()) Toast.makeText(context, err, Toast.LENGTH_LONG).show()
        }
    }
    val st by AudiobookPlayer.state.collectAsState()
    var showFiles by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var noteAtMs by remember { mutableStateOf<Long?>(null) }
    val pagePhoto = rememberPagePhoto(document)

    var expanded by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    // Docked under the text (the reader gives it room), never over it: a rule along the top edge.
    Column(modifier.fillMaxWidth().background(Color.White).topRule()) {
        if (has == false || busy.isNotBlank()) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (busy.isNotBlank()) busy else "No audiobook for this book yet.", modifier = Modifier.weight(1f), fontSize = 14.sp)
                    if (busy.isBlank()) InkButton("Add audio files…", filled = true, onClick = { pick.launch(AUDIO_PICK_TYPES) })
                    if (onUseTts != null && busy.isBlank()) InkButton("Read aloud (TTS)", onClick = onUseTts)
                    InkButton("×", onClick = onClose)
                }
                if (busy.isBlank()) Text("One .m4b or .opus with chapters, all the .mp3 or .opus files at once (they are put in name order), or a DAISY talking book (.zip). They are kept in the book’s folder: “Audiobook – title”. You can also add them in the web view, on the book’s page.", fontSize = 12.sp, color = Color(0xFF52525B))
            }
            return@Column
        }
        if (has == null || st.docId != document.id) { Text("Loading the audiobook…", fontSize = 13.sp, modifier = Modifier.padding(14.dp)); return@Column }
        val dur = st.durationMs.coerceAtLeast(1)
        val frac = (st.positionMs.toFloat() / dur).coerceIn(0f, 1f)
        val playPause = { if (!st.playing) onBeforePlay(); AudiobookPlayer.toggle(context) }

        // Full screen: one slim line that stays put; the progress is the thick part of the rule above it.
        if (slim && !expanded) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).drawBehind { drawRect(Color.Black, size = androidx.compose.ui.geometry.Size(size.width * frac, 3.dp.toPx())) }.padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PlayPauseButton(st.playing, playPause, width = 40.dp, height = 34.dp)
                Text(st.chapter.ifBlank { document.title }, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(clock(st.positionMs), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFF3F3F46))
                ListenKey("⌃", { expanded = true }, width = 40.dp, height = 34.dp, description = "Show the whole player")
            }
            return@Column
        }

        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SmallCover(document, 34.dp, 50.dp)
                Column(Modifier.weight(1f)) {
                    Text(st.chapter.ifBlank { document.title }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val left = ((st.durationMs - st.positionMs) / st.speed.coerceAtLeast(0.5f)).toLong()
                    Text("${clock(st.positionMs)} / ${clock(st.durationMs)} · ${clock(left)} left" + (if (st.speed != 1f) " at ${"%.2g".format(st.speed)}×" else ""),
                        fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Color(0xFF3F3F46), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (pagePhoto.available) InkButton("Page", icon = Icons.Outlined.PhotoCamera, onClick = pagePhoto.takePhoto)
                InkButton("Note here", onClick = { noteAtMs = st.positionMs })
                Box {
                    InkButton("⋯", onClick = { menu = true })
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, modifier = Modifier.background(Color.White)) {
                        DropdownMenuItem(text = { Text("Speed: ${"%.2g".format(st.speed)}×") }, onClick = {
                            val speeds = listOf(0.8f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)
                            AudiobookPlayer.setSpeed(speeds[(speeds.indexOfFirst { it >= st.speed - 0.01f } + 1) % speeds.size])
                        })
                        DropdownMenuItem(text = { Text(when { st.sleepAtChapterEnd -> "Sleep: at the chapter end"; st.sleepAt > 0 -> "Sleep: in ${((st.sleepAt - System.currentTimeMillis()) / 60000 + 1)} min"; else -> "Sleep timer…" }) },
                            onClick = { menu = false; showSleep = true })
                        DropdownMenuItem(text = { Text("Chapters and files…") }, onClick = { menu = false; showFiles = true })
                        if (document.filePath.endsWith(".epub", ignoreCase = true)) DropdownMenuItem(text = { Text("Export EPUB with audio…") }, onClick = { menu = false; showExport = true })
                        DropdownMenuItem(text = { Text("Start from a photo of the page") }, onClick = { menu = false; pagePhoto.takePhoto() })
                        DropdownMenuItem(text = { Text("Start from a photo already taken…") }, onClick = { menu = false; pagePhoto.choosePhoto() })
                        if (onUseTts != null) DropdownMenuItem(text = { Text("Read aloud with a voice instead") }, onClick = { menu = false; onUseTts() })
                    }
                }
                if (slim) InkButton("⌄", onClick = { expanded = false })
                InkButton("×", onClick = onClose)
            }
            // The place in the whole book: tap anywhere on the line to go there.
            Box(Modifier.fillMaxWidth().height(18.dp).pointerInput(dur) {
                detectTapGestures { off -> AudiobookPlayer.seekTo((off.x / size.width.coerceAtLeast(1) * dur).toLong()) }
            }) {
                Box(Modifier.align(Alignment.CenterStart).fillMaxWidth().height(2.dp).background(Color(0xFFD4D4D8)))
                AudiobookPlayer.chapters().forEach { (_, ms) -> Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(ms.toFloat() / dur).height(10.dp).wrapContentWidth(Alignment.End).width(1.dp).background(Color(0xFF71717A))) }
                Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(frac).height(4.dp).background(Color.Black))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)) {
                ListenKey("|◁", { AudiobookPlayer.chapterStep(-1) }, width = 52.dp, description = "Previous chapter")
                ListenKey("−30", { AudiobookPlayer.skip(-30_000) }, description = "Back 30 seconds")
                PlayPauseButton(st.playing, playPause)
                ListenKey("+30", { AudiobookPlayer.skip(30_000) }, description = "Forward 30 seconds")
                ListenKey("▷|", { AudiobookPlayer.chapterStep(1) }, width = 52.dp, description = "Next chapter")
            }
            // While a computer makes this book's sync map (Marginalia Companion), its progress.
            CompanionBookLine(document.uuid)
        }
    }

    noteAtMs?.let { ms ->
        var sentence by remember(ms) { mutableStateOf<String?>(null) }
        var note by remember(ms) { mutableStateOf("") }
        LaunchedEffect(ms) { sentence = withContext(Dispatchers.IO) { com.example.reader.AudiobookNotes.sentenceAt(context, document, ms) } }
        Dialog(onDismissRequest = { noteAtMs = null }) {
            Column(Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Note at ${clock(ms)}", fontWeight = FontWeight.Bold)
                val sn = sentence
                if (sn == null) Text("Finding the sentence…", fontSize = 13.sp, color = Color(0xFF52525B))
                else if (sn.isBlank()) Text("No sentence map yet, so the note goes to the chapter with this time. Sync the audiobook with the text (web view) to place notes in the text.", fontSize = 12.sp, color = Color(0xFF52525B))
                else Text("“$sn”", fontSize = 15.sp, fontFamily = FontFamily.Serif)
                OutlinedTextField(note, { note = it }, label = { Text("Your note (optional)") }, modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp),
                    colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Color.Black, unfocusedBorderColor = Color.Black, cursorColor = Color.Black))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Spacer(Modifier.weight(1f))
                    InkButton("Cancel", onClick = { noteAtMs = null })
                    InkButton("Save", filled = true, onClick = {
                        val text = note
                        noteAtMs = null
                        scope.launch {
                            runCatching { withContext(Dispatchers.IO) { com.example.reader.AudiobookNotes.noteAt(context, document, ms, text, st.chapter) } }
                                .onSuccess { Toast.makeText(context, "Note saved", Toast.LENGTH_SHORT).show(); com.example.reader.TabletLink.syncSoon(context) }
                                .onFailure { Toast.makeText(context, it.message ?: "Could not save the note", Toast.LENGTH_LONG).show() }
                        }
                    })
                }
            }
        }
    }
    if (showExport) ReadAlongExportDialog(document, onDismiss = { showExport = false })

    if (showSleep) Dialog(onDismissRequest = { showSleep = false }) {
        Column(Modifier.background(Color.White).border(1.dp, Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Stop playing after…", fontWeight = FontWeight.Bold)
            listOf(10, 15, 30, 45, 60).forEach { m -> InkButton("$m minutes", onClick = { AudiobookPlayer.sleep(m); showSleep = false }) }
            InkButton("The end of this chapter", onClick = { AudiobookPlayer.sleep(-1); showSleep = false })
            InkButton("Off", onClick = { AudiobookPlayer.sleep(0); showSleep = false })
        }
    }
    if (showFiles) Dialog(onDismissRequest = { showFiles = false }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).background(Color.White).border(1.dp, Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Chapters", fontWeight = FontWeight.Bold)
            LazyColumn(Modifier.weight(1f, fill = false)) {
                itemsIndexed(AudiobookPlayer.chapters()) { i, (t, ms) ->
                    Row(Modifier.fillMaxWidth().clickable { AudiobookPlayer.seekTo(ms); showFiles = false }.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(clock(ms), fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.width(70.dp))
                        Text(t, fontWeight = if (i == st.chapterIndex) FontWeight.Bold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                InkButton("Add more files…", onClick = { showFiles = false; pick.launch(AUDIO_PICK_TYPES) })
                InkButton("Remove the audiobook", onClick = {
                    showFiles = false
                    scope.launch { withContext(Dispatchers.IO) { Audiobooks.remove(context, document, null) }; Toast.makeText(context, "Audiobook removed from the tablet", Toast.LENGTH_SHORT).show() }
                })
                InkButton("Close", onClick = { showFiles = false })
            }
        }
    }
}

/**
 * What the file picker offers: audio, and Ogg/Opus files that the file manager does not know as audio
 * (".opus" is often typed as an unknown file). A file that is not audio is turned away by its name.
 */
private val AUDIO_PICK_TYPES = arrayOf("audio/*", "application/ogg", "application/x-ogg", "application/zip", "application/x-zip-compressed", "application/octet-stream")
