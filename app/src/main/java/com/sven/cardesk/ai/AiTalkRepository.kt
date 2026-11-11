package com.sven.cardesk.ai

import android.content.Context
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 车机语音 AI 对话。
 *
 * 请求服务端 `/car/getAiTalk`，服务端按 userId 维护多轮上下文并返回精简回答。
 */
object AiTalkRepository {

    /** AI 对话结果。失败时 [message] 可直接展示给用户。 */
    data class Result(
        val reply: String?,
        val message: String?,
        val success: Boolean
    )

    suspend fun talk(context: Context, text: String): Result = withContext(Dispatchers.IO) {
        val content = text.trim()
        if (content.isEmpty()) {
            return@withContext Result(null, "没有听清，请再说一次", false)
        }
        val userId = resolveUserId(context)
        // 模型由服务端后台统一控制，客户端不传 model。
        val request = AiTalkRequest(text = content, userId = userId)
        val token = LoginStore.token(context) ?: ""
        val envelope = runCatching {
            AiTalkApi.create().getAiTalk(token, request)
        }.onFailure {
            AppLog.logW("AiTalkRepository 请求失败：${it.message}")
        }.getOrNull()
        val reply = envelope?.takeIf { it.code == 200 }?.data?.reply?.trim()
        if (reply.isNullOrEmpty()) {
            AppLog.logW("AiTalkRepository 返回无效：code=${envelope?.code} msg=${envelope?.msg}")
            return@withContext Result(null, envelope?.msg?.takeIf { it.isNotBlank() }, false)
        }
        Result(reply, null, true)
    }

    /**
     * 多轮会话的用户标识：登录用户使用 userName（unionId / openId），
     * 未登录车机使用设备 UUID，保证同一设备仍能延续上下文。
     */
    private fun resolveUserId(context: Context): String {
        val loginUser = LoginStore.userName(context)?.takeIf { it.isNotBlank() }
        if (loginUser != null) return loginUser
        val device = DesktopPreferences(context).deviceUUID?.takeIf { it.isNotBlank() }
        return device ?: "guest"
    }
}
