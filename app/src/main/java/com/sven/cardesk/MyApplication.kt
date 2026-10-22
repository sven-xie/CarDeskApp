package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.update.AppUpdateManager
import com.sven.cardesk.utils.Utils
import com.umeng.analytics.MobclickAgent
import com.umeng.commonsdk.UMConfigure
import com.tencent.bugly.crashreport.CrashReport

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Utils.init(this)
        AppLog.init(this)
        HiddenApiAccess.allow()
        ThemeController.applyStoredTheme(this)
        if (!BuildConfig.DEBUG) {
            CrashReport.initCrashReport(
                this,
                "6e2599c461",
                false
            )
        }
        AnalyticsTracker.track("app_start")
        AppUpdateManager.start(this)
    }
}
