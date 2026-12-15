package com.sven.cardesk.ui.helper

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.sven.cardesk.adb.AdbPairService

/**
 * APP 前后台状态监听。
 *
 * 通过 Activity 启动 / 停止计数判断 APP 是否完全退到后台；
 * 退到后台时展示桌面悬浮球，回到前台时立即隐藏。
 */
object AppForegroundTracker {

    private var startedActivities = 0
    private var initialized = false

    fun init(application: Application) {
        if (initialized) return
        initialized = true
        application.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    if (startedActivities == 1) {
                        AppFloatingBubble.allow()
                        AppFloatingBubble.hide()
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    // 无线调试配对完成后，用户回到 APP 时自动收起配对结果通知；
                    // 配对流程进行中时该方法会保留常驻通知。
                    runCatching {
                        AdbPairService.dismissResultNotificationIfNeeded(activity.applicationContext)
                    }
                }

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) {
                    if (startedActivities > 0) {
                        startedActivities--
                    }
                    if (startedActivities == 0) {
                        AppFloatingBubble.show(activity.applicationContext)
                    }
                }

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle
                ) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            }
        )
    }
}
