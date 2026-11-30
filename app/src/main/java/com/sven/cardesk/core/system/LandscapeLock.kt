package com.sven.cardesk.core.system

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Point
import android.provider.Settings
import android.view.WindowManager
import com.sven.cardesk.core.log.AppLog

/**
 * 车机桌面固定横屏。
 *
 * <p>Manifest 中所有 Activity 已声明 `screenOrientation="landscape"`，保证应用内页面
 * 不会跟随传感器切换方向。部分平板 / 定制系统在桌面模式、平行视界或系统自动旋转
 * 打开时仍会把整块屏幕转成竖屏，因此系统构建（具备 WRITE_SETTINGS）下再关闭
 * 自动旋转并把 USER_ROTATION 锁到横屏，平板物理旋转时屏幕也保持横屏。</p>
 *
 * <p>dev 构建没有 WRITE_SETTINGS 时只保留 Manifest 的横屏声明，不做任何系统设置
 * 写入，避免影响普通设备调试。</p>
 */
object LandscapeLock {

    /** 避免重复打印日志：-2 表示无权限，-1 表示尚未应用。 */
    private var lastLoggedRotation = -1

    /** 同时兜底 Activity 方向与设备旋转。 */
    fun applyToActivity(activity: Activity) {
        if (activity.requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        apply(activity)
    }

    /** 把默认屏幕锁定到横屏；无权限时静默降级。 */
    fun apply(context: Context) {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        if (!Settings.System.canWrite(appContext)) {
            if (lastLoggedRotation != -2) {
                lastLoggedRotation = -2
                AppLog.logI("LandscapeLock 无 WRITE_SETTINGS，仅依赖 Activity 横屏声明")
            }
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            val display = (appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .defaultDisplay
            val size = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            // 当前已经是横屏时沿用当前 rotation；当前是竖屏时旋转 90° 得到横屏。
            val targetRotation = if (size.x > size.y) {
                display.rotation
            } else {
                (display.rotation + 1) % 4
            }
            val autoRotation = Settings.System.getInt(
                resolver,
                Settings.System.ACCELEROMETER_ROTATION,
                0
            )
            val userRotation = Settings.System.getInt(
                resolver,
                Settings.System.USER_ROTATION,
                -1
            )
            var changed = false
            if (autoRotation != 0) {
                Settings.System.putInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0)
                changed = true
            }
            if (userRotation != targetRotation) {
                Settings.System.putInt(resolver, Settings.System.USER_ROTATION, targetRotation)
                changed = true
            }
            if (changed || lastLoggedRotation != targetRotation) {
                lastLoggedRotation = targetRotation
                AppLog.logI(
                    "LandscapeLock 已固定横屏 rotation=$targetRotation " +
                            "autoRotation=$autoRotation userRotation=$userRotation"
                )
            }
        }.onFailure {
            AppLog.logW("LandscapeLock 固定横屏失败：${it.message}")
        }
    }
}
