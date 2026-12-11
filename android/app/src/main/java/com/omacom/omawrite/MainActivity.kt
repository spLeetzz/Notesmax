package com.omacom.omawrite

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import com.omacom.omawrite.ui.OmawriteApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF101010),
                    surface = Color(0xFF171717),
                    primary = Color(0xFF428BCA),
                    onBackground = Color(0xFFE6E6E6),
                    onSurface = Color(0xFFE6E6E6),
                )
            ) {
                OmawriteApp()
            }
        }
    }
}
