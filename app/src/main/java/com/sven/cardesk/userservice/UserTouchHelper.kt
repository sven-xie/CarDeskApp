package com.sven.cardesk.userservice

import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Method

object UserTouchHelper {

    private const val TAG = "UserTouchHelper"

    /**
     * InputManager.INJECT_INPUT_EVENT_MODE_ASYNC。
     *
     * <p>CarPhoneExtention 的实机结论：DOWN / UP 用 WAIT_FOR_FINISH 会让注入
     * 线程阻塞在目标 App 主线程上，视频解码 / 页面切换时尤其明显，后续
     * MOVE 与 UP 排队后一次性涌入，手感发滞且可能触发 ANR。APP 侧本来就
     * 用单线程按顺序提交事件，ASYNC 不会打乱手势顺序。</p>
     */
    const val INJECT_MODE_ASYNC = 0

    private val displays = HashMap<Int, VirtualDisplay>()
    private var setDisplayIdMethod: Method? = null
    private var injectInputEventMethod: Method? = null
    private var getDisplayIdMethod: Method? = null
    private var getDisplayIdResolved = false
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

            val action = when (event) {
                is MotionEvent -> event.actionMasked
                is KeyEvent -> event.action
                else -> -1
            }

            // 记录事件实际携带的 displayId 与虚拟屏尺寸：用于确认 setDisplayId
            // 是否真的生效，以及坐标是否落在了 display 边界之外。
            // MOVE 频率高，这里跳过诊断代码（反射 / 同步取 VirtualDisplay），
            // 否则每次滑动都要多花时间，注入线程更容易积压。
            var displayInfo = ""
            if (event is MotionEvent && action != MotionEvent.ACTION_MOVE) {
                val display = synchronized(displays) { displays[displayId] }?.display
                val pointerInfo = " pointers=${event.pointerCount}" +
                        " ids=${(0 until event.pointerCount).joinToString { event.getPointerId(it).toString() }}" +
                        " index=${event.actionIndex}"
                if (display != null) {
                    val eventDisplayId = getEventDisplayId(event)
                    displayInfo = " eventDisplayId=$eventDisplayId" +
                            " display=${display.width}x${display.height}" + pointerInfo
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
                } else {
                    displayInfo = pointerInfo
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
            val mode = INJECT_MODE_ASYNC
            val result = synchronized(injectLock) {
                inputMethod.invoke(inputManager, event, mode)
            }
            // mode=ASYNC 时 result=true 只代表“事件已进入 InputDispatcher 队列”，
            // 不代表目标应用真的收到了。DOWN / UP 因此改用同步模式，
            // 让 result 反映系统真实的注入结果（false 表示事件被丢弃）。
            if (result != true) {
                Log.w(
                    TAG,
                    "injectInputEvent dropped displayId=$displayId action=$action " +
                            "mode=$mode deviceId=${event.deviceId} " +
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
                            "mode=$mode$point result=true"
                )
            }
            result == true
        } catch (throwable: Throwable) {
            Log.w(TAG, "injectInputEvent error displayId=$displayId", throwable)
            false
        }
    }

    /** 缓存 InputEvent.getDisplayId() 的反射方法，避免每个事件重复查找。 */
    private fun getEventDisplayId(event: InputEvent): Int? {
        var method = getDisplayIdMethod
        if (!getDisplayIdResolved) {
            method = runCatching {
                InputEvent::class.java.getMethod("getDisplayId")
            }.getOrNull()
            getDisplayIdMethod = method
            getDisplayIdResolved = true
        }
        return runCatching { method?.invoke(event) as? Int }.getOrNull()
    }

}