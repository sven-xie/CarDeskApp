package com.sven.cardesk.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object UpdateRepository {

    private val api: UpdateApi by lazy { UpdateApi.create() }

    suspend fun check(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val versionCode = currentVersionCode(context)
        val url = "${UpdateConfig.MANIFEST_URL}?packageName=${context.packageName}" +
                "&versionCode=$versionCode"
        runCatching { api.check(url) }
            .getOrNull()
            ?.takeIf { it.code == 200 }
            ?.data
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
