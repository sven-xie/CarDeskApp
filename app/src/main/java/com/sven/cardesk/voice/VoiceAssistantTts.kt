package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.sven.cardesk.core.log.AppLog
import java.util.Locale
import kotlin.math.max

/**
 * 语音助手专用 TTS。
 *
 * 与接单助手的 MyMediaTTSHelper 不同，这里不修改系统音量、不循环播放，
 * 只负责短句应答（“我在”），并使用 USAGE_ASSISTANT 音频属性，
 * 播放结束后通过回调继续启动指令识别。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pendingId: String? = null
    private var pendingDone: (() -> Unit)? = null
    private var pendingTextLength = 0
    private var timeoutRunnable: Runnable? = null

    fun init() {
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
            AppLog.w("VoiceAssistantTts 初始化失败 status=$status")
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
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                mainHandler.post { finish(utteranceId) }
            }

            @Deprecated("Deprecated in Java", ReplaceWith("Unit"))
            override fun onError(utteranceId: String?) {
                mainHandler.post { finish(utteranceId) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { finish(utteranceId) }
            }
        })
        ready = language != TextToSpeech.LANG_MISSING_DATA &&
                language != TextToSpeech.LANG_NOT_SUPPORTED
        AppLog.i("VoiceAssistantTts 初始化完成 ready=$ready language=$language")
    }

    /** 播报一段文本；无论成功失败，最终都会回调 [onDone]。 */
    fun speak(text: String, onDone: () -> Unit) {
        mainHandler.post {
            val engine = tts
            if (!ready || engine == null) {
                AppLog.w("VoiceAssistantTts 未就绪，跳过播报")
                onDone()
                return@post
            }
            clearPending()
            val id = "voice_assistant_${++sequence}"
            pendingId = id
            pendingDone = onDone
            pendingTextLength = text.length
            scheduleTimeout(id)
            val result = runCatching {
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            }.getOrDefault(TextToSpeech.ERROR)
            if (result != TextToSpeech.SUCCESS) {
                AppLog.w("VoiceAssistantTts 播报失败 result=$result")
                finish(id)
            }
        }
    }

    fun stop() {
        mainHandler.post {
            clearPending()
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        mainHandler.post {
            clearPending()
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ready = false
        }
    }

    private fun scheduleTimeout(utteranceId: String) {
        cancelTimeout()
        val extra = pendingTextLength * 220L
        val runnable = Runnable { finish(utteranceId) }
        timeoutRunnable = runnable
        mainHandler.postDelayed(runnable, max(3_000L, 1_500L + extra))
    }

    private fun finish(utteranceId: String?) {
        val id = pendingId ?: return
        if (utteranceId != null && utteranceId != id) return
        cancelTimeout()
        val done = pendingDone
        pendingId = null
        pendingDone = null
        done?.invoke()
    }

    private fun clearPending() {
        cancelTimeout()
        pendingId = null
        pendingDone = null
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }
}
