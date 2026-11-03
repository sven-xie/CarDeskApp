package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt

/**
 * 手机状态栏风格的电量指示：
 * 横向电池外框 + 内部进度条 + 居中电量数字。
 */
class BatteryIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val bodyRect = RectF()
    private val capRect = RectF()
    private val progressRect = RectF()

    private var level = 0
    private var maxLevel = 100
    private var outlineColor = Color.WHITE
    private var progressColor = Color.WHITE
    private var textColor = Color.LTGRAY

    fun setLevel(level: Int, maxLevel: Int = 100) {
        val safeMax = maxLevel.coerceAtLeast(1)
        val safeLevel = level.coerceIn(0, safeMax)
        if (this.level == safeLevel && this.maxLevel == safeMax) return
        this.level = safeLevel
        this.maxLevel = safeMax
        invalidate()
    }

    fun setColors(@ColorInt outline: Int, @ColorInt progress: Int, @ColorInt text: Int) {
        if (outlineColor == outline && progressColor == progress && textColor == text) return
        outlineColor = outline
        progressColor = progress
        textColor = text
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val stroke = (height * 0.09f).coerceAtLeast(dp(1f))
        val capWidth = (width * 0.06f).coerceAtLeast(dp(2f))
        val capGap = (width * 0.01f).coerceAtLeast(dp(1.5f))
        val bodyRight = width - capWidth - capGap
        val bodyTop = stroke / 2f
        val bodyBottom = height - stroke / 2f
        val radius = height * 0.18f

        bodyRect.set(stroke / 2f, bodyTop, bodyRight, bodyBottom)
        capRect.set(
            bodyRight + capGap,
            height * 0.3f,
            width - stroke / 2,
            height * 0.7f
        )

        outlinePaint.color = outlineColor
        outlinePaint.strokeWidth = stroke
        canvas.drawRoundRect(bodyRect, radius, radius, outlinePaint)

        progressPaint.color = outlineColor
        canvas.drawRoundRect(capRect, radius * 0.6f, radius * 0.6f, progressPaint)

        val innerPadding = stroke * 1.1f
        val innerLeft = bodyRect.left + innerPadding
        val innerTop = bodyRect.top + innerPadding
        val innerBottom = bodyRect.bottom - innerPadding
        val innerRight = bodyRect.right - innerPadding
        val innerWidth = (innerRight - innerLeft).coerceAtLeast(0f)
        val progressWidth = innerWidth * (level.toFloat() / maxLevel)
        if (progressWidth > 0f) {
            progressRect.set(
                innerLeft,
                innerTop,
                innerLeft + progressWidth,
                innerBottom
            )
            progressPaint.color = progressColor
            canvas.drawRoundRect(progressRect, radius * 0.5f, radius * 0.5f, progressPaint)
        }

        textPaint.color = textColor
        textPaint.textSize = height * 0.75f
        val baseline = bodyRect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(level.toString(), bodyRect.centerX(), baseline, textPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
