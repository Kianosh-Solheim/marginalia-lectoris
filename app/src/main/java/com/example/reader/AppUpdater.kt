package com.example.reader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The app's own update check, so new versions can be installed without Obtainium: asks GitHub for
 * the latest release, downloads its APK, checks it is this app signed with the same key, and hands
 * it to Android's installer (which asks once to confirm). After the update the app opens again by
 * itself ([Restarter]); Android's "App installed — Open" button does the same where that is blocked.
 */
object AppUpdater {
    private const val LATEST = "https://api.github.com/repos/Kianosh-Solheim/marginalia-lectoris/releases/latest"
    private const val PREFS = "app_updater"
    private const val AUTO_EVERY_MS = 6L * 60 * 60 * 1000

    sealed class State {
        object Idle : State()
        object Checking : State()
        data class UpToDate(val installed: String) : State()
        data class Available(val version: String, val notes: String, val apkUrl: String, val size: Long) : State()
        data class Downloading(val version: String, val done: Long, val size: Long) : State()
        /** Downloaded and checked; Android's installer is (or is about to be) on screen. */
        data class Installing(val version: String, val apk: File) : State()
        /** Android must first be told this app may install apps ("Install unknown apps"). */
        data class NeedsPermission(val version: String, val apk: File) : State()
        data class Failed(val message: String, val retry: Available?) : State()
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun installedVersion(c: Context): String = runCatching {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName
    }.getOrNull() ?: "?"

    /** Only builds from the release workflow (1.0.N) can be updated from a release; local and check builds cannot. */
    fun isReleaseBuild(c: Context) = Regex("""\d+(\.\d+)+""").matches(installedVersion(c))

    fun autoCheckEnabled(c: Context) = prefs(c).getBoolean("auto", true)
    fun setAutoCheck(c: Context, on: Boolean) { prefs(c).edit().putBoolean("auto", on).apply() }

    /** The version the banner on the front was closed for ("Later"): it stays away until a newer one. */
    fun dismissedVersion(c: Context): String = prefs(c).getString("dismissed", "") ?: ""
    fun dismiss(c: Context, version: String) { prefs(c).edit().putString("dismissed", version).apply() }

    /** On opening the app: a quiet check, at most every few hours, when it is turned on. */
    fun checkSoon(c: Context) {
        val ctx = c.applicationContext
        if (!autoCheckEnabled(ctx) || !isReleaseBuild(ctx)) return
        if (_state.value !is State.Idle && _state.value !is State.UpToDate && _state.value !is State.Failed) return
        val last = prefs(ctx).getLong("lastCheck", 0)
        if (System.currentTimeMillis() - last < AUTO_EVERY_MS) {
            // Still show what an earlier check found, without asking GitHub again.
            restoreFound(ctx)
            return
        }
        check(ctx, quiet = true)
    }

    /** "Check for updates". */
    fun check(c: Context, quiet: Boolean = false) {
        val ctx = c.applicationContext
        if (job?.isActive == true) return
        job = scope.launch {
            if (!quiet) _state.value = State.Checking
            runCatching { fetchLatest(ctx) }
                .onSuccess { found ->
                    prefs(ctx).edit().putLong("lastCheck", System.currentTimeMillis()).apply()
                    _state.value = found ?: State.UpToDate(installedVersion(ctx))
                    remember(ctx, found)
                }
                .onFailure { e ->
                    _state.value = if (quiet) State.Idle else State.Failed("Could not reach GitHub: ${e.message ?: e.javaClass.simpleName}", null)
                }
        }
    }

    private fun fetchLatest(ctx: Context): State.Available? {
        val conn = (URL(LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "MarginaliaLectoris-updater")
        }
        try {
            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.optString("tag_name").removePrefix("v")
            val assets = json.optJSONArray("assets") ?: return null
            var apk: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", true)) { apk = a; break }
            }
            if (apk == null || compareVersions(version, installedVersion(ctx)) <= 0) return null
            return State.Available(
                version = version,
                notes = json.optString("body").trim(),
                apkUrl = apk.getString("browser_download_url"),
                size = apk.optLong("size", -1)
            )
        } finally { conn.disconnect() }
    }

    private fun remember(ctx: Context, found: State.Available?) {
        val e = prefs(ctx).edit()
        if (found == null) e.remove("found") else e.putString("found", JSONObject()
            .put("version", found.version).put("notes", found.notes).put("url", found.apkUrl).put("size", found.size).toString())
        e.apply()
    }

    private fun restoreFound(ctx: Context) {
        val raw = prefs(ctx).getString("found", null) ?: return
        val j = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val v = j.optString("version")
        if (compareVersions(v, installedVersion(ctx)) > 0)
            _state.value = State.Available(v, j.optString("notes"), j.optString("url"), j.optLong("size", -1))
    }

    /** "Update now": download, check, install. */
    fun update(c: Context, a: State.Available) {
        val ctx = c.applicationContext
        if (job?.isActive == true) return
        job = scope.launch {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val part = File(dir, "MarginaliaLectoris-${a.version}.apk.part")
            val apk = File(dir, "MarginaliaLectoris-${a.version}.apk")
            try {
                _state.value = State.Downloading(a.version, 0, a.size)
                download(a.apkUrl, part) { done, total -> _state.value = State.Downloading(a.version, done, if (total > 0) total else a.size) }
                if (a.size > 0 && part.length() != a.size) error("the download was incomplete")
                if (!part.renameTo(apk)) error("could not save the download")
                verify(ctx, apk)
                install(ctx, a.version, apk)
            } catch (e: Throwable) {
                part.delete(); apk.delete()
                _state.value = State.Failed("Update failed: ${e.message ?: e.javaClass.simpleName}", a)
            }
        }
    }

    private fun download(url: String, to: File, progress: (Long, Long) -> Unit) {
        var conn = URL(url).openConnection() as HttpURLConnection
        // GitHub sends release files from another host; follow by hand in case a redirect is not followed.
        repeat(5) {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 20_000; conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", "MarginaliaLectoris-updater")
            val code = conn.responseCode
            if (code in 300..399) {
                val next = conn.getHeaderField("Location") ?: error("HTTP $code")
                conn.disconnect(); conn = URL(URL(url), next).openConnection() as HttpURLConnection
            } else {
                if (code != 200) error("HTTP $code")
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    to.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L; var lastShown = 0L
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            // Fewer screen updates for e-ink: about every 2 MB.
                            if (done - lastShown > 2_000_000) { lastShown = done; progress(done, total) }
                        }
                        progress(done, total)
                    }
                }
                conn.disconnect()
                return
            }
        }
        error("too many redirects")
    }

    /** The file must be this app, a newer version, signed with the key of the installed one. */
    @Suppress("DEPRECATION")
    private fun verify(ctx: Context, apk: File) {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val file = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: error("the file is not an app")
        val mine = pm.getPackageInfo(ctx.packageName, flags)
        if (file.packageName != ctx.packageName) error("the file is a different app (${file.packageName})")
        if (versionCode(file) <= versionCode(mine)) error("the file is not newer than this version")
        if (signatures(file) != signatures(mine)) error("the file is not signed with this app's key")
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signatures(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            val s = p.signingInfo ?: return emptySet()
            if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory
        } else p.signatures
        return sigs.orEmpty().map { it.toCharsString() }.toSet()
    }

    /** Opens Android's installer, or first asks for "Install unknown apps" for this app. */
    fun install(c: Context, version: String, apk: File) {
        val ctx = c.applicationContext
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            _state.value = State.NeedsPermission(version, apk)
            return
        }
        _state.value = State.Installing(version, apk)
        prefs(ctx).edit().putLong("installStarted", System.currentTimeMillis()).apply()
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    /** The system page where this app is allowed to install updates. */
    fun openInstallPermission(c: Context) {
        val intent = if (Build.VERSION.SDK_INT >= 26)
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
        else Intent(Settings.ACTION_SECURITY_SETTINGS)
        c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Back from the permission page: carry on if it was granted. */
    fun resumeAfterPermission(c: Context) {
        val s = _state.value
        if (s is State.NeedsPermission && s.apk.exists() &&
            (Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls())) install(c, s.version, s.apk)
    }

    fun reset() { _state.value = State.Idle }

    /** Numeric comparison of 1.0.224-style versions. */
    fun compareVersions(a: String, b: String): Int {
        val x = Regex("""\d+""").findAll(a).map { it.value.toLong() }.toList()
        val y = Regex("""\d+""").findAll(b).map { it.value.toLong() }.toList()
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    /** After an update this app started: open it again, and clear the downloaded file. */
    class Restarter : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            File(context.cacheDir, "updates").deleteRecursively()
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val started = p.getLong("installStarted", 0)
            p.edit().remove("installStarted").remove("found").apply()
            // Only for an update started from the app itself (not one from Obtainium), within the last hour.
            if (System.currentTimeMillis() - started > 60 * 60 * 1000) return
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
    }
}
