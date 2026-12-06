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
 * 横向电池外框 + 内部背景填充 + 进度条 + 居中电量数字。
 *
 * <p>电池内部增加独立背景色，数字使用对比色并带描边光晕，
 * 无论进度覆盖到哪一格，都能清楚看到当前电量。</p>
 */
class BatteryIndicatorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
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
    private var backgroundColor = Color.TRANSPARENT
    private var textColor = Color.LTGRAY
    private var textHaloColor = Color.BLACK

    fun setLevel(level: Int, maxLevel: Int = 100) {
        val safeMax = maxLevel.coerceAtLeast(1)
        val safeLevel = level.coerceIn(0, safeMax)
        if (this.level == safeLevel && this.maxLevel == safeMax) return
        this.level = safeLevel
        this.maxLevel = safeMax
        invalidate()
    }

    fun setColors(@ColorInt outline: Int, @ColorInt progress: Int, @ColorInt text: Int) {
        setColors(
            outline = outline,
            progress = progress,
            background = Color.TRANSPARENT,
            text = text,
            textHalo = if (text == Color.BLACK) Color.WHITE else Color.BLACK
        )
    }

    fun setColors(
        @ColorInt outline: Int,
        @ColorInt progress: Int,
        @ColorInt background: Int,
        @ColorInt text: Int,
        @ColorInt textHalo: Int
    ) {
        if (outlineColor == outline && progressColor == progress &&
            backgroundColor == background && textColor == text &&
            textHaloColor == textHalo
        ) {
            return
        }
        outlineColor = outline
        progressColor = progress
        backgroundColor = background
        textColor = text
        textHaloColor = textHalo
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

        // 电池内部背景：让电量数字和进度条都有稳定的对比底色。
        if (Color.alpha(backgroundColor) > 0) {
            backgroundPaint.color = backgroundColor
            canvas.drawRoundRect(bodyRect, radius, radius, backgroundPaint)
        }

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

        // 电量数字加粗并带描边光晕：进度条经过数字下方时也保持清晰。
        val text = level.toString()
        textPaint.textSize = height * 0.70f
        val baseline = bodyRect.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
        if (Color.alpha(textHaloColor) > 0) {
            textPaint.style = Paint.Style.STROKE
            textPaint.strokeWidth = (height * 0.005f).coerceAtLeast(dp(1f))
            textPaint.strokeJoin = Paint.Join.ROUND
            textPaint.color = textHaloColor
            canvas.drawText(text, bodyRect.centerX(), baseline, textPaint)
        }
        textPaint.style = Paint.Style.FILL
        textPaint.color = textColor
        canvas.drawText(text, bodyRect.centerX(), baseline, textPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
