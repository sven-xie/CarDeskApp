package com.sven.cardesk.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.tts.SherpaOfflineTts
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.orderassistant.MyMediaTTSHelper
import com.sven.cardesk.voice.tts.SystemTtsSupport
import com.sven.cardesk.voice.tts.TtsPackageRepository

/**
 * 语音助手 TTS。
 *
 * 音量一致性优先：
 * - 动态文本（AI 回复、快捷指令回复）与唤醒应答“我在”走同一条 MediaPlayer 播放链路
 *   （[MyMediaTTSHelper]）：临时提升媒体音量 + LoudnessEnhancer 增益，音量保持一致；
 * - 设备没有系统 TTS 时回退到内置 sherpa-onnx 离线 TTS，离线播放同样提升媒体音量并
 *   挂载 +10dB LoudnessEnhancer；
 * - 回调参数 spoken：true=实际播放完成，false=未就绪/启动失败，由上层决定文字停留时长。
 */
class VoiceAssistantTts(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 延迟预热离线 TTS 的定时任务，服务销毁时取消。 */
    private var preloadRunnable: Runnable? = null

    fun init() {
        preloadRunnable?.let { mainHandler.removeCallbacks(it) }
        preloadRunnable = null
        // 与接单助手共用系统 TTS 合成 + MediaPlayer 播放链路。
        MyMediaTTSHelper.init(appContext)
        // 设备自带系统 TTS 时直接使用系统 TTS：不加载离线模型，也不触发语音包下载。
        if (SystemTtsSupport.isAvailable(appContext)) {
            AppLog.logI("VoiceAssistantTts 检测到系统 TTS 服务，使用系统 TTS")
            // 释放可能残留的离线模型，避免继续占用内存。
            SherpaOfflineTts.init(appContext, null)
            return
        }
        // 离线语音包不再打进 APK：只有下载完成后才预热内置 Matcha 模型。
        val modelDir = TtsPackageRepository.installedDir(appContext)
        if (modelDir == null) {
            AppLog.logI("VoiceAssistantTts 离线语音包未安装")
            // 语音包被删除 / 未下载时释放可能残留的旧模型，避免继续占用内存。
            SherpaOfflineTts.init(appContext, null)
            return
        }
        // 只有设备没有可用系统 TTS 时才预热内置模型：加载会占用大量 CPU / 内存，
        // 有系统 TTS 的车机完全用不到。
        if (MyMediaTTSHelper.isTtsReady()) return
        val runnable = Runnable {
            preloadRunnable = null
            if (MyMediaTTSHelper.isTtsReady()) return@Runnable
            val dir = TtsPackageRepository.installedDir(appContext) ?: return@Runnable
            AppLog.logI("VoiceAssistantTts 系统 TTS 不可用，预加载内置离线 TTS")
            SherpaOfflineTts.init(appContext, dir)
        }
        preloadRunnable = runnable
        mainHandler.postDelayed(runnable, OFFLINE_TTS_PRELOAD_DELAY_MS)
    }

    /** 播报一段文本；实际播放完成回调 true，未就绪/启动失败回调 false。 */
    fun speak(text: String, onDone: (Boolean) -> Unit) {
        mainHandler.post {
            val content = text.trim()
            if (content.isEmpty()) {
                onDone(false)
                return@post
            }
            MyMediaTTSHelper.init(appContext)
            if (!MyMediaTTSHelper.isTtsReady()) {
                // 系统 TTS 存在时只用系统 TTS，不再回退 / 加载离线语音包。
                if (SystemTtsSupport.isAvailable(appContext)) {
                    AppLog.logW("系统 TTS 尚未就绪，跳过离线语音包，回答仅文字展示")
                    onDone(false)
                    return@post
                }
                val modelDir = TtsPackageRepository.installedDir(appContext)
                if (modelDir == null) {
                    AppLog.logW("系统 TTS 未就绪且离线语音包未安装，无法播报")
                    onDone(false)
                    return@post
                }
                AppLog.logW("系统 TTS 未就绪，改用 sherpa 离线 TTS")
                SherpaOfflineTts.init(appContext, modelDir)
                speakOffline(content, onDone)
                return@post
            }
            // 先清掉上一段助手播报，保证新回答立刻开始；与“我在”相同的播放 / 增益链路。
            MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
            MyMediaTTSHelper.play(
                type = MyMediaTTSHelper.TYPE_ASSISTANT,
                text = content,
                onDone = { spoken -> mainHandler.post { onDone(spoken) } }
            )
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
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT)
        MyMediaTTSHelper.stop(MyMediaTTSHelper.TYPE_ASSISTANT_WAKE)
        SherpaOfflineTts.stop()
    }

    fun shutdown() {
        preloadRunnable?.let { mainHandler.removeCallbacks(it) }
        preloadRunnable = null
        stop()
        SherpaOfflineTts.release()
    }

    /** 系统 TTS 不可用 / 启动失败时，使用内置 sherpa-onnx 离线 TTS。 */
    private fun speakOffline(text: String, onDone: (Boolean) -> Unit) {
        SherpaOfflineTts.speak(appContext, text) { spoken ->
            mainHandler.post { onDone(spoken) }
        }
    }

    private companion object {
        /** 等系统 TTS 初始化完成后再决定是否加载离线模型。 */
        const val OFFLINE_TTS_PRELOAD_DELAY_MS = 2_000L
    }
}
