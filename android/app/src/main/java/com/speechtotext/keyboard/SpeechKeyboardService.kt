package com.speechtotext.keyboard

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Icon
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.inline.InlinePresentationSpec
import androidx.annotation.RequiresApi
import androidx.autofill.inline.UiVersions
import androidx.autofill.inline.common.TextViewStyle
import androidx.autofill.inline.common.ViewStyle
import androidx.autofill.inline.v1.InlineSuggestionUi

class SpeechKeyboardService : InputMethodService() {
    private var page = KeyboardPage.LETTERS
    private var shift = false
    private var capsLock = false
    private var lastShift = 0L
    private var password = false
    private var editor: EditorInfo? = null
    private var root: KeyboardSurface? = null
    private var session: DictationSession? = null
    private var generation = 0L
    private var inlineGeneration = 0L
    private var phase = DictationPhase.IDLE
    private var composing = ""
    private var composingStart = -1
    private var expectedSelection = -1
    private var selectionStart = -1
    private var selectionEnd = -1
    private var segmentPrefix = ""
    private val currentWord = StringBuilder()
    private val dictionary by lazy { DictionaryWorker.shared(this) }
    private val settings by lazy { KeyboardSettings(this) }
    private var suggestionsEnabled = false
    private val preferencesChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == "suggestions") {
            suggestionsEnabled = settings.suggestions
            clearWordBuffer()
        }
    }
    private val dictionaryChanged: () -> Unit = { clearWordBuffer() }
    private val pendingCarets = ArrayDeque<Int>()

    override fun onCreate() {
        super.onCreate()
        suggestionsEnabled = settings.suggestions
        settings.observe(preferencesChanged)
        dictionary.onDictionaryChanged = dictionaryChanged
    }

    private fun canSuggest(): Boolean {
        val info = editor ?: return false
        return suggestionsEnabled && !password &&
            info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS == 0
    }

    private fun learn(word: String) {
        val info = editor ?: return
        if (canSuggest() && (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) == 0) {
            dictionary.learn(word)
        }
    }

    override fun onCreateInputView(): View {
        return KeyboardSurface(this, object : KeyboardSurface.Actions {
            override fun onKey(spec: KeySpec) { handleKey(spec) }
            override fun onSettings() { cancelDictation(); openSettings() }
            override fun onMic() { toggleMic() }
            override fun onSuggestion(word: String) { applySuggestion(word) }
        }).also { root = it; rebuild() }
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        cancelDictation()
        clearInlineSuggestions()
        clearWordBuffer()
        super.onStartInput(attribute, restarting)
        editor = attribute
        selectionStart = attribute?.initialSelStart ?: -1
        selectionEnd = attribute?.initialSelEnd ?: -1
        password = EditorPolicy.isPassword(attribute?.inputType ?: 0)
        page = if (EditorPolicy.isNumeric(attribute?.inputType ?: 0)) KeyboardPage.NUMBERS else KeyboardPage.LETTERS
        capsLock = false
        shift = !password && ((attribute?.inputType ?: 0) and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        rebuild()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clearWordBuffer()
        dictionary.flush()
        cancelDictation(); root?.dismissFeedback()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        cancelDictation(); clearInlineSuggestions(); clearWordBuffer(); root?.dismissFeedback()
        super.onFinishInput()
        editor = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        cancelDictation(); root?.dismissFeedback()
        clearWordBuffer()
        super.onConfigurationChanged(newConfig)
        rebuild()
    }

    override fun onDestroy() {
        cancelDictation(); root?.dismissFeedback()
        settings.stopObserving(preferencesChanged)
        if (dictionary.onDictionaryChanged === dictionaryChanged) dictionary.onDictionaryChanged = null
        clearWordBuffer()
        dictionary.flush()
        root?.releaseSound()
        super.onDestroy()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
                                   candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        // Editors can acknowledge several rapid commits in one selection update.
        if (currentWord.isNotEmpty() || pendingCarets.isNotEmpty()) {
            val index = pendingCarets.indexOf(newSelEnd)
            if (newSelStart != newSelEnd || (index < 0 && newSelEnd != selectionEnd)) {
                clearWordBuffer()
            } else if (index >= 0) {
                repeat(index + 1) { pendingCarets.removeFirst() }
            }
        }
        selectionStart = newSelStart
        selectionEnd = newSelEnd
        if (session != null && EditorPolicy.cursorLeftDictation(newSelStart, newSelEnd, expectedSelection, candidatesEnd)) {
            cancelDictation()
            setStatus("Cursor moved — tap Mic to continue")
        }
    }

    private fun rebuild() {
        val enter = if ((editor?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) "Enter"
            else EditorPolicy.actionLabel(editor?.imeOptions ?: 0)
        root?.render(KeyboardSurface.State(
            page, shift, capsLock, password, phase, enter,
            settings.haptics, settings.previews, settings.splitLayout,
            when {
                password -> "Password — typing only"
                page == KeyboardPage.NUMBERS -> "Numbers & punctuation · 1/3"
                page == KeyboardPage.SYMBOLS -> "Symbols & currency · 2/3"
                page == KeyboardPage.MATH -> "Mathematics · 3/3"
                page == KeyboardPage.EMOJI -> "Emoji · hold for variants"
                else -> "Hold a key for its symbol"
            },
            settings.theme, settings.tapFeel, settings.clickVolume, settings.showWaveform,
        ))
    }

    private fun handleKey(spec: KeySpec) {
        when (spec.action) {
            KeyAction.TEXT -> type(spec.output)
            KeyAction.SPACE -> type(" ")
            KeyAction.DELETE -> delete()
            KeyAction.ENTER -> enter()
            KeyAction.PAGE, KeyAction.EMOJI -> {
                cancelDictation()
                page = spec.page ?: KeyboardPage.EMOJI
                rebuild()
            }
            KeyAction.SHIFT -> {
                cancelDictation()
                val now = SystemClock.uptimeMillis()
                if (now - lastShift < 350 && shift) { capsLock = true; shift = true }
                else if (capsLock) { capsLock = false; shift = false }
                else shift = !shift
                lastShift = now
                root?.updateShift(shift, capsLock)
            }
        }
    }

    private fun type(value: String) {
        cancelDictationForEditing()
        if (currentInputConnection?.commitText(value, 1) != true) {
            clearWordBuffer()
            setStatus("Tap a text field first")
            return
        }
        updateWordBufferOnType(value)
        if (shift && !capsLock && value.any { it.isLetter() }) {
            shift = false
            root?.updateShift(shift, capsLock)
        }
    }

    private fun delete() {
        cancelDictationForEditing()
        val connection = currentInputConnection ?: return
        val hasSelection = if (selectionStart >= 0 && selectionEnd >= 0) selectionStart != selectionEnd else null
        TextEditing.backspace(connection, hasSelection)
        if (hasSelection == true) {
            clearWordBuffer()
        } else if (currentWord.isNotEmpty()) {
            expectCaret(-1)
            currentWord.deleteCharAt(currentWord.length - 1)
            refreshSuggestions()
        }
    }

    private fun enter() {
        cancelDictationForEditing()
        commitWordToDictionary()
        val info = editor ?: return
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
            action !in setOf(EditorInfo.IME_ACTION_NONE, EditorInfo.IME_ACTION_UNSPECIFIED)) {
            currentInputConnection?.performEditorAction(action)
        } else currentInputConnection?.commitText("\n", 1)
    }

    private fun toggleMic() {
        if (session != null) {
            if (phase != DictationPhase.FINISHING) {
                setPhase(DictationPhase.FINISHING)
                session?.stop()
            }
            return
        }
        if (password || !isInputViewShown) return
        val connection = currentInputConnection ?: return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setStatus("Allow microphone in Settings"); openSettings(); return
        }
        if (!settings.hasApiKey()) { setStatus("Add a Deepgram key in Settings"); openSettings(); return }
        if (selectionStart < 0) { setStatus("Tap the text field again before dictating"); return }
        // Avoid replacing a selection just by starting dictation.
        if (selectionStart != selectionEnd || !connection.getSelectedText(0).isNullOrEmpty()) {
            setStatus("Place the cursor before dictating"); return
        }
        clearWordBuffer()
        val token = ++generation
        expectedSelection = selectionStart
        session = DictationSession(settings::readApiKey, settings.engine, object : DictationSession.Listener {
            override fun onListening() {
                if (generation == token && phase == DictationPhase.CONNECTING) setPhase(DictationPhase.RECORDING)
            }
            override fun onLevel(level: Float) {
                if (generation == token && phase == DictationPhase.RECORDING) root?.updateLevel(level)
            }
            override fun onTranscript(event: TranscriptEvent) {
                if (generation != token || !isInputViewShown) return
                applyTranscript(event)
            }
            override fun onFinished(error: String?) {
                if (generation != token) return
                session = null; phase = DictationPhase.IDLE
                finishComposition()
                setStatus(error ?: "", error != null)
            }
        })
        setPhase(DictationPhase.CONNECTING)
        try { session?.start() } catch (_: Exception) {
            cancelDictation(); setStatus("Could not connect. Check your connection and settings.")
        }
    }

    private fun applyTranscript(event: TranscriptEvent) {
        val connection = currentInputConnection ?: run { cancelDictation(); return }
        if (composing.isEmpty()) {
            composingStart = selectionStart
            val previous = connection.getTextBeforeCursor(1, 0)?.lastOrNull()
            segmentPrefix = if (previous != null && !previous.isWhitespace() && previous !in "([{/@-_") " " else ""
        }
        val target = segmentPrefix + event.text
        expectedSelection = if (composingStart >= 0) composingStart + target.length else -1
        composing = target
        if (!connection.setComposingText(target, 1)) {
            cancelDictation(); setStatus("This field rejected dictation"); return
        }
        if (event.final) {
            // Commit the current composing region, without synthetic deletes or clipboard writes.
            connection.finishComposingText()
            selectionStart = expectedSelection
            selectionEnd = expectedSelection
            composing = ""; segmentPrefix = ""; composingStart = -1
        }
    }

    private fun finishComposition() {
        if (composing.isNotEmpty()) currentInputConnection?.finishComposingText()
        composing = ""; segmentPrefix = ""; composingStart = -1; expectedSelection = -1
    }

    private fun cancelDictationForEditing() {
        if (session != null || composing.isNotEmpty()) cancelDictation()
    }

    private fun cancelDictation() {
        generation++
        session?.cancel(); session = null; phase = DictationPhase.IDLE
        finishComposition()
        setStatus(if (password) "Password — typing only" else "")
    }

    private fun openSettings() {
        startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @RequiresApi(Build.VERSION_CODES.R)
    @SuppressLint("RestrictedApi")
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest {
        val density = resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()
        val chipStyle = InlineSuggestionUi.newStyleBuilder()
            .setSingleIconChipStyle(
                ViewStyle.Builder()
                    .setBackground(Icon.createWithResource(this, R.drawable.bg_inline_chip))
                    .setPadding(px(8), px(4), px(8), px(4))
                    .build()
            )
            .setChipStyle(
                ViewStyle.Builder()
                    .setBackground(Icon.createWithResource(this, R.drawable.bg_inline_chip))
                    .setPadding(px(12), px(4), px(12), px(4))
                    .build()
            )
            .setTitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(Color.rgb(242, 244, 248))
                    .setTextSize(13f)
                    .build()
            )
            .setSubtitleStyle(
                TextViewStyle.Builder()
                    .setTextColor(Color.rgb(154, 164, 184))
                    .setTextSize(11f)
                    .build()
            )
            .build()
        val stylesBundle = UiVersions.newStylesBuilder().addStyle(chipStyle).build()
        val spec = InlinePresentationSpec.Builder(Size(px(56), px(34)), Size(px(260), px(36)))
            .setStyle(stylesBundle)
            .build()
        return InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(InlineSuggestionsRequest.SUGGESTION_COUNT_UNLIMITED)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        val token = ++inlineGeneration
        root?.clearInlineSuggestions()
        val suggestions = response.inlineSuggestions
        if (suggestions.isEmpty()) return true
        val heightPx = (36 * resources.displayMetrics.density).toInt()
        val size = Size(ViewGroup.LayoutParams.WRAP_CONTENT, heightPx)
        for (suggestion in suggestions) {
            suggestion.inflate(this, size, mainExecutor) { view ->
                if (view != null && inlineGeneration == token) {
                    root?.addInlineSuggestionView(view)
                }
            }
        }
        return true
    }

    private fun applySuggestion(word: String) {
        cancelDictationForEditing()
        val connection = currentInputConnection ?: return
        val prefix = currentWord.toString()
        clearWordBuffer()
        if (!canSuggest() || prefix.isEmpty() || selectionStart != selectionEnd ||
            connection.getTextBeforeCursor(prefix.length, 0)?.toString() != prefix ||
            !connection.getSelectedText(0).isNullOrEmpty()) return
        connection.beginBatchEdit()
        try {
            if (!connection.deleteSurroundingText(prefix.length, 0)) return
            if (!connection.commitText("$word ", 1)) return
        } finally {
            connection.endBatchEdit()
        }
        learn(word)
        if (shift && !capsLock) {
            shift = false
            root?.updateShift(shift, capsLock)
        }
    }

    private fun updateWordBufferOnType(value: String) {
        if (!canSuggest()) {
            clearWordBuffer()
            return
        }
        expectCaret(value.length)
        if (value.length == 1 && (value[0].isLetter() || value[0] == '\'' || value[0] == '-')) {
            if (currentWord.length >= 40) { clearWordBuffer(); return }
            currentWord.append(value)
            refreshSuggestions()
        } else {
            commitWordToDictionary(keepCarets = true)
        }
    }

    private fun commitWordToDictionary(keepCarets: Boolean = false) {
        if (currentWord.length >= 2) learn(currentWord.toString())
        clearWordBuffer(keepCarets)
    }

    private fun expectCaret(delta: Int) {
        val base = pendingCarets.lastOrNull() ?: minOf(selectionStart, selectionEnd)
        if (pendingCarets.size >= 64) pendingCarets.removeFirst()
        if (base >= 0) pendingCarets.addLast(base + delta)
    }

    private fun refreshSuggestions() {
        root?.updateSuggestions(emptyList())
        if (!canSuggest() || currentWord.isEmpty()) {
            clearWordBuffer()
            return
        }
        val prefix = currentWord.toString()
        val field = editor
        dictionary.search(prefix) { words ->
            if (editor === field && canSuggest() && currentWord.toString() == prefix && isInputViewShown) {
                root?.updateSuggestions(words)
            }
        }
    }

    private fun clearWordBuffer(keepCarets: Boolean = false) {
        if (!keepCarets) pendingCarets.clear()
        dictionary.invalidate()
        currentWord.setLength(0)
        root?.updateSuggestions(emptyList())
    }

    private fun clearInlineSuggestions() {
        inlineGeneration++
        root?.clearInlineSuggestions()
    }

    private fun setPhase(next: DictationPhase) {
        phase = next
        root?.updateStatus("", phase)
    }

    private fun setStatus(value: String, error: Boolean = false) {
        root?.updateStatus(value, phase, error)
    }
}
