package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sven.cardesk.core.tts.TtsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 仅 debug 包：通过广播验证 Qwen3-TTS-Flash 合成链路。 */
class TtsDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "你好，我是小伴，很高兴为你服务。"
        Log.i(TAG, "开始 Qwen TTS：$text")
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val result = TtsRepository.fetch(context, text)
            Log.i(
                TAG,
                "Qwen TTS url=${result.getOrNull()?.url} " +
                        "error=${result.exceptionOrNull()?.message}"
            )
            pending.finish()
        }
    }

    private companion object {
        const val TAG = "TtsDebugReceiver"
    }
}
