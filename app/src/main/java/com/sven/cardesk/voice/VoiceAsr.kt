package com.sven.cardesk.voice

/** 一轮语音识别的参数。 */
data class VoiceAsrConfig(
    val startMuteMs: Int,
    val endMuteMs: Int,
    val punctuation: Boolean
)

/** 识别引擎回调；所有回调保证在主线程执行。 */
interface VoiceAsrListener {
    fun onListening()
    fun onSpeechStart()
    fun onPartial(text: String)
    fun onResult(text: String)
    fun onError(code: Int, message: String)
    fun onState(state: Int)
}

/** 语音识别引擎抽象：华为在线 ASR 与系统 SpeechRecognizer 共用。 */
interface VoiceAsrEngine {
    fun start(config: VoiceAsrConfig, listener: VoiceAsrListener)
    fun stop()
    fun release()
    fun isActive(): Boolean
}

object VoiceAsrStates {
    const val STATE_NO_SOUND = 2
    const val STATE_NO_SOUND_TIMES_EXCEED = 3
    const val STATE_NO_NETWORK = 7
}

object VoiceAsrErrors {
    const val ERROR_INIT = -1001
    const val ERROR_START = -1002

    /** 华为 AGC 配置错误：appId / apiKey / package 不匹配。 */
    const val ERROR_CONFIG = -1003

    /** 华为在线识别错误码（与 MLAsrConstants 保持一致）。 */
    const val ERROR_NO_NETWORK = 11202
    const val ERROR_SERVICE_UNAVAILABLE = 11203
    const val ERROR_NO_UNDERSTAND = 11204
    const val ERROR_INVALID_TOKEN = 11219

    /** 这些错误说明当前设备无法使用华为在线识别，应切换到系统识别兜底。 */
    fun shouldFallbackToSystem(code: Int): Boolean = when (code) {
        ERROR_INIT,
        ERROR_START,
        ERROR_SERVICE_UNAVAILABLE,
        ERROR_INVALID_TOKEN -> true

        // 配置错误必须明确提示，不能静默降级后让用户以为华为识别可用。
        ERROR_CONFIG -> false
        else -> false
    }
}
