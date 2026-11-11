package com.sven.cardesk.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.sven.cardesk.core.log.AppLog

/**
 * 语音助手交互期间的短暂独占音频焦点。
 *
 * 仅靠麦克风回声消除无法覆盖所有设备：部分平板的 AEC 只对通话通道生效，
 * 视频 / 音乐播放时仍有声音漏进麦克风。唤醒后请求
 * `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`，让媒体播放器主动暂停，
 * 交互结束（ASR + TTS）后再释放，媒体会自动恢复播放。
 *
 * 这里与 `VoiceAssistantTts` 配合：焦点保持到 TTS 播报结束，
 * 避免视频声音在回答期间重新响起。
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
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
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
