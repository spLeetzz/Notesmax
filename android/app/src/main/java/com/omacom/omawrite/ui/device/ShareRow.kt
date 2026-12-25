package com.omacom.omawrite.ui.device

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omacom.omawrite.sync.DeviceHub
import com.omacom.omawrite.ui.DeviceTileCard
import com.omacom.omawrite.ui.LocalNotesTheme
import org.json.JSONObject

@Composable
fun ShareRow(hub: DeviceHub, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val palette = LocalNotesTheme.current
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val input = ClipboardShareLogic.classifyShare(text)

    DeviceTileCard(
        icon = "↗",
        title = "Send text / URL",
        subtitle = text.trim().let { raw ->
            when {
                raw.isEmpty() -> "Share a link or note to your PC"
                raw.length <= ClipboardShareLogic.MAX_PREVIEW_CHARS -> ClipboardShareLogic.collapse(raw)
                else -> ClipboardShareLogic.collapse(raw).take(ClipboardShareLogic.MAX_PREVIEW_CHARS - 1) + "…"
            }
        },
        trailing = when {
            sending -> "…"
            text.isNotBlank() -> "OPEN"
            else -> "SEND"
        },
        modifier = modifier,
        onClick = {
            status = ""
            open = true
        },
    )

    if (open) {
        val ready = input as? ShareInput.Ready
        AlertDialog(
            onDismissRequest = { if (!sending) open = false },
            containerColor = palette.panel,
            titleContentColor = palette.text,
            textContentColor = palette.text,
            title = {
                Text(
                    text = "Send to PC",
                    color = palette.text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            text = it
                            status = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                text = "Text or URL",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                            )
                        },
                        minLines = 3,
                        maxLines = 6,
                        textStyle = TextStyle(
                            color = palette.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = palette.accent,
                            unfocusedBorderColor = palette.border,
                            focusedTextColor = palette.text,
                            unfocusedTextColor = palette.text,
                            cursorColor = palette.accent,
                            focusedLabelColor = palette.accent,
                            unfocusedLabelColor = palette.muted,
                            focusedContainerColor = palette.input,
                            unfocusedContainerColor = palette.input,
                        ),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                val pasted = runCatching {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = cm?.primaryClip
                                    if (clip != null && clip.itemCount > 0) {
                                        clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                                    } else {
                                        ""
                                    }
                                }.getOrDefault("")
                                if (pasted.isNotBlank()) {
                                    text = pasted.trim()
                                    status = ""
                                }
                            },
                            enabled = !sending,
                        ) {
                            Text(
                                text = "Paste clipboard",
                                color = palette.accent,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (ready != null) {
                            Text(
                                text = if (ready.kind == "url") "URL — opens in your PC browser" else "TEXT — copies on your PC",
                                color = palette.muted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                    }
                    if (input is ShareInput.TooLong) {
                        Text(
                            text = "Too long — keep it under 8 KB",
                            color = palette.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                    if (status.isNotBlank()) {
                        Text(
                            text = status,
                            color = if (status.startsWith("Sent")) palette.accent else palette.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { open = false }, enabled = !sending) {
                    Text(
                        text = "Close",
                        color = palette.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                }
            },
            confirmButton = {
                OutlinedButton(
                    onClick = {
                        val payload = (ClipboardShareLogic.classifyShare(text) as? ShareInput.Ready) ?: return@OutlinedButton
                        if (!sending) {
                            sending = true
                            status = "Sending…"
                            val data = JSONObject().apply {
                                put("kind", payload.kind)
                                put("text", payload.text)
                            }
                            hub.sendInBackground("share.text", data) { ok ->
                                Handler(Looper.getMainLooper()).post {
                                    sending = false
                                    status = ClipboardShareLogic.shareStatusMessage(ok)
                                    if (ok) text = ""
                                }
                            }
                        }
                    },
                    enabled = ready != null && !sending,
                ) {
                    Text(
                        text = if (sending) "Sending…" else "Send",
                        color = palette.text,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            },
        )
    }
}
