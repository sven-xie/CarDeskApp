package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.k2fsa.sherpa.tts.SherpaOfflineTts

/** 仅 debug 包：通过广播验证内置离线 TTS（adb shell am broadcast -a com.sven.cardesk.DEBUG_TTS）。 */
class TtsDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "你好，我是小伴，很高兴为你服务。"
        Log.i(TAG, "开始离线 TTS：$text")
        SherpaOfflineTts.speak(context.applicationContext, text) { spoken ->
            Log.i(TAG, "离线 TTS 结束 spoken=$spoken")
        }
    }

    private companion object {
        const val TAG = "TtsDebugReceiver"
    }
}
