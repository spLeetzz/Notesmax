package com.omacom.omawrite.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.sync.FileCodec
import com.omacom.omawrite.sync.FileTransferManager
import com.omacom.omawrite.sync.TransferItem
import com.omacom.omawrite.ui.DeviceTileCard
import com.omacom.omawrite.ui.LocalNotesTheme

/**
 * Files tile: pick a file for the PC (upload with live progress) and show
 * files offered by the PC, which download to Downloads/notesmex automatically.
 */
@Composable
fun FilesTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val items by FileTransferManager.items.collectAsState()
    val theme = LocalNotesTheme.current

    LaunchedEffect(Unit) {
        FileTransferManager.ensureHubListener(context)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) FileTransferManager.uploadFromUri(context, uri)
    }

    val running = items.firstOrNull { it.isRunning }
    val latest = items.firstOrNull()
    val subtitle = when {
        running != null -> progressLine(running)
        latest != null -> latest.message.ifBlank { latest.name }
        else -> "Tap to pick a file for your PC"
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DeviceTileCard(
            icon = "📎",
            title = "Send file",
            subtitle = subtitle,
            trailing = if (running != null) "…" else "",
            active = running != null,
            onClick = { picker.launch(arrayOf("*/*")) },
        )
        if (items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(theme.panel.copy(alpha = 0.75f))
                    .border(1.dp, theme.border)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items.take(4).forEach { item -> TransferRow(item) }
            }
        }
    }
}

@Composable
private fun TransferRow(item: TransferItem) {
    val theme = LocalNotesTheme.current
    val arrow = if (item.direction == TransferItem.DIRECTION_UPLOAD) "↑" else "↓"
    val status = when {
        item.isRunning -> progressLine(item)
        item.isFailed -> item.message
        else -> item.message
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = "$arrow ${item.name}",
            color = theme.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        if (item.isRunning) {
            val fraction = if (item.total > 0L) {
                (item.bytes.toFloat() / item.total.toFloat()).coerceIn(0f, 1f)
            } else {
                0.35f
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(theme.border),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceIn(0.01f, 1f))
                        .height(3.dp)
                        .background(theme.accent),
                )
            }
        }
        if (status.isNotBlank()) {
            Text(
                text = status,
                color = if (item.isFailed) Color(0xFFD99B26) else theme.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun progressLine(item: TransferItem): String {
    val verb = if (item.direction == TransferItem.DIRECTION_UPLOAD) "Sending" else "Receiving"
    if (item.total > 0L) {
        val percent = FileCodec.progressPercent(item.bytes, item.total)
        return "$verb ${item.name} · $percent% of ${FileCodec.formatBytes(item.total)}"
    }
    return "$verb ${item.name}…"
}
