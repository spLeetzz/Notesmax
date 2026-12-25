package com.omacom.omawrite.ui.device

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard
import kotlinx.coroutines.delay

@Composable
fun ConnectionTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    var resultOk by remember { mutableStateOf(false) }

    LaunchedEffect(result) {
        if (result.isNotBlank()) {
            delay(3500)
            result = ""
        }
    }

    DeviceTileCard(
        icon = "⚡",
        title = "Ping PC",
        subtitle = when {
            sending -> "Pinging your PC…"
            result.isNotBlank() -> result
            else -> "Make your PC chime and show a toast"
        },
        trailing = when {
            sending -> "…"
            result.isNotBlank() && resultOk -> "SENT"
            result.isNotBlank() -> "FAILED"
            else -> "PING"
        },
        active = result.isNotBlank() && resultOk,
        modifier = modifier,
        onClick = {
            if (!sending) {
                sending = true
                result = ""
                hub.sendInBackground("ping") { ok ->
                    Handler(Looper.getMainLooper()).post {
                        sending = false
                        resultOk = ok
                        result = ClipboardShareLogic.pingStatusMessage(ok)
                        Toast.makeText(
                            context,
                            if (ok) "Ping sent" else "Could not reach your PC",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        },
    )
}
