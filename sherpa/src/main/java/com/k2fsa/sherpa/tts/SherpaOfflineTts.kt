package com.k2fsa.sherpa.tts

import android.content.Context
import android.content.res.AssetManager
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
 * 内置离线 TTS（sherpa-onnx + Matcha-TTS 中英女声，16kHz）。
 *
 * - 模型放在 `sherpa/src/main/assets/tts-zh`：Matcha 声学模型 + vocos 声码器，
 *   lexicon 覆盖中文与常用英文单词，espeak-ng-data 兜底未登录词的音素转换；
 * - 标准普通话、播音式吐字，支持中英混读（“播放 Taylor Swift 的 Love Story”），
 *   不再有 Piper 华言模型的方言口音；
 * - 合成结果直接写入 AudioTrack 播放，不生成临时音频文件；
 * - 模型加载、合成都在独立线程，回调回到主线程；
 * - [stop] 会丢弃当前轮次并释放 AudioTrack，被取消的轮次不会回调。
 */
object SherpaOfflineTts {

    private const val TAG = "SherpaOfflineTts"
    private const val MODEL_DIR = "tts-zh"
    private const val ACOUSTIC_MODEL_FILE = "model-steps-3.onnx"
    private const val VOCODER_FILE = "vocos-16khz-univ.onnx"
    private const val LEXICON_FILE = "lexicon.txt"
    private const val TOKENS_FILE = "tokens.txt"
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
    private var initFailed = false
    private var generation = 0
    private var audioTrack: AudioTrack? = null
    private var enhancer: LoudnessEnhancer? = null
    private var oldStreamVolume = -1
    private var appContext: Context? = null

    /** 预热模型；重复调用无副作用。 */
    fun init(context: Context) {
        val appContext = context.applicationContext
        this.appContext = appContext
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
        this.appContext = appContext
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
            val sampleRate = engine.sampleRate()
            if (sampleRate <= 0) {
                Log.w(TAG, "无效采样率 sampleRate=$sampleRate")
                finish(token, false, onDone)
                return@execute
            }
            val track = createTrack(appContext, sampleRate)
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
            Log.i(TAG, "sherpa-onnx version=${VersionInfo.version} git=${VersionInfo.gitSha1}")
            // espeak 音素模型要求 dataDir 是真实文件路径，Android 上需先把
            // assets 里的 espeak-ng-data 复制到应用私有目录。
            val dataDir = copyEspeakData(context)
            if (dataDir.isNullOrEmpty()) {
                Log.e(TAG, "espeak-ng-data 复制失败，无法加载 Matcha 模型")
                initFailed = true
                return null
            }
            val config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    matcha = OfflineTtsMatchaModelConfig(
                        acousticModel = "$MODEL_DIR/$ACOUSTIC_MODEL_FILE",
                        vocoder = "$MODEL_DIR/$VOCODER_FILE",
                        // 中文与常用英文词由 lexicon 覆盖；未登录词交给 espeak-ng 前端。
                        lexicon = "$MODEL_DIR/$LEXICON_FILE",
                        tokens = "$MODEL_DIR/$TOKENS_FILE",
                        dataDir = dataDir,
                        dictDir = "",
                        noiseScale = 1.0f,
                        lengthScale = 1.0f
                    ),
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu"
                ),
                ruleFsts = "$MODEL_DIR/phone-zh.fst,$MODEL_DIR/date-zh.fst,$MODEL_DIR/number-zh.fst",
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

    /**
     * 把 assets 里的 espeak-ng-data 复制到应用私有目录。
     *
     * espeak 只接受真实文件路径，不能直接读 asset。首次启动复制一次，
     * 之后通过 phontab 标记判断已就绪，避免重复 IO。
     */
    private fun copyEspeakData(context: Context): String? {
        val root = File(context.filesDir, "$MODEL_DIR/espeak-ng-data")
        val marker = File(root, "phontab")
        if (marker.exists() && marker.length() > 0L) {
            return root.absolutePath
        }
        return runCatching {
            root.deleteRecursively()
            copyAssetDir(context.assets, "$MODEL_DIR/espeak-ng-data", root)
            root.absolutePath
        }.onFailure {
            Log.e(TAG, "复制 espeak-ng-data 失败", it)
        }.getOrNull()
    }

    private fun copyAssetDir(assets: AssetManager, assetPath: String, dest: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        dest.mkdirs()
        for (child in children) {
            copyAssetDir(assets, "$assetPath/$child", File(dest, child))
        }
    }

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
