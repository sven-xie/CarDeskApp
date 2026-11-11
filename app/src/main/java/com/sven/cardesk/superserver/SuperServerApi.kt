package com.sven.cardesk.superserver

import android.content.Context
import android.os.IBinder
import com.sven.cardesk.core.log.AppLog

/**
 * 对业务层暴露的统一入口。
 *
 * 使用示例：
 * ```kotlin
 * MySuperServerClient.ensureStarted(context)
 * val pm = SuperServerApi.getPackageManager()
 * ```
 */
object SuperServerApi {

    fun isConnected(): Boolean = MySuperServerClient.isConnected()

    fun ensureStarted(context: Context): Boolean =
        MySuperServerClient.ensureStarted(context)

    fun execShell(command: String): String = MySuperServerClient.execShell(command)

    /**
     * 获取经过 MySuperServer 转发的系统服务原始 Binder。
     * 业务代码通常应优先使用 [getSystemServiceInterface] 或具体快捷方法。
     */
    fun getSystemService(name: String): IBinder? {
        if (!MySuperServerClient.isConnected() && !MySuperServerClient.ensureConnected()) {
            AppLog.logW("SuperServerApi 未连接，无法获取系统服务 $name")
            return null
        }
        val binder = SystemServiceHelper.getSystemService(name) ?: return null
        return runCatching { ShizukuBinderWrapper(binder) }.getOrNull()
    }

    /**
     * 获取经过 MySuperServer 转发的系统服务接口。
     *
     * @param serviceName 系统服务名，例如 activity / package / display / input / window
     * @param stubClass   AIDL Stub 类名，例如 android.app.IActivityManager$Stub
     */
    fun getSystemServiceInterface(serviceName: String, stubClass: String): Any? {
        if (!MySuperServerClient.isConnected() && !MySuperServerClient.ensureConnected()) {
            return null
        }
        return runCatching {
            SystemServiceHelper.getSystemServiceInterface(serviceName, stubClass)
        }.onFailure {
            AppLog.logW("SuperServerApi 获取 $serviceName 失败：${it.message}")
        }.getOrNull()
    }

    fun getActivityManager(): Any? =
        getSystemServiceInterface("activity", "android.app.IActivityManager\$Stub")

    fun getPackageManager(): Any? =
        getSystemServiceInterface("package", "android.content.pm.IPackageManager\$Stub")

    fun getDisplayManager(): Any? =
        getSystemServiceInterface("display", "android.hardware.display.IDisplayManager\$Stub")

    fun getInputManager(): Any? =
        getSystemServiceInterface("input", "android.hardware.input.IInputManager\$Stub")

    fun getWindowManager(): Any? =
        getSystemServiceInterface("window", "android.view.IWindowManager\$Stub")
}
