package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.tts.TtsRepository
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.max

/**
 * 语音助手 TTS。
 *
 * - 文本播报优先使用系统 [TextToSpeech]；
 * - 车机没有本地 TTS（或系统 TTS 启动失败）时，调用服务端
 *   Qwen3-TTS-Flash 合成，拿音频 URL 用 MediaPlayer 播放；
 * - 唤醒应答“我在”继续直接播放 res/raw/xiao_ban_echo.mp3。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pendingId: String? = null
    private var pendingDone: ((Boolean) -> Unit)? = null
    private var pendingText: String? = null
    private var pendingTextLength = 0
    private var pendingStarted = false
    private var timeoutRunnable: Runnable? = null
    private var startTimeoutRunnable: Runnable? = null

    /** Qwen TTS 在线播放。 */
    private var qwenJob: Job? = null
    private var qwenPlayer: MediaPlayer? = null
    private var qwenGeneration = 0
    private var qwenTimeoutRunnable: Runnable? = null

    fun init() {
        // 唤醒应答音频由共用 helper 直接播放 raw 资源。
        MyMediaTTSHelper.init(appContext)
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
            AppLog.logW("VoiceAssistantTts 初始化失败 status=$status，将改用 Qwen3-TTS-Flash")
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
                fallbackToQwen(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                fallbackToQwen(utteranceId, errorCode)
            }
        })
        ready = language != TextToSpeech.LANG_MISSING_DATA &&
                language != TextToSpeech.LANG_NOT_SUPPORTED
        AppLog.logI("VoiceAssistantTts 初始化完成 ready=$ready language=$language")
        if (!ready) {
            AppLog.logW("VoiceAssistantTts 没有可用的本地中文语音引擎，将改用 Qwen3-TTS-Flash")
        }
    }

    /** 播报一段文本；实际播放完成回调 true，失败回调 false。 */
    fun speak(text: String, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            val engine = tts
            if (!ready || engine == null) {
                AppLog.logW("本地 TTS 未就绪，改用 Qwen3-TTS-Flash")
                speakQwen(text, onDone)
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
                AppLog.logW("系统 TTS 播报失败 result=$result，改用 Qwen3-TTS-Flash")
                clearPending()
                speakQwen(text, onDone)
            }
        }
    }

    /**
     * 唤醒应答“我在”：直接播放 res/raw/xiao_ban_echo.mp3。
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
        stopQwen()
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
        stopQwen()
        scope.cancel()
    }

    // ---------------------------------------------------------------- Qwen3-TTS-Flash

    /** 系统 TTS 不可用 / 启动失败 / 播报出错时，改走 Qwen 在线合成。 */
    private fun speakQwen(text: String, onDone: (Boolean) -> Unit) {
        val token = synchronized(this) {
            qwenGeneration++
            qwenGeneration
        }
        cancelQwenJob()
        qwenJob = scope.launch {
            val result = TtsRepository.fetch(appContext, text)
            if (!isQwenCurrent(token)) return@launch
            val url = result.getOrNull()?.url
            if (url.isNullOrBlank()) {
                AppLog.logW("Qwen TTS 合成失败：${result.exceptionOrNull()?.message}")
                onDone(false)
                return@launch
            }
            playQwenUrl(url, token, onDone)
        }
    }

    private fun playQwenUrl(url: String, token: Int, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            if (!isQwenCurrent(token)) return@post
            releaseQwenPlayer()
            val player = MediaPlayer()
            qwenPlayer = player
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setOnPreparedListener { mp ->
                if (!isQwenCurrent(token)) {
                    releaseQwenPlayer()
                    return@setOnPreparedListener
                }
                runCatching { mp.start() }
                val duration = runCatching { mp.duration }.getOrDefault(0)
                scheduleQwenTimeout(token, onDone, max(15_000L, duration + 10_000L))
            }
            player.setOnCompletionListener {
                finishQwen(token, onDone, true)
            }
            player.setOnErrorListener { _, what, extra ->
                AppLog.logW("Qwen TTS 播放失败 what=$what extra=$extra")
                finishQwen(token, onDone, false)
                true
            }
            runCatching {
                player.setDataSource(url)
                player.prepareAsync()
            }.onFailure {
                AppLog.logW("Qwen TTS 播放异常：${it.message}")
                finishQwen(token, onDone, false)
            }
        }
    }

    private fun finishQwen(token: Int, onDone: (Boolean) -> Unit, spoken: Boolean) {
        mainHandler.post {
            if (!isQwenCurrent(token)) return@post
            synchronized(this) {
                qwenGeneration++
            }
            cancelQwenTimeout()
            releaseQwenPlayer()
            onDone(spoken)
        }
    }

    private fun scheduleQwenTimeout(
        token: Int,
        onDone: (Boolean) -> Unit,
        timeoutMs: Long
    ) {
        cancelQwenTimeout()
        val runnable = Runnable {
            if (!isQwenCurrent(token)) return@Runnable
            AppLog.logW("Qwen TTS 播放超时")
            finishQwen(token, onDone, false)
        }
        qwenTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelQwenTimeout() {
        qwenTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        qwenTimeoutRunnable = null
    }

    private fun releaseQwenPlayer() {
        qwenPlayer?.let { player ->
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        qwenPlayer = null
    }

    private fun cancelQwenJob() {
        qwenJob?.cancel()
        qwenJob = null
    }

    private fun stopQwen() {
        synchronized(this) {
            qwenGeneration++
        }
        cancelQwenJob()
        mainHandler.post {
            cancelQwenTimeout()
            releaseQwenPlayer()
        }
    }

    private fun isQwenCurrent(token: Int): Boolean =
        synchronized(this) { token == qwenGeneration }

    // ---------------------------------------------------------------- 系统 TTS 兜底

    /** 系统 TTS 启动超时：第三方引擎可能一直不出声也不回调，此时改走 Qwen。 */
    private fun scheduleStartTimeout(utteranceId: String) {
        cancelStartTimeout()
        val runnable = Runnable {
            if (pendingId != utteranceId || pendingStarted) return@Runnable
            AppLog.logW("系统 TTS 启动超时，改用 Qwen3-TTS-Flash")
            fallbackToQwen(utteranceId)
        }
        startTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, SYSTEM_TTS_START_TIMEOUT_MS)
    }

    /** 已开始播报后的完成兜底；超时只收起，不再重复播放。 */
    private fun scheduleCompletionTimeout(utteranceId: String) {
        cancelTimeout()
        val extra = pendingTextLength * 220L
        val runnable = Runnable { finish(utteranceId, true) }
        timeoutRunnable = runnable
        mainHandler.postDelayed(runnable, max(3_000L, 1_500L + extra))
    }

    private fun fallbackToQwen(utteranceId: String?, errorCode: Int = -1) {
        mainHandler.post {
            val id = pendingId ?: return@post
            if (utteranceId != null && utteranceId != id) return@post
            val text = pendingText
            val done = pendingDone
            AppLog.logW("系统 TTS 出错 code=$errorCode，改用 Qwen3-TTS-Flash")
            clearPending()
            runCatching { tts?.stop() }
            if (text != null && done != null) {
                speakQwen(text, done)
            } else {
                done?.invoke(false)
            }
        }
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

    private companion object {
        const val SYSTEM_TTS_START_TIMEOUT_MS = 4_000L
    }
}
