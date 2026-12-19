package com.sven.cardesk.userservice

import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.view.Surface
import com.sven.cardesk.appservice.MyAppService
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.MySuperServerClient
import java.util.concurrent.CopyOnWriteArrayList

/**
 * APP 侧 UserService 客户端。
 *
 * <p>普通 / root 构建：首次调用时通过 MySuperServer 在 app_process 进程中创建
 * UserService，后续复用同一个 Binder。</p>
 *
 * <p>系统签名构建：APP 自身已具备系统权限，直接在 APP 进程实例化
 * [MyUserService]（本地 Binder），[IMyUserService] 的接口与方法完全复用，
 * 只是不再经过 MySuperServer 进程。</p>
 */
object UserServiceClient {

    private const val TAG = "UserServiceClient"
    private const val USER_SERVICE_VERSION = 11

    private val lock = Any()

    /** MyUserService 绑定成功监听（回调在独立后台线程执行，避免阻塞绑定线程）。 */
    fun interface ServiceBoundListener {
        fun onServiceBound(context: Context, service: IMyUserService)
    }

    private val serviceBoundListeners = CopyOnWriteArrayList<ServiceBoundListener>()

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var service: IMyUserService? = null

    /** 系统签名模式下运行在 APP 进程内的本地实现。 */
    @Volatile
    private var localService: MyUserService? = null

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

    /**
     * 注册 MyUserService 绑定成功监听。
     * 若当前已经绑定成功，会立即在后台线程补发一次通知。
     */
    fun addServiceBoundListener(context: Context, listener: ServiceBoundListener) {
        val appContext = context.applicationContext ?: context
        if (!serviceBoundListeners.contains(listener)) {
            serviceBoundListeners.add(listener)
        }
        get()?.let { service ->
            dispatchServiceBound(appContext, service)
        }
    }

    fun removeServiceBoundListener(listener: ServiceBoundListener) {
        serviceBoundListeners.remove(listener)
    }

    private fun dispatchServiceBound(context: Context, service: IMyUserService) {
        if (serviceBoundListeners.isEmpty()) return
        val appContext = context.applicationContext ?: context
        val listeners = serviceBoundListeners.toList()
        Thread({
            listeners.forEach { listener ->
                runCatching { listener.onServiceBound(appContext, service) }
                    .onFailure {
                        AppLog.logW("$TAG serviceBound listener error: ${it.message}")
                    }
            }
        }, "UserServiceBoundDispatch").apply {
            isDaemon = true
            start()
        }
    }

    /** 创建或复用 UserService。 */
    fun bind(
        context: Context,
        className: String = MyUserService::class.java.name
    ): IMyUserService? {
        val appContext = context.applicationContext ?: context
        if (SystemPrivilege.isEnabled(context)) {
            return bindLocal(context)
        }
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
            val created = IMyUserService.Stub.asInterface(newBinder)
            service = created
            runCatching { created.attachAppBinder(MyAppService) }
            AppLog.logI("$TAG UserService 已创建：$className key=${serviceVersion(context)}")
            dispatchServiceBound(appContext, created)
            return created
        }
    }

    /**
     * 系统签名模式：直接 new MyUserService，走完全相同的 IMyUserService 方法。
     * attachAppBinder 仍然传入 MyAppService，媒体键、窗口进程监听等逻辑无需修改。
     */
    private fun bindLocal(context: Context): IMyUserService? {
        service?.let { return it }
        synchronized(lock) {
            service?.let { return it }
            val local = MyUserService(context.applicationContext)
            runCatching { local.attachAppBinder(MyAppService) }
                .onFailure {
                    AppLog.logW("$TAG local MyUserService attachAppBinder failed: ${it.message}")
                }
            localService = local
            binder = local
            service = local
            AppLog.logI("$TAG 系统签名模式：已创建 APP 进程内 MyUserService uid=${Process.myUid()}")
            dispatchServiceBound(context.applicationContext ?: context, local)
            return local
        }
    }

    fun get(): IMyUserService? {
        localService?.let { return it }
        val current = service ?: return null
        return current.takeIf { binder?.isBinderAlive == true }
    }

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
     * 绑定（如有需要）并通过 UserService 创建 VirtualDisplay。
     *
     * 普通 / root 构建在 superServer 进程中创建；系统签名构建在 APP 进程内
     * 创建，调用方仍然只保存 displayId。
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

    /** 在指定 display 注入触摸事件。 */
    fun injectTouch(event: android.view.MotionEvent, displayId: Int): Boolean {
        val userService = get() ?: return false
        // 本地 Binder 直调时 MyUserService 会 recycle 传入对象；先复制一份，
        // 避免调用方（ShizukuApiHelper）在 finally 再次 recycle 同一个 MotionEvent。
        val target = if (localService != null) {
            android.view.MotionEvent.obtain(event)
        } else {
            event
        }
        return runCatching {
            userService.injectTouch(target, displayId)
        }.onFailure {
            AppLog.logW("$TAG injectTouch error: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 写入系统剪贴板。
     *
     * 系统签名模式下 MyUserService 内部使用 APP 进程 ClipboardManager；普通
     * 构建仍由 shell/root 进程写入，避免 Android 10+ 后台读取限制。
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
     * 键盘输入。命令 / 注入队列仍由 MyUserService 内部处理。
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

    /** 在指定 display 注入按键事件。 */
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

    /** 开关 WiFi：在 SuperServer 进程内调用，使用 SuperServer APP 的权限。 */
    fun setWifiEnabled(context: Context, enable: Boolean): Boolean {
        // 只在已有连接时调用，避免在语音回调主线程上同步等待绑定 / 冷启动。
        val userService = get() ?: return false
        return runCatching { userService.setWifiEnabled(enable) }
            .onFailure { AppLog.logW("$TAG setWifiEnabled error: ${it.message}") }
            .getOrDefault(false)
    }

    /** 开关蓝牙：在 SuperServer 进程内调用，使用 SuperServer APP 的权限。 */
    fun setBluetoothEnabled(context: Context, enable: Boolean): Boolean {
        val userService = get() ?: return false
        return runCatching { userService.setBluetoothEnabled(enable) }
            .onFailure { AppLog.logW("$TAG setBluetoothEnabled error: ${it.message}") }
            .getOrDefault(false)
    }

    /**
     * 强制停止目标 APP 进程（在 SuperServer / system / root 身份下执行）。
     *
     * <p>使用已缓存的 UserService，不触发绑定 / 冷启动，避免主线程阻塞。</p>
     */
    fun forceStopPackage(context: Context, packageName: String): Boolean {
        if (packageName.isBlank() || packageName == context.packageName) return false
        val userService = get() ?: return false
        return runCatching {
            userService.forceStopPackage(packageName)
        }.onFailure {
            AppLog.logW("$TAG forceStopPackage error pkg=$packageName: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * 通过绑定的 MyUserService 重启指定无障碍服务（先停止再重新启动）。
     * 优先在 system uid=1000 / root / shell 特权进程内直接写安全设置。
     */
    fun restartAccessibilityService(
        context: Context,
        packageName: String,
        serviceClassName: String
    ): Boolean {
        val userService = get() ?: bind(context) ?: return false
        return runCatching {
            userService.restartAccessibilityService(packageName, serviceClassName)
        }.onFailure {
            AppLog.logW("$TAG restartAccessibilityService error: ${it.message}")
        }.getOrDefault(false)
    }

    /** 销毁 UserService 并清空缓存。 */
    fun release(context: Context) {
        synchronized(lock) {
            runCatching { service?.destroy() }
            localService = null
            if (!SystemPrivilege.isEnabled(context)) {
                MySuperServerClient.destroyUserService(MyUserService::class.java.name)
                runCatching { binder?.unlinkToDeath(deathRecipient, 0) }
            }
            binder = null
            service = null
        }
        AppLog.logI("$TAG UserService 已释放")
    }
}
