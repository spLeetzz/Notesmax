package com.omacom.omawrite.keyboard

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.omacom.omawrite.data.AiClient
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.TypedVaultEntry
import com.omacom.omawrite.recorder.MeaningfulTextRecorder
import com.omacom.omawrite.recorder.VaultSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class OmawriteImeService : InputMethodService() {
    private enum class Layer { ALPHA, SYMBOLS_1, SYMBOLS_2, EMOJI }
    private enum class ShiftState { OFF, ONCE, LOCKED }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var db: OmawriteDb
    private lateinit var prefs: PrefsStore
    private lateinit var aiClient: AiClient
    private lateinit var recorder: MeaningfulTextRecorder

    private var layer = Layer.ALPHA
    private var shiftState = ShiftState.OFF
    private var lastShiftTapMs = 0L
    private var showVaultDrawer = false
    private var vaultFilterDeletedOnly = false
    private var isPasswordField = false

    private var currentAiSuggestion: String = ""
    private var lastDeletedSnippet: String = ""
    private var aiJob: Job? = null

    private lateinit var rootContainer: LinearLayout
    private lateinit var stripContainer: LinearLayout
    private lateinit var bodyFrame: FrameLayout
    private lateinit var keysContainer: LinearLayout
    private lateinit var vaultContainer: LinearLayout

    private val topRowDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
    private val alphaRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("z", "x", "c", "v", "b", "n", "m"),
    )
    private val sym1Rows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/"),
        listOf("*", "\"", "'", ":", ";", "!", "?"),
    )
    private val sym2Rows = listOf(
        listOf("~", "`", "|", "•", "√", "π", "÷", "×", "{", "}"),
        listOf("€", "£", "¥", "^", "°", "=", "[", "]", "\\", "%"),
        listOf("<", ">", "—", "…", "©", "®", "™"),
    )
    private val quickEmojis = listOf(
        "😀", "😂", "😅", "😊", "😍", "🤔", "🔥", "✨",
        "👍", "👎", "🙏", "🎉", "💯", "❤️", "🚀", "⚡",
        "👀", "🫡", "🤝", "😤", "😭", "💀", "🫶", "📌",
        "✅", "❌", "⚠️", "💡", "📝", "🧠", "⏳", "🔍",
    )

    override fun onCreate() {
        super.onCreate()
        db = OmawriteDb.get(this)
        prefs = PrefsStore(this)
        aiClient = AiClient(prefs)
        recorder = MeaningfulTextRecorder(
            sink = object : VaultSink {
                override fun onUpsertDraft(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    db.upsertSessionDraft(sessionKey, appPackage, appLabel, screenTitle, text, timestampMs)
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
            },
            onRecoverableDelete = { deleted ->
                handler.post {
                    lastDeletedSnippet = deleted
                    refreshSmartStrip()
                }
            }
        )
    }

    override fun onDestroy() {
        recorder.flush(System.currentTimeMillis())
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101010"))
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }

        // Top Smart Strip (Vault toggle + Restore Deleted pill + AI suggestion + Clipboard)
        val stripScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        }
        stripContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        stripScroll.addView(stripContainer)
        rootContainer.addView(stripScroll)

        // Subtle divider
        rootContainer.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#242424"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        bodyFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        keysContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        vaultContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(236)
            )
        }
        bodyFrame.addView(keysContainer)
        bodyFrame.addView(vaultContainer)
        rootContainer.addView(bodyFrame)

        rebuildKeys()
        refreshSmartStrip()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        isPasswordField = isPasswordInputType(info?.inputType ?: 0)
        val pkg = info?.packageName.orEmpty().ifBlank { "unknown" }
        val appLabel = resolveAppLabel(pkg)
        val hintOrLabel = (info?.hintText ?: info?.label)?.toString()?.trim().orEmpty().take(48)
        val screenTitle = hintOrLabel.ifBlank { appLabel }

        recorder.onContextChanged(
            newAppPackage = pkg,
            newAppLabel = appLabel,
            newScreenTitle = screenTitle,
            nowMs = System.currentTimeMillis(),
            isPassword = isPasswordField,
        )

        showVaultDrawer = false
        currentAiSuggestion = ""
        aiJob?.cancel()
        if (::keysContainer.isInitialized) {
            keysContainer.visibility = View.VISIBLE
            vaultContainer.visibility = View.GONE
            refreshSmartStrip()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        aiJob?.cancel()
        recorder.flush(System.currentTimeMillis())
        super.onFinishInputView(finishingInput)
    }

    private fun refreshSmartStrip() {
        if (!::stripContainer.isInitialized) return
        stripContainer.removeAllViews()

        // 1. Vault drawer toggle button
        stripContainer.addView(
            makeStripChip(
                text = if (showVaultDrawer) "⌨ Keys" else "⏱ Vault",
                bgColor = if (showVaultDrawer) "#428bca" else "#1b1b1b",
                borderColor = if (showVaultDrawer) "#428bca" else "#333333",
                textColor = if (showVaultDrawer) "#ffffff" else "#d0d0d0",
            ) {
                showVaultDrawer = !showVaultDrawer
                keysContainer.visibility = if (showVaultDrawer) View.GONE else View.VISIBLE
                vaultContainer.visibility = if (showVaultDrawer) View.VISIBLE else View.GONE
                if (showVaultDrawer) rebuildVaultDrawer()
                refreshSmartStrip()
            }
        )

        // 2. Instant 1-tap Restore Deleted pill (the killer feature!)
        if (lastDeletedSnippet.isNotBlank()) {
            val preview = lastDeletedSnippet.replace("\n", " ").take(24) +
                if (lastDeletedSnippet.length > 24) "…" else ""
            stripContainer.addView(
                makeStripChip(
                    text = "↩ Restore: $preview",
                    bgColor = "#2a2114",
                    borderColor = "#d99b26",
                    textColor = "#f5c469",
                ) {
                    val toRestore = lastDeletedSnippet
                    lastDeletedSnippet = ""
                    commitTextWithRecord(toRestore)
                    refreshSmartStrip()
                }
            )
        }

        // 3. AI inline suggestion chip (or manual trigger chip)
        if (prefs.isAiConfigured && !isPasswordField) {
            if (currentAiSuggestion.isNotBlank()) {
                val preview = currentAiSuggestion.take(36) +
                    if (currentAiSuggestion.length > 36) "…" else ""
                stripContainer.addView(
                    makeStripChip(
                        text = "✦ $preview",
                        bgColor = "#162636",
                        borderColor = "#428bca",
                        textColor = "#e8f2fc",
                    ) {
                        val toInsert = currentAiSuggestion
                        currentAiSuggestion = ""
                        commitTextWithRecord(toInsert)
                        refreshSmartStrip()
                        scheduleAiSuggestion(immediate = false)
                    }
                )
            } else {
                stripContainer.addView(
                    makeStripChip(
                        text = "✦ AI",
                        bgColor = "#1b1b1b",
                        borderColor = "#333333",
                        textColor = "#9bb8d3",
                    ) {
                        scheduleAiSuggestion(immediate = true)
                    }
                )
            }
        }

        // 4. Clipboard quick-paste pill
        val clip = peekClipboardText()
        if (!clip.isNullOrBlank()) {
            val preview = clip.replace("\n", " ").take(18) + if (clip.length > 18) "…" else ""
            stripContainer.addView(
                makeStripChip(
                    text = "📋 $preview",
                    bgColor = "#1b1b1b",
                    borderColor = "#333333",
                    textColor = "#b8b8b8",
                ) {
                    commitTextWithRecord(clip)
                }
            )
        }
    }

    private fun rebuildVaultDrawer() {
        vaultContainer.removeAllViews()

        val filterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(4))
        }
        filterBar.addView(
            makeStripChip(
                text = "All",
                bgColor = if (!vaultFilterDeletedOnly) "#428bca" else "#1b1b1b",
                borderColor = if (!vaultFilterDeletedOnly) "#428bca" else "#333333",
                textColor = if (!vaultFilterDeletedOnly) "#ffffff" else "#c0c0c0",
            ) {
                vaultFilterDeletedOnly = false
                rebuildVaultDrawer()
            }
        )
        filterBar.addView(
            makeStripChip(
                text = "Deleted Only",
                bgColor = if (vaultFilterDeletedOnly) "#d99b26" else "#1b1b1b",
                borderColor = if (vaultFilterDeletedOnly) "#d99b26" else "#333333",
                textColor = if (vaultFilterDeletedOnly) "#101010" else "#f5c469",
            ) {
                vaultFilterDeletedOnly = true
                rebuildVaultDrawer()
            }
        )
        vaultContainer.addView(filterBar)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(6))
        }

        val entries = db.listVaultEntries(
            kindFilter = if (vaultFilterDeletedOnly) TypedVaultEntry.KIND_DELETED else null,
            limit = 40,
        )
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No recorded text yet. Anything you type or delete appears here locally."
                setTextColor(Color.parseColor("#888888"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(24), dp(8), dp(24))
                gravity = Gravity.CENTER
            })
        } else {
            for (entry in entries) {
                list.addView(makeVaultRow(entry))
            }
        }
        scroll.addView(list)
        vaultContainer.addView(scroll)
    }

    private fun makeVaultRow(entry: TypedVaultEntry): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (entry.isDeleted) "#1f1912" else "#181818"))
                setStroke(1, Color.parseColor(if (entry.isDeleted) "#6b4d1b" else "#2c2c2c"))
                cornerRadius = dp(6).toFloat()
            }
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            setOnClickListener {
                performHaptic(this)
                commitTextWithRecord(entry.text)
                showVaultDrawer = false
                keysContainer.visibility = View.VISIBLE
                vaultContainer.visibility = View.GONE
                refreshSmartStrip()
            }
        }

        val badge = if (entry.isDeleted) "DELETED · " else ""
        val meta = TextView(this).apply {
            text = "$badge${entry.appLabel}${if (entry.screenTitle.isNotBlank() && entry.screenTitle != entry.appLabel) " · ${entry.screenTitle}" else ""}"
            setTextColor(Color.parseColor(if (entry.isDeleted) "#f5c469" else "#8e9196"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val body = TextView(this).apply {
            text = entry.text
            setTextColor(Color.parseColor("#eaeaea"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        card.addView(meta)
        card.addView(body)
        return card
    }

    private fun rebuildKeys() {
        keysContainer.removeAllViews()
        if (layer == Layer.EMOJI) {
            buildEmojiGrid()
            return
        }

        val rows = when (layer) {
            Layer.ALPHA -> alphaRows
            Layer.SYMBOLS_1 -> sym1Rows
            Layer.SYMBOLS_2 -> sym2Rows
            Layer.EMOJI -> alphaRows
        }

        // Row 1
        keysContainer.addView(buildRow(rows[0], includeTopDigits = layer == Layer.ALPHA))
        // Row 2
        keysContainer.addView(buildRow(rows[1], horizontalPadDp = if (layer == Layer.ALPHA) 14 else 0))
        // Row 3 (Shift/Alt + letters + Backspace)
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { bottomMargin = dp(5) }
        }
        val leftModLabel = when (layer) {
            Layer.ALPHA -> when (shiftState) {
                ShiftState.OFF -> "⇧"
                ShiftState.ONCE -> "⬆"
                ShiftState.LOCKED -> "⇪"
            }
            Layer.SYMBOLS_1 -> "=\\<"
            Layer.SYMBOLS_2 -> "123"
            Layer.EMOJI -> "ABC"
        }
        row3.addView(
            makeSpecialKey(
                label = leftModLabel,
                weight = 1.45f,
                active = layer == Layer.ALPHA && shiftState != ShiftState.OFF,
            ) {
                when (layer) {
                    Layer.ALPHA -> {
                        val now = System.currentTimeMillis()
                        shiftState = when {
                            shiftState == ShiftState.ONCE && (now - lastShiftTapMs) < 350 -> ShiftState.LOCKED
                            shiftState == ShiftState.OFF -> ShiftState.ONCE
                            else -> ShiftState.OFF
                        }
                        lastShiftTapMs = now
                        rebuildKeys()
                    }
                    Layer.SYMBOLS_1 -> { layer = Layer.SYMBOLS_2; rebuildKeys() }
                    Layer.SYMBOLS_2 -> { layer = Layer.SYMBOLS_1; rebuildKeys() }
                    Layer.EMOJI -> { layer = Layer.ALPHA; rebuildKeys() }
                }
            }
        )
        for (k in rows[2]) {
            row3.addView(makeCharKey(k, longPressText = null))
        }
        row3.addView(makeBackspaceKey())
        keysContainer.addView(row3)

        // Row 4 (Mode + Emoji + Comma + Spacebar with cursor glide + Period + Enter)
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            )
        }
        row4.addView(
            makeSpecialKey(if (layer == Layer.ALPHA) "?123" else "ABC", weight = 1.4f) {
                layer = if (layer == Layer.ALPHA) Layer.SYMBOLS_1 else Layer.ALPHA
                rebuildKeys()
            }
        )
        row4.addView(makeSpecialKey("☺", weight = 1.0f) {
            layer = Layer.EMOJI
            rebuildKeys()
        })
        row4.addView(makeCharKey(",", longPressText = null, weight = 0.9f))
        row4.addView(makeSpacebarKey())
        row4.addView(makeCharKey(".", longPressText = "?", weight = 0.9f))
        row4.addView(
            makeSpecialKey("↵", weight = 1.55f, accent = true) {
                handleEnterKey()
            }
        )
        keysContainer.addView(row4)
    }

    private fun buildEmojiGrid() {
        val perRow = 8
        for (start in quickEmojis.indices step perRow) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44)
                ).apply { bottomMargin = dp(4) }
            }
            for (emoji in quickEmojis.subList(start, minOf(start + perRow, quickEmojis.size))) {
                row.addView(makeCharKey(emoji, longPressText = null))
            }
            keysContainer.addView(row)
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
        }
        bottom.addView(makeSpecialKey("ABC", weight = 2f) {
            layer = Layer.ALPHA
            rebuildKeys()
        })
        bottom.addView(makeSpacebarKey())
        bottom.addView(makeBackspaceKey())
        keysContainer.addView(bottom)
    }

    private fun buildRow(keys: List<String>, includeTopDigits: Boolean = false, horizontalPadDp: Int = 0): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            if (horizontalPadDp > 0) setPadding(dp(horizontalPadDp), 0, dp(horizontalPadDp), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { bottomMargin = dp(5) }
        }
        keys.forEachIndexed { idx, key ->
            val lp = if (includeTopDigits && idx < topRowDigits.size) topRowDigits[idx] else null
            row.addView(makeCharKey(key, longPressText = lp))
        }
        return row
    }

    private fun makeCharKey(rawKey: String, longPressText: String?, weight: Float = 1f): View {
        val display = if (layer == Layer.ALPHA && shiftState != ShiftState.OFF) rawKey.uppercase() else rawKey
        val tv = TextView(this).apply {
            text = display
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#eeeeee"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (layer == Layer.EMOJI) 20f else 18f)
            typeface = Typeface.MONOSPACE
            background = keyDrawable("#1e1e1e", "#2d2d2d")
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnClickListener {
                performHaptic(this)
                commitTextWithRecord(display)
                if (layer == Layer.ALPHA && shiftState == ShiftState.ONCE) {
                    shiftState = ShiftState.OFF
                    rebuildKeys()
                }
            }
            if (longPressText != null) {
                setOnLongClickListener {
                    performHaptic(this)
                    commitTextWithRecord(longPressText)
                    true
                }
            }
        }
        return tv
    }

    private fun makeSpecialKey(
        label: String,
        weight: Float,
        active: Boolean = false,
        accent: Boolean = false,
        onClick: () -> Unit,
    ): View {
        val bg = when {
            accent -> "#428bca"
            active -> "#2a4761"
            else -> "#161616"
        }
        val stroke = if (accent || active) "#428bca" else "#2a2a2a"
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (accent) "#ffffff" else "#d8d8d8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            background = keyDrawable(bg, stroke)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnClickListener {
                performHaptic(this)
                onClick()
            }
        }
    }

    private fun makeBackspaceKey(): View {
        var repeatRunnable: Runnable? = null
        var startX = 0f
        var swipedWord = false

        val tv = TextView(this).apply {
            text = "⌫"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#e0e0e0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = keyDrawable("#161616", "#2a2a2a")
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
        }

        tv.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    swipedWord = false
                    performHaptic(v)
                    deleteSingleCharOrSelection()
                    val r = object : Runnable {
                        override fun run() {
                            if (!swipedWord) {
                                deleteSingleCharOrSelection()
                                handler.postDelayed(this, 65L)
                            }
                        }
                    }
                    repeatRunnable = r
                    handler.postDelayed(r, 360L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // Swipe left on Backspace deletes whole word!
                    if (!swipedWord && (startX - event.x) > dp(28)) {
                        swipedWord = true
                        repeatRunnable?.let { handler.removeCallbacks(it) }
                        performHaptic(v)
                        deleteWordBeforeCursor()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    repeatRunnable?.let { handler.removeCallbacks(it) }
                    repeatRunnable = null
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun makeSpacebarKey(): View {
        var startX = 0f
        var lastGlideX = 0f
        var glided = false
        val stepPx = dp(14).toFloat()

        val tv = TextView(this).apply {
            text = "omawrite"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#6e7075"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            background = keyDrawable("#1e1e1e", "#2d2d2d")
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 4.0f).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
        }

        tv.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    lastGlideX = event.x
                    glided = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastGlideX
                    if (kotlin.math.abs(event.x - startX) > stepPx) {
                        glided = true
                    }
                    if (glided && kotlin.math.abs(dx) >= stepPx) {
                        val keyCode = if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                        currentInputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                        lastGlideX = event.x
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!glided) {
                        performHaptic(v)
                        commitTextWithRecord(" ")
                    }
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun commitTextWithRecord(text: String) {
        val ic = currentInputConnection ?: return
        ic.commitText(text, 1)
        currentAiSuggestion = ""
        if (!isPasswordField) {
            val fullText = readFullFieldText()
            recorder.onKeyboardCommitted(fullText, System.currentTimeMillis())
        }
        scheduleAiSuggestion(immediate = false)
    }

    private fun deleteSingleCharOrSelection() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        val deletedChunk = if (selected.isNotEmpty()) {
            ic.commitText("", 1)
            selected
        } else {
            val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
            ic.deleteSurroundingText(1, 0)
            before
        }
        currentAiSuggestion = ""
        aiJob?.cancel()
        if (!isPasswordField && deletedChunk.isNotEmpty()) {
            recorder.onKeyboardDeleted(deletedChunk, readFullFieldText(), System.currentTimeMillis())
        }
        refreshSmartStrip()
    }

    private fun deleteWordBeforeCursor() {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        if (before.isEmpty()) return
        var i = before.length
        while (i > 0 && before[i - 1].isWhitespace()) i--
        while (i > 0 && !before[i - 1].isWhitespace()) i--
        val deleteCount = before.length - i
        if (deleteCount <= 0) return
        val removed = before.substring(i)
        ic.deleteSurroundingText(deleteCount, 0)
        currentAiSuggestion = ""
        aiJob?.cancel()
        if (!isPasswordField) {
            recorder.onKeyboardDeleted(removed, readFullFieldText(), System.currentTimeMillis())
        }
        refreshSmartStrip()
    }

    private fun handleEnterKey() {
        val ic = currentInputConnection ?: return
        if (!isPasswordField) recorder.flush(System.currentTimeMillis())
        val actionId = currentInputEditorInfo?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val isMultiLine = (currentInputEditorInfo?.inputType?.and(InputType.TYPE_TEXT_FLAG_MULTI_LINE) ?: 0) != 0
        if (!isMultiLine && actionId in listOf(
                EditorInfo.IME_ACTION_SEARCH,
                EditorInfo.IME_ACTION_SEND,
                EditorInfo.IME_ACTION_GO,
                EditorInfo.IME_ACTION_DONE,
            )
        ) {
            ic.performEditorAction(actionId)
        } else {
            ic.commitText("\n", 1)
        }
    }

    private fun scheduleAiSuggestion(immediate: Boolean) {
        aiJob?.cancel()
        if (!prefs.isAiConfigured || isPasswordField) return
        aiJob = scope.launch {
            if (!immediate) delay(420L)
            val ic = currentInputConnection ?: return@launch
            val prefix = ic.getTextBeforeCursor(1200, 0)?.toString().orEmpty()
            val suffix = ic.getTextAfterCursor(200, 0)?.toString().orEmpty()
            if (prefix.count { !it.isWhitespace() } < 3) return@launch
            val suggestion = aiClient.suggest(prefix, suffix)
            if (suggestion.isNotBlank()) {
                currentAiSuggestion = suggestion
                refreshSmartStrip()
            }
        }
    }

    private fun readFullFieldText(): String {
        val ic = currentInputConnection ?: return ""
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
        if (extracted != null) return extracted
        val before = ic.getTextBeforeCursor(2000, 0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(500, 0)?.toString().orEmpty()
        return before + after
    }

    private fun peekClipboardText(): String? {
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun makeStripChip(
        text: String,
        bgColor: String,
        borderColor: String,
        textColor: String,
        onClick: () -> Unit,
    ): View = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor(textColor))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.MONOSPACE
        maxLines = 1
        setPadding(dp(10), dp(5), dp(10), dp(5))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(bgColor))
            setStroke(1, Color.parseColor(borderColor))
            cornerRadius = dp(6).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(6) }
        setOnClickListener {
            performHaptic(this)
            onClick()
        }
    }

    private fun keyDrawable(fillHex: String, strokeHex: String): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(1, Color.parseColor(strokeHex))
            cornerRadius = dp(5).toFloat()
        }

    private fun performHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg.substringAfterLast('.'))

    private fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        return cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            )
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
