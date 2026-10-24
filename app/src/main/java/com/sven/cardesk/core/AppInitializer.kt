package com.sven.cardesk.core

import android.content.Context
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.update.AppUpdateManager
import com.tencent.bugly.crashreport.CrashReport
import com.umeng.analytics.MobclickAgent
import com.umeng.commonsdk.UMConfigure
import java.util.concurrent.atomic.AtomicBoolean

object AppInitializer {

    private val initialized = AtomicBoolean(false)

    fun initialize(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        HiddenApiAccess.allow()
        AnalyticsTracker.init(appContext)
        // Warm the installed-app cache in the background so the quick launch row can be
        // rendered from disk on the next launch.
        AppRepository.get(appContext).warmUp()
        initBugly(appContext)
        initUmeng(appContext)
        AppUpdateManager.start(appContext)
        AppLog.i("App initialized after privacy consent")
    }

    private fun initBugly(context: Context) {
        if (BuildConfig.DEBUG) return
        runCatching {
            CrashReport.initCrashReport(context, "6e2599c461", false)
        }.onFailure {
            AppLog.w("Bugly init failed: ${it.message}")
        }
    }

    private fun initUmeng(context: Context) {
        runCatching {
            MobclickAgent.setPageCollectionMode(MobclickAgent.PageMode.AUTO)
            UMConfigure.preInit(
                context,
                BuildConfig.UMENG_APP_KEY,
                BuildConfig.UMENG_CHANNEL
            )
            Thread {
                runCatching {
                    UMConfigure.setLogEnabled(BuildConfig.DEBUG)
                    UMConfigure.init(
                        context,
                        BuildConfig.UMENG_APP_KEY,
                        BuildConfig.UMENG_CHANNEL,
                        UMConfigure.DEVICE_TYPE_PHONE,
                        ""
                    )
                }.onFailure {
                    AppLog.w("Umeng init failed: ${it.message}")
                }
                AnalyticsTracker.track("app_start")
            }.start()
        }.onFailure {
            AppLog.w("Umeng setup failed: ${it.message}")
        }
    }
}
