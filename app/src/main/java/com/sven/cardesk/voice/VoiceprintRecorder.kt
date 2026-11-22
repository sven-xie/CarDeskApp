package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import com.k2fsa.sherpa.audio.VoiceMicSession
import com.sven.cardesk.core.log.AppLog

/**
 * 声纹录入录音器。
 *
 * 录制约 3 秒 16kHz 单声道音频；录音期间临时静音媒体 / 通知 / 系统音量，
 * 避免视频、音乐、提示音污染声纹。调用方需要在后台线程执行。
 */
object VoiceprintRecorder {

    private const val SAMPLE_RATE = 16_000
    private const val CHUNK_SAMPLES = 1_600

    fun record(context: Context, durationMs: Long = 3_000L): FloatArray? {
        val app = context.applicationContext
        val audioManager = app.getSystemService(AudioManager::class.java)
        val savedVolumes = muteLocalAudio(audioManager)
        var session: VoiceMicSession? = null
        return try {
            val created = VoiceMicSession.create(
                context = app,
                sampleRate = SAMPLE_RATE,
                bufferSamples = CHUNK_SAMPLES,
                mediaActive = false
            ) ?: return null
            session = created
            created.start()
            val targetSamples = (SAMPLE_RATE * durationMs / 1000L).toInt()
            val result = FloatArray(targetSamples)
            val buffer = ShortArray(CHUNK_SAMPLES)
            var offset = 0
            val deadline = SystemClock.elapsedRealtime() + durationMs + 1_500L
            while (offset < targetSamples && SystemClock.elapsedRealtime() < deadline) {
                val read = created.record.read(buffer, 0, buffer.size)
                if (read <= 0) continue
                val count = minOf(read, targetSamples - offset)
                for (index in 0 until count) {
                    result[offset + index] = buffer[index] / 32768.0f
                }
                offset += count
            }
            AppLog.logI("VoiceprintRecorder 录音完成 samples=$offset")
            if (offset >= SAMPLE_RATE / 2) result.copyOf(offset) else null
        } catch (t: Throwable) {
            AppLog.logW("VoiceprintRecorder 录音失败：${t.message}")
            null
        } finally {
            runCatching { session?.release() }
            restoreLocalAudio(audioManager, savedVolumes)
        }
    }

    private fun muteLocalAudio(manager: AudioManager?): Map<Int, Int> {
        if (manager == null) return emptyMap()
        val saved = mutableMapOf<Int, Int>()
        STREAMS.forEach { stream ->
            val volume = runCatching { manager.getStreamVolume(stream) }.getOrDefault(-1)
            if (volume >= 0) {
                saved[stream] = volume
                runCatching { manager.setStreamVolume(stream, 0, 0) }
            }
        }
        return saved
    }

    private fun restoreLocalAudio(manager: AudioManager?, saved: Map<Int, Int>) {
        if (manager == null || saved.isEmpty()) return
        saved.forEach { (stream, volume) ->
            runCatching { manager.setStreamVolume(stream, volume, 0) }
        }
    }

    private val STREAMS = intArrayOf(
        AudioManager.STREAM_MUSIC,
        AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_SYSTEM
    )
}
