package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.utils.DisplayUtils
import kotlin.math.min

/**
 * 顶部标题栏中使用的紧凑型垂直圆柱仪表。
 * 填充高度表示 0..100 百分比；标签/数值绘制在右侧。
 */
class CylinderGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.dock_gauge_track)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.dock_text_secondary)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.dock_text_primary)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val trackPath = Path()

    private var label = "CPU"
    private var percent = 0
    private var valueText = "--"

    init {
        if (attrs != null) {
            val typed = context.obtainStyledAttributes(
                attrs,
                R.styleable.CylinderGaugeView,
                defStyleAttr,
                0
            )
            label = typed.getString(R.styleable.CylinderGaugeView_gaugeLabel) ?: label
            fillPaint.color = typed.getColor(
                R.styleable.CylinderGaugeView_gaugeColor,
                ContextCompat.getColor(context, R.color.accent_cyan)
            )
            typed.recycle()
        } else {
            fillPaint.color = ContextCompat.getColor(context, R.color.accent_cyan)
        }
        contentDescription = label
    }

    fun setValue(progressPercent: Int, text: String) {
        val safePercent = progressPercent.coerceIn(0, 100)
        // 数值和文案都没变化时不重绘，避免 CPU / 内存 / 温度定时采样导致无意义刷新。
        if (percent == safePercent && valueText == text) return
        percent = safePercent
        valueText = text
        contentDescription = "$label $text"
        invalidate()
    }

    fun setTextColors(primaryColor: Int, secondaryColor: Int) {
        if (valuePaint.color == primaryColor && labelPaint.color == secondaryColor) return
        valuePaint.color = primaryColor
        labelPaint.color = secondaryColor
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val cylinderWidth =
            min(width * 0.22f, DisplayUtils.dip2pxF(12f)).coerceAtLeast(DisplayUtils.dip2pxF(6f))
        val top = DisplayUtils.dip2pxF(1.5f)
        val bottom = height - DisplayUtils.dip2pxF(1.5f)
        if (bottom <= top) return
        val left = DisplayUtils.dip2pxF(1f)
        val radius = cylinderWidth / 2f

        trackRect.set(left, top, left + cylinderWidth, bottom)
        trackPath.reset()
        trackPath.addRoundRect(trackRect, radius, radius, Path.Direction.CW)
        canvas.drawPath(trackPath, trackPaint)

        val fillHeight = (bottom - top) * percent / 100f
        if (fillHeight > 0f) {
            fillRect.set(left, bottom - fillHeight, left + cylinderWidth, bottom)
            // 用轨道裁剪填充区域，而不是依赖 drawRoundRect 的圆角钳制。
            // 在小数值（例如 1%）时，旧代码会把填充底部变成直角；
            // 裁剪可以在任意百分比下保持轨道的圆角弧线。
            val saveCount = canvas.save()
            canvas.clipPath(trackPath)
            canvas.drawRect(fillRect, fillPaint)
            canvas.restoreToCount(saveCount)
        }

        val textLeft = left + cylinderWidth + DisplayUtils.dip2pxF(5f)
        labelPaint.textSize = height * 0.30f
        valuePaint.textSize = height * 0.36f
        val labelY = top + height * 0.32f
        val valueY = bottom - height * 0.07f
        canvas.drawText(label, textLeft, labelY, labelPaint)
        canvas.drawText(valueText, textLeft, valueY, valuePaint)
    }
}
