package com.k2fsa.sherpa.kws

import android.content.Context
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.audio.VoiceMicSession
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.speaker.SpeakerVerifier

/**
 * sherpa-onnx 专用关键词唤醒（KWS）引擎。
 *
 * 统一收敛在 sherpa module 内：
 * - KWS 的 AAR、ONNX Runtime、模型与关键词资源都在本 module；
 * - App 只传入 Context / 灵敏度 / 回调，不感知 sherpa-onnx API。
 *
 * 模型为 3.3M 参数的中文 KWS 模型，持续监听 CPU 远低于完整流式 ASR。
 */
object SherpaKwsEngine {

    interface Listener {
        fun onWakeWord()
        fun onError(message: String)
    }

    private const val TAG = "SherpaKwsEngine"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Object()

    private var appContext: Context? = null
    private val spotters = mutableMapOf<Float, KeywordSpotter>()
    private var stream: OnlineStream? = null
    private var worker: Thread? = null
    private var listener: Listener? = null

    private val micLock = Any()

    @Volatile
    private var micSession: VoiceMicSession? = null

    @Volatile
    private var running = false

    private var sensitivity = DEFAULT_SENSITIVITY
    private var wakeWord = KwsKeywordBuilder.DEFAULT_WAKE_WORD
    private var forceAec = false
    private var verifySpeaker = false
    private var sessionId = 0

    /**
     * @param wakeWord 自定义唤醒词；必须是中文且能生成 KWS 拼音 token
     * @param sensitivity 1（稳健）～ 5（灵敏）
     * @param preferAec 是否优先使用回声消除通道（TTS / 媒体播放期间打断唤醒时使用）
     * @param verifySpeaker 是否用已录入声纹校验唤醒人声
     */
    fun start(
        context: Context,
        listener: Listener,
        wakeWord: String = KwsKeywordBuilder.DEFAULT_WAKE_WORD,
        sensitivity: Int = DEFAULT_SENSITIVITY,
        preferAec: Boolean = false,
        verifySpeaker: Boolean = false
    ) {
        appContext = context.applicationContext
        this.listener = listener
        synchronized(stateLock) {
            if (running) return
            this.wakeWord = wakeWord.trim().ifBlank { KwsKeywordBuilder.DEFAULT_WAKE_WORD }
            this.sensitivity = sensitivity.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
            this.forceAec = preferAec
            this.verifySpeaker = verifySpeaker
            running = true
            sessionId++
            val currentWorker = worker
            if (currentWorker == null || !currentWorker.isAlive) {
                worker = Thread({ workerLoop() }, "SherpaKwsWake").apply {
                    isDaemon = true
                    start()
                }
                Log.i(TAG, "启动 KWS 唤醒线程")
            } else {
                stateLock.notifyAll()
                Log.i(TAG, "恢复 KWS 唤醒监听")
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            if (!running && micSession == null) return
            running = false
            sessionId++
            stateLock.notifyAll()
        }
        releaseMicSession()
        Log.i(TAG, "停止 KWS 唤醒监听")
    }

    fun isRunning(): Boolean = running

    fun release() {
        stop()
        listener = null
    }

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
                var restart = false
                try {
                    restart = runSession(id)
                } catch (t: Throwable) {
                    Log.e(TAG, "运行异常", t)
                    notifyError(id, "本地唤醒引擎异常：${t.message ?: t.javaClass.simpleName}")
                } finally {
                    releaseStream()
                    releaseMicSession()
                    synchronized(stateLock) {
                        // 媒体播放状态变化时保留 running，直接重建采集会话。
                        if (id == sessionId && !restart) running = false
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            Log.i(TAG, "KWS 线程被中断")
        }
    }

    /**
     * @return true 表示媒体播放状态发生变化，需要在保留 running 的情况下重建采集会话。
     */
    private fun runSession(id: Int): Boolean {
        val context = appContext ?: return false
        val localPlayback = VoiceMicSession.isMediaActive(context)
        // 本机有声音时启用 AEC，尽量把自己扬声器 / TTS 的声音从输入里消掉；
        // 打断唤醒（preferAec）则强制使用 AEC 通道。
        val useAec = localPlayback || forceAec
        // 打断唤醒使用常规阈值（AEC 已消掉自身播报）；普通媒体播放时使用更保守的阈值，
        // 避免视频 / 音乐里的说话声把自己唤醒。
        val threshold = if (forceAec) {
            thresholdFor(sensitivity, mediaActive = false)
        } else {
            thresholdFor(sensitivity, mediaActive = localPlayback)
        }
        val engine = ensureSpotter(threshold)
        if (engine == null) {
            notifyError(id, "本地唤醒模型初始化失败")
            return false
        }
        if (!isCurrent(id)) return false

        val mic = VoiceMicSession.create(
            context = context,
            sampleRate = SAMPLE_RATE,
            bufferSamples = BUFFER_SAMPLES,
            mediaActive = useAec
        )
        if (mic == null) {
            notifyError(id, "麦克风初始化失败")
            return false
        }
        synchronized(micLock) { micSession = mic }
        if (!isCurrent(id)) {
            releaseMicSession()
            return false
        }

        // 只把当前唤醒词传给 createStream()。
        // 注意：sherpa-onnx 的 createStream(keywords) 会把自定义关键词
        // 追加到 keywordsFile 里的预置关键词之后，因此 spotter 使用
        // keywords_internal.txt 的 <unk> 占位词，否则旧的默认唤醒词会一直生效。
        val sessionWakeWord = wakeWord
        val sessionKeywords = if (sessionWakeWord == KwsKeywordBuilder.DEFAULT_WAKE_WORD) {
            KwsKeywordBuilder.DEFAULT_KEYWORDS
        } else {
            KwsKeywordBuilder.build(context, sessionWakeWord)
        }
        if (sessionKeywords == null) {
            Log.w(TAG, "唤醒词无法生成关键词：$sessionWakeWord")
            notifyError(id, "当前唤醒词不受支持")
            return false
        }
        Log.i(TAG, "当前唤醒关键词=${sessionKeywords.trim()}")
        val keywordStream = runCatching { engine.createStream(sessionKeywords) }
            .onFailure { Log.e(TAG, "创建识别流失败", it) }
            .getOrNull()
        if (keywordStream == null) {
            notifyError(id, "唤醒识别流初始化失败")
            return false
        }
        stream = keywordStream
        mic.start()
        Log.i(
            TAG,
            "麦克风已开始录音 wakeWord=$sessionWakeWord threshold=$threshold " +
                    "aec=${mic.hasAec()} forceAec=$forceAec localPlayback=$localPlayback"
        )

        val buffer = ShortArray(BUFFER_SAMPLES)
        // AEC 会把人声一起压低，媒体播放时仍做软件增益，但目标更低、上限更小，
        // 避免把残留回声放大；普通环境保持更大的增益上限。
        val levelNormalizer = if (useAec) {
            WakeLevelNormalizer(targetRms = 0.07f, maxGain = 3.0f)
        } else {
            WakeLevelNormalizer()
        }
        // 保存最近几秒原始麦克风音频，唤醒命中后用于声纹校验
        // （放在软件增益之前，避免增益/削波影响声纹特征）。
        val wakeBuffer = ArrayDeque<FloatArray>()
        var wakeSampleCount = 0
        var mediaInactiveSince = 0L
        var lastResetAt = System.currentTimeMillis()
        var lastMediaCheckAt = System.currentTimeMillis()
        while (isCurrent(id)) {
            val read = mic.record.read(buffer, 0, buffer.size)
            if (read <= 0) {
                if (read == AudioRecord.ERROR_DEAD_OBJECT ||
                    read == AudioRecord.ERROR_INVALID_OPERATION ||
                    read == AudioRecord.ERROR_BAD_VALUE
                ) {
                    notifyError(id, "麦克风读取失败（$read）")
                    break
                }
                continue
            }
            val samples = FloatArray(read) { buffer[it] / 32768.0f }
            // 声纹校验缓冲区：保存未经软件增益的原始 AEC 输出。
            wakeBuffer.addLast(samples.copyOf())
            wakeSampleCount += samples.size
            while (wakeSampleCount > MAX_WAKE_BUFFER_SAMPLES && wakeBuffer.isNotEmpty()) {
                wakeSampleCount -= wakeBuffer.removeFirst().size
            }
            // 小音量 / 远场时做软件自动增益：媒体播放 + AEC 模式下也保留，
            // 只是上限更低，兼顾“媒体中也能唤醒”和“不放大残留回声”。
            levelNormalizer.apply(samples)
            keywordStream.acceptWaveform(samples, SAMPLE_RATE)
            while (engine.isReady(keywordStream)) {
                engine.decode(keywordStream)
            }
            val result = engine.getResult(keywordStream)
            if (result.keyword.isNotBlank()) {
                // 声纹校验：只接受已录入用户的声音，电视 / 手机 / 其他人声直接丢弃。
                val speakerOk = if (verifySpeaker) {
                    val verifySamples = collectRecentSamples(
                        wakeBuffer,
                        WAKE_VERIFY_SAMPLES
                    )
                    SpeakerVerifier.verify(context, verifySamples, SAMPLE_RATE)
                } else {
                    true
                }
                if (!speakerOk) {
                    Log.w(TAG, "唤醒声纹不匹配，忽略本次唤醒 keyword=${result.keyword}")
                    engine.reset(keywordStream)
                    wakeBuffer.clear()
                    wakeSampleCount = 0
                    continue
                }
                Log.i(
                    TAG,
                    "命中唤醒词 keyword=${result.keyword} aec=${mic.hasAec()} " +
                            "speakerVerified=$verifySpeaker"
                )
                notifyWake(id)
                break
            }
            val now = System.currentTimeMillis()
            // 视频 / 音乐开始或停止后切换录音音源与唤醒阈值：
            // 播放时走 AEC 通道并降低阈值，停止后恢复常规远场灵敏度。
            // 打断唤醒强制 AEC 时不做这项重启，避免 TTS 开始 / 结束触发多余重建。
            if (!forceAec && now - lastMediaCheckAt >= MEDIA_CHECK_INTERVAL_MS) {
                lastMediaCheckAt = now
                val active = VoiceMicSession.isMediaActive(context)
                if (active == localPlayback) {
                    mediaInactiveSince = 0L
                } else if (active) {
                    // 媒体刚开始 / 恢复播放：立即切到 AEC 通道。
                    Log.i(TAG, "媒体开始播放，立即切换 AEC 采集")
                    return true
                } else {
                    // 媒体停止：先观察 2 秒，避免视频暂停 / 广告间隙导致 KWS 反复重建。
                    if (mediaInactiveSince == 0L) {
                        mediaInactiveSince = now
                    } else if (now - mediaInactiveSince >= MEDIA_STOP_SETTLE_MS) {
                        Log.i(TAG, "媒体已稳定停止，恢复普通远场采集")
                        return true
                    }
                }
            }
            // 长时间无命中时重置解码状态，避免流状态无限增长。
            if (now - lastResetAt > STREAM_RESET_INTERVAL_MS) {
                engine.reset(keywordStream)
                lastResetAt = now
            }
        }
        return false
    }

    private fun isCurrent(id: Int): Boolean = running && id == sessionId

    /** 从滚动缓冲区中取出最近 [targetSamples] 个采样点。 */
    private fun collectRecentSamples(buffer: ArrayDeque<FloatArray>, targetSamples: Int): FloatArray {
        if (targetSamples <= 0) return FloatArray(0)
        val result = FloatArray(targetSamples)
        var writeIndex = targetSamples
        for (chunk in buffer.reversed()) {
            val copyCount = minOf(chunk.size, writeIndex)
            writeIndex -= copyCount
            System.arraycopy(chunk, chunk.size - copyCount, result, writeIndex, copyCount)
            if (writeIndex == 0) break
        }
        return if (writeIndex == 0) result else result.copyOfRange(writeIndex, targetSamples)
    }

    private fun notifyWake(id: Int) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        mainHandler.post { target?.onWakeWord() }
    }

    private fun notifyError(id: Int, message: String) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        mainHandler.post { target?.onError(message) }
    }

    // ---------------------------------------------------------------- 模型

    private fun ensureSpotter(threshold: Float): KeywordSpotter? {
        val context = appContext ?: return null
        spotters[threshold]?.let { return it }
        // 常规音源与媒体音源各自保留一个 spotter，媒体开始 / 停止播放时
        // 直接切换，避免每次都重新加载 ONNX 模型造成数秒唤醒空窗。
        if (spotters.size >= MAX_CACHED_SPOTTERS) {
            val stale = spotters.entries.toList()
            spotters.clear()
            stale.forEach { (_, spotter) ->
                runCatching { spotter.release() }
            }
        }
        val created = runCatching { createSpotter(context, threshold) }
            .onFailure { Log.e(TAG, "模型创建失败", it) }
            .getOrNull()
        if (created != null) {
            spotters[threshold] = created
            Log.i(TAG, "本地 KWS 模型加载完成 threshold=$threshold")
        }
        return created
    }

    private fun createSpotter(context: Context, threshold: Float): KeywordSpotter {
        val featConfig = FeatureConfig(
            sampleRate = SAMPLE_RATE,
            featureDim = FEATURE_DIM
        )
        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = ENCODER_ASSET,
                decoder = DECODER_ASSET,
                joiner = JOINER_ASSET
            ),
            tokens = TOKENS_ASSET,
            numThreads = 1,
            debug = false,
            provider = "cpu",
            modelType = "",
            modelingUnit = "",
            bpeVocab = ""
        )
        val config = KeywordSpotterConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            maxActivePaths = 4,
            // 当前唤醒词统一通过 createStream(keywords) 传入。
            // 预置文件只放一个不可发音的 <unk> 占位词，避免默认唤醒词和自定义
            // 唤醒词同时生效；不能用 0 字节文件，sherpa-onnx 读取空资产会崩溃。
            keywordsFile = INTERNAL_KEYWORDS_ASSET,
            // 关键词加权：1.0 为默认值。车机麦克风距离远、媒体播放时 AEC 会削弱人声，
            // 提高到 2.5 让模型更偏向唤醒词，配合媒体场景低阈值提升唤醒率。
            keywordsScore = 2.5f,
            keywordsThreshold = threshold,
            numTrailingBlanks = 1
        )
        return KeywordSpotter(context.assets, config)
    }

    // ---------------------------------------------------------------- 麦克风

    private fun releaseMicSession() {
        val old = synchronized(micLock) {
            micSession.also { micSession = null }
        }
        old?.release()
    }

    private fun releaseStream() {
        val old = stream
        stream = null
        runCatching { old?.release() }
    }

    /**
     * 灵敏度 1（稳健）～ 5（灵敏）：threshold 越低越容易触发。
     *
     * 常规环境：1=0.30 / 2=0.22 / 3=0.16 / 4=0.10 / 5=0.06。
     *
     * 视频 / 音乐播放时 AEC 会削弱人声，媒体场景需要比常规略低一点补偿：
     * 1=0.28 / 2=0.20 / 3=0.14 / 4=0.09 / 5=0.05。
     * 媒体噪声由 AEC 处理，不再把阈值调高（否则媒体播放时很难唤醒）。
     */
    private fun thresholdFor(level: Int, mediaActive: Boolean): Float {
        val safeLevel = level.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        return if (!mediaActive) {
            when (safeLevel) {
                1 -> 0.30f
                2 -> 0.22f
                3 -> 0.16f
                4 -> 0.10f
                else -> 0.06f
            }
        } else {
            when (safeLevel) {
                1 -> 0.28f
                2 -> 0.20f
                3 -> 0.14f
                4 -> 0.09f
                else -> 0.05f
            }
        }
    }

    /**
     * KWS 输入的轻量软件自动增益。
     *
     * 系统 AGC 在部分车机上对 VOICE_RECOGNITION / VOICE_COMMUNICATION 不生效，
     * 小音量唤醒词进入模型后特征过弱。这里按 100ms 音频块的 RMS 做平滑增益：
     * - 音量已经达到目标时不放大；
     * - 低于目标且高于噪声门限时按 [maxGain] 放大（普通环境 4 倍，AEC 媒体环境 3 倍）；
     * - 接近静音时不放大，避免把底噪一起抬高导致误唤醒。
     */
    private class WakeLevelNormalizer(
        private val targetRms: Float = 0.08f,
        private val maxGain: Float = 4.0f
    ) {

        private var gain = 1f

        fun apply(samples: FloatArray) {
            if (samples.isEmpty()) return
            var sum = 0.0
            for (sample in samples) {
                sum += sample * sample
            }
            val rms = kotlin.math.sqrt(sum / samples.size).toFloat()
            val target = if (rms <= NOISE_FLOOR) {
                1f
            } else {
                (targetRms / rms).coerceIn(1f, maxGain)
            }
            // 起音快、释放慢，避免句首被吞掉、句尾增益突然变化。
            gain += (target - gain) * if (target > gain) ATTACK_RATE else RELEASE_RATE
            if (gain <= 1.01f) return
            for (index in samples.indices) {
                val value = samples[index] * gain
                samples[index] = when {
                    value > 1f -> 1f
                    value < -1f -> -1f
                    else -> value
                }
            }
        }

        private companion object {
            const val NOISE_FLOOR = 0.0015f
            const val ATTACK_RATE = 0.5f
            const val RELEASE_RATE = 0.1f
        }
    }

    fun isWakeWordSupported(context: Context, wakeWord: String): Boolean =
        KwsKeywordBuilder.isSupported(context, wakeWord)

    fun sanitizeWakeWord(wakeWord: String): String = KwsKeywordBuilder.sanitize(wakeWord)

    const val MIN_SENSITIVITY = 1
    const val MAX_SENSITIVITY = 5
    const val DEFAULT_SENSITIVITY = 3

    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    // 200ms 一块：减少 AudioRecord / KWS 解码循环次数，降低常驻唤醒功耗；
    // 唤醒延迟最多增加约 100ms。
    private const val BUFFER_SAMPLES = 3_200
    private const val MAX_WAKE_BUFFER_SAMPLES = SAMPLE_RATE * 3
    private const val WAKE_VERIFY_SAMPLES = SAMPLE_RATE * 2
    private const val STREAM_RESET_INTERVAL_MS = 30_000L
    private const val MEDIA_CHECK_INTERVAL_MS = 500L
    private const val MEDIA_STOP_SETTLE_MS = 2_000L
    private const val MAX_CACHED_SPOTTERS = 2

    private const val MODEL_DIR = "kws"
    private const val ENCODER_ASSET =
        "$MODEL_DIR/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val DECODER_ASSET =
        "$MODEL_DIR/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
    private const val JOINER_ASSET =
        "$MODEL_DIR/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val TOKENS_ASSET = "$MODEL_DIR/tokens.txt"
    private const val INTERNAL_KEYWORDS_ASSET = "$MODEL_DIR/keywords_internal.txt"
}
