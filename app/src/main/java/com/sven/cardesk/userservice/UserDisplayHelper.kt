package com.sven.cardesk.userservice

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager as AndroidDisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.DisplayFlagHelper
import com.sven.cardesk.userservice.scrcpy.DisplayManager

object UserDisplayHelper {

    private const val TAG = "UserDisplayHelper"

    /** WindowManager.DISPLAY_IME_POLICY_LOCAL：输入法显示在虚拟屏自己上面。 */
    private const val DISPLAY_IME_POLICY_LOCAL = 0

    /** android.view.Display.FLAG_TRUSTED（隐藏常量，数值固定为 1 << 7）。 */
    private const val DISPLAY_FLAG_TRUSTED = 1 shl 7

    /** android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_TRUSTED。 */
    private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10

    /** 创建成功的虚拟屏是否带 trusted flag；用于建屏后立即设置 IME 策略。 */
    private val trustedDisplayIds = HashSet<Int>()

    /**
     * 已确认 `DISPLAY_IME_POLICY_LOCAL` 生效的 display。
     *
     * <p>系统签名模式下 MyUserService 与桌面在同一进程，APP 侧可以直接读取这份
     * 状态：trusted 屏但 IME 策略设置失败时，[WindowImeInputOverlay] 必须改用
     * 主屏悬浮输入条，否则用户在窗口里根本无法输入。</p>
     */
    private val imePolicyLocalDisplayIds = HashSet<Int>()

    private val displays = HashMap<Int, VirtualDisplay>()

    fun releaseAllDisplays() {
        val list = synchronized(displays) {
            displays.values.toList().also { displays.clear() }
        }
        synchronized(trustedDisplayIds) { trustedDisplayIds.clear() }
        synchronized(imePolicyLocalDisplayIds) { imePolicyLocalDisplayIds.clear() }
        UserTouchHelper.clearDisplays()
        list.forEach { runCatching { it.release() } }
    }

    /**
     * 指定虚拟屏的系统输入法是否已确认落在窗口内。
     *
     * <p>只在 APP 进程内运行 MyUserService（系统签名 / priv-app）时有效；
     * shell / root 模式下这份状态在 MySuperServer 进程，APP 侧会返回 false，
     * 调用方应回退到 `Display.FLAG_TRUSTED` 判断。</p>
     */
    fun isImePolicyLocalApplied(displayId: Int): Boolean {
        if (displayId <= 0) return false
        return synchronized(imePolicyLocalDisplayIds) {
            imePolicyLocalDisplayIds.contains(displayId)
        }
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
        synchronized(trustedDisplayIds) { trustedDisplayIds.remove(displayId) }
        synchronized(imePolicyLocalDisplayIds) { imePolicyLocalDisplayIds.remove(displayId) }
        UserTouchHelper.unregisterDisplay(displayId)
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
        val preferredFlags = defaultDisplayFlags(context)
        var effectiveFlags = preferredFlags
        var display = createVirtualDisplayWithFlags(
            context, name, width, height, dpi, surface, effectiveFlags
        )
        if (display == null && preferredFlags != DisplayFlagHelper.getDisplayFlagForTrustedWithoutOwnFocus() &&
            DisplayFlagHelper.getDisplayFlagForTrustedWithoutOwnFocus() != DisplayFlagHelper.getDisplayFlag()
        ) {
            // trusted 成功、但个别 ROM 不接受 OWN_FOCUS / DEVICE_DISPLAY_GROUP 时，
            // 先退回不带 OWN_FOCUS 的 trusted flags，保留系统输入法进入虚拟屏的能力。
            effectiveFlags = DisplayFlagHelper.getDisplayFlagForTrustedWithoutOwnFocus()
            UserMyLogUtils.logI(
                TAG,
                "createVirtualDisplayWithFlags retry trusted without ownFocus " +
                        "uid=${Process.myUid()} flags=0x${effectiveFlags.toString(16)}"
            )
            display = createVirtualDisplayWithFlags(
                context, name, width, height, dpi, surface, effectiveFlags
            )
        }
        if (display == null && preferredFlags != DisplayFlagHelper.getDisplayFlag()) {
            // 部分 ROM 上 shell 虽然声明了 ADD_TRUSTED_DISPLAY，实际并未授予；
            // 第一次带 trusted 创建会 SecurityException，这里降级为基础 flags，
            // 至少保证窗口能打开，IME 由 APP 侧悬浮输入框兜底。
            effectiveFlags = DisplayFlagHelper.getDisplayFlag()
            UserMyLogUtils.logI(
                TAG,
                "createVirtualDisplayWithFlags retry without privileged flags " +
                        "uid=${Process.myUid()} flags=0x${effectiveFlags.toString(16)}"
            )
            display = createVirtualDisplayWithFlags(
                context, name, width, height, dpi, surface, effectiveFlags
            )
        }
        if (display == null && effectiveFlags != DisplayFlagHelper.getDisplayFlagMinimal()) {
            // 最后兜底：个别 ROM 对 PUBLIC / ROTATES_WITH_CONTENT 等 flag 有额外
            // 校验。用最小组合至少保证窗口能创建、本 APP 能启动应用到该屏。
            effectiveFlags = DisplayFlagHelper.getDisplayFlagMinimal()
            UserMyLogUtils.logI(
                TAG,
                "createVirtualDisplayWithFlags retry with minimal flags " +
                        "uid=${Process.myUid()} flags=0x${effectiveFlags.toString(16)}"
            )
            display = createVirtualDisplayWithFlags(
                context, name, width, height, dpi, surface, effectiveFlags
            )
        }

        if (display != null) {
            val displayId = display.display.displayId
            synchronized(displays) {
                displays[displayId] = display
            }
            UserTouchHelper.registerDisplay(displayId, display)
            synchronized(trustedDisplayIds) {
                if ((effectiveFlags and VIRTUAL_DISPLAY_FLAG_TRUSTED) != 0) {
                    trustedDisplayIds.add(displayId)
                } else {
                    trustedDisplayIds.remove(displayId)
                }
            }
            UserMyLogUtils.logI(
                "createVirtualDisplayWithFlags111 name=$name ${width}x$height dpi=$dpi displayId=$displayId" +
                        " uid=${Process.myUid()} flags=0x${effectiveFlags.toString(16)}"
            )
            applyImePolicyLocal(context, displayId)
            return displayId
        }
        UserMyLogUtils.logI(TAG, "MyUserService createVirtualDisplay failed name=$name")
        return -1
    }

    /**
     * 选择虚拟屏 flags。
     *
     * <p>trusted 虚拟屏需要 {@code ADD_TRUSTED_DISPLAY}：root / system 一定可以；
     * adb shell 只有部分 ROM 授予（AOSP Shell 有，华为等 ROM 是 signature-only）。
     * 无权限时不能请求 TRUSTED，否则 DisplayManagerService 会直接抛 SecurityException。</p>
     */
    private fun defaultDisplayFlags(context: Context): Int {
        // 系统签名 / priv-app：APP 进程内运行 MyUserService。按实际授予的
        // 权限组合 flags，普通安装（不在 priv-app）缺权限时自动降级。
        if (SystemPrivilege.isEnabled(context)) {
            return DisplayFlagHelper.getDisplayFlagForSystem(
                SystemPrivilege.canCreateSecureDisplay(context),
                SystemPrivilege.canCreateTrustedDisplay(context),
                SystemPrivilege.canUseAlwaysUnlockedDisplay(context)
            )
        }
        if (canUsePrivilegedDisplayFlags()) {
            return DisplayFlagHelper.getDisplayFlagForRoot()
        }
        val trusted = context.checkPermission(
            "android.permission.ADD_TRUSTED_DISPLAY",
            Process.myPid(),
            Process.myUid()
        ) == PackageManager.PERMISSION_GRANTED
        return if (trusted) {
            DisplayFlagHelper.getDisplayFlagForTrusted()
        } else {
            DisplayFlagHelper.getDisplayFlag()
        }
    }

    /** 只有 root(0) / system(1000) 身份才能创建 SECURE、TRUSTED 虚拟屏。 */
    private fun canUsePrivilegedDisplayFlags(): Boolean {
        val uid = Process.myUid()
        return uid == 0 || uid == 1000
    }

    private fun createVirtualDisplayWithFlags(
        context: Context,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        val display = runCatching {
            DisplayManager.getInstance().createNewVirtualDisplay(
                context, name,
                width,
                height,
                dpi,
                surface,
                flags
            )
        }
            .onFailure {
                UserMyLogUtils.logI(
                    "MyUserService createVirtualDisplayWithFlags error $it",
                    it
                )
                if (Process.myUid() == 0 && Build.VERSION.SDK_INT < 34 &&
                    it.message?.contains("packageName must match the calling uid") == true
                ) {
                    UserMyLogUtils.logI(
                        TAG,
                        "Android 13 及以下 DisplayManagerService.validatePackageName " +
                                "没有 root(uid=0) 豁免，root 进程无法创建 trusted 虚拟屏；" +
                                "需要 ROM 侧按 Android 14 逻辑放行 uid==0，" +
                                "见 system/FRAMEWORK_ROOT_VIRTUAL_DISPLAY_PATCH.md"
                    )
                }
            }.getOrDefault(null)
        if (display != null) return display
        UserMyLogUtils.logI(
            "createVirtualDisplay name=$name ${width}x$height dpi=$dpi " +
                    "flags=0x${flags.toString(16)}"
        )
        return createSystemVirtualDisplay(context, name, width, height, dpi, surface, flags)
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
    fun applyImePolicyLocal(context: Context, displayId: Int): Boolean {
        if (displayId <= 0) return false
        if (!isTrustedDisplay(context, displayId)) {
            // Android 12+ 的 WindowManagerService 只允许 trusted virtual display
            // 设置 DISPLAY_IME_POLICY_LOCAL。adb shell（uid=2000）在多数非 AOSP
            // ROM 上没有 ADD_TRUSTED_DISPLAY，系统键盘不会显示在窗口里；由 APP
            // 侧 WindowImeInputOverlay 在主屏显示悬浮输入条并把文字注入窗口。
            markImePolicyLocal(displayId, false)
            UserMyLogUtils.logI(
                TAG,
                "applyImePolicyLocal skipped displayId=$displayId: untrusted virtual display " +
                        "uid=${Process.myUid()}（系统输入法不能进入虚拟屏，改用悬浮输入框）"
            )
            return false
        }
        var applied = false
        runCatching {
            val windowManager = windowManagerService()
            if (windowManager == null) {
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal IWindowManager unavailable displayId=$displayId")
                return@runCatching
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
                // 读回一致 = 生效；读回接口不存在时只能认为调用成功（未抛异常）。
                applied = readBack == null || readBack == localPolicy
                UserMyLogUtils.logI(
                    TAG,
                    "applyImePolicyLocal displayId=$displayId local=$localPolicy readBack=$readBack" +
                            if (applied) "" else "（未生效）"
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
                applied = readBack != false
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal displayId=$displayId shouldShowIme=$readBack")
            } else {
                UserMyLogUtils.logI(TAG, "applyImePolicyLocal unsupported sdk=${Build.VERSION.SDK_INT}")
            }
        }.onFailure {
            applied = false
            UserMyLogUtils.logI(
                TAG,
                "applyImePolicyLocal failed displayId=$displayId cause=${unwrapReflectCause(it)}",
                it
            )
        }
        markImePolicyLocal(displayId, applied)
        return applied
    }

    private fun markImePolicyLocal(displayId: Int, applied: Boolean) {
        // display 可能在上一步反射调用期间被释放；不要给已销毁的 id 记录状态。
        if (displayId <= 0) return
        synchronized(displays) {
            if (!displays.containsKey(displayId)) return
        }
        synchronized(imePolicyLocalDisplayIds) {
            if (applied) {
                imePolicyLocalDisplayIds.add(displayId)
            } else {
                imePolicyLocalDisplayIds.remove(displayId)
            }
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

    /**
     * 判断虚拟屏是否 trusted。
     *
     * <p>优先使用建屏时记录的结果（带 TRUSTED 创建成功即代表 DMS 已授予 trusted），
     * 避免 DisplayManager 缓存尚未刷新时误判；没有记录时再读 DisplayInfo.flags。</p>
     */
    private fun isTrustedDisplay(context: Context, displayId: Int): Boolean {
        val recorded = synchronized(trustedDisplayIds) { trustedDisplayIds.contains(displayId) }
        if (recorded) return true
        return runCatching {
            val displayManager = context.getSystemService(Context.DISPLAY_SERVICE)
                as? AndroidDisplayManager ?: return@runCatching false
            val display = displayManager.getDisplay(displayId) ?: return@runCatching false
            (display.flags and DISPLAY_FLAG_TRUSTED) != 0
        }.getOrDefault(false)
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

            val ownPackage = context.packageName
            val ownUserId = android.os.Process.myUid() / 100000
            val callingPackages = arrayOf<String?>(
                ownPackage,
                "com.android.shell",
                null
            )
            val userIds = intArrayOf(ownUserId, -2)
            for (callingPackage in callingPackages) {
                for (userId in userIds) {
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
                            userId
                        ) as? Int
                    }.getOrNull()
                    if (result != null && result >= 0) {
                        // 应用启动后再确保一次 IME 策略：部分 ROM 会在新任务创建后重置该屏的 IME 策略。
                        applyImePolicyLocal(context, displayId)
                        return true
                    }
                }
            }
            false
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(TAG, "startActivity error", throwable)
            false
        }
    }
}