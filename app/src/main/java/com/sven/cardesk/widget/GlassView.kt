package com.sven.cardesk.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.utils.DisplayUtils

/**
 * A localized frosted-glass backdrop. The owner supplies a screenshot of the
 * desktop background; this view renders the matching crop behind its bounds and
 * applies a hardware blur effect.
 */
class GlassView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tintColor = ContextCompat.getColor(context, R.color.glass_tint)
    private var backdrop: Bitmap? = null
    private val location = IntArray(2)
    private val clipPath = Path()
    private var cornerRadius = 0f

    init {
        setWillNotDraw(false)
        context.obtainStyledAttributes(attrs, R.styleable.GlassView).use { attributes ->
            cornerRadius = attributes.getDimension(
                R.styleable.GlassView_glassCornerRadius,
                0f
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val radius = DisplayUtils.dip2pxF(26f)
            setRenderEffect(
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
            )
        }
    }

    fun setBackdrop(bitmap: Bitmap?) {
        backdrop = bitmap
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bitmap = backdrop ?: return
        getLocationInWindow(location)
        val offsetX = location[0].toFloat()
        val offsetY = location[1].toFloat()
        canvas.save()
        canvas.translate(-offsetX, -offsetY)
        if (cornerRadius > 0f) {
            clipPath.reset()
            clipPath.addRoundRect(
                offsetX,
                offsetY,
                offsetX + width,
                offsetY + height,
                cornerRadius,
                cornerRadius,
                Path.Direction.CW
            )
            canvas.clipPath(clipPath)
        }
        paint.alpha = 255
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        canvas.restore()

        canvas.save()
        if (cornerRadius > 0f) {
            clipPath.reset()
            clipPath.addRoundRect(
                0f,
                0f,
                width.toFloat(),
                height.toFloat(),
                cornerRadius,
                cornerRadius,
                Path.Direction.CW
            )
            canvas.clipPath(clipPath)
        }
        paint.color = tintColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        canvas.restore()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        invalidate()
    }
}
