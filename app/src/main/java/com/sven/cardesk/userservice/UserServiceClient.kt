package com.sven.cardesk.userservice

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.view.Surface
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.MySuperServerClient

/**
 * APP 侧 UserService 客户端。
 *
 * <p>首次调用时通过 MySuperServer 在 app_process 进程中创建 UserService，
 * 后续复用同一个 Binder。UserService 运行在 shell/root 进程，因此可以直接
 * 创建 VirtualDisplay、启动第三方 Activity、执行 shell 等。</p>
 */
object UserServiceClient {

    private const val TAG = "UserServiceClient"
    private const val USER_SERVICE_VERSION = 4

    private val lock = Any()

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var service: IMyUserService? = null

    /** 传给 UserService，用于 APP 进程死亡时自动释放 virtual display。 */
    private val appBinder = Binder()

    private val deathRecipient = IBinder.DeathRecipient {
        AppLog.w("$TAG UserService Binder 已断开")
        synchronized(lock) {
            binder = null
            service = null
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
                USER_SERVICE_VERSION
            ) ?: return null
            runCatching { newBinder.linkToDeath(deathRecipient, 0) }
            binder = newBinder
            service = IMyUserService.Stub.asInterface(newBinder)
            runCatching { service?.attachAppBinder(appBinder) }
            AppLog.i("$TAG UserService 已创建：$className")
            return service
        }
    }

    fun get(): IMyUserService? {
        val current = service ?: return null
        return current.takeIf { binder?.isBinderAlive == true }
    }

    fun getUid(): Int = get()?.uid ?: -1

    fun execShell(command: String): String =
        get()?.execShell(command) ?: "failed: UserService not connected"

    /** 绑定（如有需要）并通过 UserService 启动 Activity。 */
    fun startActivity(context: Context, intent: Intent, displayId: Int): Boolean {
        val userService = bind(context) ?: return false
        return runCatching { userService.startActivity(intent, displayId) }
            .onFailure { AppLog.w("$TAG startActivity error: ${it.message}") }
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
        surface: Surface,
        flags: Int = com.sven.cardesk.superserver.DisplayFlagHelper.getDisplayFlagForRoot()
    ): Int {
        val userService = bind(context) ?: return -1
        return runCatching {
            userService.createVirtualDisplayWithFlags(
                name,
                width,
                height,
                dpi,
                surface,
                flags
            )
        }.onFailure {
            AppLog.w("$TAG createVirtualDisplay error: ${it.message}")
        }.getOrDefault(-1)
    }

    fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        runCatching { get()?.resizeVirtualDisplay(displayId, width, height, dpi) }
            .onFailure { AppLog.w("$TAG resizeVirtualDisplay error: ${it.message}") }
    }

    fun setVirtualDisplaySurface(displayId: Int, surface: Surface) {
        runCatching { get()?.setVirtualDisplaySurface(displayId, surface) }
            .onFailure { AppLog.w("$TAG setVirtualDisplaySurface error: ${it.message}") }
    }

    /** 通过 superServer shell 进程设置 displayId 并注入触摸。 */
    fun injectTouch(event: android.view.MotionEvent, displayId: Int): Boolean {
        val userService = get() ?: return false
        return runCatching {
            userService.injectTouch(event, displayId)
            true
        }.onFailure {
            AppLog.w("$TAG injectTouch error: ${it.message}")
        }.getOrDefault(false)
    }

    /** 通过 superServer shell 进程设置 displayId 并注入按键。 */
    fun injectKey(event: android.view.KeyEvent, displayId: Int): Boolean {
        val userService = get() ?: return false
        return runCatching {
            userService.injectKey(event, displayId)
            true
        }.onFailure {
            AppLog.w("$TAG injectKey error: ${it.message}")
        }.getOrDefault(false)
    }

    fun releaseVirtualDisplay(displayId: Int) {
        runCatching { get()?.releaseVirtualDisplay(displayId) }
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
        AppLog.i("$TAG UserService 已释放")
    }
}
