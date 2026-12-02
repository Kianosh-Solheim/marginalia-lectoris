package com.example.ui

import android.widget.Toast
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.DocumentEntity
import com.example.reader.Dispatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Dispatches inbox on the tablet: newest first, as a ruled column like a newspaper's
 * news-in-brief. Each item says when it goes and what happens to it (deleted, or kept as an
 * article when it has notes), with Keep and Delete beside Read.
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
    val dayFmt = remember { SimpleDateFormat("d MMM", Locale.ENGLISH) }

    Column(
        modifier
            .fillMaxSize()
            .background(Color.White)
            .padding(horizontal = 22.dp)
            .testTag("dispatches_pane")
    ) {
        Spacer(Modifier.height(16.dp))
        Text("Dispatches", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 28.sp, color = Color.Black)
        Text(
            "A reading inbox for news and other passing things. Each item is deleted after ${Dispatches.LIFETIME_DAYS} days. " +
                "If you take notes in it, it moves to Articles instead, with its saved copy kept beside your notes.",
            fontSize = 13.sp, color = Color(0xFF3F3F46), modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
        )
        HorizontalDivider(thickness = 2.dp, color = Color.Black)

        if (dispatches.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Nothing here yet.", fontFamily = FontFamily.Serif, fontSize = 18.sp, color = Color.Black)
                Text(
                    "Share a page from your browser to Marginalia Lectoris and choose Dispatch, or add an HTML or PDF file and choose Dispatch.",
                    fontSize = 13.sp, color = Color(0xFF3F3F46)
                )
                Box(
                    Modifier.border(1.5.dp, Color.Black).clickable { onAddDocumentClick() }.padding(horizontal = 14.dp, vertical = 8.dp)
                ) { Text("Add a file", fontWeight = FontWeight.SemiBold, color = Color.Black) }
            }
            return@Column
        }

        LazyColumn(Modifier.fillMaxSize()) {
            items(dispatches, key = { it.id }) { d ->
                val notes = highlightCounts[d.id] ?: 0
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onOpenDocument(d) }
                        .padding(vertical = 12.dp)
                        .testTag("dispatch_row_${d.id}")
                ) {
                    Text(
                        "${d.fileType.uppercase()} · SAVED ${dayFmt.format(Date(d.dateAdded)).uppercase()}",
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 10.sp, color = Color(0xFF52525B)
                    )
                    Text(
                        d.title, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 24.sp,
                        color = Color.Black, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp)
                    )
                    if (d.author.isNotBlank() && d.author != "Unknown Author") {
                        Text(d.author, fontSize = 13.sp, color = Color(0xFF3F3F46), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            (if (notes > 0) "$notes note${if (notes == 1) "" else "s"} · " else "") + Dispatches.statusLabel(d, notes),
                            fontSize = 12.sp, fontStyle = if (notes > 0) androidx.compose.ui.text.font.FontStyle.Normal else androidx.compose.ui.text.font.FontStyle.Italic,
                            color = Color.Black, modifier = Modifier.weight(1f)
                        )
                        TextAction("Read") { onOpenDocument(d) }
                        TextAction("Keep") {
                            scope.launch(Dispatchers.IO) {
                                runCatching { Dispatches.keep(context, d) }
                                launch(Dispatchers.Main) { Toast.makeText(context, "Kept: “${d.title}” is now in Articles", Toast.LENGTH_SHORT).show() }
                            }
                        }
                        if (confirmDelete == d.id) {
                            TextAction("Delete for good?", bold = true) { confirmDelete = null; onDeleteDocument(d) }
                        } else {
                            TextAction("Delete") { confirmDelete = d.id }
                        }
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = Color.Black)
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }
}

@Composable
private fun TextAction(label: String, bold: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        fontSize = 13.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.SemiBold,
        color = Color.Black,
        textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
        modifier = Modifier.clickable { onClick() }.padding(vertical = 4.dp)
    )
}
