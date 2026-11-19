package com.sven.cardesk.voice

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.MyMediaTTSHelper

/**
 * 语音助手 TTS。
 *
 * 统一改用接单助手的 [MyMediaTTSHelper]（TTS 合成到文件 + MediaPlayer 播放），
 * 与接单助手共用同一个 TTS 引擎，但使用独立的 [MyMediaTTSHelper.TYPE_ASSISTANT]：
 * - 语音助手停止播报时只清理自己的队列，不影响新订单警示；
 * - 播报正常结束时回调 onDone，语音助手据此立即开启指令识别。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext

    fun init() {
        MyMediaTTSHelper.init(appContext)
    }

    /** 唤醒应答“我在”：直接播放 res/raw/xiao_ban_echo.mp3，不走 TTS 合成。 */
    fun speakWake(onDone: () -> Unit) {
        MyMediaTTSHelper.init(appContext)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        MyMediaTTSHelper.play(
            type = MyMediaTTSHelper.TYPE_ASSISTANT_WAKE,
            text = VoiceAssistantConfig.TTS_WAKE_REPLY,
            onDone = onDone
        )
    }

    /** 播报一段文本；正常播放结束后回调 [onDone]，被 [stop] 取消时不回调。 */
    fun speak(text: String, onDone: () -> Unit) {
        // 接单助手停止时可能整体 shutdown 过 TTS；这里按需重新初始化（幂等）。
        MyMediaTTSHelper.init(appContext)
        // 先清掉语音助手上一段（含唤醒应答），避免两段叠在一起。
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        MyMediaTTSHelper.play(
            type = MyMediaTTSHelper.TYPE_ASSISTANT,
            text = text,
            onDone = onDone
        )
    }

    fun stop() {
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
    }

    /** 共用引擎由 MyMediaTTSHelper 统一管理，这里只停止语音助手自己的播报。 */
    fun shutdown() {
        stop()
        AppLog.logI("VoiceAssistantTts shutdown（仅停止语音助手播报）")
    }
}
