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
 * 灵动岛左侧的语音律动指示器。
 *
 * 使用纯 Canvas 绘制，不依赖图片资源；监听时持续律动，停止时回到静态形态。
 */
class VoiceWaveIndicator @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }

    private var phase = 0f
    private var animator: android.animation.ValueAnimator? = null

    fun start() {
        if (animator != null) return
        animator = android.animation.ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
            duration = 1_100L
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

    private companion object {
        const val BAR_COUNT = 4
    }
}
