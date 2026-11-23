package com.sven.cardesk.account

import android.net.Uri
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.utils.Utils

object AppConfig {
    /**
     * 微信开放平台 AppID。
     * 扫码登录使用网站应用 AppID；微信客户端登录还需要在开放平台把
     * com.sven.cardesk 与平台签名登记为对应移动应用。
     */
    const val WECHAT_APP_ID = "wxff87750afe334225"
    const val WECHAT_SCOPE = "snsapi_userinfo"

    const val PRODUCTION_BASE_URL = "https://www.imycar.cn/"
    private const val DEFAULT_BASE_URL = PRODUCTION_BASE_URL
    private const val TEST_SERVER_PORT = 8090

    /**
     * 当前接口 baseUrl。
     * debug 版本且设置了“测试服务器”时使用测试地址；release 始终使用正式服务器。
     */
    val LOGIN_BASE_URL: String
        get() = resolveBaseUrl()

    /** 调试包是否正在使用用户配置的测试服务器。 */
    val isUsingTestServer: Boolean
        get() = BuildConfig.DEBUG && resolveBaseUrl() != PRODUCTION_BASE_URL

    /**
     * 解析接口 baseUrl。
     *
     * 支持用户输入：
     * - `192.168.1.10` → `http://192.168.1.10:8089/`
     * - `192.168.1.10:9000` → `http://192.168.1.10:9000/`
     * - `http://192.168.1.10:8089/` → 原样使用
     */
    fun resolveBaseUrl(): String {
        if (!BuildConfig.DEBUG) return DEFAULT_BASE_URL
        val raw = runCatching {
            DesktopPreferences(Utils.getContext()).testServerAddress
        }.getOrDefault("")
        if (raw.isBlank()) return DEFAULT_BASE_URL
        return normalizeTestServer(raw) ?: DEFAULT_BASE_URL
    }

    private fun normalizeTestServer(input: String): String? {
        var trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        val hasScheme = trimmed.startsWith("http://", true) ||
                trimmed.startsWith("https://", true)
        val withScheme = if (hasScheme) {
            trimmed
        } else {
            val slash = trimmed.indexOf('/')
            val hostPart = if (slash < 0) trimmed else trimmed.substring(0, slash)
            val pathPart = if (slash < 0) "" else trimmed.substring(slash + 1)
            // 参考 CarPhoneExtention：只填 IP / 主机时默认使用 8089 端口。
            val hostWithPort =
                if (hostPart.contains(':')) hostPart else "$hostPart:$TEST_SERVER_PORT"
            buildString {
                append("http://")
                append(hostWithPort)
                if (pathPart.isNotBlank()) {
                    append('/')
                    append(pathPart)
                }
            }
        }

        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val scheme = uri.scheme?.lowercase() ?: "http"
        val authority = if (uri.port > 0) "$host:${uri.port}" else host
        val path = uri.path.orEmpty().let { if (it.isBlank()) "/" else it }

        return buildString {
            append(scheme)
            append("://")
            append(authority)
            append(if (path.startsWith('/')) path else "/$path")
            if (!endsWith('/')) append('/')
        }
    }
}
