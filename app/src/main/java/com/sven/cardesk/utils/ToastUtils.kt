package com.sven.cardesk.utils

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import com.sven.cardesk.data.BaseBean
import kotlin.math.roundToInt

/**
 * 全局文字 Toast。
 *
 * - 始终显示在屏幕顶部。
 * - 使用更大、更易读的字号，适配车机屏幕。
 * - 多条消息排队并依次显示。
 * - 重复消息会取消当前 Toast（以及队列中的重复项）后重新开始，
 *   因此同一提示不会堆叠，也不会排在自己后面等待。
 */
object ToastUtils {
    private const val DURATION_MS = 2000L
    private const val DURATION_MS_LONG = 5000L
    private const val TOP_OFFSET_DP = 72f
    private const val TEXT_SIZE_SP = 18f

    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<ToastItem>()

    private var appContext: Context? = null
    private var currentToast: Toast? = null
    private var currentMessage: String? = null

    private val advanceRunnable = Runnable {
        cancelCurrent()
        showNext()
    }

    @JvmStatic
    fun show(context: Context, message: CharSequence, durationMs: Long = DURATION_MS) {
        val text = message.toString()
        if (text.isBlank()) return
        val applicationContext = context.applicationContext
        handler.post {
            appContext = applicationContext
            queue.removeAll { it.text == text }
            if (text == currentMessage) {
                cancelCurrent()
                showNow(applicationContext, ToastItem(text, durationMs))
                return@post
            }
            queue.addLast(ToastItem(text, durationMs))
            if (currentToast == null) {
                showNext()
            }
        }
    }

    @JvmStatic
    fun show(context: Context, @StringRes messageRes: Int) {
        show(context, context.getString(messageRes))
    }

    @JvmStatic
    fun show(context: Context, @StringRes messageRes: Int, vararg formatArgs: Any) {
        show(context, context.getString(messageRes, *formatArgs))
    }

    private fun showNext() {
        val next = queue.removeFirstOrNull() ?: return
        val context = appContext ?: return
        showNow(context, next)
    }

    @Suppress("DEPRECATION")
    private fun showNow(context: Context, toastItem: ToastItem) {
        val message = toastItem.text
        val durationMs = toastItem.durationMs
        handler.removeCallbacks(advanceRunnable)
        currentMessage = message
        currentToast = Toast(context).apply {
            duration = Toast.LENGTH_SHORT
            setGravity(
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                0,
                dp(context, TOP_OFFSET_DP).roundToInt()
            )
            view = buildView(context, message)
        }
        currentToast?.show()
        handler.postDelayed(advanceRunnable, durationMs)
    }

    private fun cancelCurrent() {
        handler.removeCallbacks(advanceRunnable)
        currentToast?.cancel()
        currentToast = null
        currentMessage = null
    }

    private fun buildView(context: Context, message: String): TextView {
        val horizontal = dp(context, 20f).roundToInt()
        val vertical = dp(context, 12f).roundToInt()
        return TextView(context).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = TEXT_SIZE_SP
            gravity = Gravity.CENTER
            maxLines = 3
            setPadding(horizontal, vertical, horizontal, vertical)
            maxWidth = (context.resources.displayMetrics.widthPixels * 0.8f).roundToInt()
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 16f)
                setColor(Color.argb(235, 28, 30, 34))
                setStroke(dp(context, 1f).roundToInt(), Color.argb(60, 255, 255, 255))
            }
            elevation = dp(context, 6f)
        }
    }

    private fun dp(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density


    private class ToastItem(val text: String, val durationMs: Long) : BaseBean() {

    }
}
