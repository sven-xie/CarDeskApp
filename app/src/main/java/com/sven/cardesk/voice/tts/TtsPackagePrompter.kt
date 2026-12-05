package com.sven.cardesk.voice.tts

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.fragment.app.FragmentActivity
import com.sven.cardesk.R
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.utils.ToastUtils

/**
 * 离线语音包的下载引导。
 *
 * 三个入口：
 * - 打开语音助手设置：设置页内直接显示“未下载 / 下载”；
 * - 首次打开语音助手总开关：弹窗说明体积与网络建议，一键下载；
 * - 唤醒后确实无法播报：弹一次可操作的下载引导（24 小时内只提示一次），
 *   避免每轮回答都打扰用户，也避免用户不知道为什么只有文字。
 */
object TtsPackagePrompter {

    private const val PREFS = "tts_package"
    private const val KEY_LAST_MISSING_PROMPT = "last_missing_prompt_at"
    private const val PROMPT_COOLDOWN_MS = 24 * 60 * 60 * 1000L

    /** 设置页 / 快捷设置弹窗里的“下载”入口。 */
    fun promptIfNeeded(activity: FragmentActivity, onStarted: () -> Unit = {}) {
        val context = activity.applicationContext
        // 设备自带系统 TTS 时直接使用系统 TTS，不再引导下载离线语音包。
        if (SystemTtsSupport.isAvailable(context)) return
        TtsPackageRepository.refresh(context)
        if (TtsPackageRepository.isInstalled(context)) return
        if (TtsPackageRepository.state.value.isBusy) {
            toast(context, R.string.settings_voice_tts_package_busy)
            return
        }
        showDownloadDialog(activity) { onStarted() }
    }

    /** 语音助手播报失败、且确认是“语音包未下载”时的兜底引导。 */
    fun promptMissingFromService(context: Context) {
        val appContext = context.applicationContext
        // 系统 TTS 可用时即使暂时未就绪也不引导下载离线语音包。
        if (SystemTtsSupport.isAvailable(appContext)) return
        if (TtsPackageRepository.isInstalled(appContext)) return
        if (TtsPackageRepository.state.value.isBusy) return
        val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - preferences.getLong(KEY_LAST_MISSING_PROMPT, 0L) < PROMPT_COOLDOWN_MS) return
        val activity = LifecycleUtils.getTopFragmentActivity() ?: return
        preferences.edit().putLong(KEY_LAST_MISSING_PROMPT, now).apply()
        showDownloadDialog(activity)
    }

    /** 设置页点击“下载 / 更新”。 */
    fun confirmAndDownload(activity: FragmentActivity) {
        val context = activity.applicationContext
        // 系统 TTS 可用时不需要离线语音包，忽略任何下载入口。
        if (SystemTtsSupport.isAvailable(context)) return
        if (TtsPackageRepository.state.value.isBusy) {
            toast(context, R.string.settings_voice_tts_package_busy)
            return
        }
        confirmNetwork(context)
    }

    private fun showDownloadDialog(activity: FragmentActivity, onStarted: () -> Unit = {}) {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_voice_tts_package_prompt_title),
                message = activity.getString(
                    R.string.settings_voice_tts_package_prompt_message,
                    TtsPackageRepository.formatSize(TtsPackageConfig.ESTIMATED_SIZE_BYTES)
                ),
                cancelText = activity.getString(R.string.settings_voice_tts_package_prompt_later),
                confirmText = activity.getString(R.string.settings_voice_tts_package_prompt_confirm),
                widthDp = 520
            ),
            onConfirm = { confirmNetwork(activity.applicationContext, onStarted) }
        )
    }

    /** 移动网络下二次确认，避免车机流量无感知消耗。 */
    private fun confirmNetwork(context: Context, onStarted: () -> Unit = {}) {
        if (!hasNetwork(context)) {
            toast(context, R.string.settings_voice_tts_package_no_network)
            return
        }
        if (isMetered(context)) {
            val activity = LifecycleUtils.getTopFragmentActivity()
            if (activity != null) {
                AppDialogManager.showConfirm(
                    activity,
                    AppDialogConfig(
                        title = activity.getString(R.string.settings_voice_tts_package_mobile_title),
                        message = activity.getString(
                            R.string.settings_voice_tts_package_mobile_message,
                            TtsPackageRepository.formatSize(TtsPackageConfig.ESTIMATED_SIZE_BYTES)
                        ),
                        cancelText = activity.getString(R.string.settings_voice_tts_package_prompt_later),
                        confirmText = activity.getString(
                            R.string.settings_voice_tts_package_mobile_continue
                        ),
                        widthDp = 520
                    ),
                    onConfirm = {
                        start(context)
                        onStarted()
                    }
                )
            } else {
                start(context)
                onStarted()
            }
            return
        }
        start(context)
        onStarted()
    }

    private fun start(context: Context) {
        TtsPackageDownloadService.start(context)
        ToastUtils.show(context, R.string.settings_voice_tts_package_started)
    }

    fun isMetered(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun hasNetwork(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun toast(context: Context, messageRes: Int) {
        ToastUtils.show(context, messageRes)
    }
}
