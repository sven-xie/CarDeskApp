package com.sven.cardesk.update

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.util.Log
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object AppUpdateManager {

    private const val TAG = "AppUpdate"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val appContext = context.applicationContext
        scope.launch {
            delay(UpdateConfig.INITIAL_DELAY_MS)
            while (isActive) {
                val result = runCatching { checkAndInstall(appContext) }
                result.onFailure { Log.w(TAG, "Update check failed", it) }
                DesktopPreferences(appContext).lastUpdateCheckAt = System.currentTimeMillis()
                delay(
                    if (result.isSuccess) {
                        UpdateConfig.CHECK_INTERVAL_MS
                    } else {
                        UpdateConfig.RETRY_INTERVAL_MS
                    }
                )
            }
        }
    }

    suspend fun checkAndInstallNow(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        DesktopPreferences(appContext).lastUpdateCheckAt = System.currentTimeMillis()
        checkAndInstall(appContext)
    }

    private suspend fun checkAndInstall(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.INSTALL_PACKAGES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "INSTALL_PACKAGES is not granted; skip silent update")
            return@withContext false
        }
        val currentCode = UpdateRepository.currentVersionCode(context)
        val update = UpdateRepository.check(context) ?: return@withContext false
        val remoteCode = update.versionCode ?: return@withContext false
        if (remoteCode <= currentCode) return@withContext false

        val downloadUrl = update.downloadUrl?.takeIf { it.isNotBlank() }
            ?: return@withContext false
        val resolvedUrl = UpdateRepository.resolveDownloadUrl(downloadUrl)
        if (!resolvedUrl.startsWith("https://", ignoreCase = true)) {
            Log.w(TAG, "Refusing non-HTTPS update URL")
            return@withContext false
        }

        val apk = File(context.cacheDir, UpdateConfig.APK_NAME)
        if (apk.exists()) apk.delete()
        try {
            download(resolvedUrl, apk)
            verifySha256(apk, update.sha256)
            verifyApk(context, apk, remoteCode)
            install(context, apk)
            Log.i(TAG, "Update $remoteCode committed")
            true
        } catch (error: Exception) {
            apk.delete()
            throw error
        }
    }

    private fun download(url: String, target: File) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.android.package-archive")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("Download failed: HTTP ${response.code()}")
            }
            val body = response.body() ?: error("Download returned an empty body")
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    input.copyTo(output, DEFAULT_BUFFER_SIZE)
                }
            }
        }
    }

    private fun verifySha256(apk: File, expected: String?) {
        if (expected.isNullOrBlank()) {
            error("Update manifest is missing sha256")
        }
        val actual = sha256(apk)
        if (!actual.equals(expected.trim(), ignoreCase = true)) {
            error("Update sha256 mismatch")
        }
    }

    private fun verifyApk(context: Context, apk: File, remoteCode: Long) {
        val packageManager = context.packageManager
        val installed = packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES
        )
        val archive = packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: error("Downloaded file is not a valid APK")

        if (archive.packageName != context.packageName) {
            error("Downloaded APK package mismatch: ${archive.packageName}")
        }
        if (archive.longVersionCode != remoteCode) {
            error("Downloaded APK version mismatch: ${archive.longVersionCode} != $remoteCode")
        }
        if (archive.longVersionCode <= installed.longVersionCode) {
            error("Downloaded APK is not newer than the installed version")
        }

        val installedSigners = signerDigests(installed)
        val archiveSigners = signerDigests(archive)
        if (installedSigners.isEmpty() || archiveSigners.isEmpty()) {
            error("Unable to read APK signing certificates")
        }
        if (!installedSigners.containsAll(archiveSigners)) {
            error("Downloaded APK signature does not match the installed app")
        }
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
        } catch (error: Exception) {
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

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
