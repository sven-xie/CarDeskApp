package com.sven.cardesk.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.tts.SherpaOfflineTts
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.MyMediaTTSHelper

/**
 * 语音助手 TTS。
 *
 * 音量一致性优先：
 * - 动态文本（AI 回复、快捷指令回复）与唤醒应答“我在”走同一条 MediaPlayer 播放链路
 *   （[MyMediaTTSHelper]）：临时提升媒体音量 + LoudnessEnhancer 增益，音量保持一致；
 * - 设备没有系统 TTS 时回退到内置 sherpa-onnx 离线 TTS，离线播放同样提升媒体音量并
 *   挂载 +10dB LoudnessEnhancer；
 * - 回调参数 spoken：true=实际播放完成，false=未就绪/启动失败，由上层决定文字停留时长。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    fun init() {
        // 与接单助手共用系统 TTS 合成 + MediaPlayer 播放链路；
        // 同时后台预热内置 sherpa-onnx 离线 TTS（车机没有系统 TTS 时使用）。
        MyMediaTTSHelper.init(appContext)
        SherpaOfflineTts.init(appContext)
    }

    /** 播报一段文本；实际播放完成回调 true，未就绪/启动失败回调 false。 */
    fun speak(text: String, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            val content = text.trim()
            if (content.isEmpty()) {
                onDone(false)
                return@post
            }
            MyMediaTTSHelper.init(appContext)
            if (!MyMediaTTSHelper.isTtsReady()) {
                AppLog.logW("系统 TTS 未就绪，改用 sherpa 离线 TTS")
                speakOffline(content, onDone)
                return@post
            }
            // 先清掉上一段助手播报，保证新回答立刻开始；与“我在”相同的播放 / 增益链路。
            MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
            MyMediaTTSHelper.play(
                type = MyMediaTTSHelper.TYPE_ASSISTANT,
                text = content,
                onDone = { spoken -> mainHandler.post { onDone(spoken) } }
            )
        }
    }

    /**
     * 唤醒应答“我在”：直接播放 res/raw/xiao_ban_echo.mp3。
     * 走 MyMediaTTSHelper 的 raw 资源分支，不会生成临时音频文件。
     */
    fun speakWake(onDone: (Boolean) -> Unit) {
        MyMediaTTSHelper.init(appContext)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        MyMediaTTSHelper.play(
            type = MyMediaTTSHelper.TYPE_ASSISTANT_WAKE,
            text = VoiceAssistantConfig.TTS_WAKE_REPLY,
            onDone = onDone
        )
    }

    fun stop() {
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        SherpaOfflineTts.stop()
    }

    fun shutdown() {
        stop()
        SherpaOfflineTts.release()
    }

    /** 系统 TTS 不可用 / 启动失败时，使用内置 sherpa-onnx 离线 TTS。 */
    private fun speakOffline(text: String, onDone: (Boolean) -> Unit) {
        SherpaOfflineTts.speak(appContext, text) { spoken ->
            mainHandler.post { onDone(spoken) }
        }
    }
}
