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
import java.util.concurrent.Executors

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
    private val releaseExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "HuaweiAsrRelease").apply { isDaemon = true }
    }

    private var recognizer: MLAsrRecognizer? = null
    private var sessionId = 0
    private var active = false

    /** 识别出错时需要销毁 recognizer，避免复用异常状态。 */
    private var needsRelease = false

    /** 每次 start / stop 递增，取消防销毁期间排队中的旧启动请求。 */
    @Volatile
    private var startRequestId = 0

    /** recognizer.destroy() 可能阻塞数秒；放到后台执行，避免卡住主线程和重新唤醒。 */
    @Volatile
    private var releasing = false

    private val subErrorRegex = Regex("subError code:\\s*(\\d+)")

    /**
     * 提前创建 MLAsrRecognizer（不开始录音），避免首次开麦时才初始化导致开头丢音。
     */
    fun prewarm() {
        runOnMain {
            if (releasing || recognizer != null) return@runOnMain
            ensureRecognizer()
        }
    }

    private fun ensureRecognizer(): MLAsrRecognizer? {
        recognizer?.let { return it }
        val created = runCatching {
            MLApplication.getInstance().apiKey = BuildConfig.HUAWEI_ASR_API_KEY
            MLAsrRecognizer.createAsrRecognizer(appContext)
        }.onFailure {
            AppLog.logW("HuaweiAsrEngine 初始化失败：${it.message}")
        }.getOrNull()
        if (created != null) {
            recognizer = created
        }
        return created
    }

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        startRequestId++
        val requestId = startRequestId
        // 通常由主线程调用：直接执行，避免 mainHandler.post 额外延迟一帧才开麦。
        runOnMain { startInternal(requestId, config, listener) }
    }

    private fun startInternal(
        requestId: Int,
        config: VoiceAsrConfig,
        listener: VoiceAsrListener
    ) {
            if (requestId != startRequestId) return
            if (releasing) {
                // 上一轮 recognizer 还在后台销毁（可能阻塞数秒），稍后重试，
                // 避免新旧 recognizer 同时抢占麦克风。
                mainHandler.postDelayed({
                    if (requestId == startRequestId) start(config, listener)
                }, RELEASE_RETRY_MS)
                return
            }
            // 正常情况下上一轮已经自然结束（active=false），可复用 recognizer；
            // 若仍处于录音中（异常调用），先彻底停止再等后台销毁完成。
            if (active) {
                stopInternal()
                mainHandler.postDelayed({
                    if (requestId == startRequestId) start(config, listener)
                }, RELEASE_RETRY_MS)
                return
            }
            val id = ++sessionId
            active = true
            needsRelease = false

            val created = ensureRecognizer()
            if (created == null) {
                active = false
                listener.onError(VoiceAsrErrors.ERROR_INIT, "语音识别初始化失败")
                return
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
                ) {
//                    // 仅 debug 包落盘：这是 SDK 准备上传给云端的原始 PCM。
//                    AsrAudioDump.write(data, energy)
                }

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
//                    AsrAudioDump.stop()
                    mainHandler.post {
                        if (!isCurrent(id)) return@post
                        active = false
                        needsRelease = false
                        listener.onResult(text)
                    }
                }

                override fun onError(error: Int, errorMessage: String?) {
                    if (!isCurrent(id)) return
                    val message = errorMessage.orEmpty()
//                    AsrAudioDump.stop()
                    mainHandler.post {
                        if (!isCurrent(id)) return@post
                        active = false
                        needsRelease = true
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
//            AsrAudioDump.start(appContext)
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

    override fun stop() {
        startRequestId++
        runOnMain {
            // 自然结束（onResults）后 recognizer 已停止录音，直接保留给下一轮复用。
            // 只有仍在识别或发生过错误时才销毁，避免 5 秒左右的 destroy 延迟。
            if (active || needsRelease) {
                stopInternal()
            } else {
                AppLog.logI("HuaweiAsrEngine 当前未识别，保留 recognizer 供下一轮复用")
            }
        }
    }

    override fun release() {
        startRequestId++
        runOnMain { stopInternal() }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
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
        needsRelease = false
//        AsrAudioDump.stop()
        val old = recognizer
        recognizer = null
        if (old == null) return
        releasing = true
        val startedAt = System.currentTimeMillis()
        releaseExecutor.execute {
            runCatching { old.destroy() }
                .onFailure { AppLog.logW("HuaweiAsrEngine 释放识别器失败：${it.message}") }
            releasing = false
            AppLog.logI(
                "HuaweiAsrEngine 识别器已在后台释放 cost=${System.currentTimeMillis() - startedAt}ms"
            )
        }
    }

    private companion object {
        /** recognizer 后台销毁期间的重试间隔。 */
        const val RELEASE_RETRY_MS = 100L
    }
}
