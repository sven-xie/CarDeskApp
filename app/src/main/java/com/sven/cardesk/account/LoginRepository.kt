package com.sven.cardesk.account

import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object LoginRepository {

    private val api: LoginApi by lazy { LoginApi.create() }

    suspend fun getTicket(): TicketData? = withContext(Dispatchers.IO) {
        runCatching {
            api.getTicket(TicketRequest(AppConfig.WECHAT_APP_ID))
        }.getOrNull()?.takeIf { it.code == 200 }?.data
    }

    suspend fun login(context: Context, code: String): LoginData? = withContext(Dispatchers.IO) {
        val phoneId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        ).orEmpty()
        runCatching {
            api.login(
                LoginRequest(
                    code = code,
                    appId = AppConfig.WECHAT_APP_ID,
                    phoneId = phoneId
                )
            )
        }.getOrNull()?.takeIf { it.code == 200 }?.data
    }
}
