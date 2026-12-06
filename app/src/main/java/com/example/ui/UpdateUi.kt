package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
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
import com.example.reader.AppUpdater
import com.example.reader.AppUpdater.State

private val UGrey = Color(0xFF3F3F46)

private fun mb(bytes: Long) = if (bytes <= 0) "?" else "%.0f MB".format(bytes / 1_000_000.0)

/**
 * The strip on the front page while there is a new version: "Update available — Update now".
 * Shows nothing when there is no update, or after "Later" for that version.
 */
@Composable
fun UpdateBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    var dismissed by remember { mutableStateOf(AppUpdater.dismissedVersion(context)) }
    val s = state
    if (s is State.Idle || s is State.Checking || s is State.UpToDate) return
    if (s is State.Failed && s.retry == null) return
    if (s is State.Available && s.version == dismissed) return

    Row(
        modifier
            .fillMaxWidth()
            .background(Color.White)
            .border(1.5.dp, Color.Black)
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .testTag("update_banner"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            bannerText(s),
            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.Black,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        UpdateActions(s, onLater = { v -> AppUpdater.dismiss(context, v); dismissed = v })
    }
}

private fun bannerText(s: State): String = when (s) {
    is State.Available -> "Update available · ${s.version}"
    is State.Downloading -> "Downloading ${s.version} · ${mb(s.done)} of ${mb(s.size)}"
    is State.NeedsPermission -> "Allow Marginalia to install its updates"
    is State.Installing -> "Update ${s.version} ready to install"
    is State.Failed -> s.message
    else -> ""
}

/** The buttons for the update in hand, shared by the front-page strip and Settings. */
@Composable
private fun UpdateActions(s: State, onLater: ((String) -> Unit)?) {
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when (s) {
            is State.Available -> {
                if (onLater != null) InkButton("Later", quiet = true, onClick = { onLater(s.version) })
                InkButton("Update now", filled = true, onClick = { AppUpdater.update(context, s) }, modifier = Modifier.testTag("update_now"))
            }
            is State.NeedsPermission -> InkButton("Allow…", filled = true, onClick = { AppUpdater.openInstallPermission(context) })
            is State.Installing -> InkButton("Install", filled = true, onClick = { AppUpdater.install(context, s.version, s.apk) })
            is State.Failed -> if (s.retry != null) InkButton("Try again", onClick = { AppUpdater.update(context, s.retry) })
            else -> {}
        }
    }
}

/** Settings → Updates: the installed version, "Check for updates", and the automatic check. */
@Composable
fun UpdateSettingsSection() {
    val context = LocalContext.current
    val state by AppUpdater.state.collectAsState()
    val installed = remember { AppUpdater.installedVersion(context) }
    val release = remember { AppUpdater.isReleaseBuild(context) }
    var auto by remember { mutableStateOf(AppUpdater.autoCheckEnabled(context)) }
    val s = state

    Box(Modifier.fillMaxWidth().border(1.5.dp, Color.Black, RoundedCornerShape(4.dp)).padding(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Updates", style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Serif), fontWeight = FontWeight.Bold, color = Color.Black)
            Text(
                "New versions come from the app's GitHub releases, the same ones Obtainium uses. Android asks once to confirm " +
                    "the install; then the app opens again by itself.",
                style = MaterialTheme.typography.bodySmall, color = UGrey
            )
            Text("This version: $installed", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, color = Color.Black)
            if (!release) Text("This is a test build, not a release, so it cannot be updated from here.", style = MaterialTheme.typography.bodySmall, color = UGrey)

            val status = when (s) {
                is State.Checking -> "Checking…"
                is State.UpToDate -> "Up to date."
                is State.Available -> "Version ${s.version} is available (${mb(s.size)})."
                is State.Idle -> ""
                else -> bannerText(s)
            }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.Black)
            if (s is State.Available && s.notes.isNotBlank()) Text(
                s.notes.take(600), style = MaterialTheme.typography.bodySmall, color = UGrey,
                maxLines = 8, overflow = TextOverflow.Ellipsis
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val busy = s is State.Checking || s is State.Downloading
                InkButton(
                    "Check for updates", enabled = release && !busy,
                    onClick = { AppUpdater.check(context) }, modifier = Modifier.testTag("check_for_updates")
                )
                UpdateActions(s, onLater = null)
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Check when the app opens", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = Color.Black)
                    Text("At most every six hours; a new version shows at the top of the library.", style = MaterialTheme.typography.labelSmall, color = Color(0xFF71717A))
                }
                Switch(
                    checked = auto,
                    onCheckedChange = { auto = it; AppUpdater.setAutoCheck(context, it) },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White, checkedTrackColor = Color.Black,
                        uncheckedThumbColor = Color.Black, uncheckedTrackColor = Color(0xFFE4E4E7)
                    )
                )
            }
        }
    }
}
