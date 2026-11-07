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
 * 手机状态栏风格的 WiFi 信号图标：4 段弧线表示信号强度。
 * 未连接 / 无信号时在图标中央显示 X。
 */
class WifiSignalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()
    private var level = 0
    private var iconColor = Color.WHITE
    private var connected = false

    fun setState(level: Int, @ColorInt color: Int, connected: Boolean) {
        val safeLevel = level.coerceIn(0, LEVEL_COUNT)
        if (this.level == safeLevel && iconColor == color && this.connected == connected) return
        this.level = safeLevel
        iconColor = color
        this.connected = connected
        invalidate()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        alpha = if (pressed) 0.6f else 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        val right = width - paddingRight.toFloat()
        val bottom = height - paddingBottom.toFloat()
        val contentWidth = right - left
        val contentHeight = bottom - top
        if (contentWidth <= 0f || contentHeight <= 0f) return

        val size = min(contentWidth, contentHeight)
        val centerX = (left + right) / 2f
        val centerY = bottom - size * 0.08f

        val inactiveColor = ColorUtils.setAlphaComponent(iconColor, INACTIVE_ALPHA)
        if (!connected || level <= 0) {
            // 未连接 / 无信号：先画完整但变淡的 WiFi 图标，再叠加 X，
            // 避免只剩一个孤立的 X。
            drawWifiShape(canvas, centerX, centerY, size, 0, inactiveColor, inactiveColor)
            drawNoSignalCross(canvas, centerX, (top + bottom) / 2f, size)
            return
        }

        drawWifiShape(canvas, centerX, centerY, size, level, iconColor, inactiveColor)
    }

    private fun drawWifiShape(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        size: Float,
        activeLevel: Int,
        activeColor: Int,
        inactiveColor: Int
    ) {
        paint.strokeWidth = max(dp(1.8f), size * 0.08f)
        val dotRadius = max(dp(1.4f), size * 0.07f)
        // 外圈半径大于视图宽度的一半，弧线会被左右裁切，
        // 视觉上才能像系统 WiFi 图标一样铺满整个图标区域。
        val maxRadius = size * 0.90f
        val minRadius = size * 0.30f
        val step = (maxRadius - minRadius) / (LEVEL_COUNT - 1).coerceAtLeast(1)

        for (index in 0 until LEVEL_COUNT) {
            val radius = minRadius + step * index
            arcRect.set(
                centerX - radius,
                centerY - radius,
                centerX + radius,
                centerY + radius
            )
            paint.color = if (index < activeLevel) activeColor else inactiveColor
            canvas.drawArc(arcRect, ARC_START_ANGLE, ARC_SWEEP_ANGLE, false, paint)
        }

        paint.style = Paint.Style.FILL
        paint.color = if (activeLevel > 0) activeColor else inactiveColor
        canvas.drawCircle(centerX, centerY, dotRadius, paint)
        paint.style = Paint.Style.STROKE
    }

    private fun drawNoSignalCross(canvas: Canvas, centerX: Float, centerY: Float, size: Float) {
        val half = size * 0.23f
        paint.color = iconColor
        paint.strokeWidth = max(dp(1.8f), size * 0.10f)
        canvas.drawLine(
            centerX - half,
            centerY - half,
            centerX + half,
            centerY + half,
            paint
        )
        canvas.drawLine(
            centerX + half,
            centerY - half,
            centerX - half,
            centerY + half,
            paint
        )
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val LEVEL_COUNT = 4
        const val INACTIVE_ALPHA = 80
        const val ARC_START_ANGLE = 225f
        const val ARC_SWEEP_ANGLE = 90f
    }
}
