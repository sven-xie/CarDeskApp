package com.sven.cardesk.core.privacy

import android.content.Context
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences

/**
 * 隐私协议状态统一入口。
 *
 * 全局准则：所有第三方 SDK / 插件（统计、崩溃、定位、微信、OCR、TTS、更新等）
 * 必须等用户在隐私弹窗中点击“同意”之后才能初始化。
 *
 * - [isAgreed] 只读取本地隐私状态，不做任何初始化；
 * - [canInitialize] 供各个 SDK 初始化入口做防御性检查；
 * - 首次启动流程中，真正统一初始化位于 [com.sven.cardesk.core.AppInitializer]。
 */
object PrivacyConsent {

    fun isAgreed(context: Context): Boolean {
        return DesktopPreferences(context.applicationContext).privacyAgreed
    }

    /** 检查是否允许初始化；未同意时只记录日志并返回 false。 */
    fun canInitialize(context: Context, tag: String): Boolean {
        val agreed = isAgreed(context)
        if (!agreed) {
            AppLog.logW("$tag 隐私协议未同意，跳过初始化")
        }
        return agreed
    }
}
