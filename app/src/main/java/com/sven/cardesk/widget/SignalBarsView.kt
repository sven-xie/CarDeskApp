package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import kotlin.math.max
import kotlin.math.min

/**
 * 状态栏信号强度指示：5 根自左向右递增的圆角柱。
 * 同时用于 GPS 与通讯信号，颜色由调用方根据状态设置。
 * 无信号（level = 0）时在中央绘制 X 标记。
 */
class SignalBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private var level = 0
    private var barColor = Color.WHITE

    fun setLevel(level: Int, @ColorInt color: Int) {
        val clamped = level.coerceIn(0, BAR_COUNT)
        if (this.level == clamped && barColor == color) return
        this.level = clamped
        barColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        if (level <= 0) {
            drawNoSignal(canvas)
        }

        val gap = width * 0.12f / (BAR_COUNT - 1).coerceAtLeast(1)
        val barWidth = (width - gap * (BAR_COUNT - 1)) / BAR_COUNT
        val radius = barWidth / 2f
        for (index in 0 until BAR_COUNT) {
            val ratio = (index + 1).toFloat() / BAR_COUNT
            val barHeight = height * ratio
            val left = index * (barWidth + gap)
            barRect.set(
                left,
                height - barHeight,
                left + barWidth,
                height.toFloat()
            )
            paint.color = if (index < level) {
                barColor
            } else {
                ColorUtils.setAlphaComponent(barColor, INACTIVE_ALPHA)
            }
            canvas.drawRoundRect(barRect, radius, radius, paint)
        }
    }

    private fun drawNoSignal(canvas: Canvas) {
        val size = min(width, height).toFloat()
        val half = size * 0.15f
        val cx = width / 2f
        val cy = height / 2f
        paint.color = barColor
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(dp(1.8f), size * 0.09f)
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint)
        canvas.drawLine(cx + half, cy - half, cx - half, cy + half, paint)
        paint.style = Paint.Style.FILL
        paint.strokeCap = Paint.Cap.BUTT
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val BAR_COUNT = 5
        const val INACTIVE_ALPHA = 90
    }
}
