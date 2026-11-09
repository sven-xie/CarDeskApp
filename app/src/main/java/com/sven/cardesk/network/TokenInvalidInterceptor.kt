package com.sven.cardesk.network

import com.google.gson.JsonParser
import com.sven.cardesk.account.AuthExpiredHandler
import com.sven.cardesk.core.log.AppLog
import okhttp3.Interceptor
import okhttp3.Response

/**
 * 统一监听业务接口的登录失效响应。
 *
 * 服务端登录失效统一返回 code=1001（HTTP 仍为 200），这里在 OkHttp 层集中拦截：
 * 1. 不修改/消费响应体，业务层仍能正常解析；
 * 2. 只检查需要登录态的业务接口，跳过登录、配置、版本检查等公开接口；
 * 3. 1001 统一交给 [AuthExpiredHandler] 清理登录态并弹窗引导重新登录。
 */
class TokenInvalidInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val path = request.url().encodedPath()

        if (response.code() == 401) {
            AuthExpiredHandler.handle(TOKEN_INVALID, "HTTP 401 ${request.url()}")
            return response
        }
        if (!shouldCheck(path)) {
            return response
        }

        val bodyText = runCatching {
            // peekBody 会缓存响应内容，不会影响 Retrofit 后续读取。
            response.peekBody(MAX_PEEK_BYTES).string()
        }.onFailure {
            AppLog.w("TokenInvalidInterceptor 读取响应失败：${it.message}")
        }.getOrNull()
        if (bodyText.isNullOrBlank()) {
            return response
        }

        val json = runCatching { JsonParser.parseString(bodyText).asJsonObject }.getOrNull()
        val code = json?.get("code")?.takeIf { !it.isJsonNull }?.asInt
        if (code == TOKEN_INVALID) {
            val msg = json.get("msg")?.takeIf { !it.isJsonNull }?.asString
            AuthExpiredHandler.handle(code, msg)
        }
        return response
    }

    private fun shouldCheck(path: String): Boolean {
        if (path.isBlank()) return false
        if (IGNORED_PATHS.any { path.contains(it) }) return false
        return path.contains("/car/") || path.contains("/mycar/")
    }

    private companion object {
        const val TOKEN_INVALID = 1001
        const val MAX_PEEK_BYTES = 1024L * 1024L
        val IGNORED_PATHS = listOf(
            "/car/login",
            "/car/getConfigByKey",
            "/car/getAiTalk",
            "/car/getWxTicketInfo",
            "/mycar/appVersion"
        )
    }
}
