package com.sven.cardesk.superserver

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.IInputManager
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.superserver.touch.Pointer
import com.sven.cardesk.superserver.touch.PointersState
import com.sven.cardesk.userservice.UserServiceClient
import com.sven.cardesk.utils.Utils
import java.lang.reflect.Method
import java.util.concurrent.Executor
import kotlin.getValue

object ShizukuApiHelper {

    private val mActivityManager: Any by lazy {
        Class.forName("android.app.IActivityManager\$Stub")
            .getDeclaredMethod("asInterface", IBinder::class.java)(
            null,
            ShizukuBinderWrapper(
                SystemServiceHelper.getSystemService(
                    Context.ACTIVITY_SERVICE
                )
            )
        )
    }

    private val mDisplayManager: Any by lazy {
        Class.forName("android.hardware.display.IDisplayManager\$Stub")
            .getDeclaredMethod("asInterface", IBinder::class.java)(
            null,
            ShizukuBinderWrapper(
                SystemServiceHelper.getSystemService(
                    Context.DISPLAY_SERVICE
                )
            )
        )
    }

    private val mInputManager: IInputManager by lazy {
        // APP 进程可能是由 MySuperServer 的 Provider 拉起的，未经过
        // AppInitializer 时这里补一次隐藏 API 豁免，确保 setDisplayId 可用。
        HiddenApiAccess.allow()
        IInputManager.Stub.asInterface(
            ShizukuBinderWrapper(SystemServiceHelper.getSystemService("input"))
        )
    }


    fun createVirtualDisplay(
        pkgName: String,
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
        flag: Int
    ): VirtualDisplay? {
        try {
            val iCmClass =
                Class.forName("android.hardware.display.IDisplayManager")

            // 3. 构建 VirtualDisplayConfig（也是隐藏类）
            val configClass =
                Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = configClass.getConstructor(
                String::class.java,
                Int::class.java,
                Int::class.java,
                Int::class.java
            )
                .newInstance(pkgName, width, height, dpi)

            val setFlagsMethod = configClass.getMethod("setFlags", Int::class.java)
            setFlagsMethod.invoke(
                builder,
                flag
            )

            val setSurfaceMethod = configClass.getMethod("setSurface", Surface::class.java)
            setSurfaceMethod.invoke(
                builder,
                surface
            )

            // 构建 config 对象
            val config = configClass.getMethod("build").invoke(builder)


            val virtualDisplayCallbackClass =
                Class.forName("android.hardware.display.DisplayManagerGlobal\$VirtualDisplayCallback")
            val virtualDisplayCallback = try {
                val ctor = virtualDisplayCallbackClass.getConstructor(
                    VirtualDisplay.Callback::class.java,
                    Executor::class.java,
                )
                ctor.isAccessible = true
                ctor.newInstance(null, null)
            } catch (t: Throwable) {
                val ctor = virtualDisplayCallbackClass.getConstructor(
                    VirtualDisplay.Callback::class.java,
                    Handler::class.java,
                )
                ctor.isAccessible = true
                ctor.newInstance(null, null)
            }

            // Android11及其以上的都是一样的参数；只适配Android11及其以上；
            val createVirtualDisplayMethod = iCmClass.getMethod(
                "createVirtualDisplay",
                Class.forName("android.hardware.display.VirtualDisplayConfig"),
                Class.forName("android.hardware.display.IVirtualDisplayCallback"),
                Class.forName("android.media.projection.IMediaProjection"),
                String::class.java
            )

            val displayId = createVirtualDisplayMethod.invoke(
                mDisplayManager,
                config,
                virtualDisplayCallback,
                null,
                "shell"
            )
            AppLog.logI("ShizukuApiHelper startShare displayId=$displayId")

            if (displayId is Int) {
                val displayManager =
                    Utils.getContext().getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val display = displayManager.getDisplay(displayId)

                val clazz = Class.forName("android.hardware.display.DisplayManagerGlobal")
                val displayManagerGlobal = clazz.getDeclaredMethod("getInstance").invoke(null)

//                val virtualDisplayClazz = Class.forName("android.hardware.display.VirtualDisplay")
                var virtualDisplay: VirtualDisplay? = null
                try {
                    val methodGetInstance = VirtualDisplay::class.java.getDeclaredConstructor(
                        clazz,
                        Display::class.java,
                        Class.forName("android.hardware.display.IVirtualDisplayCallback"),
                        Surface::class.java
                    )
                    virtualDisplay = methodGetInstance.newInstance(
                        displayManagerGlobal,
                        display,
                        virtualDisplayCallback,
                        surface
                    ) as VirtualDisplay
                } catch (t: Throwable) {
                    val methodGetInstance = VirtualDisplay::class.java.getDeclaredConstructor(
                        clazz,
                        Display::class.java,
                        Class.forName("android.hardware.display.IVirtualDisplayCallback"),
                        Surface::class.java,
                        Context::class.java
                    )
                    virtualDisplay = methodGetInstance.newInstance(
                        displayManagerGlobal,
                        display,
                        virtualDisplayCallback,
                        surface,
                        null
                    ) as VirtualDisplay
                }
                return virtualDisplay
            }

        } catch (t: Throwable) {
            t.printStackTrace()
            AppLog.logI("ShizukuApiHelper startShare error=$t")
        }
        return null
    }


    @SuppressLint("DiscouragedPrivateApi", "SoonBlockedPrivateApi")
    fun getDisplayTokenFromVirtualDisplay(virtualDisplay: Any): IBinder? {
        return try {
            val vdmClass = Class.forName("android.hardware.display.VirtualDisplay")
            val field = try {
                vdmClass.getDeclaredField("mDisplayToken")
            } catch (e: NoSuchFieldException) {
                vdmClass.getDeclaredField("mToken")
            }
            field.isAccessible = true
            field.get(virtualDisplay) as? IBinder
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }


    private val pointersState: PointersState = PointersState()
    private var setDisplayIdMethod: Method? = null

    private fun ensureSetDisplayIdMethod(): Method? {
        // 确保 AppInitializer 未执行时也已申请隐藏 API 豁免。
        HiddenApiAccess.allow()
        setDisplayIdMethod?.let { return it }
        setDisplayIdMethod = runCatching {
            MotionEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
        }.getOrNull() ?: runCatching {
            // Android 15/16 上 MotionEvent 可能不再暴露该方法，回退到父类 InputEvent。
            android.view.InputEvent::class.java.getMethod(
                "setDisplayId",
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
        return setDisplayIdMethod
    }

//    fun handleTouch(
//        actionTemp: Int,
//        x: Float,
//        y: Float,
//        pointerId: Int,
//        offsetTime: Int,
//        displayId: Int
//    ) {
//        var pointer: Pointer? = pointersState[pointerId]
//        var action = actionTemp
//        if (pointer == null) {
//            if (action != MotionEvent.ACTION_DOWN) {
//                return
//            }
//            pointer = pointersState.newPointer(pointerId, SystemClock.uptimeMillis() - 50)
//        }
//
//        if (pointer == null) {
//            return
//        }
//        pointer.x = x
//        pointer.y = y
//
//        val pointerCount = pointersState.update()
//
//        if (action == MotionEvent.ACTION_UP) {
//            pointersState.remove(pointerId)
//            if (pointerCount > 1) {
//                action =
//                    MotionEvent.ACTION_POINTER_UP or (pointer.id shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
//            }
//        } else if (action == MotionEvent.ACTION_DOWN) {
//            if (pointerCount > 1) {
//                action =
//                    MotionEvent.ACTION_POINTER_DOWN or (pointer.id shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
//            }
//        }
//        val event = MotionEvent.obtain(
//            pointer.downTime,
//            pointer.downTime + offsetTime,
//            action,
//            pointerCount,
//            pointersState.pointerProperties,
//            pointersState.pointerCoords,
//            0,
//            0,
//            1f,
//            1f,
//            0,
//            0,
//            InputDevice.SOURCE_TOUCHSCREEN,
//            0
//        )
//
//        touch(event, displayId)
//    }


//    fun handleTouch(event: MotionEvent, displayId: Int, scale: Float) {
//        val pointerCoords = pointersState.pointerCoords
//        val pointerProperties = pointersState.pointerProperties
//        for (i in 0 until event.pointerCount) {
//            val oldCoords = MotionEvent.PointerCoords()
//            val pointerProperty = MotionEvent.PointerProperties()
//            event.getPointerCoords(i, oldCoords)
//            event.getPointerProperties(i, pointerProperty)
//            pointerCoords[i] = oldCoords
//            pointerCoords[i]!!.apply {
//                x = oldCoords.x / scale
//                y = oldCoords.y / scale
//            }
//            pointerProperties[i] = pointerProperty
//        }
//
//        val newEvent = MotionEvent.obtain(
//            event.downTime,
//            event.eventTime,
//            event.action,
//            event.pointerCount,
//            pointerProperties,
//            pointerCoords,
//            event.metaState,
//            event.buttonState,
//            event.xPrecision,
//            event.yPrecision,
//            event.deviceId,
//            event.edgeFlags,
//            event.source,
//            event.flags
//        )
//
//        touch(newEvent, displayId)
//    }


    fun injectKey(event: KeyEvent, displayId: Int) {
        if (UserServiceClient.injectKey(event, displayId)) {
            return
        }
        AppLog.logW("ShizukuApiHelper injectKey failed displayId=$displayId keyCode=${event.keyCode}")
    }

    // ------------------------------------------------------------------
    // 触摸注入状态机
    //
    // 目标 App 的 ViewRootImpl / GestureDetector 以“DOWN -> MOVE -> UP”的完整
    // 事件流为单位处理点击。只要有一个 UP 丢失（注入失败、窗口被回收、
    // 悬浮窗失焦等），下一轮 DOWN 就会被当成“手指还没抬起”而忽略，
    // 表现为同一位置偶尔点不动。这里按 display 维护按下状态：
    //   - 没有 DOWN 的悬空 MOVE / UP 直接丢弃；
    //   - 新 DOWN 到来时如果上一轮还没结束，先补一个 CANCEL 清场；
    //   - 跳转 / 窗口销毁时主动 CANCEL。
    // ------------------------------------------------------------------

    private val touchLock = java.util.concurrent.locks.ReentrantLock()
    private val touchDownTime = HashMap<Int, Long>()
    private val touchLastEventTime = HashMap<Int, Long>()

    /**
     * 单轮手势的拖动状态。
     *
     * <p>时间轴本身完全按 CarPhoneExtention 的 `TouchEventHelper.handleTouch`
     * 处理：宿主侧传 `offTime = eventTime - downTime`，注入侧用
     * `downTime + offTime` 还原。这里额外记录拖动起点，用于在小窗口上做
     * 速度补偿（只压缩拖动阶段的时间偏移，点击 / 长按保持原样）。</p>
     */
    private class TouchGestureState(
        val downX: Float,
        val downY: Float,
    ) {
        var dragging: Boolean = false
        var dragStartOffset: Int = 0
        var lastOffset: Int = 0
        var moveCount: Int = 0
    }

    private val touchGestures = HashMap<Int, TouchGestureState>()
    private val touchLastPoint = HashMap<Int, FloatArray>()

    /**
     * 每次新手势开始前先注入一个 DOWN+CANCEL 预热。
     *
     * <p>Huawei/HarmonyOS 的 PC 多窗口模式在收到主屏（宿主窗口）触摸时，会把
     * display focus 切到主屏，虚拟屏上的 Activity 会在手势中途变成 onTop=false；
     * 随后注入到虚拟屏的触摸又把焦点切回来。两次焦点切换会吃掉部分点击。
     * 预热脉冲让焦点切换在真实手势之前完成，真实 DOWN/UP 在稳定状态下分发。</p>
     */
    private const val FOCUS_PREPULSE_ENABLED = true
    private const val FOCUS_PREPULSE_SETTLE_MS = 20L

    /** 触摸事件统一使用虚拟设备，避免携带物理触屏的 deviceId / 边缘标记。 */
    private const val VIRTUAL_TOUCH_DEVICE_ID = 0

    /** 拖动阶段做速度补偿时，注入时间戳最多落后墙钟多少毫秒（避免陈旧事件）。 */
    private const val MAX_GESTURE_TIME_LAG_MS = 2_000L

    /** 速度补偿上限，和窗口侧的补偿系数上限（2.0）保持一致。 */
    private const val MAX_TOUCH_VELOCITY_GAIN = 2.0f

    /**
     * 单次 MotionEvent 最多补发多少条历史采样。
     *
     * <p>宿主一帧内合并的采样通常只有 2~5 条；极少数情况（主线程卡顿）会更多。
     * 补发是为了让目标 App 的速度跟踪更准确，没必要把一次卡顿积累的几十条全部
     * 逐条走 Binder，限制上限避免注入线程被历史采样拖慢。</p>
     */
    private const val MAX_FORWARDED_HISTORY = 24

    /**
     * @param velocityGain 拖动阶段的时间轴压缩系数：>1 表示目标 App 算出的
     * 速度按该倍数放大，用于补偿小窗口 density 过低导致的惯性距离偏短。
     * @param dragSlopPx 判定“已经进入拖动”的位移阈值（虚拟屏像素）。
     */
    fun touch(
        sourceEvent: MotionEvent,
        displayId: Int,
        velocityGain: Float = 1f,
        dragSlopPx: Float = 0f,
    ) {
        try {
            // 宿主主线程按帧派发触摸，一个 MotionEvent 里可能带多个历史采样
            // （historySize）。之前只转发最后一个采样，目标 App 收到的 MOVE
            // 轨迹被抽稀：VelocityTracker 算出的甩动速度偏小，松手后几乎没有
            // 惯性，抖音这类列表表现为“要滑很长距离才有反应”。这里先把历史
            // 采样按原时间轴补发，再发当前点，保持完整的手势轨迹。
            if (sourceEvent.actionMasked == MotionEvent.ACTION_MOVE) {
                injectTouchHistory(sourceEvent, displayId, velocityGain, dragSlopPx)
            }
            injectTouch(sourceEvent, displayId, velocityGain, dragSlopPx)
        } catch (throwable: Throwable) {
            AppLog.logW("ShizukuApiHelper touch error displayId=$displayId: $throwable")
        } finally {
            sourceEvent.recycle()
        }
    }

    /**
     * 补发宿主的批量历史采样（同一 MotionEvent 中更早的 MOVE）。
     *
     * <p>宿主的 InputEventReceiver 会把一帧内的多个采样合并成一个事件，直接用
     * `getX()/getY()` 只拿到最后一个点。历史采样发出去后，目标 App 的
     * VelocityTracker 能拿到完整轨迹，拖动也更跟手。</p>
     */
    private fun injectTouchHistory(
        sourceEvent: MotionEvent,
        displayId: Int,
        velocityGain: Float,
        dragSlopPx: Float,
    ) {
        val historySize = sourceEvent.historySize
        if (historySize <= 0) return
        val pointerCount = sourceEvent.pointerCount
        val properties = Array(pointerCount) { MotionEvent.PointerProperties() }
        val coords = Array(pointerCount) { MotionEvent.PointerCoords() }
        for (index in 0 until pointerCount) {
            sourceEvent.getPointerProperties(index, properties[index])
            // 与最终事件保持一致：pointerId 使用连续下标。
            properties[index].id = index
            properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val firstPosition = (historySize - MAX_FORWARDED_HISTORY).coerceAtLeast(0)
        for (position in firstPosition until historySize) {
            for (index in 0 until pointerCount) {
                coords[index].apply {
                    x = sourceEvent.getHistoricalX(index, position)
                    y = sourceEvent.getHistoricalY(index, position)
                    pressure = 1f
                    size = 1f
                    orientation = 0f
                }
            }
            val event = MotionEvent.obtain(
                sourceEvent.downTime,
                sourceEvent.getHistoricalEventTime(position),
                MotionEvent.ACTION_MOVE,
                pointerCount,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                VIRTUAL_TOUCH_DEVICE_ID,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            try {
                injectTouch(event, displayId, velocityGain, dragSlopPx)
            } finally {
                event.recycle()
            }
        }
    }

    private fun injectTouch(
        sourceEvent: MotionEvent,
        displayId: Int,
        velocityGain: Float,
        dragSlopPx: Float,
    ) {
        // 和 CarPhoneExtention 的 CarLinkCastHelper.getTouchData() 一致：
        // 宿主事件相对本轮 DOWN 的毫秒偏移，注入侧用 downTime + offTime 还原。
        val offTime = (sourceEvent.eventTime - sourceEvent.downTime).toInt().coerceAtLeast(0)
        touchLock.lock()
        try {
            val action = sourceEvent.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                // 上一轮没有正常结束：先补 CANCEL，避免新 DOWN 被目标 App 忽略。
                if (touchDownTime[displayId] != null) {
                    AppLog.logW("injectTouch cancel stale gesture displayId=$displayId")
                    injectCancelLocked(displayId)
                }
                // 焦点预热：让主屏触摸造成的 display focus 切换先完成。
                if (FOCUS_PREPULSE_ENABLED) {
                    injectFocusPrepulseLocked(sourceEvent, displayId)
                }
            } else if (touchDownTime[displayId] == null) {
                // 悬空 MOVE / UP：目标侧没有对应的 DOWN，注入也会被系统丢弃。
                AppLog.logW(
                    "injectTouch drop stray displayId=$displayId action=$action " +
                            "eventTime=${sourceEvent.eventTime}"
                )
                return
            }

            val lastEventTime = touchLastEventTime[displayId] ?: 0L
            val downTime: Long
            val eventTime: Long
            if (action == MotionEvent.ACTION_DOWN) {
                // 与 TouchEventHelper.handleTouch 一致：DOWN 到达注入侧时取
                // SystemClock.uptimeMillis() 作为本轮 downTime，后续事件用
                // downTime + offTime 还原宿主采样时刻。
                downTime = SystemClock.uptimeMillis()
                // TouchEventHelper.handleTouch 的 lastInjectedEventTime 保护：
                // 即使上一轮 UP 的时间戳略超前，也保证事件时间严格递增。
                eventTime = maxOf(
                    downTime + offTime.coerceAtLeast(0),
                    lastEventTime + 1L
                )
                touchGestures[displayId] = TouchGestureState(
                    downX = sourceEvent.getX(0),
                    downY = sourceEvent.getY(0),
                )
                touchDownTime[displayId] = downTime
                touchLastEventTime[displayId] = eventTime
            } else {
                downTime = touchDownTime[displayId] ?: sourceEvent.eventTime
                val gesture = touchGestures[displayId]
                if (gesture == null) {
                    // 状态丢失时仍按 offTime 还原，至少保证事件时间可用。
                    eventTime = maxOf(
                        downTime + offTime.coerceAtLeast(0),
                        downTime,
                        lastEventTime + 1L
                    )
                    touchLastEventTime[displayId] = eventTime
                } else {
                    if (!gesture.dragging && dragSlopPx > 0f) {
                        val dx = sourceEvent.getX(0) - gesture.downX
                        val dy = sourceEvent.getY(0) - gesture.downY
                        if (dx * dx + dy * dy >= dragSlopPx * dragSlopPx) {
                            gesture.dragging = true
                            // 从“判定拖动前一个采样点”开始压缩：极快的小幅
                            // flick 可能只有一个 MOVE，这样首段位移也能补偿。
                            gesture.dragStartOffset = gesture.lastOffset
                        }
                    }
                    val gain = if (gesture.dragging) {
                        velocityGain.coerceIn(1f, MAX_TOUCH_VELOCITY_GAIN)
                    } else {
                        1f
                    }
                    // offTime 是宿主的绝对偏移。拖动阶段只压缩“拖动起点之后”
                    // 的偏移量：位移不变、时间变短，目标 App 的 VelocityTracker
                    // 会算出更大的速度，惯性距离按平方增长；点击 / 长按没有
                    // 超过拖动阈值，offTime 原样保留。
                    val mappedOffset = if (gesture.dragging && gain > 1f) {
                        val dragStart = gesture.dragStartOffset
                        val dragElapsed = (offTime - dragStart).coerceAtLeast(0)
                        dragStart + (dragElapsed / gain).toInt()
                    } else {
                        offTime
                    }
                    val now = SystemClock.uptimeMillis()
                    var mapped = downTime + mappedOffset.toLong()
                    if (mapped < now - MAX_GESTURE_TIME_LAG_MS) {
                        mapped = now - MAX_GESTURE_TIME_LAG_MS
                    }
                    eventTime = maxOf(mapped, downTime, lastEventTime + 1L)
                    if (action == MotionEvent.ACTION_MOVE) {
                        gesture.moveCount++
                    } else if (action == MotionEvent.ACTION_UP ||
                        action == MotionEvent.ACTION_CANCEL
                    ) {
                        if (gesture.dragging) {
                            val dx = sourceEvent.getX(0) - gesture.downX
                            val dy = sourceEvent.getY(0) - gesture.downY
                            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
                            val mappedMs = (eventTime - downTime).coerceAtLeast(1L)
                            AppLog.logI(
                                "ShizukuApiHelper drag displayId=$displayId " +
                                        "gain=$gain moves=${gesture.moveCount} " +
                                        "offTime=$offTime mapped=${eventTime - downTime} " +
                                        "dist=${distance.toInt()} v=${(distance * 1000 / mappedMs).toInt()}"
                            )
                        }
                    }
                    gesture.lastOffset = offTime
                    touchLastEventTime[displayId] = eventTime
                }
            }
            touchLastPoint.getOrPut(displayId) { FloatArray(2) }.apply {
                this[0] = sourceEvent.getX(0)
                this[1] = sourceEvent.getY(0)
            }

            // 统一重建事件：物理触屏的 deviceId / edgeFlags / flags / pressure
            // 复制到虚拟屏后可能被系统按“其它显示器的设备”丢弃或误判。
            // 时间轴使用上面算好的 downTime / eventTime，目标 App 的
            // VelocityTracker 才能拿到真实采样间隔与补偿后的甩动速度。
            val event = buildDisplayEvent(sourceEvent, downTime, eventTime)
            try {
                val injected = injectTouchEvent(event, displayId)
                if (action != MotionEvent.ACTION_MOVE && !injected) {
                    AppLog.logW(
                        "ShizukuApiHelper touch inject failed displayId=$displayId " +
                                "action=$action downTime=$downTime eventTime=$eventTime"
                    )
                }
            } finally {
                event.recycle()
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    touchDownTime.remove(displayId)
                    touchGestures.remove(displayId)
                    // touchLastEventTime 不清理：和 TouchEventHelper 的
                    // lastInjectedEventTime 一样，跨手势保持时间戳单调递增。
                }
            }
        } finally {
            touchLock.unlock()
        }
    }

    /** 目标窗口被销毁 / 切换时调用，清掉可能残留的按下状态。 */
    fun cancelTouch(displayId: Int) {
        if (displayId <= 0) return
        // 注入了阻塞在系统 InputDispatcher 时不阻塞调用方（通常是主线程），
        // 直接放弃补 CANCEL，display 马上就要销毁了。
        if (!touchLock.tryLock(100L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            return
        }
        try {
            injectCancelLocked(displayId)
            touchLastEventTime.remove(displayId)
            touchGestures.remove(displayId)
        } finally {
            touchLock.unlock()
        }
    }

    /**
     * 注入一次 DOWN+CANCEL 焦点预热（不会触发点击）。
     *
     * <p>Huawei/HarmonyOS 的 PC 多窗口模式收到主屏触摸时会把 display focus 切到
     * 主屏，虚拟屏上的 Activity 在手势中途变成 onTop=false；随后注入到虚拟屏的
     * 触摸又把焦点切回来。两次焦点切换会吃掉部分点击。预热让焦点切换在真实手势
     * 之前完成。</p>
     */
    private fun injectFocusPrepulseLocked(sourceEvent: MotionEvent, displayId: Int) {
        val now = SystemClock.uptimeMillis()
        val x = sourceEvent.getX(0)
        val y = sourceEvent.getY(0)
        val down = buildSinglePointerEvent(now, now, MotionEvent.ACTION_DOWN, x, y)
        try {
            injectTouchEvent(down, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("injectTouch focus prepulse down error displayId=$displayId: $throwable")
        } finally {
            down.recycle()
        }
        val cancel = buildSinglePointerEvent(now, now + 1L, MotionEvent.ACTION_CANCEL, x, y)
        try {
            injectTouchEvent(cancel, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("injectTouch focus prepulse cancel error displayId=$displayId: $throwable")
        } finally {
            cancel.recycle()
        }
        SystemClock.sleep(FOCUS_PREPULSE_SETTLE_MS)
    }

    private fun buildSinglePointerEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): MotionEvent {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            arrayOf(properties),
            arrayOf(coords),
            0,
            0,
            1f,
            1f,
            VIRTUAL_TOUCH_DEVICE_ID,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun injectCancelLocked(displayId: Int) {
        val downTime = touchDownTime.remove(displayId) ?: return
        val eventTime = maxOf(
            SystemClock.uptimeMillis(),
            (touchLastEventTime[displayId] ?: 0L) + 1L
        )
        val point = touchLastPoint[displayId]
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = point?.get(0) ?: 0f
            y = point?.get(1) ?: 0f
            pressure = 1f
            size = 1f
        }
        val cancel = MotionEvent.obtain(
            downTime,
            eventTime,
            MotionEvent.ACTION_CANCEL,
            1,
            arrayOf(properties),
            arrayOf(coords),
            0,
            0,
            1f,
            1f,
            VIRTUAL_TOUCH_DEVICE_ID,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        try {
            injectTouchEvent(cancel, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("ShizukuApiHelper cancelTouch error displayId=$displayId: $throwable")
        } finally {
            cancel.recycle()
            touchLastEventTime.remove(displayId)
            touchGestures.remove(displayId)
        }
    }

    private fun buildDisplayEvent(
        sourceEvent: MotionEvent,
        downTime: Long,
        eventTime: Long
    ): MotionEvent {
        val count = sourceEvent.pointerCount
        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        for (index in 0 until count) {
            sourceEvent.getPointerProperties(index, properties[index])
            // 和 TouchEventHelper.handleTouch 一致：注入侧使用连续的本地下标
            // 作为 pointerId，避免宿主 pointerId 不连续（抬起第一根手指后）
            // 被部分 App 当成异常指针。
            properties[index].id = index
            properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER
            sourceEvent.getPointerCoords(index, coords[index])
            coords[index].pressure = 1f
            coords[index].size = 1f
            coords[index].orientation = 0f
        }
        // 关键：这里必须使用调用方算好的 downTime / eventTime。
        // 之前误用了 sourceEvent 自带的时间戳，导致 offTime 时间轴和小窗口速度
        // 补偿全部失效（注入的仍是宿主原始时间），松手后的惯性距离依旧偏短。
        return MotionEvent.obtain(
            downTime,
            eventTime,
            sourceEvent.action,
            sourceEvent.pointerCount,
            properties,
            coords,
            sourceEvent.metaState,
            0,
            1f,
            1f,
            VIRTUAL_TOUCH_DEVICE_ID,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    private fun injectTouchEvent(event: MotionEvent, displayId: Int): Boolean {
        // 关键：APP 进程没有隐藏 API 豁免，不能稳定调用 setDisplayId。
        // 优先把事件交给 superServer 的 MyUserService，在 shell 进程内设置
        // displayId 并调用 InputManager.injectInputEvent。
        val userService = UserServiceClient.get()
        if (userService != null) {
            val result = runCatching { userService.injectTouch(event, displayId) }
            if (result.isSuccess) {
                // 服务端返回的是系统真实注入结果；false 表示系统丢弃，
                // 不能再用 APP 进程兜底重复注入一次。
                return result.getOrDefault(false)
            }
            AppLog.logW("ShizukuApiHelper touch service error displayId=$displayId: ${result.exceptionOrNull()}")
        }

        // 兜底：UserService 不可用 / 调用异常时，尝试旧的应用进程直接注入路径。
        val method = ensureSetDisplayIdMethod()
        if (method == null) {
            AppLog.logW("ShizukuApiHelper touch setDisplayId unavailable")
            return false
        }
        return runCatching {
            method.invoke(event, displayId)
            mInputManager.injectInputEvent(event, 0)
            true
        }.getOrElse {
            AppLog.logW("ShizukuApiHelper touch fallback error displayId=$displayId: $it")
            false
        }
    }
}