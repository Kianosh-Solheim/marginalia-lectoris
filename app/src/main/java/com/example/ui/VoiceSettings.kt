package com.example.ui

import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.reader.Dictation
import com.example.reader.LocalWhisper
import com.example.reader.PiperVoices
import com.example.reader.ReadAloud
import com.example.reader.SpeechModels
import com.example.reader.VoicePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val VoiceGrey = Color(0xFF3F3F46)

private fun mb(bytes: Long) = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${(bytes + 500_000) / 1_000_000} MB"

@Composable
private fun VoiceLabel(text: String, top: Boolean = true) = Text(
    text, fontSize = 10.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = Color.Black,
    modifier = Modifier.padding(top = if (top) 12.dp else 0.dp, bottom = 6.dp)
)

@Composable
private fun VoiceBox(content: @Composable () -> Unit) = Column(
    Modifier.fillMaxWidth().border(1.5.dp, Color.Black, RoundedCornerShape(4.dp)).padding(14.dp)
) { content() }

/** Settings → Voice: speech to text (dictation and transcription) and text to speech (read aloud), each with its models. */
@Composable
fun VoiceSettingsPage() {
    DictationSettingsSection()
    SpeechModelsSection()
    ReadAloudVoicesSection()
}

/** The offline speech-to-text models: what each is for, download, remove, and a field to try dictation in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechModelsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloads by SpeechModels.downloading.collectAsState()
    val changed by SpeechModels.changes.collectAsState()
    val dictation by Dictation.state.collectAsState()
    val transcribing by LocalWhisper.state.collectAsState()
    var trial by remember { mutableStateOf("") }

    fun say(t: String?) { if (!t.isNullOrBlank()) Toast.makeText(context, t, Toast.LENGTH_LONG).show() }

    VoiceBox {
        Text("Speech models (offline)", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.Black)
        Text("Used when dictation or transcription runs on the tablet. A missing model is still fetched the first time it is needed; here you can fetch it ahead of time or remove it to free space.", fontSize = 12.sp, color = VoiceGrey)

        // Re-read the files when a model is added or removed here, or a dictation download finishes.
        key(changed, dictation.phase, transcribing.busy) {
            val fast = Dictation.fast(context)
            listOf("no" to "NORWEGIAN", "en" to "ENGLISH AND OTHER LANGUAGES").forEach { (lang, heading) ->
                VoiceLabel(heading)
                SpeechModels.catalog.filter { it.lang == lang }.forEach { m ->
                    val have = SpeechModels.installed(context, m)
                    val p = downloads[m.id]
                    val active = m.fast == fast
                    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                        Text(m.label + if (active) "  ·  chosen for dictation" else "", fontSize = 14.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, color = Color.Black)
                        Text(
                            when {
                                p != null -> "Downloading… ${(p * 100).toInt()}%"
                                have -> "On the tablet · ${mb(SpeechModels.bytesOnDevice(context, m))} · ${m.usedFor}"
                                else -> "Not downloaded · about ${m.sizeMb} MB · ${m.usedFor}"
                            },
                            fontSize = 12.sp, color = VoiceGrey
                        )
                        FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            when {
                                p != null -> InkButton("Cancel", onClick = { SpeechModels.cancel(m) })
                                have -> InkButton("Remove", danger = true, onClick = {
                                    runCatching { SpeechModels.remove(context, m) }.onFailure { say(it.message) }
                                })
                                else -> InkButton("Download", onClick = {
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { runCatching { SpeechModels.download(context, m) } }
                                        r.exceptionOrNull()?.let { if (it.message != "Cancelled.") say(it.message ?: "The download failed.") }
                                    }
                                })
                            }
                        }
                    }
                }
            }
            val total = SpeechModels.catalog.sumOf { SpeechModels.bytesOnDevice(context, it) }
            Text(if (total > 0) "Speech models on the tablet: ${mb(total)}." else "No speech models on the tablet yet.", fontSize = 12.sp, color = VoiceGrey)
        }

        VoiceLabel("TRY DICTATION")
        OutlinedTextField(
            value = trial,
            onValueChange = { trial = it },
            label = { Text("Tap the microphone, speak, tap again") },
            trailingIcon = { DictationMic(onText = { t -> trial = (trial.trimEnd() + " " + t).trim() }) },
            shape = RoundedCornerShape(4.dp),
            minLines = 2,
            modifier = Modifier.fillMaxWidth()
        )
        Text("Uses the settings above, so you can compare online and offline, or Accurate and Fast. EN/NO beside the microphone switches the language. Nothing written here is saved.", fontSize = 12.sp, color = VoiceGrey)
        if (trial.isNotBlank()) Row(Modifier.padding(top = 6.dp)) { InkButton("Clear", onClick = { trial = "" }) }
    }
}

/** The Piper voices read aloud uses: the default per language, download, remove, and preview. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadAloudVoicesSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloads by PiperVoices.downloading.collectAsState()
    val changed by PiperVoices.changes.collectAsState()
    val preview by VoicePreview.state.collectAsState()
    var sampleEn by remember { mutableStateOf(VoicePreview.sample("en")) }
    var sampleNo by remember { mutableStateOf(VoicePreview.sample("no")) }

    // Leaving the page stops a preview that is still talking.
    DisposableEffect(Unit) { onDispose { VoicePreview.stop() } }

    fun install(id: String) = scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { PiperVoices.install(context, id) } }
        r.exceptionOrNull()?.let { Toast.makeText(context, it.message ?: "The download failed", Toast.LENGTH_LONG).show() }
    }

    VoiceBox {
        Text("Read aloud", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.Black)
        Text("The voices that read books aloud. They run on the tablet, so no text leaves it. The marked voice is used for books in that language; the Voice button in the read-aloud bar changes it too.", fontSize = 12.sp, color = VoiceGrey)
        Text("Kokoro voices (English) sound the most natural but take more work to make: reading starts a few seconds later, and on a slow tablet there can be short pauses between passages. They share one download, so removing Kokoro removes them all. Piper voices start at once.", fontSize = 12.sp, color = VoiceGrey, modifier = Modifier.padding(top = 4.dp))

        key(changed) {
            listOf("en" to "ENGLISH", "no" to "NORWEGIAN").forEach { (lang, heading) ->
                VoiceLabel(heading)
                val chosen = ReadAloud.voiceFor(context, lang)
                PiperVoices.catalog.filter { it.lang == lang }.forEach { v ->
                    val have = PiperVoices.installed(context, v.id)
                    val p = downloads[v.pkg]
                    val mine = preview.id == v.id
                    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = chosen == v.id,
                            onClick = { ReadAloud.setVoice(context, lang, v.id); PiperVoices.changes.value++ },
                            colors = RadioButtonDefaults.colors(selectedColor = Color.Black)
                        )
                        Column(Modifier.weight(1f)) {
                            Text(v.label, fontSize = 14.sp, color = Color.Black)
                            Text(
                                when {
                                    p != null -> "Downloading… ${(p * 100).toInt()}%"
                                    mine && preview.preparing -> "Preparing the preview…"
                                    mine && preview.error.isNotBlank() -> preview.error
                                    have -> "On the tablet · ${mb(PiperVoices.bytesOnDevice(context, v.id))}"
                                    v.kokoro -> "Not downloaded · about ${v.sizeMb} MB, once for all Kokoro voices"
                                    else -> "Not downloaded · about ${v.sizeMb} MB"
                                },
                                fontSize = 12.sp, color = VoiceGrey
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (have) {
                                if (mine && (preview.playing || preview.preparing)) InkButton("Stop", filled = true, onClick = { VoicePreview.stop() })
                                else InkButton("▶ Preview", onClick = { VoicePreview.play(context, v.id, if (lang == "no") sampleNo else sampleEn) })
                                InkButton(if (v.kokoro) "Remove Kokoro" else "Remove", danger = true, onClick = { PiperVoices.remove(context, v.id) })
                            } else if (p == null) InkButton("Download", onClick = { install(v.id) })
                        }
                    }
                }
                OutlinedTextField(
                    value = if (lang == "no") sampleNo else sampleEn,
                    onValueChange = { if (lang == "no") sampleNo = it else sampleEn = it },
                    label = { Text(if (lang == "no") "Preview sentence (Norwegian)" else "Preview sentence (English)") },
                    shape = RoundedCornerShape(4.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                )
            }
            val total = PiperVoices.totalBytes(context)
            Text(
                (if (total > 0) "Voices on the tablet: ${mb(total)}. " else "No voices on the tablet yet. ") +
                    "Previews use the read-aloud speed (${"%.2g".format(ReadAloud.savedSpeed(context))}x) and pause a book being read aloud.",
                fontSize = 12.sp, color = VoiceGrey, modifier = Modifier.padding(top = 6.dp)
            )
        }
        Text("Voices: Piper (rhasspy) and Kokoro-82M (hexgrad, Apache 2.0), packaged by sherpa-onnx.", fontSize = 11.sp, color = VoiceGrey, modifier = Modifier.padding(top = 4.dp))
    }
}
