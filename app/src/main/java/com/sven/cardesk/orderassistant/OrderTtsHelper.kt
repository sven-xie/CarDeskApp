package com.sven.cardesk.orderassistant

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.sven.cardesk.core.log.AppLog
import java.util.Locale

/** 用于新订单提醒和上车欢迎语的小型 TTS 门面。 */
object OrderTtsHelper {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var initialising = false
    private var ready = false

    fun speak(context: Context, text: String) {
        if (text.isBlank()) return
        val appContext = context.applicationContext
        mainHandler.post {
            if (ready) {
                speakInternal(text)
                return@post
            }
            if (initialising) return@post
            initialising = true
            tts = TextToSpeech(appContext) { status ->
                initialising = false
                val engine = tts
                if (status == TextToSpeech.SUCCESS && engine != null) {
                    val result = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
                    ready = result != TextToSpeech.LANG_MISSING_DATA &&
                            result != TextToSpeech.LANG_NOT_SUPPORTED
                    if (ready) {
                        AppLog.i("OrderTtsHelper 中文 TTS 初始化完成")
                        engine.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) = Unit
                                override fun onDone(utteranceId: String?) = Unit

                                @Deprecated("Deprecated in Java", ReplaceWith("Unit"))
                                override fun onError(utteranceId: String?) = Unit
                            }
                        )
                        speakInternal(text)
                    } else {
                        AppLog.i("OrderTtsHelper Chinese TTS unavailable")
                    }
                } else {
                    AppLog.i("OrderTtsHelper init failed: $status")
                    runCatching { engine?.shutdown() }
                    tts = null
                }
            }
        }
    }

    private fun speakInternal(text: String) {
        val engine = tts ?: return
        runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "order_assistant_${System.currentTimeMillis()}")
        }.onFailure { AppLog.i("OrderTtsHelper speak failed: $it") }
    }

    fun stop() {
        mainHandler.post {
            runCatching { tts?.stop() }
        }
    }

    fun shutdown() {
        mainHandler.post {
            ready = false
            runCatching { tts?.shutdown() }
            tts = null
        }
    }
}
