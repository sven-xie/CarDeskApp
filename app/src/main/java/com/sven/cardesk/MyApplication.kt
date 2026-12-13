package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.log.BuglyCrashReporter
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.core.system.ScreenRotationSupport
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.privileged.SystemPrivilege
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
        SystemPrivilege.init(this)
        // 隐私协议同意后，每次进程启动都尽早注册崩溃处理器，
        // 避免只在 StartActivity 流程中初始化而漏掉启动阶段 / 二次启动的崩溃。
        if (PrivacyConsent.isAgreed(this)) {
            BuglyCrashReporter.init(this)
        }
        // 恢复平板横竖屏切换：旧版本曾关闭系统自动旋转，这里只做一次性恢复。
        ScreenRotationSupport.restoreAutoRotation(this)
        ThemeController.applyFixedDarkTheme()
        AppLog.logI("MyApplication 基础初始化完成")
    }
}
