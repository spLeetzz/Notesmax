package com.omacom.omawrite.recorder

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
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
import java.util.concurrent.Executors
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
    // Vault inserts run off the main handler on one FIFO thread (keeps typing
    // smooth while preserving insertion order).
    private val vaultIo = Executors.newSingleThreadExecutor { r ->
        Thread(r, "notesmax-vault-io").apply { isDaemon = true }
    }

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

    /**
     * FINAL AI suggestion text for the current generation. Only this state
     * is acceptable (tap/swipe); streamed partials live in
     * [currentAiPreview] and are preview-only.
     */
    private var currentAiSuggestion: String = ""

    /** Live streamed partial for the current generation (preview only, never acceptable). */
    private var currentAiPreview: String = ""

    private var loadingAi: Boolean = false

    /**
     * Transient status hint shown in the gesture chip (pill mirror of the
     * editor's aiStatusHint). Set on tap-on-preview; expires after
     * [AI_STATUS_HINT_MS] unless final/cancel/new-request clears it first.
     */
    private var aiStatusHint: String? = null
    private var aiStatusHintUntilMs: Long = 0L

    /**
     * Monotonic AI request generation. Every new request (and every cancel)
     * increments it; callbacks captured with an older generation — streamed
     * partials posted to [mainHandler], final results, completion handlers —
     * token-check against it inside the handler/continuation and drop
     * themselves when stale. This closes cancel+relaunch-at-same-text races
     * that a plain text-equality check cannot distinguish.
     */
    @Volatile
    private var aiGeneration: Long = 0L

    /** Generation that produced [currentAiSuggestion]; accept requires it == [aiGeneration]. */
    private var aiFinalGeneration: Long = -1L

    /** Request-time binding for the pending suggestion: field + full selection snapshot. */
    private var aiSuggestionFieldId: String = ""
    private var aiSuggestionSelStart: Int = -1
    private var aiSuggestionSelEnd: Int = -1

    private var lastDeletedSnippet: String = ""

    /** Field the pending restore snippet came from; restore is bound to it. */
    private var lastDeletedFieldId: String = ""
    private var lastAcceptedBeforeText: String? = null
    private var lastAcceptedAfterText: String? = null

    /**
     * Range of the accepted insertion inside [lastAcceptedAfterText], in
     * after-text coordinates ([lastAcceptedSelStart] is the request-time
     * caret, [lastAcceptedSelEnd] = caret + inserted length). Undo prefers
     * an inverse splice of exactly this range. -1 = unknown (whole-field
     * fallback).
     */
    private var lastAcceptedSelStart: Int = -1
    private var lastAcceptedSelEnd: Int = -1

    /** Field the last accepted AI suggestion landed in; undo is bound to it. */
    private var lastAcceptedFieldId: String = ""
    private var lastAcceptedAtMs: Long = 0L

    /** Vault entry id armed for cross-package two-tap confirm (-1 = none). */
    private var armedDrawerEntryId: Long = -1L

    /**
     * Prior primary clip captured before a paste-fallback write, awaiting
     * restore once the target app has consumed the paste. Null text = no
     * paste restore pending.
     */
    private var pendingPasteRestoreClip: ClipData? = null
    private var pendingPasteRestoreText: String = ""
    private var lastClipPushAttemptMs: Long = 0L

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

    /** Queues a vault insert off the main thread; drops silently after shutdown. */
    private fun postVault(block: () -> Unit) {
        runCatching { vaultIo.execute(block) }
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
                    postVault {
                        db.insertTextSnapshot(sessionKey, appPackage, appLabel, screenTitle, text, timestampMs)
                    }
                }

                override fun onDeletedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    deletedText: String,
                    timestampMs: Long,
                ) {
                    postVault {
                        db.insertDeletedSnapshot(sessionKey, appPackage, appLabel, screenTitle, deletedText, timestampMs)
                    }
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
                    postVault {
                        db.insertClearedSnapshot(sessionKey, appPackage, appLabel, screenTitle, clearedText, timestampMs)
                    }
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
        // Invalidate any queued partial handlers before cancelling.
        aiGeneration++
        aiJob?.cancel()
        if (::recorder.isInitialized) recorder.flush(System.currentTimeMillis())
        vaultIo.shutdown()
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
                val pkgChanged = pkg != currentAppPkg
                if (pkgChanged) {
                    currentAppPkg = pkg
                    // The previous app's screen title is meaningless here and
                    // must not leak into the new app's field ids (the same
                    // title string in two apps is not the same screen).
                    currentScreenTitle = ""
                    drawerExpanded = false
                    setOverlayVisible(false)
                }
                val titleChanged = newTitle.isNotBlank() && newTitle != currentScreenTitle
                if (titleChanged) currentScreenTitle = newTitle
                if (pkgChanged || titleChanged) {
                    // Field ids embed package + screen title, so a package or
                    // screen-title change is a different field context: a
                    // restore snippet or AI-undo binding from the previous
                    // app/screen must not survive into this one.
                    currentFieldId = ""
                    clearDeletedBinding()
                    clearUndoBinding()
                    cancelAiRequest()
                    if (!pkgChanged) refreshPillUi()
                }
            }

            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                val src = event.source ?: resolveEditableNode(null) ?: return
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
                    cancelAiRequest()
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
                        // Unknown selection (null) refuses auto-suggest inside.
                        scheduleAiSuggestion(
                            activeFieldText,
                            knownSelectionRange(src, activeFieldText.length),
                            newFieldId,
                            immediate = false,
                        )
                    }
                } else {
                    // User tapped outside editable fields
                    mainHandler.postDelayed(hideOverlayRunnable, 1200L)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                // Some apps (Compose, Flutter, WebView) fire only
                // content-changed / selection-changed events, sometimes with a
                // null source, when their text changes; sample the focused
                // field (cached → live input focus) so nothing is missed.
                sampleFocusedEditableField(pkg)
            }

            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = event.source
                val node = resolveEditableNode(src)
                val isPwd = event.isPassword || (src?.isPassword == true) || (node?.isPassword == true)
                if (isPwd) {
                    // Notify the recorder (it flushes + resets field state
                    // and records nothing) instead of silently returning, so
                    // a previous field's baseline can't bleed into this one.
                    // The password text itself is never passed along.
                    val passwordFieldId = computeFieldId(pkg, node ?: src)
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
                if (node != null) {
                    focusedNode = node
                }
                val fallbackText = event.text?.joinToString("").orEmpty()
                val nodeText = node?.let { readNodeText(it) }
                val text = when {
                    !nodeText.isNullOrEmpty() -> nodeText
                    fallbackText.isNotEmpty() -> fallbackText
                    nodeText != null -> nodeText
                    else -> fallbackText
                }
                activeFieldText = text
                currentAppPkg = pkg
                val fieldId = computeFieldId(pkg, node ?: src)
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

                val now = System.currentTimeMillis()
                if (now - lastClipPushAttemptMs > 5000) {
                    lastClipPushAttemptMs = now
                    BackgroundSyncService.pushClipboardNow(this)
                }

                // Clear undo record if user moved on and edited text differently
                if (lastAcceptedAfterText != null && text != lastAcceptedAfterText) {
                    lastAcceptedBeforeText = null
                    lastAcceptedAfterText = null
                    lastAcceptedFieldId = ""
                }

                if (prefs.floatingPillEnabled) {
                    mainHandler.removeCallbacks(hideOverlayRunnable)
                    setOverlayVisible(true)
                    scheduleAiSuggestion(
                        text,
                        knownSelectionRange(node ?: src, text.length),
                        fieldId,
                        immediate = false,
                    )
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
            armedDrawerEntryId = -1L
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
        lastAcceptedSelStart = -1
        lastAcceptedSelEnd = -1
    }

    /** Drops the pending suggestion binding (final + preview + request-time snapshot). */
    private fun clearAiSuggestionBinding() {
        currentAiSuggestion = ""
        currentAiPreview = ""
        aiStatusHint = null
        aiStatusHintUntilMs = 0L
        aiFinalGeneration = -1L
        aiSuggestionFieldId = ""
        aiSuggestionSelStart = -1
        aiSuggestionSelEnd = -1
    }

    /**
     * Cancels the in-flight AI request and invalidates its generation, so
     * partials already queued on [mainHandler] and late completions drop
     * themselves instead of resurrecting a stale suggestion. Also resets
     * [loadingAi] immediately — cancelled jobs must never strand it true.
     */
    private fun cancelAiRequest() {
        aiGeneration++
        aiJob?.cancel()
        aiJob = null
        loadingAi = false
        clearAiSuggestionBinding()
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
            // Acceptable state = FINAL result of the current generation.
            // A live partial is preview-only (no arrow, tap/swipe-right do
            // not accept it) until the final value lands.
            val hasFinalSuggestion =
                currentAiSuggestion.isNotBlank() && aiFinalGeneration == aiGeneration
            // Unexpired tap-on-preview hint. Final wins so the accept
            // affordance is never masked by a stale hint.
            val activeAiHint = aiStatusHint?.takeIf { System.currentTimeMillis() < aiStatusHintUntilMs }
            val aiLabel = when {
                hasFinalSuggestion -> {
                    val preview = currentAiSuggestion.take(28) + if (currentAiSuggestion.length > 28) "…" else ""
                    "✦ $preview →"
                }
                activeAiHint != null -> "✦ $activeAiHint"
                currentAiPreview.isNotBlank() -> {
                    val preview = currentAiPreview.take(28) + if (currentAiPreview.length > 28) "…" else ""
                    "✦ $preview …"
                }
                canUndoAiAccept() -> "← Swipe left to undo"
                loadingAi -> "✦ …"
                else -> "✦ AI"
            }
            val aiBg = when {
                hasFinalSuggestion -> "#183047"
                canUndoAiAccept() -> "#252525"
                else -> "#1C1C1C"
            }
            val aiBorder = if (hasFinalSuggestion) "#428BCA" else "#353535"
            val aiTextColor = if (hasFinalSuggestion) "#EAF4FF" else "#A8BACD"

            row.addView(
                makeGestureChip(
                    text = aiLabel,
                    bgHex = aiBg,
                    borderHex = aiBorder,
                    textHex = aiTextColor,
                    onTap = {
                        when {
                            hasFinalSuggestion -> acceptAiSuggestion()
                            // Preview-only / still loading: accepting is
                            // disabled until the final result arrives (never
                            // accept a partial), and a duplicate manual
                            // request would only churn. Instead of a silent
                            // no-op, show the transient hint in this chip
                            // (editor parity: "Thinking…"). Later partials
                            // keep it until expiry; final/cancel/new-request
                            // clears it. Token-checked expiry so a stale
                            // timer cannot clear a newer hint.
                            loadingAi || currentAiPreview.isNotBlank() -> {
                                val hintUntilMs = System.currentTimeMillis() + AI_STATUS_HINT_MS
                                aiStatusHint = "Thinking… swipe ← to dismiss"
                                aiStatusHintUntilMs = hintUntilMs
                                refreshPillUi()
                                mainHandler.postDelayed({
                                    if (aiStatusHintUntilMs == hintUntilMs) {
                                        aiStatusHint = null
                                        aiStatusHintUntilMs = 0L
                                        refreshPillUi()
                                    }
                                }, AI_STATUS_HINT_MS)
                            }
                            else -> scheduleAiSuggestionForActiveField(immediate = true, manual = true)
                        }
                    },
                    onSwipeRight = {
                        if (hasFinalSuggestion) {
                            acceptAiSuggestion()
                        }
                    },
                    onSwipeLeft = {
                        when {
                            canUndoAiAccept() -> undoLastAiAccept()
                            hasFinalSuggestion || currentAiPreview.isNotBlank() || loadingAi -> {
                                // Dismiss: cancel + invalidate the generation
                                // so a late partial cannot resurrect it.
                                cancelAiRequest()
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
                        cancelAiRequest()
                        refreshPillUi()
                    } else {
                        // Off -> on transition (`on` was the pre-toggle
                        // value): clear the shared latch + negative cache,
                        // mirroring the editor toggle. Instance accessors
                        // delegate to companion state, so this clears both
                        // surfaces.
                        if (!on) {
                            aiClient.clearLatencyLatch()
                            aiClient.clearNegativeCache()
                        }
                        refreshPillUi()
                        scheduleAiSuggestionForActiveField(immediate = false, manual = true)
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
                if (!drawerExpanded) armedDrawerEntryId = -1L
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
            val drawerFocusedPkg = focusedPackage()
            for (entry in entries) {
                // Cross-package inserts need a two-tap confirm: the first
                // tap arms this card ("Tap again to insert from <pkg>"), only
                // the second tap actually inserts. Same-package entries
                // insert on the first tap as before.
                val armed = entry.id == armedDrawerEntryId &&
                    entry.appPackage != drawerFocusedPkg
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor(if (entry.isDeleted) "#231B11" else "#1B1B1B"))
                        setStroke(
                            if (armed) dp(2) else dp(1),
                            Color.parseColor(
                                when {
                                    armed -> "#D99B26"
                                    entry.isDeleted -> "#7A571D"
                                    else -> "#2F2F2F"
                                }
                            )
                        )
                        cornerRadius = dp(6).toFloat()
                    }
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(5) }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val samePackage = entry.appPackage.isNotEmpty() &&
                            entry.appPackage == focusedPackage()
                        if (!samePackage && armedDrawerEntryId != entry.id) {
                            // First tap on a cross-package entry: arm inline.
                            armedDrawerEntryId = entry.id
                            rebuildVaultDrawer()
                            return@setOnClickListener
                        }
                        armedDrawerEntryId = -1L
                        // Vault inserts are not AI accepts: if the insert
                        // landed, don't leave it bound as an undoable suggestion.
                        if (appendIntoFocusedField(entry.text)) clearUndoBinding()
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
                    text = if (armed) {
                        "⚠ Tap again to insert from ${entry.appPackage}"
                    } else {
                        "$kindPrefix${entry.appLabel}"
                    }
                    setTextColor(Color.parseColor(if (armed || entry.isDeleted) "#F5C469" else "#8E9095"))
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

    /**
     * Node selection clamped to [0, textLength], or null when the selection
     * is UNKNOWN: null node, either bound reporting -1 (unset — common in
     * WebViews/Compose), or a stale/recycled node throwing on read. Unknown
     * must never be silently treated as end-of-text for AI suggestions:
     * [scheduleAiSuggestion] refuses to request (and accept refuses to
     * splice) without a known snapshot range. Reversed ranges are
     * normalised. The explicit user-initiated restore/vault append path is
     * the only remaining end-of-text fallback (see [appendIntoFocusedField]).
     */
    private fun knownSelectionRange(node: AccessibilityNodeInfo?, textLength: Int): Pair<Int, Int>? {
        if (node == null) return null
        val start = runCatching { node.textSelectionStart }.getOrDefault(-1)
        val end = runCatching { node.textSelectionEnd }.getOrDefault(-1)
        if (start < 0 || end < 0) return null
        val clampedStart = start.coerceIn(0, textLength)
        val clampedEnd = end.coerceIn(0, textLength)
        return if (clampedStart <= clampedEnd) clampedStart to clampedEnd else clampedEnd to clampedStart
    }

    /**
     * Live focused node iff it is still the snapshot field (same non-empty
     * fieldId) with exactly the snapshot selection; null otherwise. Used by
     * partial/final arrival checks and by accept. [expectedText], when
     * given, additionally requires the cached field text to be unchanged.
     */
    private fun liveNodeForSnapshot(
        snapshotFieldId: String,
        selStart: Int,
        selEnd: Int,
        expectedText: String? = null,
    ): AccessibilityNodeInfo? {
        // Empty bound ids never match ("" == "" must not pass anywhere).
        if (snapshotFieldId.isEmpty() || snapshotFieldId != currentFieldId) return null
        if (expectedText != null && expectedText != activeFieldText) return null
        val node = findActiveEditableNode() ?: return null
        val nodePkg = node.packageName?.toString()?.takeIf { it.isNotBlank() } ?: currentAppPkg
        val liveFieldId = computeFieldId(nodePkg, node)
        if (liveFieldId.isEmpty() || liveFieldId != snapshotFieldId) return null
        val liveSel = knownSelectionRange(node, readNodeText(node).length) ?: return null
        if (liveSel.first != selStart || liveSel.second != selEnd) return null
        return node
    }

    /** Package of the currently focused editable node (live), else the last observed package. */
    private fun focusedPackage(): String {
        val livePkg = findActiveEditableNode()?.packageName?.toString()
        return livePkg?.takeIf { it.isNotBlank() } ?: currentAppPkg
    }

    private fun scheduleAiSuggestionForActiveField(immediate: Boolean, manual: Boolean = false) {
        val node = findActiveEditableNode() ?: focusedNode
        val fieldId = if (node != null) {
            val nodePkg = node.packageName?.toString()?.takeIf { it.isNotBlank() } ?: currentAppPkg
            computeFieldId(nodePkg, node)
        } else {
            currentFieldId
        }
        // Null (unknown selection) refuses the request inside.
        scheduleAiSuggestion(
            activeFieldText,
            knownSelectionRange(node, activeFieldText.length),
            fieldId,
            immediate = immediate,
            manual = manual,
        )
    }

    private fun scheduleAiSuggestion(
        fullText: String,
        selection: Pair<Int, Int>?,
        fieldId: String,
        immediate: Boolean = false,
        manual: Boolean = false,
    ) {
        // Every call supersedes the previous request: invalidate its
        // generation FIRST so queued partials/completions of the old job
        // drop themselves even when the new request refuses to launch.
        aiJob?.cancel()
        aiJob = null
        val gen = ++aiGeneration
        clearAiSuggestionBinding()
        loadingAi = false

        // Unknown selection refuses auto-suggest outright (never assume
        // end-of-text), as do non-caret selections, unknown fields, and
        // the pre-existing too-short/unconfigured guards.
        val sel = selection
        if (!prefs.isAiConfigured || sel == null || fieldId.isEmpty() ||
            fullText.count { !it.isWhitespace() } < 3 || sel.first != sel.second
        ) {
            refreshPillUi()
            return
        }
        // Defensive clamp against the captured text (callers clamp to the
        // same text via knownSelectionRange; keep the snapshot in-bounds).
        val capturedSelStart = sel.first.coerceIn(0, fullText.length)
        val capturedSelEnd = sel.second.coerceIn(0, fullText.length)
        if (capturedSelStart != capturedSelEnd) {
            refreshPillUi()
            return
        }
        // Request-time snapshot binding: suggestion belongs to this field
        // at this exact selection over this exact text.
        aiSuggestionFieldId = fieldId
        aiSuggestionSelStart = capturedSelStart
        aiSuggestionSelEnd = capturedSelEnd

        val prefix = fullText.take(capturedSelStart)
        val suffix = fullText.drop(capturedSelStart)
        val job = scope.launch {
            try {
                if (!immediate) delay(480L)
                if (gen != aiGeneration) return@launch
                loadingAi = true
                refreshPillUi()
                val suggestion = aiClient.suggest(prefix, suffix, manual = manual, onPartial = { partial ->
                    // Live streamed preview: suggest() calls back off the
                    // main thread, so hop to the handler before touching
                    // pill views. The generation token is re-checked INSIDE
                    // the posted runnable: a partial queued by a cancelled
                    // job must drop even if a relaunched job happens to be
                    // at the identical text/selection.
                    mainHandler.post {
                        if (gen != aiGeneration) return@post
                        if (aiFinalGeneration == gen) return@post
                        if (partial.isBlank()) return@post
                        if (liveNodeForSnapshot(
                                fieldId, capturedSelStart, capturedSelEnd, expectedText = fullText
                            ) == null
                        ) {
                            return@post
                        }
                        currentAiPreview = partial
                        refreshPillUi()
                    }
                })
                if (gen != aiGeneration) return@launch
                // Final outcome (accepted or retracted): a tap-on-preview
                // hint must not mask it.
                aiStatusHint = null
                aiStatusHintUntilMs = 0L
                if (liveNodeForSnapshot(
                        fieldId, capturedSelStart, capturedSelEnd, expectedText = fullText
                    ) != null
                ) {
                    // Final wins for this generation, including "" retracting
                    // any live partial this request showed.
                    currentAiSuggestion = suggestion
                    currentAiPreview = ""
                    aiFinalGeneration = gen
                } else {
                    // Stale for the current field/selection: retract the
                    // partial this request showed; nothing becomes acceptable.
                    currentAiSuggestion = ""
                    currentAiPreview = ""
                }
                refreshPillUi()
            } finally {
                // Cancelled jobs (delay or suggest) unwind through here:
                // never strand loadingAi. Token-checked so a superseded
                // job cannot clear the newer job's loading state.
                if (gen == aiGeneration) {
                    loadingAi = false
                    if (aiFinalGeneration != gen) currentAiPreview = ""
                }
            }
        }
        aiJob = job
        // Belt-and-braces alongside the finally: completion of the CURRENT
        // generation always resets loadingAi on the main thread.
        job.invokeOnCompletion {
            if (gen == aiGeneration) {
                mainHandler.post {
                    if (gen == aiGeneration) {
                        loadingAi = false
                        refreshPillUi()
                    }
                }
            }
        }
    }

    private fun acceptAiSuggestion() {
        // Preview-only partials are never acceptable.
        if (aiFinalGeneration != aiGeneration) return
        val chunk = currentAiSuggestion
        if (chunk.isBlank()) return
        val snapFieldId = aiSuggestionFieldId
        val snapStart = aiSuggestionSelStart
        val snapEnd = aiSuggestionSelEnd
        // Verify the live focused node is still the snapshot field with
        // exactly the snapshot selection; splice into THAT range against
        // the CURRENT node text (never the live selection smeared over a
        // cached before-text). Any drift drops the suggestion.
        val node = liveNodeForSnapshot(snapFieldId, snapStart, snapEnd)
        if (node == null) {
            cancelAiRequest()
            refreshPillUi()
            return
        }
        val before = readNodeText(node)
        if (snapStart < 0 || snapEnd < snapStart || snapEnd > before.length) {
            cancelAiRequest()
            refreshPillUi()
            return
        }
        clearAiSuggestionBinding()
        if (spliceRangeIntoNode(node, chunk, snapStart, snapEnd)) {
            lastAcceptedBeforeText = before
            lastAcceptedAfterText = activeFieldText
            lastAcceptedFieldId = snapFieldId
            lastAcceptedAtMs = System.currentTimeMillis()
            lastAcceptedSelStart = snapStart
            lastAcceptedSelEnd = snapStart + chunk.length
            refreshPillUi()
            scheduleAiSuggestionForActiveField(immediate = false)
        }
    }

    private fun undoLastAiAccept() {
        // Re-check the full acceptability window (field binding + 8s) at
        // execution time: the pill label that routed this gesture may be
        // older than the window, and expiry must no-op, never rewrite.
        if (!canUndoAiAccept()) {
            clearUndoBinding()
            refreshPillUi()
            return
        }
        val prev = lastAcceptedBeforeText ?: return
        val acceptedAfter = lastAcceptedAfterText
        val snapStart = lastAcceptedSelStart
        val snapEnd = lastAcceptedSelEnd
        // Freshness gate: the focused field must still hold exactly what
        // the accepted suggestion produced. Re-read the node (not just the
        // cached activeFieldText) so edits since the accept block undo.
        val node = findActiveEditableNode()
        val nodeText = node?.let { readNodeText(it) }
        val fresh = acceptedAfter != null && nodeText == acceptedAfter
        clearUndoBinding()
        cancelAiRequest()
        // Undo is bound to the field the suggestion was accepted into:
        // in any other field, or after the user edited since, it no-ops
        // (record already cleared above) instead of rewriting unrelated text.
        if (!fresh || node == null || nodeText == null) {
            refreshPillUi()
            return
        }
        // Freshness implies acceptedAfter was non-null; bind it for the
        // inverse-range arithmetic below.
        val afterText = acceptedAfter ?: run {
            refreshPillUi()
            return
        }
        // Prefer the inverse-range splice: replace exactly the inserted
        // range in the still-current after-text with what it replaced.
        // Caret accepts replaced an empty range, so the inverse text is
        // before[snapStart .. snapStart+replacedLen]; validate the splice
        // reproduces `prev` exactly before applying, else fall back to the
        // whole-field set (still gated by the freshness check above).
        val replacedLen = (snapEnd - snapStart) - (afterText.length - prev.length)
        val inverseText = if (
            snapStart >= 0 && snapEnd >= snapStart && replacedLen >= 0 &&
            snapStart + replacedLen <= prev.length &&
            snapEnd <= nodeText.length &&
            nodeText.replaceRange(snapStart, snapEnd, prev.substring(snapStart, snapStart + replacedLen)) == prev
        ) {
            prev.substring(snapStart, snapStart + replacedLen)
        } else {
            null
        }
        val undone = if (inverseText != null) {
            spliceRangeIntoNode(node, inverseText, snapStart, snapEnd) ||
                setFocusedFieldText(prev)
        } else {
            setFocusedFieldText(prev)
        }
        if (!undone) {
            // Both splice paths failed (node refused writes): leave field as-is.
        }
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
        // Restores are not AI accepts: if the restore landed, don't leave
        // it bound as an undoable AI suggestion.
        if (appendIntoFocusedField(snippet)) clearUndoBinding()
        refreshPillUi()
    }

    /**
     * User-initiated insert (restore / vault) at the live selection. Falls
     * back to end-of-text only when the selection is unknown — restore and
     * vault inserts are explicit user taps, unlike auto-suggest accepts,
     * which require a known snapshot range (see [acceptAiSuggestion]).
     * AI accepts must use [spliceRangeIntoNode] with their snapshot range.
     */
    private fun appendIntoFocusedField(addition: String): Boolean {
        val node = findActiveEditableNode() ?: return false
        val current = readNodeText(node)
        val (selStart, selEnd) =
            knownSelectionRange(node, current.length) ?: (current.length to current.length)
        val ok = spliceRangeIntoNode(node, addition, selStart, selEnd)
        if (ok) lastAcceptedAfterText = activeFieldText
        return ok
    }

    /**
     * Splices [addition] into [node] replacing exactly [selStart, selEnd]
     * of the node's CURRENT text. Tries ACTION_SET_TEXT with the spliced
     * full text first; falls back to selection-assert + ACTION_PASTE for
     * custom WebViews that refuse SET_TEXT. The paste fallback preserves
     * the user's prior primary clip and restores it after the paste.
     */
    private fun spliceRangeIntoNode(
        node: AccessibilityNodeInfo,
        addition: String,
        selStart: Int,
        selEnd: Int,
    ): Boolean {
        val current = readNodeText(node)
        if (selStart < 0 || selEnd < selStart || selEnd > current.length) return false
        val combined = current.replaceRange(selStart, selEnd, addition)
        val cursorAfter = selStart + addition.length
        if (setNodeText(node, combined, cursorAfter)) {
            activeFieldText = combined
            return true
        }
        // Fallback for custom WebViews: copy addition & perform ACTION_PASTE.
        // Paste replaces the current selection, so re-asserting the target
        // range first keeps the result the same splice (not an append).
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        // Capture the user's clip BEFORE overwriting it. If a previous
        // paste restore is still pending and the primary clip is still our
        // own temp clip, the clip to restore is that pending prior clip,
        // not our temp text. Best-effort: background clipboard reads may
        // return null where the platform restricts them.
        val priorClip = if (
            pendingPasteRestoreClip != null && primaryClipText(cm) == pendingPasteRestoreText
        ) {
            pendingPasteRestoreClip
        } else {
            runCatching { cm.primaryClip }.getOrNull()
        }
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, selStart)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, selEnd)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        writeSelfClip(cm, ClipData.newPlainText("Omawrite", addition))
        pendingPasteRestoreClip = priorClip
        pendingPasteRestoreText = addition
        val pasted = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        if (pasted) {
            activeFieldText = combined
        }
        // Restore the user's prior clip once the target app has had a
        // moment to consume the paste; on failure restore immediately.
        // The restore re-checks that our temp clip is still primary, so a
        // fresh user copy in the window is never clobbered.
        val restore = Runnable {
            val clipNow = runCatching { cm.primaryClip }.getOrNull()
            val stillOurs = runCatching {
                clipNow?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            }.getOrNull() == addition
            if (stillOurs) {
                priorClip?.let { writeSelfClip(cm, it) }
            }
            if (pendingPasteRestoreText == addition) {
                pendingPasteRestoreClip = null
                pendingPasteRestoreText = ""
            }
        }
        if (pasted) {
            mainHandler.postDelayed(restore, PASTE_RESTORE_DELAY_MS)
        } else {
            mainHandler.post(restore)
        }
        return pasted
    }

    /** Plain-text content of the primary clip, or null (unreadable / non-text). */
    private fun primaryClipText(cm: ClipboardManager): String? = runCatching {
        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    }.getOrNull()

    /**
     * Writes a clip this service inflicted on itself (paste temp or prior-clip
     * restore) and stamps [lastSelfClipboardWriteMs] FIRST, so the clipboard
     * listener in BackgroundSyncService (wired by the lead — see the
     * companion contract) can suppress the echo push of our own writes.
     */
    private fun writeSelfClip(cm: ClipboardManager, clip: ClipData) {
        lastSelfClipboardWriteMs = System.currentTimeMillis()
        cm.setPrimaryClip(clip)
    }

    private fun setFocusedFieldText(newText: String): Boolean {
        val node = findActiveEditableNode() ?: return false
        if (setNodeText(node, newText)) {
            activeFieldText = newText
            return true
        }
        return false
    }

    private fun setNodeText(
        node: AccessibilityNodeInfo,
        fullText: String,
        selectionStart: Int = fullText.length,
    ): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fullText)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok) {
            val clamped = selectionStart.coerceIn(0, fullText.length)
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, clamped)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, clamped)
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

    /**
     * Resolves the editable node an event refers to. Some apps (Compose,
     * Flutter, WebView) fire text/content events with a null or non-editable
     * source; fall back to the cached focused node (refreshed) and then the
     * live input focus so typed text is never dropped.
     */
    private fun resolveEditableNode(src: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (src != null && runCatching { src.isEditable }.getOrDefault(false)) return src
        val cached = focusedNode
        if (cached != null) {
            val refreshed = runCatching { cached.refresh() }.getOrDefault(false)
            if (refreshed && runCatching { cached.isEditable }.getOrDefault(false)) return cached
        }
        val live = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (live != null && runCatching { live.isEditable }.getOrDefault(false)) {
            focusedNode = live
            return live
        }
        return null
    }

    /** Samples the currently focused editable field (content/selection events). */
    private fun sampleFocusedEditableField(pkg: String) {
        runCatching {
            val node = resolveEditableNode(null) ?: return
            if (!node.isEditable || node.isPassword) return
            val text = readNodeText(node)
            if (text == activeFieldText) return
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
                isPassword = false,
                fieldId = fieldId,
            )
            // Service field id updates only AFTER the recorder call.
            currentFieldId = fieldId
            if (previousFieldId.isNotEmpty() && fieldId != previousFieldId) {
                clearDeletedBinding()
            }
            scheduleRecorderFlush()
            if (prefs.floatingPillEnabled) {
                scheduleAiSuggestion(
                    text,
                    knownSelectionRange(node, text.length),
                    fieldId,
                    immediate = false,
                )
            }
        }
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
     * Stable field identity (v3):
     * `package|windowId|viewIdResourceName|className|screenTitle|disambiguator`.
     * Screen title separates the same compose box in different
     * chats/screens of the same app and window. A null node (event-text
     * fallback) yields "" — an unknown field the recorder treats
     * fail-closed (no diffing against the previous field's text).
     *
     * WebView/Compose fields commonly report a null viewIdResourceName and
     * would all collapse to `pkg|window||class|title`. For those, the
     * trailing disambiguator prefers stable node extras — hint text, then
     * content description (per-field placeholders/labels that survive
     * typing, keyboard resize and scroll) — and only as a last resort a
     * coarsely quantized bounds bucket (200px cells over the screen-space
     * center/size), which separates distinct stacked fields while
     * tolerating small shifts. Fields WITH a viewId keep the empty
     * disambiguator (bounds there would only split one field into many as
     * the keyboard resizes). Every accessor is runCatching-guarded: a
     * stale/recycled node throws on read and must degrade, not crash.
     */
    private fun computeFieldId(pkg: String, node: AccessibilityNodeInfo?): String {
        if (node == null) return ""
        val viewId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
        val disambiguator = if (viewId.isNotEmpty()) {
            ""
        } else {
            val hint = runCatching { node.hintText?.toString()?.trim() }
                .getOrNull().orEmpty().take(48).replace("|", "/")
            val desc = runCatching { node.contentDescription?.toString()?.trim() }
                .getOrNull().orEmpty().take(48).replace("|", "/")
            when {
                hint.isNotEmpty() || desc.isNotEmpty() -> "x:$hint|$desc"
                else -> {
                    val rect = Rect()
                    val hasBounds = runCatching {
                        node.getBoundsInScreen(rect)
                        true
                    }.getOrDefault(false)
                    if (hasBounds && (rect.right > rect.left || rect.bottom > rect.top)) {
                        val bucket = 200
                        val centerX = ((rect.left + rect.right) / 2) / bucket
                        val centerY = ((rect.top + rect.bottom) / 2) / bucket
                        val widthBucket = (rect.right - rect.left) / bucket
                        val heightBucket = (rect.bottom - rect.top) / bucket
                        "b:$centerX,$centerY,$widthBucket,$heightBucket"
                    } else {
                        ""
                    }
                }
            }
        }
        return listOf(
            pkg,
            runCatching { node.windowId }.getOrDefault(-1).toString(),
            viewId,
            runCatching { node.className?.toString() }.getOrNull().orEmpty(),
            currentScreenTitle,
            disambiguator,
        ).joinToString("|")
    }

    companion object {
        /**
         * Wall-clock ms of the last clipboard write inflicted by this
         * service itself (paste-fallback temp clip and prior-clip restore
         * in [spliceRangeIntoNode]).
         *
         * SUPPRESSION CONTRACT for the lead / clipboard-sync owner: the
         * primary-clip listener lives in BackgroundSyncService (not this
         * file), so echo suppression is wired there by checking this
         * timestamp: ignore a clip-push (and treat the pending push as
         * already handled) while
         * `now - lastSelfClipboardWriteMs < SELF_CLIPBOARD_SUPPRESSION_WINDOW_MS`.
         * The stamp is refreshed on the restore write too, so the window
         * covers temp-write -> paste -> restore. Without the wire-up, the
         * temp/restored clip would be pushed to the PC as a user copy.
         */
        @Volatile
        var lastSelfClipboardWriteMs: Long = 0L

        /** Lead: suppression window companion to [lastSelfClipboardWriteMs]. */
        const val SELF_CLIPBOARD_SUPPRESSION_WINDOW_MS: Long = 3_000L

        /** Delay before restoring the user's prior clip after a paste. */
        private const val PASTE_RESTORE_DELAY_MS: Long = 400L

        /** How long a tap-on-preview status hint stays in the pill chip. */
        private const val AI_STATUS_HINT_MS: Long = 1_800L
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg.substringAfterLast('.'))

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
