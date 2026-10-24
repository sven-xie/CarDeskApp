package com.sven.cardesk.orderassistant

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.sven.cardesk.core.log.AppLog

/**
 * Enables the assistant accessibility service automatically on system builds. On regular builds
 * (no WRITE_SECURE_SETTINGS) the service is optional and OCR keeps the feature fully working.
 */
object OrderAccessibilityHelper {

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
            AppLog.i("OrderAccessibilityHelper enabled assistant accessibility service")
        }.onFailure {
            AppLog.i("OrderAccessibilityHelper unable to auto-enable service: $it")
        }
    }
}
