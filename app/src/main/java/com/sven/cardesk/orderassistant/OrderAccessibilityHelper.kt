package com.sven.cardesk.orderassistant

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.superserver.MySuperServerClient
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

    fun ensureEnabled(context: Context) {
        if (isEnabled(context)) return
        val appContext = context.applicationContext
        if (hasWriteSecureSettings(appContext)) {
            applySecureSettings(appContext)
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
        val targetComponent = ComponentName.unflattenFromString(target)
        val exists = services.any {
            it.equals(target, ignoreCase = true) ||
                    (targetComponent != null &&
                            it.equals(targetComponent.flattenToShortString(), ignoreCase = true))
        }
        if (exists) {
            return current
        }
        return (services + target).joinToString(":")
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private const val RETRY_INTERVAL_MS = 60_000L
}
