package com.sven.cardesk.core.log

import android.content.Context
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.umeng.analytics.MobclickAgent

object AnalyticsTracker {

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        val application = context.applicationContext
        if (!PrivacyConsent.canInitialize(application, "AnalyticsTracker")) return
        appContext = application
    }

    fun track(event: String, params: Map<String, Any?> = emptyMap()) {
        AppLog.event(event, params)
        val context = appContext ?: return
        runCatching {
            if (params.isEmpty()) {
                MobclickAgent.onEvent(context, event)
            } else {
                val data = HashMap<String, Any>()
                params.forEach { (key, value) ->
                    if (value != null) data[key] = value
                }
                MobclickAgent.onEventObject(context, event, data)
            }
        }.onFailure {
            AppLog.logW("AnalyticsTracker 友盟事件上报失败：${it.message}")
        }
    }
}
