package com.example.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookEpub
import com.example.reader.CompanionRequests
import com.example.reader.CompanionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A read-along EPUB being built on the tablet: it goes on when the dialog or the reader is closed. */
object ReadAlongExports {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** docId → what it is doing now. */
    val busy = mutableStateMapOf<Long, String>()
}

/**
 * Export the EPUB with the audio built in (EPUB 3 Media Overlays), as in the web view: “Upgrade to EPUB 3” and
 * “Convert audio to M4A” when they apply, “Fixed pages for Apple Books” (Apple Books only reads aloud fixed-layout
 * books), and “Build on <computer>” when Marginalia Companion is on the Wi-Fi.
 */
@Composable
fun ReadAlongExportDialog(document: DocumentEntity, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    // On a phone paired with the tablet: the phone's dialog (build here, on the tablet or the computer; share or save).
    if (remember(document.uuid) { com.example.reader.TabletLink.knows(context, document.uuid) }) {
        PhoneReadAlongExportDialog(document.uuid, document.title, document, onDismiss)
        return
    }
    var info by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf("") }
    var upgrade by remember { mutableStateOf(true) }
    var convert by remember { mutableStateOf(true) }
    var fixed by remember { mutableStateOf(true) }
    LaunchedEffect(document.id) {
        runCatching { withContext(Dispatchers.IO) { AudiobookEpub.info(context, document) } }
            .onSuccess { info = it }.onFailure { error = it.message ?: "Could not read the book." }
    }
    AskNotificationPermission()
    val running = ReadAlongExports.busy[document.id]
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Export the EPUB with the audio built in", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("A copy of the EPUB with the audio and the sync inside (EPUB 3 Media Overlays). Apple Books on iPhone, iPad and Mac, and other read-aloud apps, then read it aloud with each sentence highlighted. Your EPUB is not changed; the copy is saved in the book’s folder.",
                fontSize = 13.sp, color = Color(0xFF3F3F46))
            val i = info
            when {
                error.isNotBlank() -> Text(error, fontSize = 13.sp, color = Color(0xFFB91C1C))
                running != null -> Text(running, fontSize = 13.sp)
                i == null -> Text("Looking at the book…", fontSize = 13.sp)
                !i.optBoolean("epub") -> Text("Only an EPUB book can get the audio built in.", fontSize = 13.sp)
                !i.optBoolean("synced") -> Text("Sync the audiobook with the text first.", fontSize = 13.sp)
                else -> {
                    Choice(fixed, { fixed = it }, "Fixed pages for Apple Books",
                        "Apple Books only reads aloud books with fixed pages, so the copy is laid out in pages like a picture book. Other apps (Readest, Thorium) read aloud either kind; untick this for a copy whose text flows.")
                    if (i.optBoolean("needsUpgrade")) Choice(upgrade || fixed, { if (!fixed) upgrade = it }, "Upgrade to EPUB 3",
                        "This book is EPUB ${i.optString("epubVersion").ifBlank { "2" }}. Apps only read aloud EPUB 3, so the copy gets an EPUB 3 table of contents (with the printed page list) and metadata." +
                            if (fixed) " Fixed pages need it." else "")
                    val unplayable = i.optJSONArray("unplayable")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                    if (unplayable.isNotEmpty()) Choice(convert, { convert = it }, "Convert audio to M4A",
                        "Apple Books cannot play ${unplayable.joinToString(", ")}. The copy gets the audio as M4A (AAC), the same length, so the sync still fits. This takes a while on the tablet.")
                }
            }
            val computer = info?.optJSONObject("computer")
            val ready = info?.let { it.optBoolean("epub") && it.optBoolean("synced") } == true && running == null
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                InkButton(if (running != null) "Close" else "Cancel", onClick = onDismiss)
                val onPc = computer != null && computer.optBoolean("canExport") && (!fixed || computer.optBoolean("canExportFixed"))
                if (onPc) InkButton("Build on ${computer!!.optString("name")}", enabled = ready, onClick = {
                    CompanionRequests.exportEpub(document, upgrade || fixed, convert, fixed)
                    Toast.makeText(context, "Sent to ${computer.optString("name")}: it builds the EPUB and asks there where to put it", Toast.LENGTH_LONG).show()
                    onDismiss()
                })
                InkButton(if (onPc) "Build on the tablet" else "Export", filled = true, enabled = ready, onClick = {
                    val id = document.id
                    ReadAlongExports.busy[id] = "Starting…"
                    val key = "doc-$id"
                    com.example.reader.ReadAlongNotify.start(context, key, document.title)
                    ReadAlongExports.scope.launch {
                        val r = runCatching {
                            AudiobookEpub.export(context, document, AudiobookEpub.Options(upgradeToEpub3 = upgrade || fixed, convertAudio = convert, fixedLayout = fixed),
                                progress = { msg -> com.example.reader.ReadAlongNotify.update(context, key, msg); ReadAlongExports.scope.launch(Dispatchers.Main) { ReadAlongExports.busy[id] = msg } },
                                frac = { f -> com.example.reader.ReadAlongNotify.update(context, key, frac = f) })
                        }
                        com.example.reader.ReadAlongNotify.finish(context, key, r.getOrNull()?.file, r.exceptionOrNull()?.let { it.message?.takeIf { m -> m.isNotBlank() } ?: com.example.reader.AudioToM4a.describe(it) })
                        withContext(Dispatchers.Main) {
                            ReadAlongExports.busy.remove(id)
                            r.onSuccess { Toast.makeText(context, "Saved in the book’s folder: ${it.file.name}", Toast.LENGTH_LONG).show() }
                                .onFailure { Toast.makeText(context, it.message?.takeIf { m -> m.isNotBlank() } ?: com.example.reader.AudioToM4a.describe(it), Toast.LENGTH_LONG).show() }
                        }
                    }
                })
            }
            if (computer != null && computer.optBoolean("canExport") && fixed && !computer.optBoolean("canExportFixed"))
                Text("Marginalia Companion on ${computer.optString("name")} is too old to make fixed pages; update it to build them there.", fontSize = 12.sp, color = Color(0xFF52525B))
            if (computer != null && !computer.optBoolean("canExport")) Text("Marginalia Companion on ${computer.optString("name")} is too old to build EPUBs; update it to build them there.", fontSize = 12.sp, color = Color(0xFF52525B))
        }
    }
}

@Composable
private fun Choice(checked: Boolean, onChange: (Boolean) -> Unit, title: String, note: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(checked = checked, onCheckedChange = onChange, colors = CheckboxDefaults.colors(checkedColor = Color.Black, checkmarkColor = Color.White))
        Column(Modifier.padding(top = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(note, fontSize = 12.sp, color = Color(0xFF52525B))
        }
    }
}
