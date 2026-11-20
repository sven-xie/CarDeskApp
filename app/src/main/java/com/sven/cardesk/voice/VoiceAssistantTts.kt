package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.sven.cardesk.core.log.AppLog
import com.k2fsa.sherpa.tts.SherpaOfflineTts
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import java.util.Locale
import kotlin.math.max

/**
 * 语音助手 TTS。
 *
 * - 文本播报（AI 回复、快捷指令回复）：直接使用系统 [TextToSpeech.speak]，
 *   不再“合成到缓存文件再用 MediaPlayer 播放”，避免多一次文件 IO 和首字延迟；
 * - 唤醒应答“我在”：直接播放打包音频 res/raw/xiao_ban_echo.mp3（不创建临时文件）；
 * - 回调参数 spoken：true=实际播放完成，false=未就绪/启动失败，由上层决定文字停留时长。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext
    private val SYSTEM_TTS_START_TIMEOUT_MS = 4_000L
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pendingId: String? = null
    private var pendingDone: ((Boolean) -> Unit)? = null
    private var pendingTextLength = 0
    private var pendingText: String? = null
    private var pendingStarted = false
    private var timeoutRunnable: Runnable? = null
    private var startTimeoutRunnable: Runnable? = null

    fun init() {
        // 唤醒应答音频由共用 helper 直接播放 raw 资源；
        // 同时后台预热内置 sherpa-onnx 离线 TTS（车机没有系统 TTS 时使用）。
        MyMediaTTSHelper.init(appContext)
        SherpaOfflineTts.init(appContext)
        if (tts != null) return
        mainHandler.post {
            if (tts != null) return@post
            tts = TextToSpeech(appContext) { status -> onInit(status) }
        }
    }

    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            ready = false
            AppLog.logW("VoiceAssistantTts 初始化失败 status=$status，动态文本无法播报")
            return
        }
        val language = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                mainHandler.post {
                    val id = pendingId
                    if (id != null && id == utteranceId) {
                        pendingStarted = true
                        cancelStartTimeout()
                        scheduleCompletionTimeout(id)
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post { finish(utteranceId, true) }
            }

            @Deprecated("Deprecated in Java", ReplaceWith("Unit"))
            override fun onError(utteranceId: String?) {
                mainHandler.post { finish(utteranceId, false) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { finish(utteranceId, false) }
            }
        })
        ready = language != TextToSpeech.LANG_MISSING_DATA &&
                language != TextToSpeech.LANG_NOT_SUPPORTED
        AppLog.logI("VoiceAssistantTts 初始化完成 ready=$ready language=$language")
        if (!ready) {
            AppLog.logW("VoiceAssistantTts 没有可用的中文语音引擎/语音数据，动态文本无法播报")
        }
    }

    /** 播报一段文本；实际播放完成回调 true，未就绪/启动失败回调 false。 */
    fun speak(text: String, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            val engine = tts
            if (!ready || engine == null) {
                AppLog.logW("系统 TTS 未就绪，改用 sherpa 离线 TTS")
                speakOffline(text, onDone)
                return@post
            }
            clearPending()
            val id = "voice_assistant_${++sequence}"
            pendingId = id
            pendingDone = onDone
            pendingText = text
            pendingTextLength = text.length
            pendingStarted = false
            scheduleStartTimeout(id)
            val result = runCatching {
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                AppLog.logW("系统 TTS 播报失败 result=$result，改用 sherpa 离线 TTS")
                clearPending()
                speakOffline(text, onDone)
            }
        }
    }

    /**
     * 唤醒应答“我在”：直接播放 res/raw/xiao_ban_echo.mp3。
     * 走 MyMediaTTSHelper 的 raw 资源分支，不会生成临时音频文件。
     */
    fun speakWake(onDone: (Boolean) -> Unit) {
        MyMediaTTSHelper.init(appContext)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        MyMediaTTSHelper.play(
            type = MyMediaTTSHelper.TYPE_ASSISTANT_WAKE,
            text = VoiceAssistantConfig.TTS_WAKE_REPLY,
            onDone = onDone
        )
    }

    fun stop() {
        mainHandler.post {
            clearPending()
            runCatching { tts?.stop() }
        }
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        SherpaOfflineTts.stop()
    }

    fun shutdown() {
        mainHandler.post {
            clearPending()
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ready = false
        }
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        SherpaOfflineTts.release()
    }

    /** 系统 TTS 不可用 / 启动失败时，使用内置 sherpa-onnx 离线 TTS。 */
    private fun speakOffline(text: String, onDone: (Boolean) -> Unit) {
        SherpaOfflineTts.speak(appContext, text) { spoken ->
            mainHandler.post { onDone(spoken) }
        }
    }

    /** 系统 TTS 启动超时：第三方引擎可能一直不出声也不回调，此时直接切离线 TTS。 */
    private fun scheduleStartTimeout(utteranceId: String) {
        cancelStartTimeout()
        val runnable = Runnable {
            if (pendingId != utteranceId || pendingStarted) return@Runnable
            AppLog.logW("系统 TTS 启动超时，改用 sherpa 离线 TTS")
            val text = pendingText
            val done = pendingDone
            clearPending()
            runCatching { tts?.stop() }
            if (text != null && done != null) {
                speakOffline(text, done)
            } else {
                done?.invoke(false)
            }
        }
        startTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, SYSTEM_TTS_START_TIMEOUT_MS)
    }

    /** 已开始播报后的完成兜底；超时只收起，不再重复播放离线音频。 */
    private fun scheduleCompletionTimeout(utteranceId: String) {
        cancelTimeout()
        val extra = pendingTextLength * 220L
        val runnable = Runnable { finish(utteranceId, true) }
        timeoutRunnable = runnable
        mainHandler.postDelayed(runnable, max(3_000L, 1_500L + extra))
    }

    private fun finish(utteranceId: String?, spoken: Boolean) {
        val id = pendingId ?: return
        if (utteranceId != null && utteranceId != id) return
        cancelTimeout()
        cancelStartTimeout()
        val done = pendingDone
        pendingId = null
        pendingDone = null
        pendingText = null
        pendingStarted = false
        done?.invoke(spoken)
    }

    private fun clearPending() {
        cancelTimeout()
        cancelStartTimeout()
        pendingId = null
        pendingDone = null
        pendingText = null
        pendingStarted = false
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    private fun cancelStartTimeout() {
        startTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        startTimeoutRunnable = null
    }
}
