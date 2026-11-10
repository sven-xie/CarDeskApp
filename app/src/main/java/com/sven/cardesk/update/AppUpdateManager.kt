package com.sven.cardesk.update

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * APK 下载、校验与静默安装。
 *
 * 更新检查与提示统一由 [AppUpdatePrompt] / [UpdateRepository] 负责，
 * 这里只负责把确认后的版本安装到设备。
 */
object AppUpdateManager {

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 下载并安装指定版本。
     *
     * @return true 表示已提交安装（最终安装结果由 [UpdateInstallReceiver] 接收）
     */
    suspend fun installNow(context: Context, update: UpdateInfo): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            if (appContext.checkSelfPermission(Manifest.permission.INSTALL_PACKAGES) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                AppLog.w("AppUpdateManager 未授予 INSTALL_PACKAGES 权限，无法静默更新")
                return@withContext false
            }

            val currentCode = UpdateRepository.currentVersionCode(appContext)
            val remoteCode = update.versionCode
            if (remoteCode <= currentCode) {
                AppLog.i("AppUpdateManager 当前已是最新版本：$currentCode")
                return@withContext false
            }

            val downloadUrl = update.downloadUrl?.takeIf { it.isNotBlank() }
                ?: run {
                    AppLog.w("AppUpdateManager 更新信息缺少下载地址")
                    return@withContext false
                }
            val resolvedUrl = UpdateRepository.resolveDownloadUrl(downloadUrl)
            if (!resolvedUrl.startsWith("https://", ignoreCase = true)) {
                AppLog.w("AppUpdateManager 拒绝非 HTTPS 的更新地址")
                return@withContext false
            }

            AppLog.i("AppUpdateManager 发现新版本：$currentCode -> $remoteCode，开始下载")
            val apk = File(appContext.cacheDir, UpdateConfig.APK_NAME)
            if (apk.exists()) apk.delete()
            try {
                download(resolvedUrl, apk)
                verifyApk(appContext, apk, remoteCode)
                AppLog.i("AppUpdateManager 更新包校验通过，开始安装")
                install(appContext, apk)
                AppLog.i("AppUpdateManager 更新 $remoteCode 已提交安装")
                true
            } catch (error: Exception) {
                AppLog.e("AppUpdateManager 更新失败：${error.message}", error)
                apk.delete()
                false
            }
        }

    private fun download(url: String, target: File) {
        AppLog.i("AppUpdateManager 开始下载更新包")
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
            var nextProgressMark = 25
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloadedBytes += read
                        if (totalBytes > 0) {
                            val percent = (downloadedBytes * 100 / totalBytes).toInt()
                            if (percent >= nextProgressMark) {
                                AppLog.i("AppUpdateManager 更新包下载进度：$nextProgressMark%")
                                nextProgressMark += 25
                            }
                        }
                    }
                }
            }
            AppLog.i("AppUpdateManager 更新包下载完成，共 $downloadedBytes 字节")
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

    private fun verifyApk(context: Context, apk: File, remoteCode: Int) {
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
        if (archive.longVersionCode != remoteCode.toLong()) {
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
        AppLog.i("AppUpdateManager APK 包名、版本与签名校验通过")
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
        AppLog.i("AppUpdateManager 创建安装会话：$sessionId")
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
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            session.commit(callback.intentSender)
            AppLog.i("AppUpdateManager 已提交安装会话：$sessionId")
        } catch (error: Exception) {
            AppLog.e("AppUpdateManager 安装会话失败：${error.message}", error)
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
}
