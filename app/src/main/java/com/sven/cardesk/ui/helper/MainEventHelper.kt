package com.sven.cardesk.ui.helper

import androidx.fragment.app.FragmentActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.data.OrderAssistantNewOrderWarnEvent
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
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
                AppDialogManager.showConfirm(
                    activity,
                    AppDialogConfig(
                        title = "提示",
                        message = "来单语音警示已开启，正在实时探测中...",
                        confirmText = "停止探测"
                    ),
                    onConfirm = {
                        preferences.orderAssistantNewOrderTts = false
                        MyMediaTTSHelper.stop()
                    }
                )
                preferences.orderAssistantNewOrderTts = true
            }

            2 -> {
                AppDialogManager.showConfirm(
                    activity,
                    AppDialogConfig(
                        title = activity.getString(R.string.order_assistant_new_order_dialog_title),
                        message = OrderTtsTexts.NEW_ORDER,
                        confirmText = activity.getString(R.string.common_dialog_confirm_text)
                    ),
                    onConfirm = {
                        MyMediaTTSHelper.stop()
                    }
                )
            }

            else -> {
                AppDialogManager.dismiss()
            }
        }
    }
}