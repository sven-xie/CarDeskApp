package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.voice.VoiceKeyboardInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 仅 debug 包：通过广播验证语音“键盘输入”的完整注入链路，
 * 用于不方便说话时在车机上复现 Flutter / WebView 输入框。
 *
 * `adb shell am broadcast -a com.sven.cardesk.DEBUG_KEYBOARD_INPUT \
 *   --es text "你好" -p com.sven.cardesk`
 */
class VoiceKeyboardDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra(EXTRA_TEXT)
        if (text.isNullOrEmpty()) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val result = VoiceKeyboardInput.submit(context, text)
                AppLog.logI("VoiceKeyboardDebugReceiver result=$result text=$text")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val EXTRA_TEXT = "text"
    }
}
