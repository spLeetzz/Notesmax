package com.omacom.omawrite.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import com.omacom.omawrite.R

data class NotesThemePreset(
    val id: String,
    val name: String,
    val category: String, // "dark", "light", "auto"
    val dark: Boolean,
    val page: Color,
    val panel: Color,
    val input: Color,
    val border: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val defaultWallpaper: Boolean = false,
)

val NotesThemePresets: List<NotesThemePreset> = listOf(
    NotesThemePreset(
        id = "swirl-buck",
        name = "Swirl Buck",
        category = "dark",
        dark = true,
        page = Color(0xFF141216),
        panel = Color(0xFF1F1B22),
        input = Color(0xFF17141A),
        border = Color(0xFF322C36),
        text = Color(0xFFE6E2E4),
        muted = Color(0xFF938D96),
        accent = Color(0xFF5D85BA),
        defaultWallpaper = true,
    ),
    NotesThemePreset(
        id = "tokyo-night",
        name = "Tokyo Night",
        category = "dark",
        dark = true,
        page = Color(0xFF1A1B26),
        panel = Color(0xFF24283B),
        input = Color(0xFF1F2335),
        border = Color(0xFF3B4261),
        text = Color(0xFFC0CAF5),
        muted = Color(0xFF787C99),
        accent = Color(0xFF7AA2F7),
        defaultWallpaper = true,
    ),
    NotesThemePreset(
        id = "ristretto",
        name = "Ristretto",
        category = "dark",
        dark = true,
        page = Color(0xFF2C2525),
        panel = Color(0xFF383030),
        input = Color(0xFF262020),
        border = Color(0xFF4F4445),
        text = Color(0xFFE6D9DB),
        muted = Color(0xFF948A8B),
        accent = Color(0xFFF38D70),
    ),
    NotesThemePreset(
        id = "matte-black",
        name = "Matte Black",
        category = "dark",
        dark = true,
        page = Color(0xFF121212),
        panel = Color(0xFF1C1C1C),
        input = Color(0xFF161616),
        border = Color(0xFF303030),
        text = Color(0xFFD4D4D4),
        muted = Color(0xFF8A8A8D),
        accent = Color(0xFFE68E0D),
    ),
    NotesThemePreset(
        id = "catppuccin",
        name = "Catppuccin Mocha",
        category = "dark",
        dark = true,
        page = Color(0xFF1E1E2E),
        panel = Color(0xFF29293E),
        input = Color(0xFF181825),
        border = Color(0xFF45475A),
        text = Color(0xFFCDD6F4),
        muted = Color(0xFF9399B2),
        accent = Color(0xFF89B4FA),
    ),
    NotesThemePreset(
        id = "everforest",
        name = "Everforest",
        category = "dark",
        dark = true,
        page = Color(0xFF2D353B),
        panel = Color(0xFF374145),
        input = Color(0xFF272E33),
        border = Color(0xFF4F585E),
        text = Color(0xFFD3C6AA),
        muted = Color(0xFF9DA9A0),
        accent = Color(0xFFA7C080),
    ),
    NotesThemePreset(
        id = "gruvbox",
        name = "Gruvbox Dark",
        category = "dark",
        dark = true,
        page = Color(0xFF282828),
        panel = Color(0xFF343230),
        input = Color(0xFF1D2021),
        border = Color(0xFF504945),
        text = Color(0xFFD4BE98),
        muted = Color(0xFFA89984),
        accent = Color(0xFF7DAEA3),
    ),
    NotesThemePreset(
        id = "nord",
        name = "Nord",
        category = "dark",
        dark = true,
        page = Color(0xFF2E3440),
        panel = Color(0xFF3B4252),
        input = Color(0xFF272C36),
        border = Color(0xFF4C566A),
        text = Color(0xFFD8DEE9),
        muted = Color(0xFF9AA7BC),
        accent = Color(0xFF81A1C1),
    ),
    NotesThemePreset(
        id = "kanagawa",
        name = "Kanagawa",
        category = "dark",
        dark = true,
        page = Color(0xFF1F1F28),
        panel = Color(0xFF2A2A37),
        input = Color(0xFF16161D),
        border = Color(0xFF414155),
        text = Color(0xFFDCD7BA),
        muted = Color(0xFF938AA9),
        accent = Color(0xFF7E9CD8),
    ),
    NotesThemePreset(
        id = "obsidian",
        name = "Obsidian Minimal",
        category = "dark",
        dark = true,
        page = Color(0xFF16161A),
        panel = Color(0xFF212128),
        input = Color(0xFF121216),
        border = Color(0xFF343440),
        text = Color(0xFFDCDDDE),
        muted = Color(0xFF8E9099),
        accent = Color(0xFFA78BFA),
    ),
    NotesThemePreset(
        id = "flexoki-light",
        name = "Flexoki Paper",
        category = "light",
        dark = false,
        page = Color(0xFFFFFCF0),
        panel = Color(0xFFF2F0E5),
        input = Color(0xFFFFFDF5),
        border = Color(0xFFDAD8CE),
        text = Color(0xFF100F0F),
        muted = Color(0xFF6F6E69),
        accent = Color(0xFF205EA6),
    ),
    NotesThemePreset(
        id = "rose-pine-dawn",
        name = "Rosé Pine Dawn",
        category = "light",
        dark = false,
        page = Color(0xFFFAF4ED),
        panel = Color(0xFFF2E9E1),
        input = Color(0xFFFFFAF3),
        border = Color(0xFFDFDAD9),
        text = Color(0xFF575279),
        muted = Color(0xFF797593),
        accent = Color(0xFF56949F),
    ),
    NotesThemePreset(
        id = "catppuccin-latte",
        name = "Catppuccin Latte",
        category = "light",
        dark = false,
        page = Color(0xFFEFF1F5),
        panel = Color(0xFFE4E7EE),
        input = Color(0xFFF6F8FB),
        border = Color(0xFFCCD0DA),
        text = Color(0xFF4C4F69),
        muted = Color(0xFF6C6F85),
        accent = Color(0xFF1E66F5),
    ),
    NotesThemePreset(
        id = "ia-writer-light",
        name = "iA Writer Light",
        category = "light",
        dark = false,
        page = Color(0xFFF7F7F7),
        panel = Color(0xFFECECEC),
        input = Color(0xFFFFFFFF),
        border = Color(0xFFD6D6D6),
        text = Color(0xFF1A1A1A),
        muted = Color(0xFF6E7175),
        accent = Color(0xFF0088EE),
    ),
    NotesThemePreset(
        id = "sepia-paper",
        name = "Sepia Paper",
        category = "light",
        dark = false,
        page = Color(0xFFF4ECD8),
        panel = Color(0xFFEAE0C6),
        input = Color(0xFFF8F2E2),
        border = Color(0xFFD8CCB0),
        text = Color(0xFF3B3228),
        muted = Color(0xFF7B6F5F),
        accent = Color(0xFF268BD2),
    ),
    NotesThemePreset(
        id = "system",
        name = "System Auto",
        category = "auto",
        dark = true,
        page = Color(0xFF101010),
        panel = Color(0xFF181818),
        input = Color(0xFF121212),
        border = Color(0xFF2B2B2B),
        text = Color(0xFFEEEEEE),
        muted = Color(0xFF8E9095),
        accent = Color(0xFF5584AA),
    ),
)

@Composable
fun resolveNotesTheme(themeId: String): NotesThemePreset {
    val systemDark = isSystemInDarkTheme()
    if (themeId == "system") {
        return if (systemDark) {
            NotesThemePresets.first { it.id == "system" }
        } else {
            NotesThemePreset(
                id = "system",
                name = "System Auto",
                category = "auto",
                dark = false,
                page = Color(0xFFFFFFFF),
                panel = Color(0xFFF2F2F2),
                input = Color(0xFFFAFAFA),
                border = Color(0xFFD8D8D8),
                text = Color(0xFF222324),
                muted = Color(0xFF6E7175),
                accent = Color(0xFF2077B2),
            )
        }
    }
    return NotesThemePresets.firstOrNull { it.id == themeId } ?: NotesThemePresets.first()
}

val LocalNotesTheme = staticCompositionLocalOf { NotesThemePresets.first() }

@Composable
fun NotesmaxBackdropBox(
    theme: NotesThemePreset,
    wallpaperEnabled: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(theme.page)
    ) {
        if (wallpaperEnabled) {
            Image(
                painter = painterResource(id = R.drawable.bg_swirl_buck),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.Center,
                alpha = if (theme.dark) 0.25f else 0.14f,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                theme.page.copy(alpha = 0.24f),
                                theme.page.copy(alpha = 0.42f),
                                theme.page.copy(alpha = 0.62f),
                            )
                        )
                    )
            )
        }
        content()
    }
}
