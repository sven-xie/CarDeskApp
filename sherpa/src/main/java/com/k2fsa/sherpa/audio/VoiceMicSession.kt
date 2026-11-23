package com.k2fsa.sherpa.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log

/**
 * 语音采集会话：统一 KWS / ASR 的录音参数，并尽量启用系统回声消除。
 *
 * 视频、音乐从扬声器播放时，麦克风会同时录到播放声音，导致：
 * - 背景声掩蔽唤醒词，唤醒率下降；
 * - 唤醒后 ASR 把视频 / 音乐里的人声当成用户指令。
 *
 * 处理策略：
 * - 媒体播放中优先使用 VOICE_COMMUNICATION 音源，触发系统 AEC 上行回声消除；
 * - 再显式挂载 AcousticEchoCanceler / NoiseSuppressor / AutomaticGainControl；
 * - 没有媒体播放时继续使用 VOICE_RECOGNITION，保持远场唤醒灵敏度。
 *
 * 所有音效都是 best-effort：设备不支持时自动跳过，不影响正常录音。
 */
class VoiceMicSession private constructor(
    val record: AudioRecord,
    private val effects: MutableList<AudioEffect>,
    val mediaActive: Boolean,
    val source: Int
) {

    fun start() {
        record.startRecording()
        // 少数设备必须在录音启动后才能挂载输入音效，这里补一次尝试。
        synchronized(effects) {
            if (effects.isEmpty()) {
                val lateEffects = attachEffects(record.audioSessionId, mediaActive)
                if (lateEffects.isNotEmpty()) {
                    effects.addAll(lateEffects)
                    Log.i(TAG, "录音启动后补充音效 effects=${lateEffects.size}")
                }
            }
        }
    }

    /** 当前采集会话是否真正启用了 AEC。 */
    fun hasAec(): Boolean = synchronized(effects) {
        effects.any { it is AcousticEchoCanceler }
    }

    fun release() {
        val snapshot = synchronized(effects) { effects.toList() }
        snapshot.forEach { effect ->
            runCatching { effect.enabled = false }
            runCatching { effect.release() }
        }
        runCatching { record.stop() }
        runCatching { record.release() }
    }

    companion object {

        private const val TAG = "VoiceMicSession"

        const val SAMPLE_RATE = 16_000
        private const val DEFAULT_BUFFER_SAMPLES = 1_600

        /**
         * 创建录音会话。设备不支持 VOICE_COMMUNICATION 或 AEC 时会自动降级，
         * 调用方只需要判断返回值是否为 null。
         */
        fun create(
            context: Context,
            sampleRate: Int = SAMPLE_RATE,
            bufferSamples: Int = DEFAULT_BUFFER_SAMPLES,
            mediaActive: Boolean = isMediaActive(context)
        ): VoiceMicSession? {
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) {
                Log.w(TAG, "无效的最小缓冲区大小：$minBuffer")
                return null
            }
            // 预留约 800ms 的硬件缓冲：KWS 线程以后台优先级运行，短暂被调度延迟时
            // 不会因为缓冲不足丢音（丢音会直接降低唤醒率）。读取按块返回，不增加延迟。
            val bufferBytes = maxOf(minBuffer * 2, bufferSamples * 2 * 4)
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            // 媒体播放时优先走通话录音通道，系统才会使用扬声器信号做回声参考。
            val sources = if (mediaActive) {
                intArrayOf(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
                )
            } else {
                intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.MIC
                )
            }

            for (source in sources) {
                val record = runCatching {
                    AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufferBytes)
                        .build()
                }.onFailure {
                    Log.w(TAG, "创建 AudioRecord 失败 source=${sourceName(source)}：${it.message}")
                }.getOrNull() ?: continue
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { record.release() }
                    continue
                }
                val effects = attachEffects(record.audioSessionId, mediaActive)
                Log.i(
                    TAG,
                    "录音初始化 source=${sourceName(source)} mediaActive=$mediaActive " +
                            "effects=${effects.size}"
                )
                return VoiceMicSession(record, effects, mediaActive, source)
            }
            return null
        }

        /**
         * 当前是否有媒体（视频 / 音乐）正在通过本机扬声器播放且不是静音。
         *
         * 蓝牙耳机 / 有线耳机播放时，麦克风通常听不到媒体声，不需要切到通话回音消除通道，
         * 否则反而会降低远场唤醒灵敏度。因此只有“外放且非静音”才返回 true。
         */
        fun isMediaActive(context: Context): Boolean = runCatching {
            val manager = context.getSystemService(AudioManager::class.java) ?: return@runCatching false
            if (!manager.isMusicActive) return@runCatching false
            if (manager.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0) return@runCatching false
            if (isExternalAudioRoute(manager)) return@runCatching false
            true
        }.getOrDefault(false)

        @Suppress("DEPRECATION")
        private fun isExternalAudioRoute(manager: AudioManager): Boolean =
            manager.isBluetoothA2dpOn || manager.isWiredHeadsetOn

        private fun attachEffects(sessionId: Int, enableAec: Boolean): MutableList<AudioEffect> {
            if (sessionId <= 0) return mutableListOf()
            Log.i(
                TAG,
                "音效可用性 AEC=${AcousticEchoCanceler.isAvailable()} " +
                        "enableAec=$enableAec NS=${NoiseSuppressor.isAvailable()} " +
                        "AGC=${AutomaticGainControl.isAvailable()} sessionId=$sessionId"
            )
            val effects = mutableListOf<AudioEffect>()
            // 没有本机外放（普通远场唤醒）时不需要回声消除：AEC 是输入音效里最耗
            // DSP / CPU 的一个，常驻监听关闭它能明显降低功耗，也避免削弱远场人声。
            // NS / AGC 与回声无关，继续启用。
            if (enableAec && AcousticEchoCanceler.isAvailable()) {
                runCatching { AcousticEchoCanceler.create(sessionId) }
                    .onFailure { Log.w(TAG, "AEC 创建失败：${it.message}") }
                    .getOrNull()
                    ?.let(::enableEffect)
                    ?.let(effects::add)
            }
            if (NoiseSuppressor.isAvailable()) {
                runCatching { NoiseSuppressor.create(sessionId) }
                    .onFailure { Log.w(TAG, "降噪创建失败：${it.message}") }
                    .getOrNull()
                    ?.let(::enableEffect)
                    ?.let(effects::add)
            }
            if (AutomaticGainControl.isAvailable()) {
                runCatching { AutomaticGainControl.create(sessionId) }
                    .onFailure { Log.w(TAG, "AGC 创建失败：${it.message}") }
                    .getOrNull()
                    ?.let(::enableEffect)
                    ?.let(effects::add)
            }
            return effects
        }

        private fun enableEffect(effect: AudioEffect): AudioEffect? = runCatching {
            effect.enabled = true
            effect
        }.onFailure {
            Log.w(TAG, "音效启用失败：${it.message}")
            runCatching { effect.release() }
        }.getOrNull()

        private fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            MediaRecorder.AudioSource.MIC -> "MIC"
            else -> source.toString()
        }
    }
}
