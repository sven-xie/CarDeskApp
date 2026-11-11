package com.sven.cardesk.update

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.member.MemberRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 更新信息读取。
 *
 * 按产品要求，检查更新统一走 `cardesk/car/getConfigByKey`，读取
 * `my_car_config.update` 节点，不再单独请求版本清单接口。
 */
object UpdateRepository {

    sealed class CheckResult {
        /** 服务端配置了有效的新版本信息。 */
        data class Available(val info: UpdateInfo) : CheckResult()

        /** 配置读取成功，但服务端尚未配置更新（或 versionCode 为 0）。 */
        object NotConfigured : CheckResult()

        /** 配置读取失败（网络 / 服务端异常）。 */
        object Failed : CheckResult()
    }

    suspend fun check(context: Context): CheckResult = withContext(Dispatchers.IO) {
        AppLog.logI("UpdateRepository 开始检查更新")
        val config = MemberRepository.loadConfig() ?: run {
            AppLog.logW("UpdateRepository 读取 my_car_config 失败")
            return@withContext CheckResult.Failed
        }
        val update = config.update
        if (update == null) {
            AppLog.logI("UpdateRepository 服务端未配置 update 节点")
            return@withContext CheckResult.NotConfigured
        }
        if (update.versionCode <= 0L) {
            AppLog.logI("UpdateRepository 服务端未配置有效版本号")
            return@withContext CheckResult.NotConfigured
        }
        val downloadUrl = update.downloadUrl?.trim().orEmpty()
        if (downloadUrl.isEmpty()) {
            AppLog.logW("UpdateRepository 新版本缺少下载地址，忽略本次更新")
            return@withContext CheckResult.NotConfigured
        }
        AppLog.logI(
            "UpdateRepository 更新配置：versionCode=${update.versionCode} " +
                    "forceVersionCode=${update.forceVersionCode}"
        )
        CheckResult.Available(
            UpdateInfo(
                versionCode = update.versionCode,
                versionName = update.versionName,
                downloadUrl = downloadUrl,
                sha256 = update.sha256,
                changelog = update.changelog,
                fileSize = update.fileSize,
                forceVersionCode = update.forceVersionCode,
                force = update.force
            )
        )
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
