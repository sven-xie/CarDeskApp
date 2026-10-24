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
import kotlin.math.roundToInt

/**
 * Global text toast.
 *
 * - Always shown at the top of the screen.
 * - Uses a larger, more readable font for the car display.
 * - Multiple messages are queued and shown one after another.
 * - A repeated message cancels the current toast (and any queued duplicates) and restarts,
 *   so the same prompt never stacks up or waits behind itself.
 */
object ToastUtils {

    private const val DURATION_MS = 2000L
    private const val TOP_OFFSET_DP = 72f
    private const val TEXT_SIZE_SP = 18f

    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<String>()

    private var appContext: Context? = null
    private var currentToast: Toast? = null
    private var currentMessage: String? = null

    private val advanceRunnable = Runnable {
        cancelCurrent()
        showNext()
    }

    @JvmStatic
    fun show(context: Context, message: CharSequence) {
        val text = message.toString()
        if (text.isBlank()) return
        val applicationContext = context.applicationContext
        handler.post {
            appContext = applicationContext
            queue.removeAll { it == text }
            if (text == currentMessage) {
                cancelCurrent()
                showNow(applicationContext, text)
                return@post
            }
            queue.addLast(text)
            if (currentToast == null) showNext()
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
    private fun showNow(context: Context, message: String) {
        handler.removeCallbacks(advanceRunnable)
        currentMessage = message
        currentToast = Toast(context).apply {
            duration = Toast.LENGTH_SHORT
            setGravity(
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                0,
                dp(context, TOP_OFFSET_DP).roundToInt()
            )
            setView(buildView(context, message))
        }
        currentToast?.show()
        handler.postDelayed(advanceRunnable, DURATION_MS)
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
}
