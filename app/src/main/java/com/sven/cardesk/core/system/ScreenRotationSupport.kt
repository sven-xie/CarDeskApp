package com.sven.cardesk.core.system

import android.content.Context
import android.provider.Settings
import com.sven.cardesk.core.log.AppLog

/**
 * 恢复平板的横竖屏切换能力。
 *
 * <p>旧版本为了固定车机横屏，会在系统构建中关闭 `ACCELEROMETER_ROTATION` 并写入
 * `USER_ROTATION`。现在产品恢复为跟随平板方向，因此升级后需要把系统自动旋转
 * 重新打开一次；之后由系统设置和 Activity 自身的旋转策略决定方向，应用不再
 * 强制锁定横屏。</p>
 *
 * <p>没有 `WRITE_SETTINGS` 的构建无法修改系统设置，只记录一次日志，页面仍可手动
 * 通过系统下拉快捷开关打开自动旋转。</p>
 */
object ScreenRotationSupport {

    private const val PREFS_NAME = "screen_rotation_support"
    private const val KEY_AUTO_ROTATION_RESTORED = "auto_rotation_restored"

    /** 避免无权限构建每次回到桌面都重复写日志。 */
    private var noPermissionLogged = false

    fun restoreAutoRotation(context: Context) {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (preferences.getBoolean(KEY_AUTO_ROTATION_RESTORED, false)) return
        if (!Settings.System.canWrite(appContext)) {
            if (!noPermissionLogged) {
                noPermissionLogged = true
                AppLog.logI("ScreenRotationSupport 无 WRITE_SETTINGS，跳过自动旋转恢复")
            }
            return
        }
        noPermissionLogged = false
        runCatching {
            val resolver = appContext.contentResolver
            val autoRotation = Settings.System.getInt(
                resolver,
                Settings.System.ACCELEROMETER_ROTATION,
                1
            )
            if (autoRotation == 0) {
                Settings.System.putInt(
                    resolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    1
                )
                AppLog.logI("ScreenRotationSupport 已恢复系统自动旋转，支持平板横竖屏切换")
            }
            preferences.edit().putBoolean(KEY_AUTO_ROTATION_RESTORED, true).apply()
        }.onFailure {
            AppLog.logW("ScreenRotationSupport 恢复自动旋转失败：${it.message}")
        }
    }
}
