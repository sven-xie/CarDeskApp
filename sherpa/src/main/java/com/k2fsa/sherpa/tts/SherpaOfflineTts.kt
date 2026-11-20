package com.k2fsa.sherpa.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 内置离线 TTS（sherpa-onnx + VITS 中文模型）。
 *
 * 车机没有系统 TTS 时使用：
 * - 模型放在 `sherpa/src/main/assets/tts-zh`，约 31MB；
 * - 合成结果直接写入 AudioTrack 播放，不生成临时音频文件；
 * - 模型加载、合成都在独立线程，回调回到主线程；
 * - [stop] 会丢弃当前轮次并释放 AudioTrack，被取消的轮次不会回调。
 */
object SherpaOfflineTts {

    private const val TAG = "SherpaOfflineTts"
    private const val MODEL_DIR = "tts-zh"
    private const val NUM_THREADS = 2

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SherpaTTS").apply { isDaemon = true }
    }
    private val lock = Any()

    private var tts: OfflineTts? = null
    private var initFailed = false
    private var generation = 0
    private var audioTrack: AudioTrack? = null

    /** 预热模型；重复调用无副作用。 */
    fun init(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            runCatching { ensureEngine(appContext) }
                .onFailure { Log.w(TAG, "离线 TTS 预热失败：${it.message}") }
        }
    }

    /**
     * 播报文本。
     *
     * @param onDone 主线程回调；true=完整播放，false=模型/合成/播放失败或文本为空。
     *               被 [stop] 取消时不回调。
     */
    fun speak(context: Context, text: String, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        val content = text.trim()
        if (content.isEmpty()) {
            mainHandler.post { onDone(false) }
            return
        }
        val token = synchronized(lock) {
            generation++
            generation
        }
        releaseTrack()
        executor.execute {
            val engine = ensureEngine(appContext)
            if (engine == null) {
                finish(token, false, onDone)
                return@execute
            }
            val audio = runCatching { engine.generate(content) }
                .onFailure { Log.w(TAG, "离线 TTS 合成失败：${it.message}") }
                .getOrNull()
            if (audio == null || audio.samples.isEmpty()) {
                finish(token, false, onDone)
                return@execute
            }
            if (!isCurrent(token)) {
                return@execute
            }
            val played = play(audio.samples, audio.sampleRate, token)
            finish(token, played, onDone)
        }
    }

    /** 停止当前播报；被取消的轮次不会回调 onDone。 */
    fun stop() {
        synchronized(lock) {
            generation++
        }
        releaseTrack()
    }

    /** 服务销毁时释放模型。下次 [speak] 会重新加载。 */
    fun release() {
        stop()
        executor.execute {
            synchronized(lock) {
                tts?.let { runCatching { it.release() } }
                tts = null
                initFailed = false
            }
        }
    }

    private fun ensureEngine(context: Context): OfflineTts? {
        synchronized(lock) {
            tts?.let { return it }
            if (initFailed) {
                return null
            }
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = "$MODEL_DIR/model.onnx",
                        lexicon = "$MODEL_DIR/lexicon.txt",
                        tokens = "$MODEL_DIR/tokens.txt",
                        dictDir = ""
                    ),
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu"
                ),
                ruleFsts = "$MODEL_DIR/phone.fst,$MODEL_DIR/date.fst,$MODEL_DIR/number.fst",
                maxNumSentences = 1,
                silenceScale = 0.2f
            )
            val created = runCatching { OfflineTts(context.assets, config) }
                .onFailure { Log.e(TAG, "加载离线 TTS 模型失败", it) }
                .getOrNull()
            if (created == null) {
                initFailed = true
                return null
            }
            tts = created
            Log.i(
                TAG,
                "离线 TTS 模型加载完成 sampleRate=${created.sampleRate()} " +
                        "speakers=${created.numSpeakers()}"
            )
            return created
        }
    }

    private fun play(samples: FloatArray, sampleRate: Int, token: Int): Boolean {
        if (sampleRate <= 0) {
            Log.w(TAG, "无效采样率 sampleRate=$sampleRate")
            return false
        }
        val shortSamples = ShortArray(samples.size) { index ->
            (samples[index].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer, sampleRate * 2)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            Log.w(TAG, "AudioTrack 初始化失败：${it.message}")
        }.getOrNull() ?: return false

        synchronized(lock) { audioTrack = track }
        val marker = CountDownLatch(1)
        runCatching {
            track.setNotificationMarkerPosition(shortSamples.size)
            track.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(track: AudioTrack?) {
                        marker.countDown()
                    }

                    override fun onPeriodicNotification(track: AudioTrack?) = Unit
                }
            )
        }
        val started = runCatching { track.play() }.isSuccess
        if (!started) {
            releaseTrack()
            return false
        }

        var offset = 0
        val chunk = 2048
        try {
            while (offset < shortSamples.size && isCurrent(token)) {
                val written = track.write(
                    shortSamples,
                    offset,
                    minOf(chunk, shortSamples.size - offset)
                )
                if (written <= 0) {
                    break
                }
                offset += written
            }
            val writtenAll = offset >= shortSamples.size
            if (writtenAll) {
                // 等待播放头走到最后一个采样，避免尾音被 stop 截断。
                val timeoutMs = shortSamples.size * 1000L / sampleRate + 2_000L
                marker.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            return writtenAll && isCurrent(token)
        } catch (t: Throwable) {
            Log.w(TAG, "音频播放异常：${t.message}")
            return false
        } finally {
            releaseTrack()
        }
    }

    private fun releaseTrack() {
        val track = synchronized(lock) {
            audioTrack.also { audioTrack = null }
        } ?: return
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.stop() }
        runCatching { track.release() }
    }

    private fun finish(token: Int, spoken: Boolean, onDone: (Boolean) -> Unit) {
        synchronized(lock) {
            if (token != generation) {
                return
            }
        }
        mainHandler.post { onDone(spoken) }
    }

    private fun isCurrent(token: Int): Boolean = synchronized(lock) { token == generation }
}
