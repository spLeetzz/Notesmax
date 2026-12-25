package com.omacom.omawrite.sync

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Android share-sheet target. Shared text/URLs go to the PC as `share.text`;
 * shared files (images etc.) stream to the PC with the same uploader the
 * Files tile uses.
 */
class ShareReceiver : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent
        if (incoming == null || incoming.action != Intent.ACTION_SEND) {
            finish()
            return
        }
        val type = incoming.type.orEmpty()
        val stream = streamFrom(incoming)
        if (stream != null && !type.startsWith("text/")) {
            FileTransferManager.uploadFromUri(applicationContext, stream)
            Toast.makeText(applicationContext, "Sending file to your PC…", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val raw = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val payload = ShareTextCodec.payload(raw)
        if (payload == null) {
            Toast.makeText(applicationContext, "Nothing to share", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val app = applicationContext
        DeviceHub.ensureRunning(app)
        val hub = DeviceHub.get(app)
        val data = ShareTextCodec.toJson(payload)
        lifecycleScope.launch {
            val ok = runCatching { hub.send("share.text", data) }.getOrDefault(false)
            val message = when {
                !ok -> "Couldn't reach your PC"
                payload.kind == "url" -> "Link sent to your PC"
                else -> "Text sent to your PC"
            }
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun streamFrom(intent: Intent): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
    }
}
