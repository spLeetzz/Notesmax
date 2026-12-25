package com.omacom.omawrite.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.ClickableText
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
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
import com.omacom.omawrite.data.HistoryOutcome
import com.omacom.omawrite.data.IndexedPage
import com.omacom.omawrite.data.PageVersion
import com.omacom.omawrite.data.NotePage
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PageLinks
import com.omacom.omawrite.data.PageSearch
import com.omacom.omawrite.data.PageSnapshot
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.SearchHit
import com.omacom.omawrite.data.SyncEngine
import com.omacom.omawrite.data.TypedVaultEntry
import com.omacom.omawrite.sync.BackgroundSyncService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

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
    // Page saves run on one dedicated thread in call order, so typing flushes
    // never block the UI thread. `withContext(saveDispatcher) {}` is a barrier
    // that drains queued saves before a path re-reads the DB (back/delete/etc).
    val saveDispatcher = remember {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "notesmex-page-save").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }
    DisposableEffect(Unit) { onDispose { saveDispatcher.close() } }

    var activeTab by remember { mutableStateOf(MainTab.NOTES) }
    var scanningQr by remember { mutableStateOf(false) }

    var collections by remember { mutableStateOf(db.listCollections()) }
    var pages by remember { mutableStateOf(db.listPages()) }
    // Search index snapshot, rebuilt off-main-thread whenever pages reload
    // (packet S11 §2.3; previous snapshot stays visible while building).
    var indexedPages by remember { mutableStateOf<List<IndexedPage>>(emptyList()) }
    // Backlinks/outgoing index (packet S11 §4.3), rebuilt with pages; null until built.
    var linkIndex by remember { mutableStateOf<PageLinks.LinkIndex?>(null) }
    var selectedCollection by remember { mutableStateOf<String?>(null) }
    var activePagePath by remember { mutableStateOf<String?>(null) }
    var resolvingConflictPath by remember { mutableStateOf<String?>(null) }
    var syncStatusText by remember { mutableStateOf(if (prefs.isPaired) "Paired with ${prefs.desktopHost}" else "Offline mode") }
    var syncing by remember { mutableStateOf(false) }
    var vaultTick by remember { mutableIntStateOf(0) }
    var themeId by remember { mutableStateOf(prefs.themeId) }
    var themeWallpaper by remember { mutableStateOf(prefs.themeWallpaper) }
    var showThemeDialog by remember { mutableStateOf(false) }
    // AI settings drafts at app level so tab switches don't drop unsaved edits.
    var aiBaseUrlDraft by rememberSaveable { mutableStateOf(prefs.aiBaseUrl) }
    var aiApiKeyDraft by rememberSaveable { mutableStateOf(prefs.aiApiKey) }
    var aiModelDraft by rememberSaveable { mutableStateOf(prefs.aiModel) }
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
        // Equality guard: if the DB snapshot is unchanged, keep the existing
        // list identity so LaunchedEffect(pages) index rebuilds don't fire
        // on no-op reloads (e.g. every ON_RESUME below).
        val freshCollections = db.listCollections()
        if (freshCollections != collections) collections = freshCollections
        val freshPages = db.listPages()
        if (freshPages != pages) pages = freshPages
    }

    // Freshness on foreground return: BackgroundSyncService syncs (~20s)
    // straight to the DB with no UI signal, so a resume while already on
    // the NOTES tab must re-read (guarded above; rebuilds index only when
    // the snapshot actually changed). Own edits already freshen on editor
    // back (onBack -> reloadNotes); per-keystroke saves stay reload-free.
    val appLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(appLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) reloadNotes()
        }
        appLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { appLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(pages) {
        val snapshot = pages
        val previousIndexed = indexedPages
        val previousLinks = linkIndex
        val (nextIndexed, nextLinks) = withContext(Dispatchers.Default) {
            val indexed = PageSearch.updateIndexed(
                previousIndexed,
                snapshot.map { PageSnapshot.fromPage(it) },
            )
            val links = if (previousLinks == null) {
                PageLinks.build(snapshot)
            } else {
                PageLinks.applyDiff(previousLinks, snapshot)
            }
            indexed to links
        }
        indexedPages = nextIndexed
        linkIndex = nextLinks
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
                        linkIndex = linkIndex,
                        onOpenLinkedPage = { path ->
                            scope.launch {
                                withContext(saveDispatcher) { }
                                reloadNotes()
                                db.getPage(path)?.let { linked ->
                                    if (linked.hasConflict) resolvingConflictPath = linked.path
                                    else activePagePath = linked.path
                                }
                            }
                        },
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
                            // Persist off the UI thread on the single save
                            // thread. The editor debounces (600 ms idle) and
                            // flushes on pause/back/dispose, so this runs after
                            // a typing burst, never per keystroke.
                            scope.launch {
                                withContext(saveDispatcher) {
                                    db.saveLocalEdit(openPage.collection, openPage.name, newContent)
                                }
                            }
                        },
                        awaitPendingSaves = { withContext(saveDispatcher) { } },
                        onResolveAndSync = { resolvedContent ->
                            scope.launch {
                                val rep = withContext(saveDispatcher) {
                                    syncEngine.resolveConflict(openPage.path, resolvedContent)
                                }
                                syncStatusText = rep.message
                                reloadNotes()
                                Toast.makeText(context, rep.message, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onDelete = {
                            activePagePath = null
                            scope.launch {
                                withContext(saveDispatcher) { db.markPageDeleted(openPage.path) }
                                reloadNotes()
                                triggerSync(silent = true)
                            }
                        },
                        onBack = {
                            activePagePath = null
                            scope.launch {
                                // Barrier: drain any queued saves before the
                                // list re-reads the DB.
                                withContext(saveDispatcher) { }
                                reloadNotes()
                                triggerSync(silent = true)
                            }
                        },
                        syncEngine = syncEngine,
                        isPaired = prefs.isPaired,
                        onRestored = { msg, fetched ->
                            activePagePath = null
                            reloadNotes()
                            syncStatusText = msg
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (!fetched) triggerSync(silent = true)
                        },
                        onHistoryConflict = { triggerSync(silent = true) }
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
                                    indexedPages = indexedPages,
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
                                    onKeepRemoteDeletedPage = { p ->
                                        db.upsertPage(p.copy(dirty = true, deletedRemote = false, forceRecreate = true))
                                        reloadNotes()
                                        triggerSync(silent = true)
                                    },
                                    onDiscardRemoteDeletedPage = { p ->
                                        db.hardDeletePage(p.path)
                                        reloadNotes()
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
                                    aiBaseUrl = aiBaseUrlDraft,
                                    onAiBaseUrlChange = { aiBaseUrlDraft = it },
                                    aiApiKey = aiApiKeyDraft,
                                    onAiApiKeyChange = { aiApiKeyDraft = it },
                                    aiModel = aiModelDraft,
                                    onAiModelChange = { aiModelDraft = it },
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
    indexedPages: List<IndexedPage>,
    selectedCollection: String?,
    syncStatus: String,
    syncing: Boolean,
    isPaired: Boolean,
    onSelectCollection: (String?) -> Unit,
    onCreateCollection: (String) -> Unit,
    onCreatePage: (String, String) -> Unit,
    onOpenPage: (NotePage) -> Unit,
    onKeepRemoteDeletedPage: (NotePage) -> Unit,
    onDiscardRemoteDeletedPage: (NotePage) -> Unit,
    onSyncNow: () -> Unit,
    onOpenThemes: () -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var showNewColDialog by remember { mutableStateOf(false) }
    var showNewPageDialog by remember { mutableStateOf(false) }

    // Packet S11 §3.4: blank query = browsing (existing path); non-blank =
    // PageSearch over the pre-folded index, debounced 150ms, computed on
    // Dispatchers.Default. Previous hits stay visible during the window;
    // search mode keys off debouncedQuery so typing never flickers to empty.
    var debouncedQuery by remember { mutableStateOf("") }
    LaunchedEffect(searchQuery) {
        delay(150)
        debouncedQuery = searchQuery
    }
    var searchHits by remember { mutableStateOf<List<SearchHit>>(emptyList()) }
    LaunchedEffect(indexedPages, selectedCollection, debouncedQuery) {
        if (debouncedQuery.isBlank()) {
            searchHits = emptyList()
        } else {
            val scoped = indexedPages.filter { ip ->
                selectedCollection == null || ip.page.collection == selectedCollection
            }
            searchHits = withContext(Dispatchers.Default) {
                PageSearch.search(scoped, debouncedQuery)
            }
        }
    }
    val searchMode = debouncedQuery.isNotBlank()
    val browsingPages = remember(pages, selectedCollection) {
        pages.filter { p -> selectedCollection == null || p.collection == selectedCollection }
    }
    // Browsing mode groups by collection (first segment) with folder
    // subheaders (packet S5 §6 display-only); search mode stays flat ranked.
    val displayRows: List<NoteListRow> = remember(
        browsingPages, searchHits, searchMode, selectedCollection
    ) {
        if (searchMode) {
            // SearchHit.page is a PageSnapshot (B60); cards need the full
            // NotePage (badges/Keep/Discard), resolved by path.
            val byPath = browsingPages.associateBy { it.path }
            searchHits.mapNotNull { hit ->
                byPath[hit.page.path]?.let { NoteListRow.PageRow(it, hit, folderDepthOf(it.path)) }
            }
        } else {
            val rows = mutableListOf<NoteListRow>()
            for ((collection, colPages) in browsingPages.groupBy { it.collection }) {
                if (selectedCollection == null) rows += NoteListRow.Header(collection, 0)
                val byFolder = colPages.groupBy { folderOfPath(it.path) }
                    .entries.sortedBy { if (it.key.isEmpty()) 0 else 1 }
                for ((folder, folderPages) in byFolder) {
                    val depth = if (folder.isEmpty()) 0 else folder.count { it == '/' } + 1
                    if (folder.isNotEmpty()) {
                        rows += NoteListRow.Header("$collection/$folder", depth)
                    }
                    folderPages.forEach { rows += NoteListRow.PageRow(it, null, depth) }
                }
            }
            rows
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
            placeholder = { Text("Search pages… try tag:ideas -draft", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = TextMuted) },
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
            items(displayRows, key = { row ->
                when (row) {
                    is NoteListRow.Header -> "hdr:${row.label}"
                    is NoteListRow.PageRow -> row.page.path
                }
            }) { row ->
                when (row) {
                    is NoteListRow.Header -> Text(
                        text = row.label,
                        color = TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = (row.depth * 12).dp, top = 6.dp, bottom = 2.dp),
                    )
                    is NoteListRow.PageRow -> {
                        val page = row.page
                        val hit = row.hit
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (row.depth * 12).dp)
                        .background(if (page.hasConflict || page.deletedRemote) Amber.copy(alpha = 0.16f) else BgPanel.copy(alpha = 0.86f))
                        .border(1.dp, if (page.hasConflict || page.deletedRemote) Amber else BorderSubtle)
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
                            if (page.deletedRemote) {
                                Text(
                                    text = "DELETED ON DESKTOP",
                                    color = Amber,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            } else if (page.hasConflict) {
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
                        val preview = hit?.snippet?.takeIf { it.isNotBlank() }
                            ?: page.content.lineSequence()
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
                        if (page.deletedRemote) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Deleted on desktop — edited here",
                                color = Amber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onKeepRemoteDeletedPage(page) },
                                    colors = ButtonDefaults.buttonColors(containerColor = Accent)
                                ) { Text("Keep mine", fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                                OutlinedButton(onClick = { onDiscardRemoteDeletedPage(page) }) {
                                    Text("Discard", color = Danger, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        Text(
                            text = (folderOfPath(page.path).let { folder ->
                                if (folder.isEmpty()) page.collection else "${page.collection}/$folder"
                            }) + "  ·  ${formatRelativeTime(page.updatedAtMs)}" +
                                if (!hit?.matchedIn.isNullOrEmpty()) "  ·  ${hit!!.matchedIn}" else "",
                            color = TextMuted.copy(alpha = 0.75f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                        )
                    }
                }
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

// Nested-folder display derivation (packet S5 §2/§6, display-only):
// folder = middle path segments; depth = folder segment count.
// Functions are internal (same top-level seam as the undo gate below) so
// NestedDisplayTest can pin this derivation; the extraction is
// visibility-only — bodies are unchanged.
internal fun folderOfPath(path: String): String =
    path.split('/').drop(1).dropLast(1).joinToString("/")

internal fun folderDepthOf(path: String): Int {
    val folder = folderOfPath(path)
    return if (folder.isEmpty()) 0 else folder.count { it == '/' } + 1
}

private sealed interface NoteListRow {
    data class Header(val label: String, val depth: Int) : NoteListRow
    data class PageRow(val page: NotePage, val hit: SearchHit?, val depth: Int) : NoteListRow
}

// AI-accept undo gate (spec S13): pure, primitives only, internal so a
// B13-style JVM test can pin it (seam: EditorUndoGateTest, packet §6.2).
internal const val EDITOR_AI_ACCEPT_UNDO_WINDOW_MS: Long = 8_000L

internal enum class EditorUndoDecision { UNDO, EXPIRED, STALE_TEXT, NO_BINDING }

/**
 * Mirror of service canUndoAiAccept() + freshness gate. Expiry is checked
 * before stale-text (service order); diff == 8_000 still undoes (<=, inclusive);
 * a backward clock jump (negative diff) passes, exactly like the service.
 */
internal fun editorUndoDecision(
    beforeText: String?,
    afterText: String?,
    acceptStart: Int,
    acceptedAtMs: Long,
    currentText: String,
    nowMs: Long,
): EditorUndoDecision = when {
    beforeText == null || afterText == null || acceptStart < 0 || acceptedAtMs == 0L ->
        EditorUndoDecision.NO_BINDING
    nowMs - acceptedAtMs > EDITOR_AI_ACCEPT_UNDO_WINDOW_MS ->
        EditorUndoDecision.EXPIRED
    currentText != afterText ->
        EditorUndoDecision.STALE_TEXT
    else -> EditorUndoDecision.UNDO
}

internal fun editorUndoCursor(beforeText: String, acceptStart: Int): Int =
    acceptStart.coerceIn(0, beforeText.length)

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

// Pure TextFieldValue splices ported from desktop EditorMutations.js
// (spec S4 slice 1, packet /tmp/swarm/notesmax-r6/androideditor/PACKET.md).
// No Android/UI deps: JVM-unit-testable as-is (seam for EditorMutationsTest).

private fun editorNormalize(text: String): String =
    text.replace("\r\n", "\n").replace("\r", "\n")

private fun editorReplaceRange(
    value: TextFieldValue,
    start: Int,
    end: Int,
    replacement: String,
    selStartOffset: Int? = null,
    selEndOffset: Int? = null,
): TextFieldValue {
    val text = value.text
    val s = start.coerceIn(0, text.length)
    val e = end.coerceIn(s, text.length)
    val inserted = editorNormalize(replacement)
    val insertedEnd = s + inserted.length
    val sel = if (selStartOffset != null && selEndOffset != null) {
        val ss = (s + selStartOffset).coerceIn(s, insertedEnd)
        val se = (s + selEndOffset).coerceIn(s, insertedEnd)
        if (ss <= se) TextRange(ss, se) else TextRange(se, ss)
    } else {
        TextRange(insertedEnd)
    }
    return TextFieldValue(
        text = text.replaceRange(s, e, inserted),
        selection = sel,
        composition = null,
    )
}

private fun editorToggleWrap(value: TextFieldValue, marker: String): TextFieldValue {
    val text = value.text
    val rawStart = value.selection.start.coerceIn(0, text.length)
    val rawEnd = value.selection.end.coerceIn(0, text.length)
    val start = minOf(rawStart, rawEnd)
    val end = maxOf(rawStart, rawEnd)
    // Slice 1 collapsed-caret behaviour (packet Q8): insert marker pair,
    // caret between. Desktop's word-span behaviour (emphasisSpanAt) deferred.
    if (start == end) {
        return editorReplaceRange(value, start, end, marker + marker, marker.length, marker.length)
    }
    val size = marker.length
    val mark = marker[0]

    fun runFrom(position: Int, step: Int, limit: Int): Int {
        var run = 0
        var pos = position
        while (pos != limit && pos in text.indices && text[pos] == mark) {
            run++
            pos += step
        }
        return run
    }

    // Whole runs only: the "*" of "**bold**" is not italic; "***" counts as both.
    fun holds(run: Int): Boolean = run == size || (mark == '*' && run == 3)

    fun hasMarker(part: String): Boolean {
        var i = 0
        while (i < part.length) {
            if (part[i] == mark) {
                var j = i
                while (j < part.length && part[j] == mark) j++
                if (holds(j - i)) return true
                i = j
            } else {
                i++
            }
        }
        return false
    }

    val selected = text.substring(start, end)
    val inner = if (selected.length >= 2 * size) selected.substring(size, selected.length - size) else ""
    return if (
        holds(runFrom(start - 1, -1, -1)) &&
        holds(runFrom(end, 1, text.length)) &&
        !hasMarker(selected)
    ) {
        // Marker just outside the selection: unwrap, keep inner text selected.
        editorReplaceRange(value, start - size, end + size, selected, 0, selected.length)
    } else if (
        selected.length >= 2 * size &&
        holds(runFrom(start, 1, end)) &&
        holds(runFrom(end - 1, -1, start - 1)) &&
        !hasMarker(inner) &&
        (start == 0 || text[start - 1] != mark) &&
        (end >= text.length || text[end] != mark)
    ) {
        // Marker inside the selection edges: unwrap, keep inner text selected.
        editorReplaceRange(value, start, end, inner, 0, inner.length)
    } else {
        editorReplaceRange(value, start, end, marker + selected + marker, size, size + selected.length)
    }
}

private fun escapeMarkdownLinkText(linkText: String): String =
    linkText.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")

private fun escapeMarkdownLinkDestination(linkUrl: String): String =
    linkUrl.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")

// Port of desktop Backend.normalizedLinkUrl (backend.cpp): first line only,
// "www." gains https://, http/https/ftp need a host, mailto needs "@".
private fun normalizedClipboardUrl(raw: String?): String {
    if (raw == null) return ""
    var candidate = raw.trim().lineSequence().firstOrNull().orEmpty().trim()
    if (candidate.isEmpty()) return ""
    if (candidate.startsWith("www.", ignoreCase = true)) candidate = "https://$candidate"
    val schemeMatch = Regex("^[A-Za-z][A-Za-z0-9+.-]*:").find(candidate) ?: return ""
    if (candidate.any { it == ' ' || it == '\n' || it == '\r' }) return ""
    val scheme = schemeMatch.value.dropLast(1).lowercase()
    val rest = candidate.substring(schemeMatch.value.length)
    return when (scheme) {
        "mailto" -> if (rest.contains('@')) candidate else ""
        "http", "https", "ftp" -> {
            if (!rest.startsWith("//")) {
                ""
            } else {
                val host = rest.substring(2).takeWhile { it != '/' && it != '?' && it != '#' }
                if (host.isBlank()) "" else candidate
            }
        }
        else -> ""
    }
}

private fun editorInsertMarkdownLink(value: TextFieldValue, clipboardUrl: String): TextFieldValue {
    val text = value.text
    val rawStart = value.selection.start.coerceIn(0, text.length)
    val rawEnd = value.selection.end.coerceIn(0, text.length)
    val start = minOf(rawStart, rawEnd)
    val end = maxOf(rawStart, rawEnd)
    val selected = text.substring(start, end)
    val hasUrl = clipboardUrl.isNotBlank()
    val label = selected.ifEmpty { "link text" }
    val url = if (hasUrl) clipboardUrl else "https://"
    val markdown = "[" + escapeMarkdownLinkText(label) + "](" +
        escapeMarkdownLinkDestination(url) + ")"
    val labelLength = escapeMarkdownLinkText(label).length
    return when {
        selected.isEmpty() ->
            editorReplaceRange(value, start, end, markdown, 1, 1 + labelLength)
        !hasUrl ->
            editorReplaceRange(value, start, end, markdown, labelLength + 3, markdown.length - 1)
        else ->
            editorReplaceRange(value, start, end, markdown)
    }
}

private fun editorToggleTask(value: TextFieldValue): TextFieldValue {
    val text = value.text
    val selStart = value.selection.start.coerceIn(0, text.length)
    val selEnd = value.selection.end.coerceIn(0, text.length)
    val anchor = minOf(selStart, selEnd)
    val active = maxOf(selStart, selEnd)

    val rawLines = text.split('\n')
    val starts = mutableListOf<Int>()
    var acc = 0
    for (line in rawLines) {
        starts += acc
        acc += line.length + 1
    }

    fun lineIndexAt(pos: Int): Int {
        var idx = 0
        for (i in starts.indices) {
            if (starts[i] <= pos) idx = i
        }
        return idx
    }

    var first = lineIndexAt(anchor)
    var last = lineIndexAt(active)
    // A selection ending exactly at a line start does not touch that line.
    if (active > anchor && last > first && starts[last] == active) last--

    val taskRe = Regex("^(\\s*)([-*+]\\s+)\\[( |x|X)\\](\\s+)(.*)$")
    val bulletRe = Regex("^(\\s*)([-*+])(\\s+)(.+)$")
    val bareBulletRe = Regex("^(\\s*)([-*+])(\\s*)$")
    val indentRe = Regex("^[ \\t]*")

    // lineIdx -> (newLine, insertOffsetInLine); delta = newLine.length - oldLine.length.
    val transforms = mutableMapOf<Int, Pair<String, Int>>()
    for (i in first..last) {
        val line = rawLines[i]
        val transformed: Pair<String, Int> = when {
            taskRe.matches(line) -> {
                val m = taskRe.find(line)!!
                val box = if (m.groupValues[3] == " ") "x" else " "
                val newLine = m.groupValues[1] + m.groupValues[2] + "[" + box + "]" +
                    m.groupValues[4] + m.groupValues[5]
                newLine to Int.MAX_VALUE
            }
            bulletRe.matches(line) -> {
                val m = bulletRe.find(line)!!
                val insertAt = m.groupValues[1].length + m.groupValues[2].length + m.groupValues[3].length
                (line.substring(0, insertAt) + "[ ] " + line.substring(insertAt)) to insertAt
            }
            bareBulletRe.matches(line) -> {
                val m = bareBulletRe.find(line)!!
                val insertAt = m.groupValues[1].length + m.groupValues[2].length
                (line.substring(0, insertAt) + " [ ] ") to insertAt
            }
            else -> {
                val indent = indentRe.find(line)?.value.orEmpty()
                (indent + "- [ ] " + line.substring(indent.length)) to indent.length
            }
        }
        transforms[i] = transformed
    }

    val newText = rawLines.mapIndexed { i, line -> transforms[i]?.first ?: line }.joinToString("\n")

    fun mapPos(pos: Int): Int {
        val li = lineIndexAt(pos.coerceIn(0, text.length))
        var shift = 0
        for ((idx, tr) in transforms) {
            val delta = tr.first.length - rawLines[idx].length
            if (idx < li || (idx == li && pos - starts[idx] >= tr.second)) shift += delta
        }
        return (pos + shift).coerceIn(0, newText.length)
    }

    return TextFieldValue(
        text = newText,
        selection = TextRange(mapPos(selStart), mapPos(selEnd)),
        composition = null,
    )
}

private fun editorToggleWikilink(value: TextFieldValue): TextFieldValue {
    val text = value.text
    val rawStart = value.selection.start.coerceIn(0, text.length)
    val rawEnd = value.selection.end.coerceIn(0, text.length)
    val start = minOf(rawStart, rawEnd)
    val end = maxOf(rawStart, rawEnd)
    val selected = text.substring(start, end)
    return if (
        selected.isNotEmpty() && start >= 2 &&
        text.startsWith("[[", start - 2) && text.startsWith("]]", end)
    ) {
        editorReplaceRange(value, start - 2, end + 2, selected, 0, selected.length)
    } else if (selected.isEmpty()) {
        editorReplaceRange(value, start, end, "[[]]", 2, 2)
    } else {
        editorReplaceRange(value, start, end, "[[$selected]]", 2, 2 + selected.length)
    }
}

@Composable
private fun EditorFormatButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            color = if (enabled) Accent else TextMuted,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

// ---- Rendered preview (spec S4 slice 2, packet §5 subset, renderer A1) ----
// Pure block/inline parser (no theme/Android deps) + theme Colours applied
// only in RenderedNotePreview. Fail-open: unmatched markers render literally.
// Parser types/functions are internal (same top-level seam as the undo gate
// above) so PreviewParseTest can pin the spans this parser produces; the
// extraction is visibility-only — parser bodies and renderer are unchanged.

internal enum class InlineKind { PLAIN, BOLD, ITALIC, BOLDITALIC, STRIKE, CODE, LINK, WIKI, TAG }

internal data class InlineSeg(val text: String, val kind: InlineKind, val url: String? = null)

internal sealed interface PreviewBlock {
    data class Heading(val level: Int, val segs: List<InlineSeg>) : PreviewBlock
    data class Paragraph(val segs: List<InlineSeg>) : PreviewBlock
    data class ListItem(
        val indent: Int,
        val marker: String,
        val checked: Boolean?,
        val segs: List<InlineSeg>,
    ) : PreviewBlock
    data class Quote(val lines: List<List<InlineSeg>>) : PreviewBlock
    data class Code(val text: String) : PreviewBlock
    data object Hr : PreviewBlock
}

private fun combineKind(outer: InlineKind, inner: InlineKind): InlineKind = when {
    outer == InlineKind.PLAIN -> inner
    inner == InlineKind.PLAIN -> outer
    outer == InlineKind.CODE || inner == InlineKind.CODE -> InlineKind.CODE
    outer == InlineKind.LINK || inner == InlineKind.LINK -> InlineKind.LINK
    outer == InlineKind.WIKI || inner == InlineKind.WIKI -> InlineKind.WIKI
    outer == InlineKind.TAG || inner == InlineKind.TAG -> InlineKind.TAG
    setOf(outer, inner) == setOf(InlineKind.BOLD, InlineKind.ITALIC) -> InlineKind.BOLDITALIC
    else -> outer
}

internal fun parseInline(text: String, base: InlineKind = InlineKind.PLAIN): List<InlineSeg> {
    val out = mutableListOf<InlineSeg>()
    val plain = StringBuilder()
    fun flushPlain() {
        if (plain.isNotEmpty()) {
            out += InlineSeg(plain.toString(), base)
            plain.clear()
        }
    }
    fun addSeg(segText: String, kind: InlineKind, url: String? = null) {
        flushPlain()
        out += InlineSeg(segText, kind, url)
    }
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c == '\\' && i + 1 < text.length && text[i + 1] in "\\`*_{}[]()#+-.!|~>" -> {
                plain.append(text[i + 1]); i += 2
            }
            text.startsWith("***", i) -> {
                val close = text.indexOf("***", i + 3)
                if (close > i + 3) {
                    val inner = parseInline(text.substring(i + 3, close), combineKind(base, InlineKind.BOLDITALIC))
                    flushPlain(); out += inner; i = close + 3
                } else { plain.append(c); i++ }
            }
            text.startsWith("**", i) -> {
                val close = text.indexOf("**", i + 2)
                if (close > i + 2) {
                    val inner = parseInline(text.substring(i + 2, close), combineKind(base, InlineKind.BOLD))
                    flushPlain(); out += inner; i = close + 2
                } else { plain.append(c); i++ }
            }
            text.startsWith("~~", i) -> {
                val close = text.indexOf("~~", i + 2)
                if (close > i + 2) {
                    val inner = parseInline(text.substring(i + 2, close), combineKind(base, InlineKind.STRIKE))
                    flushPlain(); out += inner; i = close + 2
                } else { plain.append(c); i++ }
            }
            c == '*' || c == '_' -> {
                val close = text.indexOf(c, i + 1)
                if (close > i + 1) {
                    val inner = parseInline(text.substring(i + 1, close), combineKind(base, InlineKind.ITALIC))
                    flushPlain(); out += inner; i = close + 1
                } else { plain.append(c); i++ }
            }
            c == '`' -> {
                val close = text.indexOf('`', i + 1)
                if (close > i + 1) {
                    addSeg(text.substring(i + 1, close), InlineKind.CODE); i = close + 1
                } else { plain.append(c); i++ }
            }
            text.startsWith("[[", i) -> {
                val close = text.indexOf("]]", i + 2)
                if (close > i + 2) {
                    val inner = text.substring(i + 2, close)
                    val target = inner.substringBefore('|').substringBefore('#').trim()
                    val label = inner.substringAfter('|', inner.substringBefore('#')).trim()
                    if (target.isNotEmpty()) {
                        addSeg(label.ifEmpty { target }, InlineKind.WIKI, target); i = close + 2
                    } else { plain.append(c); i++ }
                } else { plain.append(c); i++ }
            }
            c == '[' -> {
                val labelEnd = text.indexOf(']', i + 1)
                val destEnd = if (labelEnd >= 0 && labelEnd + 1 < text.length && text[labelEnd + 1] == '(') {
                    text.indexOf(')', labelEnd + 2)
                } else -1
                if (labelEnd > i + 1 && destEnd > labelEnd + 2) {
                    val label = text.substring(i + 1, labelEnd)
                    val dest = text.substring(labelEnd + 2, destEnd).trim().trim('<', '>')
                        .substringBefore(' ').substringBefore('"')
                    addSeg(label, InlineKind.LINK, dest); i = destEnd + 1
                } else { plain.append(c); i++ }
            }
            c == '#' && (i == 0 || text[i - 1].isWhitespace()) && i + 1 < text.length &&
                (text[i + 1].isLetterOrDigit() || text[i + 1] == '_') -> {
                var j = i + 1
                while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_' ||
                        text[j] == '-' || text[j] == '/')) j++
                val tag = text.substring(i, j).trimEnd('-', '/')
                if (tag.length > 1) { addSeg(tag, InlineKind.TAG); i += tag.length }
                else { plain.append(c); i++ }
            }
            (text.startsWith("https://", i) || text.startsWith("http://", i)) -> {
                var j = i
                while (j < text.length && !text[j].isWhitespace() && text[j] !in "<>)\"'") j++
                val url = text.substring(i, j).trimEnd('.', ',', ';', ':', '!', '?')
                if (url.length > 8) { addSeg(url, InlineKind.LINK, url); i += url.length }
                else { plain.append(c); i++ }
            }
            else -> { plain.append(c); i++ }
        }
    }
    flushPlain()
    return out
}

internal fun parsePreviewBlocks(rawText: String): List<PreviewBlock> {
    val text = editorNormalize(rawText)
    val lines = text.split('\n')
    val blocks = mutableListOf<PreviewBlock>()
    val headingRe = Regex("^(#{1,6})\\s+(.*)$")
    val hrRe = Regex("^\\s*(-{3,}|\\*{3,}|_{3,})\\s*$")
    val taskRe = Regex("^(\\s*)[-*+]\\s+\\[( |x|X)\\]\\s+(.*)$")
    val bulletRe = Regex("^(\\s*)[-*+]\\s+(.*)$")
    val orderedRe = Regex("^(\\s*)(\\d+[.)])\\s+(.*)$")
    val quoteRe = Regex("^\\s*>\\s?(.*)$")
    val tableSepRe = Regex("^[\\s|:\\-]+$")

    fun fenceRun(line: String): Pair<Char, Int>? {
        val t = line.trimStart()
        if (t.length < 3) return null
        val ch = t[0]
        if (ch != '`' && ch != '~') return null
        val run = t.takeWhile { it == ch }.length
        return if (run >= 3) ch to run else null
    }

    var i = 0
    val paragraph = mutableListOf<String>()
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += PreviewBlock.Paragraph(parseInline(paragraph.joinToString(" ")))
            paragraph.clear()
        }
    }
    while (i < lines.size) {
        val line = lines[i]
        val fence = fenceRun(line)
        val heading = headingRe.find(line)
        val task = taskRe.find(line)
        val bullet = if (task == null) bulletRe.find(line) else null
        val ordered = if (task == null && bullet == null) orderedRe.find(line) else null
        val quote = quoteRe.find(line)
        when {
            fence != null -> {
                flushParagraph()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size) {
                    val close = fenceRun(lines[i])
                    if (close != null && close.first == fence.first && close.second >= fence.second) break
                    codeLines += lines[i]
                    i++
                }
                if (i < lines.size) i++
                blocks += PreviewBlock.Code(codeLines.joinToString("\n"))
            }
            line.isBlank() -> { flushParagraph(); i++ }
            heading != null -> {
                flushParagraph()
                blocks += PreviewBlock.Heading(heading.groupValues[1].length, parseInline(heading.groupValues[2]))
                i++
            }
            hrRe.matches(line) -> { flushParagraph(); blocks += PreviewBlock.Hr; i++ }
            tableSepRe.matches(line) && '-' in line && '|' in line -> { flushParagraph(); i++ }
            quote != null -> {
                flushParagraph()
                val quoteLines = mutableListOf<List<InlineSeg>>()
                while (i < lines.size) {
                    val q = quoteRe.find(lines[i]) ?: break
                    quoteLines += parseInline(q.groupValues[1])
                    i++
                }
                blocks += PreviewBlock.Quote(quoteLines)
            }
            task != null -> {
                flushParagraph()
                val indent = task.groupValues[1].length / 2
                val checked = task.groupValues[2] != " "
                blocks += PreviewBlock.ListItem(indent, if (checked) "☑" else "☐", checked, parseInline(task.groupValues[3]))
                i++
            }
            bullet != null -> {
                flushParagraph()
                blocks += PreviewBlock.ListItem(bullet.groupValues[1].length / 2, "•", null, parseInline(bullet.groupValues[2]))
                i++
            }
            ordered != null -> {
                flushParagraph()
                blocks += PreviewBlock.ListItem(
                    ordered.groupValues[1].length / 2, ordered.groupValues[2], null,
                    parseInline(ordered.groupValues[3]),
                )
                i++
            }
            else -> { paragraph += line.trim(); i++ }
        }
    }
    flushParagraph()
    return blocks
}

@Composable
private fun InlineStyledText(segs: List<InlineSeg>, style: TextStyle, checkedDone: Boolean = false) {
    val context = LocalContext.current
    val annotated = buildAnnotatedString {
        for (seg in segs) {
            val segStyle = SpanStyle(
                fontWeight = when (seg.kind) {
                    InlineKind.BOLD, InlineKind.BOLDITALIC -> FontWeight.Bold
                    else -> null
                },
                fontStyle = if (seg.kind == InlineKind.ITALIC || seg.kind == InlineKind.BOLDITALIC) {
                    FontStyle.Italic
                } else {
                    null
                },
                textDecoration = when {
                    seg.kind == InlineKind.STRIKE || (checkedDone && seg.kind == InlineKind.PLAIN) ->
                        TextDecoration.LineThrough
                    else -> null
                },
                fontFamily = if (seg.kind == InlineKind.CODE) FontFamily.Monospace else null,
                background = if (seg.kind == InlineKind.CODE) BgInput else Color.Unspecified,
                color = when (seg.kind) {
                    InlineKind.LINK, InlineKind.WIKI, InlineKind.TAG -> Accent
                    else -> if (checkedDone) TextMuted else Color.Unspecified
                },
            )
            val annotation = when (seg.kind) {
                InlineKind.LINK -> "URL" to (seg.url ?: "")
                InlineKind.WIKI -> "WIKI" to (seg.url ?: "")
                else -> null
            }
            if (annotation != null) pushStringAnnotation(annotation.first, annotation.second)
            withStyle(segStyle) { append(seg.text) }
            if (annotation != null) pop()
        }
    }
    val hasLinks = segs.any { it.kind == InlineKind.LINK || it.kind == InlineKind.WIKI }
    if (hasLinks) {
        ClickableText(
            text = annotated,
            style = style,
            onClick = { offset ->
                annotated.getStringAnnotations("URL", offset, offset).firstOrNull()?.let { ann ->
                    val url = ann.item
                    if (url.startsWith("http://") || url.startsWith("https://") || url.startsWith("mailto:")) {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
                // Wikilink tap-to-open is slice 3 (packet §7); slice 2 renders only.
            },
        )
    } else {
        Text(text = annotated, style = style)
    }
}

@Composable
private fun RenderedNotePreview(text: String) {
    val blocks = remember(text) { parsePreviewBlocks(text) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (block in blocks) {
            when (block) {
                is PreviewBlock.Heading -> {
                    val size = when (block.level) {
                        1 -> 24.sp; 2 -> 20.sp; 3 -> 17.sp; else -> 15.sp
                    }
                    InlineStyledText(
                        block.segs,
                        TextStyle(color = TextMain, fontFamily = FontFamily.Monospace,
                            fontSize = size, lineHeight = (size.value * 1.3f).sp, fontWeight = FontWeight.Bold),
                    )
                }
                is PreviewBlock.Paragraph ->
                    InlineStyledText(
                        block.segs,
                        TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 22.sp),
                    )
                is PreviewBlock.ListItem -> {
                    val done = block.checked == true
                    Row(modifier = Modifier.padding(start = (block.indent * 14).dp)) {
                        Text(
                            text = block.marker + " ",
                            color = if (block.checked != null) Accent else TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                        )
                        InlineStyledText(
                            block.segs,
                            TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp),
                            checkedDone = done,
                        )
                    }
                }
                is PreviewBlock.Quote -> {
                    Row {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(48.dp)
                                .background(Accent)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            block.lines.forEach { segs ->
                                InlineStyledText(
                                    segs,
                                    TextStyle(color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 14.sp, lineHeight = 20.sp),
                                )
                            }
                        }
                    }
                }
                is PreviewBlock.Code -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(BgPanel)
                            .padding(12.dp)
                    ) {
                        Text(
                            text = block.text,
                            color = TextMain,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
                PreviewBlock.Hr -> HorizontalDivider(color = BorderSubtle)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PageEditorScreen(
    page: NotePage,
    linkIndex: PageLinks.LinkIndex?,
    onOpenLinkedPage: (String) -> Unit,
    aiClient: AiClient,
    aiEnabled: Boolean,
    aiConfigured: Boolean,
    onToggleAi: () -> Unit,
    onSave: (String) -> Unit,
    awaitPendingSaves: suspend () -> Unit,
    onResolveAndSync: (String) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    syncEngine: SyncEngine,
    isPaired: Boolean,
    onRestored: (message: String, fetched: Boolean) -> Unit,
    onHistoryConflict: () -> Unit,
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
    var lastAcceptedSelStart by remember(page.path) { mutableIntStateOf(-1) }
    var lastAcceptedAtMs by remember(page.path) { mutableStateOf(0L) }
    var loadingAi by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showLinks by remember { mutableStateOf(false) }
    var previewOpen by remember(page.path) { mutableStateOf(false) }
    // Version history (packet S23 §3.2): sheet + restore-confirm state.
    var showHistory by remember(page.path) { mutableStateOf(false) }
    var historyLoading by remember(page.path) { mutableStateOf(false) }
    var historyVersions by remember(page.path) { mutableStateOf<List<PageVersion>>(emptyList()) }
    var historyMessage by remember(page.path) { mutableStateOf<String?>(null) }
    var pendingRestore by remember(page.path) { mutableStateOf<PageVersion?>(null) }
    var restoringVersionId by remember(page.path) { mutableStateOf<String?>(null) }
    var restoreInFlight by remember(page.path) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val editorFocusRequester = remember { FocusRequester() }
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

    // Sole clear site for the AI-accept undo binding (undoOrDismissSuggestion):
    // deliberately NOT folded into invalidateAi()/scheduleAi(), which run on
    // paths that must preserve a legal undo (packet S13 §4.7/4.8).
    fun clearLastAiAcceptBinding() {
        lastBeforeAiAccept = null
        lastAcceptedAfterText = null
        lastAcceptedSelStart = -1
        lastAcceptedAtMs = 0L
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
    // Flush-suppression holder (packet S23 §4.1): same rememberUpdatedState
    // pattern as above so once-registered lifecycle/back closures read live.
    val currentRestoreInFlight by rememberUpdatedState(restoreInFlight)

    fun flushSave(text: String = currentContent.text) {
        if (currentRestoreInFlight) return
        if (text != currentLastSavedText) {
            currentOnSave(text)
            lastSavedText = text
        }
    }

    // System back: preview returns to Edit first (two-step); otherwise
    // force-save, then pop to the list (which reloads+syncs).
    BackHandler {
        if (restoreInFlight) return@BackHandler
        if (previewOpen && !showDeleteConfirm && !showLinks) {
            previewOpen = false
        } else {
            flushSave(content.text)
            onBack()
        }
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

    // Debounced save for typing (and the safety net for programmatic text
    // changes): 600 ms after the text stops changing. onSave persists off the
    // UI thread; pause/back/dispose flush so nothing waits on this timer.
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
        lastAcceptedSelStart = rangeStart
        lastAcceptedAtMs = System.currentTimeMillis()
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
            // Capture before clearing (service L1111 discipline): decision is
            // computed at execution time (8s window re-check + freshness);
            // every binding-present outcome clears + invalidates, only UNDO rewrites.
            val capturedStart = lastAcceptedSelStart
            val decision = editorUndoDecision(
                beforeText = prev,
                afterText = lastAcceptedAfterText,
                acceptStart = capturedStart,
                acceptedAtMs = lastAcceptedAtMs,
                currentText = content.text,
                nowMs = System.currentTimeMillis(),
            )
            clearLastAiAcceptBinding()
            invalidateAi()
            aiStatusHint = null
            if (decision == EditorUndoDecision.UNDO) {
                content = TextFieldValue(
                    text = prev,
                    selection = TextRange(editorUndoCursor(prev, capturedStart)),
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

    // Canonical programmatic-edit funnel (mirrors acceptSuggestion's tail):
    // assign -> flushSave -> scheduleAi (generation bump stales any
    // in-flight suggestion). Refuses under an active IME composition,
    // exactly like accept; toolbar buttons are also disabled then.
    fun applyEditorEdit(newValue: TextFieldValue) {
        if (activeCompositionOf(content.composition) != null) return
        content = newValue
        flushSave(newValue.text)
        scheduleAi(newValue)
        editorFocusRequester.requestFocus()
    }

    fun clipboardUrlNow(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        val raw = runCatching { clip.getItemAt(0).coerceToText(context)?.toString() }.getOrNull()
        return normalizedClipboardUrl(raw)
    }

    fun fmtHistoryDate(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    fun fmtHistorySize(bytes: Long): String =
        if (bytes < 1024) "$bytes B" else "${Math.round(bytes / 1024.0)} KB"

    fun loadHistory() {
        scope.launch {
            historyLoading = true
            when (val o = syncEngine.listPageHistory(page.path)) {
                is HistoryOutcome.Ok -> { historyVersions = o.value; historyMessage = null }
                HistoryOutcome.Offline -> historyMessage = "Desktop unreachable — history needs your paired desktop."
                HistoryOutcome.Unpaired -> historyMessage = "Pair with desktop to browse version history."
                HistoryOutcome.Unauthorized -> historyMessage = "Device token revoked — re-pair with desktop."
                HistoryOutcome.NotFound -> historyMessage = "No history found for this page."
                is HistoryOutcome.Http -> historyMessage = "Desktop returned HTTP ${o.code}."
                is HistoryOutcome.Error -> historyMessage = o.message
                is HistoryOutcome.Conflict -> historyMessage = "Unexpected conflict — sync and retry."
            }
            historyLoading = false
        }
    }

    fun openHistory() {
        if (restoreInFlight || historyLoading) return
        showHistory = true
        historyMessage = null
        when {
            page.hasConflict -> historyMessage =
                "Resolve the sync conflict first — restore is blocked while this page has a conflict."
            !isPaired -> historyMessage =
                "Pair with desktop to browse version history. (History lives on desktop.)"
            else -> loadHistory()
        }
    }

    fun clearRestoreFlags() {
        restoreInFlight = false
        restoringVersionId = null
        pendingRestore = null
    }

    // Packet S23 §3.5/§4.2 exact ordering. Flag is cleared on EVERY non-Ok
    // outcome (B85-corrected semantics); on Ok it is intentionally NEVER
    // cleared — the parent disposes this editor with suppression held.
    fun confirmRestore(v: PageVersion) {
        if (restoreInFlight) return
        flushSave(content.text)
        restoreInFlight = true
        restoringVersionId = v.id
        historyMessage = null
        invalidateAi()
        scope.launch {
            // Drain queued saves first: a stale debounced write must never
            // land after the restored version is written to the DB.
            awaitPendingSaves()
            when (val o = syncEngine.restorePageVersion(page.path, v.id)) {
                is HistoryOutcome.Ok -> {
                    pendingRestore = null
                    onRestored(
                        if (o.value.fetched) "Restored ${fmtHistoryDate(v.updatedAtMs)}"
                        else "Restored on desktop — syncing to fetch it",
                        o.value.fetched,
                    )
                }
                is HistoryOutcome.Conflict -> {
                    clearRestoreFlags()
                    historyMessage =
                        "Desktop changed this page since your last sync — syncing… then reopen History and try again."
                    onHistoryConflict()
                }
                HistoryOutcome.NotFound -> {
                    clearRestoreFlags()
                    historyMessage =
                        "That version is gone (history is thinned and kept up to 30 days) — list refreshed."
                    loadHistory()
                }
                HistoryOutcome.Offline -> {
                    clearRestoreFlags()
                    historyMessage = "Desktop unreachable — history needs your paired desktop."
                }
                HistoryOutcome.Unauthorized -> {
                    clearRestoreFlags()
                    historyMessage = "Device token revoked — re-pair with desktop."
                }
                HistoryOutcome.Unpaired -> {
                    clearRestoreFlags()
                    historyMessage = "Pair with desktop to browse version history."
                }
                is HistoryOutcome.Http -> {
                    clearRestoreFlags()
                    historyMessage = "Desktop returned HTTP ${o.code}."
                }
                is HistoryOutcome.Error -> {
                    clearRestoreFlags()
                    historyMessage = o.message
                }
            }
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
            }, enabled = !restoreInFlight) {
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
            TextButton(onClick = { showLinks = true }, enabled = linkIndex != null) {
                Text("Links", color = if (linkIndex != null) Accent else TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
            TextButton(onClick = { openHistory() }, enabled = !restoreInFlight) {
                Text("History", color = if (restoreInFlight) TextMuted else Accent, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
            TextButton(onClick = { showDeleteConfirm = true }, enabled = !restoreInFlight) {
                Text("Del", color = Danger, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = BorderSubtle)

        // Edit|Preview segment (packet S4 slice 2). Hidden on conflict pages.
        // Entering preview flushes + invalidates AI (packet invariant); leaving
        // preview changes nothing (no flush, no scheduleAi).
        if (!page.hasConflict) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BgPanel.copy(alpha = 0.88f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MonoChip("Edit", selected = !previewOpen) { previewOpen = false }
                MonoChip("Preview", selected = previewOpen) {
                    if (!previewOpen) {
                        flushSave(content.text)
                        invalidateAi()
                        aiStatusHint = null
                        previewOpen = true
                    }
                }
            }
            HorizontalDivider(color = BorderSubtle)
        }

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

        if (page.deletedRemote) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF281F12))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Deleted on desktop — edited here",
                    color = Amber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        val showPreview = previewOpen && !page.hasConflict
        if (showPreview) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                RenderedNotePreview(content.text)
            }
        } else {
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
                enabled = !restoreInFlight,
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
                        // Persistence stays on the 600 ms debounce (plus
                        // pause/back/dispose flush); never write per keystroke.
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
                modifier = Modifier.focusRequester(editorFocusRequester).fillMaxSize(),
            )
        }
        }

        // Formatting toolbar (slice 1, Edit mode only): above the AI bar, rides above the IME.
        // Disabled while an IME composition is active — never replace the
        // value under a composition (applyEditorEdit re-checks too).
        val composing = activeCompositionOf(content.composition) != null
        if (!showPreview) {
        HorizontalDivider(color = BorderSubtle)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(BgPanel)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            EditorFormatButton("**", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleWrap(content, "**"))
            }
            EditorFormatButton("*", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleWrap(content, "*"))
            }
            EditorFormatButton("~~", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleWrap(content, "~~"))
            }
            EditorFormatButton("`", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleWrap(content, "`"))
            }
            EditorFormatButton("[]()", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorInsertMarkdownLink(content, clipboardUrlNow()))
            }
            EditorFormatButton("[[ ]]", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleWikilink(content))
            }
            EditorFormatButton("☑", enabled = !composing && !restoreInFlight) {
                applyEditorEdit(editorToggleTask(content))
            }
        }
        }

        // Inline AI suggestion bar above keyboard (Swipe → accept, Swipe ← undo/dismiss)
        if (aiConfigured && !showPreview) {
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
            // Undo label uses the same pure gate as execution (packet S13 §4.6);
            // execution-time re-check in undoOrDismissSuggestion() stays authoritative.
            val canUndoSuggestion = editorUndoDecision(
                lastBeforeAiAccept, lastAcceptedAfterText, lastAcceptedSelStart, lastAcceptedAtMs,
                content.text, System.currentTimeMillis(),
            ) == EditorUndoDecision.UNDO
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
                        canUndoSuggestion -> "← Swipe left to undo  ·  Tap to suggest"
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

    // Links sheet (packet S11 §4.3, AlertDialog fallback): outgoing links are
    // computed from LIVE editor text; backlinks from the pages snapshot index.
    val idx = linkIndex
    if (showLinks && idx != null) {
        val outgoing = remember(content.text, idx) {
            PageLinks.extractAndResolve(page, content.text, idx)
        }
        val backlinks = remember(idx) { PageLinks.backlinksFor(page.path, idx) }
        fun openLinked(path: String) {
            showLinks = false
            flushSave(content.text)
            onOpenLinkedPage(path)
        }
        AlertDialog(
            onDismissRequest = { showLinks = false },
            containerColor = BgPanel,
            title = { Text("Links", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (outgoing.isNotEmpty()) {
                        Text(
                            text = "OUTGOING LINKS (${outgoing.size})",
                            color = Accent,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        outgoing.forEach { link ->
                            val resolved = link.resolvedPath
                            if (resolved != null) {
                                Text(
                                    text = link.target,
                                    color = TextMain,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { openLinked(resolved) }
                                        .padding(vertical = 4.dp),
                                )
                            } else {
                                Text(
                                    text = "${link.target} — not found",
                                    color = TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            }
                        }
                    }
                    if (backlinks.isNotEmpty()) {
                        Text(
                            text = "BACKLINKS (${backlinks.size})",
                            color = Accent,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        backlinks.forEach { source ->
                            Text(
                                text = "${source.title}  ·  ${source.collection}  ·  ${formatRelativeTime(source.updatedAtMs)}",
                                color = TextMain,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openLinked(source.path) }
                                    .padding(vertical = 4.dp),
                            )
                        }
                    }
                    if (outgoing.isEmpty() && backlinks.isEmpty()) {
                        Text(
                            text = "No links found.",
                            color = TextMuted,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLinks = false }) {
                    Text("Close", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

    // Version history sheet (packet S23 §3.2; AlertDialog fallback pre-approved
    // there instead of ModalBottomSheet). Dismiss ignored while restoring.
    if (showHistory) {
        AlertDialog(
            onDismissRequest = { if (!restoreInFlight) showHistory = false },
            containerColor = BgPanel,
            title = {
                Column {
                    Text("Version history", color = TextMain, fontFamily = FontFamily.Monospace)
                    Text(page.path, color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (historyMessage != null) {
                        Text(
                            text = historyMessage!!,
                            color = Amber,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                        if (!page.hasConflict && isPaired && !historyLoading) {
                            TextButton(onClick = { loadHistory() }) {
                                Text("Retry", color = Accent, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                            }
                        }
                    }
                    when {
                        historyLoading -> {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Loading versions…",
                                    color = TextMuted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                        historyVersions.isEmpty() && historyMessage == null -> {
                            Text(
                                text = "No saved versions yet. Versions are kept when a page is " +
                                    "overwritten or deleted during sync. First creation saves none.",
                                color = TextMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                            )
                        }
                        historyVersions.isNotEmpty() -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                items(historyVersions, key = { it.id }) { v ->
                                    val inFlight = restoringVersionId == v.id
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !restoreInFlight) { pendingRestore = v }
                                            .padding(horizontal = 8.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = fmtHistoryDate(v.updatedAtMs),
                                                color = TextMain,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp,
                                            )
                                            Text(
                                                text = fmtHistorySize(v.sizeBytes),
                                                color = TextMuted,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 11.sp,
                                            )
                                        }
                                        Text(
                                            text = if (inFlight) "Restoring…" else "Restore",
                                            color = if (inFlight) TextMuted else Accent,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { if (!restoreInFlight) showHistory = false }) {
                    Text("Close", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

    // Restore confirm (packet S23 §3.3): substitutes for desktop tooltip preview
    // (no version-content endpoint exists). DeletedRemote pages recreate (§1.1b).
    pendingRestore?.let { v ->
        AlertDialog(
            onDismissRequest = { if (!restoreInFlight) pendingRestore = null },
            containerColor = BgPanel,
            title = { Text("Restore this version?", color = TextMain, fontFamily = FontFamily.Monospace) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${fmtHistoryDate(v.updatedAtMs)} · ${fmtHistorySize(v.sizeBytes)}",
                        color = TextMain,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
                    if (content.text != page.baseContent) {
                        Text(
                            text = "Your current text on this phone hasn't been synced. Restoring " +
                                "replaces it here — that unsynced text is discarded. (The desktop " +
                                "version is saved to history first, so restoring stays undoable.)",
                            color = Amber,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                    if (page.deletedRemote) {
                        Text(
                            text = "This page was deleted on desktop. Restoring recreates it.",
                            color = Amber,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                    Text(
                        text = "Restoring replaces the page on desktop with this version. " +
                            "The current desktop version is saved to history first.",
                        color = TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmRestore(v) },
                    enabled = !restoreInFlight,
                ) {
                    Text(
                        text = if (restoreInFlight) "Restoring…" else "Restore",
                        color = Danger,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { if (!restoreInFlight) pendingRestore = null }) {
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
    var showClearConfirm by remember { mutableStateOf(false) }
    val unpinnedCount = remember(refreshTick, localTick, showClearConfirm) {
        db.countUnpinnedVault()
    }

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
            TextButton(
                onClick = { showClearConfirm = true },
                enabled = unpinnedCount > 0,
            ) {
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

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = BgPanel,
            title = {
                Text(
                    "Clear typed vault?",
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                )
            },
            text = {
                Text(
                    text = if (unpinnedCount == 1) {
                        "Delete 1 unpinned entry? Pinned entries are kept."
                    } else {
                        "Delete $unpinnedCount unpinned entries? Pinned entries are kept."
                    },
                    color = TextMain,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    db.clearUnpinnedVault()
                    showClearConfirm = false
                    localTick++
                }) { Text("Clear", color = Danger, fontFamily = FontFamily.Monospace) }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel", color = TextMuted, fontFamily = FontFamily.Monospace)
                }
            }
        )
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
    aiBaseUrl: String,
    onAiBaseUrlChange: (String) -> Unit,
    aiApiKey: String,
    onAiApiKeyChange: (String) -> Unit,
    aiModel: String,
    onAiModelChange: (String) -> Unit,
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
    var fetchedModels by remember { mutableStateOf(aiClient.cachedModels(aiBaseUrl)) }
    var modelsStatus by remember { mutableStateOf("") }

    // Periodic (24 h) `/models` refresh: show the persisted cache at once,
    // refetch only when stale, then re-check on a timer while this screen
    // stays open. Manual `/models` still forces a fresh fetch.
    val modelBaseKey = aiBaseUrl.trim().trimEnd('/')
    val modelKeyReady = aiApiKey.isNotBlank() ||
        modelBaseKey.contains("localhost") || modelBaseKey.contains("127.0.0.1")
    LaunchedEffect(modelBaseKey, modelKeyReady) {
        if (!modelBaseKey.startsWith("http://") && !modelBaseKey.startsWith("https://")) {
            return@LaunchedEffect
        }
        while (true) {
            val cached = aiClient.cachedModels(modelBaseKey)
            if (cached.isNotEmpty()) fetchedModels = cached
            var nextDelayMs = 6 * 60 * 60 * 1000L
            if (modelKeyReady && aiClient.modelsCacheStale(modelBaseKey)) {
                delay(400)
                modelsStatus = "Refreshing models..."
                aiClient.fetchModels(aiBaseUrl, aiApiKey, force = false)
                    .onSuccess { list ->
                        fetchedModels = list
                        modelsStatus = "Loaded ${list.size} models"
                    }
                    .onFailure { err ->
                        modelsStatus = err.message ?: "Failed"
                        nextDelayMs = 15 * 60 * 1000L
                    }
            }
            delay(nextDelayMs)
        }
    }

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
                    MonoChip(label, selected = aiBaseUrl.trimEnd('/') == url) { onAiBaseUrlChange(url) }
                }
            }
            OutlinedTextField(
                value = aiBaseUrl,
                onValueChange = { onAiBaseUrlChange(it) },
                label = { Text("Base URL", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = aiApiKey,
                onValueChange = { onAiApiKeyChange(it) },
                label = { Text("API Key", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                singleLine = true,
                textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                colors = monoFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = aiModel,
                    onValueChange = { onAiModelChange(it) },
                    label = { Text("Model", fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    colors = monoFieldColors(),
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = {
                    scope.launch {
                        modelsStatus = "Fetching..."
                        aiClient.fetchModels(aiBaseUrl, aiApiKey, force = true)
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
                var modelQuery by remember { mutableStateOf("") }
                val filteredModels = remember(fetchedModels, modelQuery) {
                    if (modelQuery.isBlank()) fetchedModels
                    else fetchedModels.filter { it.contains(modelQuery.trim(), ignoreCase = true) }
                }
                OutlinedTextField(
                    value = modelQuery,
                    onValueChange = { modelQuery = it },
                    placeholder = { Text("Filter models…", color = TextMuted, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                    singleLine = true,
                    textStyle = TextStyle(color = TextMain, fontFamily = FontFamily.Monospace, fontSize = 12.sp),
                    colors = monoFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "${filteredModels.size} of ${fetchedModels.size} models",
                    color = TextMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    filteredModels.forEach { m ->
                        val selected = aiModel == m
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, if (selected) Accent else BorderSubtle)
                                .clickable { onAiModelChange(m) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = m,
                                color = if (selected) Accent else TextMain,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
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
                    // correct when apiKey/model/baseUrl/reasoning/context/enabled
                    // actually changed (unchanged saves keep the latch).
                    val prevEnabled = prefs.aiEnabled
                    val prevBaseUrl = prefs.aiBaseUrl
                    val prevApiKey = prefs.aiApiKey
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
                        aiApiKey != prevApiKey ||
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
