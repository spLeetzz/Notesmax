package com.omacom.omawrite.sync

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity

/**
 * Android share-sheet target declared in AndroidManifest for `text/plain`
 * and `image/*` shares. The share builder wires it to `DeviceHub.send`.
 */
class ShareReceiver : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val type = intent?.type.orEmpty()
        if (type.startsWith("image/")) {
            Toast.makeText(this, "notesmex file sharing is not wired yet", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "notesmex text sharing is not wired yet", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
