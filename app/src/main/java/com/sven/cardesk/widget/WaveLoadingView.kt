package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 参考 CarPhoneExtention 窗口打开时的 SpinKit Wave 动画。
 *
 * <p>5 根圆角竖条按正弦波依次起伏，用于窗口正在打开第三方应用时
 * 替代“猜你喜欢 / 全部应用”占位。</p>
 */
class WaveLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val barRect = RectF()

    fun setBarColor(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || !isShown) return

        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = width - paddingRight.toFloat()
        val bottom = height - paddingBottom.toFloat()
        val contentWidth = right - left
        val contentHeight = bottom - top
        if (contentWidth <= 0f || contentHeight <= 0f) return

        val barCount = BAR_COUNT
        val barWidth = min(contentWidth / (barCount * 1.8f), contentHeight * 0.16f)
            .coerceAtLeast(1f)
        val gap = barWidth * 0.75f
        val totalWidth = barWidth * barCount + gap * (barCount - 1)
        val startX = (left + right) / 2f - totalWidth / 2f
        val centerY = (top + bottom) / 2f
        val maxHeight = contentHeight * 0.88f
        val minHeight = maxHeight * 0.22f
        val phase = (SystemClock.uptimeMillis() % WAVE_PERIOD_MS).toFloat() /
                WAVE_PERIOD_MS * (2f * PI.toFloat())

        for (index in 0 until barCount) {
            val wave = (sin(phase + index * 0.85f) + 1f) / 2f
            val barHeight = minHeight + (maxHeight - minHeight) * wave
            val barLeft = startX + index * (barWidth + gap)
            val barTop = centerY - barHeight / 2f
            barRect.set(barLeft, barTop, barLeft + barWidth, barTop + barHeight)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, paint)
        }

        postInvalidateOnAnimation()
    }

    private companion object {
        const val BAR_COUNT = 5
        const val WAVE_PERIOD_MS = 900L
    }
}
