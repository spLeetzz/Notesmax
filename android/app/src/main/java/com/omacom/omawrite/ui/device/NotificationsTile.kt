package com.omacom.omawrite.ui.device

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.sync.NotificationMirror
import com.omacom.omawrite.sync.NotificationMirrorState
import com.omacom.omawrite.ui.DeviceTileCard
import com.omacom.omawrite.ui.LocalNotesTheme

/**
 * Notifications tile: inline notification-access ask, live mirroring status,
 * and (once granted) the mirror / previews toggles plus a one-tap blocklist
 * for recently mirrored apps.
 */
@Composable
fun NotificationsTile(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(hasNotificationAccess(context)) }
    var expanded by remember { mutableStateOf(false) }
    var mirrorEnabled by remember { mutableStateOf(NotificationMirror.isEnabled(context)) }
    var previews by remember { mutableStateOf(NotificationMirror.includePreviews(context)) }
    val mirrorState by NotificationMirror.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = hasNotificationAccess(context)
                mirrorEnabled = NotificationMirror.isEnabled(context)
                previews = NotificationMirror.includePreviews(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val openSettings: () -> Unit = {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        runCatching { context.startActivity(intent) }
            .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    val subtitle = when {
        !granted -> "Tap to allow notification access"
        !mirrorEnabled -> "Mirroring paused — tap to resume"
        !mirrorState.listenerConnected -> "On · reopen notesmex to connect"
        mirrorState.activeCount > 0 -> "On · ${mirrorState.activeCount} shared with your PC"
        else -> "On · mirroring to your PC"
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DeviceTileCard(
            icon = "🔔",
            title = "Notifications",
            subtitle = subtitle,
            trailing = when {
                !granted -> "OFF"
                !mirrorEnabled -> "PAUSED"
                else -> "ON"
            },
            active = granted && mirrorEnabled,
            onClick = if (granted) ({ expanded = !expanded }) else openSettings,
        )
        if (granted && expanded) {
            NotificationOptions(
                mirrorEnabled = mirrorEnabled,
                previews = previews,
                state = mirrorState,
                onMirrorChange = { value ->
                    NotificationMirror.setEnabled(context, value)
                    mirrorEnabled = value
                },
                onPreviewsChange = { value ->
                    NotificationMirror.setIncludePreviews(context, value)
                    previews = value
                },
                onBlockApp = { pkg -> NotificationMirror.addBlockedPackage(context, pkg) },
                onOpenSettings = openSettings,
            )
        }
    }
}

@Composable
private fun NotificationOptions(
    mirrorEnabled: Boolean,
    previews: Boolean,
    state: NotificationMirrorState,
    onMirrorChange: (Boolean) -> Unit,
    onPreviewsChange: (Boolean) -> Unit,
    onBlockApp: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val theme = LocalNotesTheme.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(theme.panel.copy(alpha = 0.75f))
            .border(1.dp, theme.border)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OptionToggle(
            label = "Mirror notifications",
            checked = mirrorEnabled,
            onCheckedChange = onMirrorChange,
        )
        OptionToggle(
            label = "Include previews",
            checked = previews && mirrorEnabled,
            enabled = mirrorEnabled,
            onCheckedChange = onPreviewsChange,
        )
        Text(
            text = "Banking, password managers, authenticators and sensitive alerts are never sent.",
            color = theme.muted,
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
        )
        if (state.recentApps.isNotEmpty()) {
            Text(
                text = "Recent apps",
                color = theme.text,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
            state.recentApps.forEach { app ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = app.appName,
                        color = theme.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "Block",
                        color = theme.accent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .clickable { onBlockApp(app.packageName) }
                            .padding(4.dp),
                    )
                }
            }
        }
        Text(
            text = "Notification access settings",
            color = theme.accent,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier
                .clickable(onClick = onOpenSettings)
                .padding(4.dp),
        )
    }
}

@Composable
private fun OptionToggle(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val theme = LocalNotesTheme.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            color = if (enabled) theme.text else theme.muted,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

private fun hasNotificationAccess(context: Context): Boolean =
    runCatching {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }.getOrDefault(false)
