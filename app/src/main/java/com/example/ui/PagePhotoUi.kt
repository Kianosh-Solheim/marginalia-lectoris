package com.example.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookPlayer
import com.example.reader.AudiobookSyncMap
import com.example.reader.Audiobooks
import com.example.reader.PagePhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** "Start from a photo of the page", for a player: [available] when the book's audiobook has a sync map. */
class PagePhotoControl(val available: Boolean, val takePhoto: () -> Unit, val choosePhoto: () -> Unit)

/** Where it has got to. */
private sealed class PhotoStep {
    object Reading : PhotoStep()
    data class Failed(val message: String) : PhotoStep()
    data class Playing(val sentence: Int, val text: String, val beganBefore: Boolean, val unsure: Boolean) : PhotoStep()
}

private const val NO_MAP = "This audiobook has no sync map yet, so the page cannot be found in the recording. Make one with Marginalia Companion first."

/**
 * Reading a printed book: take a photo of the page, and the audiobook starts at the top of that page.
 * The photo is read on this device and found in the sync map (see [PagePhoto]); playing starts at once,
 * and a small dialog shows the sentence, with one sentence back or on to correct it.
 */
@Composable
fun rememberPagePhoto(document: DocumentEntity): PagePhotoControl {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changes by Audiobooks.changes.collectAsState()
    var available by remember(document.id) { mutableStateOf(false) }
    LaunchedEffect(document.id, changes) { available = PagePhoto.canUse(context, document) }
    var step by remember { mutableStateOf<PhotoStep?>(null) }
    val photoFile = remember { File(File(context.cacheDir, "page-photo").apply { mkdirs() }, "page.jpg") }
    var photoUri by remember { mutableStateOf<Uri?>(null) }

    val find: (Uri) -> Unit = { uri ->
        step = PhotoStep.Reading
        scope.launch {
            step = when (val r = PagePhoto.locate(context, document, uri, AudiobookPlayer.state.value.positionMs)) {
                is PagePhoto.Outcome.Found -> {
                    // Straight there and playing; not through the reader's "start here", which would go to the reader's page.
                    if (AudiobookPlayer.state.value.docId != document.id) AudiobookPlayer.load(context, document.id, document.title)
                    AudiobookPlayer.seekTo(r.ms)
                    if (!AudiobookPlayer.state.value.playing) AudiobookPlayer.play(context)
                    PhotoStep.Playing(r.sentence, r.text, r.beganBefore, r.confidence < 0.25)
                }
                is PagePhoto.Outcome.Failed -> PhotoStep.Failed(r.message)
            }
            runCatching { photoFile.delete() }
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok -> val u = photoUri; if (ok && u != null) find(u) }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? -> if (uri != null) find(uri) }

    val takePhoto: () -> Unit = {
        if (!available) step = PhotoStep.Failed(NO_MAP)
        else runCatching {
            photoFile.delete()
            val u = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photoFile)
            photoUri = u
            camera.launch(u)
        }.onFailure { Toast.makeText(context, "No camera app could be opened. Choose a photo already taken instead.", Toast.LENGTH_LONG).show() }
    }
    val choosePhoto: () -> Unit = { if (!available) step = PhotoStep.Failed(NO_MAP) else gallery.launch("image/*") }

    step?.let { s ->
        Dialog(onDismissRequest = { if (s !is PhotoStep.Reading) step = null }) {
            Column(Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (s) {
                    PhotoStep.Reading -> {
                        Text("Finding the page", fontWeight = FontWeight.Bold)
                        Text("Reading the photo and looking for the page in the book…", fontSize = 13.sp, color = Color(0xFF52525B))
                    }
                    is PhotoStep.Failed -> {
                        Text("Page not found", fontWeight = FontWeight.Bold)
                        Text(s.message, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Spacer(Modifier.weight(1f))
                            if (available) InkButton("Try another photo", onClick = { step = null; takePhoto() })
                            InkButton("Close", onClick = { step = null })
                        }
                    }
                    is PhotoStep.Playing -> {
                        Text("Starting at", fontWeight = FontWeight.Bold)
                        Text("“${s.text}”", fontSize = 15.sp, fontFamily = FontFamily.Serif, maxLines = 5, overflow = TextOverflow.Ellipsis)
                        if (s.beganBefore) Text("This sentence begins on the page before, so it is played from its start.", fontSize = 12.sp, color = Color(0xFF52525B))
                        if (s.unsure) Text("Not quite sure of this place: check that it is the top of your page.", fontSize = 12.sp, color = Color(0xFF52525B))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val move: (Int) -> Unit = { d ->
                                scope.launch {
                                    val map = withContext(Dispatchers.IO) { AudiobookSyncMap.load(context, document) } ?: return@launch
                                    val i = (s.sentence + d).coerceIn(0, map.size - 1)
                                    AudiobookPlayer.seekTo(map.t[i])
                                    step = s.copy(sentence = i, text = map.text[i], beganBefore = false, unsure = false)
                                }
                            }
                            InkButton("‹ Sentence", onClick = { move(-1) })
                            InkButton("Sentence ›", onClick = { move(1) })
                            Spacer(Modifier.weight(1f))
                            InkButton("OK", filled = true, onClick = { step = null })
                        }
                    }
                }
            }
        }
    }
    return PagePhotoControl(available, takePhoto, choosePhoto)
}
