package com.sven.cardesk.voice

import android.content.Context
import com.k2fsa.sherpa.asr.SherpaAsrEngine
import com.k2fsa.sherpa.asr.VoiceAsrConfig
import com.k2fsa.sherpa.asr.VoiceAsrEngine
import com.k2fsa.sherpa.asr.VoiceAsrErrors
import com.k2fsa.sherpa.asr.VoiceAsrListener
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.text.TraditionalChineseConverter

/**
 * 指令识别路由：
 * - 默认优先华为在线语音识别；
 * - 华为因网络 / 服务异常不可用时，自动降级为 sherpa-ncnn 本地流式识别；
 * - 配置错误（3002 等）不降级，直接提示用户检查 AGC 配置。
 *
 * 每次新的指令识别都会重新从华为开始，网络恢复后自动回到在线识别。
 */
class VoiceAsrRouter(context: Context) : VoiceAsrEngine {

    private val appContext = context.applicationContext
    private val huaweiEngine = HuaweiAsrEngine(context)
    private val sherpaEngine = SherpaAsrEngine

    private var activeEngine: VoiceAsrEngine? = null
    private var listener: VoiceAsrListener? = null
    private var config: VoiceAsrConfig? = null

    init {
        SherpaAsrEngine.initialize(context)
    }

    /**
     * 预热识别引擎：在线识别器提前创建，本地兜底模型后台加载。
     * 避免唤醒后第一次开麦时才开始初始化，导致开头几个音节丢失。
     */
    fun prewarm() {
        huaweiEngine.prewarm()
        SherpaAsrEngine.prewarm(
            appContext,
            VoiceAsrConfig(
                startMuteMs = VoiceAssistantConfig.COMMAND_START_MUTE_MS,
                endMuteMs = VoiceAssistantConfig.COMMAND_END_MUTE_MS,
                punctuation = true
            )
        )
    }

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        this.config = config
        this.listener = listener
        startWith(huaweiEngine)
    }

    override fun stop() {
        activeEngine?.stop()
    }

    override fun release() {
        activeEngine = null
        listener = null
        config = null
        huaweiEngine.release()
        sherpaEngine.release()
    }

    override fun isActive(): Boolean = activeEngine?.isActive() == true

    private fun startWith(engine: VoiceAsrEngine) {
        val target = listener ?: return
        val sessionConfig = config ?: return
        activeEngine = engine

        engine.start(sessionConfig, object : VoiceAsrListener {
            override fun onListening() = target.onListening()

            override fun onSpeechStart() = target.onSpeechStart()

            override fun onPartial(text: String) =
                target.onPartial(TraditionalChineseConverter.toSimplified(appContext, text))

            override fun onResult(text: String) =
                target.onResult(TraditionalChineseConverter.toSimplified(appContext, text))

            override fun onState(state: Int) = target.onState(state)

            override fun onError(code: Int, message: String) {
                if (engine === huaweiEngine && shouldFallbackToSherpa(code)) {
                    val configHint = if (code == VoiceAsrErrors.ERROR_SERVICE_UNAVAILABLE &&
                        message.contains("1003")
                    ) {
                        "（若持续失败，请检查 AGC agconnect-services.json 的 app_id 是否与当前包名" +
                                " com.sven.cardesk 匹配，以及签名证书指纹是否已在 AGC 配置）"
                    } else {
                        ""
                    }
                    AppLog.logW(
                        "VoiceAsrRouter 华为识别失败 code=$code message=$message$configHint，" +
                                "切换到 sherpa 本地流式识别"
                    )
                    huaweiEngine.stop()
                    startWith(sherpaEngine)
                    return
                }
                target.onError(code, message)
            }
        })
    }

    /**
     * 网络 / 服务 / 鉴权 / 初始化异常都降级到本地 sherpa；
     * 配置错误和“没有听清”不降级，避免掩盖真实问题或重复识别。
     */
    private fun shouldFallbackToSherpa(code: Int): Boolean = when (code) {
        VoiceAsrErrors.ERROR_CONFIG,
        VoiceAsrErrors.ERROR_NO_UNDERSTAND -> false

        else -> true
    }
}
