package com.sven.cardesk.update

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * APK 下载、校验与安装。
 *
 * 更新流程：先下载并校验 APK，再检查安装权限；没有权限时由
 * [AppUpdatePrompt] 引导用户开启“安装未知应用”，授权后直接安装已下载的 APK。
 */
object AppUpdateManager {

    enum class InstallResult {
        /** 已提交安装（最终结果由 [UpdateInstallReceiver] 接收）。 */
        SUBMITTED,

        /** 未授予安装权限，需要先引导用户去设置开启。 */
        NEED_PERMISSION,

        /** 校验 / 安装失败。 */
        FAILED,

        /** 当前版本已经是服务端版本。 */
        UP_TO_DATE
    }

    sealed class DownloadResult(private val msg: String? = null) {
        /** 下载并校验完成，可以进入安装阶段。 */
        data class Ready(val apkFile: File) : DownloadResult()

        /** 用户取消下载。 */
        object Cancelled : DownloadResult()

        /** 下载 / 校验失败。 */
        data class Failed(val msg: String) : DownloadResult(msg)

        /** 当前版本已经是服务端版本。 */
        object UpToDate : DownloadResult()
    }

    private class DownloadCancelledException : Exception("下载已取消")

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 下载并校验更新包（不检查安装权限）。
     *
     * @param onProgress 下载进度回调，运行在 IO 线程
     * @param isCancelled 用户是否已取消下载
     */
    suspend fun downloadUpdate(
        context: Context,
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long, percent: Int) -> Unit,
        isCancelled: () -> Boolean
    ): DownloadResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val currentCode = UpdateRepository.currentVersionCode(appContext)
        val remoteCode = info.versionCode
        if (remoteCode <= currentCode) {
            AppLog.logI("AppUpdateManager 当前已是最新版本：$currentCode")
            return@withContext DownloadResult.UpToDate
        }

        val downloadUrl = info.downloadUrl?.takeIf { it.isNotBlank() }
            ?: run {
                AppLog.logW("AppUpdateManager 更新信息缺少下载地址")
                return@withContext DownloadResult.Failed("下载更新包失败：更新信息缺少下载地址")
            }
        val resolvedUrl = UpdateRepository.resolveDownloadUrl(downloadUrl)
//        if (!resolvedUrl.startsWith("https://", ignoreCase = true)) {
//            AppLog.logW("AppUpdateManager 拒绝非 HTTPS 的更新地址")
//            return@withContext DownloadResult.Failed("下载更新包失败：拒绝非 HTTPS 的更新地址")
//        }

        val apk = File(appContext.cacheDir, UpdateConfig.APK_NAME)
        if (apk.exists()) apk.delete()
        AppLog.logI("AppUpdateManager 开始下载新版本：$currentCode -> $remoteCode")
        try {
            download(resolvedUrl, apk, onProgress, isCancelled)
//            verifySha256(apk, info.sha256)
            verifyApk(appContext, apk, remoteCode)
            AppLog.logI("AppUpdateManager 更新包下载并校验完成")
            DownloadResult.Ready(apk)
        } catch (error: DownloadCancelledException) {
            AppLog.logI("AppUpdateManager 用户取消下载")
            apk.delete()
            DownloadResult.Cancelled
        } catch (error: CancellationException) {
            apk.delete()
            throw error
        } catch (error: Exception) {
            AppLog.logE("AppUpdateManager 下载更新包失败：${error.message}", error)
            apk.delete()
            DownloadResult.Failed("下载更新包失败：${error.message}")
        }
    }

    /**
     * 安装已下载并校验完成的 APK。
     */
    suspend fun installDownloaded(
        context: Context,
        apk: File,
        versionCode: Long
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!canInstall(appContext)) {
            AppLog.logW("AppUpdateManager 缺少安装权限，需要用户先授权安装未知应用")
            return@withContext InstallResult.NEED_PERMISSION
        }
        if (!apk.exists() || apk.length() <= 0L) {
            AppLog.logW("AppUpdateManager 已下载的 APK 不存在：${apk.absolutePath}")
            return@withContext InstallResult.FAILED
        }
        try {
            verifyApk(appContext, apk, versionCode)
            AppLog.logI("AppUpdateManager 开始安装已下载的 APK：$versionCode")
            install(appContext, apk)
            AppLog.logI("AppUpdateManager 更新 $versionCode 已提交安装")
            InstallResult.SUBMITTED
        } catch (error: SecurityException) {
            // 未开启“安装未知应用”时部分设备会抛出 SecurityException。
            AppLog.logW("AppUpdateManager 安装被系统拒绝，需要安装权限：${error.message}")
            InstallResult.NEED_PERMISSION
        } catch (error: Exception) {
            AppLog.logE("AppUpdateManager 安装失败：${error.message}", error)
            InstallResult.FAILED
        }
    }

    /**
     * 是否具备安装 APK 的条件：
     * - 系统签名应用拥有 INSTALL_PACKAGES，可静默安装；
     * - 普通应用需要用户允许“安装未知应用”。
     */
    fun canInstall(context: Context): Boolean {
        if (context.checkSelfPermission(Manifest.permission.INSTALL_PACKAGES) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        return context.packageManager.canRequestPackageInstalls()
    }

    /**
     * 打开本应用的“安装未知应用”授权页；失败时回退到应用详情页。
     */
    fun openInstallPermissionSettings(context: Context) {
        val packageUri = Uri.parse("package:${context.packageName}")
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) {
            AppLog.logW("AppUpdateManager 无法打开安装未知应用设置页，回退应用详情页")
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
                .onFailure { AppLog.logW("AppUpdateManager 打开应用详情页失败：${it.message}") }
        }
    }

    private fun download(
        url: String,
        target: File,
        onProgress: (downloaded: Long, total: Long, percent: Int) -> Unit,
        isCancelled: () -> Boolean
    ) {
        AppLog.logI("AppUpdateManager 开始下载更新包")
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.android.package-archive")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("下载失败：HTTP ${response.code()}")
            }
            val body = response.body() ?: error("下载响应内容为空")
            val totalBytes = body.contentLength()
            var downloadedBytes = 0L
            var lastPercent = -1
            var lastReportedBytes = 0L

            fun reportProgress(force: Boolean = false) {
                val percent = if (totalBytes > 0) {
                    ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                val bytesStep = downloadedBytes - lastReportedBytes
                if (force || percent != lastPercent ||
                    (totalBytes <= 0 && bytesStep >= 256 * 1024)
                ) {
                    lastPercent = percent
                    lastReportedBytes = downloadedBytes
                    onProgress(downloadedBytes, totalBytes, percent)
                }
            }

            reportProgress(force = true)
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        if (isCancelled()) {
                            throw DownloadCancelledException()
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        reportProgress()
                    }
                }
            }
            if (isCancelled()) {
                throw DownloadCancelledException()
            }
            reportProgress(force = true)
            AppLog.logI("AppUpdateManager 更新包下载完成，共 $downloadedBytes 字节")
        }
    }

//    private fun verifySha256(apk: File, expected: String?) {
//        if (expected.isNullOrBlank()) {
//            error("更新清单缺少 sha256 校验值")
//        }
//        val actual = sha256(apk)
//        if (!actual.equals(expected.trim(), ignoreCase = true)) {
//            error("更新包 sha256 校验不一致")
//        }
//        AppLog.i("AppUpdateManager sha256 校验通过")
//    }

    private fun verifyApk(context: Context, apk: File, remoteCode: Long) {
        val packageManager = context.packageManager
        val installed = packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES
        )
        val archive = packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: error("下载的文件不是有效的 APK")

        if (archive.packageName != context.packageName) {
            error("下载的 APK 包名不一致：${archive.packageName}")
        }
        if (archive.longVersionCode != remoteCode) {
            error("下载的 APK 版本不一致：${archive.longVersionCode} != $remoteCode")
        }
        if (archive.longVersionCode <= installed.longVersionCode) {
            error("下载的 APK 版本不高于已安装版本")
        }

        val installedSigners = signerDigests(installed)
        val archiveSigners = signerDigests(archive)
        if (installedSigners.isEmpty() || archiveSigners.isEmpty()) {
            error("无法读取 APK 签名证书")
        }
        if (!installedSigners.containsAll(archiveSigners)) {
            error("下载的 APK 签名与已安装应用不一致")
        }
        AppLog.logI("AppUpdateManager APK 包名、版本与签名校验通过")
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(context.packageName)
            setInstallLocation(PackageInfo.INSTALL_LOCATION_INTERNAL_ONLY)
            setSize(apk.length())
        }

        val sessionId = installer.createSession(params)
        AppLog.logI("AppUpdateManager 创建安装会话：$sessionId")
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { input ->
                    input.copyTo(output, DEFAULT_BUFFER_SIZE)
                }
                session.fsync(output)
            }
            val callback = PendingIntent.getBroadcast(
                context,
                sessionId,
                Intent(context, UpdateInstallReceiver::class.java),
                callbackFlags()
            )
            session.commit(callback.intentSender)
            AppLog.logI("AppUpdateManager 已提交安装会话：$sessionId")
        } catch (error: Exception) {
            AppLog.logE("AppUpdateManager 安装会话失败：${error.message}", error)
            runCatching { session.abandon() }
            throw error
        } finally {
            runCatching { session.close() }
        }
    }

    private fun signerDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        return signingInfo.apkContentsSigners
            .map { signature -> sha256(signature.toByteArray()) }
            .toSet()
    }

//    private fun sha256(file: File): String {
//        val digest = MessageDigest.getInstance("SHA-256")
//        file.inputStream().use { input ->
//            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
//            while (true) {
//                val read = input.read(buffer)
//                if (read <= 0) break
//                digest.update(buffer, 0, read)
//            }
//        }
//        return digest.digest().joinToString("") { "%02x".format(it) }
//    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Android 12+ 需要 MUTABLE，系统才能把安装状态 / 确认 Intent 写回 Receiver。
     */
    private fun callbackFlags(): Int {
        return PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_IMMUTABLE
        }
    }
}
