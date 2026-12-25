package com.omacom.omawrite.ui.device

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard

@Composable
fun FilesTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    DeviceTileCard(
        icon = "📎",
        title = "Send file",
        subtitle = "Pick a file for your PC",
        modifier = modifier,
    )
}
