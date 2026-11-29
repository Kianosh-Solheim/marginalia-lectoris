package com.example.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import com.example.R
import com.example.data.local.AppDatabase
import com.example.data.local.DocumentEntity
import com.example.reader.AudiobookPlayer
import com.example.reader.AudiobookSyncMap
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The Continue reading widget while an audiobook plays: the book with its cover and controls, the sentences as
 * they are read (like lyrics, when the book has a sync map), and the other books in one small line.
 *
 * E-ink: it is redrawn when playing starts or stops, the chapter or the speed changes, a widget button is pressed,
 * and otherwise every 30 seconds while playing, not with every sentence.
 */
object ListeningWidget {
    const val ACTION_TOGGLE = "com.example.widget.ACTION_LISTEN_TOGGLE"
    const val ACTION_BACK = "com.example.widget.ACTION_LISTEN_BACK"
    const val ACTION_FORWARD = "com.example.widget.ACTION_LISTEN_FORWARD"
    private const val EVERY_MS = 30_000L

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val maps = ConcurrentHashMap<Long, Any>()   // docId -> AudiobookSyncMap, or NONE when the book has no map
    private val NONE = Any()
    @Volatile private var lastKey = ""
    @Volatile private var lastAt = 0L

    /** Called with each player tick (main thread): redraws the widgets only when it is worth an e-ink refresh. */
    fun onPlayerState(ctx: Context, s: AudiobookPlayer.State) {
        val key = "${s.docId}|${s.started}|${s.playing}|${s.chapterIndex}|${s.speed}"
        val now = System.currentTimeMillis()
        if (key == lastKey && !(s.playing && now - lastAt >= EVERY_MS)) return
        lastKey = key; lastAt = now
        refresh(ctx.applicationContext, s.docId)
    }

    /** After a widget button: redraw once the player has moved. */
    fun refreshSoon(ctx: Context) {
        val app = ctx.applicationContext
        main.postDelayed({ lastAt = System.currentTimeMillis(); refresh(app, AudiobookPlayer.state.value.docId) }, 350)
    }

    private fun refresh(ctx: Context, docId: Long) = worker.execute {
        runCatching {
            if (docId != 0L && !maps.containsKey(docId)) {
                val doc = runBlocking { AppDatabase.getInstance(ctx).documentDao().getDocumentById(docId) }
                val map = doc?.let { runBlocking { AudiobookSyncMap.load(ctx, it) } }
                maps[docId] = map ?: NONE
            }
            ContinueReadingWidgetProvider.refreshAllWidgets(ctx)
        }
    }

    /** A book's sync map changed (made or removed): read it again next time. */
    fun forgetMap(docId: Long) { maps.remove(docId) }

    private fun mapOf(docId: Long): AudiobookSyncMap? = maps[docId] as? AudiobookSyncMap

    private fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

    private fun broadcast(ctx: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(ctx, code, Intent(ctx, ContinueReadingWidgetProvider::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun build(ctx: Context, appWidgetId: Int, layout: ContinueLayout, doc: DocumentEntity, s: AudiobookPlayer.State, others: List<DocumentEntity>): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_continue_listening)
        val dur = s.durationMs.coerceAtLeast(1)
        v.setTextViewText(R.id.listen_title, doc.title)
        v.setTextViewText(R.id.listen_chapter, listOf(s.chapter, "${clock(s.positionMs)} of ${clock(s.durationMs)}").filter { it.isNotBlank() }.joinToString(" · "))
        v.setTextViewText(R.id.listen_speed, if (s.speed != 1f) "%.2g×".format(s.speed) else "")
        v.setImageViewBitmap(R.id.listen_progress, ContinueReadingWidgetProvider.renderEInkProgressBitmap((s.positionMs.toFloat() / dur).coerceIn(0f, 1f)))
        runCatching { v.setImageViewBitmap(R.id.listen_cover, ContinueReadingWidgetProvider.loadOrCreateSharedCoverBitmap(ctx, doc, layout)) }
        v.setImageViewResource(R.id.listen_play, if (s.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
        v.setContentDescription(R.id.listen_play, if (s.playing) "Pause" else "Play")
        v.setOnClickPendingIntent(R.id.listen_play, broadcast(ctx, ACTION_TOGGLE, 9301))
        v.setOnClickPendingIntent(R.id.listen_back, broadcast(ctx, ACTION_BACK, 9302))
        v.setOnClickPendingIntent(R.id.listen_fwd, broadcast(ctx, ACTION_FORWARD, 9303))
        val open = PendingIntent.getActivity(ctx, appWidgetId * 31 + 9400, ContinueReadingWidgetProvider.buildResumeIntent(ctx, doc),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        v.setOnClickPendingIntent(R.id.listen_book, open)

        // How much fits: the small sizes keep the book and its buttons; the tall ones get the sentences.
        val around = when (layout) {
            ContinueLayout.COMPACT, ContinueLayout.MEDIUM, ContinueLayout.TABLET_WIDE -> -1
            ContinueLayout.EXPANDED, ContinueLayout.TABLET_LARGE -> 1
            ContinueLayout.TABLET_XL -> 3
        }
        if (layout == ContinueLayout.COMPACT) {
            v.setViewVisibility(R.id.listen_cover, View.GONE)
            v.setViewVisibility(R.id.listen_back, View.GONE)
            v.setViewVisibility(R.id.listen_fwd, View.GONE)
        }
        val lines = listOf(R.id.listen_b3, R.id.listen_b2, R.id.listen_b1, R.id.listen_now, R.id.listen_a1, R.id.listen_a2, R.id.listen_a3)
        if (around < 0) v.setViewVisibility(R.id.listen_lyrics, View.GONE)
        else {
            val map = mapOf(doc.id)
            val i = map?.indexAt(s.positionMs) ?: -1
            lines.forEachIndexed { k, id ->
                val off = k - 3
                val text = if (map == null || i < 0) (if (off == 0) "The sentences show here once the book is synced with its audio." else "")
                    else if (kotlin.math.abs(off) <= around) map.text.getOrNull(i + off).orEmpty() else ""
                v.setTextViewText(id, if (off == 0 && map != null && text.isNotBlank()) "“$text”" else text)
                v.setViewVisibility(id, if (text.isBlank()) View.GONE else View.VISIBLE)
            }
            if (map == null) v.setTextColor(R.id.listen_now, 0xFF52525B.toInt())
        }

        // Everything else in the library, in one line.
        val rest = others.filter { it.id != doc.id }.take(8).joinToString("  ·  ") { it.title }
        val showOthers = layout != ContinueLayout.COMPACT && layout != ContinueLayout.MEDIUM && rest.isNotBlank()
        v.setTextViewText(R.id.listen_others, "Also: $rest")
        v.setViewVisibility(R.id.listen_others, if (showOthers) View.VISIBLE else View.GONE)
        v.setViewVisibility(R.id.listen_others_rule, if (showOthers) View.VISIBLE else View.GONE)
        if (showOthers) {
            val lib = PendingIntent.getActivity(ctx, appWidgetId * 31 + 9500,
                Intent(ctx, com.example.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            v.setOnClickPendingIntent(R.id.listen_others, lib)
        }
        return v
    }
}
