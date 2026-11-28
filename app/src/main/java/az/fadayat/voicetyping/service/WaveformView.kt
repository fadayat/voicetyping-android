package az.fadayat.voicetyping.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal class WaveformView(context: Context) : View(context) {
    enum class Mode {
        IDLE,
        RECORDING,
        PROCESSING,
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val barHeights = FloatArray(BAR_COUNT) { RESTING_LEVEL }
    private var mode = Mode.IDLE
    private var targetLevel = 0f
    private var phase = 0f
    private var animator: ValueAnimator? = null

    fun setBarColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidate()
        }
    }

    fun setVisualState(newMode: Mode, level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        val modeChanged = mode != newMode
        mode = newMode
        targetLevel = clamped

        if (newMode == Mode.IDLE) {
            stopAnimator()
            for (i in barHeights.indices) barHeights[i] = RESTING_LEVEL
            invalidate()
        } else if (isAttachedToWindow && (modeChanged || animator == null)) {
            startAnimator()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode != Mode.IDLE) {
            startAnimator()
        }
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availWidth = (width - paddingLeft - paddingRight).toFloat()
        val availHeight = (height - paddingTop - paddingBottom).toFloat()
        if (availWidth <= 0f || availHeight <= 0f) return

        val step = availWidth / BAR_COUNT
        val barWidth = (step * 0.45f).coerceIn(dp(3f), dp(6f))
        val cornerRadius = barWidth / 2f
        val centerY = paddingTop + availHeight / 2f
        val minHeight = barWidth
        val maxHeight = availHeight.coerceAtLeast(minHeight)

        for (index in 0 until BAR_COUNT) {
            val fraction = barHeights[index].coerceIn(RESTING_LEVEL, 1f)
            val barH = minHeight + (maxHeight - minHeight) * fraction
            val centerX = paddingLeft + step * (index + 0.5f)
            rect.set(
                centerX - barWidth / 2f,
                centerY - barH / 2f,
                centerX + barWidth / 2f,
                centerY + barH / 2f,
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        }
    }

    private fun startAnimator() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                advanceFrame()
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimator() {
        animator?.cancel()
        animator = null
    }

    private fun advanceFrame() {
        phase += if (mode == Mode.RECORDING) 0.28f else 0.16f
        if (phase > TWO_PI) phase -= TWO_PI

        val centerIndex = (BAR_COUNT - 1) / 2f
        for (i in 0 until BAR_COUNT) {
            val desired = when (mode) {
                Mode.IDLE -> RESTING_LEVEL
                Mode.RECORDING -> {
                    val distanceWeight = 1f - (abs(i - centerIndex) / (centerIndex + 1f)) * 0.45f
                    val wave = (0.5f + 0.5f * sin(phase + i * 0.7f)).toFloat()
                    val floor = 0.10f + 0.08f * wave
                    val modulated = targetLevel * distanceWeight * (0.55f + 0.45f * wave)
                    maxOf(floor, modulated).coerceIn(RESTING_LEVEL, 1f)
                }
                Mode.PROCESSING -> {
                    val wave = (0.5f + 0.5f * sin(phase - i * 0.55f)).toFloat()
                    (0.14f + 0.34f * wave).coerceIn(RESTING_LEVEL, 0.55f)
                }
            }
            barHeights[i] += (desired - barHeights[i]) * 0.35f
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        private const val BAR_COUNT = 12
        private const val RESTING_LEVEL = 0.08f
        private const val TWO_PI = (2.0 * PI).toFloat()
    }
}
