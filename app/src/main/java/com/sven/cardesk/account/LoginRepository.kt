package com.sven.cardesk.account

import android.content.Context
import android.provider.Settings
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LoginRepository {

    /** 扫码 ticket 请求结果：data 为空时 error 携带可直接展示的原因。 */
    data class TicketResult(val data: TicketData?, val error: String?)

    private val api: LoginApi by lazy { LoginApi.create() }

    suspend fun getTicket(): TicketResult = withContext(Dispatchers.IO) {
        AppLog.logI("LoginRepository 开始获取微信扫码 ticket")
        val envelope = runCatching {
            api.getTicket(TicketRequest(AppConfig.WECHAT_APP_ID))
        }.onFailure {
            AppLog.logW("LoginRepository 获取 ticket 请求失败：${it.message}")
        }.getOrNull()
        val data = envelope?.takeIf { it.code == 200 }?.data
        if (data == null) {
            AppLog.logW("LoginRepository 获取 ticket 失败：code=${envelope?.code}, msg=${envelope?.msg}")
            TicketResult(null, envelope?.msg)
        } else {
            AppLog.logI("LoginRepository 获取 ticket 成功")
            TicketResult(data, null)
        }
    }

    suspend fun login(context: Context, code: String): LoginData? = withContext(Dispatchers.IO) {
        AppLog.logI("LoginRepository 开始微信登录")
        val phoneId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ).orEmpty()
        val envelope = runCatching {
            api.login(
                LoginRequest(
                    code = code,
                    appId = AppConfig.WECHAT_APP_ID,
                    phoneId = phoneId
                )
            )
        }.onFailure {
            AppLog.logW("LoginRepository 登录请求失败：${it.message}")
        }.getOrNull()
        val data = envelope?.takeIf { it.code == 200 }?.data
        if (data == null) {
            AppLog.logW("LoginRepository 登录失败：code=${envelope?.code}")
        } else {
            AppLog.logI("LoginRepository 登录成功")
        }
        data
    }
}
