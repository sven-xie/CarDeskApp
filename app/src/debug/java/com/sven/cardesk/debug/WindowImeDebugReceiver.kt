package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.widget.WindowImeInputOverlay

/**
 * Debug-only：验证 adb-shell 非 root 模式下的悬浮输入条。
 *
 * <pre>
 * adb shell am broadcast -a com.sven.cardesk.DEBUG_IME_OVERLAY \
 *     --ei displayId 517 --es packageName com.sdu.didi.psnger
 * adb shell am broadcast -a com.sven.cardesk.DEBUG_IME_OVERLAY_CLOSE
 * </pre>
 */
class WindowImeDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SHOW -> {
                val displayId = intent.getIntExtra(EXTRA_DISPLAY_ID, -1)
                val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
                AppLog.logI(
                    "WindowImeDebugReceiver show overlay displayId=$displayId pkg=$packageName"
                )
                WindowImeInputOverlay.showManual(context, displayId, packageName)
            }

            ACTION_CLOSE -> {
                AppLog.logI("WindowImeDebugReceiver close overlay")
                WindowImeInputOverlay.dismissNow()
            }
        }
    }

    private companion object {
        const val ACTION_SHOW = "com.sven.cardesk.DEBUG_IME_OVERLAY"
        const val ACTION_CLOSE = "com.sven.cardesk.DEBUG_IME_OVERLAY_CLOSE"
        const val EXTRA_DISPLAY_ID = "displayId"
        const val EXTRA_PACKAGE_NAME = "packageName"
    }
}
