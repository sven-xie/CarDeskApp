package com.sven.cardesk.widget.host

import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.ShizukuApiHelper
import java.util.concurrent.Executors

/**
 * 窗口输入转发层：用户触摸与接单助手的自动点击 / 滑动 / 按键。
 *
 * <p>两路注入共用同一个单线程队列。若并发执行，InputDispatcher 会收到交错
 * 的手势流（DOWN 还没 UP 又来了 DOWN），表现就是“日志注入成功但点击没反应”。</p>
 */
class WindowInputHelper(private val display: WindowDisplayController) {

    /**
     * 用户单指点击（非滑动 / 多指手势）回调，参数是虚拟屏坐标。
     *
     * 接单助手用它学习“点击打电话按钮后页面跳转到拨号页”的位置；自动注入的
     * [tap] / [swipe] 不会触发该回调。
     */
    var onUserTap: ((Float, Float) -> Unit)? = null

    private var userDownTime = 0L
    private var userDownX = 0f
    private var userDownY = 0f
    private var userMultiTouch = false

    /**
     * 触摸注入专用线程。
     *
     * <p>每次手势会连续转发几十个 MOVE，线程若按普通优先级调度，容易被渲染 /
     * 视频解码挤占，注入间隔抖动会直接改变目标 App 算出的甩动速度。提升到
     * DISPLAY 优先级，让事件按宿主采样节奏尽快送出。</p>
     */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            // 必须在注入线程内部设置优先级；ThreadFactory 是在提交线程
            // （通常是主线程）上执行的，在那里调用会改错线程。
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            runnable.run()
        }, "WindowInput-${System.identityHashCode(this)}").apply {
            isDaemon = true
        }
    }

    /** 把宿主 View 上的触摸事件换算成虚拟屏坐标并注入。 */
    fun forwardTouch(event: MotionEvent) {
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return
        if (display.displayWidth <= 0 || display.displayHeight <= 0) return
        if (display.hostWidth <= 0 || display.hostHeight <= 0) return

        // 统一通过 ShizukuApiHelper.touch 注入：ShizukuBinderWrapper 把
        // IInputManager.injectInputEvent 转发到 MySuperServer 的 shell 进程执行。
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            bindTouchStuckListener(displayId)
        }
        val copy = display.transformToDisplay(event)
        trackUserTap(event, copy)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // 记录“手指在宿主 View 上的坐标”和“换算后注入到虚拟屏的坐标”，
            // 用于确认窗口 / 虚拟屏尺寸不一致时坐标是否仍然正确。
            AppLog.logI(
                "forwardTouch displayId=$displayId view=${display.hostWidth}x${display.hostHeight} " +
                        "display=${display.displayWidth}x${display.displayHeight} " +
                        "viewPoint=(${event.x},${event.y}) " +
                        "injectPoint=(${copy.x},${copy.y}) gain=${display.touchVelocityGain}"
            )
        }
        // 和 CarPhoneExtention 的 CarLinkCastHelper.getTouchData() 一样：
        // 宿主事件带着本轮 DOWN 的原始时间，注入侧按 downTime + offTime
        // 还原采样间隔；ShizukuApiHelper 会同时补发宿主合并掉的历史采样。
        // 小窗口 density 低，像素速度不足以产生和手机一样的惯性距离；
        // 注入时按窗口密度补偿拖动速度（点击 / 长按不补偿）。
        val velocityGain = display.touchVelocityGain
        val dragSlopPx = display.touchDragSlopPx
        executor.execute {
            ShizukuApiHelper.touch(copy, displayId, velocityGain, dragSlopPx)
        }
    }

    /**
     * 只把“短按且位移在拖动阈值内”的单指手势视为点击。
     * 滑动、三指手势、长按都不会触发接单助手的学习逻辑。
     */
    private fun trackUserTap(event: MotionEvent, copy: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                userDownTime = event.eventTime
                userDownX = copy.x
                userDownY = copy.y
                userMultiTouch = event.pointerCount > 1
            }

            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) userMultiTouch = true
            }

            MotionEvent.ACTION_UP -> {
                val duration = event.eventTime - userDownTime
                val dx = copy.x - userDownX
                val dy = copy.y - userDownY
                val slop = display.touchDragSlopPx * 2f
                if (!userMultiTouch &&
                    duration in 0..TAP_MAX_DURATION_MS &&
                    dx * dx + dy * dy <= slop * slop
                ) {
                    onUserTap?.invoke(userDownX, userDownY)
                }
                userMultiTouch = false
            }

            MotionEvent.ACTION_CANCEL -> userMultiTouch = false
        }
    }

    /** 已经注册过卡死监听的 displayId。 */
    private var stuckListenerDisplayId = -1

    /** 稳定的监听实例，避免每轮手势重复创建闭包。 */
    private val touchStuckListener: () -> Unit = { display.notifyTouchInjectionStuck() }

    /**
     * 触摸注入卡死监听按 displayId 注册。
     *
     * <p>每次手势开始都重新注册：虚拟屏释放时 ShizukuApiHelper 会清掉监听，
     * 而 displayId 又可能被新虚拟屏复用，不能只靠“id 变了才注册”。
     * 回调由 [WindowDisplayController.notifyTouchInjectionStuck] 切回主线程。</p>
     */
    private fun bindTouchStuckListener(displayId: Int) {
        if (stuckListenerDisplayId != displayId && stuckListenerDisplayId > 0) {
            ShizukuApiHelper.setTouchStuckListener(stuckListenerDisplayId, null)
        }
        stuckListenerDisplayId = displayId
        ShizukuApiHelper.setTouchStuckListener(displayId, touchStuckListener)
    }

    fun tap(x: Float, y: Float): Boolean {
        val displayId = display.virtualDisplayDisplayId
        if (displayId < 0 || display.displayWidth <= 0 || display.displayHeight <= 0) return false
        executor.execute {
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(now, now + TAP_DURATION_MS, MotionEvent.ACTION_UP, x, y, 0)
            try {
                ShizukuApiHelper.touch(down, displayId)
                Thread.sleep(TAP_DURATION_MS)
                ShizukuApiHelper.touch(up, displayId)
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val displayId = display.virtualDisplayDisplayId
        if (displayId < 0 || display.displayWidth <= 0 || display.displayHeight <= 0) return false
        val duration = durationMs.coerceIn(120L, 1_500L)
        executor.execute {
            val steps = SWIPE_STEPS
            val gap = (duration / steps).coerceAtLeast(16L)
            val downTime = SystemClock.uptimeMillis()
            try {
                for (index in 0 until steps) {
                    val fraction = index / (steps - 1f)
                    val x = startX + (endX - startX) * fraction
                    val y = startY + (endY - startY) * fraction
                    val action = when (index) {
                        0 -> MotionEvent.ACTION_DOWN
                        steps - 1 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val event = MotionEvent.obtain(
                        downTime,
                        SystemClock.uptimeMillis(),
                        action,
                        x,
                        y,
                        0
                    )
                    ShizukuApiHelper.touch(event, displayId)
                    if (index < steps - 1) Thread.sleep(gap)
                }
                Thread.sleep(150)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    fun keyTap(keyCode: Int): Boolean {
        val displayId = display.virtualDisplayDisplayId
        if (displayId < 0) return false
        executor.execute {
            val now = SystemClock.uptimeMillis()
            // 带上 SOURCE_KEYBOARD：粘贴等编辑快捷键需要键盘来源才会被
            // TextView / WebView 当作按键快捷键处理。
            val down = KeyEvent(
                now, now, KeyEvent.ACTION_DOWN, keyCode, 0,
                0, 0, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD
            )
            val up = KeyEvent(
                now, now + 20, KeyEvent.ACTION_UP, keyCode, 0,
                0, 0, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD
            )
            try {
                ShizukuApiHelper.injectKey(down, displayId)
                Thread.sleep(20)
                ShizukuApiHelper.injectKey(up, displayId)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        return true
    }

    private companion object {
        const val TAP_DURATION_MS = 35L
        const val SWIPE_STEPS = 10

        /** 用户点击最长持续时间；超过按长按处理，不参与打电话位置学习。 */
        const val TAP_MAX_DURATION_MS = 600L
    }
}
