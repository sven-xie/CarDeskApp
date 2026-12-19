package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.userservice.IMyUserService
import com.sven.cardesk.userservice.UserServiceClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在系统版本上自动开启助手无障碍服务。
 *
 * 优先级：
 * 1. APP 自身已有 WRITE_SECURE_SETTINGS（系统 / priv-app 构建）：直接写安全设置；
 * 2. 没有该权限时，借助已连接的 MySuperServer（Shizuku / root shell）执行
 *    `pm grant` 与 `settings put`，普通安装也能自动开启；
 * 3. superServer 不可用时静默跳过，OCR 仍可保证功能完整可用。
 */
object OrderAccessibilityHelper {

    var orderAssistantNewOrderWarnTips = false

    /** 防止引擎启动、设置页、语音指令同时触发多次开启流程。 */
    private val enabling = AtomicBoolean(false)

    /** 是否已注册 MyUserService 绑定成功回调。 */
    private val userServiceHookRegistered = AtomicBoolean(false)

    /** MyUserService 绑定成功后是否正在执行无障碍重启，避免与 ensureEnabled 并发写设置。 */
    @Volatile
    private var restartingViaUserService = false

    /** 每个进程只做一次“设置已开启但服务未绑定”的补偿重绑，避免死循环。 */
    private val rebindChecked = AtomicBoolean(false)

    /** superServer 不可用时避免每次 refresh 都重新等待一次连接超时。 */
    @Volatile
    private var lastAttemptAt = 0L

    private fun componentName(context: Context): ComponentName =
        ComponentName(context.packageName, OrderAccessibilityService::class.java.name)

    fun isServiceConnected(): Boolean = OrderAccessibilityService.instance != null

    /**
     * 主动退出 APP 时断开无障碍服务。
     *
     * 无障碍服务由系统绑定，直接杀进程后系统会重新连接并拉起 APP；
     * 退出前调用 [AccessibilityService.disableSelf] 让系统不再重连。
     * 下次打开 APP 时 [ensureEnabled] 会按需重新开启。
     */
    fun disableSelf() {
        val service = OrderAccessibilityService.instance ?: return
        runCatching { service.disableSelf() }
            .onSuccess { AppLog.logI("OrderAccessibilityHelper 已断开无障碍服务") }
            .onFailure { AppLog.logW("OrderAccessibilityHelper 断开无障碍服务失败：${it.message}") }
    }

    fun isEnabled(context: Context): Boolean {
        return runCatching {
            val enabled = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) == 1
            if (!enabled) return false
            val services = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val component = componentName(context)
            services.split(':').any {
                it.equals(component.flattenToString(), ignoreCase = true) ||
                        it.equals(component.flattenToShortString(), ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    /**
     * 注册 MyUserService 绑定成功回调：绑定成功后由 system uid=1000 的
     * UserService 通过代码先停止再重新启动无障碍服务，避免系统不重新绑定。
     */
    fun registerUserServiceRestart(context: Context) {
        val appContext = context.applicationContext ?: context
        if (!userServiceHookRegistered.compareAndSet(false, true)) return
        UserServiceClient.addServiceBoundListener(
            appContext,
            UserServiceClient.ServiceBoundListener { ctx, service ->
                restartAccessibilityWhenUserServiceBound(ctx, service)
            }
        )
    }

    private fun restartAccessibilityWhenUserServiceBound(
        context: Context,
        service: IMyUserService
    ) {
        val uid = runCatching { service.uid }.getOrDefault(-1)
        AppLog.logI("OrderAccessibilityHelper MyUserService 绑定成功 uid=$uid")
        if (uid != 1000) {
            AppLog.logI(
                "OrderAccessibilityHelper MyUserService uid=$uid 非 system(1000)，" +
                        "跳过 UserService 重启无障碍服务"
            )
            return
        }
        val appContext = context.applicationContext ?: context
        val component = componentName(appContext)
        var needFallback = false
        restartingViaUserService = true
        try {
            // 先停止再重新启动：由 uid=1000 的 UserService 在特权进程内直接写
            // 安全设置（移除组件 -> 等待系统解绑 -> 重新加入并开启）。
            AppLog.logI(
                "OrderAccessibilityHelper 通过 uid=$uid UserService 重启无障碍服务 " +
                        "component=${component.flattenToString()}"
            )
            val restarted = runCatching {
                service.restartAccessibilityService(
                    appContext.packageName,
                    OrderAccessibilityService::class.java.name
                )
            }.onFailure {
                AppLog.logW("OrderAccessibilityHelper UserService 重启无障碍异常：${it.message}")
            }.getOrDefault(false)
            AppLog.logI("OrderAccessibilityHelper UserService 重启无障碍结果=$restarted")
            if (restarted) {
                rebindChecked.set(false)
                scheduleRebindCheckIfNeeded(appContext)
            } else {
                needFallback = true
            }
        } finally {
            restartingViaUserService = false
        }
        if (needFallback) {
            lastAttemptAt = 0L
            ensureEnabled(appContext)
        }
    }

    fun ensureEnabled(context: Context) {
        val appContext = context.applicationContext
        if (restartingViaUserService) {
            scheduleRebindCheckIfNeeded(appContext)
            return
        }
        if (isEnabled(appContext)) {
            // 设置项已开启，但覆盖安装 / 强杀后系统可能没有重新绑定服务。
            scheduleRebindCheckIfNeeded(appContext)
            return
        }
        if (hasWriteSecureSettings(appContext)) {
            applySecureSettings(appContext)
            scheduleRebindCheckIfNeeded(appContext)
            return
        }
        // 普通安装没有 WRITE_SECURE_SETTINGS：交给 superServer（shell/root）处理。
        // binder 连接与 shell 执行都可能耗时，放到后台线程，避免卡住主线程。
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < RETRY_INTERVAL_MS) return
        if (!enabling.compareAndSet(false, true)) return
        lastAttemptAt = now
        Thread({
            try {
                if (tryEnableViaSuperServer(appContext)) {
                    AppLog.logI("OrderAccessibilityHelper 已通过 superServer 开启无障碍服务")
                    scheduleRebindCheckIfNeeded(appContext)
                } else {
                    AppLog.logI(
                        "OrderAccessibilityHelper 无法自动开启无障碍服务" +
                                "（superServer 未连接且无 WRITE_SECURE_SETTINGS），OCR 仍可用"
                    )
                }
            } catch (t: Throwable) {
                AppLog.logI("OrderAccessibilityHelper 自动开启无障碍服务异常：$t")
            } finally {
                enabling.set(false)
            }
        }, "OrderAccessibilityEnable").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Android 在 APP 覆盖安装 / force-stop 时可能先把无障碍进程标记为 bad，
     * 之后即使设置项仍是开启状态也不会再发起绑定。这里延迟检查一次：
     * 服务仍未连上就重新挂一下自己的组件，触发系统重新绑定。
     */
    private fun scheduleRebindCheckIfNeeded(context: Context) {
        if (OrderAccessibilityService.instance != null) return
        if (!rebindChecked.compareAndSet(false, true)) return
        Thread({
            try {
                Thread.sleep(REBIND_CHECK_DELAY_MS)
                if (OrderAccessibilityService.instance != null) return@Thread
                AppLog.logI("OrderAccessibilityHelper 设置已开启但服务未绑定，尝试重新绑定")
                if (hasWriteSecureSettings(context)) {
                    forceRebind(context)
                } else {
                    forceRebindViaShell(context)
                }
                Thread.sleep(REBIND_CHECK_DELAY_MS)
                if (OrderAccessibilityService.instance != null) {
                    AppLog.logI("OrderAccessibilityHelper 无障碍服务已恢复绑定")
                } else {
                    AppLog.logW("OrderAccessibilityHelper 无障碍服务仍未绑定，继续使用 OCR")
                }
            } catch (t: Throwable) {
                AppLog.logI("OrderAccessibilityHelper 重绑检查异常：$t")
            }
        }, "OrderAccessibilityRebind").apply {
            isDaemon = true
            start()
        }
    }

    private fun forceRebind(context: Context) {
        runCatching {
            val resolver = context.contentResolver
            val target = componentName(context).flattenToString()
            val current = Settings.Secure.getString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val others = current.split(':').filter {
                it.isNotBlank() && !isSameComponent(it, target)
            }
            // 先摘掉自己再挂回去，只影响本服务，不动其他无障碍服务。
            Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                others.joinToString(":")
            )
            Thread.sleep(REBIND_GAP_MS)
            Settings.Secure.putString(
                resolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                (others + target).joinToString(":")
            )
            Settings.Secure.putInt(
                resolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            AppLog.logI("OrderAccessibilityHelper 已重新挂载无障碍服务")
        }.onFailure {
            AppLog.logI("OrderAccessibilityHelper 重新挂载无障碍服务失败：$it")
        }
    }

    private fun forceRebindViaShell(context: Context) {
        // 系统签名模式没有启动 MySuperServer，ensureConnected() 会恒 true，
        // 但 execShell 实际不可用；直接跳过，避免无效等待与误导日志。
        if (SystemPrivilege.isEnabled(context)) return
        if (!MySuperServerClient.ensureConnected()) return
        val target = componentName(context).flattenToString()
        val current = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        val others = current.split(':').filter {
            it.isNotBlank() && !isSameComponent(it, target)
        }
        val command = "settings put secure enabled_accessibility_services " +
                "${shellQuote(others.joinToString(":"))} && sleep 0.3 && " +
                "settings put secure enabled_accessibility_services " +
                "${shellQuote((others + target).joinToString(":"))} && " +
                "settings put secure accessibility_enabled 1"
        val result = MySuperServerClient.execShell(command)
        AppLog.logI("OrderAccessibilityHelper shell 重新挂载无障碍服务 -> $result")
    }

    private fun hasWriteSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

    /** 有 WRITE_SECURE_SETTINGS 时直接写安全设置。 */
    private fun applySecureSettings(context: Context) {
        runCatching {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val target = componentName(context).flattenToString()
            val updated = appendComponent(current, target)
            if (updated != current) {
                Settings.Secure.putString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    updated
                )
            }
            Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                1
            )
            AppLog.logI("OrderAccessibilityHelper enabled assistant accessibility service")
        }.onFailure {
            AppLog.logI("OrderAccessibilityHelper unable to auto-enable service: $it")
        }
    }

    /**
     * 通过 MySuperServer 的 shell/root 身份授权并开启无障碍服务。
     *
     * `WRITE_SECURE_SETTINGS` 是 `signature|privileged|development` 权限，
     * shell 可以 `pm grant`；即使个别车机拦截了授权，也可以直接由 shell
     * 写 `settings put secure ...`，效果与 adb 手动执行完全一致。
     */
    private fun tryEnableViaSuperServer(context: Context): Boolean {
        // 系统签名模式没有 MySuperServer；ensureConnected() 恒 true 但 execShell
        // 一定失败。此时只能依赖 WRITE_SECURE_SETTINGS，缺失时由用户在系统设置
        // 里手动开启无障碍服务。
        if (SystemPrivilege.isEnabled(context)) {
            AppLog.logW(
                "OrderAccessibilityHelper 系统签名模式缺少 WRITE_SECURE_SETTINGS，" +
                        "无法自动开启无障碍服务，请手动开启"
            )
            return false
        }
        if (!MySuperServerClient.ensureConnected()) {
            return false
        }
        val packageName = context.packageName
        val grantResult = MySuperServerClient.execShell(
            "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
        )
        AppLog.logI("OrderAccessibilityHelper pm grant result=$grantResult")

        val target = componentName(context).flattenToString()
        val current = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        val updated = appendComponent(current, target)
        if (updated != current) {
            val setResult = MySuperServerClient.execShell(
                "settings put secure enabled_accessibility_services ${shellQuote(updated)}"
            )
            AppLog.logI(
                "OrderAccessibilityHelper settings put enabled_accessibility_services -> $setResult"
            )
        }
        val enableResult = MySuperServerClient.execShell(
            "settings put secure accessibility_enabled 1"
        )
        AppLog.logI("OrderAccessibilityHelper settings put accessibility_enabled -> $enableResult")
        return !enableResult.startsWith("failed")
    }

    /** 把目标服务追加到已启用列表，保留其他无障碍服务。 */
    private fun appendComponent(current: String, target: String): String {
        val services = current.split(':').filter { it.isNotBlank() }
        if (services.any { isSameComponent(it, target) }) {
            return current
        }
        return (services + target).joinToString(":")
    }

    /** 兼容 `pkg/cls` 与 `pkg/.cls` 两种写法。 */
    private fun isSameComponent(value: String, target: String): Boolean {
        if (value.equals(target, ignoreCase = true)) return true
        val targetComponent = ComponentName.unflattenFromString(target) ?: return false
        return value.equals(targetComponent.flattenToShortString(), ignoreCase = true)
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private const val RETRY_INTERVAL_MS = 60_000L

    /** 等待系统完成首次绑定后再检查，避免正常的慢绑定被误判。 */
    private const val REBIND_CHECK_DELAY_MS = 2_500L

    /** 摘掉 / 挂回组件之间的间隔，让 AccessibilityManagerService 感知到状态变化。 */
    private const val REBIND_GAP_MS = 300L
}
