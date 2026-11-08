package com.sven.cardesk.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.sven.cardesk.core.log.AppLog

/**
 * 系统语音识别兜底引擎。
 *
 * 当设备没有 HMS Core / 华为在线识别鉴权失败时自动启用，
 * 复用与华为引擎相同的一轮会话回调协议，保证上层状态机无需区分。
 */
class SystemAsrEngine(context: Context) : VoiceAsrEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var sessionId = 0
    private var active = false

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        mainHandler.post {
            stopInternal()
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                listener.onError(VoiceAsrErrors.ERROR_INIT, "当前车机未安装语音识别服务")
                return@post
            }
            val id = ++sessionId
            active = true
            val created = runCatching {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }.onFailure {
                AppLog.w("SystemAsrEngine 初始化失败：${it.message}")
            }.getOrNull()
            if (created == null) {
                active = false
                listener.onError(VoiceAsrErrors.ERROR_INIT, "语音识别初始化失败")
                return@post
            }
            recognizer = created
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (isCurrent(id)) listener.onListening()
                }

                override fun onBeginningOfSpeech() {
                    if (isCurrent(id)) listener.onSpeechStart()
                }

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isCurrent(id)) return
                    val text = firstResult(partialResults)
                    if (text.isNotBlank()) listener.onPartial(text)
                }

                override fun onResults(results: Bundle?) {
                    if (!isCurrent(id)) return
                    active = false
                    listener.onResult(firstResult(results))
                    stopInternal()
                }

                override fun onError(error: Int) {
                    if (!isCurrent(id)) return
                    active = false
                    val mapped = mapError(error)
                    AppLog.w("SystemAsrEngine 识别出错 error=$error -> ${mapped.second}")
                    listener.onError(mapped.first, mapped.second)
                    stopInternal()
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val completeSilence = config.endMuteMs.toLong()
            val possiblyCompleteSilence = (config.endMuteMs - 200L).coerceAtLeast(300L)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    completeSilence
                )
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    possiblyCompleteSilence
                )
            }
            val started = runCatching { created.startListening(intent) }
                .onFailure {
                    AppLog.w("SystemAsrEngine 启动失败：${it.message}")
                }
                .isSuccess
            if (!started) {
                active = false
                listener.onError(VoiceAsrErrors.ERROR_START, "语音识别启动失败")
                stopInternal()
            } else {
                AppLog.i("SystemAsrEngine 开始识别 session=$id")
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

    private fun firstResult(bundle: Bundle?): String =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()
            .orEmpty()

    private fun stopInternal() {
        sessionId++
        active = false
        val old = recognizer
        recognizer = null
        if (old != null) {
            runCatching { old.cancel() }
            runCatching { old.destroy() }
        }
    }

    private fun mapError(error: Int): Pair<Int, String> = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceAsrErrors.ERROR_NO_UNDERSTAND to "没有听清，请再说一次"

        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> VoiceAsrErrors.ERROR_NO_NETWORK to "网络不可用"

        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            VoiceAsrErrors.ERROR_START to "没有麦克风权限"

        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            VoiceAsrErrors.ERROR_START to "语音识别忙碌中，请稍后"

        SpeechRecognizer.ERROR_AUDIO ->
            VoiceAsrErrors.ERROR_START to "录音出现错误"

        SpeechRecognizer.ERROR_SERVER ->
            VoiceAsrErrors.ERROR_SERVICE_UNAVAILABLE to "语音识别服务异常"

        else -> VoiceAsrErrors.ERROR_START to "语音识别失败（$error）"
    }
}
