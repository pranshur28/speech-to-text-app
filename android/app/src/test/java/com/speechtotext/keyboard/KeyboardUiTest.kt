package com.speechtotext.keyboard

import android.app.Activity
import android.os.SystemClock
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.emoji2.emojipicker.EmojiPickerView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp")
class KeyboardUiTest {
    private fun state(page: KeyboardPage = KeyboardPage.LETTERS, haptics: Boolean = true, password: Boolean = false) =
        KeyboardSurface.State(page, false, false, password, DictationPhase.IDLE, "Enter", haptics, true, "auto", "Ready")

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun create(page: KeyboardPage = KeyboardPage.LETTERS, haptics: Boolean = true, password: Boolean = false): Pair<KeyboardSurface, EditText> {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor = EditText(activity).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE }
        val connection = editor.onCreateInputConnection(EditorInfo())!!
        val surface = KeyboardSurface(activity, object : KeyboardSurface.Actions {
            override fun onKey(spec: KeySpec) {
                if (spec.action == KeyAction.TEXT) connection.commitText(spec.output, 1)
                if (spec.action == KeyAction.SPACE) connection.commitText(" ", 1)
            }
            override fun onSettings() { }
            override fun onMic() { }
        })
        activity.setContentView(surface)
        surface.render(state(page, haptics, password))
        val width = (activity.resources.configuration.screenWidthDp * activity.resources.displayMetrics.density).toInt()
        surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        surface.layout(0, 0, width, surface.measuredHeight)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        surface.layout(0, 0, width, surface.measuredHeight)
        return surface to editor
    }

    private fun key(surface: KeyboardSurface, output: String): KeyboardKeyView = descendants(surface)
        .filterIsInstance<KeyboardKeyView>().first { (it.tag as? KeySpec)?.output == output }

    @Test fun `preview settings and hide cancel timers without committing held keys`() {
        val (surface, editor) = create()
        val preview = descendants(surface).filterIsInstance<KeyPreviewView>().single()
        val now = SystemClock.uptimeMillis()
        key(surface, "h").dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 5f, 5f, 0))
        assertEquals(View.VISIBLE, preview.visibility)
        surface.dismissFeedback()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(900))
        assertEquals(View.INVISIBLE, preview.visibility)
        assertEquals("", editor.text.toString())
        surface.render(state().copy(previews = false))
        key(surface, "j").dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 5f, 5f, 0))
        assertEquals(View.INVISIBLE, preview.visibility)
        surface.dismissFeedback()
    }

    @Test fun `held delete repeats until cancellation and long press emits only its alternate`() {
        val (surface, editor) = create()
        val delete = key(surface, "⌫")
        val clock = shadowOf(android.os.Looper.getMainLooper())
        val timeout = android.view.ViewConfiguration.getLongPressTimeout().toLong()
        var deletes = 0
        delete.onRepeat = { deletes++ }
        fun send(view: View, action: Int) {
            val now = SystemClock.uptimeMillis()
            view.dispatchTouchEvent(MotionEvent.obtain(now, now, action, 10f, 10f, 0))
        }
        send(delete, MotionEvent.ACTION_DOWN)
        clock.idleFor(java.time.Duration.ofMillis(timeout + 135))
        assertEquals(3, deletes)
        send(delete, MotionEvent.ACTION_CANCEL)
        clock.idleFor(java.time.Duration.ofMillis(200))
        assertEquals(3, deletes)
        val h = key(surface, "h")
        send(h, MotionEvent.ACTION_DOWN)
        clock.idleFor(java.time.Duration.ofMillis(timeout + 50))
        send(h, MotionEvent.ACTION_UP)
        assertEquals("-", editor.text.toString())
    }

    @Test fun `drift reentry commits once but far releases and cancellations do not`() {
        val (surface, editor) = create()
        val h = key(surface, "h")
        val now = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float = 10f) {
            h.dispatchTouchEvent(MotionEvent.obtain(now, now, action, x, 10f, 0))
        }
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, -200f)
        assertFalse(h.isPressed)
        send(MotionEvent.ACTION_MOVE)
        assertTrue(h.isPressed)
        send(MotionEvent.ACTION_UP)
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_UP, -200f)
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_MOVE, -200f)
        send(MotionEvent.ACTION_MOVE)
        send(MotionEvent.ACTION_CANCEL)
        assertEquals("h", editor.text.toString())
    }

    @Test fun `overlapping thumbs dispatch through rows in either release order and newest owns preview`() {
        val (surface, editor) = create()
        val preview = descendants(surface).filterIsInstance<KeyPreviewView>().single()
        val clock = shadowOf(android.os.Looper.getMainLooper())
        val now = SystemClock.uptimeMillis()
        val keys = listOf(key(surface, "h"), key(surface, "j"))
        // Robolectric 4.17 drops ancestor offsets in MotionEvent.split. Supply raw
        // coordinates relative to the row and offset to the surface for dispatch.
        val row = keys.first().parent as ViewGroup
        val origin = android.graphics.Rect()
        surface.offsetDescendantRectToMyCoords(row, origin)
        fun send(action: Int, vararg ids: Int) {
            val props = Array(ids.size) { MotionEvent.PointerProperties().apply { id = ids[it] } }
            val coords = Array(ids.size) {
                val v = keys[ids[it]]
                val rect = android.graphics.Rect(0, 0, v.width, v.height)
                row.offsetDescendantRectToMyCoords(v, rect)
                MotionEvent.PointerCoords().apply { x = rect.exactCenterX(); y = rect.exactCenterY() }
            }
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, ids.size, props,
                coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            event.offsetLocation(origin.left.toFloat(), origin.top.toFloat())
            try { surface.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        for (first in 0..1) {
            send(MotionEvent.ACTION_DOWN, 0)
            send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 0, 1)
            assertEquals("j", preview.label)
            send(MotionEvent.ACTION_POINTER_UP or (first shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 0, 1)
            clock.idleFor(java.time.Duration.ofMillis(110))
            if (first == 0) assertEquals(View.VISIBLE, preview.visibility)
            send(MotionEvent.ACTION_UP, 1 - first)
            if (first == 0) {
                clock.idleFor(java.time.Duration.ofMillis(39))
                assertEquals(View.VISIBLE, preview.visibility)
                clock.idleFor(java.time.Duration.ofMillis(1))
                assertEquals(View.INVISIBLE, preview.visibility)
            }
        }
        assertEquals("hjjh", editor.text.toString())
        send(MotionEvent.ACTION_DOWN, 0)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 0, 1)
        send(MotionEvent.ACTION_CANCEL, 0, 1)
        surface.dismissFeedback()
        clock.idleFor(java.time.Duration.ofMillis(700))
        assertEquals(View.INVISIBLE, preview.visibility)
        assertEquals("hjjh", editor.text.toString())
    }

    @Test fun `touching a letter gives a pressed state and haptic and inserts once on release`() {
        val (surface, editor) = create()
        val key = key(surface, "a")
        val now = SystemClock.uptimeMillis()
        key.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        assertTrue(key.isPressed)
        assertEquals(HapticFeedbackConstants.KEYBOARD_TAP, shadowOf(key).lastHapticFeedbackPerformed())
        val preview = descendants(surface).first { it.contentDescription == "Pressed key preview" } as KeyPreviewView
        assertEquals(View.VISIBLE, preview.visibility)
        assertEquals("a", preview.label.toString())
        assertFalse("Showing key preview must not trigger keyboard relayout", surface.isLayoutRequested)
        key.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, 10f, 10f, 0))
        // No main-loop idle: insertion must happen in the release callback itself.
        assertEquals("a", editor.text.toString())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        assertEquals(View.INVISIBLE, preview.visibility)
        assertFalse("Hiding key preview must not trigger keyboard relayout", surface.isLayoutRequested)
        assertFalse(key.isPressed)
        assertEquals("a", editor.text.toString())
    }

    @Test fun `space touch inserts between letters on every page`() {
        for (page in KeyboardPage.values()) {
            val (surface, editor) = create(page)
            editor.setText("ab"); editor.setSelection(1)
            val space = key(surface, " ")
            assertTrue(space.width > 0 && space.height > 0)
            val now = SystemClock.uptimeMillis()
            space.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, space.width / 2f, space.height / 2f, 0))
            space.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, space.width / 2f, space.height / 2f, 0))
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
            assertEquals("Space on $page", "a b", editor.text.toString())
        }
    }

    @Test fun `shift updates output and preview without replacing a pressed space key`() {
        val (surface, editor) = create()
        val letter = key(surface, "a")
        val space = key(surface, " ")
        val now = SystemClock.uptimeMillis()
        space.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        surface.updateShift(true, false)
        assertFalse("Shift toggle must not trigger keyboard relayout", surface.isLayoutRequested)
        assertSame(letter, key(surface, "A"))
        assertSame(space, key(surface, " "))
        assertTrue(space.isPressed)
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        val preview = descendants(surface).first { it.contentDescription == "Pressed key preview" } as KeyPreviewView
        assertEquals("A", preview.label.toString())
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, 10f, 10f, 0))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        surface.updateShift(false, false)
        assertFalse("Auto-unshift must not trigger keyboard relayout", surface.isLayoutRequested)
        space.dispatchTouchEvent(MotionEvent.obtain(now, now + 150, MotionEvent.ACTION_UP, 10f, 10f, 0))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        letter.performClick()
        assertEquals("A a", editor.text.toString())
        letter.performLongClick()
        assertEquals("A a@", editor.text.toString())
    }

    @Test fun `cancel and long press do not also insert the base letter on release`() {
        val (surface, editor) = create()
        val letter = key(surface, "a")
        val now = SystemClock.uptimeMillis()
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_CANCEL, 10f, 10f, 0))
        assertEquals("", editor.text.toString())
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        letter.performLongClick()
        letter.dispatchTouchEvent(MotionEvent.obtain(now, now + 600, MotionEvent.ACTION_UP, 10f, 10f, 0))
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(200))
        assertEquals("@", editor.text.toString())
    }

    @Test fun `setup screen reserves IME space and restores padding when hidden`() {
        val activity = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        val scroll = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        val shown = android.view.WindowInsets.Builder()
            .setInsets(android.view.WindowInsets.Type.ime(), android.graphics.Insets.of(0, 0, 0, 400))
            .setInsets(android.view.WindowInsets.Type.navigationBars(), android.graphics.Insets.of(0, 0, 0, 24))
            .setVisible(android.view.WindowInsets.Type.ime(), true).build()
        scroll.dispatchApplyWindowInsets(shown)
        assertEquals(400, scroll.paddingBottom)
        val hidden = android.view.WindowInsets.Builder()
            .setInsets(android.view.WindowInsets.Type.navigationBars(), android.graphics.Insets.of(0, 0, 0, 24)).build()
        scroll.dispatchApplyWindowInsets(hidden)
        assertEquals(24, scroll.paddingBottom)
    }

    @Test fun `password presses do not expose a character preview and haptics can be disabled`() {
        val (surface, _) = create(haptics = false, password = true)
        val key = key(surface, "a")
        val now = SystemClock.uptimeMillis()
        key.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        assertNotEquals(HapticFeedbackConstants.KEYBOARD_TAP, shadowOf(key).lastHapticFeedbackPerformed())
        assertEquals(View.INVISIBLE, descendants(surface).first { it.contentDescription == "Pressed key preview" }.visibility)
    }

    @Test fun `underscore backslash comparison and math symbols insert their actual label`() {
        for ((page, symbol) in listOf(KeyboardPage.NUMBERS to "_", KeyboardPage.NUMBERS to "\\", KeyboardPage.NUMBERS to "<",
            KeyboardPage.MATH to "≤", KeyboardPage.MATH to "∫", KeyboardPage.SYMBOLS to "€")) {
            val (surface, editor) = create(page)
            key(surface, symbol).performClick()
            assertEquals(symbol, editor.text.toString())
        }
    }

    @Test fun `long pressing a letter inserts its corner symbol without the letter`() {
        val (surface, editor) = create()
        key(surface, "a").performLongClick()
        assertEquals("@", editor.text.toString())
    }

    @Test @Config(qualifiers = "w840dp-h650dp-land")
    fun `wide landscape splits letter rows but keeps one continuous space key`() {
        val (surface, _) = create()
        val gaps = descendants(surface).filter { it.tag == "split-gap" }
        assertEquals(4, gaps.size)
        assertTrue(gaps.all { it.layoutParams.width > 0 })
        assertEquals(1, descendants(surface).filterIsInstance<KeyboardKeyView>()
            .count { (it.tag as? KeySpec)?.action == KeyAction.SPACE })
    }

    @Test fun `bottom clearance grows for navigation insets and resets without accumulating`() {
        val (surface, _) = create()
        val minimum = (24 * surface.resources.displayMetrics.density).toInt()
        assertEquals(minimum, surface.paddingBottom)
        val inset = minimum + 40
        val insets = android.view.WindowInsets.Builder()
            .setInsets(android.view.WindowInsets.Type.navigationBars(), android.graphics.Insets.of(0, 0, 0, inset))
            .build()
        surface.onApplyWindowInsets(insets)
        surface.onApplyWindowInsets(insets)
        assertEquals(inset, surface.paddingBottom)
        surface.onApplyWindowInsets(android.view.WindowInsets.Builder().build())
        assertEquals(minimum, surface.paddingBottom)
    }

    @Test fun `emoji control opens the native categorized picker`() {
        val (surface, _) = create()
        surface.render(state(KeyboardPage.EMOJI))
        assertEquals(1, descendants(surface).filterIsInstance<EmojiPickerView>().size)
        assertTrue(descendants(surface).filterIsInstance<KeyboardKeyView>().any { it.text.toString() == "ABC" })
    }

    @Test fun `backspace removes a whole emoji or selected text instead of leaving fragments`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val editor = EditText(activity)
        val connection = editor.onCreateInputConnection(EditorInfo())!!
        for (emoji in listOf("👍🏽", "🇮🇳", "👨‍👩‍👧‍👦", "e\u0301")) {
            editor.setText("x$emoji"); editor.setSelection(editor.length())
            TextEditing.backspace(connection)
            assertEquals("x", editor.text.toString())
        }
        editor.setText("hello"); editor.setSelection(1, 4)
        TextEditing.backspace(connection)
        assertEquals("ho", editor.text.toString())

        // Known collapsed cursor skips the synchronous getSelectedText IPC round-trip.
        var getSelectedCalls = 0
        val spy = object : android.view.inputmethod.InputConnectionWrapper(connection, true) {
            override fun getSelectedText(flags: Int): CharSequence? {
                getSelectedCalls++
                return super.getSelectedText(flags)
            }
        }
        editor.setText("abc\r\n"); editor.setSelection(editor.length())
        TextEditing.backspace(spy, hasSelection = false)
        assertEquals("abc", editor.text.toString())
        TextEditing.backspace(spy, hasSelection = false)
        assertEquals("ab", editor.text.toString())
        assertEquals(0, getSelectedCalls)
    }

    @Test fun `editing keyboard preferences leaves the previously saved credential untouched`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("keyboard", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("api_key", "existing:encrypted-value").commit()
        KeyboardSettings(context).apply { haptics = false; previews = false; splitLayout = "off" }
        assertEquals("existing:encrypted-value", prefs.getString("api_key", null))
        assertTrue(KeyboardSettings(context).hasApiKey())
        assertFalse(KeyboardSettings(context).haptics)
        assertEquals("off", KeyboardSettings(context).splitLayout)
    }

    @Test fun `keys have edge-to-edge hit targets, no ripple drawable, and tolerate touch-slop drift`() {
        val (surface, editor) = create()
        val key = key(surface, "a")
        val params = key.layoutParams as android.widget.LinearLayout.LayoutParams
        assertEquals(0, params.leftMargin)
        assertEquals(0, params.topMargin)
        assertEquals(0, params.rightMargin)
        assertEquals(0, params.bottomMargin)
        assertNull("Key background should be canvas-drawn rather than a RippleDrawable", key.background)

        val now = SystemClock.uptimeMillis()
        // Edge tap (1px from corner) with slight drift inside touchSlop still commits on release.
        key.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1f, 1f, 0))
        key.dispatchTouchEvent(MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_MOVE, -2f, 1f, 0))
        assertTrue(key.isPressed)
        key.dispatchTouchEvent(MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, -2f, 1f, 0))
        assertEquals("a", editor.text.toString())

        // Dragging well outside touchSlop cancels the tap without inserting.
        key.dispatchTouchEvent(MotionEvent.obtain(now + 100, now + 100, MotionEvent.ACTION_DOWN, 5f, 5f, 0))
        key.dispatchTouchEvent(MotionEvent.obtain(now + 100, now + 120, MotionEvent.ACTION_MOVE, -100f, 5f, 0))
        assertFalse(key.isPressed)
        key.dispatchTouchEvent(MotionEvent.obtain(now + 100, now + 140, MotionEvent.ACTION_UP, -100f, 5f, 0))
        assertEquals("a", editor.text.toString())
    }

    @Test fun `all six retro palettes retain key positions and draw raised and pressed keys`() {
        val (surface, editor) = create()
        val original = key(surface, "a")
        val bounds = listOf(original.left, original.top, original.width, original.height)
        val themes = KeyboardTheme.entries.filter { it.retro }
        assertEquals(6, themes.size)
        for (theme in themes) {
            surface.render(state().copy(theme = theme, tapFeel = TapFeel.FIRM))
            surface.measure(View.MeasureSpec.makeMeasureSpec(surface.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            surface.layout(0, 0, surface.measuredWidth, surface.measuredHeight)
            val a = key(surface, "a")
            assertEquals(bounds, listOf(a.left, a.top, a.width, a.height))
            assertEquals(theme, a.theme)
            assertEquals("@", a.alternate)
            val canvas = android.graphics.Canvas()
            a.draw(canvas)
            val now = SystemClock.uptimeMillis()
            a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
            a.draw(canvas)
            assertEquals(TapFeel.FIRM.effect, shadowOf(a).lastHapticFeedbackPerformed())
            a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 10f, 10f, 0))
        }
        assertEquals("aaaaaa", editor.text.toString())
    }

    @Test fun `toolbar leaves keyboard switching to Android and gives the center strip more space`() {
        val (surface, _) = create()
        val views = descendants(surface)
        assertFalse(views.any { it.contentDescription == "Switch keyboard" })
        assertTrue(views.any { it.contentDescription == "Keyboard settings" })
        assertTrue(views.any { it.contentDescription == "Start dictation" })
        val waveform = views.filterIsInstance<DictationIndicator>().single()
        assertTrue(waveform.width > surface.width * 0.65f)
    }

    @Test fun `AMOLED themes use black trays with distinct bright accents and preserve input and previews`() {
        val themes = KeyboardTheme.entries.filter { it.amoled }
        assertEquals(6, themes.size)
        assertEquals(6, themes.map { it.accent }.distinct().size)
        val (surface, editor) = create()
        val width = surface.width
        val originalWidth = key(surface, "a").width
        for (theme in themes) {
            assertFalse(theme.retro)
            assertEquals(android.graphics.Color.BLACK, theme.tray)
            assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(theme.accentInk, theme.accent) >= 4.5)
            surface.render(state().copy(theme = theme))
            surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            surface.layout(0, 0, width, surface.measuredHeight)
            assertEquals(theme.tray, (surface.background as android.graphics.drawable.ColorDrawable).color)
            val a = key(surface, "a")
            assertEquals(originalWidth, a.width)
            val now = SystemClock.uptimeMillis()
            a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0))
            val preview = descendants(surface).filterIsInstance<KeyPreviewView>().single()
            assertEquals(theme.accent, (preview.background as android.graphics.drawable.GradientDrawable).color?.defaultColor)
            surface.draw(android.graphics.Canvas())
            a.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, 10f, 10f, 0))
            surface.updateStatus("", DictationPhase.RECORDING)
            surface.updateLevel(0.7f)
            surface.draw(android.graphics.Canvas())
            assertTrue(descendants(surface).filterIsInstance<KeyboardKeyView>().all { it.theme == theme })
        }
        assertEquals("aaaaaa", editor.text.toString())
    }

    @Test fun `appearance preferences persist without changing saved key or enabling sound by default`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("keyboard", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("api_key", "stored-value").commit()
        val settings = KeyboardSettings(context)
        assertEquals(KeyboardTheme.GRAPHITE, settings.theme)
        assertEquals(0, settings.clickVolume)
        settings.tapFeel = TapFeel.LIGHT
        settings.clickVolume = 35
        settings.showWaveform = false
        for (theme in KeyboardTheme.entries) {
            settings.theme = theme
            assertEquals(theme, KeyboardSettings(context).theme)
        }
        val saved = KeyboardSettings(context)
        assertEquals(35, saved.clickVolume)
        assertEquals(TapFeel.LIGHT, saved.tapFeel)
        assertFalse(saved.showWaveform)
        assertEquals("stored-value", prefs.getString("api_key", null))
    }

    @Test fun `waveform retains only recent levels and clears on reset`() {
        assertEquals(0f, pcmLevel(ByteArray(80), 80), 0f)
        assertEquals(1f, pcmLevel(byteArrayOf(0, -128), 2), 0.001f)
        assertTrue(pcmLevel(byteArrayOf(0, 2), 2) in 0.38f..0.41f)
        val history = LevelHistory()
        repeat(60) { history.append(it / 60f) }
        assertEquals(59f / 60, history.age(0), 0f)
        assertEquals(12f / 60, history.age(47), 0f)
        history.clear()
        repeat(48) { assertEquals(0f, history.age(it), 0f) }
    }

    @Test fun `dictation graphics replace text and chips until idle and ignore late levels`() {
        val (surface, _) = create()
        val indicator = descendants(surface).filterIsInstance<DictationIndicator>().single()
        val mic = descendants(surface).filterIsInstance<KeyboardKeyView>().first { it.keyStyle == KeyStyle.MIC }
        val status = descendants(surface).filterIsInstance<android.widget.TextView>().first { it.text == "Ready" }
        val strip = descendants(surface).first { it.contentDescription == "Inline autofill suggestions" }
        surface.addInlineSuggestionView(View(surface.context))
        for (phase in listOf(DictationPhase.CONNECTING, DictationPhase.RECORDING, DictationPhase.FINISHING)) {
            surface.updateStatus("", phase)
            surface.updateLevel(0.75f)
            indicator.draw(android.graphics.Canvas())
            assertEquals(phase, indicator.phase)
            assertEquals(phase.announcement, indicator.contentDescription)
            assertEquals(View.VISIBLE, indicator.visibility)
            assertEquals(View.INVISIBLE, status.visibility)
            assertEquals(View.GONE, strip.visibility)
            assertEquals(phase != DictationPhase.FINISHING, mic.isEnabled)
            assertEquals("", mic.text)
        }
        surface.updateStatus("", DictationPhase.IDLE)
        surface.updateLevel(0.75f)
        assertEquals(View.INVISIBLE, indicator.visibility)
        assertEquals(View.VISIBLE, strip.visibility)
        assertTrue(mic.isEnabled)
        surface.updateStatus("Connection lost", DictationPhase.IDLE, error = true)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals("Connection lost", status.text)
    }

    @Test fun `recording remains indicated with waveform disabled and after rebuild`() {
        val (surface, _) = create()
        surface.render(state().copy(phase = DictationPhase.RECORDING, showWaveform = false))
        val indicator = descendants(surface).filterIsInstance<DictationIndicator>().single()
        assertEquals(DictationPhase.RECORDING, indicator.phase)
        assertEquals(View.VISIBLE, indicator.visibility)
        surface.render(state(password = true))
        assertEquals(View.INVISIBLE, descendants(surface).filterIsInstance<DictationIndicator>().single().visibility)
    }

    @Test fun `Matte Graphite theme assigns distinct key styles and updates Shift and Mic styles without relayout`() {
        val (surface, _) = create()
        val letter = key(surface, "a")
        val space = key(surface, " ")
        val enter = descendants(surface).filterIsInstance<KeyboardKeyView>()
            .first { (it.tag as? KeySpec)?.action == KeyAction.ENTER }
        val shift = descendants(surface).filterIsInstance<KeyboardKeyView>()
            .first { (it.tag as? KeySpec)?.action == KeyAction.SHIFT }
        val mic = descendants(surface).filterIsInstance<KeyboardKeyView>()
            .first { it.contentDescription == "Start dictation" }

        assertEquals(KeyStyle.LETTER, letter.keyStyle)
        assertEquals(KeyStyle.SPACE, space.keyStyle)
        assertEquals(KeyStyle.ACTION, enter.keyStyle)
        assertEquals(KeyStyle.MODIFIER, shift.keyStyle)
        assertEquals(KeyStyle.MIC, mic.keyStyle)

        surface.updateShift(shifted = true, capsLock = false)
        assertEquals(KeyStyle.MODIFIER_ACTIVE, shift.keyStyle)
        surface.updateShift(shifted = true, capsLock = true)
        assertEquals(KeyStyle.ACTION, shift.keyStyle)
        surface.updateStatus("", DictationPhase.RECORDING)
        assertEquals(KeyStyle.MIC_ACTIVE, mic.keyStyle)
        assertFalse(surface.isLayoutRequested)
    }

    @Test fun `inline autofill strip displays chips and restores status when cleared`() {
        val (surface, _) = create()
        val strip = descendants(surface).first { it.contentDescription == "Inline autofill suggestions" }
        assertEquals(View.GONE, strip.visibility)

        val chip = android.widget.TextView(surface.context).apply { text = "user@example.com" }
        surface.addInlineSuggestionView(chip)
        assertEquals(View.VISIBLE, strip.visibility)
        assertTrue(descendants(strip).contains(chip))

        surface.clearInlineSuggestions()
        assertEquals(View.GONE, strip.visibility)
        assertFalse(descendants(strip).contains(chip))
    }

    @Test fun `suggestion strip updates without relayout and dispatches tapped word`() {
        val picked = mutableListOf<String>()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val surface = KeyboardSurface(activity, object : KeyboardSurface.Actions {
            override fun onKey(spec: KeySpec) { }
            override fun onSettings() { }
            override fun onMic() { }
            override fun onSuggestion(word: String) { picked.add(word) }
        })
        activity.setContentView(surface)
        surface.render(state())
        val width = (activity.resources.configuration.screenWidthDp * activity.resources.displayMetrics.density).toInt()
        surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        surface.layout(0, 0, width, surface.measuredHeight)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        surface.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        surface.layout(0, 0, width, surface.measuredHeight)

        surface.updateSuggestions(listOf("hello", "help", "here"))
        assertFalse("Showing suggestions must not trigger keyboard relayout", surface.isLayoutRequested)
        val bar = descendants(surface).first { it.contentDescription == "Word suggestions" }
        assertEquals(View.VISIBLE, bar.visibility)
        val firstChip = descendants(bar).filterIsInstance<KeyboardKeyView>().first { it.text.toString() == "hello" }
        firstChip.performClick()
        assertEquals(listOf("hello"), picked)

        surface.updateSuggestions(emptyList())
        assertEquals(View.INVISIBLE, bar.visibility)
        assertFalse("Clearing suggestions must not trigger keyboard relayout", surface.isLayoutRequested)
    }

    @Test fun `redesigned settings screen shows live status badges and dictionary summary`() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val dict = WordDictionary(context)
        dict.clearLearned()
        dict.recordWord("Kubernetes")
        dict.addShortcut("omw", "On my way!")
        val activity = Robolectric.buildActivity(SetupActivity::class.java).setup().get()
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        DictionaryWorker.shared(activity).counts { _, _ -> ready.set(true) }
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!ready.get() && System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(ready.get())
        val texts = descendants(activity.findViewById(android.R.id.content))
            .filterIsInstance<android.widget.TextView>()
            .map { it.text.toString() }
        assertTrue(texts.any { it.contains("API key") })
        assertTrue(texts.any { it.contains("Mic") })
        assertTrue(texts.any { it.contains("1 learned words") && it.contains("1 shortcuts") })
    }
}
