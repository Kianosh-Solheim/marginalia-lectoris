package com.example.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.File

/**
 * A notification with a progress bar while a read-along EPUB is made (on the tablet or the phone), and one that
 * says when it is ready. While one runs, [ReadAlongExportService] keeps the app going with the screen off.
 * Redrawn at most every few seconds (every 15 s on e-ink would be kinder, but a phone wants a moving bar).
 */
object ReadAlongNotify {
    private const val CHANNEL = "read_along_export"
    private const val NOTE_ID = 4790
    private val running = LinkedHashMap<String, Job>()
    private var lastDrawn = 0L

    private data class Job(val title: String, var msg: String, var frac: Float?)

    private fun nm(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "EPUB with audio export", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of a read-along EPUB being made"
                setShowBadge(false)
            })
        }
        return nm
    }

    private fun open(ctx: Context) = PendingIntent.getActivity(ctx, 0, ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: Intent(),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** The notification for what runs now (null when nothing does). */
    @Synchronized
    internal fun current(ctx: Context): Notification? {
        val j = running.values.lastOrNull() ?: return null
        val more = if (running.size > 1) " (+${running.size - 1} more)" else ""
        return NotificationCompat.Builder(ctx, CHANNEL).also { nm(ctx) }
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("EPUB with audio: ${j.title}$more")
            .setContentText(j.msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(j.msg))
            .setProgress(1000, ((j.frac ?: 0f).coerceIn(0f, 1f) * 1000).toInt(), j.frac == null)
            .setOnlyAlertOnce(true).setOngoing(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open(ctx)).build()
    }

    @Synchronized
    fun start(ctx: Context, key: String, title: String) {
        running[key] = Job(title.ifBlank { "Book" }, "Starting…", null)
        lastDrawn = 0
        draw(ctx.applicationContext, force = true)
        ReadAlongExportService.start(ctx.applicationContext)
    }

    /** [frac] null: no measure of how far (a moving bar). */
    @Synchronized
    fun update(ctx: Context, key: String, msg: String? = null, frac: Float? = running[key]?.frac) {
        val j = running[key] ?: return
        if (msg != null) j.msg = msg
        j.frac = frac
        draw(ctx.applicationContext)
    }

    @Synchronized
    fun finish(ctx: Context, key: String, file: File?, error: String? = null) {
        val j = running.remove(key) ?: return
        val app = ctx.applicationContext
        val nm = nm(app)
        runCatching {
            nm.notify(NOTE_ID + 1 + (key.hashCode() and 0xffff), NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(if (error == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(if (error == null) "EPUB with audio ready: ${j.title}" else "EPUB with audio failed: ${j.title}")
                .setContentText(error ?: file?.name.orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(error ?: file?.name.orEmpty()))
                .setContentIntent(open(app)).setAutoCancel(true).build())
        }
        if (running.isEmpty()) { nm.cancel(NOTE_ID); ReadAlongExportService.stop(app) } else draw(app, force = true)
    }

    private fun draw(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDrawn < 1500) return
        lastDrawn = now
        val n = current(ctx) ?: return
        runCatching { nm(ctx).notify(NOTE_ID, n) }
    }

    internal const val ID = NOTE_ID

    internal fun placeholder(ctx: Context): Notification = NotificationCompat.Builder(ctx, CHANNEL).also { nm(ctx) }
        .setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("EPUB with audio").setSilent(true).build()
}

/** Keeps a read-along export going with the screen off, showing [ReadAlongNotify]'s notification. */
class ReadAlongExportService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    /** Keeps the processor awake with the screen off (power saving otherwise slows or stops the work). */
    private var wake: android.os.PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        wake = runCatching {
            (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "marginalia:read-along-export").apply { acquire(6 * 3600_000L) }
        }.getOrNull()
    }

    override fun onDestroy() {
        runCatching { if (wake?.isHeld == true) wake?.release() }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground always comes first (Android requires it after startForegroundService), then a stop if the
        // export already finished.
        val now = ReadAlongNotify.current(this)
        val n = now ?: ReadAlongNotify.placeholder(this)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ReadAlongNotify.ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ReadAlongNotify.ID, n)
        }
        if (now == null) {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        fun start(ctx: Context) {
            // Not allowed from the background on newer Android: the plain notification still shows the progress.
            runCatching {
                val i = Intent(ctx, ReadAlongExportService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, ReadAlongExportService::class.java)) }
        }
    }
}
