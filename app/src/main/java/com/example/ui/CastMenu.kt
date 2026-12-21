package com.example.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.cast.GoogleCast
import com.example.server.WebServer
import java.net.URLEncoder

/** The audience screen's address for a WebView on the tablet itself (signed in with the app's own token). */
internal fun localAudienceUrl(port: Int): String {
    val next = URLEncoder.encode("#/audience", "UTF-8")
    return "http://127.0.0.1:$port/api/local-login?t=${WebServer.localToken}&next=$next"
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The audience screen on a second display: Miracast / wireless display, or a cable (HDMI, USB‑C). */
private class AudiencePresentation(activity: Activity, display: Display, private val pageUrl: String) : Presentation(activity, display) {
    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val w = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            setBackgroundColor(android.graphics.Color.BLACK)
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl(pageUrl)
        }
        web = w
        setContentView(w)
    }

    override fun onStop() {
        web?.destroy(); web = null
        super.onStop()
    }
}

/**
 * While the presenter screen is open: shows the audience screen on any second display Android
 * offers for presentations, and says which one (null when none) through [onDisplay].
 */
@Composable
fun SecondScreen(port: Int?, onDisplay: (String?) -> Unit) {
    val context = LocalContext.current
    DisposableEffect(port) {
        val activity = context.findActivity()
        val dm = context.getSystemService(DisplayManager::class.java)
        var shown: AudiencePresentation? = null
        fun update() {
            val display = dm?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)?.firstOrNull()
            if (shown != null && (display == null || shown?.display?.displayId != display.displayId)) {
                runCatching { shown?.dismiss() }; shown = null
            }
            if (display != null && shown == null && port != null && activity != null && !activity.isFinishing) {
                shown = runCatching { AudiencePresentation(activity, display, localAudienceUrl(port)).also { it.show() } }.getOrNull()
            }
            onDisplay(if (shown != null) display?.name ?: "Second screen" else null)
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = update()
            override fun onDisplayRemoved(displayId: Int) = update()
            override fun onDisplayChanged(displayId: Int) {}
        }
        dm?.registerDisplayListener(listener, null)
        update()
        onDispose {
            dm?.unregisterDisplayListener(listener)
            runCatching { shown?.dismiss() }
            onDisplay(null)
        }
    }
}

/** Opens Android's own Cast / wireless display settings (Miracast), or the display settings. */
private fun openWirelessDisplaySettings(context: Context) {
    val tries = listOf(Settings.ACTION_CAST_SETTINGS, "android.settings.WIFI_DISPLAY_SETTINGS", Settings.ACTION_DISPLAY_SETTINGS)
    for (action in tries) {
        val ok = runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
        if (ok) return
    }
}

/** The presenter screen's Cast menu: Google Cast, wireless display or cable, AirPlay and computers. */
@Composable
fun CastMenu(secondScreen: String?, audienceUrl: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val grey = Color(0xFF52525B)
    val state by GoogleCast.state
    val devices by GoogleCast.devices
    val problem by GoogleCast.problem
    var editing by remember { mutableStateOf(false) }
    var idText by remember { mutableStateOf(GoogleCast.appId(context)) }
    DisposableEffect(Unit) {
        GoogleCast.startDiscovery(context)
        onDispose { GoogleCast.stopDiscovery() }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 620.dp).fillMaxWidth(0.94f).border(1.5.dp, Color.Black, RoundedCornerShape(4.dp)), color = Color.White, shape = RoundedCornerShape(4.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Show on a screen", fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Color.Black, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("Done", color = Color.Black, fontWeight = FontWeight.Bold) }
                }
                Text("The screen shows what the audience screen shows: slides, animations, your ink, the laser and black. Your notes and the timer stay on the tablet.",
                    fontSize = 14.sp, color = grey)

                // ---------------------------------------------------------------- Google Cast
                Heading("Chromecast or Google TV (Google Cast)")
                when {
                    problem == "setup" || editing -> {
                        Text("Google Cast needs the slide receiver to be registered once (Cast SDK Developer Console). Paste its application ID here.",
                            fontSize = 14.sp, color = Color.Black)
                        OutlinedTextField(idText, { idText = it.filter { c -> c.isLetterOrDigit() }.take(16) }, singleLine = true,
                            label = { Text("Receiver application ID") }, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InkButton("Save", filled = true, onClick = {
                                GoogleCast.setAppId(context, idText); editing = false; GoogleCast.startDiscovery(context)
                            })
                            if (editing) InkButton("Cancel", onClick = { editing = false; idText = GoogleCast.appId(context) })
                        }
                    }
                    problem == "loading" -> Text("Starting Google Cast…", fontSize = 14.sp, color = grey)
                    problem != null -> Text(problem.orEmpty(), fontSize = 14.sp, color = Color.Black)
                    GoogleCast.needsRestart(context) -> Text("Close and reopen the app to use the new receiver ID.", fontSize = 14.sp, color = Color.Black)
                    else -> {
                        when (val s = state) {
                            is GoogleCast.State.Casting -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("● Casting to ${s.name}", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.Black, modifier = Modifier.weight(1f))
                                InkButton("Stop casting", onClick = { GoogleCast.disconnect() })
                            }
                            is GoogleCast.State.Connecting -> Text("Connecting to ${s.name}…", fontSize = 15.sp, color = Color.Black)
                            is GoogleCast.State.Failed -> Text(s.message, fontSize = 14.sp, color = Color(0xFFB91C1C))
                            GoogleCast.State.Idle -> {}
                        }
                        if (state !is GoogleCast.State.Casting) {
                            if (devices.isEmpty()) Text("Looking for Chromecasts and Google TVs on this Wi‑Fi…", fontSize = 14.sp, color = grey)
                            devices.forEach { d ->
                                Row(Modifier.fillMaxWidth().border(1.5.dp, Color.Black, RoundedCornerShape(4.dp)).clickable { GoogleCast.connect(d) }.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(d.name, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.Black)
                                        if (d.description.isNotBlank()) Text(d.description, fontSize = 12.sp, color = grey)
                                    }
                                    Text("Cast", fontWeight = FontWeight.Bold, color = Color.Black)
                                }
                            }
                        }
                        Text("Change receiver ID", fontSize = 12.sp, color = grey, modifier = Modifier.clickable { editing = true })
                    }
                }

                // ---------------------------------------------------------------- Miracast / cable
                Heading("Wireless display (Miracast) or cable")
                if (secondScreen != null) {
                    Text("● Showing the audience screen on $secondScreen.", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.Black)
                } else {
                    Text("Connect a TV or meeting-room display in the tablet's Cast or wireless display settings, or plug in a USB‑C video adapter. The slides appear on it by themselves. Not every tablet offers this; if yours shows nothing, use Google Cast or a computer.",
                        fontSize = 14.sp, color = Color.Black)
                    InkButton("Open the tablet's Cast settings", onClick = { openWirelessDisplaySettings(context) })
                }

                // ---------------------------------------------------------------- AirPlay
                Heading("Apple TV (AirPlay)")
                Text("Android tablets cannot send to AirPlay. Use a Mac, iPad or iPhone on the same Wi‑Fi: open ${audienceUrl ?: "the library address"}/#/audience in Safari, type the PIN, then Screen Mirroring → the Apple TV (on a Mac: Use as separate display, drag the window onto it and press F). You keep presenting on the tablet.",
                    fontSize = 14.sp, color = Color.Black)

                // ---------------------------------------------------------------- computers
                Heading("A computer connected to the projector")
                Text("Open ${audienceUrl ?: "the library address"}/#/audience in its browser and press F for full screen. A Windows laptop can also pass it on with Windows + K (Miracast).",
                    fontSize = 14.sp, color = Color.Black)
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color.Black, modifier = Modifier.padding(top = 8.dp))
}
