package com.sven.cardesk.voice

/**
 * 语音助手识别期间的全局音频静音状态。
 *
 * 识别时会把本机媒体 / 通知 / 系统音量压到 0，避免平板自己的声音进入 ASR。
 * 接单助手等其它播报模块在调整音量前检查该标记，避免它们恢复音量时把 ASR 静音解除。
 */
object VoiceAudioState {

    @Volatile
    var asrMuting: Boolean = false
}
