package com.sven.cardesk.core.system

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.media.MediaNotificationAccess
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.ui.helper.AppFloatingBubble
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.voice.VoiceAssistantService
import kotlin.system.exitProcess

/**
 * 彻底退出车小伴。
 *
 * 用户主动“退出 APP / 退出应用”时必须同时满足：
 * 1. 结束所有 Activity（主桌面、设置、登录、副屏宿主等）；
 * 2. 停止所有由 APP 启动的 Service（语音助手、接单助手等）；
 * 3. 结束整个 APP 进程，并且不被系统重新拉起。
 *
 * 系统绑定的无障碍服务 / 通知监听服务即使 APP 进程被杀也会被重新连接，
 * 因此优先调用 [ActivityManager.forceStopPackage] 强制停止自身（system 包具备
 * `FORCE_STOP_PACKAGES` 权限）；dev 包没有该权限时降级为主动解绑系统服务后
 * `killProcess`。
 */
object AppExit {

    /** 先让 Activity 完成 finish / onDestroy，再结束进程。 */
    private const val FINISH_DELAY_MS = 400L

    /** forceStopPackage 是异步的，个别 ROM 未及时结束时兜底杀进程。 */
    private const val FORCE_STOP_WATCHDOG_MS = 800L

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var exiting = false

    fun exit(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { exit(context) }
            return
        }
        if (exiting) return
        exiting = true
        val appContext = context.applicationContext
        AppLog.logI("AppExit 开始退出车小伴：停止服务、结束所有 Activity 并退出进程")

        // 1. 用户主动退出后不再显示桌面悬浮球入口。
        runCatching { AppFloatingBubble.suppress() }
            .onFailure { AppLog.logW("AppExit 隐藏悬浮球失败：${it.message}") }

        // 2. 停止 APP 启动的业务服务，释放麦克风 / OCR / TTS 等资源。
        runCatching { OrderAssistantEngine.stop() }
            .onFailure { AppLog.logW("AppExit 停止接单助手失败：${it.message}") }
        runCatching { VoiceAssistantService.stop(appContext) }
            .onFailure { AppLog.logW("AppExit 停止语音助手失败：${it.message}") }

        // 3. 结束所有 Activity（finishAll 会遍历当前存活的全部页面）。
        runCatching { LifecycleUtils.finishAll() }
            .onFailure { AppLog.logW("AppExit 结束 Activity 失败：${it.message}") }

        // 4. 等待页面销毁后结束进程。
        mainHandler.postDelayed({
            val forceStopped = forceStopSelf(appContext)
            if (forceStopped) {
                // 正常情况进程会立即被系统结束；这里再挂一个兜底，兼容个别 ROM。
                mainHandler.postDelayed({ killSelf() }, FORCE_STOP_WATCHDOG_MS)
            } else {
                killSelf()
            }
        }, FINISH_DELAY_MS)
    }

    /**
     * 通过系统接口强制停止自身进程。
     *
     * force-stop 会同时移除通知、断开系统绑定服务并阻止组件被重新拉起，
     * 是“用户主动退出后保持关闭”最可靠的方式。
     */
    private fun forceStopSelf(context: Context): Boolean = runCatching {
        // sharedUserId=android.uid.system 时进程运行在 uid=1000，与 Settings / Telecom
        // 等系统包共享 UID。forceStopPackage 自身可能连带停止同一 UID 的其他系统包，
        // 因此这种情况直接走 killProcess 兜底。
        if (Process.myUid() == Process.SYSTEM_UID) {
            AppLog.logI("AppExit 当前为 system 共享 UID(1000)，跳过 forceStopPackage，直接结束本进程")
            return@runCatching false
        }
        // 隐私协议拒绝等场景可能尚未执行 AppInitializer，这里补一次隐藏 API 豁免，
        // 保证 ActivityManager#forceStopPackage 可以正常反射调用。
        HiddenApiAccess.allow()
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val packageName = context.packageName
        val managerClass = ActivityManager::class.java
        // UserHandle#hashCode() 在框架内直接返回 userId；这里避免依赖隐藏的 myUserId()。
        val userId = Process.myUserHandle().hashCode()
        // 不同 Android 版本的隐藏方法签名不同，按优先级逐个尝试。
        val calls = listOf<() -> Any?>(
            {
                managerClass.getMethod("forceStopPackage", String::class.java)
                    .invoke(manager, packageName)
            },
            {
                managerClass.getMethod(
                    "forceStopPackage",
                    String::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(manager, packageName, userId)
            },
            {
                managerClass.getMethod(
                    "forceStopPackageAsUser",
                    String::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(manager, packageName, userId)
            }
        )
        var lastError: Throwable? = null
        val invoked = calls.any { call ->
            runCatching { call() }
                .onFailure { lastError = it }
                .isSuccess
        }
        if (!invoked) {
            throw lastError ?: IllegalStateException("forceStopPackage 不可用")
        }
        AppLog.logI("AppExit 已请求系统强制停止自身进程")
        true
    }.getOrElse { error ->
        val cause = error.cause ?: error
        AppLog.logW(
            "AppExit 无法强制停止自身（缺少 FORCE_STOP_PACKAGES），改用兜底退出：" +
                    "${cause.javaClass.simpleName} ${cause.message}"
        )
        false
    }

    /** dev 包兜底：主动解绑系统服务后直接结束进程，避免被系统重新拉起。 */
    private fun killSelf() {
        runCatching { OrderAccessibilityHelper.disableSelf() }
            .onFailure { AppLog.logW("AppExit 解绑无障碍服务失败：${it.message}") }
        runCatching { MediaNotificationAccess.unbindSelf() }
            .onFailure { AppLog.logW("AppExit 解绑通知监听失败：${it.message}") }
        AppLog.logI("AppExit 结束 APP 进程 pid=${Process.myPid()}")
        Process.killProcess(Process.myPid())
        exitProcess(0)
    }
}
