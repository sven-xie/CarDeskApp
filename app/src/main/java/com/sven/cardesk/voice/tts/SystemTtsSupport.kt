package com.sven.cardesk.voice.tts

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import com.sven.cardesk.core.log.AppLog

/**
 * 设备系统 TTS 服务检测。
 *
 * 只要平板自带（或用户安装）了 TTS 引擎，语音助手就直接使用系统 TTS：
 * - 设置页不再展示离线语音包下载入口；
 * - 不再触发离线语音包下载；
 * - 语音助手也不会提前加载内置 sherpa 离线模型。
 *
 * 设备没有任何系统 TTS 引擎时，仍保留离线语音包下载 / 兜底能力。
 */
object SystemTtsSupport {

    private const val TAG = "SystemTtsSupport"

    /** 是否安装了任意系统 TTS 引擎（同步检测，供 UI 立即决定是否展示下载入口）。 */
    fun isAvailable(context: Context): Boolean = runCatching {
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        context.packageManager.queryIntentServices(intent, 0).isNotEmpty()
    }.getOrElse { error ->
        AppLog.logW("$TAG 查询系统 TTS 引擎失败：${error.message}")
        false
    }
}
