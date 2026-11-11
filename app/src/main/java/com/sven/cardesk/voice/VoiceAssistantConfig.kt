package com.sven.cardesk.voice

/**
 * 语音助手固定参数。
 *
 * 唤醒词由本地 KWS 离线模型持续监听；唤醒后的指令识别优先华为在线 ASR，
 * 网络异常时降级 sherpa 本地流式识别。
 */
object VoiceAssistantConfig {

    /** 默认唤醒词；匹配时会对同音字做归一化处理。 */
    const val WAKE_PHRASE = "你好小伴"

    /** 唤醒灵敏度：1（稳健）～ 5（灵敏），默认 3。 */
    const val DEFAULT_WAKE_SENSITIVITY = 3
    const val MIN_WAKE_SENSITIVITY = 1
    const val MAX_WAKE_SENSITIVITY = 5

    /** 唤醒后 TTS 应答。 */
    const val TTS_WAKE_REPLY = "我在"

    /** 指令识别：唤醒后最多等待 10s 开口，静音 900ms 后结束。 */
    const val COMMAND_START_MUTE_MS = 10_000
    const val COMMAND_END_MUTE_MS = 900

    /** 指令识别的兜底超时，避免 SDK 不回调时一直占用麦克风。 */
    const val COMMAND_WATCHDOG_MS = 25_000L

    /** 请求独占音频焦点后，等待视频 / 音乐播放器真正暂停的时间。 */
    const val AUDIO_FOCUS_SETTLE_MS = 350L

    /** TTS 播报结束后等待扬声器余音衰减，再启动 ASR，避免“我在”被识别。 */
    const val TTS_ECHO_TAIL_MS = 300L

    /** 识别结果在悬浮窗停留时长。 */
    const val RESULT_HOLD_MS = 5_000L

    /** AI 回答播报结束后，在悬浮窗额外停留时长。 */
    const val AI_RESULT_HOLD_MS = 1_500L

    /** 正常轮次结束后的重启间隔。 */
    const val RESTART_DELAY_MS = 200L

    /** 网络 / 服务异常后的重启间隔，避免频繁重建造成耗电。 */
    const val ERROR_RESTART_DELAY_MS = 2_000L

    /** 本地唤醒引擎初始化失败后的重试间隔。 */
    const val LOCAL_WAKE_RETRY_MS = 30_000L

    /** 灵动岛悬浮窗尺寸（dp）。 */
    const val ISLAND_COMPACT_WIDTH_DP = 264
    const val ISLAND_EXPANDED_WIDTH_DP = 480
    const val ISLAND_TOP_MARGIN_DP = 16
}
