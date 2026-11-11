package com.sven.cardesk.ui

import android.app.Activity
import android.content.Intent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.privacy.PrivacyConsent

/**
 * Activity 级隐私守卫。
 *
 * 全局准则：任何会初始化插件或读取设备 / 应用列表的页面，都必须在隐私协议同意后
 * 才能继续执行。被直接拉起（adb、最近任务、外部 Intent）时统一回到隐私确认页。
 */
object PrivacyGuard {

    /**
     * @return true 表示已同意，可以继续；false 表示已跳转隐私页，调用方应立即 return。
     */
    fun ensureAgreed(activity: Activity): Boolean {
        if (PrivacyConsent.isAgreed(activity)) return true
        AppLog.logW("${activity.javaClass.simpleName} 隐私协议未同意，跳转隐私确认页")
        activity.startActivity(Intent(activity, StartActivity::class.java))
        activity.finish()
        return false
    }
}
