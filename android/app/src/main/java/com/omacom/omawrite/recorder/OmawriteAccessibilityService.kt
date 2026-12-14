package com.omacom.omawrite.recorder

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.omacom.omawrite.data.AiClient
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.TypedVaultEntry
import com.omacom.omawrite.sync.BackgroundSyncService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Works alongside Gboard (keeping 100% of Gboard's swipe typing, autocorrect & emoji):
 * 1. Records meaningful typed drafts & deleted text locally in SQLite (skips passwords).
 * 2. Renders a minimal floating pill (TYPE_ACCESSIBILITY_OVERLAY — no extra overlay permission)
 *    right above Gboard with natural gestures:
 *      - Tap or Swipe RIGHT -> accept AI suggestion
 *      - Swipe LEFT         -> undo last accepted AI suggestion (or dismiss)
 *      - Tap amber Restore  -> put deleted text right back
 *      - Tap Vault (⏱)      -> browse & 1-tap insert any past draft or deleted text
 *      - Tap AI On/AI Off   -> toggle AI suggestions right on the pill
 */
class OmawriteAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var db: OmawriteDb
    private lateinit var prefs: PrefsStore
    private lateinit var aiClient: AiClient
    private lateinit var recorder: MeaningfulTextRecorder
    private lateinit var windowManager: WindowManager

    private var overlayRoot: LinearLayout? = null
    private var pillRow: LinearLayout? = null
    private var vaultDrawer: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private var currentAppPkg: String = ""
    private var currentScreenTitle: String = ""
    private var activeFieldText: String = ""
    private var focusedNode: AccessibilityNodeInfo? = null

    /**
     * fieldId v2 (package|windowId|viewIdResourceName|className|screenTitle)
     * of the field last observed here. Updated only AFTER recorder calls, so
     * a switch-flush deletion from the old field is never bound to the new one.
     */
    private var currentFieldId: String = ""

    /**
     * Packages that must never be recorded or shown a pill: exact matches in
     * [PrefsStore.vaultExcludedPackages], or substrings of the lowercase
     * package name — banking, OTP, password managers/vaults. Checked before
     * any recorder/pill work, like passwords.
     */
    private val excludedPackageFragments =
        listOf("bank", "otp", "pass", "password", "vault", "keepass", "bitwarden")

    private var currentAiSuggestion: String = ""
    private var loadingAi: Boolean = false
    private var lastDeletedSnippet: String = ""

    /** Field the pending restore snippet came from; restore is bound to it. */
    private var lastDeletedFieldId: String = ""
    private var lastAcceptedBeforeText: String? = null
    private var lastAcceptedAfterText: String? = null

    /** Field the last accepted AI suggestion landed in; undo is bound to it. */
    private var lastAcceptedFieldId: String = ""
    private var lastAcceptedAtMs: Long = 0L

    private var drawerExpanded: Boolean = false
    private var drawerDeletedOnly: Boolean = false
    private var aiJob: Job? = null
    private val hideOverlayRunnable = Runnable { setOverlayVisible(false) }
    private val flushRunnable = Runnable {
        if (::recorder.isInitialized) recorder.flush(System.currentTimeMillis())
    }

    private fun scheduleRecorderFlush() {
        mainHandler.removeCallbacks(flushRunnable)
        mainHandler.postDelayed(flushRunnable, 1400L)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        db = OmawriteDb.get(this)
        prefs = PrefsStore(this)
        aiClient = AiClient(prefs)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        recorder = MeaningfulTextRecorder(
            sink = object : VaultSink {
                override fun onTextSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    db.insertTextSnapshot(sessionKey, appPackage, appLabel, screenTitle, text, timestampMs)
                }

                override fun onDeletedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    deletedText: String,
                    timestampMs: Long,
                ) {
                    db.insertDeletedSnapshot(sessionKey, appPackage, appLabel, screenTitle, deletedText, timestampMs)
                }

                override fun onClearedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    clearedText: String,
                    timestampMs: Long,
                ) {
                    // Cleared/sent text is vaulted as CLEARED only — it never
                    // reaches onRecoverableDelete, so it is never offered for
                    // restore into whatever field happens to be focused.
                    db.insertClearedSnapshot(sessionKey, appPackage, appLabel, screenTitle, clearedText, timestampMs)
                }
            },
            onRecoverableDelete = { deleted, deletedFieldId ->
                mainHandler.post {
                    // Bind the snippet to the fieldId the recorder captured
                    // at emit time (a switch-flush passes the OLD field's id,
                    // before the recorder switches). Empty ids never arm a
                    // restore, and if the service has already moved on to a
                    // different field by the time this runs, the deletion
                    // belongs to the previous field — drop it rather than
                    // offering a dead/misbound Restore chip here.
                    if (deletedFieldId.isNotEmpty() && deletedFieldId == currentFieldId) {
                        lastDeletedSnippet = deleted
                        lastDeletedFieldId = deletedFieldId
                        refreshPillUi()
                        showOverlayTemporarily()
                    }
                }
            }
        )

        setupOverlayView()
        BackgroundSyncService.ensureRunning(this)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(flushRunnable)
        aiJob?.cancel()
        if (::recorder.isInitialized) recorder.flush(System.currentTimeMillis())
        removeOverlayView()
        scope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {
        if (::recorder.isInitialized) recorder.flush(System.currentTimeMillis())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::recorder.isInitialized) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank()) return
        if (pkg == packageName) {
            // Opening Notesmax itself: flush pending bursts/deletions so the
            // Vault tab is up to date the moment the user looks at it.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                mainHandler.removeCallbacks(flushRunnable)
                recorder.flush(System.currentTimeMillis())
            }
            return
        }

        if (isExcludedPackage(pkg)) {
            // Banking / OTP / password-manager apps: no recording, no pill,
            // exactly like password fields. Recorder state for the previous
            // (non-excluded) field is left untouched and flushes via the
            // already-scheduled flush or the next field switch.
            setOverlayVisible(false)
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val title = event.text?.firstOrNull()?.toString()?.trim().orEmpty()
                val newTitle = title.take(64)
                val titleChanged = newTitle.isNotBlank() && newTitle != currentScreenTitle
                if (titleChanged) currentScreenTitle = newTitle
                val pkgChanged = pkg != currentAppPkg
                if (pkgChanged) {
                    currentAppPkg = pkg
                    drawerExpanded = false
                    setOverlayVisible(false)
                }
                if (pkgChanged || titleChanged) {
                    // Field ids embed package + screen title, so a package or
                    // screen-title change is a different field context: a
                    // restore snippet or AI-undo binding from the previous
                    // app/screen must not survive into this one.
                    currentFieldId = ""
                    clearDeletedBinding()
                    clearUndoBinding()
                    currentAiSuggestion = ""
                    aiJob?.cancel()
                    if (!pkgChanged) refreshPillUi()
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val src = event.source ?: return
                if (src.isEditable && (src.isPassword || event.isPassword)) {
                    // Editable password field focused: notify the recorder
                    // (flushes + resets, records nothing), clear bindings,
                    // and hide the pill.
                    val now = System.currentTimeMillis()
                    val passwordFieldId = computeFieldId(pkg, src)
                    val label = resolveAppLabel(pkg)
                    recorder.onContextChanged(
                        newAppPackage = pkg,
                        newAppLabel = label,
                        newScreenTitle = currentScreenTitle.ifBlank { label },
                        nowMs = now,
                        isPassword = true,
                        fieldId = passwordFieldId,
                    )
                    // Service field id updates only AFTER the recorder call.
                    currentFieldId = passwordFieldId
                    currentAppPkg = pkg
                    focusedNode = src
                    activeFieldText = ""
                    currentAiSuggestion = ""
                    loadingAi = false
                    aiJob?.cancel()
                    clearDeletedBinding()
                    clearUndoBinding()
                    setOverlayVisible(false)
                } else if (src.isEditable) {
                    val now = System.currentTimeMillis()
                    val newFieldId = computeFieldId(pkg, src)
                    val previousFieldId = currentFieldId
                    // Recorder flushes + resets field state only when the
                    // field actually changed (same-field refocus keeps its
                    // baseline; its pending burst flushes on schedule).
                    val label = resolveAppLabel(pkg)
                    recorder.onContextChanged(
                        newAppPackage = pkg,
                        newAppLabel = label,
                        newScreenTitle = currentScreenTitle.ifBlank { label },
                        nowMs = now,
                        fieldId = newFieldId,
                    )
                    // Update the service field id only AFTER the recorder
                    // call, so a switch-flush deletion from the old field is
                    // bound to the old field, never pre-bound to this one.
                    currentFieldId = newFieldId
                    if (previousFieldId.isNotEmpty() && newFieldId != previousFieldId) {
                        // Focus moved to a different field: any pending
                        // restore snippet belongs to the old field — drop it.
                        clearDeletedBinding()
                    }
                    focusedNode = src
                    currentAppPkg = pkg
                    activeFieldText = readNodeText(src)
                    if (prefs.floatingPillEnabled) {
                        refreshPillUi()
                        setOverlayVisible(true)
                    }
                } else {
                    // User tapped outside editable fields
                    mainHandler.postDelayed(hideOverlayRunnable, 1200L)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Some apps fire only content-changed (no text-changed) when
                // their text changes; sample the focused field so nothing is missed.
                runCatching {
                val node = focusedNode
                if (node != null && node.isEditable && !node.isPassword) {
                    // The cached node may be stale; refresh before reading so
                    // we never diff/sample outdated text.
                    node.refresh()
                    val text = readNodeText(node)
                    if (text != activeFieldText) {
                        activeFieldText = text
                        val fieldId = computeFieldId(pkg, node)
                        val previousFieldId = currentFieldId
                        val label = resolveAppLabel(pkg)
                        recorder.onFieldTextObserved(
                            newAppPackage = pkg,
                            newAppLabel = label,
                            newScreenTitle = currentScreenTitle.ifBlank { label },
                            currentText = text,
                            nowMs = System.currentTimeMillis(),
                            isPassword = node.isPassword,
                            fieldId = fieldId,
                        )
                        // Service field id updates only AFTER the recorder call.
                        currentFieldId = fieldId
                        if (previousFieldId.isNotEmpty() && fieldId != previousFieldId) {
                            clearDeletedBinding()
                        }
                        scheduleRecorderFlush()
                    }
                }
                }
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = event.source
                val isPwd = event.isPassword || (src?.isPassword == true)
                if (isPwd) {
                    // Notify the recorder (it flushes + resets field state
                    // and records nothing) instead of silently returning, so
                    // a previous field's baseline can't bleed into this one.
                    // The password text itself is never passed along.
                    val passwordFieldId = computeFieldId(pkg, src)
                    val label = resolveAppLabel(pkg)
                    recorder.onFieldTextObserved(
                        newAppPackage = pkg,
                        newAppLabel = label,
                        newScreenTitle = currentScreenTitle.ifBlank { label },
                        currentText = "",
                        nowMs = System.currentTimeMillis(),
                        isPassword = isPwd,
                        fieldId = passwordFieldId,
                    )
                    // Service field id updates only AFTER the recorder call.
                    currentFieldId = passwordFieldId
                    clearDeletedBinding()
                    clearUndoBinding()
                    setOverlayVisible(false)
                    return
                }
                if (src != null && src.isEditable) {
                    focusedNode = src
                }
                val text = src?.let { readNodeText(it) } ?: event.text?.joinToString("") ?: return
                activeFieldText = text
                currentAppPkg = pkg
                val fieldId = computeFieldId(pkg, src)
                val previousFieldId = currentFieldId

                val label = resolveAppLabel(pkg)
                val screen = currentScreenTitle.ifBlank { label }
                recorder.onFieldTextObserved(
                    newAppPackage = pkg,
                    newAppLabel = label,
                    newScreenTitle = screen,
                    currentText = text,
                    nowMs = System.currentTimeMillis(),
                    isPassword = isPwd,
                    fieldId = fieldId,
                )
                // Service field id updates only AFTER the recorder call, so a
                // switch-flush deletion is bound to the old field (captured
                // by the recorder at emit time), not pre-bound to this one.
                // An empty id (null-node fallback) clears it: empty never
                // matches a bound snippet.
                currentFieldId = fieldId
                if (previousFieldId.isNotEmpty() && fieldId != previousFieldId) {
                    clearDeletedBinding()
                }
                scheduleRecorderFlush()

                // Clear undo record if user moved on and edited text differently
                if (lastAcceptedAfterText != null && text != lastAcceptedAfterText) {
                    lastAcceptedBeforeText = null
                    lastAcceptedAfterText = null
                    lastAcceptedFieldId = ""
                }

                if (prefs.floatingPillEnabled) {
                    mainHandler.removeCallbacks(hideOverlayRunnable)
                    setOverlayVisible(true)
                    scheduleAiSuggestion(text, immediate = false)
                }
            }
        }
    }

    private fun setupOverlayView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8141414"))
                setStroke(1, Color.parseColor("#333333"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }

        val barScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        barScroll.addView(row)
        root.addView(barScroll)

        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, dp(2))
        }
        root.addView(drawer)

        val defaultY = prefs.pillYOffsetPx.takeIf { it >= 0 } ?: dp(310)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = defaultY
        }

        overlayRoot = root
        pillRow = row
        vaultDrawer = drawer
        overlayParams = params

        runCatching { windowManager.addView(root, params) }
        refreshPillUi()
    }

    private fun removeOverlayView() {
        overlayRoot?.let { runCatching { windowManager.removeView(it) } }
        overlayRoot = null
    }

    private fun setOverlayVisible(visible: Boolean) {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        overlayRoot?.visibility = if (visible && prefs.floatingPillEnabled) View.VISIBLE else View.GONE
        if (!visible) {
            drawerExpanded = false
            vaultDrawer?.visibility = View.GONE
        }
    }

    private fun showOverlayTemporarily() {
        if (!prefs.floatingPillEnabled) return
        setOverlayVisible(true)
        mainHandler.removeCallbacks(hideOverlayRunnable)
        mainHandler.postDelayed(hideOverlayRunnable, 12_000L)
    }

    private fun clearDeletedBinding() {
        lastDeletedSnippet = ""
        lastDeletedFieldId = ""
    }

    private fun clearUndoBinding() {
        lastAcceptedBeforeText = null
        lastAcceptedAfterText = null
        lastAcceptedFieldId = ""
        lastAcceptedAtMs = 0L
    }

    private fun canUndoAiAccept(): Boolean {
        return lastAcceptedBeforeText != null &&
            lastAcceptedFieldId.isNotEmpty() &&
            lastAcceptedFieldId == currentFieldId &&
            (System.currentTimeMillis() - lastAcceptedAtMs) <= 8_000L
    }

    private fun refreshPillUi() {
        val row = pillRow ?: return
        row.removeAllViews()

        // 1. Vertical drag grip so user can park pill cleanly above Gboard
        row.addView(makeDragHandle())

        // 2. Main AI / Undo gesture chip (Tap or Swipe → to accept, Swipe ← to undo/dismiss)
        if (prefs.isAiConfigured) {
            val aiLabel = when {
                currentAiSuggestion.isNotBlank() -> {
                    val preview = currentAiSuggestion.take(28) + if (currentAiSuggestion.length > 28) "…" else ""
                    "✦ $preview →"
                }
                canUndoAiAccept() -> "← Swipe left to undo"
                loadingAi -> "✦ …"
                else -> "✦ AI"
            }
            val aiBg = when {
                currentAiSuggestion.isNotBlank() -> "#183047"
                canUndoAiAccept() -> "#252525"
                else -> "#1C1C1C"
            }
            val aiBorder = if (currentAiSuggestion.isNotBlank()) "#428BCA" else "#353535"
            val aiTextColor = if (currentAiSuggestion.isNotBlank()) "#EAF4FF" else "#A8BACD"

            row.addView(
                makeGestureChip(
                    text = aiLabel,
                    bgHex = aiBg,
                    borderHex = aiBorder,
                    textHex = aiTextColor,
                    onTap = {
                        if (currentAiSuggestion.isNotBlank()) {
                            acceptAiSuggestion()
                        } else {
                            scheduleAiSuggestion(activeFieldText, immediate = true)
                        }
                    },
                    onSwipeRight = {
                        if (currentAiSuggestion.isNotBlank()) {
                            acceptAiSuggestion()
                        }
                    },
                    onSwipeLeft = {
                        when {
                            canUndoAiAccept() -> undoLastAiAccept()
                            currentAiSuggestion.isNotBlank() -> {
                                currentAiSuggestion = ""
                                refreshPillUi()
                            }
                            lastDeletedSnippet.isNotBlank() -> restoreLastDeleted()
                        }
                    }
                )
            )
        }

        // 2b. Near AI on/off toggle (only when a provider is set up)
        if (prefs.isAiConfigurable) {
            val on = prefs.aiEnabled
            row.addView(
                makeSimpleChip(
                    text = if (on) "AI On" else "AI Off",
                    bgHex = if (on) "#183047" else "#1C1C1C",
                    borderHex = if (on) "#428BCA" else "#353535",
                    textHex = if (on) "#EAF4FF" else "#8E9095",
                ) {
                    prefs.aiEnabled = !on
                    if (!prefs.aiEnabled) {
                        aiJob?.cancel()
                        currentAiSuggestion = ""
                        loadingAi = false
                        refreshPillUi()
                    } else {
                        refreshPillUi()
                        scheduleAiSuggestion(activeFieldText, immediate = false)
                    }
                }
            )
        }

        // 3. 1-tap amber Restore Deleted pill whenever text was recently deleted
        if (lastDeletedSnippet.isNotBlank()) {
            val preview = lastDeletedSnippet.replace("\n", " ").take(18) +
                if (lastDeletedSnippet.length > 18) "…" else ""
            row.addView(
                makeSimpleChip(
                    text = "↩ $preview",
                    bgHex = "#2A2012",
                    borderHex = "#D99B26",
                    textHex = "#F5C469",
                ) {
                    restoreLastDeleted()
                }
            )
        }

        // 4. Vault drawer toggle
        row.addView(
            makeSimpleChip(
                text = if (drawerExpanded) "✕" else "⏱",
                bgHex = if (drawerExpanded) "#428BCA" else "#1C1C1C",
                borderHex = if (drawerExpanded) "#428BCA" else "#353535",
                textHex = if (drawerExpanded) "#FFFFFF" else "#D0D0D0",
            ) {
                drawerExpanded = !drawerExpanded
                vaultDrawer?.visibility = if (drawerExpanded) View.VISIBLE else View.GONE
                if (drawerExpanded) rebuildVaultDrawer()
                refreshPillUi()
            }
        )

        // 5. Hide pill button
        row.addView(
            makeSimpleChip(
                text = "⌄",
                bgHex = "#171717",
                borderHex = "#2C2C2C",
                textHex = "#8E9095",
            ) {
                setOverlayVisible(false)
            }
        )
    }

    private fun rebuildVaultDrawer() {
        val drawer = vaultDrawer ?: return
        drawer.removeAllViews()

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        filterRow.addView(
            makeSimpleChip(
                text = "All",
                bgHex = if (!drawerDeletedOnly) "#428BCA" else "#1C1C1C",
                borderHex = if (!drawerDeletedOnly) "#428BCA" else "#353535",
                textHex = if (!drawerDeletedOnly) "#FFFFFF" else "#CCCCCC",
            ) {
                drawerDeletedOnly = false
                rebuildVaultDrawer()
            }
        )
        filterRow.addView(
            makeSimpleChip(
                text = "Deleted",
                bgHex = if (drawerDeletedOnly) "#D99B26" else "#1C1C1C",
                borderHex = if (drawerDeletedOnly) "#D99B26" else "#353535",
                textHex = if (drawerDeletedOnly) "#101010" else "#F5C469",
            ) {
                drawerDeletedOnly = true
                rebuildVaultDrawer()
            }
        )
        drawer.addView(filterRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(310), dp(190))
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val entries = db.listVaultEntries(
            kindFilter = if (drawerDeletedOnly) TypedVaultEntry.KIND_DELETED else null,
            limit = 25,
        )
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No recorded snippets yet."
                setTextColor(Color.parseColor("#888888"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(16), dp(8), dp(16))
            })
        } else {
            for (entry in entries) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (entry.isDeleted) "#231B11" else "#1B1B1B"))
                        setStroke(1, Color.parseColor(if (entry.isDeleted) "#7A571D" else "#2F2F2F"))
                        cornerRadius = dp(6).toFloat()
                    }
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        appendIntoFocusedField(entry.text)
                        drawerExpanded = false
                        vaultDrawer?.visibility = View.GONE
                        refreshPillUi()
                    }
                }
                val meta = TextView(this).apply {
                    val kindPrefix = when {
                        entry.isDeleted -> "DELETED · "
                        entry.isCleared -> "CLEARED · "
                        else -> ""
                    }
                    text = "$kindPrefix${entry.appLabel}"
                    setTextColor(Color.parseColor(if (entry.isDeleted) "#F5C469" else "#8E9095"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = Typeface.MONOSPACE
                    maxLines = 1
                }
                val body = TextView(this).apply {
                    text = entry.text
                    setTextColor(Color.parseColor("#EEEEEE"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                card.addView(meta)
                card.addView(body)
                list.addView(card)
            }
        }
        scroll.addView(list)
        drawer.addView(scroll)
    }

    private fun scheduleAiSuggestion(textSnapshot: String, immediate: Boolean) {
        aiJob?.cancel()
        currentAiSuggestion = ""
        if (!prefs.isAiConfigured || textSnapshot.count { !it.isWhitespace() } < 3) {
            loadingAi = false
            refreshPillUi()
            return
        }
        aiJob = scope.launch {
            if (!immediate) delay(480L)
            loadingAi = true
            refreshPillUi()
            val suggestion = aiClient.suggest(textSnapshot, "")
            loadingAi = false
            if (textSnapshot == activeFieldText && suggestion.isNotBlank()) {
                currentAiSuggestion = suggestion
            }
            refreshPillUi()
        }
    }

    private fun acceptAiSuggestion() {
        val chunk = currentAiSuggestion
        if (chunk.isBlank()) return
        val before = activeFieldText
        currentAiSuggestion = ""
        if (appendIntoFocusedField(chunk)) {
            lastAcceptedBeforeText = before
            lastAcceptedAfterText = activeFieldText
            lastAcceptedFieldId = currentFieldId
            lastAcceptedAtMs = System.currentTimeMillis()
            refreshPillUi()
            scheduleAiSuggestion(activeFieldText, immediate = false)
        }
    }

    private fun undoLastAiAccept() {
        val prev = lastAcceptedBeforeText ?: return
        // Empty bound ids never match ("" == "" must not pass anywhere).
        val fieldMatches = lastAcceptedFieldId.isNotEmpty() && currentFieldId == lastAcceptedFieldId
        clearUndoBinding()
        currentAiSuggestion = ""
        aiJob?.cancel()
        // Undo is bound to the field the suggestion was accepted into:
        // in any other field it no-ops (record already cleared above)
        // instead of rewriting unrelated text.
        if (!fieldMatches) {
            refreshPillUi()
            return
        }
        setFocusedFieldText(prev)
        refreshPillUi()
    }

    private fun restoreLastDeleted() {
        val snippet = lastDeletedSnippet
        if (snippet.isBlank()) return
        lastDeletedSnippet = ""
        // Empty bound ids never match ("" == "" must not pass anywhere).
        val fieldMatches = lastDeletedFieldId.isNotEmpty() && currentFieldId == lastDeletedFieldId
        lastDeletedFieldId = ""
        if (!fieldMatches) {
            // Snippet came from a different field/app than the one now
            // focused — dismiss it rather than pasting across contexts.
            refreshPillUi()
            return
        }
        appendIntoFocusedField(snippet)
        refreshPillUi()
    }

    private fun appendIntoFocusedField(addition: String): Boolean {
        val node = findActiveEditableNode() ?: return false
        val current = readNodeText(node)
        val combined = current + addition
        if (setNodeText(node, combined)) {
            activeFieldText = combined
            return true
        }
        // Fallback for custom WebViews: copy addition & perform ACTION_PASTE
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Omawrite", addition))
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (pasted) activeFieldText = combined
        return pasted
    }

    private fun setFocusedFieldText(newText: String): Boolean {
        val node = findActiveEditableNode() ?: return false
        if (setNodeText(node, newText)) {
            activeFieldText = newText
            return true
        }
        return false
    }

    private fun setNodeText(node: AccessibilityNodeInfo, fullText: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fullText)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, fullText.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, fullText.length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        }
        return ok
    }

    private fun findActiveEditableNode(): AccessibilityNodeInfo? {
        val live = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (live != null && live.isEditable && !live.isPassword) {
            focusedNode = live
            return live
        }
        val cached = focusedNode
        if (cached != null && cached.refresh() && cached.isEditable && !cached.isPassword) {
            return cached
        }
        return null
    }

    private fun readNodeText(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString().orEmpty()
        // Ignore placeholder hint text reported as node.text on empty fields
        val hint = node.hintText?.toString().orEmpty()
        if (t.isNotEmpty() && t == hint && node.isShowingHintText) return ""
        return t
    }

    private fun makeDragHandle(): View {
        var initialY = 0
        var initialTouchY = 0f
        return TextView(this).apply {
            text = "⋮"
            setTextColor(Color.parseColor("#6E7075"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnTouchListener { _, event ->
                val params = overlayParams ?: return@setOnTouchListener false
                val root = overlayRoot ?: return@setOnTouchListener false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialY = params.y
                        initialTouchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val deltaY = (initialTouchY - event.rawY).toInt()
                        params.y = (initialY + deltaY).coerceIn(dp(40), dp(720))
                        runCatching { windowManager.updateViewLayout(root, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        prefs.pillYOffsetPx = params.y
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun makeGestureChip(
        text: String,
        bgHex: String,
        borderHex: String,
        textHex: String,
        onTap: () -> Unit,
        onSwipeRight: () -> Unit,
        onSwipeLeft: () -> Unit,
    ): View {
        var startX = 0f
        var startY = 0f
        val threshold = dp(34).toFloat()

        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                setStroke(1, Color.parseColor(borderHex))
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }

            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX
                        startY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.rawX - startX
                        val dy = event.rawY - startY
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        when {
                            dx > threshold && abs(dx) > abs(dy) * 1.4f -> onSwipeRight()
                            dx < -threshold && abs(dx) > abs(dy) * 1.4f -> onSwipeLeft()
                            abs(dx) < dp(14) && abs(dy) < dp(14) -> onTap()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun makeSimpleChip(
        text: String,
        bgHex: String,
        borderHex: String,
        textHex: String,
        onClick: () -> Unit,
    ): View = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor(textHex))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.MONOSPACE
        maxLines = 1
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            setStroke(1, Color.parseColor(borderHex))
            cornerRadius = dp(8).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(6) }
        setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onClick()
        }
    }

    private fun isExcludedPackage(pkg: String): Boolean {
        // Exact-match layer from prefs (lead UI wiring: see PrefsStore
        // vaultExcludedPackages), on top of the default substring tokens.
        if (::prefs.isInitialized && pkg.lowercase() in prefs.vaultExcludedPackages) return true
        val lower = pkg.lowercase()
        return excludedPackageFragments.any { lower.contains(it) }
    }

    /**
     * Stable field identity v2:
     * `package|windowId|viewIdResourceName|className|screenTitle`.
     * Deliberately no screen bounds: keyboard resize/scroll moves a box
     * without changing the field, so bounds split one field into many.
     * Screen title separates the same compose box in different
     * chats/screens of the same app and window. A null node (event-text
     * fallback) yields "" — an unknown field the recorder treats
     * fail-closed (no diffing against the previous field's text).
     */
    private fun computeFieldId(pkg: String, node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        return listOf(
            pkg,
            node.windowId.toString(),
            node.viewIdResourceName.orEmpty(),
            node.className?.toString().orEmpty(),
            currentScreenTitle,
        ).joinToString("|")
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg.substringAfterLast('.'))

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
