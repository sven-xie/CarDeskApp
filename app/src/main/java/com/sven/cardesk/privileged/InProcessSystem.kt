package com.sven.cardesk.privileged

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.sven.cardesk.core.log.AppLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 系统签名模式下 APP 进程内完成的 Activity / 任务栈能力。
 *
 * <p>APP 持有 START_ACTIVITIES_FROM_BACKGROUND 等权限，可直接用
 * ActivityOptions#setLaunchDisplayId 在虚拟屏启动 Activity，无需 MySuperServer。</p>
 */
object InProcessSystem {

    private const val TAG = "InProcessSystem"
    private const val START_ACTIVITY_TIMEOUT_MS = 3_000L

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 在指定 display 上启动 Activity。 */
    fun startActivity(context: Context, intent: Intent, displayId: Int): Boolean {
        if (displayId <= 0) return false
        val runnable = {
            runCatching {
                // 优先使用当前 RESUMED Activity：没有 START_ACTIVITIES_FROM_BACKGROUND
                // 权限时，从前台 Activity 启动仍然可用。
                val target = context as? Activity
                    ?: com.sven.cardesk.utils.LifecycleUtils.getResumedActivity()
                    ?: context
                val options = ActivityOptions.makeBasic()
                    .setLaunchDisplayId(displayId)
                    .toBundle()
                if (target !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                target.startActivity(intent, options)
                true
            }.onFailure {
                AppLog.logW(
                    "$TAG startActivity displayId=$displayId " +
                            "component=${intent.component} 失败：${it.message}"
                )
            }.getOrDefault(false)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runnable()
        }
        // startActivity 应该在主线程执行；后台调用方等待一次主线程结果。
        val latch = CountDownLatch(1)
        var result = false
        mainHandler.post {
            result = runnable()
            latch.countDown()
        }
        runCatching { latch.await(START_ACTIVITY_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return result
    }

}
