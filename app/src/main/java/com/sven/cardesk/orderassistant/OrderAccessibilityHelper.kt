package com.sven.cardesk.orderassistant

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog

/**
 * 在系统版本上自动开启助手无障碍服务。普通版本没有 WRITE_SECURE_SETTINGS 权限时，
 * 该服务为可选能力，OCR 仍可保证功能完整可用。
 */
object OrderAccessibilityHelper {

    var orderAssistantNewOrderWarnTips = false

    private fun componentName(context: Context): ComponentName =
        ComponentName(context.packageName, OrderAccessibilityService::class.java.name)

    fun isServiceConnected(): Boolean = OrderAccessibilityService.instance != null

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
        if (ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.WRITE_SECURE_SETTINGS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.logI("OrderAccessibilityHelper 缺少 WRITE_SECURE_SETTINGS 权限，跳过自动开启无障碍服务")
            return
        }
        runCatching {
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val target = componentName(context).flattenToString()
            if (current.split(':').none { it.equals(target, ignoreCase = true) }) {
                val updated = if (current.isBlank()) target else "$current:$target"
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
}
