package com.sven.cardesk.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 灵动岛左侧的语音指示器。
 *
 * 使用纯 Canvas 绘制，不依赖图片资源：
 * - [Mode.WAVE]：聆听 / 识别中，持续律动；
 * - [Mode.THINKING]：调用 AI 接口期间，三点呼吸动画。
 */
class VoiceWaveIndicator @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class Mode {
        WAVE,
        THINKING
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }

    private var phase = 0f
    private var mode = Mode.WAVE
    private var animator: android.animation.ValueAnimator? = null

    fun setMode(value: Mode) {
        if (mode == value) return
        mode = value
        phase = 0f
        invalidate()
    }

    fun start() {
        if (animator != null) return
        animator = android.animation.ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
            // 声波 / 思考动画放慢节奏，避免灵动岛长时间显示时抖动过快。
            duration = WAVE_DURATION_MS
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stop() {
        animator?.cancel()
        animator = null
        phase = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return

        when (mode) {
            Mode.WAVE -> drawWave(canvas, width, height)
            Mode.THINKING -> drawThinking(canvas, width, height)
        }
    }

    /** 声波柱状图：监听 / 识别中的状态。 */
    private fun drawWave(canvas: Canvas, width: Float, height: Float) {
        val count = BAR_COUNT
        val gap = width * 0.16f
        val barWidth = (width - gap * (count - 1)) / count
        val radius = barWidth / 2f
        for (index in 0 until count) {
            val wave = 0.35f + 0.65f * abs(sin(phase + index * 0.8f))
            // 中间的柱子更高，形成灵动的“声波”轮廓。
            val centerWeight = 0.6f + 0.4f * (1f - abs(index - (count - 1) / 2f) / count)
            val barHeight = height * wave * centerWeight
            val left = index * (barWidth + gap)
            val top = (height - barHeight) / 2f
            canvas.drawRoundRect(left, top, left + barWidth, top + barHeight, radius, radius, paint)
        }
    }

    /** 三点呼吸动画：调用 AI 接口时的“思考中”状态。 */
    private fun drawThinking(canvas: Canvas, width: Float, height: Float) {
        val count = DOT_COUNT
        val dotRadius = minOf(width, height) * 0.13f
        val spacing = width / (count + 1)
        val cy = height / 2f
        for (index in 0 until count) {
            // 三个点依次亮起，形成循环等待的节奏。
            val wave = 0.35f + 0.65f * abs(sin(phase + index * 0.9f))
            paint.alpha = (wave * 255).toInt().coerceIn(60, 255)
            val cx = spacing * (index + 1)
            canvas.drawCircle(cx, cy, dotRadius, paint)
        }
        paint.alpha = 255
    }

    private companion object {
        const val BAR_COUNT = 4
        const val DOT_COUNT = 3

        /** 声波 / 思考动画的一个完整周期；数值越大节奏越慢。 */
        const val WAVE_DURATION_MS = 1_800L
    }
}
