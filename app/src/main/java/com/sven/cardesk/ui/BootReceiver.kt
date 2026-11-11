package com.sven.cardesk.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sven.cardesk.core.log.AppLog

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        AppLog.logI("BootReceiver 收到开机广播，尝试启动桌面")
//        val launchIntent = Intent(context, StartActivity::class.java)
//            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
//        runCatching { context.startActivity(launchIntent) }
//            .onSuccess { AppLog.i("BootReceiver 开机自启已触发") }
//            .onFailure { AppLog.e("BootReceiver 开机自启失败", it) }
    }
}
