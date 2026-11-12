//package com.sven.cardesk.widget.host
//
//import android.content.Context
//import android.content.pm.PackageManager
//import android.os.Handler
//import android.os.Looper
//import android.os.SystemClock
//import com.sven.cardesk.core.display.SecondaryDisplayManager
//
///**
// * 窗口与系统任务之间的辅助逻辑：窗口尺寸变化后同步目标任务尺寸。
// *
// * <p>不再做周期性 pinTasksToDisplay 检测；任务启动到虚拟屏由 UserService
// * 直接完成。</p>
// */
//class WindowTaskHelper(private val context: Context) {
//
//    private val handler = Handler(Looper.getMainLooper())
//    private var pendingResize: Runnable? = null
//    private var lastResizeAt = 0L
//    private var latestResizeDisplayId = -1
//    private var latestResizeWidth = 0
//    private var latestResizeHeight = 0
//
//    /**
//     * 窗口尺寸变化后同步放大 / 缩小目标任务。
//     *
//     * <p>使用“首次立即执行 + 间隔内合并最后一次”的节流策略，既能让 resize
//     * 及时生效，又不会在拖动窗口时高频调用系统接口。</p>
//     */
//    fun scheduleResize(displayId: Int, width: Int, height: Int) {
//        latestResizeDisplayId = displayId
//        latestResizeWidth = width
//        latestResizeHeight = height
//        val now = SystemClock.elapsedRealtime()
//        val elapsed = now - lastResizeAt
//        if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
//            lastResizeAt = now
//            performResize(displayId, width, height)
//        }
//        if (pendingResize != null) return
//        val delay = if (elapsed >= TASK_RESIZE_INTERVAL_MS) {
//            TASK_RESIZE_INTERVAL_MS
//        } else {
//            TASK_RESIZE_INTERVAL_MS - elapsed
//        }
//        val runnable = Runnable {
//            pendingResize = null
//            lastResizeAt = SystemClock.elapsedRealtime()
//            performResize(
//                latestResizeDisplayId,
//                latestResizeWidth,
//                latestResizeHeight
//            )
//        }
//        pendingResize = runnable
//        handler.postDelayed(runnable, delay)
//    }
//
//    private fun performResize(displayId: Int, width: Int, height: Int) {
//        if (displayId <= 0 || width <= 0 || height <= 0) return
//        if (context.checkSelfPermission("android.permission.MANAGE_ACTIVITY_TASKS") ==
//            PackageManager.PERMISSION_GRANTED
//        ) {
//            SecondaryDisplayManager.resizeTaskOnDisplay(displayId, width, height)
//        }
//    }
//
//    fun cancelAll() {
//        pendingResize?.let { handler.removeCallbacks(it) }
//        pendingResize = null
//    }
//
//    private companion object {
//        const val TASK_RESIZE_INTERVAL_MS = 50L
//    }
//}
