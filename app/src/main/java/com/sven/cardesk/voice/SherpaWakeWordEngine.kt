package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.ncnn.RecognizerConfig
import com.k2fsa.sherpa.ncnn.SherpaNcnn
import com.k2fsa.sherpa.ncnn.getDecoderConfig
import com.k2fsa.sherpa.ncnn.getFeatureExtractorConfig
import com.k2fsa.sherpa.ncnn.getModelConfig
import com.sven.cardesk.core.log.AppLog

/**
 * 本地离线唤醒词引擎（sherpa-ncnn 流式中文模型）。
 *
 * 唤醒词识别完全在本机完成，不依赖系统 SpeechRecognizer、不联网。
 *
 * 关键约束：
 * - ncnn 内置 OpenMP，model 必须在固定的单一线程中使用；
 * - 同一进程内重复创建 model 会触发 ncnn 原生崩溃，因此这里把
 *   model 和常驻解码线程做成**进程级单例**，服务停止时只停止录音，
 *   不销毁模型。设置页修改唤醒词/灵敏度时也只重启会话，不重建模型。
 */
object SherpaWakeWordEngine {

    interface Listener {
        fun onWakeWord(tail: String)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Object()

    private var appContext: Context? = null
    private var model: SherpaNcnn? = null
    private var worker: Thread? = null
    private var listener: Listener? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var running = false

    @Volatile
    private var wakeWord: String = VoiceAssistantConfig.WAKE_PHRASE

    @Volatile
    private var sensitivity: Int = VoiceAssistantConfig.DEFAULT_WAKE_SENSITIVITY

    private var sessionId = 0

    fun start(
        context: Context,
        listener: Listener,
        wakeWord: String = VoiceAssistantConfig.WAKE_PHRASE,
        sensitivity: Int = VoiceAssistantConfig.DEFAULT_WAKE_SENSITIVITY
    ) {
        appContext = context.applicationContext
        this.listener = listener
        synchronized(stateLock) {
            if (running) return
            this.wakeWord = wakeWord.trim().ifBlank { VoiceAssistantConfig.WAKE_PHRASE }
            this.sensitivity = sensitivity.coerceIn(
                VoiceAssistantConfig.MIN_WAKE_SENSITIVITY,
                VoiceAssistantConfig.MAX_WAKE_SENSITIVITY
            )
            running = true
            sessionId++
            val currentWorker = worker
            if (currentWorker == null || !currentWorker.isAlive) {
                worker = Thread({ workerLoop() }, "SherpaWakeWord").apply {
                    isDaemon = true
                    start()
                }
                AppLog.i("SherpaWakeWordEngine 启动本地唤醒线程")
            } else {
                // 复用常驻线程，避免 ncnn/OpenMP 在新线程中重新初始化。
                stateLock.notifyAll()
                AppLog.i("SherpaWakeWordEngine 恢复本地唤醒监听")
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
        AppLog.i("SherpaWakeWordEngine 停止本地唤醒监听")
    }

    /** 服务销毁时调用：只停止录音并清空监听，不销毁模型/线程。 */
    fun release() {
        stop()
        listener = null
    }

    fun isRunning(): Boolean = running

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
                    AppLog.e("SherpaWakeWordEngine 运行异常", t)
                    notifyError(id, "本地唤醒引擎异常：${t.message ?: t.javaClass.simpleName}")
                } finally {
                    releaseAudioRecord(audioRecord)
                    synchronized(stateLock) {
                        if (id == sessionId) running = false
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            AppLog.i("SherpaWakeWordEngine 唤醒线程被中断")
        }
    }

    private fun runSession(id: Int) {
        val engine = ensureModel()
        if (engine == null) {
            notifyError(id, "本地唤醒引擎初始化失败，请检查语音模型")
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
        AppLog.i("SherpaWakeWordEngine 麦克风已开始录音")

        val buffer = ShortArray(BUFFER_SAMPLES)
        val preRoll = ArrayDeque<FloatArray>()
        val sessionWakeWord = wakeWord
        val profile = WakeProfile.forLevel(sensitivity)
        var inSpeech = false
        var speechFrames = 0
        var silenceFrames = 0
        var noiseFloor = 0.004f
        var woke = false

        fun feed(frame: FloatArray) {
            if (woke) return
            val startedAt = System.nanoTime()
            engine.acceptSamples(frame)
            while (engine.isReady()) {
                engine.decode()
            }
            val costMs = (System.nanoTime() - startedAt) / 1_000_000
            if (costMs > 80L) {
                AppLog.w("SherpaWakeWordEngine 解码延迟 ${costMs}ms（超过 100ms 帧长）")
            }
            val text = engine.text
            if (text.isNotBlank()) {
                val match = WakeWordMatcher.match(text, sessionWakeWord)
                if (match != null) {
                    woke = true
                    AppLog.i("SherpaWakeWordEngine 命中唤醒词，tail长度=${match.tail.length}")
                    notifyWake(id, match.tail)
                }
            }
        }

        while (isCurrent(id) && !woke) {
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
            val energy = frameEnergy(samples)
            val threshold = maxOf(profile.minEnergy, noiseFloor * profile.noiseRatio)

//            if (profile.alwaysFeed) {
//                // 5 档：不做语音门限，所有音频都送入模型，最大化唤醒率。
//                feed(samples)
//                if (energy < profile.minEnergy) {
//                    silenceFrames++
//                    if (silenceFrames >= ALWAYS_LISTEN_RESET_FRAMES) {
//                        silenceFrames = 0
//                        engine.reset()
//                    }
//                } else {
//                    silenceFrames = 0
//                }
//                continue
//            }

            if (!inSpeech) {
                if (energy > threshold) {
                    speechFrames++
                    // 达到当前灵敏度要求的连续帧数才认为开口，避免瞬时噪声唤醒。
                    if (speechFrames >= profile.onsetFrames) {
                        inSpeech = true
                        silenceFrames = 0
                        // 先补喂开口前的预录帧，避免丢掉唤醒词开头。
                        while (preRoll.isNotEmpty()) {
                            feed(preRoll.removeFirst())
                        }
                        feed(samples)
                    } else {
                        addPreRoll(preRoll, samples)
                    }
                } else {
                    speechFrames = 0
                    noiseFloor = noiseFloor * 0.98f + energy * 0.02f
                    addPreRoll(preRoll, samples)
                }
            } else {
                feed(samples)
                if (energy < threshold * 0.8f) {
                    silenceFrames++
                    if (silenceFrames >= END_SILENCE_FRAMES) {
                        // 一句话结束仍未命中唤醒词，重置模型并等待下一句。
                        inSpeech = false
                        speechFrames = 0
                        silenceFrames = 0
                        preRoll.clear()
                        engine.reset()
                    }
                } else {
                    silenceFrames = 0
                }
            }
        }
    }

    private fun isCurrent(id: Int): Boolean = running && id == sessionId

    private fun notifyWake(id: Int, tail: String) {
        synchronized(stateLock) {
            if (id != sessionId) return
            running = false
        }
        val target = listener
        mainHandler.post { target?.onWakeWord(tail) }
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

    private fun ensureModel(): SherpaNcnn? {
        model?.let { return it }
        val context = appContext ?: return null
        // 车机上 ncnn 的 Vulkan 初始化会与 HWUI 渲染线程冲突，固定使用 CPU。
        val created = runCatching { createModel(context) }
            .onFailure { AppLog.e("SherpaWakeWordEngine 模型创建失败", it) }
            .getOrNull()
        if (created != null) {
            model = created
            AppLog.i("SherpaWakeWordEngine 本地模型加载完成")
        }
        return created
    }

    private fun createModel(context: Context): SherpaNcnn {
        val featConfig = getFeatureExtractorConfig(
            sampleRate = SAMPLE_RATE.toFloat(),
            featureDim = FEATURE_DIM
        )
        val modelConfig = requireNotNull(getModelConfig(type = MODEL_TYPE, useGPU = false)) {
            "sherpa 模型配置为空"
        }
        // 单线程解码：避免 ncnn 内置 OpenMP 在线程切换/多核亲和性初始化时断言崩溃。
        modelConfig.numThreads = 4
        val decoderConfig = getDecoderConfig(
            method = "modified_beam_search",
            numActivePaths = ACTIVE_PATHS
        )
        val config = RecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            decoderConfig = decoderConfig,
            // 句尾由本地能量门限 + reset 控制，关闭模型内置 endpoint。
            enableEndpoint = false,
            // 模型只加载一次，热词固定使用默认“你好小伴”的资源；
            // 自定义唤醒词交给模型本身识别，不重建模型。
            hotwordsFile = HOTWORDS_ASSET,
            hotwordsScore = HOTWORDS_SCORE
        )
        return synchronized(MODEL_LOCK) {
            SherpaNcnn(assetManager = context.assets, config = config)
        }
    }

    // ---------------------------------------------------------------- 麦克风

    private fun createAudioRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            AppLog.w("SherpaWakeWordEngine 无效的最小缓冲区大小：$minBuffer")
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
                AppLog.w("SherpaWakeWordEngine 创建 AudioRecord 失败 source=$source：${it.message}")
            }.getOrNull()
            if (record == null) continue
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                return record
            }
            runCatching { record.release() }
        }
        return null
    }

    private fun addPreRoll(preRoll: ArrayDeque<FloatArray>, frame: FloatArray) {
        preRoll.addLast(frame.copyOf())
        while (preRoll.size > PRE_ROLL_FRAMES) {
            preRoll.removeFirst()
        }
    }

    /**
     * 使用 RMS 能量而不是一阶差分：
     * 差分能量会明显削弱低频男声，导致真实说话声不触发门限。
     */
    private fun frameEnergy(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (sample in samples) {
            sum += sample * sample
        }
        return kotlin.math.sqrt(sum / samples.size).toFloat()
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

    /** 不同灵敏度档位对应的能量门限与开口确认帧数。 */
    private data class WakeProfile(
        val minEnergy: Float,
        val noiseRatio: Float,
        val onsetFrames: Int
    ) {
        companion object {
            fun forLevel(level: Int): WakeProfile = when (level.coerceIn(1, 5)) {
                1 -> WakeProfile(0.008f, 2.5f, 2)
                2 -> WakeProfile(0.006f, 2.0f, 2)
                3 -> WakeProfile(0.004f, 1.5f, 1)
                4 -> WakeProfile(0.0025f, 1.2f, 1)
                // 5 档：RMS 门限极低，略高于底噪即进入识别。
                else -> WakeProfile(0.0015f, 1.0f, 1)
            }
        }
    }

    private const val SAMPLE_RATE = 16_000
    private const val FEATURE_DIM = 80
    private const val BUFFER_SAMPLES = 1_600 // 100ms
    private const val MODEL_TYPE = 5 // sherpa-ncnn-streaming-zipformer-zh-14M-2023-02-23
    private const val ACTIVE_PATHS = 4
    private const val PRE_ROLL_FRAMES = 10
    private const val END_SILENCE_FRAMES = 8
    private const val HOTWORDS_ASSET = "hotwords_wake.txt"
    private const val HOTWORDS_SCORE = 3.0f
    private val MODEL_LOCK = Any()
}
