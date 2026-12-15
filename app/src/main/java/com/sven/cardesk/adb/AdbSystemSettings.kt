package com.sven.cardesk.adb

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import com.sven.cardesk.core.log.AppLog

/**
 * 系统开发者选项 / 无线调试 / 通知权限相关的检测与跳转。
 */
object AdbSystemSettings {

    private const val TAG = "AdbSystemSettings"
    private const val WIRELESS_DEBUGGING_ACTIVITY =
        "com.android.settings.development.WirelessDebuggingActivity"

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        return Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0
        ) == 1
    }

    fun isUsbDebuggingEnabled(context: Context): Boolean {
        return Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.ADB_ENABLED,
            0
        ) == 1
    }

    fun isWirelessDebuggingEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)
    }

    fun areNotificationsEnabled(context: Context, channelId: String): Boolean {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(channelId)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun openNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { AppLog.logW("$TAG 打开通知设置失败：${it.message}") }
    }

    /** 打开「关于平板」页面，用于连续点击「版本号」7 次开启开发者选项。 */
    fun openDeviceInfoSettings(context: Context): Boolean {
        return startFirstAvailable(
            context,
            listOf(
                Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        )
    }

    /** 打开系统开发者选项页面（用于开启 USB 调试）。 */
    fun openDeveloperSettings(context: Context): Boolean {
        return startFirstAvailable(
            context,
            listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent("com.android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent().apply {
                    component = ComponentName(
                        "com.android.settings",
                        "com.android.settings.DevelopmentSettings"
                    )
                    action = Intent.ACTION_VIEW
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        )
    }

    /**
     * 打开系统无线调试相关页面。
     *
     * <p>优先级：无线调试页面 → 开发者选项 → 关于平板（用于开启开发者模式）。</p>
     */
    fun openWirelessDebugging(context: Context): Boolean {
        if (!isDeveloperOptionsEnabled(context)) {
            return openDeviceInfoSettings(context)
        }
        val wirelessComponent = Intent().apply {
            component = ComponentName("com.android.settings", WIRELESS_DEBUGGING_ACTIVITY)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val candidates = listOf(
            wirelessComponent,
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent("com.android.settings.APPLICATION_DEVELOPMENT_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            Intent().apply {
                component = ComponentName(
                    "com.android.settings",
                    "com.android.settings.DevelopmentSettings"
                )
                action = Intent.ACTION_VIEW
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return startFirstAvailable(context, candidates)
    }

    private fun startFirstAvailable(context: Context, candidates: List<Intent>): Boolean {
        for (intent in candidates) {
            val started = runCatching { context.startActivity(intent) }.isSuccess
            if (started) return true
        }
        return false
    }
}
