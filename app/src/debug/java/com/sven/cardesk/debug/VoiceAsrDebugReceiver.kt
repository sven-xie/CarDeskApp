package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.location.CityResolver
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.voice.VoiceAssistantService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 仅 debug 包：不带唤醒词、不用真人说话，直接驱动一轮在线语音识别。
 *
 * - `DEBUG_VOICE_ASR`：直接开一轮指令识别（可带 `nomute` 控制是否跳过识别期间静音）
 * - `DEBUG_VOICE_PLAY`：在闹钟通道播放一段 wav，作为“外部音源”送进麦克风
 * - `DEBUG_VOICE_STOP`：停止播放 / 结束识别
 *
 * 例：
 * ```
 * adb shell am broadcast -a com.sven.cardesk.DEBUG_VOICE_PLAY \
 *   --es path /sdcard/Android/data/com.sven.cardesk/files/debug/say.wav -p com.sven.cardesk
 * adb shell am broadcast -a com.sven.cardesk.DEBUG_VOICE_ASR --ei nomute 1 -p com.sven.cardesk
 * ```
 */
class VoiceAsrDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_ASR -> startAsr(context, intent)
            ACTION_PLAY -> play(context, intent)
            ACTION_STOP -> {
                stopPlayback()
                VoiceAssistantService.debugStop(context)
            }

            ACTION_CITY -> resolveCity(context)

            else -> Unit
        }
    }

    private fun startAsr(context: Context, intent: Intent) {
        val noMute = intent.getIntExtra(EXTRA_NO_MUTE, -1)
        if (noMute >= 0) {
            context.getSharedPreferences(DEBUG_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(VoiceAssistantService.DEBUG_NO_MUTE_KEY, noMute == 1)
                .putLong(
                    VoiceAssistantService.DEBUG_NO_MUTE_AT_KEY,
                    android.os.SystemClock.elapsedRealtime()
                )
                .apply()
            AppLog.logI("VoiceAsrDebugReceiver 设置识别期间不静音=$noMute")
        }
        AppLog.logI("VoiceAsrDebugReceiver 直接开始一轮在线识别")
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, VoiceAssistantService::class.java)
                    .setAction(VoiceAssistantService.ACTION_DEBUG_ASR)
            )
        }.onFailure { AppLog.logW("VoiceAsrDebugReceiver 启动识别失败：${it.message}") }
    }

    private fun play(context: Context, intent: Intent) {
        val path = intent.getStringExtra(EXTRA_PATH) ?: return
        val loop = intent.getBooleanExtra(EXTRA_LOOP, true)
        val volume = intent.getFloatExtra(EXTRA_VOLUME, 1f)
        stopPlayback()
        runCatching {
            val manager = context.getSystemService(AudioManager::class.java)
            manager?.setStreamVolume(
                AudioManager.STREAM_ALARM,
                manager.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                0
            )
            val usage = if (intent.getBooleanExtra("media", false)) {
                AudioAttributes.USAGE_MEDIA
            } else {
                AudioAttributes.USAGE_ALARM
            }
            val player = MediaPlayer()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(path)
            player.isLooping = loop
            player.setVolume(volume, volume)
            player.prepare()
            player.start()
            playerRef = player
            AppLog.logI("VoiceAsrDebugReceiver 播放外部音源 path=$path loop=$loop volume=$volume")
        }.onFailure { AppLog.logW("VoiceAsrDebugReceiver 播放失败：${it.message}") }
    }

    private fun resolveCity(context: Context) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val startedAt = System.currentTimeMillis()
                val city = CityResolver.resolveCity(context)
                AppLog.logI(
                    "VoiceAsrDebugReceiver 反查城市结果=$city " +
                            "cost=${System.currentTimeMillis() - startedAt}ms"
                )
            } finally {
                pending.finish()
            }
        }
    }

    private fun stopPlayback() {
        playerRef?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        playerRef = null
    }

    companion object {
        const val ACTION_ASR = "com.sven.cardesk.DEBUG_VOICE_ASR"
        const val ACTION_PLAY = "com.sven.cardesk.DEBUG_VOICE_PLAY"
        const val ACTION_STOP = "com.sven.cardesk.DEBUG_VOICE_STOP"
        const val ACTION_CITY = "com.sven.cardesk.DEBUG_CITY"

        const val DEBUG_PREFS = "cardesk_debug"

        private const val EXTRA_NO_MUTE = "nomute"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_LOOP = "loop"
        private const val EXTRA_VOLUME = "volume"

        @Volatile
        private var playerRef: MediaPlayer? = null
    }
}
