package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.log.CrashHandler
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.update.AppUpdateManager
import com.sven.cardesk.utils.Utils

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Utils.init(this)
        AppLog.init(this)
        CrashHandler.install(this)
        HiddenApiAccess.allow()
        ThemeController.applyStoredTheme(this)
        AnalyticsTracker.track("app_start")
        AppUpdateManager.start(this)
    }
}
