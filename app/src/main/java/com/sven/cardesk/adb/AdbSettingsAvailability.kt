package com.sven.cardesk.adb

import android.content.Context
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.superserver.RootShell
import com.sven.cardesk.superserver.RootSuperServerManager
import java.io.File

/**
 * 判断设置页是否展示 ADB 设置模块。
 *
 * <p>以下设备不需要通过 ADB 5555 激活 MySuperServer，设置页直接隐藏 ADB 设置入口：</p>
 * <ul>
 *   <li>系统签名 / 平台签名设备（使用 APP 进程内 UserService）；</li>
 *   <li>root 设备（已授权 root、存在 Magisk / KernelSU / APatch 模块或 su 可执行文件）。</li>
 * </ul>
 *
 * <p>只做轻量级文件 / 缓存检查，不主动拉起 su 进程，避免普通设备打开设置页时
 * 触发 root 授权弹窗。</p>
 */
object AdbSettingsAvailability {

    private val ROOT_INDICATOR_PATHS = arrayOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/vendor/bin/su",
        "/debug_ramdisk/su",
        "/data/adb/magisk",
        "/data/adb/ksu",
        "/data/adb/ap",
        "/data/adb/modules",
        "/system/app/Superuser.apk"
    )

    fun shouldShow(context: Context): Boolean {
        val appContext = context.applicationContext
        // 系统签名 / 平台签名设备：不显示 ADB 设置。
        if (runCatching { SystemPrivilege.isPlatformSigned(appContext) }.getOrDefault(false)) {
            return false
        }
        if (runCatching { SystemPrivilege.isEnabled(appContext) }.getOrDefault(false)) {
            return false
        }
        // root 设备：不显示 ADB 设置。
        if (runCatching { RootShell.isAvailableCached() }.getOrDefault(false)) {
            return false
        }
        if (runCatching { RootSuperServerManager.isModuleManaged() }.getOrDefault(false)) {
            return false
        }
        if (runCatching { MySuperServerClient.isRootModeActive() }.getOrDefault(false)) {
            return false
        }
        return ROOT_INDICATOR_PATHS.none { path ->
            runCatching { File(path).exists() }.getOrDefault(false)
        }
    }
}
