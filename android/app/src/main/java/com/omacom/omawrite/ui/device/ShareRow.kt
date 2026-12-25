package com.omacom.omawrite.ui.device

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard

@Composable
fun ShareRow(hub: DeviceHub, modifier: Modifier = Modifier) {
    DeviceTileCard(
        icon = "↗",
        title = "Send text / URL",
        subtitle = "Share a link or note to your PC",
        modifier = modifier,
    )
}
