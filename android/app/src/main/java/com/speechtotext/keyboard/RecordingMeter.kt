package com.speechtotext.keyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.os.SystemClock
import android.animation.ValueAnimator
import kotlin.math.log10
import kotlin.math.sqrt

/** Only a normalized level crosses from the audio worker to the keyboard. */
internal fun pcmLevel(frame: ByteArray, count: Int): Float {
    if (count < 2) return 0f
    var energy = 0L
    for (i in 1 until count step 2) {
        val sample = (frame[i].toInt() shl 8) or (frame[i - 1].toInt() and 255)
        energy += sample * sample
    }
    val rms = sqrt(energy.toDouble() / (count / 2)) / 32768
    return ((20 * log10(rms.coerceAtLeast(0.001)) + 60) / 60).toFloat().coerceIn(0f, 1f)
}

enum class DictationPhase(val announcement: String) {
    IDLE(""),
    CONNECTING("Starting microphone"),
    RECORDING("Recording. Use Stop to finish"),
    FINISHING("Finishing dictation")
}

/** Fixed history of 80 ms RMS values, oldest on the left. No PCM is retained. */
internal class LevelHistory {
    private val levels = FloatArray(48)
    private var next = 0

    fun append(level: Float) {
        levels[next] = level.coerceIn(0f, 1f)
        next = (next + 1) % levels.size
    }

    fun age(index: Int) = levels[(next + levels.lastIndex - index) % levels.size]
    fun clear() { levels.fill(0f); next = 0 }
}

@android.annotation.SuppressLint("ViewConstructor") // Created with the active keyboard palette.
internal class DictationIndicator(
    context: Context, private val theme: KeyboardTheme, private val showWaveform: Boolean,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val density = resources.displayMetrics.density
    private val history = LevelHistory()
    private var lastSample = 0L
    var phase = DictationPhase.IDLE
        private set

    init {
        visibility = INVISIBLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    fun show(next: DictationPhase) {
        if (phase == next) return
        phase = next
        history.clear()
        lastSample = 0L
        visibility = if (next == DictationPhase.IDLE) INVISIBLE else VISIBLE
        contentDescription = next.announcement
        invalidate()
    }

    fun update(level: Float) {
        if (phase != DictationPhase.RECORDING || !showWaveform) return
        history.append(level)
        lastSample = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val now = SystemClock.uptimeMillis()
        val animate = ValueAnimator.areAnimatorsEnabled()
        val progress = if (animate) (now % 960) / 960f else 0f
        paint.style = Paint.Style.FILL
        paint.color = if (theme.amoled) theme.accent else theme.trayInk
        when (phase) {
            DictationPhase.IDLE -> return
            DictationPhase.CONNECTING -> {
                for (i in -1..1) {
                    val pulse = kotlin.math.cos((progress - i / 3f) * 2 * Math.PI).toFloat()
                    canvas.drawCircle(cx + i * 15 * density, cy, (3.5f + pulse) * density, paint)
                }
            }
            DictationPhase.FINISHING -> {
                val radius = minOf(10 * density, cy * 0.75f)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3 * density
                canvas.drawArc(cx-radius, cy-radius, cx+radius, cy+radius, progress * 360, 260f, false, paint)
            }
            DictationPhase.RECORDING -> {
                // A steady recording dot remains visible even in silence.
                val start = 14 * density
                canvas.drawCircle(if (showWaveform) start else cx, cy, 5 * density, paint)
                if (!showWaveform) return
                val span = width - 3 * start
                if (span <= 0) return
                val count = (span / (5 * density)).toInt().coerceIn(2, 47)
                val step = span / count
                paint.strokeWidth = minOf(3.2f * density, step * 0.68f)
                val fraction = if (animate) ((now - lastSample) / 80f).coerceIn(0f, 1f) else 1f
                for (i in 0 until count) {
                    val level = history.age(i + 1) * (1 - fraction) + history.age(i) * fraction
                    val x = width - start - i * step
                    val half = maxOf(0.5f, cy * 0.78f * level)
                    paint.alpha = 255 - i * 140 / count
                    canvas.drawLine(x, cy - half, x, cy + half, paint)
                }
                if (fraction >= 1f || lastSample == 0L) return
            }
        }
        if (animate && isShown) postInvalidateOnAnimation()
    }
}
