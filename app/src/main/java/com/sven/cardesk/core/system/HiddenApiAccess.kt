package com.sven.cardesk.core.system

import com.sven.cardesk.core.log.AppLog

/**
 * 虚拟应用窗口需要少量隐藏的系统框架方法：
 * - InputManager.injectInputEvent / MotionEvent.setDisplayId
 * - DisplayManagerGlobal / IWindowManager#setDisplayImePolicy
 * - MediaSessionManager#setOnMediaKeyListener
 * - ActivityManager 的进程 / 任务栈监听
 * - AppOpsManager#setMode（系统签名模式自动允许自身 AppOp）
 *
 * 在系统定制构建中这些方法通常可用。此豁免仅作为回退方案，
 * 用于对平台签名应用仍启用隐藏 API 过滤的系统镜像。
 */
object HiddenApiAccess {

    /** 防重入：MyApplication、SystemAppOps、UserMediaKeyRouter 都会调用。 */
    @Volatile
    private var applied = false

    fun allow() {
        if (applied) return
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
                    // 系统签名模式设置虚拟屏 DISPLAY_IME_POLICY_LOCAL。
                    "Landroid/view/IWindowManager;",
                    "Landroid/view/IWindowManager$",
                    "Landroid/app/ActivityTaskManager;",
                    "Landroid/app/ActivityManager;",
                    "Landroid/app/ActivityManager$",
                    "Landroid/app/IActivityManager;",
                    "Landroid/app/IActivityManager$",
                    "Landroid/app/IApplicationThread;",
                    "Landroid/app/ProfilerInfo;",
                    "Landroid/app/NotificationManager;",
                    // AppOpsManager#setMode：自动允许自身悬浮窗 / 修改设置。
                    "Landroid/app/AppOpsManager;",
                    // 系统签名模式在 APP 进程内注册进程 / 任务栈监听。
                    "Landroid/app/IProcessObserver;",
                    "Landroid/app/ITaskStackListener;",
                    "Landroid/os/ServiceManager;",
                    "Landroid/app/ContentProviderHolder;",
                    "Landroid/content/AttributionSource;",
                    "Landroid/content/AttributionSource$",
                    "Landroid/service/notification/",
                    "Landroid/app/TaskInfo;",
                    // 系统签名模式在 APP 进程内注册方向盘媒体键监听。
                    "Landroid/media/session/",
                    "Landroid/bluetooth/"
                )
            )
            applied = true
            AppLog.logI("HiddenApiAccess 已申请隐藏 API 豁免")
        }.onFailure {
            AppLog.logW("HiddenApiAccess 隐藏 API 豁免不可用：${it.message}")
        }
    }
}
