package com.example.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DocumentEntity
import com.example.reader.Dispatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Ink = Color.Black
private val Grey = Color(0xFF3F3F46)

/**
 * The Dispatches inbox on the tablet, laid out as an old-style newspaper front page: a masthead with
 * the date, the newest story with a photo as the lead (its first picture, large), and the rest below in
 * two ruled columns (one on a phone). Photos are shown in black and white. Each story says when it goes
 * and what happens to it, with Read, Keep and Delete.
 */
@Composable
fun DispatchesPane(
    modifier: Modifier = Modifier,
    documents: List<DocumentEntity>,
    highlightCounts: Map<Long, Int>,
    onOpenDocument: (DocumentEntity) -> Unit,
    onAddDocumentClick: () -> Unit,
    onDeleteDocument: (DocumentEntity) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dispatches = remember(documents) { documents.filter { Dispatches.isDispatch(it) }.sortedByDescending { it.dateAdded } }
    var confirmDelete by remember { mutableStateOf<Long?>(null) }
    // Lead photo and excerpt of each item, read from its saved copy.
    val previews by produceState(initialValue = emptyMap<Long, Dispatches.Preview>(), dispatches) {
        value = withContext(Dispatchers.IO) { dispatches.associate { it.id to Dispatches.preview(it) } }
    }
    val lead = dispatches.firstOrNull { previews[it.id]?.hasPhoto == true } ?: dispatches.firstOrNull()
    val rest = dispatches.filter { it.id != lead?.id }

    val keep: (DocumentEntity) -> Unit = { d ->
        scope.launch(Dispatchers.IO) {
            runCatching { Dispatches.keep(context, d) }
            withContext(Dispatchers.Main) { Toast.makeText(context, "Kept: “${d.title}” is now in Articles", Toast.LENGTH_SHORT).show() }
        }
    }
    val delete: (DocumentEntity) -> Unit = { d ->
        if (confirmDelete == d.id) { confirmDelete = null; onDeleteDocument(d) } else confirmDelete = d.id
    }

    BoxWithConstraints(modifier.fillMaxSize().background(Color.White).testTag("dispatches_pane")) {
        val twoColumns = maxWidth >= 600.dp
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = if (twoColumns) 28.dp else 16.dp)) {
            item { Masthead(dispatches.size) }
            if (dispatches.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("No news today", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 26.sp, color = Ink)
                        Text(
                            "Share a page from your browser to Marginalia Lectoris and choose Dispatch, or add an HTML or PDF file and choose Dispatch.",
                            fontFamily = FontFamily.Serif, fontSize = 15.sp, color = Grey, textAlign = TextAlign.Center
                        )
                        Box(Modifier.border(1.5.dp, Ink).clickable { onAddDocumentClick() }.padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text("Add a file", fontWeight = FontWeight.SemiBold, color = Ink)
                        }
                    }
                }
            }
            if (lead != null) item(key = "lead") {
                Story(lead, previews[lead.id], highlightCounts[lead.id] ?: 0, big = true, wide = twoColumns,
                    confirmingDelete = confirmDelete == lead.id, onOpen = { onOpenDocument(lead) }, onKeep = { keep(lead) }, onDelete = { delete(lead) })
                DoubleRule()
            }
            val rows = if (twoColumns) rest.chunked(2) else rest.map { listOf(it) }
            items(rows, key = { r -> r.joinToString("-") { it.id.toString() } }) { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    row.forEachIndexed { i, d ->
                        if (i > 0) Box(Modifier.padding(horizontal = 14.dp).width(1.dp).fillMaxHeight().background(Ink))
                        Box(Modifier.weight(1f)) {
                            Story(d, previews[d.id], highlightCounts[d.id] ?: 0, big = false, wide = false,
                                confirmingDelete = confirmDelete == d.id, onOpen = { onOpenDocument(d) }, onKeep = { keep(d) }, onDelete = { delete(d) })
                        }
                    }
                    if (row.size == 1 && twoColumns) { Spacer(Modifier.width(29.dp)); Spacer(Modifier.weight(1f)) }
                }
                HorizontalDivider(thickness = 1.dp, color = Ink)
            }
            item { Spacer(Modifier.height(48.dp)) }
        }
    }
}

@Composable
private fun Masthead(count: Int) {
    val today = remember { SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(Date()).uppercase(Locale.ENGLISH) }
    Column(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("No. $count", fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 12.sp, color = Ink)
            Text("All the news fit to keep for a week", fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 12.sp, color = Ink)
            Text("Kept ${Dispatches.LIFETIME_DAYS} days", fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 12.sp, color = Ink)
        }
        HorizontalDivider(thickness = 1.dp, color = Ink)
        Text(
            "The Dispatches",
            fontFamily = FontFamily.Serif, fontWeight = FontWeight.Black, fontSize = 54.sp, lineHeight = 58.sp,
            color = Ink, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
        )
        DoubleRule()
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(today, fontFamily = FontFamily.Serif, fontSize = 12.sp, letterSpacing = 1.5.sp, color = Ink)
            Text("NOTES KEEP A STORY FOR GOOD", fontFamily = FontFamily.Serif, fontSize = 12.sp, letterSpacing = 1.5.sp, color = Ink)
        }
        DoubleRule()
    }
}

@Composable
private fun DoubleRule() {
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = 1.dp, color = Ink)
        Spacer(Modifier.height(2.dp))
        HorizontalDivider(thickness = 1.dp, color = Ink)
    }
}

@Composable
private fun Story(
    d: DocumentEntity,
    preview: Dispatches.Preview?,
    notes: Int,
    big: Boolean,
    wide: Boolean,
    confirmingDelete: Boolean,
    onOpen: () -> Unit,
    onKeep: () -> Unit,
    onDelete: () -> Unit
) {
    val kicker = preview?.kicker?.takeIf { it.isNotBlank() }
        ?: "${d.fileType} · saved ${SimpleDateFormat("d MMM", Locale.ENGLISH).format(Date(d.dateAdded))}"
    val byline = d.author.takeIf { it.isNotBlank() && it != "Unknown Author" }
    val photo = if (preview?.hasPhoto == true) rememberCoverBitmap(d.coverUri) else null
    val excerpt = preview?.excerpt.orEmpty()
    val center = if (big) TextAlign.Center else TextAlign.Start

    Column(Modifier.fillMaxWidth().clickable { onOpen() }.padding(vertical = 14.dp).testTag("dispatch_row_${d.id}")) {
        Text(kicker.uppercase(Locale.ROOT), fontFamily = FontFamily.Serif, fontSize = 11.sp, letterSpacing = 1.8.sp, color = Ink,
            textAlign = center, modifier = Modifier.fillMaxWidth(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            d.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.ExtraBold,
            fontSize = if (big) 34.sp else 21.sp, lineHeight = if (big) 38.sp else 25.sp,
            color = Ink, textAlign = center, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp)
        )
        if (byline != null) Text("By $byline", fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, fontSize = 13.sp, color = Ink,
            textAlign = center, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)

        if (big && wide && photo != null) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Photo(photo, Modifier.weight(2f), 16f / 9f)
                Box(Modifier.padding(horizontal = 16.dp).width(1.dp).fillMaxHeight().background(Ink))
                Excerpt(excerpt, big = true, modifier = Modifier.weight(1f))
            }
        } else {
            if (photo != null) Photo(photo, Modifier.fillMaxWidth().padding(bottom = 8.dp), if (big) 16f / 9f else 3f / 2f)
            if (excerpt.isNotBlank()) Excerpt(excerpt, big, Modifier.fillMaxWidth())
        }

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                (if (notes > 0) "$notes note${if (notes == 1) "" else "s"} · " else "") + Dispatches.statusLabel(d, notes),
                fontSize = 12.sp, fontStyle = if (notes > 0) FontStyle.Normal else FontStyle.Italic,
                fontWeight = if (notes > 0) FontWeight.Bold else FontWeight.Normal, color = Ink, modifier = Modifier.weight(1f)
            )
            PressAction("Read", onOpen)
            PressAction("Keep", onKeep)
            PressAction(if (confirmingDelete) "Delete for good?" else "Delete", onDelete, strong = confirmingDelete)
        }
    }
}

@Composable
private fun Excerpt(text: String, big: Boolean, modifier: Modifier) {
    if (text.isBlank()) return
    Text(
        text, fontFamily = FontFamily.Serif, fontSize = if (big) 17.sp else 15.sp, lineHeight = if (big) 25.sp else 22.sp,
        color = Ink, textAlign = TextAlign.Justify, modifier = modifier
    )
}

@Composable
private fun Photo(bmp: Bitmap, modifier: Modifier, ratio: Float) {
    // Black and white, as in an old paper (and as an e-ink screen shows it anyway).
    val bw = remember { ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) }
    Image(
        bitmap = bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, colorFilter = bw,
        modifier = modifier.aspectRatio(ratio).border(1.dp, Ink)
    )
}

@Composable
private fun PressAction(label: String, onClick: () -> Unit, strong: Boolean = false) {
    Text(
        label, fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        color = if (strong) Color.White else Ink, textDecoration = if (strong) null else TextDecoration.Underline,
        modifier = Modifier.then(if (strong) Modifier.background(Ink) else Modifier).clickable { onClick() }.padding(horizontal = 3.dp, vertical = 4.dp)
    )
}

/** The item's cover (for a dispatch EPUB, its first photo), scaled down for the front page. */
@Composable
private fun rememberCoverBitmap(path: String?): Bitmap? {
    val bmp by produceState<Bitmap?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val f = File(path ?: return@runCatching null)
                if (!f.isFile) return@runCatching null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 1200) sample *= 2
                BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
    }
    return bmp
}
