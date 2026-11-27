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
     * 单轮手势的拖动状态 + 注入侧指针映射。
     *
     * <p>多指手势（高德地图双指缩放）里，pointerId 必须在整轮手势内保持不变。
     * 宿主抬起第一根手指后，剩余手指仍然是按下状态；如果注入时把 pointerId
     * 重新编号成 0，目标系统记录的指针集合就会和注入事件对不上，
     * ACTION_POINTER_UP / ACTION_UP 会被丢弃，并让该 display 的触摸状态一直
     * 卡在“有手指按下”，后续所有 DOWN 都会被系统忽略。</p>
     */
    private class TouchGestureState(
        val downX: Float,
        val downY: Float,
    ) {
        var dragging: Boolean = false
        var dragStartOffset: Int = 0
        var lastOffset: Int = 0
        var moveCount: Int = 0

        /** 宿主 pointerId -> 注入 pointerId。整轮手势内保持不变。 */
        val pointerIdMap = HashMap<Int, Int>()

        /** 目标系统当前认为仍按下的注入 pointerId，用于分配新的连续 id。 */
        val activePointerIds = HashSet<Int>()

        /** 本轮手势内连续被系统丢弃的事件数量（注入成功一次就清零）。 */
        var failedInjectCount: Int = 0

        /**
         * 本轮手势已经判定为不可恢复（结构性事件被丢弃 / 连续失败）。
         *
         * <p>置位后，属于这一轮手势的后续 MOVE / UP 全部静默丢弃，不再反复
         * 注入、反复补 CANCEL；等下一次 DOWN 再统一恢复。</p>
         */
        var aborted: Boolean = false

        fun describePointers(): String =
            "host=${pointerIdMap.entries.joinToString { "${it.key}->${it.value}" }} " +
                    "active=${activePointerIds.joinToString()} " +
                    "aborted=$aborted failed=$failedInjectCount"
    }

    /**
     * 目标系统当前“确实按下过、且可能还没抬起”的手势。
     *
     * <p>只有注入成功的事件才会更新这里，所以它记录的是目标 InputDispatcher
     * 里真实存在的指针集合。补 CANCEL 必须严格按这个集合构造：宿主事件里可能
     * 包含目标从未收到过 POINTER_DOWN 的指针（典型场景是三指手势被
     * WindowBoardView 接管，第三根手指的下发被吞掉），把未知 pointerId 塞进
     * CANCEL 会被系统丢弃，触摸状态就永远清不掉。</p>
     */
    private class PendingGesture(val downTime: Long) {
        /** 注入 pointerId -> 最后坐标。 */
        val points = LinkedHashMap<Int, FloatArray>()
    }

    private val touchGestures = HashMap<Int, TouchGestureState>()

    /** displayId -> 目标系统里尚未结束的手势。补 CANCEL 的唯一依据。 */
    private val touchPendingGestures = HashMap<Int, PendingGesture>()

    /** displayId -> 连续被丢弃的 DOWN 数量。 */
    private val touchDownFailures = HashMap<Int, Int>()

    /** displayId -> 连续被丢弃的补发 CANCEL 数量。 */
    private val touchCancelFailures = HashMap<Int, Int>()

    /**
     * displayId -> 触摸卡死监听。
     *
     * <p>某个 display 上手势连续被系统丢弃、且补发 CANCEL 也失败时回调，
     * 由窗口层决定如何恢复（重建目标窗口的输入焦点）。</p>
     */
    private val touchStuckListeners = HashMap<Int, () -> Unit>()
    private val touchStuckReportedAt = HashMap<Int, Long>()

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

    /**
     * 注入事件使用的 deviceId。
     *
     * `adb shell input` 使用的是真实触摸屏设备 id（InputDevice.getDeviceIds() 中
     * 支持 SOURCE_TOUCHSCREEN 的那个），不是 0。本机 ROM（T70Pro / Android 16）对
     * deviceId=0 的注入触摸只分发给应用窗口、不会命中输入法窗口：表现为点键盘时
     * 键盘直接消失、无法输入。这里跟随系统 input 命令的做法。
     */
    private val injectionTouchDeviceId: Int by lazy {
        runCatching {
            InputDevice.getDeviceIds().firstOrNull { id ->
                InputDevice.getDevice(id)?.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) == true
            } ?: VIRTUAL_TOUCH_DEVICE_ID
        }.getOrDefault(VIRTUAL_TOUCH_DEVICE_ID).also {
            AppLog.logI("ShizukuApiHelper injectionTouchDeviceId=$it")
        }
    }

    /** 拖动阶段做速度补偿时，注入时间戳最多落后墙钟多少毫秒（避免陈旧事件）。 */
    private const val MAX_GESTURE_TIME_LAG_MS = 2_000L

    /** 速度补偿上限，和窗口侧的补偿系数上限（2.0）保持一致。 */
    private const val MAX_TOUCH_VELOCITY_GAIN = 2.0f

    /**
     * 一轮手势内被系统丢弃多少个事件后，判定这条事件流已经不可用。
     *
     * <p>正常注入偶尔会因为窗口切换丢一两个 MOVE；连续丢弃说明目标 display 的
     * 触摸状态已经和注入侧不一致（例如上一轮的 UP 被丢弃），继续灌 MOVE 只会
     * 让注入线程排队，必须主动补 CANCEL 收尾。</p>
     */
    private const val MAX_FAILED_EVENTS_PER_GESTURE = 3

    /** 连续多少个 DOWN 被丢弃后判定 display 触摸卡死。 */
    private const val MAX_FAILED_DOWNS_BEFORE_STUCK = 2

    /**
     * 连续多少次补发 CANCEL 都被丢弃后判定 display 触摸卡死。
     *
     * <p>单次失败可能只是“系统已经没有这轮手势了”（比如 UP 实际已分发，
     * 只是异步结果不可靠），再用一次失败确认后才触发窗口层恢复。</p>
     */
    private const val MAX_FAILED_CANCELS_BEFORE_STUCK = 2

    /** “触摸卡死”回调的最小间隔，避免频繁触发窗口层的恢复动作。 */
    private const val TOUCH_STUCK_REPORT_INTERVAL_MS = 3_000L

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
     * @param allowFocusPrepulse 是否允许注入焦点预热（DOWN+CANCEL）。
     * 键盘（输入法）可见时必须为 false：预热里的 CANCEL 会被输入法当成取消手势，
     * 表现就是“点键盘键盘就消失、无法输入”。
     * @return false 表示本次事件被系统丢弃（调用方可据此判断窗口触摸是否失效）。
     */
    fun touch(
        sourceEvent: MotionEvent,
        displayId: Int,
        velocityGain: Float = 1f,
        dragSlopPx: Float = 0f,
        allowFocusPrepulse: Boolean = true,
    ): Boolean {
        try {
            // 多指手势只关心“两根手指的相对位移”，不做速度补偿：双指缩放没有
            // 惯性，压缩时间轴反而会让两根手指的采样间隔异常，更容易被系统
            // 判定成非法事件流。
            val multiPointer = sourceEvent.pointerCount > 1
            val gain = if (multiPointer) 1f else velocityGain
            val slop = if (multiPointer) 0f else dragSlopPx
            // 宿主主线程按帧派发触摸，一个 MotionEvent 里可能带多个历史采样
            // （historySize）。之前只转发最后一个采样，目标 App 收到的 MOVE
            // 轨迹被抽稀：VelocityTracker 算出的甩动速度偏小，松手后几乎没有
            // 惯性，抖音这类列表表现为“要滑很长距离才有反应”。这里先把历史
            // 采样按原时间轴补发，再发当前点，保持完整的手势轨迹。
            // 多指事件不做补发：缩放不需要速度精度，少注入一半事件能让指针
            // 状态机更稳定。
            if (!multiPointer && sourceEvent.actionMasked == MotionEvent.ACTION_MOVE) {
                injectTouchHistory(sourceEvent, displayId, gain, slop, allowFocusPrepulse)
            }
            return injectTouch(sourceEvent, displayId, gain, slop, allowFocusPrepulse)
        } catch (throwable: Throwable) {
            AppLog.logW("ShizukuApiHelper touch error displayId=$displayId: $throwable")
            return false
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
        allowFocusPrepulse: Boolean,
    ) {
        val historySize = sourceEvent.historySize
        if (historySize <= 0) return
        val pointerCount = sourceEvent.pointerCount
        val properties = Array(pointerCount) { MotionEvent.PointerProperties() }
        val coords = Array(pointerCount) { MotionEvent.PointerCoords() }
        for (index in 0 until pointerCount) {
            sourceEvent.getPointerProperties(index, properties[index])
            // pointerId 原样保留（与当前事件、以及目标系统里按下的指针一致），
            // 具体到注入侧的统一映射在 injectTouch 里完成。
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
                injectionTouchDeviceId,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            try {
                injectTouch(event, displayId, velocityGain, dragSlopPx, allowFocusPrepulse)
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
        allowFocusPrepulse: Boolean,
    ): Boolean {
        // 和 CarPhoneExtention 的 CarLinkCastHelper.getTouchData() 一致：
        // 宿主事件相对本轮 DOWN 的毫秒偏移，注入侧用 downTime + offTime 还原。
        val offTime = (sourceEvent.eventTime - sourceEvent.downTime).toInt().coerceAtLeast(0)
        touchLock.lock()
        try {
            val action = sourceEvent.actionMasked

            // 上一轮手势已经判定不可恢复：属于这轮手势的后续事件全部静默丢弃，
            // 不再反复注入、反复补 CANCEL（三指接管时会把日志和注入线程刷爆）。
            // 等下一次 DOWN 再统一恢复。
            if (action != MotionEvent.ACTION_DOWN &&
                touchGestures[displayId]?.aborted == true
            ) {
                if (action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_CANCEL
                ) {
                    // 手势已作废，本地时间轴也一起结束；目标端是否还有残留由
                    // touchPendingGestures 记录，下一次 DOWN 会继续补 CANCEL。
                    clearGestureLocked(displayId)
                }
                return false
            }

            if (action == MotionEvent.ACTION_DOWN) {
                // 目标系统里可能还有上一轮没有结束的手势：先用“已确认下发”的
                // 指针集合补 CANCEL，避免新 DOWN 被当成“手指还没抬起”。
                if (touchPendingGestures[displayId] != null ||
                    touchDownTime[displayId] != null
                ) {
                    AppLog.logW(
                        "injectTouch cancel stale gesture displayId=$displayId " +
                                "pointers=${sourceEvent.pointerCount}"
                    )
                    if (!injectCancelLocked(displayId) &&
                        shouldReportStuckAfterCancel(displayId)
                    ) {
                        AppLog.logW(
                            "injectTouch stale gesture unrecoverable displayId=$displayId"
                        )
                        reportTouchStuckLocked(displayId)
                    }
                }
                // 焦点预热：让主屏触摸造成的 display focus 切换先完成。
                // 键盘可见时不能做：预热里的 CANCEL 会被输入法当成取消手势收起键盘。
                if (FOCUS_PREPULSE_ENABLED && allowFocusPrepulse) {
                    injectFocusPrepulseLocked(sourceEvent, displayId)
                }
            } else if (action == MotionEvent.ACTION_CANCEL) {
                // 宿主的 CANCEL（父控件拦截 / 三指手势被 WindowBoardView 接管）：
                // 不能照搬宿主事件里的指针集合。接管发生时第三根手指的
                // POINTER_DOWN 会被父控件吞掉，目标 App 从未收到过这个
                // pointerId；把未知指针塞进 CANCEL 会被系统整条丢弃，触摸状态
                // 就永远清不掉。这里只用“已确认下发”的指针集合补 CANCEL。
                val cancelled = injectCancelLocked(displayId)
                if (cancelled) {
                    clearGestureLocked(displayId)
                } else {
                    touchGestures[displayId]?.aborted = true
                    if (shouldReportStuckAfterCancel(displayId)) {
                        AppLog.logW(
                            "injectTouch host cancel lost displayId=$displayId " +
                                    "cancelFailures=${touchCancelFailures[displayId]}"
                        )
                        reportTouchStuckLocked(displayId)
                    }
                }
                return cancelled
            } else if (touchDownTime[displayId] == null) {
                // 悬空 MOVE / UP：目标侧没有对应的 DOWN，注入也会被系统丢弃。
                // 主动 CANCEL 收尾后剩下的 MOVE 会走到这里，MOVE 不打日志。
                if (action != MotionEvent.ACTION_MOVE) {
                    AppLog.logW(
                        "injectTouch drop stray displayId=$displayId action=$action " +
                                "pointers=${sourceEvent.pointerCount} " +
                                "eventTime=${sourceEvent.eventTime}"
                    )
                }
                return false
            }

            val lastEventTime = touchLastEventTime[displayId] ?: 0L
            val downTime: Long
            val eventTime: Long
            val gesture: TouchGestureState
            if (action == MotionEvent.ACTION_DOWN) {
                // 与 TouchEventHelper.handleTouch 一致：DOWN 到达注入侧时取
                // SystemClock.uptimeMillis() 作为本轮 downTime，后续事件用
                // downTime + offTime 还原宿主采样时刻。
                downTime = SystemClock.uptimeMillis()
                // TouchEventHelper.handleTouch 的 lastInjectedEventTime 保护：
                // 即使上一轮 UP 的时间戳略超前，也保证事件时间严格递增。
                eventTime = maxOf(downTime + offTime, lastEventTime + 1L)
                gesture = TouchGestureState(
                    downX = sourceEvent.getX(0),
                    downY = sourceEvent.getY(0),
                )
                touchGestures[displayId] = gesture
                touchDownTime[displayId] = downTime
                touchLastEventTime[displayId] = eventTime
            } else {
                downTime = touchDownTime[displayId] ?: sourceEvent.eventTime
                gesture = touchGestures[displayId] ?: TouchGestureState(
                    downX = sourceEvent.getX(0),
                    downY = sourceEvent.getY(0),
                ).also { touchGestures[displayId] = it }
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
                // 多指手势的位移 / 时间比没有物理意义，不做压缩。
                val mappedOffset = if (gesture.dragging && gain > 1f &&
                    sourceEvent.pointerCount == 1
                ) {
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
                    if (gesture.dragging && sourceEvent.pointerCount == 1) {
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

            // pointerId 在整轮手势里保持稳定，同时把多指事件 action 里编码的
            // 指针 id 一起改写。这里是“双指缩放后整个窗口触摸失效”的根因：
            // 之前每帧都把 id 重排成 0..N-1，第一根手指抬起后剩余手指的 id
            // 从 1 变成 0，目标系统的指针集合和注入事件对不上，
            // ACTION_POINTER_UP / ACTION_UP 被丢弃，该 display 会一直停在
            // “有手指按下”的状态，后续 DOWN 全部被 InputDispatcher 丢掉。
            val injectedIds = mapPointerIds(sourceEvent, gesture)

            // 统一重建事件：物理触屏的 deviceId / edgeFlags / flags / pressure
            // 复制到虚拟屏后可能被系统按“其它显示器的设备”丢弃或误判。
            // 时间轴使用上面算好的 downTime / eventTime，目标 App 的
            // VelocityTracker 才能拿到真实采样间隔与补偿后的甩动速度。
            val event = buildDisplayEvent(sourceEvent, downTime, eventTime, injectedIds)
            val injected = try {
                injectTouchEvent(event, displayId)
            } finally {
                event.recycle()
            }
            if (injected) {
                // 只有注入成功的事件才更新“目标系统里真实存在的指针集合”。
                recordDeliveredGestureLocked(
                    displayId, downTime, action, sourceEvent, injectedIds
                )
                gesture.failedInjectCount = 0
            } else {
                gesture.failedInjectCount++
                logInjectFailed(
                    displayId, sourceEvent, action, injectedIds,
                    downTime, eventTime, gesture
                )
            }

            when {
                action == MotionEvent.ACTION_POINTER_UP -> {
                    // 只有系统确认了抬起才释放 id。注入失败时目标系统里这根
                    // 手指仍然算按下，补 CANCEL 时必须把它带上。
                    if (injected) {
                        releaseLiftedPointer(gesture, sourceEvent)
                    } else {
                        gesture.aborted = true
                        abortGestureLocked(displayId, gesture, "pointer up lost")
                    }
                }

                action == MotionEvent.ACTION_POINTER_DOWN -> {
                    // 新手指的按下事件被丢弃：后续 MOVE 里多出的指针目标系统
                    // 并不知道，抬起时同样会被丢弃，直接 CANCEL 收尾更安全。
                    if (!injected) {
                        gesture.aborted = true
                        abortGestureLocked(displayId, gesture, "pointer down lost")
                    }
                }

                action == MotionEvent.ACTION_UP -> {
                    // 宿主手势结束：本地时间轴可以清掉；目标端是否真的结束
                    // 由 recordDeliveredGestureLocked 维护的 pending 状态决定。
                    clearGestureLocked(displayId)
                    if (!injected) {
                        gesture.aborted = true
                        abortGestureLocked(displayId, gesture, "touch up lost")
                    }
                }

                action == MotionEvent.ACTION_DOWN -> {
                    if (injected) {
                        touchDownFailures.remove(displayId)
                        touchCancelFailures.remove(displayId)
                    } else {
                        // DOWN 被丢弃说明该 display 的触摸当前不可用。偶发一次
                        // 可能只是窗口切换中，连续两次才认为卡死。
                        val streak = (touchDownFailures[displayId] ?: 0) + 1
                        touchDownFailures[displayId] = streak
                        if (streak >= MAX_FAILED_DOWNS_BEFORE_STUCK) {
                            AppLog.logW(
                                "injectTouch down rejected displayId=$displayId streak=$streak"
                            )
                            reportTouchStuckLocked(displayId)
                        }
                    }
                }

                !injected && gesture.failedInjectCount >= MAX_FAILED_EVENTS_PER_GESTURE -> {
                    // 一条手势里连续丢弃多个事件，说明事件流已经断开（窗口切换 /
                    // display 失焦 / 上一轮手势残留）。继续灌 MOVE 只会积压，
                    // 标记本轮手势作废并主动 CANCEL 收尾，下一次 DOWN 再恢复。
                    gesture.aborted = true
                    abortGestureLocked(displayId, gesture, "stream broken")
                }
            }
            return injected
        } finally {
            touchLock.unlock()
        }
    }

    /**
     * 记录“目标系统已经确认按下”的指针集合，补 CANCEL 时只按这个集合构造事件。
     *
     * <p>宿主事件里可能出现目标从未收到过 POINTER_DOWN 的指针：三指手势被
     * WindowBoardView 接管时，第三根手指的按下会被父控件吞掉，子 View 直接收到
     * 一个包含该指针的 ACTION_CANCEL。把未知 pointerId 塞进 CANCEL 会被系统
     * 整条丢弃，触摸状态就永远清不掉。</p>
     */
    private fun recordDeliveredGestureLocked(
        displayId: Int,
        downTime: Long,
        action: Int,
        event: MotionEvent,
        injectedIds: IntArray,
    ) {
        if (action == MotionEvent.ACTION_DOWN) {
            touchPendingGestures[displayId] = PendingGesture(downTime)
        }
        if (action == MotionEvent.ACTION_UP) {
            touchPendingGestures.remove(displayId)
            return
        }
        val pending = touchPendingGestures[displayId] ?: return
        for (index in 0 until event.pointerCount) {
            val id = injectedIds.getOrNull(index) ?: continue
            val point = pending.points[id]
            if (point == null) {
                pending.points[id] = floatArrayOf(event.getX(index), event.getY(index))
            } else {
                point[0] = event.getX(index)
                point[1] = event.getY(index)
            }
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            val index = event.actionIndex
            if (index in 0 until injectedIds.size) {
                pending.points.remove(injectedIds[index])
            }
        }
    }

    /** 手势已判定失效：用目标端真实存在的指针补 CANCEL，失败则上报卡死。 */
    private fun abortGestureLocked(
        displayId: Int,
        gesture: TouchGestureState,
        reason: String,
    ) {
        AppLog.logW(
            "injectTouch abort gesture displayId=$displayId reason=$reason " +
                    "failed=${gesture.failedInjectCount} " +
                    "pointers=${gesture.describePointers()}"
        )
        if (!injectCancelLocked(displayId) && shouldReportStuckAfterCancel(displayId)) {
            reportTouchStuckLocked(displayId)
        }
    }

    /**
     * 为本次事件分配注入侧 pointerId。
     *
     * <p>按“宿主 id 首次出现”的顺序分配 0、1、2…，同一宿主 id 在整轮手势内
     * 始终映射到同一个注入 id。指针抬起并被系统确认后 id 会被释放，同一轮
     * 手势内新按下的手指可以复用，保证注入事件里的 pointerId 始终连续、
     * 互不冲突，也不会在手势中途跳变。</p>
     */
    private fun mapPointerIds(event: MotionEvent, gesture: TouchGestureState): IntArray {
        val count = event.pointerCount
        val ids = IntArray(count)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            gesture.pointerIdMap.clear()
            gesture.activePointerIds.clear()
        }
        for (index in 0 until count) {
            val hostId = event.getPointerId(index)
            val mapped = gesture.pointerIdMap[hostId] ?: run {
                val allocated = allocateInjectedPointerId(gesture)
                gesture.pointerIdMap[hostId] = allocated
                gesture.activePointerIds.add(allocated)
                allocated
            }
            ids[index] = mapped
        }
        return ids
    }

    private fun allocateInjectedPointerId(gesture: TouchGestureState): Int {
        var candidate = 0
        while (gesture.activePointerIds.contains(candidate)) candidate++
        return candidate
    }

    private fun releaseLiftedPointer(gesture: TouchGestureState, event: MotionEvent) {
        val index = event.actionIndex
        if (index < 0 || index >= event.pointerCount) return
        val hostId = event.getPointerId(index)
        val injectedId = gesture.pointerIdMap.remove(hostId) ?: return
        gesture.activePointerIds.remove(injectedId)
    }

    private fun logInjectFailed(
        displayId: Int,
        sourceEvent: MotionEvent,
        action: Int,
        injectedIds: IntArray,
        downTime: Long,
        eventTime: Long,
        gesture: TouchGestureState,
    ) {
        // MOVE 频率高，只在连续失败到阈值时打日志，避免拖慢注入线程。
        if (action == MotionEvent.ACTION_MOVE &&
            gesture.failedInjectCount < MAX_FAILED_EVENTS_PER_GESTURE
        ) {
            return
        }
        AppLog.logW(
            "ShizukuApiHelper touch inject failed displayId=$displayId " +
                    "action=$action pointers=${sourceEvent.pointerCount} " +
                    "ids=${injectedIds.joinToString()}/${gesture.describePointers()} " +
                    "downTime=$downTime eventTime=$eventTime"
        )
    }

    /** 手势正常结束：清理按下状态，但保留最后事件时间保证时间戳持续递增。 */
    private fun clearGestureLocked(displayId: Int) {
        touchDownTime.remove(displayId)
        touchGestures.remove(displayId)
        // touchLastEventTime 不清理：和 TouchEventHelper 的
        // lastInjectedEventTime 一样，跨手势保持时间戳单调递增。
        // touchCancelFailures 也不在这里清：连续补 CANCEL 失败的计数要跨手势
        // 累计，才能判断这个 display 是否真的卡死。
    }

    /** 目标窗口被销毁 / 切换时调用，清掉可能残留的按下状态。 */
    fun cancelTouch(displayId: Int) {
        if (displayId <= 0) return
        setTouchStuckListener(displayId, null)
        touchStuckReportedAt.remove(displayId)
        touchDownFailures.remove(displayId)
        touchCancelFailures.remove(displayId)
        // 注入了阻塞在系统 InputDispatcher 时不阻塞调用方（通常是主线程），
        // 直接放弃补 CANCEL，display 马上就要销毁了。
        if (!touchLock.tryLock(100L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            touchPendingGestures.remove(displayId)
            return
        }
        try {
            injectCancelLocked(displayId)
            touchPendingGestures.remove(displayId)
            touchDownTime.remove(displayId)
            touchLastEventTime.remove(displayId)
            touchGestures.remove(displayId)
        } finally {
            touchLock.unlock()
        }
    }

    /**
     * 注册某个 display 的“触摸卡死”回调。
     *
     * <p>该 display 上的手势连续被系统丢弃、补发 CANCEL 也无效时触发。
     * 回调运行在触摸注入线程，调用方需要自行切回主线程。</p>
     */
    fun setTouchStuckListener(displayId: Int, listener: (() -> Unit)?) {
        if (displayId <= 0) return
        synchronized(touchStuckListeners) {
            if (listener == null) {
                touchStuckListeners.remove(displayId)
            } else {
                touchStuckListeners[displayId] = listener
            }
        }
    }

    private fun reportTouchStuckLocked(displayId: Int) {
        val now = SystemClock.uptimeMillis()
        val lastReported = touchStuckReportedAt[displayId] ?: 0L
        if (now - lastReported < TOUCH_STUCK_REPORT_INTERVAL_MS) return
        touchStuckReportedAt[displayId] = now
        val listener = synchronized(touchStuckListeners) {
            touchStuckListeners[displayId]
        } ?: return
        AppLog.logW("ShizukuApiHelper touch stuck displayId=$displayId，通知窗口层恢复输入焦点")
        runCatching { listener() }.onFailure {
            AppLog.logW("ShizukuApiHelper touch stuck listener error displayId=$displayId: $it")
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
        val downInjected = try {
            injectTouchEvent(down, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("injectTouch focus prepulse down error displayId=$displayId: $throwable")
            false
        } finally {
            down.recycle()
        }
        val cancel = buildSinglePointerEvent(now, now + 1L, MotionEvent.ACTION_CANCEL, x, y)
        val cancelInjected = try {
            injectTouchEvent(cancel, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("injectTouch focus prepulse cancel error displayId=$displayId: $throwable")
            false
        } finally {
            cancel.recycle()
        }
        if (downInjected && !cancelInjected) {
            // 预热 DOWN 被系统接受、CANCEL 却被丢弃：目标端会残留一个按下的
            // 指针。记录下来，下一次 DOWN 会按这个 downTime 先补 CANCEL；
            // 否则预热本身也可能把 display 的触摸状态卡住。
            AppLog.logW(
                "injectTouch focus prepulse cancel lost displayId=$displayId downTime=$now"
            )
            if (touchPendingGestures[displayId] == null) {
                touchPendingGestures[displayId] = PendingGesture(now).apply {
                    points[0] = floatArrayOf(x, y)
                }
            }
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
            injectionTouchDeviceId,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    /**
     * 用“目标系统已经确认按下”的手势补发 CANCEL。
     *
     * <p>downTime 和 pointerId 集合必须与目标 InputDispatcher 里真实存在的
     * 状态一致：如果上一轮的 UP / POINTER_UP 被丢弃，只有匹配的 CANCEL 才能
     * 清掉；反过来，CANCEL 里出现目标从未收到过 POINTER_DOWN 的指针
     * （例如三指手势被父控件接管时被吞掉的第三根手指），系统会整条丢弃。</p>
     *
     * @return true 表示系统接受了 CANCEL，或本来就没有未结束的手势。
     */
    private fun injectCancelLocked(displayId: Int): Boolean {
        val pending = touchPendingGestures[displayId]
        // 没有“已确认下发”的手势：目标端没有东西可取消。不要凭空补 CANCEL，
        // 否则只会得到一次无意义的注入失败，误判成触摸卡死。
        if (pending == null || pending.points.isEmpty()) {
            return true
        }
        val downTime = pending.downTime
        val points = pending.points.entries.toList()
        val count = points.size
        val properties = Array(count) { index ->
            MotionEvent.PointerProperties().apply {
                id = points[index].key
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { index ->
            val point = points[index].value
            MotionEvent.PointerCoords().apply {
                x = point[0]
                y = point[1]
                pressure = 1f
                size = 1f
            }
        }
        val eventTime = maxOf(
            SystemClock.uptimeMillis(),
            (touchLastEventTime[displayId] ?: 0L) + 1L
        )
        val cancel = MotionEvent.obtain(
            downTime,
            eventTime,
            MotionEvent.ACTION_CANCEL,
            count,
            properties,
            coords,
            0,
            0,
            1f,
            1f,
            injectionTouchDeviceId,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        touchLastEventTime[displayId] = eventTime
        val injected = try {
            injectTouchEvent(cancel, displayId)
        } catch (throwable: Throwable) {
            AppLog.logW("ShizukuApiHelper cancelTouch error displayId=$displayId: $throwable")
            false
        } finally {
            cancel.recycle()
        }
        if (injected) {
            touchPendingGestures.remove(displayId)
            touchCancelFailures.remove(displayId)
            clearGestureLocked(displayId)
        } else {
            val streak = (touchCancelFailures[displayId] ?: 0) + 1
            touchCancelFailures[displayId] = streak
            AppLog.logW(
                "ShizukuApiHelper cancel drop displayId=$displayId pointers=$count " +
                        "ids=${points.joinToString { it.key.toString() }} " +
                        "streak=$streak downTime=$downTime eventTime=$eventTime"
            )
        }
        return injected
    }

    private fun shouldReportStuckAfterCancel(displayId: Int): Boolean =
        (touchCancelFailures[displayId] ?: 0) >= MAX_FAILED_CANCELS_BEFORE_STUCK

    private fun buildDisplayEvent(
        sourceEvent: MotionEvent,
        downTime: Long,
        eventTime: Long,
        injectedIds: IntArray,
    ): MotionEvent {
        val count = sourceEvent.pointerCount
        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        for (index in 0 until count) {
            sourceEvent.getPointerProperties(index, properties[index])
            // pointerId 使用手势内稳定的映射值，绝不能按帧重排成 0..N-1：
            // 抬起第一根手指后剩余手指的 id 变化会让目标系统的指针集合和
            // 注入事件对不上，POINTER_UP / UP 被丢弃后整个窗口触摸失效。
            properties[index].id = injectedIds.getOrElse(index) { index }
            properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER
            sourceEvent.getPointerCoords(index, coords[index])
            coords[index].pressure = 1f
            coords[index].size = 1f
            coords[index].orientation = 0f
        }
        // action 的高位编码的是“指针的数组下标”（ACTION_POINTER_INDEX_SHIFT），
        // 不是 pointerId。这里事件的指针顺序和宿主完全一致（只是 pointerId
        // 做了稳定映射），所以必须原样沿用宿主的 action。
        // 之前按 pointerId 改写高位是错的：抬起一根手指后，剩余手指的 id
        // 和下标不再相等（例如 id=2 位于下标 0），高位会指向错误的指针，
        // 系统按错误下标抬起 / 越界丢弃，指针集合被破坏后整个 display 卡死。
        val action = resolveInjectedAction(sourceEvent)
        // 关键：这里必须使用调用方算好的 downTime / eventTime。
        // 之前误用了 sourceEvent 自带的时间戳，导致 offTime 时间轴和小窗口速度
        // 补偿全部失效（注入的仍是宿主原始时间），松手后的惯性距离依旧偏短。
        return MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            count,
            properties,
            coords,
            sourceEvent.metaState,
            0,
            1f,
            1f,
            injectionTouchDeviceId,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    }

    /**
     * 校验并返回要注入的 action。
     *
     * <p>ACTION_POINTER_DOWN / ACTION_POINTER_UP 的高位是“指针数组下标”。
     * 正常宿主事件一定合法；这里再防一手越界（异常 ROM / 上游拦截改写过
     * action）：非法下标直接注入给目标 App 时，部分 App 会拿它去取指针数组
     * 而崩溃，系统也可能按错误指针修改触摸状态。</p>
     */
    private fun resolveInjectedAction(event: MotionEvent): Int {
        val masked = event.actionMasked
        if (masked != MotionEvent.ACTION_POINTER_DOWN &&
            masked != MotionEvent.ACTION_POINTER_UP
        ) {
            return event.action
        }
        val index = event.actionIndex
        if (index in 0 until event.pointerCount) {
            return event.action
        }
        return if (masked == MotionEvent.ACTION_POINTER_UP) {
            MotionEvent.ACTION_POINTER_UP or
                    ((event.pointerCount - 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        } else {
            // 下标异常地“按下”：降级成 MOVE，至少不破坏目标端的指针集合。
            MotionEvent.ACTION_MOVE
        }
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