package com.sven.cardesk.widget.host

import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ViewAppWindowContentBinding
import com.sven.cardesk.orderassistant.OrderTypes
import com.sven.cardesk.utils.DisplayUtils

/**
 * 接单助手在窗口上的状态条 / 提示气泡。
 *
 * <p>只处理展示逻辑，不参与接单引擎的判断。所有更新都 post 到主线程，
 * 避免 OCR / 接单线程直接操作 View。</p>
 */
class OrderAssistantOverlayHelper(
    private val context: Context,
    private val binding: ViewAppWindowContentBinding,
    private val preferences: DesktopPreferences,
) {

    private val handler = Handler(Looper.getMainLooper())
    private var tipHideRunnable: Runnable? = null

    fun showStatus(type: Int, disabled: Boolean, enabled: Boolean) {
        handler.post {
            val style = preferences.orderAssistantTopTipStyle
            val bar = binding.orderAssistantStatusBar
            val icon = binding.orderAssistantStatusIcon
            val textView = binding.orderAssistantStatusText
            val label: String
            val background: Int
            when {
                !enabled -> {
                    bar.visibility = View.GONE
                    return@post
                }

                disabled -> {
                    label = "接单助手-已暂停，手动管理中"
                    background = R.drawable.bg_order_status_black
                }

                type == OrderTypes.TYPE_START_NEW_ORDER -> {
                    label = "接单助手-开始新的行程"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_PHONE_NUMBER ||
                        type == OrderTypes.TYPE_ARRIVE_END -> {
                    label = "接单助手-行程进行中"
                    background = R.drawable.bg_order_status_green
                }

                type == OrderTypes.TYPE_LISTENING -> {
                    label = "接单助手-正在听单中"
                    background = R.drawable.bg_order_status_blue
                }

                type == OrderTypes.TYPE_NEED_START_LISTEN -> {
                    label = "接单助手-未开启听单"
                    background = R.drawable.bg_order_status_red
                }

                else -> {
                    return@post
                }
            }

            if (style == 2) {
                bar.visibility = View.GONE
                return@post
            }
            val detailed = style == 0
            val params = bar.layoutParams
            params.height = DisplayUtils.dip2px(if (detailed) 22f else 8f)
            bar.layoutParams = params
            bar.setBackgroundResource(background)
            icon.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.visibility = if (detailed) View.VISIBLE else View.GONE
            textView.text = label
            bar.visibility = View.VISIBLE
        }
    }

    fun showTip(text: String?, highlight: Boolean) {
        handler.post {
            val view = binding.orderAssistantTip
            tipHideRunnable?.let { handler.removeCallbacks(it) }
            tipHideRunnable = null
            if (text.isNullOrBlank()) {
                view.visibility = View.GONE
                view.alpha = 1f
                return@post
            }
            view.animate().cancel()
            view.alpha = 1f
            view.text = text
            view.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    context,
                    if (highlight) R.color.accent_red else R.color.accent_black
                )
            )
            view.visibility = View.VISIBLE
            val hide = Runnable {
                view.animate().alpha(0f).setDuration(220L).withEndAction {
                    view.visibility = View.GONE
                    view.alpha = 1f
                }.start()
            }
            tipHideRunnable = hide
            handler.postDelayed(hide, if (highlight) 6_500L else 4_500L)
        }
    }
}
