package com.sven.cardesk.media

import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent

/**
 * 方向盘上下一曲“单击 / 双击”判定。
 *
 * 同一套逻辑同时运行在两个位置：
 * - APP 主进程（platform 签名安装、持有 SET_MEDIA_KEY_LISTENER 时）；
 * - MySuperServer 的 root / shell 进程（UserService 注册全局媒体键监听时）。
 *
 * 单击动作延迟到双击窗口结束后再执行；双击则立即触发并取消单击。
 */
class MediaKeyTapDelegate(
    private val handler: Handler,
    private val isBluetoothConnected: () -> Boolean,
    private val isKeyEnabled: (Int) -> Boolean,
    private val onSingleTap: (Int) -> Unit,
    private val onDoubleTap: (Int) -> Unit
) {

    private val consumedKeys = mutableSetOf<Int>()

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
        // 已经消费过按下事件的按键，抬起事件必须继续消费，保持监听契约。
        if (event.action == KeyEvent.ACTION_UP) {
            return consumedKeys.remove(event.keyCode)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) return consumedKeys.contains(event.keyCode)

        // 只在蓝牙连接时接管方向盘按键；未连接时保持系统默认切歌。
        if (!isBluetoothConnected()) return false
        if (!isKeyEnabled(event.keyCode)) return false

        consumedKeys.add(event.keyCode)
        onKeyTap(event.keyCode)
        return true
    }

    fun reset() {
        cancelPendingSingle()
        consumedKeys.clear()
        lastTapKey = 0
        lastTapAt = 0L
        tapCount = 0
        actionLockedUntil = 0L
    }

    private fun onKeyTap(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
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
        const val DOUBLE_TAP_WINDOW_MS = 400L

        /** 双击动作触发后吞掉后续多余按键的时间，避免连按三次重复触发。 */
        private const val ACTION_LOCK_MS = 600L
    }
}
