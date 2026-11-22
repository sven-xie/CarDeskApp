package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.sven.cardesk.core.log.AppLog

/**
 * 语音助手交互期间的短暂音频焦点。
 *
 * 使用 `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`：视频 / 音乐只降低音量、不暂停，
 * 满足“视频继续播放”的要求。识别期间还会显式静音本机媒体流，避免华为在线 ASR
 * 把自己的播放声识别成指令；TTS 播报时其它播放器保持 duck 状态，视频继续播放。
 *
 * 交互结束（ASR + TTS）后释放焦点，媒体恢复正常音量。
 */
class VoiceAudioFocus(context: Context) {

    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(AudioManager::class.java)

    @Volatile
    private var held = false

    private var focusRequest: AudioFocusRequest? = null

    fun request() {
        val manager = audioManager ?: return
        if (held) return
        val request = focusRequest ?: AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS ||
                    change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    held = false
                }
            }
            .build()
            .also { focusRequest = it }
        val result = runCatching { manager.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        AppLog.logI("VoiceAudioFocus 请求音频焦点 result=$result")
    }

    fun abandon() {
        if (!held) return
        held = false
        val manager = audioManager ?: return
        val request = focusRequest ?: return
        runCatching { manager.abandonAudioFocusRequest(request) }
        AppLog.logI("VoiceAudioFocus 释放音频焦点")
    }
}
