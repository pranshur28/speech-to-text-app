package com.speechtotext.keyboard

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.emoji2.emojipicker.EmojiPickerView

/** Lightweight preview badge that draws directly on Canvas so text changes never trigger layout. */
internal class KeyPreviewView(context: Context) : View(context) {
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 30f, resources.displayMetrics)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun style(theme: KeyboardTheme) {
        textPaint.color = if (theme != KeyboardTheme.GRAPHITE) theme.accentInk else Color.WHITE
        textPaint.typeface = if (theme.retro) Typeface.MONOSPACE else Typeface.DEFAULT_BOLD
        val badge = background as GradientDrawable
        badge.setColor(if (theme != KeyboardTheme.GRAPHITE) theme.accent else Color.rgb(59, 70, 94))
        badge.setStroke(resources.displayMetrics.density.toInt().coerceAtLeast(1),
            if (theme != KeyboardTheme.GRAPHITE) theme.accentInk else Color.rgb(88, 104, 138))
    }

    var label: CharSequence = ""
        set(value) {
            if (field.toString() == value.toString()) return
            field = value
            invalidate()
        }

    init {
        val density = resources.displayMetrics.density
        background = GradientDrawable().apply {
            cornerRadius = 14 * density
            setColor(Color.rgb(59, 70, 94))
            setStroke((1 * density).toInt().coerceAtLeast(1), Color.rgb(88, 104, 138))
        }
        visibility = INVISIBLE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = "Pressed key preview"
        isClickable = false
        isFocusable = false
        elevation = 8 * density
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val text = label.toString()
        if (text.isEmpty()) return
        val metrics = textPaint.fontMetrics
        val baseline = height / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(text, width / 2f, baseline, textPaint)
    }
}

/** Rendering and touch feedback are isolated from editor/microphone state. */
@android.annotation.SuppressLint("ViewConstructor") // Constructed by the IME with editor callbacks, not XML.
class KeyboardSurface(context: Context, private val actions: Actions) : FrameLayout(context) {
    interface Actions {
        fun onKey(spec: KeySpec)
        fun onSettings()
        fun onMic()
        fun onSuggestion(word: String) { }
    }
    data class State(
        val page: KeyboardPage,
        val shifted: Boolean,
        val capsLock: Boolean,
        val password: Boolean,
        val phase: DictationPhase,
        val enter: String,
        val haptics: Boolean,
        val previews: Boolean,
        val split: String,
        val message: String,
        val theme: KeyboardTheme = KeyboardTheme.GRAPHITE,
        val tapFeel: TapFeel = TapFeel.STANDARD,
        val clickVolume: Int = 0,
        val showWaveform: Boolean = true,
        val error: Boolean = false,
    )
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val preview = KeyPreviewView(context)
    private val handler = Handler(Looper.getMainLooper())
    private var previewOwner: KeyboardKeyView? = null
    private val hidePreview = Runnable { preview.visibility = View.INVISIBLE }
    private var state: State? = null
    private var status: TextView? = null
    private var inlineScroll: HorizontalScrollView? = null
    private var inlineContainer: LinearLayout? = null
    private var suggestionRow: LinearLayout? = null
    private val suggestionChips = mutableListOf<KeyboardKeyView>()
    private var hasSuggestions = false
    private var hasInlineAutofill = false
    private var mic: KeyboardKeyView? = null
    private val letterKeys = mutableListOf<KeyboardKeyView>()
    private var shiftKey: KeyboardKeyView? = null
    private var renderedWidth = -1
    private var indicator: DictationIndicator? = null
    private var sound: SoundPool? = null
    private var sampleId = 0

    private fun prepareSound() {
        val current = state ?: return
        if (current.password || current.clickVolume == 0) {
            releaseSound()
            return
        }
        if (sound != null || !isAttachedToWindow) return
        val pool = SoundPool.Builder().setMaxStreams(4)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build()
        sound = pool
        pool.setOnLoadCompleteListener { source, id, result ->
            if (source === sound && result == 0) sampleId = id
        }
        pool.load(context, R.raw.mechanical_tap, 1)
    }

    private fun playTap() {
        val current = state ?: return
        if (current.password || current.phase != DictationPhase.IDLE || sampleId == 0) return
        val volume = current.clickVolume / 100f
        sound?.play(sampleId, volume, volume, 1, 0, 1f)
    }

    fun releaseSound() {
        sound?.release()
        sound = null
        sampleId = 0
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prepareSound()
    }

    private var emojiPicker: EmojiPickerView? = null

    init {
        setBackgroundColor(Color.rgb(18, 19, 24))
        setPadding(dp(4), dp(2), dp(4), dp(24))
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(preview, LayoutParams(dp(58), dp(60)))
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val bottom = if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.systemGestures()).bottom
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetBottom
        }
        // Keep the footer above the system gesture area, including on Samsung devices.
        setPadding(dp(4), dp(2), dp(4), maxOf(dp(24), bottom))
        return super.onApplyWindowInsets(insets)
    }

    fun render(next: State) {
        clearPreview()
        state = next
        setBackgroundColor(next.theme.tray)
        preview.style(next.theme)
        prepareSound()
        renderedWidth = width
        letterKeys.clear()
        suggestionChips.clear()
        hasSuggestions = false
        hasInlineAutofill = false
        shiftKey = null
        content.removeAllViews()
        val widthDp = if (width > 0) (width / resources.displayMetrics.density).toInt() else resources.configuration.screenWidthDp
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val split = KeyboardLayouts.shouldSplit(widthDp, landscape, next.split)
        val keyHeight = if (landscape && resources.configuration.screenHeightDp < 500) 44 else 50
        val divider = View(context).apply { setBackgroundColor(if (next.theme.amoled) next.theme.tray else next.theme.modifier) }
        content.addView(divider, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))
        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        content.addView(toolbar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        toolbar.addView(control("⋯", "Keyboard settings", next, KeyStyle.TOOLBAR) { actions.onSettings() }, weighted(0.95f))
        val centerSlot = FrameLayout(context)
        status = TextView(context).apply {
            text = next.message; textSize = 11.5f; setTextColor(next.theme.trayInk)
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(8), 0)
            maxLines = 2
        }.also { centerSlot.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        indicator = DictationIndicator(context, next.theme, next.showWaveform).also {
            centerSlot.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        inlineContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        inlineScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            contentDescription = "Inline autofill suggestions"
            addView(inlineContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        }.also { centerSlot.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        suggestionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.INVISIBLE
            contentDescription = "Word suggestions"
            for (slot in 0 until 3) {
                val chip = KeyboardKeyView(context).apply {
                    keyStyle = KeyStyle.TOOLBAR
                    textSize = 13f
                    theme = next.theme
                    tapFeel = next.tapFeel
                    onSound = ::playTap
                    feedbackEnabled = next.haptics
                    visibility = View.INVISIBLE
                    setOnClickListener {
                        val word = text.toString()
                        if (word.isNotEmpty()) actions.onSuggestion(word)
                    }
                }
                suggestionChips.add(chip)
                addView(chip, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
            }
        }.also { centerSlot.addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        toolbar.addView(centerSlot, weighted(4.95f))
        mic = control("", "Start dictation", next, KeyStyle.MIC) { actions.onMic() }
            .also { toolbar.addView(it, weighted(1.35f)) }
        updateStatus(next.message, next.phase, next.error)

        if (next.page == KeyboardPage.EMOJI) {
            val picker = emojiPicker ?: EmojiPickerView(context).also { emojiPicker = it }
            (picker.parent as? android.view.ViewGroup)?.removeView(picker)
            picker.emojiGridColumns = (widthDp / 44).coerceIn(7, 18)
            picker.emojiGridRows = 3.5f
            picker.setOnEmojiPickedListener {
                if (next.haptics) picker.performHapticFeedback(next.tapFeel.effect)
                playTap()
                actions.onKey(KeySpec(it.emoji))
            }
            content.addView(picker, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(keyHeight * 4)))
        } else {
            KeyboardLayouts.rows(next.page, next.shifted || next.capsLock).forEach { spec ->
                addRow(spec, next, keyHeight, split, widthDp)
            }
        }
        val splitFooter = split && !landscape && next.page != KeyboardPage.EMOJI
        addRow(KeyboardLayouts.footer(next.page, next.enter, splitFooter), next, keyHeight, splitFooter, widthDp)
    }

    fun updateLevel(level: Float) { indicator?.update(level) }

    fun updateStatus(message: String, phase: DictationPhase, error: Boolean = false) {
        val current = state ?: return
        val active = phase != DictationPhase.IDLE
        if (!active && status?.text != message) status?.text = message
        state = current.copy(message = message, phase = phase, error = error)
        mic?.apply {
            keyStyle = if (active) KeyStyle.MIC_ACTIVE else KeyStyle.MIC
            contentDescription = when (phase) {
                DictationPhase.IDLE -> context.getString(R.string.mic)
                DictationPhase.FINISHING -> "Finishing dictation"
                else -> context.getString(R.string.stop)
            }
            isEnabled = !current.password && phase != DictationPhase.FINISHING
            alpha = if (isEnabled) 1f else 0.35f
        }
        indicator?.show(phase)
        syncTopStripVisibility()
    }

    /** Display an inflated Android Inline Autofill chip inside the top toolbar strip. */
    fun addInlineSuggestionView(chip: View) {
        val container = inlineContainer ?: return
        (chip.parent as? android.view.ViewGroup)?.removeView(chip)
        val lp = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        }
        container.addView(chip, lp)
        hasInlineAutofill = true
        syncTopStripVisibility()
    }

    /** Clear inline autofill chips and restore the status or suggestion strip. */
    fun clearInlineSuggestions() {
        inlineContainer?.removeAllViews()
        hasInlineAutofill = false
        syncTopStripVisibility()
    }

    /** Update the 3 pre-allocated suggestion chips without triggering a keyboard relayout. */
    fun updateSuggestions(words: List<String>) {
        if (state?.error == true) state = state?.copy(error = false)
        hasSuggestions = words.isNotEmpty()
        for (i in suggestionChips.indices) {
            val chip = suggestionChips[i]
            val word = words.getOrNull(i).orEmpty()
            if (chip.text != word) chip.cancelInteraction()
            chip.text = word
            chip.contentDescription = if (word.isNotEmpty()) "Insert $word" else ""
            val targetVis = if (word.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            if (chip.visibility != targetVis) chip.visibility = targetVis
        }
        syncTopStripVisibility()
    }

    private fun syncTopStripVisibility() {
        val active = state?.phase != DictationPhase.IDLE
        val showInline = hasInlineAutofill && !active && state?.error != true
        val inlineVis = if (showInline) View.VISIBLE else View.GONE
        if (inlineScroll?.visibility != inlineVis) inlineScroll?.visibility = inlineVis
        val showSuggestions = !hasInlineAutofill && hasSuggestions && !active
        val suggestionVis = if (showSuggestions) View.VISIBLE else View.INVISIBLE
        if (suggestionRow?.visibility != suggestionVis) suggestionRow?.visibility = suggestionVis
        val statusVis = if (!active && !showInline && !showSuggestions) View.VISIBLE else View.INVISIBLE
        if (status?.visibility != statusVis) status?.visibility = statusVis
    }

    /** Preserve key instances and in-flight touches when case changes without tree traversal or relayout. */
    fun updateShift(shifted: Boolean, capsLock: Boolean) {
        val previous = state ?: return
        state = previous.copy(shifted = shifted, capsLock = capsLock)
        if (previous.page != KeyboardPage.LETTERS) return
        val uppercase = shifted || capsLock
        for (key in letterKeys) {
            val spec = key.tag as? KeySpec ?: continue
            val value = if (uppercase) spec.output.uppercase() else spec.output.lowercase()
            if (spec.output != value) key.tag = spec.copy(label = value, output = value)
            key.text = value
            key.contentDescription = value
        }
        shiftKey?.let {
            it.text = if (capsLock) "⇪" else "⇧"
            it.keyStyle = when {
                capsLock -> KeyStyle.ACTION
                shifted -> KeyStyle.MODIFIER_ACTIVE
                else -> KeyStyle.MODIFIER
            }
        }
    }

    private fun clearPreview() {
        previewOwner = null
        handler.removeCallbacks(hidePreview)
        preview.visibility = View.INVISIBLE
    }

    fun dismissFeedback() {
        clearPreview()
        fun clear(view: View) {
            if (view is KeyboardKeyView) view.cancelInteraction()
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) clear(view.getChildAt(i))
        }
        clear(content)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && w != renderedWidth) post { state?.let { if (width != renderedWidth) render(it) } }
    }

    override fun onDetachedFromWindow() {
        clearPreview()
        releaseSound()
        super.onDetachedFromWindow()
    }

    private fun addRow(row: KeyRow, state: State, height: Int, split: Boolean, widthDp: Int) {
        val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        content.addView(line, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(height)))
        if (split) {
            fun half(keys: List<KeySpec>) = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                line.addView(this, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                keys.forEach { addView(makeKey(it, state), weighted(it.weight)) }
            }
            half(row.keys.take(row.splitAt))
            line.addView(View(context).apply { tag = "split-gap" }, LinearLayout.LayoutParams(dp(KeyboardLayouts.gapDp(widthDp)), LayoutParams.MATCH_PARENT))
            half(row.keys.drop(row.splitAt))
        } else {
            if (state.page == KeyboardPage.LETTERS && row.keys.firstOrNull()?.output?.lowercase() == "a") {
                line.addView(View(context), LinearLayout.LayoutParams(0, 1, 0.5f))
            }
            row.keys.forEach { line.addView(makeKey(it, state), weighted(it.weight)) }
            if (state.page == KeyboardPage.LETTERS && row.keys.firstOrNull()?.output?.lowercase() == "a") {
                line.addView(View(context), LinearLayout.LayoutParams(0, 1, 0.5f))
            }
        }
    }

    private fun makeKey(spec: KeySpec, state: State): KeyboardKeyView {
        val label = if (spec.action == KeyAction.SHIFT && state.capsLock) "⇪" else spec.label
        val style = when (spec.action) {
            KeyAction.ENTER -> KeyStyle.ACTION
            KeyAction.SPACE -> KeyStyle.SPACE
            KeyAction.SHIFT -> when {
                state.capsLock -> KeyStyle.ACTION
                state.shifted -> KeyStyle.MODIFIER_ACTIVE
                else -> KeyStyle.MODIFIER
            }
            KeyAction.DELETE, KeyAction.PAGE, KeyAction.EMOJI -> KeyStyle.MODIFIER
            KeyAction.TEXT -> if (spec.output == "," || spec.output == ".") KeyStyle.MODIFIER else KeyStyle.LETTER
        }
        val key = control(label, when (spec.action) {
            KeyAction.SHIFT -> "Shift"; KeyAction.DELETE -> "Backspace"; KeyAction.EMOJI -> "Emoji"
            KeyAction.PAGE -> "Switch to ${spec.page?.name?.lowercase()}"; KeyAction.SPACE -> "Space"; else -> label
        }, state, style) { actions.onKey(spec) }
        key.tag = spec
        if (spec.action == KeyAction.TEXT && spec.output.length == 1 && spec.output[0].isLetter()) {
            letterKeys.add(key)
        } else if (spec.action == KeyAction.SHIFT) {
            shiftKey = key
        }
        key.setOnClickListener { actions.onKey(key.tag as KeySpec) }
        key.alternate = if (!state.password) spec.alternate else null
        if (spec.action == KeyAction.TEXT && spec.alternate != null) key.onAlternate = {
            actions.onKey(KeySpec(spec.alternate))
        }
        if (spec.action == KeyAction.DELETE) key.onRepeat = { actions.onKey(spec) }
        if (spec.action == KeyAction.SPACE) {
            key.textSize = if (state.theme.amoled) 15f else 12f
        }
        if (spec.action == KeyAction.TEXT && state.previews && !state.password) {
            key.onPreview = { view, visible ->
                if (visible && isAttachedToWindow) {
                    handler.removeCallbacks(hidePreview)
                    previewOwner = view
                    var offsetX = 0f
                    var offsetY = 0f
                    var current: View? = view
                    while (current != null && current !== this) {
                        offsetX += current.left + current.translationX
                        offsetY += current.top + current.translationY
                        current = current.parent as? View
                    }
                    preview.label = view.text
                    preview.translationX = (offsetX + view.width / 2f - dp(29)).coerceIn(0f, (width - dp(58)).coerceAtLeast(0).toFloat())
                    preview.translationY = (offsetY - dp(58)).coerceAtLeast(0f)
                    if (preview.visibility != View.VISIBLE) preview.visibility = View.VISIBLE
                } else if (previewOwner === view) {
                    previewOwner = null
                    handler.postDelayed(hidePreview, 40)
                }
            }
        }
        return key
    }

    private fun control(
        label: String,
        description: String,
        state: State,
        style: KeyStyle = KeyStyle.LETTER,
        action: () -> Unit,
    ) = KeyboardKeyView(context).apply {
        keyStyle = style
        text = label; textSize = if (label.length > 2) 13f else 20f
        theme = state.theme
        tapFeel = state.tapFeel
        onSound = ::playTap
        feedbackEnabled = state.haptics
        contentDescription = description
        setOnClickListener { action() }
    }

    // Visual key spacing is drawn inside KeyboardKeyView so key hit targets stay edge-to-edge with zero dead zones.
    private fun weighted(weight: Float) = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, weight)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
