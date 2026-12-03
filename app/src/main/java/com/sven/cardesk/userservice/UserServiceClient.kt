package com.sven.cardesk.userservice

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.view.Surface
import com.sven.cardesk.appservice.MyAppService
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.superserver.MySuperServerClient.getRemoteService

/**
 * APP 侧 UserService 客户端。
 *
 * <p>首次调用时通过 MySuperServer 在 app_process 进程中创建 UserService，
 * 后续复用同一个 Binder。UserService 运行在 shell/root 进程，因此可以直接
 * 创建 VirtualDisplay、启动第三方 Activity、执行 shell 等。</p>
 */
object UserServiceClient {

    private const val TAG = "UserServiceClient"
    private const val USER_SERVICE_VERSION = 8

    private val lock = Any()

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var service: IMyUserService? = null

    @Volatile
    private var cachedServiceVersion = 0

    private val deathRecipient = IBinder.DeathRecipient {
        AppLog.logW("$TAG UserService Binder 已断开")
        synchronized(lock) {
            binder = null
            service = null
        }
    }

    /**
     * 后台预热 UserService。
     *
     * 首次打开窗口时如果 MySuperServer / UserService 仍在冷启动，
     * createVirtualDisplay 会等待更久，容易触发启动超时。APP 启动后在
     * 后台提前完成绑定，窗口打开时直接复用缓存 Binder。
     */
    fun prewarm(context: Context) {
        val appContext = context.applicationContext
        Thread({
            runCatching { bind(appContext) }
                .onFailure { AppLog.logW("$TAG prewarm failed: ${it.message}") }
        }, "UserServicePrewarm").apply {
            isDaemon = true
            start()
        }
    }

    /** 创建或复用 UserService。 */
    fun bind(
        context: Context,
        className: String = MyUserService::class.java.name
    ): IMyUserService? {
        service?.let {
            if (binder?.isBinderAlive == true) {
                return it
            }
        }
        synchronized(lock) {
            service?.let {
                if (binder?.isBinderAlive == true) {
                    return it
                }
            }
            val newBinder = MySuperServerClient.createUserService(
                context,
                className,
                serviceVersion(context)
            ) ?: return null
            runCatching { newBinder.linkToDeath(deathRecipient, 0) }
            binder = newBinder
            service = IMyUserService.Stub.asInterface(newBinder)
            runCatching { service?.attachAppBinder(MyAppService) }
            AppLog.logI("$TAG UserService 已创建：$className key=${serviceVersion(context)}")
            return service
        }
    }

    fun get(): IMyUserService? {
        val current = service ?: return null
        return current.takeIf { binder?.isBinderAlive == true }
    }

    /**
     * UserService 的缓存版本号。
     *
     * <p>MySuperServer 是常驻进程，只按 `包名:类名:版本号` 缓存 UserService。
     * 如果版本号只在代码里写死一个常量，APP 覆盖安装后服务端会继续复用旧
     * ClassLoader 创建出来的旧实例（旧 AIDL 返回 void、旧注入逻辑），
     * APP 侧看到的就是“调用返回 false / 触控不生效”。这里把 APK 的
     * lastUpdateTime 与路径一起混入版本号，保证每次重装都会强制重建。</p>
     */
    private fun serviceVersion(context: Context): Int {
        val cached = cachedServiceVersion
        if (cached != 0) return cached
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val stamp = info.lastUpdateTime
            val stampHash = (stamp xor (stamp ushr 32)).toInt()
            USER_SERVICE_VERSION xor stampHash xor context.packageCodePath.hashCode()
        }.getOrDefault(USER_SERVICE_VERSION)
        cachedServiceVersion = version
        return version
    }

    fun getUid(): Int = get()?.uid ?: -1

    fun execShell(command: String): String =
        get()?.execShell(command) ?: "failed: UserService not connected"

    /** 绑定（如有需要）并通过 UserService 启动 Activity。 */
    fun startActivity(context: Context, intent: Intent, displayId: Int): Boolean {
        val userService = bind(context) ?: return false
        return runCatching { userService.startActivity(intent, displayId) }
            .onFailure { AppLog.logW("$TAG startActivity error: ${it.message}") }
            .getOrDefault(false)
    }


    /**
     * 绑定（如有需要）并通过 superServer 创建 VirtualDisplay。
     *
     * @param flags VirtualDisplay flags；root 环境下由 APP 直接传入
     * [com.sven.cardesk.superserver.DisplayFlagHelper.getDisplayFlagForRoot]。
     * superServer 会按自身 uid 决定是否接受特权 flag。
     */
    fun createVirtualDisplay(
        context: Context,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        val userService = bind(context) ?: return -1
        return userService.createVirtualDisplay(
            name,
            width,
            height,
            dpi,
            surface
        )
    }

    fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        runCatching { get()?.resizeVirtualDisplay(displayId, width, height, dpi) }
            .onFailure { AppLog.logW("$TAG resizeVirtualDisplay error: ${it.message}") }
    }

    fun setVirtualDisplaySurface(displayId: Int, surface: Surface) {
        runCatching { get()?.setVirtualDisplaySurface(displayId, surface) }
            .onFailure { AppLog.logW("$TAG setVirtualDisplaySurface error: ${it.message}") }
    }

//    /** 通过 superServer shell 进程设置 displayId 并注入触摸。 */
//    fun injectTouch(event: android.view.MotionEvent, displayId: Int): Boolean {
//        val userService = get() ?: return false
//        return runCatching {
//            userService.injectTouch(event, displayId)
//        }.onFailure {
//            AppLog.logW("$TAG injectTouch error: ${it.message}")
//        }.getOrDefault(false)
//    }

    /**
     * 通过 superServer shell 进程写入系统剪贴板。
     *
     * shell 进程不受 Android 10+ “后台应用不能访问剪贴板”的前台焦点限制，
     * 供 Flutter / WebView 输入框的语音粘贴兜底使用。
     */
    fun setClipboardText(context: Context, text: String): Boolean {
        val userService = bind(context) ?: return false
        return runCatching {
            userService.setClipboardText(text)
        }.onFailure {
            AppLog.logW("$TAG setClipboardText error: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 通过 superServer shell 进程执行 adb `input` 命令。
     *
     * 命令在 UserService 内单线程串行执行，调用只负责入队。
     */
    fun keyboardInput(
        context: Context,
        text: String,
        keyCode: Int,
        displayId: Int
    ): Boolean {
        val userService = bind(context) ?: return false
        return runCatching {
            userService.keyboardInput(text, keyCode, displayId)
        }.onFailure {
            AppLog.logW("$TAG keyboardInput error: ${it.message}")
        }.getOrDefault(false)
    }

    /** 通过 superServer shell 进程设置 displayId 并注入按键。 */
    fun injectKey(event: android.view.KeyEvent, displayId: Int): Boolean {
        val userService = get() ?: return false
        return runCatching {
            userService.injectKey(event, displayId)
        }.onFailure {
            AppLog.logW("$TAG injectKey error: ${it.message}")
        }.getOrDefault(false)
    }

    /** 指定 display 当前最上层 Activity，格式 `packageName/className`。 */
    fun getTopActivity(context: Context, displayId: Int): String? {
        if (displayId < 0) return null
        val userService = get() ?: bind(context) ?: return null
        return runCatching {
            userService.getTopActivity(displayId)
        }.onFailure {
            AppLog.logW("$TAG getTopActivity error: ${it.message}")
        }.getOrNull()
    }

    fun releaseVirtualDisplay(displayId: Int) {
        runCatching { get()?.releaseVirtualDisplay(displayId) }
    }

    /** 注册窗口正在承载的第三方 APP，供服务端监听其进程存活状态。 */
    fun registerWindowApp(packageName: String, displayId: Int) {
        if (packageName.isBlank() || displayId <= 0) return
        val userId = Process.myUid() / 100000
        runCatching { service?.registerWindowApp(packageName, userId, displayId) }
            .onFailure { AppLog.logW("$TAG registerWindowApp error: ${it.message}") }
    }

    fun unregisterWindowApp(displayId: Int) {
        if (displayId <= 0) return
        runCatching { service?.unregisterWindowApp(displayId) }
            .onFailure { AppLog.logW("$TAG unregisterWindowApp error: ${it.message}") }
    }

    fun getDisplayInfo(displayId: Int): MyDisplayInfo? {
        if (displayId <= 0) return null
        return runCatching { service?.getDiaplayInfo(displayId) }
            .onFailure { AppLog.logW("$TAG getDisplayInfo error: ${it.message}") }
            .getOrDefault(null)
    }

    /** 销毁 UserService 并清空缓存。 */
    fun release(context: Context) {
        synchronized(lock) {
            runCatching { service?.destroy() }
            MySuperServerClient.destroyUserService(MyUserService::class.java.name)
            runCatching { binder?.unlinkToDeath(deathRecipient, 0) }
            binder = null
            service = null
        }
        AppLog.logI("$TAG UserService 已释放")
    }
}
