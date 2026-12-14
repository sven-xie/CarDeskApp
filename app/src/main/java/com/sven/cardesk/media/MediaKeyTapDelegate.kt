package com.sven.cardesk.media

import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import com.sven.cardesk.userservice.UserMyLogUtils

/**
 * 方向盘上下一曲“单击 / 双击”判定。
 *
 * 运行在 MySuperServer 的 root / shell 进程中，由
 * [com.sven.cardesk.userservice.UserMediaKeyRouter] 使用。
 *
 * 不检查蓝牙连接状态：监听端收到按键即按单击 / 双击处理。
 * 单击动作延迟到双击窗口结束后再执行；双击则立即触发并取消单击。
 */
class MediaKeyTapDelegate(
    private val handler: Handler,
    private val isKeyEnabled: (Int) -> Boolean,
    private val onSingleTap: (Int) -> Unit,
    private val onDoubleTap: (Int) -> Unit
) {

    private var pendingSingleKey = 0
    private var pendingSingleAction: Runnable? = null

    private var lastTapKey = 0
    private var lastTapAt = 0L
    private var tapCount = 0
    private var actionLockedUntil = 0L

    /**
     * @return true 表示消费该事件，不再交给系统音乐。
     */
    fun handle(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_MEDIA_NEXT &&
            event.keyCode != KeyEvent.KEYCODE_MEDIA_PREVIOUS
        ) {
            return false
        }
        UserMyLogUtils.logI(
            "MediaKeyTapDelegate handle key code=${event.keyCode} action=${event.action}"
        )

        if (!isKeyEnabled(event.keyCode)) return false

        // 长按方向盘 / 蓝牙按键时系统会持续派发 repeatCount>0 的 ACTION_DOWN。
        // 这些重复事件不能参与单击 / 双击计数，否则按一次长按就会被当成双击，
        // 触发语音唤醒或自动确认订单。这里只消费，不计数。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            onKeyTap(event.keyCode)
        }
        return true
    }

    fun reset() {
        cancelPendingSingle()
        lastTapKey = 0
        lastTapAt = 0L
        tapCount = 0
        actionLockedUntil = 0L
    }

    private fun onKeyTap(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        UserMyLogUtils.logI("MediaKeyTapDelegate onKeyTap keyCode=$keyCode")
        if (now < actionLockedUntil) return
        if (lastTapKey == keyCode && now - lastTapAt <= DOUBLE_TAP_WINDOW_MS) {
            tapCount++
            lastTapAt = now
            if (tapCount >= 2) {
                cancelPendingSingle()
                lastTapKey = 0
                lastTapAt = 0L
                tapCount = 0
                actionLockedUntil = now + ACTION_LOCK_MS
                onDoubleTap(keyCode)
            }
            return
        }

        // 换键或间隔过长：先把上一个按键的单击动作结算掉。
        flushPendingSingle()
        lastTapKey = keyCode
        lastTapAt = now
        tapCount = 1
        scheduleSingleAction(keyCode)
    }

    private fun scheduleSingleAction(keyCode: Int) {
        pendingSingleKey = keyCode
        val runnable = Runnable {
            if (pendingSingleKey != keyCode) return@Runnable
            pendingSingleAction = null
            pendingSingleKey = 0
            lastTapKey = 0
            lastTapAt = 0L
            tapCount = 0
            onSingleTap(keyCode)
        }
        pendingSingleAction = runnable
        handler.postDelayed(runnable, DOUBLE_TAP_WINDOW_MS)
    }

    private fun cancelPendingSingle() {
        pendingSingleAction?.let { handler.removeCallbacks(it) }
        pendingSingleAction = null
        pendingSingleKey = 0
    }

    private fun flushPendingSingle() {
        val keyCode = pendingSingleKey
        if (keyCode == 0) return
        cancelPendingSingle()
        lastTapKey = 0
        lastTapAt = 0L
        tapCount = 0
        onSingleTap(keyCode)
    }

    companion object {
        /** 判定“短时间连续点击”的窗口；也是单击转发的延迟时间。 */
        const val DOUBLE_TAP_WINDOW_MS = 500L

        /** 双击动作触发后吞掉后续多余按键的时间，避免连按三次重复触发。 */
        private const val ACTION_LOCK_MS = 600L
    }
}
