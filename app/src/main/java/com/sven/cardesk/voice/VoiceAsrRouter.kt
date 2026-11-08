package com.sven.cardesk.voice

import android.content.Context
import com.sven.cardesk.core.log.AppLog

/**
 * 语音识别路由：优先华为在线识别，不可用时自动降级为系统识别。
 *
 * 降级是进程级、单向的（一旦确认华为不可用，本次进程生命周期内都使用系统识别），
 * 避免在一次唤醒流程里反复尝试导致延迟。
 */
class VoiceAsrRouter(context: Context) : VoiceAsrEngine {

    private val huaweiEngine = HuaweiAsrEngine(context)
    private val systemEngine = SystemAsrEngine(context)

    private var useHuawei = true
    private var activeEngine: VoiceAsrEngine? = null
    private var listener: VoiceAsrListener? = null
    private var config: VoiceAsrConfig? = null

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        this.config = config
        this.listener = listener
        startWith(if (useHuawei) huaweiEngine else systemEngine)
    }

    override fun stop() {
        activeEngine?.stop()
    }

    override fun release() {
        activeEngine = null
        listener = null
        config = null
        huaweiEngine.release()
        systemEngine.release()
    }

    override fun isActive(): Boolean = activeEngine?.isActive() == true

    private fun startWith(engine: VoiceAsrEngine) {
        val target = listener ?: return
        val sessionConfig = config ?: return
        activeEngine = engine

        engine.start(sessionConfig, object : VoiceAsrListener {
            override fun onListening() = target.onListening()

            override fun onSpeechStart() = target.onSpeechStart()

            override fun onPartial(text: String) = target.onPartial(text)

            override fun onResult(text: String) = target.onResult(text)

            override fun onState(state: Int) = target.onState(state)

            override fun onError(code: Int, message: String) {
                if (engine === huaweiEngine && VoiceAsrErrors.shouldFallbackToSystem(code)) {
                    AppLog.w("VoiceAsrRouter 华为语音不可用 code=$code message=$message，切换到系统语音识别")
                    useHuawei = false
                    huaweiEngine.stop()
                    startWith(systemEngine)
                    return
                }
                target.onError(code, message)
            }
        })
    }
}
