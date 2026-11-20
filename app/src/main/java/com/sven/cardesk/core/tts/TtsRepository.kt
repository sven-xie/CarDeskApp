package com.sven.cardesk.core.tts

import android.content.Context
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Qwen3-TTS-Flash 语音合成仓库。
 *
 * 车机没有本地 TTS 时，由服务端调用 Qwen 合成，客户端只拿音频 URL 播放；
 * Qwen Key 不下发到车机。
 */
object TtsRepository {

    suspend fun fetch(context: Context, text: String): Result<TtsData> =
        withContext(Dispatchers.IO) {
            runCatching {
                val token = LoginStore.token(context).orEmpty()
                val envelope = TtsApi.create().getTts(
                    token = token,
                    request = TtsRequest(text = text)
                )
                if (envelope.code != 200) {
                    error(envelope.msg?.takeIf { it.isNotBlank() } ?: "语音合成失败")
                }
                val data = envelope.data
                    ?: error("语音合成失败：服务端未返回数据")
                if (data.url.isNullOrBlank()) {
                    error("语音合成失败：未返回音频地址")
                }
                data
            }.onFailure {
                AppLog.logW("TtsRepository 语音合成失败：${it.message}")
            }
        }
}
