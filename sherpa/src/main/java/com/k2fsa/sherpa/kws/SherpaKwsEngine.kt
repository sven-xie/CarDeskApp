package com.k2fsa.sherpa.kws

import android.content.Context
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.audio.VoiceMicSession
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * sherpa-onnx 专用关键词唤醒（KWS）引擎。
 *
 * 统一收敛在 sherpa module 内：
 * - KWS 的 AAR、ONNX Runtime、模型与关键词资源都在本 module；
 * - App 只传入 Context / 灵敏度 / 回调，不感知 sherpa-onnx API。
 *
 * 模型为 3.3M 参数的中文 KWS 模型，持续监听 CPU 远低于完整流式 ASR。
 *
 * 常驻监听功耗优化：
 * - 噪音门控：持续学习车内噪声基线，只有明显高于基线（约 3.5dB）的人声才进入模型；
 *   发动机 / 路噪等稳定噪音不跑推理，并补喂最近 1s 前导音频，保证唤醒词完整；
 * - 音频块缓冲复用，避免每 200ms 产生新的数组垃圾；
 * - 唤醒线程使用后台优先级，优先调度到小核 / 低频。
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
    private var sessionId = 0

    /**
     * 噪声基线跨会话保留：每次唤醒交互后 KWS 会重启会话，如果每次都从初始值重新学习，
     * 车内噪音需要约 30s 才能重新被跳过。这里保留上次的基线，重启后立即可用。
     */
    @Volatile
    private var noiseFloorRms = INITIAL_NOISE_FLOOR_RMS

    /**
     * @param wakeWord 自定义唤醒词；必须是中文且能生成 KWS 拼音 token
     * @param sensitivity 1（稳健）～ 5（灵敏）
     * @param preferAec 是否优先使用回声消除通道（TTS / 媒体播放期间打断唤醒时使用）
     */
    fun start(
        context: Context,
        listener: Listener,
        wakeWord: String = KwsKeywordBuilder.DEFAULT_WAKE_WORD,
        sensitivity: Int = DEFAULT_SENSITIVITY,
        preferAec: Boolean = false
    ) {
        appContext = context.applicationContext
        this.listener = listener
        synchronized(stateLock) {
            if (running) return
            this.wakeWord = wakeWord.trim().ifBlank { KwsKeywordBuilder.DEFAULT_WAKE_WORD }
            this.sensitivity = sensitivity.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
            this.forceAec = preferAec
            if (!preferAec) {
                // 上一轮 TTS / 媒体外放可能把噪声基线抬高；新一轮常驻唤醒从较低基线
                // 重新学习，避免“唤醒几次后门限越来越高、越来越难唤醒”。
                noiseFloorRms = minOf(noiseFloorRms, RESUME_NOISE_FLOOR_MAX_RMS)
            }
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
        noiseFloorRms = INITIAL_NOISE_FLOOR_RMS
    }

    // ---------------------------------------------------------------- 常驻线程

    private fun workerLoop() {
        // 常驻唤醒线程常年占用 CPU：降到后台优先级，让调度器优先使用小核 / 低频，
        // 避免为了等唤醒词把大核拉满，降低发热与功耗。200ms 音频块 + AudioRecord
        // 缓冲留有余量，短暂调度延迟不会丢音。
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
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
                    if (restart) {
                        // 重建会话前给 AudioFlinger 一点时间回收上一路的音效 / 输入通道，
                        // 否则部分车机会出现 "not enough memory" / 新录音灵敏度异常。
                        runCatching { Thread.sleep(MIC_RESTART_SETTLE_MS) }
                    }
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
        // 复用同一块 Float 缓冲，避免每 200ms 分配一次 ShortArray / FloatArray，
        // 常驻运行时能显著减少 GC 次数（每次 3200 个采样点，约 5 次/秒）。
        val samples = FloatArray(BUFFER_SAMPLES)
        val levelStats = LevelStats()
        // AEC 会把人声一起压低，媒体播放时仍做软件增益，但目标更低、上限更小，
        // 避免把残留回声放大；普通环境保持更大的增益上限。
        // 远场 / 车载环境下唤醒词到达麦克风时往往只有 -50dBFS 左右，而 KWS 模型
        // 的训练分布接近正常说话音量（约 -20dBFS）。这里把软件增益上限抬高，
        // 让“很小声 / 距离较远”的唤醒词也能被模型正常解码；噪声块已经在门控里
        // 被挡掉，放大只作用于判定为人声的音频。
        val levelNormalizer = if (useAec) {
            WakeLevelNormalizer(targetRms = 0.07f, maxGain = 10.0f)
        } else {
            WakeLevelNormalizer(targetRms = 0.08f, maxGain = 12.0f)
        }
        // 噪音门控：车内持续噪音（发动机 / 路噪）只做“基线学习”，不送进模型；
        // 只有明显高于基线的人声才解码，并保留最近 1s 前导音频，避免吞掉唤醒词起音。
        // 媒体播放时继续门控（AEC 已消掉外放回声，音乐本身的动态会自然打开门控）；
        // 只有 TTS 播报中的打断唤醒（forceAec，短会话）保持全量解码，优先保证唤醒率。
        val gateEnabled = !forceAec
        val preRoll = AudioChunkRing(MAX_PREROLL_CHUNKS)
        var speechHoldUntil = 0L
        var gatedChunks = 0L
        var decodedChunks = 0L
        var gateStatsSince = SystemClock.elapsedRealtime()
        var mediaInactiveSince = 0L
        var lastResetAt = SystemClock.elapsedRealtime()
        var lastMediaCheckAt = SystemClock.elapsedRealtime()
        val sessionStartedAt = SystemClock.elapsedRealtime()
        // 长时间待机后（尤其车机息屏数小时），HAL / 音效链可能进入低功耗或停在异常状态，
        // 表现为“第一次怎么喊都唤不醒，唤醒一次之后就恢复正常”。这里做两件事：
        // 1. 连续长时间无有效人声时重建采集会话，等价于“唤醒后重建”的状态；
        // 2. 连续读到数字静音（麦克风被挂起 / 通道失效）时同样重建。
        // 同时把麦克风能量打进日志，方便排查待机后的灵敏度问题。
        var lastSpeechAt = sessionStartedAt
        var statsBlocks = 0
        var statsRmsSum = 0.0
        var statsPeakRms = 0f
        var statsZeroBlocks = 0
        var consecutiveZeroBlocks = 0
        // 录音读取间隔异常（> 600ms）通常意味着线程被调度延迟或系统刚从深度休眠恢复，
        // 超过缓冲区（约 800ms）就会直接丢音，是“待机后第一次唤醒失败”的典型原因。
        var lastReadAt = SystemClock.elapsedRealtime()
        var maxReadGapMs = 0L
        var lastLoudLogAt = 0L

        /** 打印并清零本段统计；短会话（每次唤醒都会重建）在结束时也会打一条。 */
        fun logStats(reason: String) {
            val at = SystemClock.elapsedRealtime()
            val span = (at - gateStatsSince) / 1000
            val avgRms = if (statsBlocks > 0) statsRmsSum / statsBlocks else 0.0
            Log.i(
                TAG, "KWS 麦克风统计($reason)：最近 ${span}s " +
                        "跳过 $gatedChunks 块 / 解码 $decodedChunks 块 " +
                        "floor=${(noiseFloorRms * 10_000).toInt() / 10_000f} " +
                        "rms平均=${"%.5f".format(avgRms)} 峰值=${"%.4f".format(statsPeakRms)} " +
                        "零块=$statsZeroBlocks 会话=${(at - sessionStartedAt) / 1_000}s " +
                        "空闲=${(at - lastSpeechAt) / 1_000}s 最大读间隔=${maxReadGapMs}ms"
            )
            gatedChunks = 0L
            decodedChunks = 0L
            gateStatsSince = at
            statsBlocks = 0
            statsRmsSum = 0.0
            statsPeakRms = 0f
            statsZeroBlocks = 0
            maxReadGapMs = 0L
        }
        while (isCurrent(id)) {
            val readAt = SystemClock.elapsedRealtime()
            val readGap = readAt - lastReadAt
            lastReadAt = readAt
            if (readGap > maxReadGapMs) maxReadGapMs = readGap
            if (readGap >= READ_GAP_WARN_MS) {
                Log.w(TAG, "麦克风读取延迟 ${readGap}ms（>${READ_GAP_WARN_MS}ms，可能丢音）")
            }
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
            for (index in 0 until read) {
                samples[index] = buffer[index] / 32768.0f
            }
            computeLevels(samples, read, levelStats)
            val rms = levelStats.rms
            // 门控使用预加重后的能量：车内发动机 / 路噪集中在低频，预加重能压掉低频
            // 轰鸣，避免低频噪声占满 RMS、把中高频人声的增量淹没掉。
            val gateLevel = levelStats.gateRms
            val now = SystemClock.elapsedRealtime()
            statsBlocks++
            statsRmsSum += rms
            if (rms > statsPeakRms) statsPeakRms = rms
            if (rms <= 0f) {
                statsZeroBlocks++
                consecutiveZeroBlocks++
            } else {
                consecutiveZeroBlocks = 0
            }
            if (now - gateStatsSince >= GATE_LOG_INTERVAL_MS) {
                logStats("${GATE_LOG_INTERVAL_MS / 1000}s")
            }
            // 明显大于环境噪声的块单独打一条，便于对齐“用户喊了但没唤醒”的时刻。
            if (rms >= LOUD_BLOCK_RMS && now - lastLoudLogAt >= LOUD_LOG_INTERVAL_MS) {
                lastLoudLogAt = now
                Log.i(
                    TAG,
                    "KWS 较大音量 rms=${"%.4f".format(rms)} gate=${"%.4f".format(gateLevel)} " +
                            "floor=${"%.4f".format(noiseFloorRms)} 解码=$decodedChunks"
                )
            }
            // 麦克风通道失效（连续数字静音）：直接重建采集会话，避免一直“听不到”。
            if (consecutiveZeroBlocks >= ZERO_BLOCK_RESTART_COUNT &&
                now - sessionStartedAt >= SESSION_REFRESH_BACKOFF_MS
            ) {
                Log.w(
                    TAG,
                    "连续 ${consecutiveZeroBlocks} 块静音，重建麦克风采集会话"
                )
                return true
            }
            // 噪声基线：回落快（约 1s 跟上噪声降低），上升慢（约 30s 学习持续噪音）。
            // 这样车内稳定的发动机 / 路噪会快速被学到并跳过，而 1s 左右的唤醒词
            // 只会让基线轻微上升，不会盖过人声本身。
            var aboveGate = true
            if (gateEnabled) {
                noiseFloorRms = updateNoiseFloor(noiseFloorRms, gateLevel)
                val gateRms = maxOf(MIN_SPEECH_GATE_RMS, noiseFloorRms * SPEECH_RMS_RATIO)
                aboveGate = gateLevel >= gateRms
                if (aboveGate) {
                    // 人声出现后保持一段时间全量解码：覆盖唤醒词尾音和模型判定所需的
                    // 尾随静音，也避免说话中间换气 / 短停顿被门控切断。
                    speechHoldUntil = now + SPEECH_HOLD_MS
                    lastSpeechAt = now
                }
            }
            val feedModel = aboveGate || now < speechHoldUntil
            if (!feedModel) {
                // 噪声块不跑模型，只保留最近 1s 前导（已做软件增益）。
                levelNormalizer.apply(samples, read, rms)
                preRoll.push(samples, read)
                gatedChunks++
                // 采集会话运行太久：周期性重建，避免 HAL / 音效链在长时间待机后处于
                // 低灵敏度状态（现象：待机后第一次很难唤醒，唤醒一次后恢复正常）。
                // 只在“当前块被门控、且最近没有明显人声”时重建，避免掐断正在说的话。
                if (!forceAec &&
                    now - sessionStartedAt >= MIC_SESSION_MAX_AGE_MS &&
                    now - lastSpeechAt >= REFRESH_QUIET_WINDOW_MS
                ) {
                    Log.i(
                        TAG,
                        "采集会话已运行 ${(now - sessionStartedAt) / 60_000}min，" +
                                "重建麦克风采集会话以恢复待机后的灵敏度"
                    )
                    return true
                }
                // 空闲期重置解码状态，避免人声出现后的第一块音频刚解码完就被重置，
                // 把唤醒词起音（前导音频）一起丢掉。
                if (now - lastResetAt > STREAM_RESET_INTERVAL_MS) {
                    engine.reset(keywordStream)
                    lastResetAt = now
                }
                continue
            }
            // 从噪音切到人声：先补喂最近的前导音频，保证唤醒词起音完整。
            preRoll.feedTo(keywordStream, SAMPLE_RATE)
            // 小音量 / 远场时做软件自动增益：媒体播放 + AEC 模式下也保留，
            // 只是上限更低，兼顾“媒体中也能唤醒”和“不放大残留回声”。
            levelNormalizer.apply(samples, read, rms)
            if (read == samples.size) {
                keywordStream.acceptWaveform(samples, SAMPLE_RATE)
            } else {
                keywordStream.acceptWaveform(samples.copyOf(read), SAMPLE_RATE)
            }
            decodedChunks++
            while (engine.isReady(keywordStream)) {
                engine.decode(keywordStream)
            }
            val result = engine.getResult(keywordStream)
            if (result.keyword.isNotBlank()) {
                Log.i(
                    TAG,
                    "命中唤醒词 keyword=${result.keyword} aec=${mic.hasAec()}"
                )
                notifyWake(id)
                break
            }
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
        logStats("会话结束")
        return false
    }

    /** 一块音频的能量统计，复用对象避免每 200ms 产生临时对象。 */
    private class LevelStats {
        /** 全频带 RMS：用于软件自动增益。 */
        @JvmField
        var rms: Float = 0f

        /** 预加重后的 RMS：用于噪音门控，削弱车内低频轰鸣的影响。 */
        @JvmField
        var gateRms: Float = 0f
    }

    /**
     * 一次性计算全频带 RMS 与高通后 RMS，只遍历一遍采样点。
     *
     * 门控使用约 200Hz 的一阶高通能量：车内发动机 / 路噪的低频轰鸣会被压低，
     * 而 300~3400Hz 的人声基本保留，这样噪音能量再大也不会淹没“人声增量”。
     */
    private fun computeLevels(samples: FloatArray, count: Int, out: LevelStats) {
        if (count <= 0) {
            out.rms = 0f
            out.gateRms = 0f
            return
        }
        var total = 0.0
        var highPassEnergy = 0.0
        var lowPass = 0f
        for (index in 0 until count) {
            val value = samples[index]
            total += value * value
            lowPass += (value - lowPass) * GATE_HIGHPASS_ALPHA
            val high = value - lowPass
            highPassEnergy += high * high
        }
        out.rms = kotlin.math.sqrt(total / count).toFloat()
        out.gateRms = kotlin.math.sqrt(highPassEnergy / count).toFloat()
    }

    /**
     * 更新噪声基线：噪声变小快速跟随，噪声变大缓慢学习。
     *
     * 车内持续噪音会被收敛到的基线挡住（不送模型）；而唤醒词只有约 1s，
     * 在上升缓慢的基线上不会把自己“学成噪声”。
     */
    private fun updateNoiseFloor(current: Float, rms: Float): Float {
        val rate = if (rms < current) NOISE_FLOOR_FALL_RATE else NOISE_FLOOR_RISE_RATE
        return (current + (rms - current) * rate)
            .coerceIn(INITIAL_NOISE_FLOOR_RMS, MAX_NOISE_FLOOR_RMS)
    }

    private fun isCurrent(id: Int): Boolean = running && id == sessionId

    /**
     * 定长音频块环形缓冲。
     *
     * 常驻唤醒每 200ms 产生一块音频，长时间运行不能反复分配数组：
     * 队列满时直接复用最老的数组；同时支持按总采样点数裁剪。
     */
    private class AudioChunkRing(private val maxChunks: Int) {

        private val chunks = ArrayDeque<FloatArray>()
        private val pool = ArrayDeque<FloatArray>()
        private var sampleCount = 0

        /** 追加一块音频；[maxSamples] > 0 时同时限制总采样点数。 */
        fun push(samples: FloatArray, count: Int, maxSamples: Int = 0) {
            if (count <= 0) return
            val reused = when {
                chunks.size >= maxChunks -> chunks.removeFirst().also { sampleCount -= it.size }
                pool.isNotEmpty() -> pool.removeFirst()
                else -> null
            }
            val target = if (reused != null && reused.size >= count) reused else FloatArray(count)
            System.arraycopy(samples, 0, target, 0, count)
            // 复用数组可能比当前块长，截断时复制一次，保证送进模型的长度准确。
            chunks.addLast(if (target.size == count) target else target.copyOf(count))
            sampleCount += count
            while (maxSamples > 0 && sampleCount > maxSamples && chunks.isNotEmpty()) {
                sampleCount -= chunks.removeFirst().size
            }
        }

        /** 按时间顺序把所有音频块喂给 KWS 并清空；数组放回池中复用。 */
        fun feedTo(stream: OnlineStream, sampleRate: Int) {
            while (chunks.isNotEmpty()) {
                val chunk = chunks.removeFirst()
                stream.acceptWaveform(chunk, sampleRate)
                if (pool.size < maxChunks) pool.addLast(chunk)
            }
            sampleCount = 0
        }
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
            // 关键词加权：1.0 为默认值。车机麦克风距离远、媒体播放时 AEC 只能压掉部分回声，
            // 提高到 3.0 让模型更偏向唤醒词，配合媒体场景更低的阈值提升唤醒率。
            keywordsScore = 3.5f,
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
     * 常规环境：1=0.14 / 2=0.10 / 3=0.06 / 4=0.04 / 5=0.025。
     *
     * 视频 / 音乐播放时 AEC 会削弱人声，媒体场景再低一档：
     * 1=0.13 / 2=0.09 / 3=0.05 / 4=0.035 / 5=0.02。
     *
     * 说明：车机远场输入的信噪比通常只有 3~10dB，原来 0.16 的阈值在实车上
     * 需要喊三四次才能命中；配合 keywordsScore=3.0 后整体下移一档。
     * 媒体噪声由 AEC 处理，不再把阈值调高（否则媒体播放时很难唤醒）。
     */
    private fun thresholdFor(level: Int, mediaActive: Boolean): Float {
        val safeLevel = level.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        return if (!mediaActive) {
            when (safeLevel) {
                1 -> 0.14f
                2 -> 0.10f
                3 -> 0.06f
                4 -> 0.04f
                else -> 0.025f
            }
        } else {
            when (safeLevel) {
                1 -> 0.13f
                2 -> 0.09f
                3 -> 0.05f
                4 -> 0.035f
                else -> 0.02f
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

        /** [rms] 由调用方统计算好，避免同一块音频重复遍历。 */
        fun apply(samples: FloatArray, count: Int, rms: Float) {
            if (count <= 0) return
            val target = if (rms <= NOISE_FLOOR) {
                1f
            } else {
                (targetRms / rms).coerceIn(1f, maxGain)
            }
            // 起音快、释放慢，避免句首被吞掉、句尾增益突然变化。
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

    /**
     * 噪音门控：车内发动机 / 路噪这类持续噪音不送进 KWS 模型。
     *
     * 做法是持续学习“噪声基线”，只有当前块能量明显高于基线（约 3dB）才判定为
     * 人声并解码。基线下降快、上升慢：
     * - 噪声变小（停车 / 关窗）时约 1s 跟上，避免高门限压住小声唤醒；
     * - 噪声变大（加速 / 开窗）时约 30s 学习，1s 左右的唤醒词只会让基线轻微上升，
     *   不会把门限抬到和人声一样高。
     * 同时在人声后保持 [SPEECH_HOLD_MS] 全量解码，覆盖唤醒词尾音、换气停顿和模型
     * 判定所需的尾随静音；并保留最近 [MAX_PREROLL_CHUNKS] 块（1s）前导音频，
     * 人声出现时补解码，避免吞掉唤醒词起音。
     */
    private const val INITIAL_NOISE_FLOOR_RMS = 0.0005f
    private const val RESUME_NOISE_FLOOR_MAX_RMS = 0.002f
    private const val MAX_NOISE_FLOOR_RMS = 0.006f
    private const val SPEECH_RMS_RATIO = 1.4f

    // 绝对下限只用于安静环境挡住麦克风底噪（约 -66 dBFS），避免漏掉小声远场唤醒。
    private const val MIN_SPEECH_GATE_RMS = 0.0005f

    // 门控能量的高通系数：16000Hz 采样时约 200Hz 拐点，过滤车内低频轰鸣。
    private const val GATE_HIGHPASS_ALPHA = 0.08f
    private const val NOISE_FLOOR_FALL_RATE = 0.25f
    private const val NOISE_FLOOR_RISE_RATE = 0.02f
    private const val SPEECH_HOLD_MS = 2_500L
    private const val MAX_PREROLL_CHUNKS = 5
    private const val GATE_LOG_INTERVAL_MS = 15_000L

    /** 连续数字静音块数（200ms/块）达到该值时重建采集会话。 */
    private const val ZERO_BLOCK_RESTART_COUNT = 25

    /** 采集会话重建的最小间隔，避免麦克风真的被禁用时反复重建。 */
    private const val SESSION_REFRESH_BACKOFF_MS = 60_000L

    /** 采集会话最长生命周期：超过后择机重建，恢复长时间待机后的麦克风灵敏度。 */
    private const val MIC_SESSION_MAX_AGE_MS = 20 * 60 * 1000L

    /** 重建前要求最近这段时间没有明显人声，避免掐断正在说的话。 */
    private const val REFRESH_QUIET_WINDOW_MS = 10_000L

    /** 单块 RMS 超过该值视为“明显音量”，单独打日志便于对齐唤醒尝试。 */
    private const val LOUD_BLOCK_RMS = 0.012f
    private const val LOUD_LOG_INTERVAL_MS = 500L

    /** 录音读取间隔超过该值视为异常（可能已经开始丢音），打日志便于定位。 */
    private const val READ_GAP_WARN_MS = 600L

    private const val STREAM_RESET_INTERVAL_MS = 30_000L
    private const val MEDIA_CHECK_INTERVAL_MS = 500L
    private const val MEDIA_STOP_SETTLE_MS = 2_000L
    private const val MAX_CACHED_SPOTTERS = 2

    /** 重建采集会话前等待 AudioFlinger 回收资源的时间。 */
    private const val MIC_RESTART_SETTLE_MS = 150L

    private const val MODEL_DIR = "kws"
    private const val ENCODER_ASSET =
        "$MODEL_DIR/encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx"
    private const val DECODER_ASSET =
        "$MODEL_DIR/decoder-epoch-13-avg-2-chunk-16-left-64.onnx"
    private const val JOINER_ASSET =
        "$MODEL_DIR/joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx"
    private const val TOKENS_ASSET = "$MODEL_DIR/tokens.txt"
    private const val INTERNAL_KEYWORDS_ASSET = "$MODEL_DIR/keywords_internal.txt"
}
