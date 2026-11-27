package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sven.cardesk.voice.tts.TtsPackageDownloadService
import com.sven.cardesk.voice.tts.TtsPackageRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * 仅 debug 包：从本机文件安装离线语音包，方便在没有 OSS / 服务端时验证下载链路之后的流程。
 *
 * ```
 * adb push tts-zh-16k-2026.11.27.zip \
 *   /sdcard/Android/data/com.sven.cardesk/files/tts-zh.zip
 * adb shell am broadcast --receiver-foreground -p com.sven.cardesk \
 *   -a com.sven.cardesk.DEBUG_TTS_PACKAGE \
 *   --es path /sdcard/Android/data/com.sven.cardesk/files/tts-zh.zip \
 *   --es version 2026.11.27
 * ```
 */
class TtsPackageDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        if (intent.action == ACTION_DOWNLOAD) {
            Log.i(TAG, "通过广播启动语音包下载服务")
            TtsPackageDownloadService.start(appContext)
            return
        }
        val path = intent.getStringExtra("path")
            ?: File(appContext.getExternalFilesDir(null), "tts-zh.zip").absolutePath
        val version = intent.getStringExtra("version") ?: "debug"
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                Log.i(TAG, "开始安装本地语音包 path=$path version=$version")
                TtsPackageRepository.installFromZip(appContext, File(path), version)
                Log.i(TAG, "本地语音包安装完成 version=$version")
            } catch (error: Exception) {
                Log.e(TAG, "本地语音包安装失败：${error.message}", error)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "TtsPackageDebug"
        const val ACTION_DOWNLOAD = "com.sven.cardesk.DEBUG_TTS_PACKAGE_DOWNLOAD"
    }
}
