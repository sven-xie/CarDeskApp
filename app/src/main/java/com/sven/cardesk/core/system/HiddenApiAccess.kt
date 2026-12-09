package com.sven.cardesk.core.system

import com.sven.cardesk.core.log.AppLog

/**
 * 虚拟应用窗口需要少量隐藏的系统框架方法：
 * - InputManager.injectInputEvent
 * - MotionEvent.setDisplayId
 *
 * 在系统定制构建中这些方法通常可用。此豁免仅作为回退方案，
 * 用于对平台签名应用仍启用隐藏 API 过滤的系统镜像。
 */
object HiddenApiAccess {

    fun allow() {
        runCatching {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntime.getMethod("getRuntime").invoke(null)
            val setExemptions = vmRuntime.getMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java
            )
            setExemptions.invoke(
                runtime,
                arrayOf(
                    "Landroid/hardware/input/InputManager;",
                    "Landroid/hardware/display/",
                    "Landroid/view/MotionEvent;",
                    "Landroid/view/InputEvent;",
                    "Landroid/app/ActivityTaskManager;",
                    "Landroid/app/ActivityManager;",
                    "Landroid/app/ActivityManager$",
                    "Landroid/app/IActivityManager;",
                    "Landroid/app/IActivityManager$",
                    "Landroid/app/IApplicationThread;",
                    "Landroid/app/ProfilerInfo;",
                    "Landroid/app/NotificationManager;",
                    "Landroid/os/ServiceManager;",
                    "Landroid/app/ContentProviderHolder;",
                    "Landroid/content/AttributionSource;",
                    "Landroid/content/AttributionSource$",
                    "Landroid/service/notification/",
                    "Landroid/app/TaskInfo;",
                    "Landroid/media/session/"
                )
            )
            AppLog.logI("HiddenApiAccess 已申请隐藏 API 豁免")
        }.onFailure {
            AppLog.logW("HiddenApiAccess 隐藏 API 豁免不可用：${it.message}")
        }
    }
}
