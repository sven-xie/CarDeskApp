package com.k2fsa.sherpa.speaker

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 基于 sherpa-onnx 声纹模型（3D-Speaker CAM++）的唤醒人声校验。
 *
 * - 用户先在设置页录入一次声纹（约 3 秒“小伴小伴”）；
 * - 唤醒命中后，用最近约 2 秒音频提取声纹，与已录入声纹做余弦相似度校验；
 * - 不匹配的唤醒（电视、手机、其他人）直接丢弃，不启动 ASR；
 * - 未录入声纹或模型加载失败时放行，避免把语音助手彻底锁死。
 */
object SpeakerVerifier {

    const val SAMPLE_RATE = 16_000

    private const val TAG = "SpeakerVerifier"
    private const val MODEL_ASSET = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
    private const val SPEAKER_NAME = "owner"
    private const val VOICEPRINT_FILE = "owner_voiceprint.bin"

    /** 余弦相似度阈值；太低会误放行，太高会导致本人偶发无法唤醒。 */
    private const val THRESHOLD = 0.55f

    private const val FILE_MAGIC = 0x56505254 // "VPRT"
    private const val FILE_VERSION = 1

    private val lock = Any()
    private var appContext: Context? = null
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var manager: SpeakerEmbeddingManager? = null

    /** 加载模型并读取已保存的声纹；重复调用无副作用。 */
    fun initialize(context: Context) {
        val app = context.applicationContext
        appContext = app
        synchronized(lock) {
            if (extractor != null && manager != null) return
            runCatching {
                Log.i(TAG, "加载声纹模型 $MODEL_ASSET")
                val createdExtractor = SpeakerEmbeddingExtractor(
                    app.assets,
                    SpeakerEmbeddingExtractorConfig(
                        model = MODEL_ASSET,
                        numThreads = 2,
                        debug = false,
                        provider = "cpu"
                    )
                )
                val createdManager = SpeakerEmbeddingManager(createdExtractor.dim())
                val loaded = loadEmbeddingLocked(app, createdManager)
                extractor = createdExtractor
                manager = createdManager
                Log.i(
                    TAG,
                    "声纹模型加载完成 dim=${createdExtractor.dim()} voiceprint=$loaded"
                )
            }.onFailure {
                Log.e(TAG, "声纹模型加载失败", it)
            }
        }
    }

    /** 是否已经录入过声纹（只检查文件，不加载模型）。 */
    fun hasVoiceprint(context: Context): Boolean =
        voiceprintFile(context.applicationContext).exists()

    fun isModelReady(): Boolean = synchronized(lock) {
        extractor != null && manager != null
    }

    /**
     * 录入声纹。
     *
     * @param samples 16kHz 单声道浮点音频，建议连续说两次唤醒词，约 3 秒
     */
    fun enroll(context: Context, samples: FloatArray): Boolean {
        if (samples.size < SAMPLE_RATE / 2) {
            Log.w(TAG, "声纹录入音频过短 samples=${samples.size}")
            return false
        }
        initialize(context)
        val trimmed = trimSilence(samples)
        if (trimmed.size < SAMPLE_RATE / 2) {
            Log.w(TAG, "声纹录入有效音频过短 samples=${trimmed.size}")
            return false
        }
        val ex = synchronized(lock) { extractor } ?: return false
        val mgr = synchronized(lock) { manager } ?: return false
        val embedding = computeEmbedding(ex, trimmed) ?: return false
        synchronized(lock) {
            runCatching { mgr.remove(SPEAKER_NAME) }
            if (!mgr.add(SPEAKER_NAME, embedding)) {
                Log.w(TAG, "声纹写入 manager 失败")
                return false
            }
            val saved = saveEmbeddingLocked(context.applicationContext, embedding)
            Log.i(TAG, "声纹录入完成 saved=$saved")
            return saved
        }
    }

    /** 删除已录入声纹。 */
    fun clear(context: Context) {
        synchronized(lock) {
            runCatching { manager?.remove(SPEAKER_NAME) }
            runCatching { voiceprintFile(context.applicationContext).delete() }
        }
    }

    /**
     * 校验一段唤醒音频是否是已录入用户。
     *
     * 未录入声纹时返回 true（保持原有唤醒行为）；模型异常时也放行，避免完全无法唤醒。
     */
    fun verify(context: Context, samples: FloatArray, sampleRate: Int = SAMPLE_RATE): Boolean {
        if (!hasVoiceprint(context)) return true
        if (samples.isEmpty()) return false
        initialize(context)
        val ex = synchronized(lock) { extractor }
        val mgr = synchronized(lock) { manager }
        if (ex == null || mgr == null) {
            Log.w(TAG, "声纹模型不可用，跳过校验")
            return true
        }
        // 声纹文件存在但加载失败时，避免把本人也全部拦截。
        if (!runCatching { mgr.contains(SPEAKER_NAME) }.getOrDefault(false)) {
            Log.w(TAG, "已录入声纹未成功加载，跳过校验")
            return true
        }
        val trimmed = trimSilence(samples)
        if (trimmed.size < SAMPLE_RATE / 2) {
            Log.w(TAG, "唤醒音频有效长度不足，跳过声纹校验 samples=${trimmed.size}")
            return true
        }
        val embedding = computeEmbedding(ex, trimmed, sampleRate) ?: run {
            Log.w(TAG, "唤醒音频声纹提取失败，跳过校验")
            return true
        }
        val matched = runCatching {
            mgr.verify(SPEAKER_NAME, embedding, THRESHOLD)
        }.getOrDefault(true)
        Log.i(TAG, "声纹校验 matched=$matched samples=${samples.size}")
        return matched
    }

    fun release() {
        synchronized(lock) {
            runCatching { extractor?.release() }
            extractor = null
            manager = null
        }
    }

    // ---------------------------------------------------------------- 内部

    private fun computeEmbedding(
        extractor: SpeakerEmbeddingExtractor,
        samples: FloatArray,
        sampleRate: Int = SAMPLE_RATE
    ): FloatArray? = runCatching {
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            stream.inputFinished()
            if (!extractor.isReady(stream)) return@runCatching null
            extractor.compute(stream)
        } finally {
            runCatching { stream.release() }
        }
    }.onFailure {
        Log.w(TAG, "提取声纹失败：${it.message}")
    }.getOrNull()

    /** 去掉录音首尾的静音，避免录入环境噪声影响声纹。 */
    private fun trimSilence(samples: FloatArray): FloatArray {
        var peak = 0f
        for (sample in samples) {
            val value = kotlin.math.abs(sample)
            if (value > peak) peak = value
        }
        if (peak <= 0f) return samples
        val threshold = peak * 0.05f
        var start = 0
        while (start < samples.size && kotlin.math.abs(samples[start]) < threshold) start++
        var end = samples.size - 1
        while (end > start && kotlin.math.abs(samples[end]) < threshold) end--
        if (end <= start) return samples
        val padding = (SAMPLE_RATE * 0.1f).toInt()
        val from = (start - padding).coerceAtLeast(0)
        val to = (end + padding).coerceAtMost(samples.size - 1)
        return samples.copyOfRange(from, to + 1)
    }

    private fun voiceprintFile(context: Context): File =
        File(context.filesDir, "voiceprint/$VOICEPRINT_FILE")

    private fun saveEmbeddingLocked(context: Context, embedding: FloatArray): Boolean =
        runCatching {
            val file = voiceprintFile(context)
            file.parentFile?.mkdirs()
            DataOutputStream(FileOutputStream(file)).use { output ->
                output.writeInt(FILE_MAGIC)
                output.writeInt(FILE_VERSION)
                output.writeInt(embedding.size)
                embedding.forEach { output.writeFloat(it) }
            }
            true
        }.onFailure {
            Log.w(TAG, "保存声纹失败：${it.message}")
        }.getOrDefault(false)

    private fun loadEmbeddingLocked(
        context: Context,
        manager: SpeakerEmbeddingManager
    ): Boolean = runCatching {
        val file = voiceprintFile(context)
        if (!file.exists()) return@runCatching false
        DataInputStream(FileInputStream(file)).use { input ->
            if (input.readInt() != FILE_MAGIC) return@use false
            if (input.readInt() != FILE_VERSION) return@use false
            val size = input.readInt()
            if (size !in 1..4096) return@use false
            val embedding = FloatArray(size) { input.readFloat() }
            manager.add(SPEAKER_NAME, embedding)
        }
    }.onFailure {
        Log.w(TAG, "读取声纹失败：${it.message}")
    }.getOrDefault(false)
}
