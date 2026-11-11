package com.sven.cardesk.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.huawei.hms.mlsdk.asr.MLAsrConstants
import com.huawei.hms.mlsdk.asr.MLAsrListener
import com.huawei.hms.mlsdk.asr.MLAsrRecognizer
import com.huawei.hms.mlsdk.common.MLApplication
import com.k2fsa.sherpa.asr.VoiceAsrConfig
import com.k2fsa.sherpa.asr.VoiceAsrEngine
import com.k2fsa.sherpa.asr.VoiceAsrErrors
import com.k2fsa.sherpa.asr.VoiceAsrListener
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AppLog

/**
 * 华为 HMS ML Kit 在线语音识别。
 *
 * 参考 CarPhoneExtention 的 `MyOnlineSpeechRecognizer`：
 * - `zh-CN` + 流式返回（onRecognizingResults），保证唤醒词尽快命中；
 * - 通过 VAD 前后静音时长控制一轮会话；
 * - 自然结束后复用 recognizer，唤醒命中 / 主动停止时才销毁。
 */
class HuaweiAsrEngine(context: Context) : VoiceAsrEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: MLAsrRecognizer? = null
    private var sessionId = 0
    private var active = false

    private val subErrorRegex = Regex("subError code:\\s*(\\d+)")

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        mainHandler.post {
            // 正常情况下上一轮已经自然结束（active=false），可复用 recognizer；
            // 若仍处于录音中（异常调用），先彻底停止再重建。
            if (active) {
                stopInternal()
            }
            val id = ++sessionId
            active = true

            val created = recognizer ?: run {
                val newRecognizer = runCatching {
                    MLApplication.getInstance().apiKey = BuildConfig.HUAWEI_ASR_API_KEY
                    MLAsrRecognizer.createAsrRecognizer(appContext)
                }.onFailure {
                    AppLog.logW("HuaweiAsrEngine 初始化失败：${it.message}")
                }.getOrNull()
                if (newRecognizer == null) {
                    active = false
                    listener.onError(VoiceAsrErrors.ERROR_INIT, "语音识别初始化失败")
                    return@post
                }
                recognizer = newRecognizer
                newRecognizer
            }

            created.setAsrListener(object : MLAsrListener {
                override fun onStartListening() {
                    if (!isCurrent(id)) return
                    mainHandler.post {
                        if (isCurrent(id)) listener.onListening()
                    }
                }

                override fun onStartingOfSpeech() {
                    if (!isCurrent(id)) return
                    mainHandler.post {
                        if (isCurrent(id)) listener.onSpeechStart()
                    }
                }

                override fun onVoiceDataReceived(
                    data: ByteArray?,
                    energy: Float,
                    bundle: Bundle?
                ) = Unit

                override fun onRecognizingResults(results: Bundle?) {
                    if (!isCurrent(id)) return
                    val text = results?.getString(MLAsrRecognizer.RESULTS_RECOGNIZING).orEmpty()
                    if (text.isBlank()) return
                    mainHandler.post {
                        if (isCurrent(id)) listener.onPartial(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!isCurrent(id)) return
                    val text = results?.getString(MLAsrRecognizer.RESULTS_RECOGNIZED)
                        ?.takeIf { it.isNotBlank() }
                        ?: results?.getString(MLAsrRecognizer.RESULTS_RECOGNIZING).orEmpty()
                    mainHandler.post {
                        if (!isCurrent(id)) return@post
                        active = false
                        listener.onResult(text)
                    }
                }

                override fun onError(error: Int, errorMessage: String?) {
                    if (!isCurrent(id)) return
                    val message = errorMessage.orEmpty()
                    mainHandler.post {
                        if (!isCurrent(id)) return@post
                        active = false
                        val mapped = mapCloudError(error, message)
                        listener.onError(mapped.first, mapped.second)
                    }
                }

                override fun onState(state: Int, params: Bundle?) {
                    if (!isCurrent(id)) return
                    mainHandler.post {
                        if (isCurrent(id)) listener.onState(state)
                    }
                }
            })

            val intent = Intent(MLAsrConstants.ACTION_HMS_ASR_SPEECH).apply {
                putExtra(MLAsrConstants.LANGUAGE, MLAsrConstants.LAN_ZH_CN)
                putExtra(MLAsrConstants.FEATURE, MLAsrConstants.FEATURE_WORDFLUX)
                putExtra(MLAsrConstants.VAD_START_MUTE_DURATION, config.startMuteMs)
                putExtra(MLAsrConstants.VAD_END_MUTE_DURATION, config.endMuteMs)
                putExtra(MLAsrConstants.PUNCTUATION_ENABLE, config.punctuation)
            }
            val started = runCatching { created.startRecognizing(intent) }
                .onFailure {
                    AppLog.logW("HuaweiAsrEngine 启动识别失败：${it.message}")
                }
                .isSuccess
            if (!started) {
                active = false
                listener.onError(VoiceAsrErrors.ERROR_START, "语音识别启动失败")
                stopInternal()
            } else {
                AppLog.logI(
                    "HuaweiAsrEngine 开始识别 session=$id " +
                            "startMute=${config.startMuteMs} endMute=${config.endMuteMs}"
                )
            }
        }
    }

    override fun stop() {
        mainHandler.post { stopInternal() }
    }

    override fun release() {
        mainHandler.post { stopInternal() }
    }

    override fun isActive(): Boolean = active

    private fun isCurrent(id: Int): Boolean = active && id == sessionId

    /**
     * 华为云端错误码：
     * 3001 token 无效、3002 参数非法（appId/package/API Key 配置不匹配）、
     * 3022 额度不足、4005/4006/4007 服务未订购 / 已停用 / 免费额度用尽。
     */
    private fun mapCloudError(error: Int, message: String): Pair<Int, String> {
        val subCode = subErrorRegex.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return when (subCode) {
            3001 -> VoiceAsrErrors.ERROR_INVALID_TOKEN to
                    "华为语音鉴权失败：请检查 API Key 是否有效"
            3002 -> VoiceAsrErrors.ERROR_CONFIG to
                    "华为语音配置错误：appId / API Key 与包名不匹配，请检查 agconnect-services.json"
            3022 -> VoiceAsrErrors.ERROR_SERVICE_UNAVAILABLE to
                    "华为语音服务额度不足，请检查 AGC 配额"
            4005, 4006, 4007 -> VoiceAsrErrors.ERROR_SERVICE_UNAVAILABLE to
                    "华为语音服务未开通或已停用，请在 AGC 开通 ML Kit ASR"
            else -> error to message
        }
    }

    private fun stopInternal() {
        sessionId++
        active = false
        val old = recognizer
        recognizer = null
        if (old != null) {
            runCatching { old.destroy() }
                .onFailure { AppLog.logW("HuaweiAsrEngine 释放识别器失败：${it.message}") }
        }
    }
}
