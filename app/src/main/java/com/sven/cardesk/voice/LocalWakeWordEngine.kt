package com.sven.cardesk.voice

import android.content.Context
import com.k2fsa.sherpa.kws.SherpaKwsEngine

/**
 * 本地唤醒路由：
 * - 默认唤醒词“你好小伴”使用 sherpa-onnx KWS（专用、低功耗、高唤醒率）；
 * - 自定义唤醒词暂时回退到 sherpa-ncnn 流式 ASR（支持任意文本匹配）。
 */
object LocalWakeWordEngine {

    fun start(
        context: Context,
        listener: SherpaWakeWordEngine.Listener,
        wakeWord: String,
        sensitivity: Int
    ) {
        if (wakeWord == VoiceAssistantConfig.WAKE_PHRASE) {
            SherpaWakeWordEngine.stop()
            SherpaKwsEngine.start(
                context = context,
                listener = object : SherpaKwsEngine.Listener {
                    override fun onWakeWord() = listener.onWakeWord("")

                    override fun onError(message: String) = listener.onError(message)
                },
                sensitivity = sensitivity
            )
        } else {
            SherpaKwsEngine.stop()
            SherpaWakeWordEngine.start(context, listener, wakeWord, sensitivity)
        }
    }

    fun stop() {
        SherpaKwsEngine.stop()
        SherpaWakeWordEngine.stop()
    }

    fun release() {
        SherpaKwsEngine.release()
        SherpaWakeWordEngine.release()
    }
}
