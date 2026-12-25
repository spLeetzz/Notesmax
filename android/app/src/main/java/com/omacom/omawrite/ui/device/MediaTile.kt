package com.omacom.omawrite.ui.device

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard

@Composable
fun MediaTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    DeviceTileCard(
        icon = "▶",
        title = "Media",
        subtitle = "Control PC playback",
        modifier = modifier,
    )
}
