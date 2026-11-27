package com.k2fsa.sherpa.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.VersionInfo
import java.io.File
import java.util.concurrent.Executors

/**
 * 内置离线 TTS（sherpa-onnx + Matcha-TTS 中英女声 16kHz）。
 *
 * - 模型不再打进 APK，由 App 下载到应用私有目录后通过 [init] 传入目录；
 * - 目录内需要：`model-steps-3.onnx`、`vocos-16khz-univ.onnx`、`lexicon.txt`、
 *   `tokens.txt`、`espeak-ng-data/` 与三份规则 FST（见语音包 manifest）；
 * - 标准普通话、播音式吐字，支持中英混读（“播放 Taylor Swift 的 Love Story”）；
 * - 合成结果直接写入 AudioTrack 播放，不生成临时音频文件；
 * - 模型加载、合成都在独立线程，回调回到主线程；
 * - [stop] 会丢弃当前轮次并释放 AudioTrack，被取消的轮次不会回调。
 */
object SherpaOfflineTts {

    private const val TAG = "SherpaOfflineTts"
    private const val ACOUSTIC_MODEL_FILE = "model-steps-3.onnx"
    private const val VOCODER_FILE = "vocos-16khz-univ.onnx"
    private const val LEXICON_FILE = "lexicon.txt"
    private const val TOKENS_FILE = "tokens.txt"
    private const val ESPEAK_MARKER = "espeak-ng-data/phontab"
    private const val RULE_FSTS = "phone-zh.fst,date-zh.fst,number-zh.fst"
    private const val NUM_THREADS = 2

    /** 逐句合成时的断句标点。 */
    private const val SPEECH_BREAKS = "，。！？；：、\n"

    /** 单句最大字符数，超长时强制切开，控制首次开口延迟。 */
    private const val MAX_CHUNK_CHARS = 48

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SherpaTTS").apply { isDaemon = true }
    }
    private val lock = Any()

    private var tts: OfflineTts? = null

    /** 当前引擎实际加载的模型目录，用于语音包更新后自动重建。 */
    private var loadedDir: String? = null
    private var initFailed = false
    private var generation = 0
    private var audioTrack: AudioTrack? = null
    private var enhancer: LoudnessEnhancer? = null
    private var oldStreamVolume = -1
    private var appContext: Context? = null
    private var modelDir: String? = null

    /**
     * 预热模型；重复调用无副作用。
     *
     * @param modelDir 语音包解压目录；为空表示语音包未下载，此时不加载模型，
     *                 [speak] 直接回调 false。
     */
    fun init(context: Context, modelDir: File?) {
        appContext = context.applicationContext
        val path = modelDir?.absolutePath
        val changed = synchronized(lock) {
            val changed = path != this.modelDir
            this.modelDir = path
            changed
        }
        if (path == null) {
            Log.i(TAG, "语音包未安装，跳过离线 TTS 预热")
            // 语音包被删除时释放已加载的旧模型，避免继续占用内存。
            if (changed) {
                executor.execute { releaseEngine() }
            }
            return
        }
        executor.execute {
            if (changed) {
                releaseEngine()
            }
            runCatching { ensureEngine(path) }
                .onFailure { Log.w(TAG, "离线 TTS 预热失败：${it.message}") }
        }
    }

    /**
     * 播报文本。
     *
     * @param onDone 主线程回调；true=完整播放，false=语音包未安装 / 模型 / 合成 / 播放失败或文本为空。
     *               被 [stop] 取消时不回调。
     */
    fun speak(context: Context, text: String, onDone: (Boolean) -> Unit) {
        appContext = context.applicationContext
        val content = text.trim()
        if (content.isEmpty()) {
            mainHandler.post { onDone(false) }
            return
        }
        val dir = synchronized(lock) { modelDir }
        if (dir.isNullOrEmpty()) {
            Log.w(TAG, "语音包未安装，无法离线播报")
            mainHandler.post { onDone(false) }
            return
        }
        val token = synchronized(lock) {
            generation++
            generation
        }
        releaseTrack()
        executor.execute {
            val engine = ensureEngine(dir)
            if (engine == null) {
                finish(token, false, onDone)
                return@execute
            }
            val sampleRate = engine.sampleRate()
            if (sampleRate <= 0) {
                Log.w(TAG, "无效采样率 sampleRate=$sampleRate")
                finish(token, false, onDone)
                return@execute
            }
            val track = createTrack(appContext ?: return@execute, sampleRate)
            if (track == null) {
                finish(token, false, onDone)
                return@execute
            }
            synchronized(lock) { audioTrack = track }
            if (!isCurrent(token)) {
                releaseTrack()
                return@execute
            }
            val startedAt = System.currentTimeMillis()
            var firstChunkAt = 0L
            var framesWritten = 0L
            val chunks = splitForSpeech(content)
            for (chunk in chunks) {
                if (!isCurrent(token)) break
                val audio = runCatching { engine.generate(chunk) }
                    .onFailure { Log.w(TAG, "离线 TTS 合成失败：${it.message}") }
                    .getOrNull()
                if (audio == null || audio.samples.isEmpty()) {
                    continue
                }
                if (firstChunkAt == 0L) {
                    firstChunkAt = System.currentTimeMillis()
                    Log.i(
                        TAG,
                        "离线 TTS 首段音频就绪 cost=${firstChunkAt - startedAt}ms " +
                                "chars=${chunk.length} samples=${audio.samples.size} " +
                                "sampleRate=$sampleRate"
                    )
                }
                framesWritten += writeSamples(track, audio.samples, token)
            }
            if (framesWritten <= 0L) {
                releaseTrack()
                finish(token, false, onDone)
                return@execute
            }
            Log.i(
                TAG,
                "离线 TTS 音频写入完成 cost=${System.currentTimeMillis() - startedAt}ms " +
                        "chunks=${chunks.size} frames=$framesWritten sampleRate=$sampleRate"
            )
            val played = awaitPlayback(track, framesWritten, sampleRate, token)
            releaseTrack()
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

    /** 服务销毁时释放模型。下次 [init] / [speak] 会重新加载。 */
    fun release() {
        stop()
        executor.execute { releaseEngine() }
    }

    /** 语音包更新 / 删除后调用：释放旧目录的模型，下次使用新目录重新加载。 */
    fun onPackageChanged() {
        stop()
        executor.execute { releaseEngine() }
    }

    private fun releaseEngine() {
        synchronized(lock) {
            tts?.let { runCatching { it.release() } }
            tts = null
            loadedDir = null
            initFailed = false
        }
    }

    private fun ensureEngine(dir: String): OfflineTts? {
        synchronized(lock) {
            tts?.let { if (loadedDir == dir) return it }
            initFailed = false
            val missing = requiredFiles(dir).firstOrNull { !it.exists() }
            if (missing != null) {
                Log.w(TAG, "语音包缺少文件：${missing.absolutePath}")
                return null
            }
            Log.i(TAG, "sherpa-onnx version=${VersionInfo.version} git=${VersionInfo.gitSha1}")
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    matcha = OfflineTtsMatchaModelConfig(
                        acousticModel = File(dir, ACOUSTIC_MODEL_FILE).absolutePath,
                        vocoder = File(dir, VOCODER_FILE).absolutePath,
                        // 中文与常用英文词由 lexicon 覆盖；未登录词交给 espeak-ng 前端。
                        lexicon = File(dir, LEXICON_FILE).absolutePath,
                        tokens = File(dir, TOKENS_FILE).absolutePath,
                        dataDir = File(dir, "espeak-ng-data").absolutePath,
                        dictDir = "",
                        noiseScale = 1.0f,
                        lengthScale = 1.0f
                    ),
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu"
                ),
                ruleFsts = RULE_FSTS.split(',')
                    .joinToString(",") { File(dir, it).absolutePath },
                maxNumSentences = 1,
                silenceScale = 0.2f
            )
            // 语音包是应用私有目录里的真实文件，传 null 让 sherpa 走 newFromFile。
            val created = runCatching { OfflineTts(config = config) }
                .onFailure { Log.e(TAG, "加载离线 TTS 模型失败", it) }
                .getOrNull()
            if (created == null) {
                initFailed = true
                return null
            }
            tts?.let { runCatching { it.release() } }
            tts = created
            loadedDir = dir
            Log.i(
                TAG,
                "离线 TTS 模型加载完成 dir=$dir sampleRate=${created.sampleRate()} " +
                        "speakers=${created.numSpeakers()}"
            )
            return created
        }
    }

    private fun requiredFiles(dir: String): List<File> = listOf(
        File(dir, ACOUSTIC_MODEL_FILE),
        File(dir, VOCODER_FILE),
        File(dir, LEXICON_FILE),
        File(dir, TOKENS_FILE),
        File(dir, ESPEAK_MARKER)
    )

    private fun createTrack(context: Context, sampleRate: Int): AudioTrack? {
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
                        // 与“我在”及接单助手保持一致：走媒体流，便于统一提升音量。
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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
        }.getOrNull() ?: return null

        val started = runCatching { track.play() }.isSuccess
        if (!started) {
            Log.w(TAG, "AudioTrack 启动失败")
            runCatching { track.release() }
            return null
        }
        boostVolume(context)
        attachEnhancer(track)
        return track
    }

    /** 与“我在”及接单助手相同的音量处理：临时把媒体音量提升到至少 55%。 */
    private fun boostVolume(context: Context) {
        val manager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull() ?: return
        if (oldStreamVolume < 0) {
            oldStreamVolume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }
        if (oldStreamVolume < 0) return
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (max * 0.55f).toInt().coerceAtLeast(oldStreamVolume)
        runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        Log.i(TAG, "离线 TTS 音量调整 volume=$target old=$oldStreamVolume")
    }

    /** +10dB 响度增益，与“我在”音频的 LoudnessEnhancer 参数一致。 */
    private fun attachEnhancer(track: AudioTrack) {
        val effect = runCatching {
            LoudnessEnhancer(track.audioSessionId).apply {
                setTargetGain(1000)
                enabled = true
            }
        }.onFailure {
            Log.w(TAG, "离线 TTS 响度增益不可用：${it.message}")
        }.getOrNull() ?: return
        synchronized(lock) {
            runCatching { enhancer?.release() }
            enhancer = effect
        }
    }

    private fun restoreVolume() {
        if (oldStreamVolume < 0) return
        val manager = runCatching {
            appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
        if (manager != null) {
            runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, oldStreamVolume, 0) }
            Log.i(TAG, "离线 TTS 音量恢复 volume=$oldStreamVolume")
        }
        oldStreamVolume = -1
    }

    /**
     * 按中文标点把文本切成短句。
     *
     * 每次只合成一句，第一句合成完就能开始播放，后面的句子在播放期间继续合成，
     * 避免长回复必须整段合成完才开口。单句超过 [MAX_CHUNK_CHARS] 时强制截断，
     * 防止一句话过长导致首次开口延迟过大。
     */
    private fun splitForSpeech(text: String): List<String> {
        val result = ArrayList<String>()
        val builder = StringBuilder()
        for (ch in text) {
            builder.append(ch)
            if (ch in SPEECH_BREAKS || builder.length >= MAX_CHUNK_CHARS) {
                val piece = builder.toString().trim()
                if (piece.isNotEmpty()) {
                    result.add(piece)
                }
                builder.setLength(0)
            }
        }
        val tail = builder.toString().trim()
        if (tail.isNotEmpty()) {
            result.add(tail)
        }
        return if (result.isEmpty()) listOf(text) else result
    }

    /** 把合成出的一段采样写入 AudioTrack，返回实际写入的采样数。 */
    private fun writeSamples(track: AudioTrack, samples: FloatArray, token: Int): Long {
        if (samples.isEmpty()) return 0L
        val shorts = ShortArray(samples.size) { index ->
            (samples[index].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        var offset = 0
        while (offset < shorts.size && isCurrent(token)) {
            val written = runCatching {
                track.write(shorts, offset, shorts.size - offset)
            }.getOrDefault(-1)
            if (written <= 0) {
                break
            }
            offset += written
        }
        return offset.toLong()
    }

    /** 等待播放头把已写入的采样播完，避免尾音被 stop 截断。 */
    private fun awaitPlayback(
        track: AudioTrack,
        framesWritten: Long,
        sampleRate: Int,
        token: Int
    ): Boolean {
        if (sampleRate <= 0 || framesWritten <= 0L) return false
        val durationMs = framesWritten * 1000L / sampleRate
        val deadline = System.currentTimeMillis() + durationMs + 2_000L
        while (isCurrent(token)) {
            val position = runCatching { track.playbackHeadPosition.toLong() }
                .getOrDefault(framesWritten)
            if (position >= framesWritten) {
                return true
            }
            if (System.currentTimeMillis() >= deadline) {
                Log.w(TAG, "等待播放结束超时 position=$position frames=$framesWritten")
                return false
            }
            runCatching { Thread.sleep(20L) }
        }
        return false
    }

    private fun releaseTrack() {
        val (track, effect) = synchronized(lock) {
            val currentTrack = audioTrack
            val currentEffect = enhancer
            audioTrack = null
            enhancer = null
            currentTrack to currentEffect
        }
        runCatching { effect?.enabled = false }
        runCatching { effect?.release() }
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
        restoreVolume()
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
