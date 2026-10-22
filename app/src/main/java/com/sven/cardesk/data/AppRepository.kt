package com.sven.cardesk.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Process
import com.sven.cardesk.utils.IconUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

class AppRepository(private val context: Context) {

    private val packageManager: PackageManager = context.packageManager

    @Suppress("DEPRECATION")
    suspend fun loadLaunchableApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        val collator = Collator.getInstance(Locale.CHINA)
        val apps = LinkedHashMap<String, AppInfo>()

        fun add(
            packageName: String,
            label: CharSequence,
            icon: android.graphics.drawable.Drawable,
            isSystem: Boolean
        ) {
            if (packageName == context.packageName) return
            val resolvedLabel = label.toString().ifBlank { packageName }
            apps.putIfAbsent(
                packageName,
                AppInfo(
                    packageName = packageName,
                    label = resolvedLabel,
                    icon = runCatching { IconUtils.rounded(context, icon) }
                        .getOrDefault(icon),
                    isSystem = isSystem,
                    popularity = PopularApps.rankFor(packageName, resolvedLabel)
                )
            )
        }

        // 1. Installed apps that expose a launch intent. This includes apps that do not
        //    declare the standard LAUNCHER category on some car ROMs.
        runCatching {
            packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList()).forEach { info ->
            val packageName = info.packageName
            if (packageName == context.packageName) return@forEach
            val intent = runCatching {
                packageManager.getLaunchIntentForPackage(packageName)
            }.getOrNull() ?: return@forEach
            add(
                packageName,
                runCatching { packageManager.getApplicationLabel(info) }
                    .getOrDefault(packageName),
                runCatching { packageManager.getApplicationIcon(info) }
                    .getOrDefault(android.graphics.drawable.ColorDrawable(0)),
                isSystemApp(info)
            )
        }

        // 2. Standard launcher activities.
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        runCatching {
            packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList()).forEach { resolved ->
            val info = resolved.activityInfo
            if (info == null || info.packageName == context.packageName) return@forEach
            add(
                info.packageName,
                runCatching { resolved.loadLabel(packageManager) }
                    .getOrDefault(info.packageName),
                runCatching { resolved.loadIcon(packageManager) }
                    .getOrDefault(android.graphics.drawable.ColorDrawable(0)),
                isSystemApp(info.applicationInfo)
            )
        }

        // 3. LauncherApps is the canonical source for launcher-visible activities.
        runCatching {
            context.getSystemService(LauncherApps::class.java)
                ?.getActivityList(null, Process.myUserHandle())
        }.getOrNull().orEmpty().forEach { activityInfo ->
            val info = activityInfo.applicationInfo
            add(
                info.packageName,
                activityInfo.label,
                runCatching { activityInfo.getBadgedIcon(0) }
                    .getOrDefault(android.graphics.drawable.ColorDrawable(0)),
                isSystemApp(info)
            )
        }

        apps.values.sortedWith { first, second -> collator.compare(first.label, second.label) }
    }

    private fun isSystemApp(info: ApplicationInfo?): Boolean {
        if (info == null) return false
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return info.flags and systemFlags != 0
    }
}
