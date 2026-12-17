package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.k2fsa.sherpa.tts.SherpaOfflineTts
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import com.sven.cardesk.voice.tts.TtsPackageRepository

/** 仅 debug 包：通过广播验证内置离线 TTS（adb shell am broadcast -a com.sven.cardesk.DEBUG_TTS）。 */
class TtsDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "你好，我是小伴，很高兴为你服务。"
        val appContext = context.applicationContext
        if (intent.getBooleanExtra("system", false)) {
            Log.i(TAG, "开始系统 TTS：$text")
            MyMediaTTSHelper.init(appContext)
            MyMediaTTSHelper.play(
                MyMediaTTSHelper.TYPE_ASSISTANT,
                text,
                onDone = { spoken -> Log.i(TAG, "系统 TTS 结束 spoken=$spoken") }
            )
            return
        }
        val modelDir = TtsPackageRepository.installedDir(appContext)
        Log.i(TAG, "开始离线 TTS：$text modelDir=${modelDir?.absolutePath}")
        SherpaOfflineTts.init(appContext, modelDir)
        SherpaOfflineTts.speak(appContext, text) { spoken ->
            Log.i(TAG, "离线 TTS 结束 spoken=$spoken")
        }
    }

    private companion object {
        const val TAG = "TtsDebugReceiver"
    }
}
