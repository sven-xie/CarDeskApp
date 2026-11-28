package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.OrderAccessibilityService
import com.sven.cardesk.superserver.ShizukuApiHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 仅 debug 包：验证接单助手依赖的 shell 能力。
 *
 * `adb shell am broadcast -a com.sven.cardesk.DEBUG_TOP_ACTIVITY \
 *   --ei displayId 0 -p com.sven.cardesk`
 */
class OrderAssistantDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val displayId = intent.getIntExtra(EXTRA_DISPLAY_ID, 0)
        when (intent.action) {
            ACTION_TOP_ACTIVITY -> queryTopActivity(context, displayId)
            ACTION_CLICK_DIAL_BUTTON -> clickDialButton(context, displayId)
        }
    }

    private fun queryTopActivity(context: Context, displayId: Int) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val top = ShizukuApiHelper.getTopActivity(context, displayId)
                AppLog.logI(
                    "OrderAssistantDebugReceiver topActivity displayId=$displayId result=$top"
                )
            } finally {
                pending.finish()
            }
        }
    }

    private fun clickDialButton(context: Context, displayId: Int) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val top = ShizukuApiHelper.getTopActivity(context, displayId)
                val packageName = top?.substringBefore('/')
                val clicked = OrderAccessibilityService.instance
                    ?.clickDialButtonOnDisplay(displayId, packageName)
                AppLog.logI(
                    "OrderAssistantDebugReceiver clickDialButton displayId=$displayId " +
                            "top=$top result=$clicked"
                )
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val ACTION_TOP_ACTIVITY = "com.sven.cardesk.DEBUG_TOP_ACTIVITY"
        const val ACTION_CLICK_DIAL_BUTTON = "com.sven.cardesk.DEBUG_CLICK_DIAL_BUTTON"
        const val EXTRA_DISPLAY_ID = "displayId"
    }
}
