package com.sven.cardesk.voice

/**
 * 语音助手固定参数。
 *
 * 唤醒词由本地 KWS 离线模型持续监听；唤醒后的指令识别优先华为在线 ASR，
 * 网络异常时降级 sherpa 本地流式识别。
 */
object VoiceAssistantConfig {

    /** 默认唤醒词；匹配时会对同音字做归一化处理。 */
    const val WAKE_PHRASE = "小伴小伴"

    /** 唤醒灵敏度：1（稳健）～ 5（灵敏），默认 3。 */
    const val DEFAULT_WAKE_SENSITIVITY = 3
    const val MIN_WAKE_SENSITIVITY = 1
    const val MAX_WAKE_SENSITIVITY = 5

    /** 唤醒后 TTS 应答。 */
    const val TTS_WAKE_REPLY = "我在"

    /** 指令识别：唤醒后最多等待 10s 开口，静音 900ms 后结束。 */
    const val COMMAND_START_MUTE_MS = 10_000
    const val COMMAND_END_MUTE_MS = 1000

    /** 手机尾号页由接单助手自动触发时，允许司机等待更久再报四位尾号。 */
    const val PHONE_TAIL_START_MUTE_MS = 60_000

    /** 尾号页总识别窗口：没有拿到四位有效数字就持续重试，直到 60 秒结束。 */
    const val PHONE_TAIL_TOTAL_TIMEOUT_MS = 60_000L
    const val PHONE_TAIL_RETRY_DELAY_MS = 300L

    /** 指令识别的兜底超时，避免 SDK 不回调时一直占用麦克风。 */
    const val COMMAND_WATCHDOG_MS = 25_000L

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
