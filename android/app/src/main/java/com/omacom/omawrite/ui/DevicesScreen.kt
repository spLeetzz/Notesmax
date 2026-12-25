package com.omacom.omawrite.ui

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.sync.DeviceHubState
import com.omacom.omawrite.ui.device.ClipboardTile
import com.omacom.omawrite.ui.device.ConnectionTile
import com.omacom.omawrite.ui.device.FilesTile
import com.omacom.omawrite.ui.device.MediaTile
import com.omacom.omawrite.ui.device.NotificationsTile
import com.omacom.omawrite.ui.device.RemoteTile
import com.omacom.omawrite.ui.device.ShareRow

private val DevicePanel: Color @Composable get() = LocalNotesTheme.current.panel
private val DeviceBorder: Color @Composable get() = LocalNotesTheme.current.border
private val DeviceText: Color @Composable get() = LocalNotesTheme.current.text
private val DeviceMuted: Color @Composable get() = LocalNotesTheme.current.muted
private val DeviceAccent: Color @Composable get() = LocalNotesTheme.current.accent
private val DeviceOnlineGreen = Color(0xFF4CAF50)
private val DeviceOfflineAmber = Color(0xFFD99B26)

@Composable
fun DevicesScreen(prefs: PrefsStore, onOpenPairing: () -> Unit = {}) {
    val context = LocalContext.current
    val hub = remember { DeviceHub.get(context) }
    val state by hub.state.collectAsState()
    val paired = prefs.isPaired

    LaunchedEffect(paired) {
        if (paired) hub.start()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PcDeviceCard(state = state, prefs = prefs, onRefresh = { hub.refreshNow() })

        if (!paired) {
            NotPairedCard(onOpenPairing = onOpenPairing)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ClipboardTile(hub = hub, modifier = Modifier.weight(1f))
                FilesTile(hub = hub, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShareRow(hub = hub, modifier = Modifier.weight(1f))
                NotificationsTile(hub = hub, modifier = Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RemoteTile(hub = hub, modifier = Modifier.weight(1f))
                MediaTile(hub = hub, modifier = Modifier.weight(1f))
            }
            ConnectionTile(hub = hub, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun PcDeviceCard(state: DeviceHubState, prefs: PrefsStore, onRefresh: () -> Unit) {
    val name = state.desktopName.ifBlank { prefs.desktopHost.ifBlank { "Your PC" } }
    val status = when {
        !prefs.isPaired -> "Not paired"
        state.connected -> "connected"
        else -> "offline — waiting for your PC"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(DevicePanel.copy(alpha = 0.9f))
            .border(1.dp, DeviceBorder)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (state.connected) "●" else "○",
                color = if (state.connected) DeviceOnlineGreen else DeviceOfflineAmber,
                fontSize = 13.sp,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = name,
                color = DeviceText,
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            state.battery?.let { battery ->
                Text(
                    text = "🔋 ${battery.level}%${if (battery.charging) " ⚡" else ""}",
                    color = DeviceText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = status,
                color = DeviceMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "Refresh",
                color = DeviceAccent,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier
                    .clickable(onClick = onRefresh)
                    .padding(4.dp),
            )
        }
        if (prefs.isPaired && !state.connected && state.lastError.isNotBlank()) {
            Text(
                text = state.lastError,
                color = DeviceMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun NotPairedCard(onOpenPairing: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(DevicePanel.copy(alpha = 0.9f))
            .border(1.dp, DeviceBorder)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "◎ No PC paired yet",
            color = DeviceText,
            fontFamily = FontFamily.Monospace,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Pair your PC to share clipboard, files, notifications and more.",
            color = DeviceMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        OutlinedButton(onClick = onOpenPairing) {
            Text(
                text = "Open pairing",
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
    }
}

/** Shared look for every Device-tab tile; feature tiles build on this. */
@Composable
fun DeviceTileCard(
    icon: String,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    active: Boolean = false,
    trailing: String = "",
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 84.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .background(DevicePanel.copy(alpha = 0.9f))
            .border(1.dp, if (active) DeviceAccent else DeviceBorder)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = icon, fontSize = 20.sp, color = DeviceText)
            if (trailing.isNotBlank()) {
                Spacer(Modifier.weight(1f))
                Text(
                    text = trailing,
                    color = DeviceAccent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            color = DeviceText,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            color = DeviceMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
