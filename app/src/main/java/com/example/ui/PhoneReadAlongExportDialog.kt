package com.example.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.core.content.FileProvider
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookEpub
import com.example.reader.MarkdownExporter
import com.example.reader.TabletLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Read-along EPUBs being built for the phone: they go on when the dialog is closed. Keyed by the book's uuid. */
object PhoneReadAlongExports {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val busy = mutableStateMapOf<String, String>()
    /** The EPUB made last for each book, on this phone, ready to share or save. */
    val made = mutableStateMapOf<String, File>()
}

/**
 * Export the EPUB with the audio built in, on the phone (paired with a tablet). The same choices as on the
 * tablet and in the web view (fixed pages for Apple Books, EPUB 3, M4A), and three places to build it:
 * - on the computer, through the tablet: Marginalia Companion asks there where the EPUB goes;
 * - on the tablet, then copied here (the book and the audio need not be on the phone);
 * - on this phone, when the book, its audiobook and the sentence map are here.
 * An EPUB that ends up here can be shared (to Drive, mail, Nearby Share…) or saved where the user picks.
 */
@Composable
fun PhoneReadAlongExportDialog(uuid: String, title: String, local: DocumentEntity?, onDismiss: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val activityContext = LocalContext.current
    val remoteId = remember(uuid) { TabletLink.remoteId(context, uuid) }
    var tabletInfo by remember { mutableStateOf<JSONObject?>(null) }
    var tabletNote by remember { mutableStateOf("") }
    var localInfo by remember { mutableStateOf<JSONObject?>(null) }
    var fixed by remember { mutableStateOf(true) }
    var upgrade by remember { mutableStateOf(true) }
    var convert by remember { mutableStateOf(true) }
    LaunchedEffect(uuid) {
        if (local != null) localInfo = runCatching { withContext(Dispatchers.IO) { AudiobookEpub.info(context, local) } }.getOrNull()
        if (remoteId == null) tabletNote = "The tablet doesn’t know this book."
        else runCatching { TabletLink.readAlongInfo(context, remoteId) }
            .onSuccess { tabletInfo = it }
            .onFailure { tabletNote = if (it is TabletLink.HttpError) (it.message ?: "The tablet could not export it.") else "The tablet is out of reach, so it and the computer can’t build it now." }
    }
    AskNotificationPermission()
    val running = PhoneReadAlongExports.busy[uuid]
    val made = PhoneReadAlongExports.made[uuid]?.takeIf { it.isFile }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/epub+zip")) { uri ->
        val f = made ?: return@rememberLauncherForActivityResult
        if (uri != null) PhoneReadAlongExports.scope.launch {
            val ok = runCatching { context.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o, 256 * 1024) } } }.isSuccess
            withContext(Dispatchers.Main) { Toast.makeText(context, if (ok) "Saved" else "Could not save it there.", Toast.LENGTH_LONG).show() }
        }
    }

    fun ready(i: JSONObject?) = i != null && i.optBoolean("epub") && i.optBoolean("synced") && i.optBoolean("audio", true)
    val info = tabletInfo ?: localInfo
    val hereOk = ready(localInfo)
    val tabletOk = ready(tabletInfo)
    val computer = tabletInfo?.optJSONObject("computer")
    val pcOk = tabletOk && computer != null && computer.optBoolean("canExport") && (!fixed || computer.optBoolean("canExportFixed"))
    fun opts() = JSONObject().put("upgrade", upgrade || fixed).put("convertAudio", convert).put("fixedLayout", fixed)

    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().background(Color.White).border(1.dp, Color.Black).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Export the EPUB with the audio built in", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text("A copy of “$title” with the audiobook and the sync inside. Apple Books (iPhone, iPad, Mac), Readest and other apps then read it aloud with each sentence highlighted. Your book is not changed.",
                fontSize = 13.sp, color = Color(0xFF3F3F46))
            when {
                running != null -> Text(running, fontSize = 14.sp)
                made != null -> Text("Ready on this phone: ${made.name} (${"%.0f".format(made.length() / 1e6)} MB). Share it, or save it where you like.", fontSize = 14.sp)
                info == null && tabletNote.isBlank() -> Text("Looking at the book…", fontSize = 13.sp)
                info != null && !info.optBoolean("epub") -> Text("Only an EPUB book can get the audio built in.", fontSize = 13.sp)
                info != null && !info.optBoolean("synced") -> Text("Sync the audiobook with the text first (on the tablet or the computer).", fontSize = 13.sp)
                info != null -> {
                    PhoneChoice(fixed, { fixed = it }, "Fixed pages for Apple Books",
                        "Apple Books only reads aloud books with fixed pages, so the copy is laid out in pages. Readest and Thorium read aloud either kind; untick this for a copy whose text flows.")
                    if (info.optBoolean("needsUpgrade")) PhoneChoice(upgrade || fixed, { if (!fixed) upgrade = it }, "Upgrade to EPUB 3",
                        "This book is EPUB ${info.optString("epubVersion").ifBlank { "2" }}. Apps only read aloud EPUB 3." + if (fixed) " Fixed pages need it." else "")
                    val unplayable = info.optJSONArray("unplayable")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                    if (unplayable.isNotEmpty()) PhoneChoice(convert, { convert = it }, "Convert audio to M4A",
                        "Apple Books cannot play ${unplayable.joinToString(", ")}. The copy gets the audio as M4A (AAC), the same length, so the sync still fits. Converting a whole audiobook is slow on a phone (more so in power saving); the computer does it much faster, and the phone keeps the converted audio for the next export.")
                }
            }
            if (running == null && made == null && tabletNote.isNotBlank()) Text(tabletNote, fontSize = 12.sp, color = Color(0xFF52525B))
            if (running == null && made == null && info != null && !hereOk && tabletOk)
                Text("The book, its audiobook or the sentence map isn’t on this phone, so it is built elsewhere.", fontSize = 12.sp, color = Color(0xFF52525B))
            if (running == null && made == null && computer != null && computer.optBoolean("canExport") && fixed && !computer.optBoolean("canExportFixed"))
                Text("Marginalia Companion on ${computer.optString("name")} is too old to make fixed pages; update it to build them there.", fontSize = 12.sp, color = Color(0xFF52525B))

            // The places to build it, one per row: the finger needs room on a phone.
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (made != null && running == null) {
                    InkButton("Share…", filled = true, minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = { share(activityContext, made) })
                    InkButton("Save…", minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = { saveLauncher.launch(made.name) })
                    InkButton("Build again", quiet = true, minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = { PhoneReadAlongExports.made.remove(uuid) })
                } else if (running == null) {
                    if (pcOk) InkButton("Build on ${computer!!.optString("name")}", minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = {
                        val o = opts()
                        PhoneReadAlongExports.scope.launch {
                            val r = runCatching { TabletLink.readAlongOnComputer(context, remoteId!!, o) }
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, r.fold({ "Sent to ${it.optString("computer", computer.optString("name"))}: it builds the EPUB and asks there where to put it" }, { it.message ?: "Could not reach the computer." }), Toast.LENGTH_LONG).show()
                            }
                        }
                        onDismiss()
                    })
                    if (tabletOk) InkButton("Build on the tablet, copy here", filled = !hereOk, minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = {
                        val o = opts()
                        val dest = if (local != null) null else File(context.cacheDir, "exports").apply { mkdirs() }
                        startExport(context, uuid, title) { progress, _ ->
                            val out = local?.let { AudiobookEpub.outFile(context, it, fixed) }
                                ?: File(dest, MarkdownExporter.sanitizeFilename(title).ifBlank { "Book" }.take(120) + if (fixed) " – with audio, fixed pages.epub" else " – with audio.epub")
                            val part = File(out.parentFile, ".${out.name}.part")
                            try { TabletLink.readAlongOnTablet(context, remoteId!!, o, part, progress); if (!part.renameTo(out)) { part.copyTo(out, true); part.delete() } }
                            finally { part.delete() }
                            out
                        }
                    })
                    if (hereOk && local != null) InkButton("Build on this phone", filled = true, minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = {
                        val o = AudiobookEpub.Options(upgradeToEpub3 = upgrade || fixed, convertAudio = convert, fixedLayout = fixed)
                        startExport(context, uuid, title) { progress, frac -> AudiobookEpub.export(context, local, o, progress, frac).file }
                    })
                }
                InkButton(if (running != null || made != null) "Close" else "Cancel", quiet = true, minHeight = 48.dp, modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
            }
            if (running != null) Text("You can close this: it goes on, and the EPUB is waiting here when you come back.", fontSize = 12.sp, color = Color(0xFF52525B))
        }
    }
}

/** Runs [work] with a progress notification; [work] gets a message callback and a 0..1 callback. */
private fun startExport(context: Context, uuid: String, title: String, work: suspend ((String) -> Unit, (Float) -> Unit) -> File) {
    PhoneReadAlongExports.busy[uuid] = "Starting…"
    val key = "phone-$uuid"
    com.example.reader.ReadAlongNotify.start(context, key, title)
    PhoneReadAlongExports.scope.launch {
        val r = runCatching {
            work({ msg ->
                // "… 12.3 MB of 40.1 MB": a measure for the bar; otherwise it moves without one.
                val m = Regex("([0-9.]+) MB of ([0-9.]+) MB").find(msg)
                val f = m?.let { (it.groupValues[1].toFloatOrNull() ?: 0f) / (it.groupValues[2].toFloatOrNull() ?: 0f).coerceAtLeast(0.001f) }
                if (m != null) com.example.reader.ReadAlongNotify.update(context, key, msg, f) else com.example.reader.ReadAlongNotify.update(context, key, msg)
                PhoneReadAlongExports.scope.launch(Dispatchers.Main) { if (PhoneReadAlongExports.busy.containsKey(uuid)) PhoneReadAlongExports.busy[uuid] = msg }
            }, { f -> com.example.reader.ReadAlongNotify.update(context, key, frac = f) })
        }
        com.example.reader.ReadAlongNotify.finish(context, key, r.getOrNull(), r.exceptionOrNull()?.let { it.message?.takeIf { m -> m.isNotBlank() } ?: com.example.reader.AudioToM4a.describe(it) })
        withContext(Dispatchers.Main) {
            PhoneReadAlongExports.busy.remove(uuid)
            r.onSuccess { PhoneReadAlongExports.made[uuid] = it; Toast.makeText(context, "The EPUB with audio is ready: ${it.name}", Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(context, it.message?.takeIf { m -> m.isNotBlank() } ?: com.example.reader.AudioToM4a.describe(it), Toast.LENGTH_LONG).show() }
        }
    }
}

private fun share(context: Context, f: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/epub+zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, f.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Send the EPUB with audio").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { Toast.makeText(context, "Could not share it: ${it.message}", Toast.LENGTH_LONG).show() }
}

/** Asks once, on Android 13 and later, to show notifications: the export's progress bar is one. */
@Composable
fun AskNotificationPermission() {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            runCatching { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    }
}

@Composable
private fun PhoneChoice(checked: Boolean, onChange: (Boolean) -> Unit, title: String, note: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(checked = checked, onCheckedChange = onChange, colors = CheckboxDefaults.colors(checkedColor = Color.Black, checkmarkColor = Color.White))
        Column(Modifier.padding(top = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(note, fontSize = 12.sp, color = Color(0xFF52525B))
        }
    }
}
