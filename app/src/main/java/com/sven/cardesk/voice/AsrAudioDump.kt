package com.sven.cardesk.voice

import android.content.Context
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * 仅 debug 包：把华为 SDK 准备上传的原始音频（16kHz / 16bit / 单声道 PCM）
 * 落盘，用于排查“录音正常但云端识别不出来”的问题。
 *
 * 文件位置：`/sdcard/Android/data/com.sven.cardesk/files/debug/asr-*.pcm`
 * 每个 VAD 音频块的能量写入同名 `.csv`，方便对齐时间轴。
 *
 * 正式包不会产生任何文件。
 */
object AsrAudioDump {

    private const val DIR_NAME = "debug"
    private const val SAMPLE_RATE = 16_000

    private var output: FileOutputStream? = null
    private var energyFile: FileOutputStream? = null
    private var blockIndex = 0
    private var byteCount = 0
    private var currentFile: File? = null

    @Synchronized
    fun start(context: Context) {
        if (!BuildConfig.DEBUG) return
        stop()
        runCatching {
            val dir = File(context.getExternalFilesDir(null), DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            val stamp = System.currentTimeMillis()
            val pcm = File(dir, "asr-$stamp.pcm")
            val csv = File(dir, "asr-$stamp.csv")
            output = FileOutputStream(pcm)
            energyFile = FileOutputStream(csv).apply {
                write("block,bytes,energy,ms\n".toByteArray())
            }
            currentFile = pcm
            blockIndex = 0
            byteCount = 0
            AppLog.logI("AsrAudioDump 开始录音 dump：${pcm.absolutePath}")
        }.onFailure {
            AppLog.logW("AsrAudioDump 初始化失败：${it.message}")
            stop()
        }
    }

    @Synchronized
    fun write(data: ByteArray?, energy: Float) {
        val stream = output ?: return
        if (data == null || data.isEmpty()) return
        runCatching {
            stream.write(data)
            stream.flush()
            blockIndex++
            byteCount += data.size
            val ms = byteCount * 1000L / (SAMPLE_RATE * 2)
            energyFile?.write("$blockIndex,${data.size},$energy,$ms\n".toByteArray())
            energyFile?.flush()
        }.onFailure {
            AppLog.logW("AsrAudioDump 写入失败：${it.message}")
            stop()
        }
    }

    @Synchronized
    fun stop() {
        val stream = output ?: return
        output = null
        runCatching { stream.close() }
        runCatching { energyFile?.close() }
        energyFile = null
        val file = currentFile
        currentFile = null
        if (file != null) {
            val ms = byteCount * 1000L / (SAMPLE_RATE * 2)
            AppLog.logI(
                "AsrAudioDump dump 结束：${file.absolutePath} bytes=$byteCount 时长=${ms}ms"
            )
        }
    }
}
