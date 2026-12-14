package com.omacom.omawrite

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.omacom.omawrite.sync.PeriodicSyncWorker
import com.omacom.omawrite.ui.OmawriteApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { PeriodicSyncWorker.enqueue(this) }
        setContent {
            OmawriteApp()
        }
    }
}
