package com.sven.cardesk.widget.host

import android.os.SystemClock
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

    private val executor = Executors.newSingleThreadExecutor()

    /** 把宿主 View 上的触摸事件换算成虚拟屏坐标并注入。 */
    fun forwardTouch(event: MotionEvent) {
        val displayId = display.virtualDisplayDisplayId
        if (displayId <= 0) return
        if (display.displayWidth <= 0 || display.displayHeight <= 0) return
        if (display.hostWidth <= 0 || display.hostHeight <= 0) return

        // 统一通过 ShizukuApiHelper.touch 注入：ShizukuBinderWrapper 把
        // IInputManager.injectInputEvent 转发到 MySuperServer 的 shell 进程执行。
        val copy = display.transformToDisplay(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // 记录“手指在宿主 View 上的坐标”和“换算后注入到虚拟屏的坐标”，
            // 用于确认窗口 / 虚拟屏尺寸不一致时坐标是否仍然正确。
            AppLog.logI(
                "forwardTouch displayId=$displayId view=${display.hostWidth}x${display.hostHeight} " +
                        "display=${display.displayWidth}x${display.displayHeight} " +
                        "viewPoint=(${event.x},${event.y}) " +
                        "injectPoint=(${copy.x},${copy.y})"
            )
        }
        executor.execute {
            ShizukuApiHelper.touch(copy, displayId)
        }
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
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
            val up = KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0)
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
    }
}
