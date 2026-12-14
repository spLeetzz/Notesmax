package com.omacom.omawrite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.omacom.omawrite.data.AiClient
import com.omacom.omawrite.data.ConflictHelper
import com.omacom.omawrite.data.NotePage
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.SyncEngine
import com.omacom.omawrite.data.TypedVaultEntry
import com.omacom.omawrite.sync.BackgroundSyncService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgPage: Color @Composable get() = LocalNotesTheme.current.page
private val BgPanel: Color @Composable get() = LocalNotesTheme.current.panel
private val BgInput: Color @Composable get() = LocalNotesTheme.current.input
private val BorderSubtle: Color @Composable get() = LocalNotesTheme.current.border
private val TextMain: Color @Composable get() = LocalNotesTheme.current.text
private val TextMuted: Color @Composable get() = LocalNotesTheme.current.muted
private val Accent: Color @Composable get() = LocalNotesTheme.current.accent
private val Amber = Color(0xFFD99B26)
private val Danger = Color(0xFFE57373)

private enum class MainTab(val label: String) {
    NOTES("Notes"),
    VAULT("Vault"),
    SYNC("Sync & AI"),
}

@Composable
fun OmawriteApp() {
    val context = LocalContext.current
    val db = remember { OmawriteDb.get(context) }
    val prefs = remember { PrefsStore(context) }
    val syncEngine = remember { SyncEngine(db, prefs) }
    val aiClient = remember { AiClient(prefs) }
    val scope = rememberCoroutineScope()

    var activeTab by remember { mutableStateOf(MainTab.NOTES) }
    var scanningQr by remember { mutableStateOf(false) }

    var collections by remember { mutableStateOf(db.listCollections()) }
    var pages by remember { mutableStateOf(db.listPages()) }
    var selectedCollection by remember { mutableStateOf<String?>(null) }
    var activePagePath by remember { mutableStateOf<String?>(null) }
    var resolvingConflictPath by remember { mutableStateOf<String?>(null) }
    var syncStatusText by remember { mutableStateOf(if (prefs.isPaired) "Paired with ${prefs.desktopHost}" else "Offline mode") }
    var syncing by remember { mutableStateOf(false) }
    var vaultTick by remember { mutableIntStateOf(0) }
    var themeId by remember { mutableStateOf(prefs.themeId) }
    var themeWallpaper by remember { mutableStateOf(prefs.themeWallpaper) }
    var showThemeDialog by remember { mutableStateOf(false) }
    val activeTheme = resolveNotesTheme(themeId)

    fun selectTheme(id: String) {
        val preset = NotesThemePresets.firstOrNull { it.id == id } ?: NotesThemePresets.first()
        themeId = preset.id
        themeWallpaper = preset.defaultWallpaper
        prefs.themeId = preset.id
        prefs.themeWallpaper = preset.defaultWallpaper
    }

    fun toggleWallpaper(enabled: Boolean) {
        themeWallpaper = enabled
        prefs.themeWallpaper = enabled
    }

    fun reloadNotes() {
        collections = db.listCollections()
        pages = db.listPages()
    }

    fun triggerSync(silent: Boolean = false) {
        if (!prefs.isPaired || syncing) return
        scope.launch {
            syncing = true
            val report = syncEngine.syncAll()
            syncStatusText = report.message
            reloadNotes()
            syncing = false
            if (!silent && !report.ok) {
                Toast.makeText(context, report.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        reloadNotes()
        if (prefs.isPaired) {
            BackgroundSyncService.ensureRunning(context)
            BackgroundSyncService.pushClipboardNow(context)
            triggerSync(silent = true)
        }
    }

    val colorScheme = if (activeTheme.dark) {
        darkColorScheme(
            background = activeTheme.page,
            surface = activeTheme.panel,
            primary = activeTheme.accent,
            onPrimary = Color.White,
            onBackground = activeTheme.text,
            onSurface = activeTheme.text,
            outline = activeTheme.border,
        )
    } else {
        lightColorScheme(
            background = activeTheme.page,
            surface = activeTheme.panel,
            primary = activeTheme.accent,
            onPrimary = Color.White,
            onBackground = activeTheme.text,
            onSurface = activeTheme.text,
            outline = activeTheme.border,
        )
    }

    MaterialTheme(colorScheme = colorScheme) {
        CompositionLocalProvider(LocalNotesTheme provides activeTheme) {
            NotesmaxBackdropBox(theme = activeTheme, wallpaperEnabled = themeWallpaper) {
            if (scanningQr) {
                QrScannerScreen(
                    onScanned = { payload ->
                        scanningQr = false
                        scope.launch {
                            syncStatusText = "Pairing..."
                            val res = syncEngine.pairWithQrPayload(payload)
                            res.onSuccess { msg ->
                                syncStatusText = msg
                                BackgroundSyncService.ensureRunning(context)
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                triggerSync(silent = true)
                            }.onFailure { err ->
                                syncStatusText = err.message ?: "Pairing failed"
                                Toast.makeText(context, syncStatusText, Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onCancel = { scanningQr = false }
                )
            } else {
                // Conflict resolution modal/screen
                val conflictPage = resolvingConflictPath?.let { db.getPage(it) }?.takeIf { it.hasConflict }
                val openPage = if (conflictPage == null) activePagePath?.let { db.getPage(it) } else null
                if (conflictPage != null) {
                    ConflictResolverScreen(
                        page = conflictPage,
                        onKeepPhone = {
                            scope.launch {
                                val rep = syncEngine.resolveConflict(conflictPage.path, conflictPage.content)
                                syncStatusText = rep.message
                                resolvingConflictPath = null
                                reloadNotes()
                            }
                        },
                        onKeepDesktop = {
                            scope.launch {
                                val rep = syncEngine.resolveConflict(
                                    conflictPage.path,
                                    conflictPage.conflictRemoteContent ?: conflictPage.content
                                )
                                syncStatusText = rep.message
                                resolvingConflictPath = null
                                reloadNotes()
                            }
                        },
                        onEditMerged = { mergedText ->
                            db.upsertPage(
                                conflictPage.copy(
                                    content = mergedText,
                                    title = OmawriteDb.extractTitle(conflictPage.name, mergedText),
                                    updatedAtMs = System.currentTimeMillis(),
                                    dirty = true,
                                )
                            )
                            resolvingConflictPath = null
                            activePagePath = conflictPage.path
                            reloadNotes()
                        },
                        onBack = { resolvingConflictPath = null }
                    )
                } else if (openPage != null) {
                    PageEditorScreen(
                        page = openPage,
                        aiClient = aiClient,
                        aiEnabled = prefs.isAiConfigured,
                        aiConfigured = prefs.isAiConfigurable,
                        onToggleAi = {
                            val wasEnabled = prefs.aiEnabled
                            val nowEnabled = !wasEnabled
                            prefs.aiEnabled = nowEnabled
                            if (!wasEnabled && nowEnabled) {
                                aiClient.clearLatencyLatch()
                                aiClient.clearNegativeCache()
                            }
                        },
                        onSave = { newContent ->
                            // Single-row SQLite persist only: onSave runs
                            // synchronously on every text change and on
                            // flush (pause/dispose/back/resolve). The list
                            // reload and sync push stay debounced on
                            // onBack/onResolveAndSync, so per-keystroke cost
                            // is one saveLocalEdit upsert (no list scan).
                            db.saveLocalEdit(openPage.collection, openPage.name, newContent)
                        },
                        onResolveAndSync = { resolvedContent ->
                            scope.launch {
                                val rep = syncEngine.resolveConflict(openPage.path, resolvedContent)
                                syncStatusText = rep.message
                                reloadNotes()
                                Toast.makeText(context, rep.message, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDelete = {
                            db.markPageDeleted(openPage.path)
                            activePagePath = null
                            reloadNotes()
                            triggerSync(silent = true)
                        },
                        onBack = {
                            activePagePath = null
                            reloadNotes()
                            triggerSync(silent = true)
                        }
                    )
                } else {
                    Scaffold(
                        containerColor = Color.Transparent,
                        bottomBar = {
                            NavigationBar(containerColor = BgPanel.copy(alpha = 0.92f)) {
                                MainTab.entries.forEach { tab ->
                                    NavigationBarItem(
                                        selected = activeTab == tab,
                                        onClick = {
                                            activeTab = tab
                                            if (tab == MainTab.VAULT) vaultTick++
                                            if (tab == MainTab.NOTES) reloadNotes()
                                        },
                                        icon = {
                                            Text(
                                                text = when (tab) {
                                                    MainTab.NOTES -> "▤"
                                                    MainTab.VAULT -> "⏱"
                                                    MainTab.SYNC -> "⇄"
                                                },
                                                fontSize = 18.sp,
                                                color = if (activeTab == tab) Accent else TextMuted,
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = tab.label,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                                color = if (activeTab == tab) TextMain else TextMuted,
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                        ) {
                            when (activeTab) {
                                MainTab.NOTES -> NotesListScreen(
                                    collections = collections,
                                    pages = pages,
                                    selectedCollection = selectedCollection,
                                    syncStatus = syncStatusText,
                                    syncing = syncing,
                                    isPaired = prefs.isPaired,
                                    onSelectCollection = { selectedCollection = it },
                                    onCreateCollection = { name ->
                                        db.ensureCollection(name)
                                        selectedCollection = OmawriteDb.sanitizeSegment(name)
                                        reloadNotes()
                                        triggerSync(silent = true)
                                    },
                                    onCreatePage = { col, title ->
                                        val created = db.saveLocalEdit(col, title, "# $title\n\n")
                                        reloadNotes()
                                        activePagePath = created.path
                                    },
                                    onOpenPage = { p ->
                                        if (p.hasConflict) resolvingConflictPath = p.path
                                        else activePagePath = p.path
                                    },
                                    onSyncNow = { triggerSync(silent = false) },
                                    onOpenThemes = { showThemeDialog = true },
                                )

                                MainTab.VAULT -> TypedVaultScreen(
                                    db = db,
                                    collections = collections,
                                    refreshTick = vaultTick,
                                    onSavedToPage = {
                                        reloadNotes()
                                        triggerSync(silent = true)
                                    }
                                )

                                MainTab.SYNC -> SyncAndSettingsScreen(
                                    prefs = prefs,
                                    aiClient = aiClient,
                                    syncStatus = syncStatusText,
                                    syncing = syncing,
                                    currentThemeId = themeId,
                                    wallpaperEnabled = themeWallpaper,
                                    onSelectTheme = { selectTheme(it) },
                                    onToggleWallpaper = { toggleWallpaper(it) },
                                    onScanQr = { scanningQr = true },
                                    onManualPair = { url, code ->
                                        scope.launch {
                                            syncStatusText = "Pairing..."
                                            val res = syncEngine.pairManually(url, code)
                                            res.onSuccess { msg ->
                                                syncStatusText = msg
                                                BackgroundSyncService.ensureRunning(context)
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                triggerSync(silent = true)
                                            }.onFailure { err ->
                                                syncStatusText = err.message ?: "Pairing failed"
                                                Toast.makeText(context, syncStatusText, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    },
                                    onSyncNow = { triggerSync(silent = false) },
                                    onUnpair = {
                                        prefs.clearPairing()
                                        syncStatusText = "Unpaired"
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (showThemeDialog) {
                ThemePickerDialog(
                    currentThemeId = themeId,
                    wallpaperEnabled = themeWallpaper,
                    onSelectTheme = { selectTheme(it) },
                    onToggleWallpaper = { toggleWallpaper(it) },
                    onDismiss = { showThemeDialog = false },
                )
            }
        }
    }
    }
}

@Composable
private fun NotesListScreen(
    collections: List<String>,
    pages: List<NotePage>,
    selectedCollection: String?,
    syncStatus: String,
    syncing: Boolean,
    isPaired: Boolean,
    onSelectCollection: (String?) -> Unit,
    onCreateCollection: (String) -> Unit,
    onCreatePage: (String, String) -> Unit,
    onOpenPage: (NotePage) -> Unit,
    onSyncNow: () -> Unit,
    onOpenThemes: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var showNewColDialog by remember { mutableStateOf(false) }
    var showNewPageDialog by remember { mutableStateOf(false) }

    val visiblePages = remember(pages, selectedCollection, searchQuery) {
        pages.filter { p ->
            (selectedCollection == null || p.collection == selectedCollection) &&
                (searchQuery.isBlank() ||
                    p.title.contains(searchQuery, ignoreCase = true) ||
                    p.content.contains(searchQuery, ignoreCase = true))
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel.copy(alpha = 0.88f))
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Notesmax",
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (syncing) "Syncing..." else syncStatus,
                    color = TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = onOpenThemes) {
                Text("◐", fontSize = 16.sp, color = Accent)
            }
            if (isPaired) {
                OutlinedButton(onClick = onSyncNow, enabled = !syncing) {
                    Text("Sync", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Accent)
                }
                Spacer(Modifier.width(8.dp))
            }
            Button(
                onClick = { showNewPageDialog = true },
                colors = ButtonDefaults.buttonColors(containerColor = Accent)
            ) {
                Text("+ Page", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = BorderSubtle)

        // Collection strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MonoChip("All", selected = selectedCollection == null) { onSelectCollection(null) }
            collections.forEach { col ->
                MonoChip(col, selected = selectedCollection == col) { onSelectCollection(col) }
            }
            MonoChip("+ Collection", selected = false, borderColor = Accent) { showNewColDialog = true }
        }

        // Search box
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search pages...", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextMuted) },
            singleLine = true,
            textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 13.sp),
            colors = monoFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 8.dp)
        )

        // Page list
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(visiblePages, key = { it.path }) { page ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (page.hasConflict) Amber.copy(alpha = 0.16f) else BgPanel.copy(alpha = 0.86f))
                        .border(1.dp, if (page.hasConflict) Amber else BorderSubtle)
                        .clickable { onOpenPage(page) }
                        .padding(14.dp)
                ) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = page.title,
                                color = TextMain,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (page.hasConflict) {
                                Text(
                                    text = "CONFLICT",
                                    color = Amber,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            } else if (page.dirty) {
                                Text(
                                    text = "● offline",
                                    color = Accent,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        val preview = page.content.lineSequence()
                            .dropWhile { it.trim().startsWith("#") || it.isBlank() }
                            .firstOrNull().orEmpty()
                        if (preview.isNotBlank()) {
                            Text(
                                text = preview,
                                color = TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                        Text(
                            text = "${page.collection}  ·  ${formatRelativeTime(page.updatedAtMs)}",
                            color = TextMuted.copy(alpha = 0.75f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (showNewColDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewColDialog = false },
            containerColor = BgPanel,
            title = { Text("New Collection", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = { Text("Ideas, Journal, Work...", color = TextMuted, fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace),
                    colors = monoFieldColors()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.isNotBlank()) onCreateCollection(name.trim())
                    showNewColDialog = false
                }) { Text("Create", color = Accent, fontFamily = FontFamily.Monospace) }
            },
            dismissButton = {
                TextButton(onClick = { showNewColDialog = false }) {
                    Text("Cancel", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

    if (showNewPageDialog) {
        var title by remember { mutableStateOf("") }
        var targetCol by remember { mutableStateOf(selectedCollection ?: collections.firstOrNull() ?: "Inbox") }
        AlertDialog(
            onDismissRequest = { showNewPageDialog = false },
            containerColor = BgPanel,
            title = { Text("New Page", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        collections.forEach { c ->
                            MonoChip(c, selected = targetCol == c) { targetCol = c }
                        }
                    }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        placeholder = { Text("Page title...", color = TextMuted, fontFamily = FontFamily.Monospace) },
                        singleLine = true,
                        textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace),
                        colors = monoFieldColors()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (title.isNotBlank()) onCreatePage(targetCol, title.trim())
                    showNewPageDialog = false
                }) { Text("Create", color = Accent, fontFamily = FontFamily.Monospace) }
            },
            dismissButton = {
                TextButton(onClick = { showNewPageDialog = false }) {
                    Text("Cancel", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }
}

/** Active IME composition range, or null when there is none / it is empty (collapsed). */
private fun activeCompositionOf(range: TextRange?): TextRange? =
    range?.takeIf { it.start != it.end }

/**
 * True when [Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES] lists a
 * component whose class name is OmawriteAccessibilityService. The
 * setting is a colon-separated list of flattened component strings
 * (package/class, class possibly shortened), so matching on the class
 * name covers both full and shortened forms.
 */
private fun isOmawriteAccessibilityServiceEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ) ?: return false
    return enabled.split(':').any { it.contains("OmawriteAccessibilityService") }
}

@Composable
private fun PageEditorScreen(
    page: NotePage,
    aiClient: AiClient,
    aiEnabled: Boolean,
    aiConfigured: Boolean,
    onToggleAi: () -> Unit,
    onSave: (String) -> Unit,
    onResolveAndSync: (String) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
) {
    var content by remember(page.path) {
        mutableStateOf(
            TextFieldValue(
                text = page.content,
                selection = TextRange(page.content.length),
            )
        )
    }
    var lastSavedText by remember(page.path) { mutableStateOf(page.content) }
    var suggestion by remember(page.path) { mutableStateOf("") }
    var lastBeforeAiAccept by remember(page.path) { mutableStateOf<String?>(null) }
    var lastAcceptedAfterText by remember(page.path) { mutableStateOf<String?>(null) }
    var loadingAi by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var aiJob by remember { mutableStateOf<Job?>(null) }
    // Near on/off switch state, mirrored to prefs via onToggleAi.
    var aiOn by remember(page.path) { mutableStateOf(aiEnabled) }
    LaunchedEffect(aiEnabled) { aiOn = aiEnabled }

    // AI generation token: bumped on every schedule/invalidate. A result
    // or partial is applied only while its generation is still current
    // AND the full guard snapshot (text + selection start AND end +
    // active composition) still matches the editor.
    var aiGeneration by remember(page.path) { mutableIntStateOf(0) }
    // Provenance of the displayed *final* suggestion (partials never set
    // this, so Accept stays disabled until a final result arrives).
    var suggestionGeneration by remember(page.path) { mutableIntStateOf(-1) }
    var suggestionIsFinal by remember(page.path) { mutableStateOf(false) }
    var suggestionForText by remember(page.path) { mutableStateOf<String?>(null) }
    var suggestionForSelStart by remember(page.path) { mutableIntStateOf(-1) }
    var suggestionForSelEnd by remember(page.path) { mutableIntStateOf(-1) }
    var suggestionForComposition by remember(page.path) { mutableStateOf<TextRange?>(null) }
    var aiStatusHint by remember(page.path) { mutableStateOf<String?>(null) }

    fun clearSuggestionProvenance() {
        suggestionGeneration = -1
        suggestionIsFinal = false
        suggestionForText = null
        suggestionForSelStart = -1
        suggestionForSelEnd = -1
        suggestionForComposition = null
    }

    fun invalidateAi() {
        aiGeneration += 1
        aiJob?.cancel()
        aiJob = null
        loadingAi = false
        suggestion = ""
        clearSuggestionProvenance()
    }

    // Latest-value holders so lifecycle/back callbacks registered once
    // still flush the current text. onSave is a single-row SQLite
    // upsert (see caller); sync push remains debounced on onBack.
    val currentContent by rememberUpdatedState(content)
    val currentLastSavedText by rememberUpdatedState(lastSavedText)
    val currentOnSave by rememberUpdatedState(onSave)

    fun flushSave(text: String = currentContent.text) {
        if (text != currentLastSavedText) {
            currentOnSave(text)
            lastSavedText = text
        }
    }

    // System back: force-save, then pop to the list (which reloads+syncs).
    BackHandler {
        flushSave(content.text)
        onBack()
    }

    // Flush on pause (home/switch away) and on dispose, so a typing burst
    // is never held only in memory waiting for the 600ms debounce.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) flushSave()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            flushSave()
        }
    }

    // Debounced save as a safety net for programmatic text changes
    // (accept/undo already flush synchronously; typing persists per
    // keystroke in onValueChange). 600ms after the text stops changing.
    LaunchedEffect(content.text) {
        val textAtDelay = content.text
        delay(600)
        flushSave(textAtDelay)
    }

    fun scheduleAi(snapshot: TextFieldValue, manual: Boolean = false) {
        // Bump first so any in-flight partial/result from the previous
        // request is stale before its cancellation takes effect.
        aiGeneration += 1
        val generation = aiGeneration
        aiJob?.cancel()
        suggestion = ""
        clearSuggestionProvenance()
        aiStatusHint = null
        val requestText = snapshot.text
        val selStart = snapshot.selection.start.coerceIn(0, requestText.length)
        val selEnd = snapshot.selection.end.coerceIn(0, requestText.length)
        if (!aiOn || selStart != selEnd || requestText.count { !it.isWhitespace() } < 3) {
            loadingAi = false
            return
        }
        val requestSelStart = selStart
        val requestSelEnd = selEnd
        val requestComposition = activeCompositionOf(snapshot.composition)
        val prefix = requestText.substring(0, selStart)
        val suffix = requestText.substring(selEnd)

        fun snapshotMatchesCurrent(): Boolean =
            content.text == requestText &&
                content.selection.start == requestSelStart &&
                content.selection.end == requestSelEnd &&
                activeCompositionOf(content.composition) == requestComposition

        val job = scope.launch {
            delay(360L)
            if (generation != aiGeneration) return@launch
            loadingAi = true
            val s = aiClient.suggest(prefix, suffix, manual = manual, onPartial = { partial ->
                // Live streamed preview only: same generation + full
                // snapshot guard, and never marked final/acceptable.
                if (partial.isNotBlank() && generation == aiGeneration && snapshotMatchesCurrent()) {
                    suggestion = partial
                    suggestionIsFinal = false
                    aiStatusHint = null
                }
            })
            if (generation == aiGeneration && snapshotMatchesCurrent()) {
                // Final text wins, including "" which retracts any partial.
                suggestion = s
                if (s.isNotBlank()) {
                    suggestionIsFinal = true
                    suggestionGeneration = generation
                    suggestionForText = requestText
                    suggestionForSelStart = requestSelStart
                    suggestionForSelEnd = requestSelEnd
                    suggestionForComposition = requestComposition
                    aiStatusHint = null
                } else {
                    clearSuggestionProvenance()
                    aiStatusHint = null
                }
            }
        }
        // Cancelled jobs never reach the body's loadingAi=false line;
        // the completion handler resets it, but only for the still-
        // current generation so a superseded job cannot clear the
        // loading state of its replacement (cancellers that bump the
        // generation set loadingAi=false themselves).
        job.invokeOnCompletion {
            if (generation == aiGeneration) loadingAi = false
        }
        aiJob = job
    }

    fun acceptSuggestion() {
        val currentSuggestion = suggestion
        // Accept is only valid on the FINAL result of the current
        // generation; a live partial is preview-only ("Thinking…").
        if (currentSuggestion.isBlank() || !suggestionIsFinal) {
            if (currentSuggestion.isNotBlank()) aiStatusHint = "Thinking…"
            return
        }
        val current = content
        // Never silently terminate an IME composition by replacing the
        // value under it: refuse (with status) until composing ends.
        if (activeCompositionOf(current.composition) != null) {
            aiStatusHint = "Finish composing, then accept"
            return
        }
        // Full snapshot re-check (start AND end + composition): a
        // selection-only move away from the requested cursor makes the
        // suggestion stale even though the text is unchanged.
        if (suggestionGeneration != aiGeneration ||
            suggestionForText != current.text ||
            suggestionForSelStart != current.selection.start ||
            suggestionForSelEnd != current.selection.end ||
            suggestionForComposition != activeCompositionOf(current.composition)
        ) {
            aiStatusHint = "Suggestion is stale — cursor moved"
            return
        }
        val text = current.text
        val rawStart = current.selection.start.coerceIn(0, text.length)
        val rawEnd = current.selection.end.coerceIn(0, text.length)
        val rangeStart = minOf(rawStart, rawEnd)
        val rangeEnd = maxOf(rawStart, rawEnd)
        val newText = text.replaceRange(rangeStart, rangeEnd, currentSuggestion)
        lastBeforeAiAccept = text
        lastAcceptedAfterText = newText
        // Composition was verified empty above, so clearing it here is
        // explicit and does not interrupt an active IME composition.
        val newValue = TextFieldValue(
            text = newText,
            selection = TextRange(rangeStart + currentSuggestion.length),
            composition = null,
        )
        content = newValue
        suggestion = ""
        clearSuggestionProvenance()
        aiStatusHint = null
        flushSave(newText)
        scheduleAi(newValue)
    }

    fun undoOrDismissSuggestion() {
        val prev = lastBeforeAiAccept
        if (prev != null) {
            // Freshness gate (mirrors desktop): only restore if the text is
            // still exactly what the accepted suggestion produced. If the
            // user has edited since, just clear the suggestion/bindings.
            val fresh = content.text == lastAcceptedAfterText
            lastBeforeAiAccept = null
            lastAcceptedAfterText = null
            invalidateAi()
            aiStatusHint = null
            if (fresh) {
                content = TextFieldValue(
                    text = prev,
                    selection = TextRange(prev.length),
                    composition = null,
                )
                flushSave(prev)
            }
        } else if (suggestion.isNotBlank() || loadingAi) {
            // Dismiss also bumps the generation, so an in-flight result
            // cannot resurrect the suggestion right after dismissal.
            invalidateAi()
            aiStatusHint = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel.copy(alpha = 0.88f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                flushSave(content.text)
                onBack()
            }) {
                Text("← Back", color = TextMain, fontFamily = FontFamily.Monospace)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = page.title,
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${page.collection}  ·  ${content.text.trim().split(Regex("\\s+")).count { it.isNotBlank() }} words",
                    color = TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
            TextButton(onClick = { showDeleteConfirm = true }) {
                Text("Del", color = Danger, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = BorderSubtle)

        if (page.hasConflict) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF281F12))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Editing conflict merge — remove markers when ready",
                    color = Amber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        // Force-save the current editor text first, so the
                        // DB page matches the resolved content even if the
                        // resolver/sync re-reads it, then pin lastSavedText
                        // to the resolved content so a still-pending
                        // debounce cannot re-dirty the resolved page.
                        flushSave(content.text)
                        lastSavedText = content.text
                        onResolveAndSync(content.text)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Amber)
                ) {
                    Text("Resolve", color = Color(0xFF101010), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
        }

        // Distraction-free monochrome editor
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 18.dp)
        ) {
            BasicTextField(
                value = content,
                onValueChange = { next ->
                    // Split text vs selection changes: only a text change
                    // persists + (re)schedules AI. A selection/composition-
                    // only move keeps any in-flight request alive; the
                    // arrival and accept guards re-check the full snapshot
                    // (text + selection start/end + composition), so a
                    // cursor that moved away simply drops/invalidates it.
                    val textChanged = next.text != content.text
                    content = next
                    aiStatusHint = null
                    if (textChanged) {
                        // Synchronous single-row persist per keystroke:
                        // a kill mid-burst loses nothing. onSave does not
                        // trigger sync (that stays debounced on back).
                        flushSave(next.text)
                        scheduleAi(next)
                    }
                },
                textStyle = TextStyle(
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 16.sp,
                    lineHeight = 24.sp,
                ),
                cursorBrush = SolidColor(Accent),
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Inline AI suggestion bar above keyboard (Swipe → accept, Swipe ← undo/dismiss)
        if (aiConfigured) {
            HorizontalDivider(color = BorderSubtle)
            var dragTotal by remember { mutableStateOf(0f) }
            // Accept is enabled only for the FINAL result of the current
            // generation whose full snapshot still matches the editor
            // (text, selection start/end, no active composition).
            val canAcceptSuggestion = suggestionIsFinal &&
                suggestion.isNotBlank() &&
                suggestionGeneration == aiGeneration &&
                suggestionForText == content.text &&
                suggestionForSelStart == content.selection.start &&
                suggestionForSelEnd == content.selection.end &&
                suggestionForComposition == activeCompositionOf(content.composition) &&
                activeCompositionOf(content.composition) == null
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BgPanel)
                    .pointerInput(suggestion, lastBeforeAiAccept) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragTotal = 0f },
                            onHorizontalDrag = { _, dragAmount -> dragTotal += dragAmount },
                            onDragEnd = {
                                when {
                                    dragTotal > 65f -> acceptSuggestion()
                                    dragTotal < -65f -> undoOrDismissSuggestion()
                                }
                                dragTotal = 0f
                            }
                        )
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = when {
                        !aiOn -> "✦ AI is off"
                        aiStatusHint != null -> aiStatusHint!!
                        suggestion.isNotBlank() && suggestionIsFinal -> "✦ $suggestion  →"
                        suggestion.isNotBlank() -> "✦ $suggestion"
                        loadingAi -> "✦ thinking..."
                        lastBeforeAiAccept != null -> "← Swipe left to undo  ·  Tap to suggest"
                        else -> "✦ Tap to suggest"
                    },
                    color = if (suggestion.isNotBlank()) Color(0xFFD6EAFF) else TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable {
                            if (suggestion.isNotBlank()) acceptSuggestion()
                            else scheduleAi(content, manual = true)
                        }
                )
                if (suggestion.isNotBlank() || loadingAi) {
                    Button(
                        onClick = { acceptSuggestion() },
                        enabled = canAcceptSuggestion,
                        colors = ButtonDefaults.buttonColors(containerColor = Accent)
                    ) {
                        Text(
                            text = if (suggestionIsFinal && suggestion.isNotBlank()) "Accept" else "Thinking…",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                }
                TextButton(
                    onClick = {
                        aiOn = !aiOn
                        onToggleAi()
                        if (!aiOn) {
                            invalidateAi()
                            aiStatusHint = null
                        } else {
                            scheduleAi(content, manual = true)
                        }
                    }
                ) {
                    Text(
                        text = if (aiOn) "AI On" else "AI Off",
                        color = if (aiOn) Accent else TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = BgPanel,
            title = { Text("Delete page?", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = { Text("Delete \"${page.title}\" and sync deletion to desktop?", color = TextMuted, fontFamily = FontFamily.Monospace) },
            confirmButton = {
                TextButton(onClick = { showDeleteConfirm = false; onDelete() }) {
                    Text("Delete", color = Danger, fontFamily = FontFamily.Monospace)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancel", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }
}

@Composable
private fun ConflictResolverScreen(
    page: NotePage,
    onKeepPhone: () -> Unit,
    onKeepDesktop: () -> Unit,
    onEditMerged: (String) -> Unit,
    onBack: () -> Unit,
) {
    var previewTab by remember { mutableIntStateOf(0) } // 0 = Phone, 1 = Desktop
    val remoteText = page.conflictRemoteContent.orEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgPage)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF231C12))
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("← Back", color = TextMain, fontFamily = FontFamily.Monospace) }
            Column(modifier = Modifier.weight(1f)) {
                Text("Sync Conflict", color = Amber, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text(page.path, color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = Amber.copy(alpha = 0.4f))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MonoChip("Phone (Yours)", selected = previewTab == 0) { previewTab = 0 }
            MonoChip("Desktop (Remote)", selected = previewTab == 1) { previewTab = 1 }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .background(BgPanel)
                .border(1.dp, BorderSubtle)
                .verticalScroll(rememberScrollState())
                .padding(14.dp)
        ) {
            Text(
                text = if (previewTab == 0) page.content else remoteText,
                color = TextMain,
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
                lineHeight = 22.sp,
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onKeepPhone, modifier = Modifier.weight(1f)) {
                    Text("Keep Phone", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
                OutlinedButton(onClick = onKeepDesktop, modifier = Modifier.weight(1f)) {
                    Text("Keep Desktop", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            }
            Button(
                onClick = { onEditMerged(ConflictHelper.buildGitConflictText(page.content, remoteText)) },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Edit Merged (Git Markers)", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun TypedVaultScreen(
    db: OmawriteDb,
    collections: List<String>,
    refreshTick: Int,
    onSavedToPage: () -> Unit,
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var filterMode by remember { mutableIntStateOf(0) } // 0=All, 1=Deleted, 2=Pinned
    var localTick by remember { mutableIntStateOf(0) }
    var sendToPageEntry by remember { mutableStateOf<TypedVaultEntry?>(null) }

    val entries = remember(query, filterMode, refreshTick, localTick) {
        db.listVaultEntries(
            query = query,
            kindFilter = null,
            kindIn = if (filterMode == 1) {
                listOf(TypedVaultEntry.KIND_DELETED, TypedVaultEntry.KIND_CLEARED)
            } else null,
            pinnedOnly = filterMode == 2,
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Typed Text Vault", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("On-device drafts & recovered deletions", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
            TextButton(onClick = {
                db.clearUnpinnedVault()
                localTick++
            }) {
                Text("Clear", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = BorderSubtle)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MonoChip("All", selected = filterMode == 0) { filterMode = 0 }
            MonoChip("Deleted", selected = filterMode == 1, borderColor = Amber) { filterMode = 1 }
            MonoChip("Pinned", selected = filterMode == 2) { filterMode = 2 }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search anything you typed or deleted...", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
            singleLine = true,
            textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 13.sp),
            colors = monoFieldColors(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 8.dp)
        )

        if (entries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = "Nothing recorded yet.\nEnable Omawrite Keyboard or Text Vault Watcher in the Sync & AI tab.",
                    color = TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(entries, key = { it.id }) { entry ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (entry.isDeleted) Amber.copy(alpha = 0.16f) else BgPanel.copy(alpha = 0.86f))
                            .border(1.dp, if (entry.isDeleted) Amber.copy(alpha = 0.55f) else BorderSubtle)
                            .padding(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (entry.isDeleted) {
                                Text("DELETED · ", color = Amber, fontFamily = FontFamily.Monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            } else if (entry.isCleared) {
                                Text("CLEARED · ", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                text = "${entry.appLabel}${if (entry.screenTitle.isNotBlank() && entry.screenTitle != entry.appLabel) " · ${entry.screenTitle}" else ""}",
                                color = TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatRelativeTime(entry.updatedAtMs),
                                color = TextMuted.copy(alpha = 0.7f),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = entry.text,
                            color = TextMain,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Copy",
                                color = Accent,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Omawrite Vault", entry.text))
                                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                                }
                            )
                            Text(
                                text = if (entry.pinned) "Unpin" else "Pin",
                                color = TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    db.toggleVaultPin(entry.id)
                                    localTick++
                                }
                            )
                            Text(
                                text = "Save to Page",
                                color = TextMain,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { sendToPageEntry = entry }
                            )
                            Text(
                                text = "Delete",
                                color = Danger,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable {
                                    db.deleteVaultEntry(entry.id)
                                    localTick++
                                }
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    sendToPageEntry?.let { item ->
        val defaultCol = collections.firstOrNull() ?: "Inbox"
        var chosenCol by remember { mutableStateOf(defaultCol) }
        var pageName by remember { mutableStateOf("Captured-${SimpleDateFormat("MMdd-HHmm", Locale.US).format(Date())}") }
        AlertDialog(
            onDismissRequest = { sendToPageEntry = null },
            containerColor = BgPanel,
            title = { Text("Save to Omawrite Page", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        collections.forEach { c -> MonoChip(c, selected = chosenCol == c) { chosenCol = c } }
                    }
                    OutlinedTextField(
                        value = pageName,
                        onValueChange = { pageName = it },
                        singleLine = true,
                        textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace),
                        colors = monoFieldColors(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val body = "# $pageName\n\n> From ${item.appLabel}\n\n${item.text}\n"
                    db.saveLocalEdit(chosenCol, pageName, body)
                    sendToPageEntry = null
                    onSavedToPage()
                    Toast.makeText(context, "Saved to $chosenCol/$pageName", Toast.LENGTH_SHORT).show()
                }) { Text("Save", color = Accent, fontFamily = FontFamily.Monospace) }
            },
            dismissButton = {
                TextButton(onClick = { sendToPageEntry = null }) {
                    Text("Cancel", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }
}

@Composable
private fun SyncAndSettingsScreen(
    prefs: PrefsStore,
    aiClient: AiClient,
    syncStatus: String,
    syncing: Boolean,
    currentThemeId: String,
    wallpaperEnabled: Boolean,
    onSelectTheme: (String) -> Unit,
    onToggleWallpaper: (Boolean) -> Unit,
    onScanQr: () -> Unit,
    onManualPair: (String, String) -> Unit,
    onSyncNow: () -> Unit,
    onUnpair: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var lanUrl by remember { mutableStateOf(prefs.serverUrls.firstOrNull() ?: "http://192.168.1.10:47821") }
    var shortCode by remember { mutableStateOf("") }

    var aiEnabled by remember { mutableStateOf(prefs.aiEnabled) }
    var aiContextTokens by remember { mutableStateOf(prefs.aiContextTokens) }
    var aiReasoningMode by remember { mutableStateOf(prefs.aiReasoningMode) }
    var aiBaseUrl by remember { mutableStateOf(prefs.aiBaseUrl) }
    var aiApiKey by remember { mutableStateOf(prefs.aiApiKey) }
    var aiModel by remember { mutableStateOf(prefs.aiModel) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var modelsStatus by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Section 0: Appearance & Famous Writing Themes
        SectionCard("APPEARANCE & THEMES") {
            ThemeSelectorContent(
                currentThemeId = currentThemeId,
                wallpaperEnabled = wallpaperEnabled,
                onSelectTheme = onSelectTheme,
                onToggleWallpaper = onToggleWallpaper,
            )
        }

        // Section 1: Desktop Sync & QR / LAN Pairing
        SectionCard("DESKTOP SYNC (QR OR LAN)") {
            Text(syncStatus, color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            if (prefs.isPaired) {
                Text(
                    text = prefs.serverUrls.joinToString("\n"),
                    color = Accent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSyncNow,
                        enabled = !syncing,
                        colors = ButtonDefaults.buttonColors(containerColor = Accent)
                    ) { Text(if (syncing) "Syncing..." else "Sync Now", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                    OutlinedButton(onClick = onUnpair) {
                        Text("Unpair", color = Danger, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                    }
                }
            }
            Button(
                onClick = onScanQr,
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Scan Desktop QR Code", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
            OutlinedTextField(
                value = lanUrl,
                onValueChange = { lanUrl = it },
                label = { Text("LAN / Tailscale URL", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = shortCode,
                    onValueChange = { shortCode = it.uppercase() },
                    label = { Text("6-Char Code", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    placeholder = { Text("ABC-123", color = TextMuted, fontFamily = FontFamily.Monospace) },
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                    colors = monoFieldColors(),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { onManualPair(lanUrl, shortCode) }) {
                    Text("Pair LAN", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            }
        }

        // Section 2: Gboard-Friendly Floating AI Pill, Text Vault & Background Clipboard Sync
        SectionCard("GBOARD FLOATING AI + TEXT VAULT + CLIPBOARD") {
            var pillOn by remember { mutableStateOf(prefs.floatingPillEnabled) }
            var clipOn by remember { mutableStateOf(prefs.clipboardSyncEnabled) }
            var vaultExcludedText by remember {
                mutableStateOf(prefs.vaultExcludedPackages.sorted().joinToString(", "))
            }
            var accessibilityConnected by remember {
                mutableStateOf(isOmawriteAccessibilityServiceEnabled(context))
            }
            // Re-check on resume: returning from Accessibility settings
            // after enabling/disabling flips the Connected state below.
            val accessibilityLifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(accessibilityLifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_RESUME) {
                        accessibilityConnected = isOmawriteAccessibilityServiceEnabled(context)
                    }
                }
                accessibilityLifecycleOwner.lifecycle.addObserver(observer)
                onDispose { accessibilityLifecycleOwner.lifecycle.removeObserver(observer) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Floating AI & Restore Pill", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = pillOn, onCheckedChange = { pillOn = it; prefs.floatingPillEnabled = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Clipboard Sync (Text + Images)", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = clipOn, onCheckedChange = { clipOn = it; prefs.clipboardSyncEnabled = it })
            }
            OutlinedButton(
                onClick = {
                    BackgroundSyncService.pushClipboardNow(context)
                    Toast.makeText(context, "Clipboard push requested", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Send clipboard to PC now", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            }
            Text(
                text = "Android limits background clipboard reads — pushing from here (app in foreground) always works.",
                color = TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Text(
                text = "Keep using Gboard! Enable Omawrite in Accessibility once for:\n• Swipe → / Tap pill to accept AI\n• Swipe ← pill to undo AI / dismiss\n• 1-tap Restore whenever you delete text\n• Drag ⋮ grip to position right above Gboard",
                color = TextMuted,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Text(
                text = if (accessibilityConnected) {
                    "Accessibility service: Connected"
                } else {
                    "Accessibility service: Not connected"
                },
                color = if (accessibilityConnected) Accent else Amber,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
            Button(
                onClick = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (accessibilityConnected) {
                        "Omawrite AI & Vault connected (Accessibility)"
                    } else {
                        "Enable Omawrite AI & Vault (Accessibility)"
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                )
            }
            OutlinedTextField(
                value = vaultExcludedText,
                onValueChange = { value ->
                    vaultExcludedText = value
                    prefs.vaultExcludedPackages = value.split(",")
                        .map { name -> name.trim().lowercase() }
                        .filter { name -> name.isNotBlank() }
                        .toSet()
                },
                label = { Text("Excluded apps for vault recording (comma-separated package names)", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Section 3: AI Autocomplete Config (also auto-filled on QR pair!)
        SectionCard("AI AUTOCOMPLETE") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Enable AI Suggestions", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Switch(checked = aiEnabled, onCheckedChange = { aiEnabled = it })
            }
            val presets = listOf(
                "SubQ" to "https://api.subq.ai/v1",
                "OpenAI" to "https://api.openai.com/v1",
                "OpenRouter" to "https://openrouter.ai/api/v1",
                "Groq" to "https://api.groq.com/openai/v1",
                "Gemini" to "https://generativelanguage.googleapis.com/v1beta/openai",
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presets.forEach { (label, url) ->
                    MonoChip(label, selected = aiBaseUrl.trimEnd('/') == url) { aiBaseUrl = url }
                }
            }
            OutlinedTextField(
                value = aiBaseUrl,
                onValueChange = { aiBaseUrl = it },
                label = { Text("Base URL", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = aiApiKey,
                onValueChange = { aiApiKey = it },
                label = { Text("API Key", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = aiModel,
                    onValueChange = { aiModel = it },
                    label = { Text("Model", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    colors = monoFieldColors(),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = {
                    scope.launch {
                        modelsStatus = "Fetching..."
                        aiClient.fetchModels(aiBaseUrl, aiApiKey)
                            .onSuccess { list ->
                                fetchedModels = list
                                modelsStatus = "Loaded ${list.size} models"
                            }
                            .onFailure { err ->
                                modelsStatus = err.message ?: "Failed"
                            }
                    }
                }) { Text("/models", color = Accent, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
            }
            if (modelsStatus.isNotBlank()) {
                Text(modelsStatus, color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
            if (fetchedModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    fetchedModels.take(30).forEach { m ->
                        MonoChip(m, selected = aiModel == m) { aiModel = m }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Context Window", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text("$aiContextTokens tokens", color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Slider(
                value = aiContextTokens.toFloat(),
                onValueChange = { aiContextTokens = (it.toInt() / 50) * 50 },
                valueRange = 50f..4000f,
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Reasoning Effort", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                Text(aiReasoningMode, color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("auto", "none", "minimal", "low", "medium", "high", "xhigh").forEach { mode ->
                    MonoChip(mode, selected = aiReasoningMode == mode) { aiReasoningMode = mode }
                }
            }
            Button(
                onClick = {
                    // Capture stored values before writing: clearing the
                    // latency latch + negative cache on Save is only
                    // correct when model/baseUrl/reasoning/context/enabled
                    // actually changed (unchanged saves keep the latch).
                    val prevEnabled = prefs.aiEnabled
                    val prevBaseUrl = prefs.aiBaseUrl
                    val prevModel = prefs.aiModel
                    val prevReasoningMode = prefs.aiReasoningMode
                    val prevContextTokens = prefs.aiContextTokens
                    prefs.aiEnabled = aiEnabled
                    prefs.aiContextTokens = aiContextTokens
                    prefs.aiReasoningMode = aiReasoningMode
                    prefs.aiBaseUrl = aiBaseUrl
                    prefs.aiApiKey = aiApiKey
                    prefs.aiModel = aiModel
                    val aiConfigChanged = aiEnabled != prevEnabled ||
                        aiBaseUrl.trim().trimEnd('/') != prevBaseUrl.trim().trimEnd('/') ||
                        aiModel.trim() != prevModel.trim() ||
                        aiReasoningMode.trim().lowercase() != prevReasoningMode.trim().lowercase() ||
                        aiContextTokens != prevContextTokens
                    if (aiConfigChanged) {
                        aiClient.clearLatencyLatch()
                        aiClient.clearNegativeCache()
                    }
                    Toast.makeText(context, "AI settings saved", Toast.LENGTH_SHORT).show()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
                modifier = Modifier.fillMaxWidth()
            ) { Text("Save AI Settings", fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun ThemeSelectorContent(
    currentThemeId: String,
    wallpaperEnabled: Boolean,
    onSelectTheme: (String) -> Unit,
    onToggleWallpaper: (Boolean) -> Unit,
) {
    var modeFilter by remember { mutableStateOf("all") }
    val filtered = remember(modeFilter) {
        NotesThemePresets.filter { preset ->
            when (modeFilter) {
                "dark" -> preset.category == "dark"
                "light" -> preset.category == "light"
                else -> true
            }
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Swirl Buck Deer Backdrop",
            color = TextMain,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = wallpaperEnabled, onCheckedChange = onToggleWallpaper)
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MonoChip("All", selected = modeFilter == "all") { modeFilter = "all" }
        MonoChip("Dark", selected = modeFilter == "dark") { modeFilter = "dark" }
        MonoChip("Light", selected = modeFilter == "light") { modeFilter = "light" }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        filtered.forEach { preset ->
            val selected = preset.id == currentThemeId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (selected) Accent.copy(alpha = 0.16f) else BgInput.copy(alpha = 0.85f))
                    .border(1.dp, if (selected) Accent else BorderSubtle)
                    .clickable { onSelectTheme(preset.id) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(26.dp)
                        .height(18.dp)
                        .background(preset.page)
                        .border(1.dp, BorderSubtle)
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .width(10.dp)
                            .height(14.dp)
                            .padding(end = 2.dp)
                            .background(preset.accent)
                    )
                }
                Text(
                    text = preset.name,
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = (if (selected) "✓ " else "") + when (preset.category) {
                        "light" -> "Light"
                        "auto" -> "Auto"
                        else -> "Dark"
                    },
                    color = if (selected) Accent else TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
            }
        }
    }
}

@Composable
private fun ThemePickerDialog(
    currentThemeId: String,
    wallpaperEnabled: Boolean,
    onSelectTheme: (String) -> Unit,
    onToggleWallpaper: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgPanel,
        title = {
            Text(
                text = "Themes & Backdrop",
                color = TextMain,
                fontFamily = FontFamily.Monospace,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ThemeSelectorContent(
                    currentThemeId = currentThemeId,
                    wallpaperEnabled = wallpaperEnabled,
                    onSelectTheme = onSelectTheme,
                    onToggleWallpaper = onToggleWallpaper,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done", color = Accent, fontFamily = FontFamily.Monospace)
            }
        },
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(BgPanel.copy(alpha = 0.88f))
            .border(1.dp, BorderSubtle)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = title,
            color = TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
        )
        content()
    }
}

@Composable
private fun MonoChip(
    label: String,
    selected: Boolean,
    borderColor: Color? = null,
    onClick: () -> Unit,
) {
    val resolvedBorder = borderColor ?: BorderSubtle
    Box(
        modifier = Modifier
            .background(if (selected) Accent else BgInput.copy(alpha = 0.85f))
            .border(1.dp, if (selected) Accent else resolvedBorder)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = if (selected) Color.White else TextMain,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun monoFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Accent,
    unfocusedBorderColor = BorderSubtle,
    focusedTextColor = TextMain,
    unfocusedTextColor = TextMain,
    cursorColor = Accent,
    focusedLabelColor = Accent,
    unfocusedLabelColor = TextMuted,
)

private fun formatRelativeTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    val diffSec = (System.currentTimeMillis() - timestampMs) / 1000L
    return when {
        diffSec < 60 -> "just now"
        diffSec < 3600 -> "${diffSec / 60}m ago"
        diffSec < 86400 -> "${diffSec / 3600}h ago"
        else -> SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(timestampMs))
    }
}
