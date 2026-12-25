package com.omacom.omawrite.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.sync.HubEvent
import com.omacom.omawrite.ui.DeviceTileCard
import com.omacom.omawrite.ui.LocalNotesTheme
import kotlinx.coroutines.launch

@Composable
fun ClipboardTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = remember { PrefsStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val hubState by hub.state.collectAsState()
    val palette = LocalNotesTheme.current
    var latest by remember { mutableStateOf<LatestClip?>(null) }
    var open by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    fun refreshLatest() {
        scope.launch {
            val base = DeviceTileNet.resolveBase(prefs) ?: return@launch
            latest = DeviceTileNet.fetchLatestClip(base, prefs.deviceToken)
        }
    }

    LaunchedEffect(hubState.connected, hubState.resyncCount) {
        if (!hubState.connected) return@LaunchedEffect
        val base = DeviceTileNet.resolveBase(prefs) ?: return@LaunchedEffect
        latest = DeviceTileNet.fetchLatestClip(base, prefs.deviceToken)
    }

    DisposableEffect(hub) {
        val listener: (HubEvent) -> Unit = { event ->
            if (event.type == "clipboard.changed") {
                scope.launch {
                    val base = DeviceTileNet.resolveBase(prefs) ?: return@launch
                    latest = DeviceTileNet.fetchLatestClip(base, prefs.deviceToken)
                }
            }
        }
        hub.addEventListener(listener)
        onDispose { hub.removeEventListener(listener) }
    }

    val sendNow: () -> Unit = {
        if (!sending) {
            sending = true
            status = "Sending…"
            scope.launch {
                val outcome = DeviceTileNet.pushClipboard(context, prefs)
                sending = false
                status = ClipboardShareLogic.pushStatusMessage(outcome)
                if (outcome == PushOutcome.PUSHED || outcome == PushOutcome.ALREADY_SYNCED) {
                    val base = DeviceTileNet.resolveBase(prefs)
                    if (base != null) latest = DeviceTileNet.fetchLatestClip(base, prefs.deviceToken)
                }
            }
        }
    }

    DeviceTileCard(
        icon = "📋",
        title = "Clipboard",
        subtitle = ClipboardShareLogic.clipSubtitle(latest),
        trailing = if (sending) "…" else "SEND",
        modifier = modifier,
        onClick = {
            status = ""
            open = true
            refreshLatest()
        },
    )

    if (open) {
        AlertDialog(
            onDismissRequest = { if (!sending) open = false },
            containerColor = palette.panel,
            titleContentColor = palette.text,
            textContentColor = palette.text,
            title = {
                Text(
                    text = "Clipboard",
                    color = palette.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "LATEST ON YOUR PC",
                        color = palette.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                    Text(
                        text = latest?.let { clip ->
                            val age = ClipboardShareLogic.clipAge(clip.updatedAtMs, System.currentTimeMillis())
                            clip.preview(220) + if (age.isNotEmpty()) "  ·  $age" else ""
                        } ?: "No clip on your PC yet",
                        color = if (latest == null) palette.muted else palette.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Copies your phone's current clipboard to your PC. Sensitive clips are never sent.",
                        color = palette.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                    if (status.isNotBlank()) {
                        val positive = status.startsWith("Sent") || status.startsWith("Already")
                        Text(
                            text = status,
                            color = if (positive) palette.accent else palette.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
            },
            dismissButton = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = {
                            status = ""
                            refreshLatest()
                        },
                        enabled = !sending,
                    ) {
                        Text(
                            text = "Refresh",
                            color = palette.accent,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                    TextButton(onClick = { open = false }, enabled = !sending) {
                        Text(
                            text = "Close",
                            color = palette.muted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                }
            },
            confirmButton = {
                OutlinedButton(onClick = sendNow, enabled = !sending) {
                    Text(
                        text = if (sending) "Sending…" else "Send now",
                        color = palette.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            },
        )
    }
}
