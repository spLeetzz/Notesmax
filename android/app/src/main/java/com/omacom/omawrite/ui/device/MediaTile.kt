package com.omacom.omawrite.ui.device

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.sync.FeatureResult
import com.omacom.omawrite.sync.MediaRemoteClient
import com.omacom.omawrite.ui.DeviceTileCard
import com.omacom.omawrite.ui.LocalNotesTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun MediaTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = remember { PrefsStore(context) }
    val client = remember { MediaRemoteClient(prefs) }
    val state by hub.state.collectAsState()
    var media by remember { mutableStateOf<PcMedia?>(null) }
    var open by remember { mutableStateOf(false) }

    val supported = state.capabilities.isEmpty() || "media" in state.capabilities

    LaunchedEffect(state.connected) {
        if (!state.connected) return@LaunchedEffect
        while (isActive) {
            val r = client.fetchMedia()
            if (r is FeatureResult.Ok) media = r.value
            delay(2500)
        }
    }

    val current = media
    val subtitle = when {
        !supported -> "Update notesmex on your PC to control media"
        current != null && current.label.isNotBlank() -> current.label
        current != null -> if (current.playing) "Playing on your PC" else "Paused on your PC"
        else -> "Control PC playback"
    }

    DeviceTileCard(
        icon = if (current?.playing == true) "⏸" else "▶",
        title = "Media",
        subtitle = subtitle,
        modifier = modifier,
        onClick = if (supported) ({ open = true }) else null,
        active = open,
        trailing = when {
            !supported -> ""
            current?.playing == true -> "PLAYING"
            current != null -> "PAUSED"
            else -> ""
        },
    )

    if (open) {
        MediaDialog(
            client = client,
            initial = media,
            connected = state.connected,
            onMediaChanged = { media = it },
            onDismiss = { open = false },
        )
    }
}

@Composable
private fun MediaDialog(
    client: MediaRemoteClient,
    initial: PcMedia?,
    connected: Boolean,
    onMediaChanged: (PcMedia?) -> Unit,
    onDismiss: () -> Unit,
) {
    val theme = LocalNotesTheme.current
    val scope = rememberCoroutineScope()
    var media by remember { mutableStateOf(initial) }
    var busyAction by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    fun sendAction(action: String) {
        if (busyAction.isNotBlank()) return
        busyAction = action
        error = ""
        scope.launch {
            when (val r = client.mediaCommand(action)) {
                is FeatureResult.Ok -> {
                    val updated = r.value
                    if (updated != null) {
                        media = updated
                        onMediaChanged(updated)
                    } else if (action == "stop") {
                        media = null
                        onMediaChanged(null)
                    } else if (action == "playPause") {
                        val cur = media
                        if (cur != null) {
                            val toggled = cur.copy(playing = !cur.playing)
                            media = toggled
                            onMediaChanged(toggled)
                        }
                    }
                }
                is FeatureResult.HttpError -> error = r.message
                is FeatureResult.Offline -> error = r.detail
            }
            busyAction = ""
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(theme.panel)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "▶ Media",
                    color = theme.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "Close",
                    color = theme.accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable(onClick = onDismiss)
                        .padding(6.dp),
                )
            }
            Text(
                text = "This PC",
                color = theme.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.panel)
                    .border(1.dp, theme.border)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val cur = media
                Text(
                    text = cur?.label?.takeIf { it.isNotBlank() } ?: "Nothing playing",
                    color = if (cur != null) theme.text else theme.muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (cur != null && cur.album.isNotBlank()) {
                    Text(
                        text = cur.album,
                        color = theme.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                if (cur != null) {
                    Text(
                        text = if (cur.playing) "playing" else "paused",
                        color = if (cur.playing) theme.accent else theme.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MediaButton("⏮", "prev", busyAction, Modifier.weight(1f)) { sendAction(it) }
                MediaButton(if (media?.playing == true) "⏸" else "▶", "playPause", busyAction, Modifier.weight(1f)) { sendAction(it) }
                MediaButton("⏭", "next", busyAction, Modifier.weight(1f)) { sendAction(it) }
                MediaButton("⏹", "stop", busyAction, Modifier.weight(1f)) { sendAction(it) }
            }
            if (error.isNotBlank()) {
                Text(
                    text = error,
                    color = theme.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            } else if (!connected) {
                Text(
                    text = "Offline — waiting for your PC",
                    color = theme.muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            } else if (busyAction.isNotBlank()) {
                Text(
                    text = "Sending…",
                    color = theme.muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Controls the active player on your PC (playerctl).",
                color = theme.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun MediaButton(
    label: String,
    action: String,
    busyAction: String,
    modifier: Modifier = Modifier,
    onClick: (String) -> Unit,
) {
    val theme = LocalNotesTheme.current
    OutlinedButton(
        onClick = { onClick(action) },
        enabled = busyAction.isBlank(),
        modifier = modifier.height(52.dp),
    ) {
        Text(
            text = label,
            color = theme.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
