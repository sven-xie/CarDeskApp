package com.sven.cardesk.update

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.WeakReference

/**
 * APP 检查更新与升级弹窗。
 *
 * 所有升级状态都在同一个 [UpdateDialog] 内展示：
 * 版本信息 → 下载进度 → 安装中 / 权限提示 / 红色错误信息。
 */
object AppUpdatePrompt {

    private var updateDialog: UpdateDialog? = null
    private var dialogOwnerRef: WeakReference<FragmentActivity>? = null
    private var pendingInstallInfo: UpdateInfo? = null
    private var pendingInstallFile: File? = null
    private var pendingInstallVersionCode = 0L
    private var pendingForce = false
    private var pendingActivityRef: WeakReference<FragmentActivity>? = null

    @Volatile
    private var downloadCancelled = false

    enum class Result { NO_UPDATE, PROMPTED, FAILED }

    suspend fun checkAndPrompt(
        activity: FragmentActivity,
        manual: Boolean = false,
        beta: Boolean = false
    ): Result {
        val context = activity.applicationContext
        val preferences = DesktopPreferences(context)
        val current = UpdateRepository.currentVersionCode(context)
        val check = UpdateRepository.check(context, beta)
        preferences.lastUpdateCheckAt = System.currentTimeMillis()

        val info = when (check) {
            UpdateRepository.CheckResult.Failed -> {
                AppLog.logW("AppUpdatePrompt 读取更新配置失败")
                return Result.FAILED
            }

            UpdateRepository.CheckResult.NotConfigured -> {
                AppLog.logI("AppUpdatePrompt 服务端未配置更新")
                return Result.NO_UPDATE
            }

            is UpdateRepository.CheckResult.Available -> check.info
        }
        val remote = info.versionCode
        if (remote <= current) {
            AppLog.logI("AppUpdatePrompt 当前已是最新版本：$current")
            return Result.NO_UPDATE
        }
        val force = isForce(info, current)
        if (!force && !beta && !manual && preferences.ignoredUpdateVersion == remote) {
            AppLog.logI("AppUpdatePrompt 用户已忽略版本 $remote，本次不再提示")
            return Result.NO_UPDATE
        }
        AppLog.logI(
            "AppUpdatePrompt 发现新版本：$current -> $remote, force=$force, manual=$manual"
        )
        showUpdateDialog(activity, preferences, info, force)
        return Result.PROMPTED
    }

    private fun isForce(info: UpdateInfo, current: Long): Boolean =
        info.forceVersionCode > 0L && current < info.forceVersionCode

    private fun showUpdateDialog(
        activity: FragmentActivity,
        preferences: DesktopPreferences,
        info: UpdateInfo,
        force: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        updateDialog?.dismissSafely()

        val versionLabel = info.versionCode.toString()
        val titleRes = if (info.beta) {
            R.string.update_beta_dialog_title
        } else {
            R.string.update_dialog_title
        }
        val callbacks = object : UpdateDialog.Callbacks {
            override fun onLater() {
                if (force) return
                if (!info.beta) {
                    preferences.ignoredUpdateVersion = info.versionCode
                }
                AnalyticsTracker.track(
                    "app_update_ignore",
                    mapOf(
                        "version" to info.versionCode,
                        "beta" to info.beta
                    )
                )
                clearPendingInstall(deleteFile = true)
                dismissUpdateDialog()
            }

            override fun onDownload() {
                startUpdate(activity, info, force)
            }

            override fun onCancelDownload() {
                downloadCancelled = true
            }

            override fun onOpenPermissionSettings() {
                AppUpdateManager.openInstallPermissionSettings(activity)
            }

            override fun onRetry() {
                startUpdate(activity, info, force)
            }

            override fun onClose() {
                clearPendingInstall(deleteFile = true)
                dismissUpdateDialog()
            }
        }

        val dialog = UpdateDialog(
            context = activity,
            dialogTitle = activity.getString(titleRes, versionLabel),
            dialogMessage = buildMessage(activity, info, force),
            force = force,
            callbacks = callbacks
        )
        updateDialog = dialog
        dialogOwnerRef = WeakReference(activity)
        runCatching { dialog.show() }
            .onFailure { AppLog.logW("AppUpdatePrompt 显示升级弹窗失败：${it.message}") }
    }

    /**
     * 在升级弹窗内展示下载进度；下载完成后进入安装阶段。
     */
    private fun startUpdate(
        activity: FragmentActivity,
        info: UpdateInfo,
        force: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        // 已经下载过同一版本（例如从权限设置页返回后再次触发），直接安装。
        val cachedApk = pendingInstallFile
        if (cachedApk != null &&
            pendingInstallVersionCode == info.versionCode &&
            cachedApk.exists() &&
            cachedApk.length() > 0L
        ) {
            AppLog.logI("AppUpdatePrompt 复用已下载的 APK：${info.versionCode}")
            updateDialog?.renderInstalling()
            installDownloaded(activity, info, force, cachedApk)
            return
        }

        downloadCancelled = false
        updateDialog?.renderDownloading()

        activity.lifecycleScope.launch {
            val result = AppUpdateManager.downloadUpdate(
                context = activity,
                info = info,
                onProgress = { downloaded, total, percent ->
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            updateDialog?.setProgress(downloaded, total, percent)
                        }
                    }
                },
                isCancelled = { downloadCancelled }
            )

            when (result) {
                is AppUpdateManager.DownloadResult.Ready -> {
                    AppLog.logI("AppUpdatePrompt 下载完成，进入安装阶段：${info.versionCode}")
                    AnalyticsTracker.track(
                        "app_update_downloaded",
                        mapOf("version" to info.versionCode)
                    )
                    updateDialog?.renderInstalling()
                    installDownloaded(activity, info, force, result.apkFile)
                }

                AppUpdateManager.DownloadResult.Cancelled -> {
                    AppLog.logI("AppUpdatePrompt 用户取消下载：${info.versionCode}")
                    updateDialog?.renderError(
                        activity.getString(R.string.update_download_cancelled)
                    )
                }

                is AppUpdateManager.DownloadResult.Failed -> {
                    AppLog.logW("AppUpdatePrompt 下载更新包失败：${info.versionCode}")
                    updateDialog?.renderError(
                        result.msg
                    )
                }

                AppUpdateManager.DownloadResult.UpToDate -> {
                    AppLog.logI("AppUpdatePrompt 当前已是最新版本")
                    dismissUpdateDialog()
                }
            }
        }
    }

    private fun installDownloaded(
        activity: FragmentActivity,
        info: UpdateInfo,
        force: Boolean,
        apk: File
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.lifecycleScope.launch {
            when (AppUpdateManager.installDownloaded(activity, apk, info.versionCode)) {
                AppUpdateManager.InstallResult.SUBMITTED -> {
                    clearPendingInstall()
                    updateDialog?.renderInstalling()
                    AppLog.logI("AppUpdatePrompt 已提交安装：${info.versionCode}")
                }

                AppUpdateManager.InstallResult.NEED_PERMISSION -> {
                    AppLog.logW("AppUpdatePrompt 缺少安装权限，引导用户去设置授权")
                    setPendingInstall(activity, info, force, apk)
                    updateDialog?.renderPermissionNeeded()
                }

                AppUpdateManager.InstallResult.FAILED -> {
                    AppLog.logW("AppUpdatePrompt 安装失败：${info.versionCode}")
                    runCatching { apk.delete() }
                    clearPendingInstall()
                    updateDialog?.renderError(
                        activity.getString(R.string.update_install_failed)
                    )
                }

                AppUpdateManager.InstallResult.UP_TO_DATE -> {
                    clearPendingInstall()
                    dismissUpdateDialog()
                }
            }
        }
    }

    /**
     * 从系统设置页返回时调用：权限已开启则安装已下载的 APK。
     */
    fun onActivityResumed(activity: FragmentActivity) {
        val info = pendingInstallInfo ?: return
        val apk = pendingInstallFile ?: return
        val pendingActivity = pendingActivityRef?.get() ?: return
        if (pendingActivity !== activity) return
        if (activity.isFinishing || activity.isDestroyed) return

        if (!AppUpdateManager.canInstall(activity)) {
            updateDialog?.renderPermissionNeeded(
                activity.getString(R.string.update_permission_denied)
            )
            return
        }

        val force = pendingForce
        pendingInstallInfo = null
        pendingInstallFile = null
        pendingInstallVersionCode = 0L
        pendingForce = false
        pendingActivityRef = null
        AppLog.logI("AppUpdatePrompt 安装权限已开启，安装已下载的 APK：${info.versionCode}")
        updateDialog?.renderInstalling()
        installDownloaded(activity, info, force, apk)
    }

    /** Activity 销毁时清理弹窗与待安装状态，避免持有已销毁的 Activity。 */
    fun onActivityDestroyed(activity: FragmentActivity) {
        if (dialogOwnerRef?.get() === activity) {
            updateDialog?.dismissSafely()
            updateDialog = null
            dialogOwnerRef = null
        }
        if (pendingActivityRef?.get() === activity) {
            clearPendingInstall(deleteFile = true)
        }
    }

    /**
     * 安装结果回调：系统安装确认页取消或安装失败时，在升级弹窗内用红色文字提示。
     */
    fun onInstallFinished(success: Boolean) {
        if (success) return
        val dialog = updateDialog ?: return
        if (!dialog.isShowing) return
        dialog.renderError("安装失败，请重试")
    }

    private fun setPendingInstall(
        activity: FragmentActivity,
        info: UpdateInfo,
        force: Boolean,
        apk: File
    ) {
        pendingInstallInfo = info
        pendingInstallFile = apk
        pendingInstallVersionCode = info.versionCode
        pendingForce = force
        pendingActivityRef = WeakReference(activity)
    }

    private fun clearPendingInstall(deleteFile: Boolean = false) {
        if (deleteFile) {
            runCatching { pendingInstallFile?.delete() }
        }
        pendingInstallInfo = null
        pendingInstallFile = null
        pendingInstallVersionCode = 0L
        pendingForce = false
        pendingActivityRef = null
    }

    private fun dismissUpdateDialog() {
        updateDialog?.dismissSafely()
        updateDialog = null
        dialogOwnerRef = null
    }

    private fun buildMessage(
        activity: FragmentActivity,
        info: UpdateInfo,
        force: Boolean
    ): CharSequence {
        val builder = StringBuilder()
        if (info.beta) {
            builder.append(activity.getString(R.string.update_beta_hint)).append("\n\n")
        } else if (force) {
            builder.append(activity.getString(R.string.update_force_hint)).append("\n\n")
        }
        info.changelog?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.append(it).append("\n\n")
        }
        info.fileSize?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.append(activity.getString(R.string.update_file_size, it)).append('\n')
        }
        if (!force) {
            builder.append(
                activity.getString(
                    if (info.beta) R.string.update_beta_optional_hint
                    else R.string.update_optional_hint
                )
            )
        }
        return builder.toString().trim()
    }
}
