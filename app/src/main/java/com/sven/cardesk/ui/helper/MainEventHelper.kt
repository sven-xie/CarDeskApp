package com.sven.cardesk.ui.helper

import androidx.fragment.app.FragmentActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.OrderAssistantNewOrderWarnEvent
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderTtsTexts
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode

class MainEventHelper {

    private lateinit var activity: FragmentActivity
    private lateinit var preferences: DesktopPreferences

    fun start(activity: FragmentActivity) {
        this.activity = activity
        EventBus.getDefault().register(this)
        preferences = DesktopPreferences(activity)
    }

    fun stop() {
        EventBus.getDefault().unregister(this)
    }


    @Subscribe(threadMode = ThreadMode.MAIN)
    fun onEvent(event: OrderAssistantNewOrderWarnEvent?) {
        event ?: return
        val status = event.status
        when (status) {

            1 -> {
                if (OrderAccessibilityHelper.orderAssistantNewOrderWarnTips) {
                    return
                }
                AppDialogManager.showConfirm(
                    activity,
                    AppDialogConfig(
                        title = "提示",
                        message = "来单语音警示已启动，正在实时探测订单中...",
                        confirmText = "停止探测",
                        dismissOnBack = false,
                        dismissOnTouchOutside = false,
                        token = "OrderAssistantNewOrderWarn_scan_dialog"
                    ),
                    onConfirm = {
                        OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = false
                        MyMediaTTSHelper.stop()
                    }
                )
                OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = true
            }

            2 -> {
                if (!OrderAccessibilityHelper.orderAssistantNewOrderWarnTips) {
                    return
                }
                MyMediaTTSHelper.play(MyMediaTTSHelper.TYPE_NEW_ORDER)
                OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = false
                AppDialogManager.dismiss("OrderAssistantNewOrderWarn_scan_dialog")
                AppDialogManager.showConfirm(
                    activity,
                    AppDialogConfig(
                        title = activity.getString(R.string.order_assistant_new_order_dialog_title),
                        message = OrderTtsTexts.NEW_ORDER,
                        confirmText = activity.getString(R.string.common_dialog_confirm_text),
                        token = "OrderAssistantNewOrderWarn_warn_dialog"
                    ),
                    onConfirm = {
                        OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = false
                        MyMediaTTSHelper.stop()
                    }
                )
            }

            else -> {
                AppDialogManager.dismiss("OrderAssistantNewOrderWarn_scan_dialog")
                AppDialogManager.dismiss("OrderAssistantNewOrderWarn_warn_dialog")
                OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = false
                MyMediaTTSHelper.stop()
            }
        }
    }
}