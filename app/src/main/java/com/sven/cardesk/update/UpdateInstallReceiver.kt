package com.sven.cardesk.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.sven.cardesk.ui.StartActivity
import com.sven.cardesk.core.log.AppLog
import java.io.File

class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        AppLog.logI("UpdateInstallReceiver 收到安装结果：status=$status message=$message")

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                AppLog.logI("UpdateInstallReceiver 安装成功，重启桌面")
                File(context.cacheDir, UpdateConfig.APK_NAME).delete()
                val launch = Intent(context, StartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                runCatching { context.startActivity(launch) }
                    .onFailure { AppLog.logW("UpdateInstallReceiver 重启桌面失败：${it.message}") }
            }

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                AppLog.logI("UpdateInstallReceiver 等待用户确认安装")
                @Suppress("DEPRECATION")
                val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirmation?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (confirmation != null) {
                    runCatching { context.startActivity(confirmation) }
                        .onFailure {
                            AppLog.logW("UpdateInstallReceiver 无法打开安装确认界面：${it.message}")
                            AppUpdatePrompt.onInstallFinished(false)
                        }
                } else {
                    AppLog.logW("UpdateInstallReceiver 安装确认 Intent 为空")
                    AppUpdatePrompt.onInstallFinished(false)
                }
            }

            else -> {
                AppLog.logW("UpdateInstallReceiver 安装失败：status=$status message=$message")
                File(context.cacheDir, UpdateConfig.APK_NAME).delete()
                AppUpdatePrompt.onInstallFinished(false)
            }
        }
    }
}
