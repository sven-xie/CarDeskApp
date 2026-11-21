package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.utils.DisplayUtils
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 窗口高度调节弹窗左侧使用的竖向滑杆。
 *
 * <p>顶部对应最大值、底部对应最小值；拖动时实时回调当前比例，
 * 松手时回调 [onChangeFinished] 由调用方持久化。</p>
 */
class VerticalSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** 拖动过程中实时回调。 */
    var onRatioChanged: ((Float) -> Unit)? = null

    /** 松手 / 取消时回调，用于缓存最终值。 */
    var onChangeFinished: ((Float) -> Unit)? = null

    private var minRatio = WindowLayoutSpec.MIN_HEIGHT_RATIO
    private var maxRatio = WindowLayoutSpec.MAX_HEIGHT_RATIO
    private var ratio = WindowLayoutSpec.DEFAULT_HEIGHT_RATIO

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.dock_gauge_track)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.card_surface)
    }
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = DisplayUtils.dip2pxF(2.5f)
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }
    private val trackRect = RectF()
    private val fillRect = RectF()
    private val trackWidth = DisplayUtils.dip2pxF(8f)
    private val thumbRadius = DisplayUtils.dip2pxF(11f)

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getString(R.string.window_height_title)
    }

    fun setRange(min: Float, max: Float) {
        minRatio = min
        maxRatio = max.coerceAtLeast(min + 0.001f)
        setRatio(ratio.coerceIn(minRatio, maxRatio), notify = false)
    }

    fun setRatio(value: Float, notify: Boolean = false) {
        ratio = value.coerceIn(minRatio, maxRatio)
        invalidate()
        if (notify) onRatioChanged?.invoke(ratio)
    }

    fun getRatio(): Float = ratio

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val widthPx = width.toFloat()
        val heightPx = height.toFloat()
        if (widthPx <= 0f || heightPx <= 0f) return
        val centerX = widthPx / 2f
        val top = paddingTop + thumbRadius
        val bottom = heightPx - paddingBottom - thumbRadius
        if (bottom <= top) return

        trackRect.set(centerX - trackWidth / 2f, top, centerX + trackWidth / 2f, bottom)
        canvas.drawRoundRect(trackRect, trackWidth / 2f, trackWidth / 2f, trackPaint)

        val thumbY = ratioToY(ratio, top, bottom)
        if (thumbY < bottom) {
            fillRect.set(trackRect.left, thumbY, trackRect.right, bottom)
            canvas.drawRoundRect(fillRect, trackWidth / 2f, trackWidth / 2f, fillPaint)
        }

        canvas.drawCircle(centerX, thumbY, thumbRadius, thumbPaint)
        canvas.drawCircle(centerX, thumbY, thumbRadius, thumbStrokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isPressed = true
                updateFromY(event.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                updateFromY(event.y)
                return true
            }

            MotionEvent.ACTION_UP -> {
                updateFromY(event.y)
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onChangeFinished?.invoke(ratio)
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isPressed = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onChangeFinished?.invoke(ratio)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateFromY(y: Float) {
        val top = paddingTop + thumbRadius
        val bottom = height - paddingBottom - thumbRadius
        if (bottom <= top) return
        val progress = ((bottom - y) / (bottom - top)).coerceIn(0f, 1f)
        val next = minRatio + progress * (maxRatio - minRatio)
        if (abs(next - ratio) < 0.0005f) return
        ratio = next
        contentDescription = context.getString(
            R.string.window_height_value,
            (ratio * 100f).roundToInt()
        )
        invalidate()
        onRatioChanged?.invoke(ratio)
    }

    private fun ratioToY(value: Float, top: Float, bottom: Float): Float {
        val progress = ((value - minRatio) / (maxRatio - minRatio)).coerceIn(0f, 1f)
        return bottom - progress * (bottom - top)
    }
}
