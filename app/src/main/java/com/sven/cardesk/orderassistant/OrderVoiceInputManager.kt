package com.sven.cardesk.orderassistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.text.TraditionalChineseConverter
import com.sven.cardesk.voice.VoiceAssistantBus

/**
 * “报手机尾号”流程的语音采集。
 *
 * 桌面端把司机 App 运行在虚拟显示上，因此识别完成后直接把数字注入该显示，
 * 而不依赖手机输入法。
 */
class OrderVoiceInputManager(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var listening = false

    fun isListening(): Boolean = listening

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    fun start(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mainHandler.post {
            if (listening) return@post
            AppLog.logI("OrderVoiceInputManager 启动语音输入")
            if (!isAvailable()) {
                AppLog.logW("OrderVoiceInputManager 语音识别服务不可用")
                onError("当前车机未安装语音识别服务")
                return@post
            }
            MyMediaTTSHelper.stop()
            releaseRecognizer()
            val created = runCatching {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }.getOrNull()
            if (created == null) {
                AppLog.logE("OrderVoiceInputManager 语音识别器创建失败")
                onError("语音识别初始化失败")
                return@post
            }
            recognizer = created
            VoiceAssistantBus.setExternalMicBusy(true)
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listening = true
                    AppLog.logI("OrderVoiceInputManager 麦克风就绪，等待用户说话")
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { TraditionalChineseConverter.toSimplified(appContext, it) }
                        ?.let(onPartial)
                }

                override fun onResults(results: Bundle?) {
                    listening = false
                    VoiceAssistantBus.setExternalMicBusy(false)
                    val text = TraditionalChineseConverter.toSimplified(
                        appContext,
                        results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                    )
                    if (text.isBlank()) {
                        AppLog.logW("OrderVoiceInputManager 语音识别结果为空")
                        onError("没有听清，请再说一次")
                    } else {
                        AppLog.logI("OrderVoiceInputManager 语音识别完成，文本长度=${text.length}")
                        onResult(text)
                    }
                }

                override fun onError(error: Int) {
                    listening = false
                    VoiceAssistantBus.setExternalMicBusy(false)
                    AppLog.logW("OrderVoiceInputManager 语音识别出错 error=$error")
                    onError(errorMessage(error))
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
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
                    900L
                )
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    700L
                )
            }
            runCatching { created.startListening(intent) }
                .onFailure {
                    AppLog.logI("OrderVoiceInputManager start failed: $it")
                    listening = false
                    VoiceAssistantBus.setExternalMicBusy(false)
                    onError("语音识别启动失败")
                }
            listening = true
        }
    }

    fun stop() {
        mainHandler.post {
            listening = false
            VoiceAssistantBus.setExternalMicBusy(false)
            AppLog.logI("OrderVoiceInputManager 停止语音输入")
            runCatching { recognizer?.stopListening() }
        }
    }

    fun release() {
        mainHandler.post {
            listening = false
            VoiceAssistantBus.setExternalMicBusy(false)
            AppLog.logI("OrderVoiceInputManager 释放语音输入资源")
            releaseRecognizer()
        }
    }

    private fun releaseRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun errorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "录音出现错误"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别已取消"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有麦克风权限"
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络异常"

        SpeechRecognizer.ERROR_NO_MATCH -> "没有听清，请再说一次"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别忙碌中，请稍后"
        SpeechRecognizer.ERROR_SERVER -> "语音识别服务异常"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "未检测到说话"
        else -> "语音识别失败（$error）"
    }

    companion object {
        private val chineseDigits = mapOf(
            '零' to '0',
            '洞' to '0',
            '〇' to '0',
            '一' to '1',
            '幺' to '1',
            '二' to '2',
            '两' to '2',
            '三' to '3',
            '四' to '4',
            '五' to '5',
            '六' to '6',
            '七' to '7',
            '拐' to '7',
            '八' to '8',
            '九' to '9'
        )

        fun extractTailDigits(text: String): String? {
            val digits = StringBuilder()
            for (ch in text) {
                when {
                    ch in '0'..'9' -> digits.append(ch)
                    chineseDigits.containsKey(ch) -> digits.append(chineseDigits[ch])
                }
            }
            if (digits.length < 4) return null
            return digits.takeLast(4).toString()
        }
    }
}
