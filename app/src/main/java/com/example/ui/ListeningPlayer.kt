package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookPlayer
import com.example.reader.AudiobookSyncMap
import com.example.reader.Audiobooks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal val ListenInk = Color.Black
internal val ListenGrey = Color(0xFF3F3F46)
internal val ListenHighlight = Color(0xFFEFE3B8)
private val CoverFills = listOf(Color(0xFF7B9E87), Color(0xFF6B8DA9), Color(0xFFD1B35C), Color(0xFFC26D5E), Color(0xFFF4F4F5))

internal fun listenClock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

/** A 1.5 dp black rule along the top edge: how the docked players meet the text above them. */
internal fun Modifier.topRule(): Modifier = drawBehind { drawRect(ListenInk, size = Size(size.width, 1.5.dp.toPx())) }

/** The book's sync map (sentence times), when it has one; reloaded when its audio changes. */
@Composable
fun rememberSyncMap(doc: DocumentEntity?): AudiobookSyncMap? {
    val context = LocalContext.current
    val changes by Audiobooks.changes.collectAsState()
    val map by produceState<AudiobookSyncMap?>(null, doc?.id, changes) {
        value = if (doc == null) null else withContext(Dispatchers.IO) { AudiobookSyncMap.load(context, doc) }
    }
    return map
}

/** The sentence being read at [ms], or blank (no map, or before the first sentence). */
fun AudiobookSyncMap?.sentenceAt(ms: Long): String = this?.text?.getOrNull(indexAt(ms)).orEmpty()

/** The black play/pause square (a symbol, not a word). */
@Composable
fun PlayPauseButton(playing: Boolean, onClick: () -> Unit, width: Dp = 84.dp, height: Dp = 46.dp, modifier: Modifier = Modifier) {
    Surface(onClick = onClick, color = ListenInk, shape = RectangleShape, modifier = modifier.size(width, height)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = if (playing) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(height * 0.55f))
        }
    }
}

/** A square outlined button with a short label (−30, +30, |◁ …). */
@Composable
fun ListenKey(label: String, onClick: () -> Unit, width: Dp = 64.dp, height: Dp = 46.dp, description: String? = null, mono: Boolean = true) {
    Surface(onClick = onClick, color = Color.White, shape = RectangleShape, modifier = Modifier.size(width, height).border(1.5.dp, ListenInk)) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default, fontSize = 14.sp, color = ListenInk,
                modifier = if (description != null) Modifier.semanticsLabel(description) else Modifier)
        }
    }
}

private fun Modifier.semanticsLabel(label: String) = semantics { contentDescription = label }

/** A small cover: the book's own image, or a colour block with an ink edge. */
@Composable
fun SmallCover(doc: DocumentEntity?, width: Dp, height: Dp, shadow: Boolean = false) {
    val bmp by produceState<Bitmap?>(null, doc?.id, doc?.coverUri) {
        value = withContext(Dispatchers.IO) {
            doc?.coverUri?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }?.let { f ->
                runCatching { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 }) }.getOrNull()
            }
        }
    }
    val fill = CoverFills[((doc?.id ?: 0L).hashCode() and 0x7fffffff) % CoverFills.size]
    Box(
        Modifier.size(width, height)
            .then(if (shadow) Modifier.drawBehind { val o = 2.dp.toPx(); drawRect(ListenInk, topLeft = Offset(o, o), size = size) } else Modifier)
            .background(fill).border(1.5.dp, ListenInk)
    ) {
        bmp?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().padding(1.5.dp)) }
    }
}

/**
 * The tablet home screen's player: whenever an audiobook is loaded, docked at the bottom with the cover,
 * the title, the chapter and time, the sentence being read (when the book has a sync map), −30, play/pause, +30 and Open.
 */
@Composable
fun HomeListeningPlayer(documents: List<DocumentEntity>, onOpenDocument: (DocumentEntity) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val st by AudiobookPlayer.state.collectAsState()
    if (st.docId == 0L || !st.started) return
    val doc = documents.firstOrNull { it.id == st.docId }
    val map = rememberSyncMap(doc)
    val sentence = map.sentenceAt(st.positionMs)
    val dur = st.durationMs.coerceAtLeast(1)
    Row(
        modifier.fillMaxWidth().background(Color.White).topRule().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.clickable(enabled = doc != null) { doc?.let(onOpenDocument) }) { SmallCover(doc, 46.dp, 70.dp, shadow = true) }
        Column(Modifier.weight(1f).clickable(enabled = doc != null) { doc?.let(onOpenDocument) }, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(st.title.ifBlank { doc?.title.orEmpty() }, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = ListenInk)
            Text(listOf(st.chapter, "${listenClock(st.positionMs)} of ${listenClock(st.durationMs)}").filter { it.isNotBlank() }.joinToString(" · "),
                fontSize = 12.sp, color = ListenGrey, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sentence.isNotBlank()) Text("“$sentence”", fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 13.sp, lineHeight = 17.sp,
                color = ListenInk, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.background(ListenHighlight).padding(horizontal = 4.dp, vertical = 2.dp))
            Box(Modifier.fillMaxWidth().padding(top = 3.dp).height(3.dp).background(Color(0xFFD4D4D8))) {
                Box(Modifier.fillMaxWidth((st.positionMs.toFloat() / dur).coerceIn(0f, 1f)).height(3.dp).background(ListenInk))
            }
        }
        ListenKey("−30", { AudiobookPlayer.skip(-30_000) }, width = 52.dp, description = "Back 30 seconds")
        PlayPauseButton(st.playing, { AudiobookPlayer.toggle(context) }, width = 70.dp)
        ListenKey("+30", { AudiobookPlayer.skip(30_000) }, width = 52.dp, description = "Forward 30 seconds")
        if (doc != null) {
            // Reading the printed book: a photo of the page starts the audiobook at its top (needs a sync map).
            val pagePhoto = rememberPagePhoto(doc)
            if (pagePhoto.available) ListenKey("Page", pagePhoto.takePhoto, width = 64.dp, description = "Start from a photo of the page", mono = false)
            ListenKey("Open", { onOpenDocument(doc) }, width = 64.dp, mono = false)
        }
    }
}
