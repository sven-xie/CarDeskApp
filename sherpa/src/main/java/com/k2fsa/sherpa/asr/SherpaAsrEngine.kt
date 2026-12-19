package com.k2fsa.sherpa.asr

import android.content.Context
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.audio.VoiceMicSession
import com.k2fsa.sherpa.ncnn.RecognizerConfig
import com.k2fsa.sherpa.ncnn.SherpaNcnn
import com.k2fsa.sherpa.ncnn.getDecoderConfig
import com.k2fsa.sherpa.ncnn.getFeatureExtractorConfig
import com.k2fsa.sherpa.ncnn.getModelConfig

/**
 * 本地 sherpa-ncnn 流式语音识别（华为在线识别失败时的兜底）。
 *
 * 不负责唤醒，只负责一次指令识别：
 * - 持续喂音频，实时返回 partial 文本；
 * - 通过模型 endpoint 判断一句话结束，返回最终文本；
 * - 模型/常驻线程进程级单例，避免 ncnn 重复加载。
 */
object SherpaAsrEngine : VoiceAsrEngine {

    private const val TAG = "SherpaAsrEngine"
    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    private const val BUFFER_SAMPLES = 1_600
    private const val MODEL_TYPE = 5
    private const val ACTIVE_PATHS = 4
    private const val MAX_SESSION_MS = 20_000L
    private const val MODEL_DIR = "sherpa-ncnn-streaming-zipformer-zh-14M-2023-02-23"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Object()

    private var appContext: Context? = null
    @Volatile
    private var model: SherpaNcnn? = null
    @Volatile
    private var prewarming = false
    private var worker: Thread? = null
    private var listener: VoiceAsrListener? = null
    private var config: VoiceAsrConfig? = null

    private val micLock = Any()

    @Volatile
    private var micSession: VoiceMicSession? = null

    @Volatile
    private var running = false

    private var sessionId = 0

    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * 后台预热本地识别模型。华为在线识别失败时通常已经过去几十毫秒，
     * 若此时才开始加载模型会再延迟数百毫秒甚至更久，导致用户开头语音被截断。
     */
    fun prewarm(context: Context, config: VoiceAsrConfig) {
        appContext = context.applicationContext
        if (model != null || prewarming) return
        prewarming = true
        Thread({
            try {
                val ctx = appContext
                if (ctx != null && model == null) {
                    ensureModel(ctx, config)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "本地 ASR 模型预热失败：${t.message}")
            } finally {
                prewarming = false
            }
        }, "SherpaAsrPrewarm").apply {
            isDaemon = true
            start()
        }
    }

    override fun start(config: VoiceAsrConfig, listener: VoiceAsrListener) {
        if (appContext == null) {
            listener.onError(VoiceAsrErrors.ERROR_INIT, "本地语音识别未初始化")
            return
        }
        this.config = config
        this.listener = listener
        synchronized(stateLock) {
            if (running) return
            running = true
            sessionId++
            val currentWorker = worker
            if (currentWorker == null || !currentWorker.isAlive) {
                worker = Thread({ workerLoop() }, "SherpaAsr").apply {
                    isDaemon = true
                    start()
                }
                Log.i(TAG, "启动本地 ASR 线程")
            } else {
                stateLock.notifyAll()
                Log.i(TAG, "恢复本地 ASR 监听")
            }
        }
    }

    override fun stop() {
        synchronized(stateLock) {
            if (!running && micSession == null) return
            running = false
            sessionId++
            stateLock.notifyAll()
        }
        releaseMicSession()
        Log.i(TAG, "停止本地 ASR")
    }

    override fun release() {
        stop()
        listener = null
        config = null
    }

    override fun isActive(): Boolean = running

    // ---------------------------------------------------------------- 常驻线程

    private fun workerLoop() {
        try {
            while (true) {
                val id: Int
                synchronized(stateLock) {
                    while (!running) {
                        stateLock.wait()
                    }
                    id = sessionId
                }
                try {
                    runSession(id)
                } catch (t: Throwable) {
                    Log.e(TAG, "运行异常", t)
                    notifyError(id, "本地语音识别异常：${t.message ?: t.javaClass.simpleName}")
                } finally {
                    releaseMicSession()
                    synchronized(stateLock) {
                        if (id == sessionId) running = false
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            Log.i(TAG, "ASR 线程被中断")
        }
    }

    private fun runSession(id: Int) {
        val context = appContext ?: return
        val sessionConfig = config ?: return
        val engine = ensureModel(context, sessionConfig)
        if (engine == null) {
            notifyError(id, "本地语音模型初始化失败")
            return
        }
        if (!isCurrent(id)) return

        val mic = VoiceMicSession.create(context, SAMPLE_RATE, BUFFER_SAMPLES)
        if (mic == null) {
            notifyError(id, "麦克风初始化失败")
            return
        }
        synchronized(micLock) { micSession = mic }
        if (!isCurrent(id)) {
            releaseMicSession()
            return
        }
        // 先启动录音让硬件缓冲开始攒音频，再重置解码器，避免开头字节丢失。
        mic.start()
        engine.reset(true)
        if (!isCurrent(id)) {
            releaseMicSession()
            return
        }
        postToMain { listener?.onListening() }
        Log.i(TAG, "麦克风已开始录音 source=${mic.source} mediaActive=${mic.mediaActive}")

        val buffer = ShortArray(BUFFER_SAMPLES)
        val levelNormalizer = AsrLevelNormalizer()
        val sessionMaxMs = maxOf(MAX_SESSION_MS, sessionConfig.startMuteMs + 20_000L)
        val startedAt = System.currentTimeMillis()
        var lastText = ""
        var speechSeen = false
        var finished = false

        while (isCurrent(id) && !finished) {
            val read = mic.record.read(buffer, 0, buffer.size)
            if (read <= 0) {
                if (read == AudioRecord.ERROR_DEAD_OBJECT ||
                    read == AudioRecord.ERROR_INVALID_OPERATION ||
                    read == AudioRecord.ERROR_BAD_VALUE
                ) {
                    notifyError(id, "麦克风读取失败（$read）")
                    return
                }
                continue
            }
            val samples = FloatArray(read) { buffer[it] / 32768.0f }
            // 车机远场输入电平偏低，先做轻量软件 AGC 再送入流式模型，
            // 避免小声 / 距离较远时模型只能输出空白或错误音节。
            val rms = computeRms(samples, read)
            levelNormalizer.apply(samples, read, rms)
            engine.acceptSamples(samples)
            while (engine.isReady()) {
                engine.decode()
            }
            val text = engine.text.trim()
            if (text.isNotEmpty()) {
                if (!speechSeen) {
                    speechSeen = true
                    postToMain { listener?.onSpeechStart() }
                }
                if (text != lastText) {
                    lastText = text
                    postToMain { listener?.onPartial(text) }
                }
            }
            if (engine.isEndpoint()) {
                if (speechSeen || text.isNotEmpty()) {
                    deliverResult(id, text)
                    finished = true
                    break
                }
                // 尚未检测到人声时的 endpoint 只是首段静音触发，不能直接结束：
                // 否则每次 fallback 后约 1.2s 就返回空结果，用户还没来得及开口。
                // 重置解码器后继续等待，直到 startMuteMs 超时。
                engine.reset(true)
                lastText = ""
                continue
            }
            val elapsed = System.currentTimeMillis() - startedAt
            if (!speechSeen && elapsed > sessionConfig.startMuteMs) {
                Log.i(TAG, "等待用户说话超时")
                deliverResult(id, "")
                finished = true
                break
            }
            if (elapsed > sessionMaxMs) {
                Log.i(TAG, "本地识别会话超时")
                deliverResult(id, text)
                finished = true
                break
            }
        }
    }

    private fun computeRms(samples: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        var total = 0.0
        for (index in 0 until count) {
            val value = samples[index]
            total += value * value
        }
        return kotlin.math.sqrt(total / count).toFloat()
    }

    /** 本地 ASR 输入的轻量软件自动增益，避免远场小声输入识别为空。 */
    private class AsrLevelNormalizer(
        private val targetRms: Float = 0.12f,
        private val maxGain: Float = 10f
    ) {
        private var gain = 1f

        fun apply(samples: FloatArray, count: Int, rms: Float) {
            if (count <= 0) return
            val target = if (rms <= NOISE_FLOOR) {
                1f
            } else {
                (targetRms / rms).coerceIn(1f, maxGain)
            }
            gain += (target - gain) * if (target > gain) ATTACK_RATE else RELEASE_RATE
            if (gain <= 1.01f) return
            for (index in 0 until count) {
                val value = samples[index] * gain
                samples[index] = when {
                    value > 1f -> 1f
                    value < -1f -> -1f
                    else -> value
                }
            }
        }

        private companion object {
            const val NOISE_FLOOR = 0.0012f
            const val ATTACK_RATE = 0.5f
            const val RELEASE_RATE = 0.1f
        }
    }

    private fun isCurrent(id: Int): Boolean = running && id == sessionId

    private fun postToMain(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun deliverResult(id: Int, text: String) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        val result = text.trim()
        Log.i(TAG, "识别完成 text=$result")
        mainHandler.post { target?.onResult(result) }
    }

    private fun notifyError(id: Int, message: String) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        mainHandler.post { target?.onError(VoiceAsrErrors.ERROR_START, message) }
    }

    // ---------------------------------------------------------------- 模型

    @Synchronized
    private fun ensureModel(context: Context, config: VoiceAsrConfig): SherpaNcnn? {
        model?.let { return it }
        val engine = runCatching { createModel(context, config) }
            .onFailure { Log.e(TAG, "模型创建失败", it) }
            .getOrNull()
        if (engine != null) {
            model = engine
            Log.i(TAG, "本地 ASR 模型加载完成")
        }
        return engine
    }

    private fun createModel(context: Context, config: VoiceAsrConfig): SherpaNcnn {
        val featConfig = getFeatureExtractorConfig(
            sampleRate = SAMPLE_RATE.toFloat(),
            featureDim = FEATURE_DIM
        )
        val modelConfig = requireNotNull(getModelConfig(type = MODEL_TYPE, useGPU = false)) {
            "sherpa-ncnn 模型配置为空"
        }
        modelConfig.numThreads = 4
        val decoderConfig = getDecoderConfig(
            method = "modified_beam_search",
            numActivePaths = ACTIVE_PATHS
        )
        val recognizerConfig = RecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            decoderConfig = decoderConfig,
            enableEndpoint = true,
            rule1MinTrailingSilence = 1.2f,
            rule2MinTrailingSilence = (config.endMuteMs / 1000f).coerceAtLeast(0.5f),
            rule3MinUtteranceLength = 20.0f,
            hotwordsFile = "hotwords.txt",
            hotwordsScore = 3.0f
        )
        return SherpaNcnn(
            assetManager = context.assets,
            config = recognizerConfig
        )
    }

    // ---------------------------------------------------------------- 麦克风

    private fun releaseMicSession() {
        val old = synchronized(micLock) {
            micSession.also { micSession = null }
        }
        old?.release()
    }
}
