package com.sven.cardesk.orderassistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.voice.VoiceAudioState
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 接单助手语音播报。
 *
 * 移植自 CarPhoneExtention 的 `MyMediaTTSHelper`：
 * - 固定文案优先播放打包好的音频（新订单警示 / 上下线失败 / 欢迎语）；
 * - 自定义文案先通过 TTS 合成到缓存文件，再用 MediaPlayer 播放；
 * - 播放时申请音频焦点、临时提高媒体音量，并用 LoudnessEnhancer 增益；
 * - 语音按队列串行播放，新订单警示循环播放，直到主动关闭、开始处理订单或超时。
 */
object MyMediaTTSHelper {

    // 与 CarPhoneExtention CommonConstants 中的车机语音类型保持一致。
    const val TYPE_NEW_ORDER_CLOSE = "0"
    const val TYPE_NEW_ORDER = "1"
    const val TYPE_OFFLINE_ERROR = "2"
    const val TYPE_ONLINE_ERROR = "3"
    const val TYPE_ARRIVE_START_POS = "arrive_start_pos"
    const val TYPE_ARRIVE_END_POS = "arrive_end_pos"

    /** 语音助手（小伴小伴）的播报，与接单助手共用 TTS 引擎但可独立停止。 */
    const val TYPE_ASSISTANT = "assistant"

    /** 语音助手唤醒应答“我在”，直接播放打包音频，不走 TTS 合成。 */
    const val TYPE_ASSISTANT_WAKE = "assistant_wake"

    private const val STREAM_TYPE = AudioManager.STREAM_MUSIC
    private const val QUEUE_GAP_MS = 1_000L
    private const val TTS_TIMEOUT_MS = 8_000L
    private const val NEW_ORDER_ALARM_MAX_MS = 60_000L

    private data class Item(
        val type: String,
        val text: String,
        val volume: Float,
        /** 播报结束回调：true=实际播放完成，false=未播放/合成失败；被 stop 取消时不触发。 */
        val onDone: ((Boolean) -> Unit)? = null
    ) : BaseBean()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Item>()
    private val synthExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrderTTS-Synth").apply { isDaemon = true }
    }
    private val wavExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrderTTS-WavPlayer").apply { isDaemon = true }
    }
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    private var mediaPlayer: MediaPlayer? = null
    private var wavTrack: AudioTrack? = null
    private var enhancer: LoudnessEnhancer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var playingFile: File? = null
    @Volatile
    private var wavPlaybackToken = 0

    private var isPlaying = false
    private var currentType = ""
    private var currentItem: Item? = null
    private var currentVolume = 1f
    private var oldStreamVolume = -1
    private var newOrderAlarmRunnable: Runnable? = null

    private var synthToken = 0
    private var pendingItem: Item? = null
    private var pendingFile: File? = null
    private var pendingUtteranceId: String? = null
    private var synthTimeoutRunnable: Runnable? = null

    /** 初始化 TTS；重复调用无副作用。 */
    fun init(context: Context) {
        val application = context.applicationContext
        mainHandler.post {
            if (appContext != null) {
                // 上一次初始化失败时 tts 会被置空；用户在系统设置里安装语音引擎后，
                // 下一次 speak 可以在这里重新创建，不必重启 App。
                if (tts == null) {
                    tts = TextToSpeech(application) { status -> onTtsInit(status) }
                    AppLog.logI("MyMediaTTSHelper 重新初始化 TTS")
                }
                return@post
            }
            appContext = application
            audioManager = application.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            tts = TextToSpeech(application) { status -> onTtsInit(status) }
            AppLog.logI("MyMediaTTSHelper init")
        }
    }

    /**
     * 播报一条语音。
     *
     * @param type [TYPE_NEW_ORDER] 等语音类型；[TYPE_NEW_ORDER_CLOSE] 表示停止新订单警示。
     * @param text 播报文案；默认按 [type] 取内置文案。
     * @param volume 非警示类语音的播放音量（0f - 1f）。
     */
    fun play(
        type: String,
        text: String = OrderTtsTexts.text(type),
        volume: Float = 1f,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        if (type == TYPE_NEW_ORDER_CLOSE) {
            stopNewOrderAlarm()
            return
        }
        mainHandler.post {
            if (currentType == TYPE_NEW_ORDER && isPlaying) {
                // 新订单警示循环播放期间，不插入其它语音，避免打断警示。
                // 语音助手等带回调的调用方必须收到通知，否则会一直等播报结束。
                AppLog.logI("MyMediaTTSHelper 新订单警示播放中，忽略 type=$type")
                onDone?.invoke(false)
                return@post
            }
            if (text.isBlank() && rawResFor(type, text) == 0) {
                AppLog.logI("MyMediaTTSHelper 跳过空语音 type=$type")
                onDone?.invoke(false)
                return@post
            }
            queue.addLast(Item(type, text, volume.coerceIn(0f, 1f), onDone))
            if (!isPlaying) {
                checkAndPlayNext()
            }
        }
    }

    /** 系统 TTS 是否可用；语音助手在不可用时回退到内置 sherpa 离线 TTS。 */
    fun isTtsReady(): Boolean = ttsReady && tts != null

    /** 当前是否有指定类型的语音正在播放；type 为空时表示任意类型。 */
    fun isTypePlaying(type: String? = null): Boolean =
        isPlaying && (type == null || currentType == type)

    /** 停止新订单警示（只影响新订单语音，其它语音继续排队）。 */
    fun stopNewOrderAlarm() {
        mainHandler.post {
            val removed = queue.removeAll { it.type == TYPE_NEW_ORDER }
            if (currentType == TYPE_NEW_ORDER) {
                AppLog.logI("MyMediaTTSHelper 停止新订单警示")
                stopPlayback(clearQueue = false)
            } else if (removed) {
                AppLog.logI("MyMediaTTSHelper 移除排队中的新订单警示")
            }
        }
    }

    /** 只停止指定类型的语音（例如语音助手），不影响接单助手的新订单警示。 */
    fun stop(type: String) {
        mainHandler.post {
            queue.removeAll { it.type == type }
            if (currentType == type) {
                AppLog.logI("MyMediaTTSHelper 停止指定类型语音 type=$type")
                stopPlayback(clearQueue = false)
            }
        }
    }

    /** 停止当前播放并清空所有排队语音。 */
    fun stop() {
        mainHandler.post {
            queue.clear()
            synthToken++
            cancelSynthTimeout()
            clearPendingSynth(deleteFile = true)
            stopPlayback(clearQueue = true)
        }
    }

    fun shutdown() {
        stop()
        mainHandler.post {
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady = false
            appContext = null
            audioManager = null
            AppLog.logI("MyMediaTTSHelper shutdown")
        }
    }

    // ---------------------------------------------------------------- TTS 初始化

    private fun onTtsInit(status: Int) {
        mainHandler.post {
            val engine = tts ?: return@post
            if (status != TextToSpeech.SUCCESS) {
                ttsReady = false
                runCatching { tts?.shutdown() }
                tts = null
                AppLog.logW("MyMediaTTSHelper TTS 初始化失败 status=$status，"
                        + "设备可能未安装语音引擎，动态文本将无法播报")
                return@post
            }
            val languageResult = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    mainHandler.post { onSynthDone(utteranceId) }
                }

                @Deprecated("Deprecated in Java", ReplaceWith("Unit"))
                override fun onError(utteranceId: String?) {
                    mainHandler.post { onSynthError(utteranceId) }
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    mainHandler.post { onSynthError(utteranceId) }
                }
            })
            ttsReady = languageResult != TextToSpeech.LANG_MISSING_DATA &&
                    languageResult != TextToSpeech.LANG_NOT_SUPPORTED
            AppLog.logI("MyMediaTTSHelper TTS init success ready=$ttsReady result=$languageResult")
            if (!ttsReady) {
                AppLog.logW("MyMediaTTSHelper 没有可用的中文语音引擎/语音数据，"
                        + "动态文本将无法播报，请在系统设置中安装 TTS 引擎")
            }
        }
    }

    // ---------------------------------------------------------------- 播放队列

    private fun checkAndPlayNext() {
        if (isPlaying) return
        val item = queue.pollFirst() ?: return
        isPlaying = true
        currentItem = item
        playItem(item)
    }

    private fun playItem(item: Item) {
        currentType = item.type
        currentVolume = item.volume
        val rawResId = rawResFor(item.type, item.text)
        AppLog.logW("MyMediaTTSHelper playItem type=${item.type};text=${item.text}")
        if (rawResId != 0) {
            playAudio(item.type, rawResId, null, item.type == TYPE_NEW_ORDER)
            return
        }
        if (item.text.isBlank()) {
            AppLog.logW("MyMediaTTSHelper 跳过空文案 type=${item.type}")
            finishPlayback(false)
            return
        }
        if (!ttsReady) {
            AppLog.logW("MyMediaTTSHelper TTS 未就绪，跳过 type=${item.type}")
            finishPlayback(false)
            return
        }
        synthesize(item)
    }

    private fun rawResFor(type: String, text: String): Int = when (type) {
        TYPE_ASSISTANT_WAKE -> R.raw.xiao_ban_echo_1
        TYPE_NEW_ORDER -> R.raw.robot_order_tts_new_order
        TYPE_ONLINE_ERROR -> R.raw.robot_order_tts_online_error
        TYPE_OFFLINE_ERROR -> R.raw.robot_order_tts_offline_error
        TYPE_ARRIVE_START_POS ->
            if (text == OrderTtsTexts.WELCOME) R.raw.robot_order_tts_welcome else 0

        else -> 0
    }

    // ---------------------------------------------------------------- 合成自定义文案

    private fun synthesize(item: Item) {
        val context = appContext ?: run {
            finishPlayback(false)
            return
        }
        val engine = tts ?: run {
            finishPlayback(false)
            return
        }
        val token = ++synthToken
        val utteranceId = "order_tts_$token"
        val file = File(context.cacheDir, "order_tts_$token.wav")
        runCatching { file.delete() }

        pendingItem = item
        pendingFile = file
        pendingUtteranceId = utteranceId
        scheduleSynthTimeout(token, engine, item)

        synthExecutor.execute {
            val result = runCatching {
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
                }
                engine.synthesizeToFile(item.text, params, file, utteranceId)
            }.onFailure {
                AppLog.logW("MyMediaTTSHelper TTS 合成异常：$it")
            }.getOrDefault(TextToSpeech.ERROR)

            mainHandler.post {
                if (token != synthToken) {
                    runCatching { file.delete() }
                    return@post
                }
                if (result != TextToSpeech.SUCCESS) {
                    AppLog.logW("MyMediaTTSHelper TTS 合成失败 result=$result")
                    cancelSynthTimeout()
                    clearPendingSynth(deleteFile = true)
                    finishPlayback(false)
                }
            }
        }
    }

    private fun scheduleSynthTimeout(token: Int, engine: TextToSpeech, item: Item) {
        cancelSynthTimeout()
        val runnable = Runnable {
            if (token != synthToken) return@Runnable
            AppLog.logW("MyMediaTTSHelper TTS 合成超时 type=${item.type}")
            runCatching { engine.stop() }
            clearPendingSynth(deleteFile = true)
            finishPlayback(false)
        }
        synthTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, TTS_TIMEOUT_MS)
    }

    private fun onSynthDone(utteranceId: String?) {
        if (utteranceId == null || utteranceId != pendingUtteranceId) return
        cancelSynthTimeout()
        val item = pendingItem
        val file = pendingFile
        pendingItem = null
        pendingFile = null
        pendingUtteranceId = null
        if (item == null || file == null || !file.exists()) {
            AppLog.logW("MyMediaTTSHelper TTS 输出文件不存在")
            finishPlayback(false)
            return
        }
        if (file.length() <= 44L) {
            AppLog.logW(
                "MyMediaTTSHelper TTS 输出文件为空或缺少音频数据 length=${file.length()}"
            )
            clearPendingSynth(deleteFile = true)
            finishPlayback(false)
            return
        }
        AppLog.logI(
            "MyMediaTTSHelper TTS 合成完成 file=${file.name} length=${file.length()}"
        )
        val rawResId = rawResFor(item.type, item.text)
        if (rawResId != 0) {
            runCatching { file.delete() }
            playAudio(item.type, rawResId, null, false)
        } else {
            playAudio(item.type, 0, file, false)
        }
    }

    private fun onSynthError(utteranceId: String?) {
        if (utteranceId != null && utteranceId != pendingUtteranceId) return
        if (pendingUtteranceId == null) return
        AppLog.logW("MyMediaTTSHelper TTS 合成错误 utteranceId=$utteranceId")
        cancelSynthTimeout()
        clearPendingSynth(deleteFile = true)
        finishPlayback(false)
    }

    private fun cancelSynthTimeout() {
        synthTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        synthTimeoutRunnable = null
    }

    private fun clearPendingSynth(deleteFile: Boolean) {
        if (deleteFile) {
            pendingFile?.let { runCatching { it.delete() } }
        }
        pendingItem = null
        pendingFile = null
        pendingUtteranceId = null
    }

    // ---------------------------------------------------------------- MediaPlayer 播放

    private fun playAudio(type: String, rawResId: Int, file: File?, isLoop: Boolean) {
        val context = appContext ?: run {
            finishPlayback(false)
            return
        }
        try {
            if (!VoiceAudioState.asrMuting) {
                requestAudioFocus(
                    allowDuck = type == TYPE_ASSISTANT || type == TYPE_ASSISTANT_WAKE
                )
            }
            boostVolume(type)
            releasePlayer()

            if (rawResId == 0 && file != null && !isLoop) {
                val wav = parseWavFile(file)
                if (wav != null && playWavWithAudioTrack(type, wav, file)) {
                    AppLog.logI("MyMediaTTSHelper 播放 type=$type wav=${wav.describe()}")
                    return
                }
                AppLog.logW(
                    "MyMediaTTSHelper TTS 音频无法用 AudioTrack 播放，" +
                            "回退 MediaPlayer file=${file.absolutePath}"
                )
            }
            playWithMediaPlayer(context, type, rawResId, file, isLoop)
        } catch (t: Throwable) {
            AppLog.logW("MyMediaTTSHelper 播放异常：$t")
            finishPlayback(false)
        }
    }

    private fun playWithMediaPlayer(
        context: Context,
        type: String,
        rawResId: Int,
        file: File?,
        isLoop: Boolean
    ) {
        val player = MediaPlayer()
        mediaPlayer = player
        player.setAudioAttributes(audioAttributes)
        if (rawResId != 0) {
            context.resources.openRawResourceFd(rawResId).use { afd ->
                player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            }
        } else if (file != null) {
            playingFile = file
            player.setDataSource(file.absolutePath)
        } else {
            finishPlayback(false)
            return
        }
        player.prepare()
        player.isLooping = isLoop
        if (type == TYPE_NEW_ORDER) {
            player.setVolume(1f, 1f)
        } else {
            player.setVolume(currentVolume, currentVolume)
        }

        // 音量增益：1000 = +10dB，4000 = +40dB。
        val gainMb = if (type == TYPE_NEW_ORDER) 4000 else 1000
        enhancer = LoudnessEnhancer(player.audioSessionId).apply {
            setTargetGain(gainMb)
            enabled = true
        }
        player.setOnCompletionListener { finishPlayback() }
        player.setOnErrorListener { _, what, extra ->
            AppLog.logW("MyMediaTTSHelper 播放错误 what=$what extra=$extra")
            finishPlayback(false)
            true
        }
        player.start()
        AppLog.logI("MyMediaTTSHelper 播放 type=$type loop=$isLoop")
        if (type == TYPE_NEW_ORDER) {
            scheduleNewOrderAlarmTimeout()
        }
    }

    // ---------------------------------------------------------------- TTS WAV -> AudioTrack

    private class WavData(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val encoding: Int,
        val pcm: ByteArray
    ) {
        fun describe(): String =
            "rate=$sampleRate ch=$channels bits=$bitsPerSample pcm=${pcm.size}"
    }

    /**
     * 解析 TTS 输出的 WAV 文件。
     *
     * <p>MediaPlayer 对部分 TTS 引擎生成的 WAV（例如 22.05k/24k 采样率或额外 chunk）
     * prepare 时会抛 {@code IOException: Prepare failed.: status=0x80000000}；
     * 这里直接解析 RIFF/PCM 数据交给 AudioTrack 播放，不再依赖 MediaPlayer 的
     * WAV extractor。</p>
     */
    private fun parseWavFile(file: File): WavData? = runCatching {
        if (!file.isFile) return null
        val bytes = file.readBytes()
        if (bytes.size <= 44) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
            bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
            bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
        ) return null
        var pos = 12
        var format = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataOffset = -1
        var dataSize = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readIntLE(bytes, pos + 4)
            pos += 8
            if (id == "fmt ") {
                if (size < 16 || pos + 16 > bytes.size) return null
                format = readShortLE(bytes, pos)
                channels = readShortLE(bytes, pos + 2)
                sampleRate = readIntLE(bytes, pos + 4)
                bitsPerSample = readShortLE(bytes, pos + 14)
            } else if (id == "data") {
                dataOffset = pos
                val available = bytes.size - pos
                dataSize = if (size <= 0 || size > available) available else size
                break
            }
            val step = size + (size and 1)
            if (step <= 0 || pos + step > bytes.size) break
            pos += step
        }
        if (dataOffset < 0 || dataSize <= 0) return null
        if (format != 1 || (bitsPerSample != 16 && bitsPerSample != 8)) return null
        if (channels !in 1..2 || sampleRate !in 8_000..96_000) return null
        val encoding = if (bitsPerSample == 16) {
            AudioFormat.ENCODING_PCM_16BIT
        } else {
            AudioFormat.ENCODING_PCM_8BIT
        }
        val pcm = bytes.copyOfRange(dataOffset, dataOffset + dataSize)
        if (pcm.isEmpty()) return null
        WavData(sampleRate, channels, bitsPerSample, encoding, pcm)
    }.onFailure {
        AppLog.logW("MyMediaTTSHelper 解析 TTS WAV 失败：${it.message}")
    }.getOrNull()

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
                ((data[offset + 1].toInt() and 0xff) shl 8) or
                ((data[offset + 2].toInt() and 0xff) shl 16) or
                ((data[offset + 3].toInt() and 0xff) shl 24)

    private fun readShortLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
                ((data[offset + 1].toInt() and 0xff) shl 8)

    private fun playWavWithAudioTrack(type: String, wav: WavData, file: File): Boolean {
        val channelMask = if (wav.channels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            wav.sampleRate, channelMask, wav.encoding
        )
        if (minBuffer <= 0) return false
        val bufferSize = maxOf(minBuffer, 4096)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(wav.encoding)
                        .setSampleRate(wav.sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            AppLog.logW("MyMediaTTSHelper AudioTrack 创建失败：${it.message}")
        }.getOrNull() ?: return false
        val played = runCatching { track.play() }.isSuccess
        if (!played) {
            runCatching { track.release() }
            return false
        }
        playingFile = file
        val token = ++wavPlaybackToken
        wavTrack = track
        runCatching { track.setVolume(currentVolume) }
        val gainMb = if (type == TYPE_NEW_ORDER) 4000 else 1000
        enhancer = runCatching {
            LoudnessEnhancer(track.audioSessionId).apply {
                setTargetGain(gainMb)
                enabled = true
            }
        }.onFailure {
            AppLog.logW("MyMediaTTSHelper 响度增益不可用：${it.message}")
        }.getOrNull()
        if (type == TYPE_NEW_ORDER) {
            scheduleNewOrderAlarmTimeout()
        }
        wavExecutor.execute {
            val bytesPerFrame = (wav.bitsPerSample / 8) * wav.channels
            val totalFrames = wav.pcm.size / bytesPerFrame
            var offset = 0
            var ok = true
            while (offset < wav.pcm.size && token == wavPlaybackToken) {
                val chunk = minOf(4096, wav.pcm.size - offset)
                val written = runCatching {
                    track.write(wav.pcm, offset, chunk, AudioTrack.WRITE_BLOCKING)
                }.getOrDefault(-1)
                if (written <= 0) {
                    ok = false
                    break
                }
                offset += written
            }
            if (ok) {
                val durationMs = totalFrames * 1000L / wav.sampleRate.coerceAtLeast(1)
                val deadline = System.currentTimeMillis() + durationMs + 2_000L
                while (token == wavPlaybackToken) {
                    val position = runCatching { track.playbackHeadPosition }
                        .getOrDefault(totalFrames)
                    if (position >= totalFrames) break
                    if (System.currentTimeMillis() >= deadline) {
                        AppLog.logW(
                            "MyMediaTTSHelper AudioTrack 等待播放结束超时 " +
                                    "position=$position frames=$totalFrames"
                        )
                        ok = false
                        break
                    }
                    runCatching { Thread.sleep(20L) }
                }
            }
            if (token != wavPlaybackToken) return@execute
            mainHandler.post {
                if (token != wavPlaybackToken || !isPlaying) return@post
                finishPlayback(ok)
            }
        }
        return true
    }

    private fun finishPlayback(spoken: Boolean = true) {
        cancelNewOrderAlarmTimeout()
        releasePlayer()
        restoreVolume()
        abandonAudioFocus()
        isPlaying = false
        currentType = ""
        val done = currentItem?.onDone
        currentItem = null
        // 先回调（语音助手要立即开麦），再等待队列间隔播放下一段。
        done?.invoke(spoken)
        mainHandler.postDelayed({
            if (!isPlaying) checkAndPlayNext()
        }, QUEUE_GAP_MS)
    }

    private fun stopPlayback(clearQueue: Boolean) {
        cancelNewOrderAlarmTimeout()
        if (clearQueue) queue.clear()
        releasePlayer()
        restoreVolume()
        abandonAudioFocus()
        isPlaying = false
        currentType = ""
        // 主动停止视为取消：不触发 onDone，避免语音助手在取消后继续开麦。
        currentItem = null
        if (!clearQueue && queue.isNotEmpty()) {
            mainHandler.postDelayed({
                if (!isPlaying) checkAndPlayNext()
            }, QUEUE_GAP_MS)
        }
    }

    private fun releasePlayer() {
        wavPlaybackToken++
        val track = wavTrack
        wavTrack = null
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
        runCatching { enhancer?.release() }
        enhancer = null
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            runCatching { player.setOnCompletionListener(null) }
            runCatching { player.setOnErrorListener(null) }
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        playingFile?.let { runCatching { it.delete() } }
        playingFile = null
    }

    // ---------------------------------------------------------------- 音频焦点 / 音量

    private fun requestAudioFocus(allowDuck: Boolean = false) {
        val manager = audioManager ?: return
        abandonAudioFocus()
        val request = AudioFocusRequest
            .Builder(
                if (allowDuck) {
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                } else {
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                }
            )
            .setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener { }
            .build()
        runCatching { manager.requestAudioFocus(request) }
        focusRequest = request
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        focusRequest?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    private fun boostVolume(type: String) {
        // 语音识别期间本机音频被强制静音；此时不要提升 / 记录音量，
        // 由 VoiceAssistantService 在识别结束后统一恢复。
        if (VoiceAudioState.asrMuting) {
            oldStreamVolume = -1
            return
        }
        val manager = audioManager ?: return
        if (oldStreamVolume < 0) {
            oldStreamVolume = manager.getStreamVolume(STREAM_TYPE)
        }
        if (oldStreamVolume < 0) return
        val max = manager.getStreamMaxVolume(STREAM_TYPE)
        val target = if (type == TYPE_NEW_ORDER) {
            max
        } else {
            (max * 0.55f).toInt().coerceAtLeast(oldStreamVolume)
        }
        runCatching { manager.setStreamVolume(STREAM_TYPE, target, 0) }
        AppLog.logI("MyMediaTTSHelper 音量调整 type=$type volume=$target old=$oldStreamVolume")
    }

    private fun restoreVolume() {
        // ASR 静音期间不能恢复音量，否则会把 ASR 正在屏蔽的媒体声重新放出来。
        if (VoiceAudioState.asrMuting) {
            oldStreamVolume = -1
            return
        }
        val manager = audioManager ?: return
        if (oldStreamVolume < 0) return
        runCatching { manager.setStreamVolume(STREAM_TYPE, oldStreamVolume, 0) }
        AppLog.logI("MyMediaTTSHelper 音量恢复 volume=$oldStreamVolume")
        oldStreamVolume = -1
    }

    private fun scheduleNewOrderAlarmTimeout() {
        cancelNewOrderAlarmTimeout()
        val runnable = Runnable {
            newOrderAlarmRunnable = null
            if (currentType == TYPE_NEW_ORDER) {
                AppLog.logI("MyMediaTTSHelper 新订单警示超时停止")
                stopPlayback(clearQueue = false)
            }
        }
        newOrderAlarmRunnable = runnable
        mainHandler.postDelayed(runnable, NEW_ORDER_ALARM_MAX_MS)
    }

    private fun cancelNewOrderAlarmTimeout() {
        newOrderAlarmRunnable?.let { mainHandler.removeCallbacks(it) }
        newOrderAlarmRunnable = null
    }
}

/** 与 CarPhoneExtention `CommonUtil.getRobotOrderTTSText` 对齐的内置文案。 */
object OrderTtsTexts {

    const val NEW_ORDER = "老板老板！快醒醒！您有新订单来了！"
    const val OFFLINE_ERROR = "自动收车失败，请前往手动收车"
    const val ONLINE_ERROR = "自动出车失败，请前往手动出车"
    const val WELCOME = "欢迎您乘坐，为了您的安全，请系好安全带"
    const val ARRIVE_END =
        "您好，您的行程即将到达目的地，请收拾好随身物品，请先观察后方确认没问题再开车门下车，麻烦顺手给个好评"

    fun text(type: String): String = when (type) {
        MyMediaTTSHelper.TYPE_NEW_ORDER -> NEW_ORDER
        MyMediaTTSHelper.TYPE_OFFLINE_ERROR -> OFFLINE_ERROR
        MyMediaTTSHelper.TYPE_ONLINE_ERROR -> ONLINE_ERROR
        MyMediaTTSHelper.TYPE_ARRIVE_START_POS -> WELCOME
        MyMediaTTSHelper.TYPE_ARRIVE_END_POS -> ARRIVE_END
        else -> ""
    }
}
