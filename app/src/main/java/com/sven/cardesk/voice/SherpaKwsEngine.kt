package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.sven.cardesk.core.log.AppLog

/**
 * sherpa-onnx 专用关键词唤醒（KWS）。
 *
 * 与“完整 ASR + 文本匹配”不同，KWS 模型只有 3.3M 参数，专门为唤醒词训练，
 * 持续监听时 CPU 占用很低，且对“你好小伴”这类固定短语识别率更高。
 *
 * model 与常驻线程都是进程级单例；修改灵敏度时只重建 KeywordSpotter
 * （ONNX Runtime 可以安全重建），不会影响服务。
 */
object SherpaKwsEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Object()

    private var appContext: Context? = null
    private var spotter: KeywordSpotter? = null
    private var spotterThreshold = Float.NaN
    private var stream: OnlineStream? = null
    private var worker: Thread? = null
    private var listener: SherpaWakeWordEngine.Listener? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var running = false

    private var sensitivity = VoiceAssistantConfig.DEFAULT_WAKE_SENSITIVITY
    private var sessionId = 0

    fun start(
        context: Context,
        listener: SherpaWakeWordEngine.Listener,
        sensitivity: Int = VoiceAssistantConfig.DEFAULT_WAKE_SENSITIVITY
    ) {
        appContext = context.applicationContext
        this.listener = listener
        synchronized(stateLock) {
            if (running) return
            this.sensitivity = sensitivity.coerceIn(
                VoiceAssistantConfig.MIN_WAKE_SENSITIVITY,
                VoiceAssistantConfig.MAX_WAKE_SENSITIVITY
            )
            running = true
            sessionId++
            val currentWorker = worker
            if (currentWorker == null || !currentWorker.isAlive) {
                worker = Thread({ workerLoop() }, "SherpaKwsWake").apply {
                    isDaemon = true
                    start()
                }
                AppLog.i("SherpaKwsEngine 启动 KWS 唤醒线程")
            } else {
                stateLock.notifyAll()
                AppLog.i("SherpaKwsEngine 恢复 KWS 唤醒监听")
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            if (!running && audioRecord == null) return
            running = false
            sessionId++
            stateLock.notifyAll()
        }
        releaseAudioRecord(audioRecord)
        AppLog.i("SherpaKwsEngine 停止 KWS 唤醒监听")
    }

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
                try {
                    runSession(id)
                } catch (t: Throwable) {
                    AppLog.e("SherpaKwsEngine 运行异常", t)
                    notifyError(id, "本地唤醒引擎异常：${t.message ?: t.javaClass.simpleName}")
                } finally {
                    releaseStream()
                    releaseAudioRecord(audioRecord)
                    synchronized(stateLock) {
                        if (id == sessionId) running = false
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            AppLog.i("SherpaKwsEngine KWS 线程被中断")
        }
    }

    private fun runSession(id: Int) {
        val threshold = thresholdFor(sensitivity)
        val engine = ensureSpotter(threshold)
        if (engine == null) {
            notifyError(id, "本地唤醒模型初始化失败")
            return
        }
        if (!isCurrent(id)) return

        val record = createAudioRecord()
        if (record == null) {
            notifyError(id, "麦克风初始化失败")
            return
        }
        audioRecord = record
        if (!isCurrent(id)) return

        // 使用 config 中的 keywordsFile；自定义关键词后续再传入。
        val keywordStream = runCatching { engine.createStream() }
            .onFailure { AppLog.e("SherpaKwsEngine 创建识别流失败", it) }
            .getOrNull()
        if (keywordStream == null) {
            notifyError(id, "唤醒识别流初始化失败")
            return
        }
        stream = keywordStream
        record.startRecording()
        AppLog.i("SherpaKwsEngine 麦克风已开始录音 threshold=$threshold")

        val buffer = ShortArray(BUFFER_SAMPLES)
        var lastResetAt = System.currentTimeMillis()
        while (isCurrent(id)) {
            val read = record.read(buffer, 0, buffer.size)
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
            keywordStream.acceptWaveform(samples, SAMPLE_RATE)
            while (engine.isReady(keywordStream)) {
                engine.decode(keywordStream)
            }
            val result = engine.getResult(keywordStream)
            if (result != null && result.keyword.isNotBlank()) {
                AppLog.i("SherpaKwsEngine 命中唤醒词 keyword=${result.keyword}")
                notifyWake(id)
                break
            }
            // 长时间无命中时重置解码状态，避免流状态无限增长。
            val now = System.currentTimeMillis()
            if (now - lastResetAt > STREAM_RESET_INTERVAL_MS) {
                engine.reset(keywordStream)
                lastResetAt = now
            }
        }
    }

    private fun isCurrent(id: Int): Boolean = running && id == sessionId

    private fun notifyWake(id: Int) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        mainHandler.post { target?.onWakeWord("") }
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
        spotter?.let {
            if (spotterThreshold == threshold) return it
        }
        // 灵敏度变化时重建 spotter；ONNX Runtime 支持安全重建。
        runCatching { spotter?.release() }
        spotter = null
        spotterThreshold = Float.NaN
        val created = runCatching { createSpotter(context, threshold) }
            .onFailure { AppLog.e("SherpaKwsEngine 模型创建失败", it) }
            .getOrNull()
        if (created != null) {
            spotter = created
            spotterThreshold = threshold
            AppLog.i("SherpaKwsEngine 本地 KWS 模型加载完成 threshold=$threshold")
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
            keywordsFile = KEYWORDS_ASSET,
            keywordsScore = 1.0f,
            keywordsThreshold = threshold,
            numTrailingBlanks = 1
        )
        return KeywordSpotter(context.assets, config)
    }

    // ---------------------------------------------------------------- 麦克风

    private fun createAudioRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            AppLog.w("SherpaKwsEngine 无效的最小缓冲区大小：$minBuffer")
            return null
        }
        val bufferBytes = maxOf(minBuffer * 2, BUFFER_SAMPLES * 2 * 2)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val record = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
            }.onFailure {
                AppLog.w("SherpaKwsEngine 创建 AudioRecord 失败 source=$source：${it.message}")
            }.getOrNull()
            if (record == null) continue
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                return record
            }
            runCatching { record.release() }
        }
        return null
    }

    private fun releaseAudioRecord(record: AudioRecord?) {
        if (record == null) return
        synchronized(this) {
            if (audioRecord === record) {
                audioRecord = null
            }
        }
        runCatching { record.stop() }
        runCatching { record.release() }
    }

    private fun releaseStream() {
        val old = stream
        stream = null
        runCatching { old?.release() }
    }

    /** 灵敏度 1（稳健）～ 5（灵敏）：阈值越低越容易触发。 */
    private fun thresholdFor(level: Int): Float = when (level.coerceIn(1, 5)) {
        1 -> 0.40f
        2 -> 0.32f
        3 -> 0.25f
        4 -> 0.18f
        else -> 0.12f
    }

    private fun keywordsString(): String = DEFAULT_KEYWORDS

    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    private const val BUFFER_SAMPLES = 1_600
    private const val STREAM_RESET_INTERVAL_MS = 30_000L

    private const val MODEL_DIR = "kws"
    private const val ENCODER_ASSET =
        "$MODEL_DIR/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val DECODER_ASSET =
        "$MODEL_DIR/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
    private const val JOINER_ASSET =
        "$MODEL_DIR/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val TOKENS_ASSET = "$MODEL_DIR/tokens.txt"
    private const val KEYWORDS_ASSET = "$MODEL_DIR/keywords.txt"

    /** “你好小伴”的拼音 token（与 KWS 模型 tokens.txt 对齐）。 */
    private const val DEFAULT_KEYWORDS = "n ǐ h ǎo x iǎo b àn @你好小伴\n"
}
