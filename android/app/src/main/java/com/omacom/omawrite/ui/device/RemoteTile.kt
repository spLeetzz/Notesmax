package com.omacom.omawrite.ui.device

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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

@Composable
fun RemoteTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = remember { PrefsStore(context) }
    val client = remember { MediaRemoteClient(prefs) }
    val state by hub.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    val supported = state.capabilities.isEmpty() || "remote" in state.capabilities

    DeviceTileCard(
        icon = "⬚",
        title = "Remote input",
        subtitle = if (supported) "Touchpad & keyboard for your PC" else "Update notesmex on your PC to enable remote input",
        modifier = modifier,
        onClick = if (supported && prefs.isPaired) ({ open = true }) else null,
        active = open,
        trailing = if (open) "OPEN" else "",
    )

    if (open) {
        RemoteDialog(client = client, onDismiss = { open = false })
    }
}

@Composable
private fun RemoteDialog(client: MediaRemoteClient, onDismiss: () -> Unit) {
    val theme = LocalNotesTheme.current
    val tracker = remember { RemoteGestureTracker() }
    val lock = remember { Any() }
    val pending = remember { mutableListOf<RemoteInput>() }
    var status by remember { mutableStateOf("Open Remote on your PC to arm input") }
    var error by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }

    fun enqueue(items: List<RemoteInput>) {
        if (items.isEmpty()) return
        synchronized(lock) { pending.addAll(items) }
    }

    LaunchedEffect(Unit) {
        var notArmedUntil = 0L
        while (isActive) {
            delay(25)
            enqueue(tracker.drain())
            val batch = synchronized(lock) {
                if (pending.isEmpty()) {
                    emptyList()
                } else {
                    val copy = pending.toList()
                    pending.clear()
                    copy
                }
            }
            if (batch.isEmpty()) continue
            val now = SystemClock.uptimeMillis()
            val toSend = if (now < notArmedUntil) batch.filter { !it.continuous } else batch
            for (input in RemoteCoalescer.coalesce(toSend)) {
                when (val r = client.sendRemote(input)) {
                    is FeatureResult.Ok -> {
                        error = ""
                        if (!input.continuous) {
                            status = "Armed — connected"
                            notArmedUntil = 0L
                        }
                    }
                    is FeatureResult.HttpError -> {
                        when (val summary = remoteSummaryForStatus(r.status, r.body)) {
                            RemoteResultSummary.Sent -> {}
                            RemoteResultSummary.Throttled -> {}
                            is RemoteResultSummary.NotArmed -> {
                                status = summary.message
                                notArmedUntil = now + 1000L
                            }
                            is RemoteResultSummary.Failed -> error = summary.message
                        }
                    }
                    is FeatureResult.Offline -> error = r.detail
                }
            }
        }
    }

    Dialog(
        onDismissRequest = {
            tracker.cancel()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(theme.panel)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "⬚ Remote input",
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
                        .clickable(onClick = { tracker.cancel(); onDismiss() })
                        .padding(6.dp),
                )
            }
            Text(
                text = status,
                color = theme.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            if (error.isNotBlank()) {
                Text(
                    text = error,
                    color = theme.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .border(1.dp, theme.border)
                    .background(theme.page)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                val now = SystemClock.uptimeMillis()
                                val changes = event.changes
                                for (c in changes) {
                                    if (c.pressed && !c.previousPressed) {
                                        tracker.down(c.id.hashCode(), c.position.x, c.position.y, now)
                                    }
                                }
                                for (c in changes) {
                                    if (c.pressed && c.previousPressed) {
                                        tracker.move(c.id.hashCode(), c.position.x, c.position.y, now)
                                    }
                                }
                                for (c in changes) {
                                    if (!c.pressed && c.previousPressed) {
                                        enqueue(tracker.up(c.id.hashCode(), c.position.x, c.position.y, now))
                                    }
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Drag to move · tap = left click\ntwo-finger tap = right click\ntwo-finger drag = scroll",
                    color = theme.muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    textAlign = TextAlign.Center,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                for ((label, key) in RemoteKeys.ROW) {
                    OutlinedButton(
                        onClick = { enqueue(listOf(key)) },
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp),
                    ) {
                        Text(
                            text = label,
                            color = theme.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = TextStyle(
                        color = theme.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                    ),
                    placeholder = {
                        Text(
                            text = "Type text for your PC",
                            color = theme.muted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    },
                )
                OutlinedButton(
                    onClick = {
                        val problem = RemoteText.validate(text)
                        if (problem != null) {
                            error = problem
                        } else {
                            val input = RemoteText.toInput(text)
                            if (input != null) {
                                enqueue(listOf(input))
                                text = ""
                                error = ""
                            }
                        }
                    },
                    modifier = Modifier.height(52.dp),
                ) {
                    Text(
                        text = "Type",
                        color = theme.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
