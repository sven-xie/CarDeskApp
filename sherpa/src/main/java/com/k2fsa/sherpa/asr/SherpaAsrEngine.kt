package com.k2fsa.sherpa.asr

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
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
    private var model: SherpaNcnn? = null
    private var worker: Thread? = null
    private var listener: VoiceAsrListener? = null
    private var config: VoiceAsrConfig? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var running = false

    private var sessionId = 0

    fun initialize(context: Context) {
        appContext = context.applicationContext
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
            if (!running && audioRecord == null) return
            running = false
            sessionId++
            stateLock.notifyAll()
        }
        releaseAudioRecord(audioRecord)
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
                    releaseAudioRecord(audioRecord)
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
        engine.reset(true)

        val record = createAudioRecord()
        if (record == null) {
            notifyError(id, "麦克风初始化失败")
            return
        }
        audioRecord = record
        if (!isCurrent(id)) return
        record.startRecording()
        postToMain { listener?.onListening() }
        Log.i(TAG, "麦克风已开始录音")

        val buffer = ShortArray(BUFFER_SAMPLES)
        val startedAt = System.currentTimeMillis()
        var lastText = ""
        var speechSeen = false
        var finished = false

        while (isCurrent(id) && !finished) {
            val read = record.read(buffer, 0, buffer.size)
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
                deliverResult(id, text)
                finished = true
                break
            }
            val elapsed = System.currentTimeMillis() - startedAt
            if (!speechSeen && elapsed > sessionConfig.startMuteMs) {
                Log.i(TAG, "等待用户说话超时")
                deliverResult(id, "")
                finished = true
                break
            }
            if (elapsed > MAX_SESSION_MS) {
                Log.i(TAG, "本地识别会话超时")
                deliverResult(id, text)
                finished = true
                break
            }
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
        mainHandler.post { target?.onResult(text.trim()) }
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

    private fun createAudioRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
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
                Log.w(TAG, "创建 AudioRecord 失败 source=$source：${it.message}")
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
}
