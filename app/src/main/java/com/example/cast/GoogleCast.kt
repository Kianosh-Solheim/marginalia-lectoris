package com.example.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.example.server.Presentations
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Google Cast for presentation mode: the audience screen on a Chromecast or Google TV.
 *
 * A Cast receiver is a web page that the TV loads from the internet (here: cast-receiver/ in the
 * repository, published on GitHub Pages). It cannot reach the tablet's own server, so the tablet
 * sends it everything over the Cast connection: a JPEG of each new slide state (drawn by the
 * presenter page, see slideFrame in present.js) and small live messages for ink, laser and black.
 * The receiver is registered in Google's Cast SDK Developer Console; its application ID is kept in
 * the app's settings, so no new build is needed to change it.
 */
object GoogleCast {
    const val NAMESPACE = "urn:x-cast:no.marginalia.present"
    private const val PREFS = "cast_prefs"
    private const val TAG = "GoogleCast"
    /** Cast messages may be at most 64 KB; longer ones go in parts. */
    private const val PART = 48_000

    data class Device(val id: String, val name: String, val description: String)

    sealed class State {
        data object Idle : State()
        data class Connecting(val name: String) : State()
        data class Casting(val name: String) : State()
        data class Failed(val message: String) : State()
    }

    val devices = mutableStateOf<List<Device>>(emptyList())
    val state = mutableStateOf<State>(State.Idle)

    private val main = Handler(Looper.getMainLooper())
    private var castContext: CastContext? = null
    private var router: MediaRouter? = null
    private var selector: MediaRouteSelector? = null
    private var session: CastSession? = null
    private var feed: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var seq = 0L

    fun appId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("app_id", "")?.trim().orEmpty()

    fun setAppId(context: Context, id: String) {
        val clean = id.trim().uppercase()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("app_id", clean).apply()
        selector = null
    }

    /** True when the Cast framework started with another receiver: a new ID applies after the app restarts. */
    fun needsRestart(context: Context): Boolean = startedWith != null && startedWith != appId(context)
    private var startedWith: String? = null

    /**
     * Why Google Cast cannot be used yet: "setup" (no receiver ID), "loading" (the Cast framework is
     * starting), a message, or null when it is ready. Watched by the Cast menu; [prepare] updates it.
     */
    val problem = mutableStateOf<String?>("loading")

    /** Starts the Cast framework (once). Call on the main thread. */
    fun prepare(context: Context) {
        if (appId(context).isBlank()) { problem.value = "setup"; return }
        if (castContext != null) { problem.value = null; return }
        if (loading) return
        loading = true
        problem.value = "loading"
        val app = context.applicationContext
        try {
            CastContext.getSharedInstance(app, java.util.concurrent.Executors.newSingleThreadExecutor())
                .addOnSuccessListener { cc ->
                    loading = false
                    castContext = cc
                    startedWith = appId(app)
                    cc.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
                    // A session that is still running (the presenter screen was closed and opened again).
                    cc.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let { started(it) }
                    problem.value = null
                    startDiscovery(app)
                }
                .addOnFailureListener { e ->
                    loading = false
                    Log.w(TAG, "No Cast", e)
                    problem.value = NO_PLAY_SERVICES
                }
        } catch (e: Throwable) {
            loading = false
            Log.w(TAG, "No Cast", e)
            problem.value = NO_PLAY_SERVICES
        }
    }
    private var loading = false
    private const val NO_PLAY_SERVICES = "Google Cast needs Google Play services, which this tablet does not offer right now (on a BOOX: enable Google Play under Settings → Apps)."

    private val routerCallback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }

    /** Looks for Cast devices on the Wi‑Fi while the Cast menu is open. */
    fun startDiscovery(context: Context) {
        if (castContext == null) { prepare(context); return }
        val r = router ?: MediaRouter.getInstance(context.applicationContext).also { router = it }
        val sel = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(startedWith ?: appId(context))).build()
        r.removeCallback(routerCallback)
        selector = sel
        r.addCallback(sel, routerCallback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refresh()
    }

    fun stopDiscovery() {
        router?.removeCallback(routerCallback)
    }

    private fun refresh() {
        val r = router ?: return
        val sel = selector ?: return
        devices.value = r.routes.filter { !it.isDefault && it.isEnabled && it.matchesSelector(sel) }
            .map { Device(it.id, it.name, it.description.orEmpty()) }
            .sortedBy { it.name.lowercase() }
    }

    fun connect(device: Device) {
        val r = router ?: return
        val route = r.routes.firstOrNull { it.id == device.id } ?: return
        state.value = State.Connecting(device.name)
        r.selectRoute(route)
    }

    fun disconnect() {
        runCatching { castContext?.sessionManager?.endCurrentSession(true) }
        stopFeed()
        state.value = State.Idle
    }

    val casting: Boolean get() = state.value is State.Casting

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(s: CastSession) {
            state.value = State.Connecting(s.castDevice?.friendlyName ?: "the TV")
        }
        override fun onSessionStarted(s: CastSession, sessionId: String) = started(s)
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = started(s)
        override fun onSessionStartFailed(s: CastSession, error: Int) {
            stopFeed()
            state.value = State.Failed("Could not start casting (error $error). Is the TV on the same Wi‑Fi as the tablet?")
        }
        override fun onSessionEnding(s: CastSession) {}
        override fun onSessionEnded(s: CastSession, error: Int) {
            stopFeed()
            state.value = State.Idle
        }
        override fun onSessionResuming(s: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(s: CastSession, error: Int) { stopFeed(); state.value = State.Idle }
        override fun onSessionSuspended(s: CastSession, reason: Int) {}
    }

    private fun started(s: CastSession) {
        session = s
        state.value = State.Casting(s.castDevice?.friendlyName ?: "the TV")
        Presentations.castWanted = true
        feed?.cancel()
        feed = scope.launch {
            // Pictures of the slides, the newest one only.
            launch {
                Presentations.castFrame.filterNotNull().collectLatest { f ->
                    send(JSONObject().put("t", "frame").put("key", f.key).put("aspect", f.aspect).put("data", f.jpegBase64))
                }
            }
            // Ink, laser and black: everything when the slide or ink changes, only the dot when the laser moves.
            launch {
                var lastFull = ""
                Presentations.liveState.collectLatest { l ->
                    val key = "${l.id}|${l.slide}"
                    val full = "$key|${l.black}|${l.ink?.toString().orEmpty()}"
                    val laser = l.laser ?: JSONObject.NULL
                    if (full != lastFull) {
                        lastFull = full
                        send(JSONObject().put("t", "live").put("key", key).put("black", l.black)
                            .put("ink", l.ink ?: org.json.JSONArray()).put("laser", laser))
                    } else {
                        send(JSONObject().put("t", "laser").put("laser", laser))
                    }
                    delay(50) // at most 20 updates a second (collectLatest drops the ones in between)
                }
            }
        }
    }

    private fun stopFeed() {
        feed?.cancel(); feed = null
        session = null
        Presentations.castWanted = false
    }

    /** Sends one message, in parts when it is too long for a single Cast message. */
    private fun send(msg: JSONObject) {
        val s = session?.takeIf { it.isConnected } ?: return
        val text = msg.toString()
        try {
            if (text.length <= PART) { s.sendMessage(NAMESPACE, text); return }
            val id = ++seq
            val n = (text.length + PART - 1) / PART
            for (i in 0 until n) {
                val part = JSONObject().put("t", "part").put("id", id).put("i", i).put("n", n)
                    .put("d", text.substring(i * PART, minOf(text.length, (i + 1) * PART)))
                s.sendMessage(NAMESPACE, part.toString())
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Send failed", e)
        }
    }

    /** For the presenter screen: stop casting when it closes. */
    fun stopIfCasting() { if (session != null || state.value !is State.Idle) main.post { disconnect() } }
}

/** Tells the Cast framework which receiver to start (named in the manifest). */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(GoogleCast.appId(context).ifBlank { CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID })
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
