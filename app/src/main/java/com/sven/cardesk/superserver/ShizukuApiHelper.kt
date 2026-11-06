package com.sven.cardesk.superserver

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.IInputManager
import android.os.Build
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
            AppLog.i("ShizukuApiHelper startShare displayId=$displayId")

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
            AppLog.i("ShizukuApiHelper startShare error=$t")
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

    fun handleTouch(
        actionTemp: Int,
        x: Float,
        y: Float,
        pointerId: Int,
        offsetTime: Int,
        displayId: Int
    ) {
        var pointer: Pointer? = pointersState[pointerId]
        var action = actionTemp
        if (pointer == null) {
            if (action != MotionEvent.ACTION_DOWN) {
                return
            }
            pointer = pointersState.newPointer(pointerId, SystemClock.uptimeMillis() - 50)
        }

        if (pointer == null) {
            return
        }
        pointer.x = x
        pointer.y = y

        val pointerCount = pointersState.update()

        if (action == MotionEvent.ACTION_UP) {
            pointersState.remove(pointerId)
            if (pointerCount > 1) {
                action =
                    MotionEvent.ACTION_POINTER_UP or (pointer.id shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
        } else if (action == MotionEvent.ACTION_DOWN) {
            if (pointerCount > 1) {
                action =
                    MotionEvent.ACTION_POINTER_DOWN or (pointer.id shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
        }
        val event = MotionEvent.obtain(
            pointer.downTime,
            pointer.downTime + offsetTime,
            action,
            pointerCount,
            pointersState.pointerProperties,
            pointersState.pointerCoords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )

        touch(event, displayId)
    }


    fun handleTouch(event: MotionEvent, displayId: Int, scale: Float) {
        val pointerCoords = pointersState.pointerCoords
        val pointerProperties = pointersState.pointerProperties
        for (i in 0 until event.pointerCount) {
            val oldCoords = MotionEvent.PointerCoords()
            val pointerProperty = MotionEvent.PointerProperties()
            event.getPointerCoords(i, oldCoords)
            event.getPointerProperties(i, pointerProperty)
            pointerCoords[i] = oldCoords
            pointerCoords[i]!!.apply {
                x = oldCoords.x / scale
                y = oldCoords.y / scale
            }
            pointerProperties[i] = pointerProperty
        }

        val newEvent = MotionEvent.obtain(
            event.downTime,
            event.eventTime,
            event.action,
            event.pointerCount,
            pointerProperties,
            pointerCoords,
            event.metaState,
            event.buttonState,
            event.xPrecision,
            event.yPrecision,
            event.deviceId,
            event.edgeFlags,
            event.source,
            event.flags
        )

        touch(newEvent, displayId)
    }


    fun injectKey(event: KeyEvent, displayId: Int) {
        if (UserServiceClient.injectKey(event, displayId)) {
            return
        }
        AppLog.w("ShizukuApiHelper injectKey failed displayId=$displayId keyCode=${event.keyCode}")
    }

    fun touch(newEvent: MotionEvent, displayId: Int) {
        try {
            // 关键：APP 进程没有隐藏 API 豁免，不能稳定调用 setDisplayId。
            // 优先把事件交给 superServer 的 MyUserService，在 shell 进程内设置
            // displayId 并调用 InputManager.injectInputEvent。
            if (UserServiceClient.injectTouch(newEvent, displayId)) {
                return
            }

            // 兜底：UserService 不可用时，尝试旧的应用进程直接注入路径。
            val method = ensureSetDisplayIdMethod()
            if (method == null) {
                AppLog.w("ShizukuApiHelper touch setDisplayId unavailable")
                return
            }
            method.invoke(newEvent, displayId)
            mInputManager.injectInputEvent(newEvent, 0)
        } catch (throwable: Throwable) {
            AppLog.w("ShizukuApiHelper touch error displayId=$displayId: $throwable")
        } finally {
            newEvent.recycle()
        }
    }

}