package com.sven.cardesk.media

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

object MediaNotificationAccess {

    private const val ENABLED_LISTENERS = "enabled_notification_listeners"

    private fun component(context: Context): ComponentName =
        ComponentName(context, MediaNotificationListenerService::class.java)

    fun isEnabled(context: Context): Boolean {
        if (context.checkSelfPermission(Manifest.permission.MEDIA_CONTENT_CONTROL) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            ENABLED_LISTENERS
        ).orEmpty()
        val target = component(context)
        return enabled.split(':').any { entry ->
            entry.isNotBlank() && ComponentName.unflattenFromString(entry) == target
        }
    }

    fun openSettings(context: Context) {
        val target = component(context)
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    target.flattenToString()
                )
        } else {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}
