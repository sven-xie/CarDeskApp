package com.sven.cardesk.widget.host

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.sven.cardesk.core.display.SecondaryDisplayManager

/**
 * 窗口与系统任务之间的辅助逻辑：任务固定（pin）到虚拟屏、任务尺寸同步。
 *
 * <p>这类操作频率高且需要节流，和窗口 UI / 启动流程无关，单独放在这里，
 * 避免 [AppWindowHostView] 里堆满 Handler 与时间戳状态。</p>
 */
class WindowTaskHelper(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var pinRunnable: Runnable? = null

    private var pendingResize: Runnable? = null
    private var lastResizeAt = 0L
    private var latestResizeDisplayId = -1
    private var latestResizeWidth = 0
    private var latestResizeHeight = 0

    /**
     * 持续把目标应用的任务迁移到窗口虚拟屏。
     *
     * <p>部分 ROM 上应用会延迟创建任务 / 任务启动在主屏，需要在启动后一小段时间内
     * 反复 pin，而不能只调用一次。</p>
     */
    fun startPinning(packageName: String, displayId: Int) {
        stopPinning()
        val runnable = object : Runnable {
            override fun run() {
                if (pinRunnable !== this) return
                SecondaryDisplayManager.pinTasksToDisplay(packageName, displayId)
                handler.postDelayed(this, TASK_PIN_INTERVAL_MS)
            }
        }
        pinRunnable = runnable
        handler.post(runnable)
    }

    fun stopPinning() {
        pinRunnable?.let { handler.removeCallbacks(it) }
        pinRunnable = null
    }

    /**
     * 窗口尺寸变化后同步放大 / 缩小目标任务。
     *
     * <p>使用“首次立即执行 + 间隔内合并最后一次”的节流策略，既能让 resize
     * 及时生效，又不会在拖动窗口时高频调用系统接口。</p>
     */
    fun scheduleResize(displayId: Int, width: Int, height: Int) {
        latestResizeDisplayId = displayId
        latestResizeWidth = width
        latestResizeHeight = height
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastResizeAt
        if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            lastResizeAt = now
            performResize(displayId, width, height)
        }
        if (pendingResize != null) return
        val delay = if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
            TASK_RESIZE_INTERVAL_MS
        } else {
            TASK_RESIZE_INTERVAL_MS - elapsed
        }
        val runnable = Runnable {
            pendingResize = null
            lastResizeAt = SystemClock.elapsedRealtime()
            performResize(
                latestResizeDisplayId,
                latestResizeWidth,
                latestResizeHeight
            )
        }
        pendingResize = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun performResize(displayId: Int, width: Int, height: Int) {
        if (displayId <= 0 || width <= 0 || height <= 0) return
        if (context.checkSelfPermission("android.permission.MANAGE_ACTIVITY_TASKS") ==
            PackageManager.PERMISSION_GRANTED
        ) {
            SecondaryDisplayManager.resizeTaskOnDisplay(displayId, width, height)
        }
    }

    fun cancelAll() {
        stopPinning()
        pendingResize?.let { handler.removeCallbacks(it) }
        pendingResize = null
    }

    private companion object {
        const val TASK_PIN_INTERVAL_MS = 700L
        const val TASK_RESIZE_INTERVAL_MS = 50L
    }
}
