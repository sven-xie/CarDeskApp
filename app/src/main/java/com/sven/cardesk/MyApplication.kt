package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.ui.helper.AppForegroundTracker
import com.sven.cardesk.utils.LifecycleUtils
import com.sven.cardesk.utils.Utils

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // 这里只允许做与隐私无关的基础初始化。
        // 第三方 SDK / 定位 / 网络 / 统计等必须在隐私协议同意后由 AppInitializer 初始化。
        AppLog.logI("MyApplication 进程启动，开始基础初始化")
        Utils.init(this)
        LifecycleUtils.init(this)
        AppForegroundTracker.init(this)
        AppLog.init(this)
        ThemeController.applyStoredTheme(this)
        AppLog.logI("MyApplication 基础初始化完成")
    }
}
