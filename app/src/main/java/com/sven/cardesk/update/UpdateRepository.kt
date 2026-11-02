package com.sven.cardesk.update

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object UpdateRepository {

    private val api: UpdateApi by lazy { UpdateApi.create() }

    suspend fun check(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val versionCode = currentVersionCode(context)
        val url = "${UpdateConfig.manifestUrl()}?packageName=${context.packageName}" +
                "&versionCode=$versionCode"
        AppLog.i("UpdateRepository 开始检查更新，当前版本：$versionCode")
        val envelope = runCatching { api.check(url) }
            .onFailure {
                AppLog.w("UpdateRepository 更新检查请求失败：${it.message}")
            }
            .getOrNull()
        val info = envelope?.takeIf { it.code == 200 }?.data
        if (info == null) {
            AppLog.w("UpdateRepository 更新检查未返回有效数据：code=${envelope?.code}")
        } else {
            AppLog.i("UpdateRepository 更新检查成功，远端版本：${info.versionCode}")
        }
        info
    }

    fun currentVersionCode(context: Context): Long {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.longVersionCode
    }

    fun currentVersionName(context: Context): String? {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return info.versionName
    }

    fun resolveDownloadUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return trimmed
        }
        return com.sven.cardesk.account.AppConfig.LOGIN_BASE_URL.trimEnd('/') +
                "/" + trimmed.trimStart('/')
    }
}
