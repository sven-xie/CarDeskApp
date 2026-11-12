package com.sven.cardesk.userservice

import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Method

object UserTouchHelper {

    private const val TAG = "UserTouchHelper"

    /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC */
    const val INJECT_MODE_ASYNC = 0

    /** InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH */
    const val INJECT_MODE_WAIT_FOR_FINISH = 2

    private val displays = HashMap<Int, VirtualDisplay>()
    private var setDisplayIdMethod: Method? = null
    private var injectInputEventMethod: Method? = null
    private var inputManager: Any? = null

    /** 串行化注入：多个 Binder 线程同时注入会让 InputDispatcher 收到错乱的事件流。 */
    private val injectLock = Any()

    fun injectInputEvent(event: InputEvent, displayId: Int): Boolean {
        return try {
            var setDisplayId = setDisplayIdMethod
            if (setDisplayId == null) {
                setDisplayId = runCatching {
                    InputEvent::class.java.getMethod(
                        "setDisplayId",
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull() ?: runCatching {
                    MotionEvent::class.java.getMethod(
                        "setDisplayId",
                        Int::class.javaPrimitiveType
                    )
                }.getOrNull()
                setDisplayIdMethod = setDisplayId
            }
            if (setDisplayId == null) {
                Log.w(TAG, "injectInputEvent setDisplayId unavailable")
                return false
            }
            setDisplayId.invoke(event, displayId)

            // 记录事件实际携带的 displayId 与虚拟屏尺寸：用于确认 setDisplayId
            // 是否真的生效，以及坐标是否落在了 display 边界之外。
            var displayInfo = ""
            if (event is MotionEvent) {
                val display = synchronized(displays) { displays[displayId] }?.display
                if (display != null) {
                    val eventDisplayId = runCatching {
                        InputEvent::class.java.getMethod("getDisplayId").invoke(event) as? Int
                    }.getOrNull()
                    displayInfo = " eventDisplayId=$eventDisplayId" +
                            " display=${display.width}x${display.height}"
                    if (event.x < 0f || event.y < 0f ||
                        event.x > display.width || event.y > display.height
                    ) {
                        Log.w(
                            TAG,
                            "injectInputEvent out of display bounds displayId=$displayId " +
                                    "x=${event.x} y=${event.y} " +
                                    "display=${display.width}x${display.height}"
                        )
                    }
                }
            }

            var inputMethod = injectInputEventMethod
            if (inputMethod == null || this.inputManager == null) {
                val inputManagerClass = Class.forName("android.hardware.input.InputManager")
                val manager = inputManagerClass.getMethod("getInstance").invoke(null)
                inputMethod = inputManagerClass.getMethod(
                    "injectInputEvent",
                    android.view.InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                this.inputManager = manager
                this.injectInputEventMethod = inputMethod
            }
            val result = synchronized(injectLock) {
                inputMethod.invoke(inputManager, event, injectMode(event))
            }
            // mode=ASYNC 时 result=true 只代表“事件已进入 InputDispatcher 队列”，
            // 不代表目标应用真的收到了。DOWN / UP 因此改用同步模式，
            // 让 result 反映系统真实的注入结果（false 表示事件被丢弃）。
            val action = when (event) {
                is MotionEvent -> event.actionMasked
                is KeyEvent -> event.action
                else -> -1
            }
            if (result != true) {
                Log.w(
                    TAG,
                    "injectInputEvent dropped displayId=$displayId action=$action " +
                            "mode=${injectMode(event)} deviceId=${event.deviceId} " +
                            "source=0x${event.source.toString(16)}$displayInfo"
                )
            } else if (event !is MotionEvent || action != MotionEvent.ACTION_MOVE) {
                // MOVE 事件频率高，全部打日志会拖慢注入线程（logd 同步写入），
                // 只保留 DOWN / UP / KEY 的关键日志。
                val point = if (event is MotionEvent) {
                    " x=${event.x} y=${event.y} pointers=${event.pointerCount}" + displayInfo
                } else {
                    ""
                }
                Log.d(
                    TAG,
                    "injectInputEvent displayId=$displayId action=$action " +
                            "mode=${injectMode(event)}$point result=true"
                )
            }
            result == true
        } catch (throwable: Throwable) {
            Log.w(TAG, "injectInputEvent error displayId=$displayId", throwable)
            false
        }
    }

    /**
     * MOVE 用 ASYNC，避免每帧同步等待 InputDispatcher；
     * DOWN / UP / CANCEL 用 WAIT_FOR_FINISH，等目标 App 真正处理完再返回。
     *
     * <p>这正是系统 `input` 命令使用的模式。只等“分发完成”（WAIT_FOR_RESULT）
     * 时，快速点击在目标 App 主线程繁忙的情况下仍可能被 App 侧忽略；等 App
     * 处理完成可以保证 DOWN / UP 严格按顺序被消费，点击不会丢。</p>
     */
    private fun injectMode(event: InputEvent): Int {
        return if (event is MotionEvent && event.actionMasked == MotionEvent.ACTION_MOVE) {
            INJECT_MODE_ASYNC
        } else {
            INJECT_MODE_WAIT_FOR_FINISH
        }
    }
}