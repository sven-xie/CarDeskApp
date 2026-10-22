package com.sven.cardesk

import android.app.Application
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.theme.ThemeController
import com.sven.cardesk.utils.Utils

class MyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Utils.init(this)
        AppLog.init(this)
        ThemeController.applyStoredTheme(this)
    }
}
