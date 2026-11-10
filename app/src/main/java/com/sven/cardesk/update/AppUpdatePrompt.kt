package com.sven.cardesk.update

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.utils.ToastUtils
import kotlinx.coroutines.launch

/**
 * APP 启动检查更新 + 更新提示弹窗。
 *
 * 配置来自 `cardesk/car/getConfigByKey` 的 `my_car_config.update`：
 * - 当前版本低于 `versionCode` 时提示更新；
 * - 当前版本低于 `forceVersionCode`（或 `force=true`）时强制更新，弹窗不可取消；
 * - 非强制更新点击“稍后更新”后，同一版本不再自动提示（手动检查不受限制）。
 */
object AppUpdatePrompt {

    private const val DIALOG_TOKEN = "app_update_prompt"

    enum class Result { NO_UPDATE, PROMPTED, FAILED }

    suspend fun checkAndPrompt(
        activity: FragmentActivity,
        manual: Boolean = false
    ): Result {
        val context = activity.applicationContext
        val preferences = DesktopPreferences(context)
        val current = UpdateRepository.currentVersionCode(context)
        val check = UpdateRepository.check(context)
        preferences.lastUpdateCheckAt = System.currentTimeMillis()

        val info = when (check) {
            UpdateRepository.CheckResult.Failed -> {
                AppLog.w("AppUpdatePrompt 读取更新配置失败")
                return Result.FAILED
            }

            UpdateRepository.CheckResult.NotConfigured -> {
                AppLog.i("AppUpdatePrompt 服务端未配置更新")
                return Result.NO_UPDATE
            }

            is UpdateRepository.CheckResult.Available -> check.info
        }
        val remote = info.versionCode
        if (remote <= current) {
            AppLog.i("AppUpdatePrompt 当前已是最新版本：$current")
            return Result.NO_UPDATE
        }
        val force = isForce(info, current)
        if (!force && !manual && preferences.ignoredUpdateVersion == remote) {
            AppLog.i("AppUpdatePrompt 用户已忽略版本 $remote，本次不再提示")
            return Result.NO_UPDATE
        }
        AppLog.i(
            "AppUpdatePrompt 发现新版本：$current -> $remote, force=$force, manual=$manual"
        )
        showUpdateDialog(activity, preferences, info, force)
        return Result.PROMPTED
    }

    private fun isForce(info: UpdateInfo, current: Long): Boolean =
        info.force || (info.forceVersionCode > 0L && current < info.forceVersionCode)

    private fun showUpdateDialog(
        activity: FragmentActivity,
        preferences: DesktopPreferences,
        info: UpdateInfo,
        force: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val versionLabel = info.versionName?.takeIf { it.isNotBlank() }
            ?: info.versionCode.toString()
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                token = DIALOG_TOKEN,
                title = activity.getString(R.string.update_dialog_title, versionLabel),
                message = buildMessage(activity, info, force),
                cancelText = if (force) null else activity.getString(R.string.update_later),
                confirmText = activity.getString(R.string.update_now),
                widthDp = 520,
                dismissOnTouchOutside = false,
                dismissOnBack = false
            ),
            onCancel = {
                if (force) return@showConfirm
                preferences.ignoredUpdateVersion = info.versionCode
                AppLog.i("AppUpdatePrompt 用户选择稍后更新：${info.versionCode}")
                AnalyticsTracker.track(
                    "app_update_ignore",
                    mapOf("version" to info.versionCode)
                )
            },
            onConfirm = {
                AppLog.i("AppUpdatePrompt 用户确认更新：${info.versionCode}")
                AnalyticsTracker.track(
                    "app_update_confirm",
                    mapOf("version" to info.versionCode)
                )
                startInstall(activity, preferences, info, force)
            }
        )
    }

    private fun startInstall(
        activity: FragmentActivity,
        preferences: DesktopPreferences,
        info: UpdateInfo,
        force: Boolean
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.lifecycleScope.launch {
            val installed = AppUpdateManager.installNow(activity, info)
            if (installed) return@launch
            AppLog.w("AppUpdatePrompt 更新安装失败：${info.versionCode}")
            if (force) {
                showRetryDialog(activity, preferences, info)
            } else {
                ToastUtils.show(activity, R.string.update_failed)
            }
        }
    }

    /** 强制更新失败时提供重试，不提供取消，避免停留在旧版本。 */
    private fun showRetryDialog(
        activity: FragmentActivity,
        preferences: DesktopPreferences,
        info: UpdateInfo
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                token = DIALOG_TOKEN,
                title = activity.getString(R.string.update_failed_title),
                message = activity.getString(R.string.update_failed_message),
                confirmText = activity.getString(R.string.update_retry),
                widthDp = 520,
                dismissOnTouchOutside = false,
                dismissOnBack = false
            ),
            onConfirm = {
                startInstall(activity, preferences, info, true)
            }
        )
    }

    private fun buildMessage(
        activity: FragmentActivity,
        info: UpdateInfo,
        force: Boolean
    ): CharSequence {
        val builder = StringBuilder()
        if (force) {
            builder.append(activity.getString(R.string.update_force_hint)).append("\n\n")
        }
        info.changelog?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.append(it).append("\n\n")
        }
        info.fileSize?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.append(activity.getString(R.string.update_file_size, it)).append('\n')
        }
        if (!force) {
            builder.append(activity.getString(R.string.update_optional_hint))
        }
        return builder.toString().trim()
    }
}
