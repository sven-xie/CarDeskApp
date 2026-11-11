package com.sven.cardesk.userservice

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.sven.cardesk.superserver.DisplayFlagHelper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method

/**
 * APP 定义的 UserService 实现。
 *
 * <p>本类不会被 APP 主进程直接实例化，而是由 MySuperServer 的 app_process
 * 进程通过 {@code UserService.create} 从 APP APK 加载并实例化。因此：
 * - 代码运行在 MySuperServer 进程（shell/root）；
 * - 可以使用 shell 权限执行系统 API；
 * - 通过 Binder 把能力开放给 APP 主进程。</p>
 */
class MyUserService(private val context: Context?) : IMyUserService.Stub() {

    private companion object {
        const val TAG = "xie"

        /** 服务端实现版本标记，用于日志确认常驻进程是否真的加载了新 APK 的代码。 */
        const val SERVICE_IMPL_VERSION = 5

        /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC */
        const val INJECT_MODE_ASYNC = 0

        /** InputManager.INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH */
        const val INJECT_MODE_WAIT_FOR_FINISH = 2
    }

    init {
        Log.i(
            TAG,
            "MyUserService impl=$SERVICE_IMPL_VERSION loader=${javaClass.classLoader}"
        )
    }

    constructor() : this(null)

    private val displays = HashMap<Int, VirtualDisplay>()
    private var appBinder: IBinder? = null

    private var setDisplayIdMethod: Method? = null
    private var injectInputEventMethod: Method? = null
    private var inputManager: Any? = null

    /** 串行化注入：多个 Binder 线程同时注入会让 InputDispatcher 收到错乱的事件流。 */
    private val injectLock = Any()

    private val appDeathRecipient = IBinder.DeathRecipient {
        Log.i(TAG, "MyUserService APP binder died, releasing all virtual displays")
        releaseAllDisplays()
    }

    override fun attachAppBinder(appBinder: IBinder?) {
        runCatching { this.appBinder?.unlinkToDeath(appDeathRecipient, 0) }
        this.appBinder = appBinder
        runCatching { appBinder?.linkToDeath(appDeathRecipient, 0) }
    }

    override fun getUid(): Int = Process.myUid()

    override fun execShell(command: String): String {
        Log.i(TAG, "MyUserService execShell uid=${Process.myUid()} command=$command")
        if (command.isEmpty()) {
            return "failed: empty command"
        }
        var process: java.lang.Process? = null
        return try {
            process = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (output.isNotEmpty()) output.append('\n')
                    output.append(line)
                    line = reader.readLine()
                }
            }
            val code = process.waitFor()
            val text = output.toString()
            if (code != 0) {
                "failed:" + if (text.isEmpty()) "exit $code" else text
            } else {
                text.ifEmpty { "success" }
            }
        } catch (throwable: Throwable) {
            Log.e(TAG, "MyUserService execShell error", throwable)
            "failed:$throwable"
        } finally {
            process?.destroy()
        }
    }

    override fun startActivity(intent: Intent, displayId: Int): Boolean {
        Log.i(TAG, "MyUserService startActivity displayId=$displayId intent=$intent")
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
                context?.packageName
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
                    return true
                }
            }
            false
        } catch (throwable: Throwable) {
            Log.w(TAG, "MyUserService startActivity error", throwable)
            false
        }
    }

    /**
     * 在 MySuperServer 的 shell 进程中设置 displayId 并注入输入事件。
     * APP 进程没有隐藏 API 豁免，不能在 APP 侧调用 setDisplayId。
     */
    override fun injectTouch(event: MotionEvent, displayId: Int): Boolean {
        return try {
            injectInputEvent(event, displayId)
        } finally {
            event.recycle()
        }
    }

    override fun injectKey(event: KeyEvent, displayId: Int): Boolean {
        return injectInputEvent(event, displayId)
    }

    private fun injectInputEvent(event: InputEvent, displayId: Int): Boolean {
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

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        val flags = defaultDisplayFlags()
        Log.i(
            TAG,
            "MyUserService createVirtualDisplay uid=${Process.myUid()} " +
                    "flags=0x${flags.toString(16)}"
        )
        return createVirtualDisplayInternal(name, width, height, dpi, surface, flags)
    }

    /**
     * APP 显式传入 flags 的入口。
     *
     * <p>root 环境部署时 APP 直接传 {@link DisplayFlagHelper#getDisplayFlagForRoot()}
     * 的返回值，让 DisplayManagerService 收到 SECURE / TRUSTED 等特权 flag。
     * 仍通过 shell(2000) 启动的旧部署会自动降级，避免无权限时创建失败。</p>
     */
    override fun createVirtualDisplayWithFlags(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): Int {
        val effectiveFlags = if (canUsePrivilegedDisplayFlags()) {
            flags
        } else {
            Log.w(
                TAG,
                "createVirtualDisplayWithFlags ignored privileged flags " +
                        "uid=${Process.myUid()} flags=0x${flags.toString(16)}"
            )
            DisplayFlagHelper.getDisplayFlag()
        }
        Log.i(
            TAG,
            "MyUserService createVirtualDisplayWithFlags uid=${Process.myUid()} " +
                    "flags=0x${effectiveFlags.toString(16)}"
        )
        return createVirtualDisplayInternal(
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
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): Int {
        Log.i(
            TAG,
            "createVirtualDisplay name=$name ${width}x$height dpi=$dpi " +
                    "flags=0x${flags.toString(16)}"
        )
        val display = createSystemVirtualDisplay(name, width, height, dpi, surface, flags)
        if (display == null) {
            Log.w(TAG, "MyUserService createVirtualDisplay failed name=$name")
            return -1
        }
        synchronized(displays) {
            displays[display.display.displayId] = display
        }
        Log.i(
            TAG,
            "MyUserService createVirtualDisplay success displayId=${display.display.displayId}"
        )
        return display.display.displayId
    }

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        val display = synchronized(displays) { displays[displayId] } ?: return
        runCatching { display.resize(width, height, dpi) }
            .onFailure {
                Log.w(
                    TAG,
                    "MyUserService resizeVirtualDisplay error displayId=$displayId",
                    it
                )
            }
    }

    override fun setVirtualDisplaySurface(displayId: Int, surface: Surface?) {
        val display = synchronized(displays) { displays[displayId] } ?: return
        runCatching { display.surface = surface }
            .onFailure {
                Log.w(
                    TAG,
                    "MyUserService setVirtualDisplaySurface error displayId=$displayId",
                    it
                )
            }
    }

    override fun releaseVirtualDisplay(displayId: Int) {
        val display = synchronized(displays) { displays.remove(displayId) } ?: return
        runCatching { display.release() }
            .onFailure {
                Log.w(
                    TAG,
                    "MyUserService releaseVirtualDisplay error displayId=$displayId",
                    it
                )
            }
    }

    override fun destroy() {
        Log.i(TAG, "MyUserService destroy")
        releaseAllDisplays()
    }

    private fun releaseAllDisplays() {
        val list = synchronized(displays) {
            displays.values.toList().also { displays.clear() }
        }
        list.forEach { runCatching { it.release() } }
    }

    /**
     * 在 superServer 进程中使用 DisplayManagerGlobal + VirtualDisplayConfig
     * 创建 VirtualDisplay，让 trusted/secure 等系统 flag 真正传递到 DisplayManagerService。
     */
    private fun createSystemVirtualDisplay(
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
            Log.d(TAG, "MyUserService DisplayManagerGlobal path unavailable", it)
        }.getOrNull()
    }
}
