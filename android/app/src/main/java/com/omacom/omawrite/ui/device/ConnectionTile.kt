package com.omacom.omawrite.ui.device

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard

@Composable
fun ConnectionTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var sending by remember { mutableStateOf(false) }

    DeviceTileCard(
        icon = "⚡",
        title = "Ping PC",
        subtitle = if (sending) "Ringing…" else "Make your PC chime and show a toast",
        trailing = "PING",
        modifier = modifier,
        onClick = {
            if (!sending) {
                sending = true
                hub.sendInBackground("ping") { ok ->
                    Handler(Looper.getMainLooper()).post {
                        sending = false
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
