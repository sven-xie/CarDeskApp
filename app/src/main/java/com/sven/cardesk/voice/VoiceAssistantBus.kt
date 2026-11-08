package com.sven.cardesk.voice

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 麦克风占用协调。
 *
 * 接单助手（系统 SpeechRecognizer）与语音助手（华为 ASR）不能同时录音。
 * 接单助手开始 / 结束录音时通过这里广播状态，语音助手据此暂停和恢复唤醒监听。
 */
object VoiceAssistantBus {

    @Volatile
    var externalMicBusy: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addMicBusyListener(listener: (Boolean) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeMicBusyListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun setExternalMicBusy(busy: Boolean) {
        if (externalMicBusy == busy) return
        externalMicBusy = busy
        listeners.toList().forEach { it(busy) }
    }
}
