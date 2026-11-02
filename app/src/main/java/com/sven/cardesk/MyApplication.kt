package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.location.MySpeedMonitor
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.utils.Utils

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.i("MyApplication 进程启动，开始基础初始化")
        Utils.init(this)
        LifecycleUtils.init(this)
        MySpeedMonitor.start(this)
        AppLog.init(this)
        ThemeController.applyStoredTheme(this)
        AppLog.i("MyApplication 基础初始化完成")
    }
}
