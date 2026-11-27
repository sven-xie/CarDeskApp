package com.sven.cardesk.userservice

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import com.sven.cardesk.superserver.DisplayFlagHelper
import com.sven.cardesk.userservice.scrcpy.DisplayManager

object UserDisplayHelper {

    private const val TAG = "UserDisplayHelper"

    /** WindowManager.DISPLAY_IME_POLICY_LOCAL：输入法显示在虚拟屏自己上面。 */
    private const val DISPLAY_IME_POLICY_LOCAL = 0

    private val displays = HashMap<Int, VirtualDisplay>()

    fun releaseAllDisplays() {
        val list = synchronized(displays) {
            displays.values.toList().also { displays.clear() }
        }
        list.forEach { runCatching { it.release() } }
    }

    fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        UserMyLogUtils.logI("MyUserService resizeVirtualDisplay displayId=$displayId;width=$width;height=$height;dpi=$dpi")
        val display = synchronized(displays) { displays[displayId] } ?: return
        runCatching { display.resize(width, height, dpi) }
            .onFailure {
                UserMyLogUtils.logI(
                    TAG,
                    "MyUserService resizeVirtualDisplay error displayId=$displayId",
                    it
                )
            }
    }

    fun setVirtualDisplaySurface(displayId: Int, surface: Surface?) {
        UserMyLogUtils.logI("MyUserService setVirtualDisplaySurface displayId=$displayId")
        val display = synchronized(displays) { displays[displayId] } ?: return
        runCatching { display.surface = surface }
            .onFailure {
                UserMyLogUtils.logI(
                    TAG,
                    "MyUserService setVirtualDisplaySurface error displayId=$displayId",
                    it
                )
            }
    }

    fun releaseVirtualDisplay(displayId: Int) {
        UserMyLogUtils.logI("MyUserService releaseVirtualDisplay displayId=$displayId")
        val display = synchronized(displays) { displays.remove(displayId) } ?: return
        runCatching { display.release() }
            .onFailure {
                UserMyLogUtils.logI(
                    TAG,
                    "MyUserService releaseVirtualDisplay error displayId=$displayId",
                    it
                )
            }
    }


    fun createNewVirtualDisplay(
        context: Context?,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        context ?: return -1
        val effectiveFlags = defaultDisplayFlags()
        UserMyLogUtils.logI(
            TAG,
            "MyUserService createVirtualDisplayWithFlags uid=${Process.myUid()} " +
                    "flags=0x${effectiveFlags.toString(16)}"
        )
        val display = runCatching {
            DisplayManager.getInstance().createNewVirtualDisplay(
                context, name,
                width,
                height,
                dpi,
                surface,
                effectiveFlags
            )
        }
            .onFailure {
                UserMyLogUtils.logI(
                    "MyUserService createVirtualDisplayWithFlags error $it",
                    it
                )
            }.getOrDefault(null)

        if (display != null) {
            val displayId = display.display.displayId
            synchronized(displays) {
                displays[displayId] = display
            }
            UserMyLogUtils.logI(
                "createVirtualDisplayWithFlags111 name=$name ${width}x$height dpi=$dpi displayId=$displayId" +
                        "flags=0x${effectiveFlags.toString(16)}"
            )
            applyImePolicyLocal(displayId)
            return displayId
        }
        return createVirtualDisplayInternal(
            context,
            name,
            width,
            height,
            dpi,
            surface,
            effectiveFlags
        )
    }


    private fun defaultDisplayFlags(): Int {
        return if (canUsePrivilegedDisplayFlags()) {
            DisplayFlagHelper.getDisplayFlagForRoot()
        } else {
            DisplayFlagHelper.getDisplayFlag()
        }
    }

    /** 只有 root(0) / system(1000) 身份才能创建 SECURE、TRUSTED 虚拟屏。 */
    private fun canUsePrivilegedDisplayFlags(): Boolean {
        val uid = Process.myUid()
        return uid == 0 || uid == 1000
    }

    private fun createVirtualDisplayInternal(
        context: Context,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): Int {
        UserMyLogUtils.logI(
            "createVirtualDisplay name=$name ${width}x$height dpi=$dpi " +
                    "flags=0x${flags.toString(16)}"
        )
        val display = createSystemVirtualDisplay(context, name, width, height, dpi, surface, flags)
        if (display == null) {
            UserMyLogUtils.logI(TAG, "MyUserService createVirtualDisplay failed name=$name")
            return -1
        }
        synchronized(displays) {
            displays[display.display.displayId] = display
        }
        UserMyLogUtils.logI(
            "MyUserService createVirtualDisplay success displayId=${display.display.displayId}"
        )
        applyImePolicyLocal(display.display.displayId)
        return display.display.displayId
    }

    /**
     * 让系统输入法显示在虚拟屏上（对应 CarPhoneExtention 的
     * `WindowManager.setDisplayImePolicy(displayId, DISPLAY_IME_POLICY_LOCAL)`）。
     *
     * 虚拟屏默认 IME 策略是 FALLBACK_DISPLAY：键盘会显示在主屏，而不是窗口所在的虚拟屏。
     * 此时窗口里的输入框虽然能拿到焦点，但点击键盘时注入的触摸实际落在了键盘后面的
     * 应用窗口上，应用认为点击了输入框外部，于是主动收起键盘，之后就再也弹不出来、
     * 也无法输入内容。创建虚拟屏后显式设置为 LOCAL，让键盘跟随虚拟屏。
     *
     * 幂等：建屏后、启动应用后都会调用一次，并读回策略写日志，便于真机确认是否生效。
     */
    fun applyImePolicyLocal(displayId: Int) {
        if (displayId <= 0) return
        runCatching {
            val windowManager = windowManagerService() ?: run {
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal IWindowManager unavailable displayId=$displayId")
                return
            }
            val interfaceClass = Class.forName("android.view.IWindowManager")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // API 31+：setDisplayImePolicy(displayId, DISPLAY_IME_POLICY_LOCAL)。
                // LOCAL 的枚举值从系统常量反射读取（个别 ROM 魔改过数值），读不到回落 0。
                val localPolicy = displayImePolicyLocal()
                interfaceClass.getMethod(
                    "setDisplayImePolicy",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).invoke(windowManager, displayId, localPolicy)
                val readBack = runCatching {
                    interfaceClass.getMethod("getDisplayImePolicy", Int::class.javaPrimitiveType)
                        .invoke(windowManager, displayId) as? Int
                }.getOrNull()
                UserMyLogUtils.logI(
                    TAG,
                    "applyImePolicyLocal displayId=$displayId local=$localPolicy readBack=$readBack" +
                            if (readBack != null && readBack != localPolicy) "（未生效）" else ""
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // API 29/30：setShouldShowIme(displayId, true) 等价于 LOCAL
                interfaceClass.getMethod(
                    "setShouldShowIme",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                ).invoke(windowManager, displayId, true)
                val readBack = runCatching {
                    interfaceClass.getMethod("shouldShowIme", Int::class.javaPrimitiveType)
                        .invoke(windowManager, displayId) as? Boolean
                }.getOrNull()
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal displayId=$displayId shouldShowIme=$readBack")
            } else {
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal unsupported sdk=${Build.VERSION.SDK_INT}")
            }
        }.onFailure {
            UserMyLogUtils.logI(
                TAG,
                "applyImePolicyLocal failed displayId=$displayId cause=${unwrapReflectCause(it)}",
                it
            )
        }
    }

    private fun windowManagerService(): Any? {
        val binder = Class.forName("android.os.ServiceManager")
            .getDeclaredMethod("getService", String::class.java)
            .apply { isAccessible = true }
            .invoke(null, "window") as? android.os.IBinder
            ?: return null
        return Class.forName("android.view.IWindowManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, binder)
    }

    private fun displayImePolicyLocal(): Int = runCatching {
        Class.forName("android.view.WindowManager")
            .getField("DISPLAY_IME_POLICY_LOCAL")
            .getInt(null)
    }.getOrElse {
        UserMyLogUtils.logI(TAG, "DISPLAY_IME_POLICY_LOCAL unavailable, fallback 0: $it")
        DISPLAY_IME_POLICY_LOCAL
    }

    private fun unwrapReflectCause(throwable: Throwable): Throwable {
        var cause = throwable
        while (cause is java.lang.reflect.InvocationTargetException &&
            cause.targetException != null
        ) {
            cause = cause.targetException
        }
        return cause
    }

    /**
     * 在 superServer 进程中使用 DisplayManagerGlobal + VirtualDisplayConfig
     * 创建 VirtualDisplay，让 trusted/secure 等系统 flag 真正传递到 DisplayManagerService。
     */
    private fun createSystemVirtualDisplay(
        context: Context?,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        val serviceContext = context ?: return null
        return runCatching {
            val builderClass =
                Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = builderClass.getConstructor(
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).newInstance(name, width, height, dpi)
            builderClass.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
            builderClass.getMethod("setFlags", Int::class.javaPrimitiveType)
                .invoke(builder, flags)
            val config = builderClass.getMethod("build").invoke(builder)

            val configClass = Class.forName("android.hardware.display.VirtualDisplayConfig")
            val callbackClass = Class.forName("android.hardware.display.VirtualDisplay\$Callback")
            val globalClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val global = globalClass.getMethod("getInstance").invoke(null)
            val create = globalClass.methods.firstOrNull { method ->
                method.name == "createVirtualDisplay" &&
                        method.parameterTypes.size == 5 &&
                        method.parameterTypes[2] == configClass &&
                        method.parameterTypes[3] == callbackClass
            } ?: return null

            val mainHandler = Handler(Looper.getMainLooper())
            val callbackTarget: Any = when (create.parameterTypes.lastOrNull()) {
                java.util.concurrent.Executor::class.java ->
                    java.util.concurrent.Executor { command -> mainHandler.post(command) }

                Handler::class.java -> mainHandler
                else -> return null
            }
            create.invoke(
                global,
                serviceContext,
                null,
                config,
                null,
                callbackTarget
            ) as? VirtualDisplay
        }.onFailure {
            UserMyLogUtils.logI(TAG, "MyUserService DisplayManagerGlobal path unavailable", it)
        }.getOrNull()
    }


    fun startActivity(context: Context?, intent: Intent, displayId: Int): Boolean {
        context ?: return false
        UserMyLogUtils.logI(TAG, "startActivity displayId=$displayId intent=$intent")
        return try {
            val activityManager = Class.forName("android.app.ActivityManager")
                .getMethod("getService")
                .invoke(null) ?: return false
            val iApplicationThread = Class.forName("android.app.IApplicationThread")
            val profilerInfo = Class.forName("android.app.ProfilerInfo")
            val method = activityManager.javaClass.getMethod(
                "startActivityAsUser",
                iApplicationThread,
                String::class.java,
                Intent::class.java,
                String::class.java,
                android.os.IBinder::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                profilerInfo,
                android.os.Bundle::class.java,
                Int::class.javaPrimitiveType
            )
            val options = ActivityOptions.makeBasic()
                .setLaunchDisplayId(displayId)
                .toBundle()

            val callingPackages = arrayOf<String?>(
                "com.android.shell",
                null,
                context.packageName
            )
            for (callingPackage in callingPackages) {
                val result = runCatching {
                    method.invoke(
                        activityManager,
                        null,
                        callingPackage,
                        intent,
                        null,
                        null,
                        null,
                        0,
                        0,
                        null,
                        options,
                        -2
                    ) as? Int
                }.getOrNull()
                if (result != null && result >= 0) {
                    // 应用启动后再确保一次 IME 策略：部分 ROM 会在新任务创建后重置该屏的 IME 策略。
                    applyImePolicyLocal(displayId)
                    return true
                }
            }
            false
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(TAG, "startActivity error", throwable)
            false
        }
    }
}