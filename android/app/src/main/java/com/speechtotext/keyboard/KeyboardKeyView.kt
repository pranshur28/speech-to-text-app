package com.speechtotext.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button

/** Visual role for Matte Graphite keycap rendering. */
enum class KeyStyle {
    LETTER,
    MODIFIER,
    MODIFIER_ACTIVE,
    SPACE,
    ACTION,
    TOOLBAR,
    MIC,
    MIC_ACTIVE,
}

/**
 * Lightweight canvas-drawn key view:
 * - Draws its own inset rounded Matte Graphite keycap + subtle drop shadow (zero dead zones, no RippleDrawable).
 * - Handles touch/slop/long-press directly without allocating synthetic MotionEvent objects.
 * - Label & style updates only invalidate without triggering TextView relayout.
 */
class KeyboardKeyView(context: Context) : View(context) {
    var theme = KeyboardTheme.GRAPHITE
        set(value) {
            if (field == value) return
            field = value
            applyStylePaint()
            invalidate()
        }
    var tapFeel = TapFeel.STANDARD
    var onSound: (() -> Unit)? = null
    var feedbackEnabled = true
    var alternate: String? = null
    var onPreview: ((KeyboardKeyView, Boolean) -> Unit)? = null
    var onAlternate: (() -> Unit)? = null
    var onRepeat: (() -> Unit)? = null
    private var tracking = false
    private var longPressConsumed = false
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val insetX = dp(2.5f)
    private val insetY = dp(3.5f)
    private val shadowOffsetY = dp(1.5f)
    private val keyCornerRadius = dp(8f)
    private val pillCornerRadius = dp(16f)
    private val keyRect = RectF()
    private val shadowRect = RectF()
    private val regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(10, 11, 16)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(2f)
        strokeCap = Paint.Cap.ROUND
    }
    private var flatFace = Color.BLACK
    private var flatPressed = Color.BLACK
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = 0x55ffffff
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(42, 46, 56)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(242, 244, 248)
        textSize = sp(20f)
        textAlign = Paint.Align.CENTER
        typeface = regularTypeface
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(139, 147, 166)
        textSize = sp(10f)
        textAlign = Paint.Align.RIGHT
    }
    var keyStyle: KeyStyle = KeyStyle.LETTER
        set(value) {
            if (field == value) return
            field = value
            applyStylePaint()
            invalidate()
        }
    var text: CharSequence = ""
        set(value) {
            if (field.toString() == value.toString()) return
            field = value
            invalidate()
        }
    var textSize: Float = 20f
        set(value) {
            if (field == value) return
            field = value
            labelPaint.textSize = sp(value)
            invalidate()
        }
    fun setText(resId: Int) { text = context.getString(resId) }

    private val repeat = object : Runnable {
        override fun run() {
            if (!isPressed || !isAttachedToWindow) return
            onRepeat?.invoke()
            handler.postDelayed(this, 65)
        }
    }
    private val longPressRunnable = Runnable {
        if (isPressed && isAttachedToWindow && hasLongPressAction()) {
            performLongClick()
        }
    }

    init {
        isSoundEffectsEnabled = false
        isClickable = true
        isLongClickable = true
        minimumWidth = 0
        minimumHeight = 0
        stateListAnimator = null
        setOnLongClickListener {
            when {
                onRepeat != null -> {
                    onRepeat?.invoke()
                    if (isPressed) handler.postDelayed(repeat, 65)
                    true
                }
                onAlternate != null -> {
                    if (feedbackEnabled) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onPreview?.invoke(this, false)
                    onAlternate?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    private fun hasLongPressAction(): Boolean = onRepeat != null || onAlternate != null

    private fun withinSlop(event: MotionEvent) =
        event.x >= -touchSlop && event.y >= -touchSlop &&
            event.x < width + touchSlop && event.y < height + touchSlop

    // Direct touch handling avoids synthetic MotionEvent allocations and tolerates minor finger drift within touchSlop.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                longPressConsumed = false
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(repeat)
                isPressed = true
                invalidate()
                onPreview?.invoke(this, true)
                if (feedbackEnabled) performHapticFeedback(tapFeel.effect)
                onSound?.invoke()
                if (hasLongPressAction()) handler.postDelayed(longPressRunnable, longPressTimeout)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return true
                val inside = withinSlop(event)
                if (inside && !isPressed && !longPressConsumed) {
                    // Restore the tap only. A drag must never restart repeat or long press.
                    isPressed = true
                    invalidate()
                    onPreview?.invoke(this, true)
                } else if (!inside && isPressed) {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(repeat)
                    isPressed = false
                    invalidate()
                    onPreview?.invoke(this, false)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(repeat)
                val click = tracking && !longPressConsumed && withinSlop(event)
                tracking = false
                isPressed = false
                invalidate()
                onPreview?.invoke(this, false)
                if (click) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                tracking = false
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(repeat)
                isPressed = false
                invalidate()
                onPreview?.invoke(this, false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun performLongClick(): Boolean {
        val consumed = super.performLongClick()
        longPressConsumed = consumed
        return consumed
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
        info.text = text
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = insetX
        val top = insetY
        val right = (width - insetX).coerceAtLeast(left)
        val bottom = (height - insetY).coerceAtLeast(top)
        if (theme.retro) {
            val depth = dp(3f)
            val travel = if (isPressed) dp(2.5f) else 0f
            shadowRect.set(left, top + depth, right, bottom + dp(1f))
            canvas.drawRoundRect(shadowRect, keyCornerRadius, keyCornerRadius, shadowPaint)
            keyRect.set(left, top + travel, right, bottom - dp(2f) + travel)
            canvas.drawRoundRect(keyRect, keyCornerRadius, keyCornerRadius, backgroundPaint)
            keyRect.inset(dp(0.8f), dp(0.8f))
            canvas.drawRoundRect(keyRect, keyCornerRadius, keyCornerRadius, rim)
            canvas.save()
            canvas.translate(0f, travel - dp(1f))
            drawLabel(canvas, right, top)
            canvas.restore()
            return
        }
        if (theme.amoled) {
            backgroundPaint.color = if (isPressed) flatPressed else flatFace
            if (keyStyle == KeyStyle.MIC || keyStyle == KeyStyle.MIC_ACTIVE) {
                canvas.drawCircle(width / 2f, height / 2f, minOf(right - left, bottom - top) / 2f, backgroundPaint)
            } else {
                keyRect.set(left, top, right, bottom)
                canvas.drawRoundRect(keyRect, keyCornerRadius, keyCornerRadius, backgroundPaint)
            }
            drawLabel(canvas, right, top)
            return
        }
        val radius = when (keyStyle) {
            KeyStyle.SPACE, KeyStyle.ACTION, KeyStyle.TOOLBAR, KeyStyle.MIC, KeyStyle.MIC_ACTIVE ->
                minOf(pillCornerRadius, (bottom - top) / 2f)
            else -> keyCornerRadius
        }
        val hasShadow = keyStyle != KeyStyle.TOOLBAR && !isPressed
        if (hasShadow && bottom > top) {
            shadowRect.set(left, top + shadowOffsetY, right, bottom + shadowOffsetY)
            canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
        }
        keyRect.set(left, top, right, bottom)
        backgroundPaint.color = fillColor(isPressed)
        canvas.drawRoundRect(keyRect, radius, radius, backgroundPaint)
        drawLabel(canvas, right, top)
    }

    private fun drawLabel(canvas: Canvas, right: Float, top: Float) {
        if (keyStyle == KeyStyle.MIC_ACTIVE) {
            val x = width / 2f
            val y = height / 2f
            iconPaint.color = labelPaint.color
            iconPaint.style = Paint.Style.FILL
            canvas.drawRoundRect(x - dp(8f), y - dp(8f), x + dp(8f), y + dp(8f), dp(2f), dp(2f), iconPaint)
            return
        }
        if (keyStyle == KeyStyle.MIC) {
            val x = width / 2f
            val y = height / 2f
            iconPaint.color = labelPaint.color
            iconPaint.style = Paint.Style.FILL
            canvas.drawRoundRect(x - dp(4f), y - dp(11f), x + dp(4f), y + dp(3f), dp(4f), dp(4f), iconPaint)
            iconPaint.style = Paint.Style.STROKE
            canvas.drawArc(x - dp(8f), y - dp(9f), x + dp(8f), y + dp(7f), 0f, 180f, false, iconPaint)
            canvas.drawLine(x, y + dp(7f), x, y + dp(11f), iconPaint)
            canvas.drawLine(x - dp(4f), y + dp(11f), x + dp(4f), y + dp(11f), iconPaint)
            return
        }
        val label = text.toString()
        if (label.isNotEmpty()) {
            val metrics = labelPaint.fontMetrics
            val baseline = height / 2f - (metrics.ascent + metrics.descent) / 2f
            if (theme.retro && label.length > 1) {
                val available = (width - dp(8f)).coerceAtLeast(1f)
                labelPaint.textScaleX = (available / labelPaint.measureText(label)).coerceIn(0.65f, 1f)
            }
            canvas.drawText(label, width / 2f, baseline, labelPaint)
            labelPaint.textScaleX = 1f
        }
        alternate?.let { canvas.drawText(it, right - dp(5f), top + dp(11f), hintPaint) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (theme.retro) applyStylePaint()
    }

    private fun applyStylePaint() {
        if (theme.retro) {
            val face: Int
            val ink: Int
            when (keyStyle) {
                KeyStyle.LETTER, KeyStyle.SPACE -> { face = theme.face; ink = theme.ink }
                KeyStyle.MODIFIER, KeyStyle.TOOLBAR -> { face = theme.modifier; ink = theme.modifierInk }
                KeyStyle.MIC_ACTIVE -> { face = 0xffa1232d.toInt(); ink = Color.WHITE }
                else -> { face = theme.accent; ink = theme.accentInk }
            }
            labelPaint.color = ink
            labelPaint.typeface = retroFont
            hintPaint.color = ColorUtils.blendARGB(face, ink, 0.72f)
            shadowPaint.color = ColorUtils.blendARGB(face, Color.BLACK, 0.37f)
            if (height > 0) backgroundPaint.shader = LinearGradient(0f, 0f, 0f, height.toFloat(),
                ColorUtils.blendARGB(face, Color.WHITE, 0.12f),
                ColorUtils.blendARGB(face, Color.BLACK, 0.05f), Shader.TileMode.CLAMP)
            return
        }
        backgroundPaint.shader = null
        if (theme.amoled) {
            val accented = when (keyStyle) {
                KeyStyle.ACTION, KeyStyle.MIC, KeyStyle.MIC_ACTIVE, KeyStyle.MODIFIER_ACTIVE -> true
                else -> false
            }
            flatFace = when {
                accented -> theme.accent
                keyStyle == KeyStyle.MODIFIER || keyStyle == KeyStyle.TOOLBAR -> theme.modifier
                else -> theme.face
            }
            flatPressed = if (accented) ColorUtils.blendARGB(flatFace, Color.BLACK, 0.2f)
                else ColorUtils.blendARGB(flatFace, theme.accent, 0.22f)
            labelPaint.color = if (accented) theme.accentInk else theme.ink
            labelPaint.typeface = mediumTypeface
            hintPaint.color = 0xffa6a6a6.toInt()
            return
        }
        shadowPaint.color = Color.rgb(10, 11, 16)
        hintPaint.color = Color.rgb(139, 147, 166)
        labelPaint.color = when (keyStyle) {
            KeyStyle.SPACE -> Color.rgb(142, 151, 170)
            KeyStyle.MODIFIER -> Color.rgb(212, 218, 232)
            KeyStyle.ACTION, KeyStyle.MIC_ACTIVE -> Color.WHITE
            KeyStyle.MIC -> Color.rgb(207, 224, 255)
            KeyStyle.TOOLBAR -> Color.rgb(206, 214, 230)
            else -> Color.rgb(242, 244, 248)
        }
        labelPaint.typeface = when (keyStyle) {
            KeyStyle.ACTION, KeyStyle.MIC, KeyStyle.MIC_ACTIVE, KeyStyle.MODIFIER_ACTIVE -> mediumTypeface
            else -> regularTypeface
        }
    }

    private fun fillColor(pressed: Boolean): Int = when (keyStyle) {
        KeyStyle.LETTER -> if (pressed) Color.rgb(66, 74, 94) else Color.rgb(42, 46, 56)
        KeyStyle.MODIFIER -> if (pressed) Color.rgb(48, 54, 69) else Color.rgb(29, 32, 40)
        KeyStyle.MODIFIER_ACTIVE -> if (pressed) Color.rgb(74, 96, 143) else Color.rgb(57, 75, 114)
        KeyStyle.SPACE -> if (pressed) Color.rgb(59, 66, 84) else Color.rgb(37, 41, 51)
        KeyStyle.ACTION -> if (pressed) Color.rgb(108, 147, 255) else Color.rgb(79, 124, 255)
        KeyStyle.TOOLBAR -> if (pressed) Color.rgb(45, 50, 64) else Color.rgb(28, 31, 39)
        KeyStyle.MIC -> if (pressed) Color.rgb(53, 69, 106) else Color.rgb(37, 48, 74)
        KeyStyle.MIC_ACTIVE -> if (pressed) Color.rgb(240, 104, 119) else Color.rgb(224, 79, 95)
    }

    override fun onDetachedFromWindow() {
        cancelInteraction()
        super.onDetachedFromWindow()
    }

    fun cancelInteraction() {
        tracking = false
        handler.removeCallbacksAndMessages(null)
        isPressed = false
        invalidate()
    }

    companion object {
        private val retroFont = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density
    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
