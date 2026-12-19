package com.sven.cardesk.core

import android.content.Context
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.account.WeChatAuthManager
import com.sven.cardesk.core.location.MySpeedMonitor
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.log.BuglyCrashReporter
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.core.system.HiddenApiAccess
import com.sven.cardesk.data.AppRepository
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.privileged.SystemPrivilege
import com.sven.cardesk.superserver.MySuperServerClient
import com.sven.cardesk.userservice.UserServiceClient
import com.umeng.analytics.MobclickAgent
import com.umeng.commonsdk.UMConfigure
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 第三方 SDK / 插件统一初始化入口。
 *
 * 全局准则：必须等用户在隐私弹窗中点击“同意”后才允许调用。
 * 这里集中处理：Bugly、友盟、定位、微信、应用缓存、更新、隐藏 API。
 */
object AppInitializer {

    private val initialized = AtomicBoolean(false)

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        // 防御性检查：未同意隐私协议时不允许任何插件初始化。
        if (!PrivacyConsent.canInitialize(appContext, "AppInitializer")) return
        if (!initialized.compareAndSet(false, true)) return
        AppLog.logI("AppInitializer 开始初始化")
        // 崩溃上报最先初始化，保证后续 SDK / 定位 / OCR 等初始化过程中的异常也能被捕获。
        BuglyCrashReporter.init(appContext)
        HiddenApiAccess.allow()
        // MyUserService 绑定成功后由 system uid=1000 的 UserService 重启无障碍服务。
        OrderAccessibilityHelper.registerUserServiceRestart(appContext)
        if (SystemPrivilege.isEnabled(appContext)) {
            // 系统签名 / priv-app：MyUserService 直接在 APP 进程内实例化，
            // 仍走 IMyUserService / UserServiceClient 原逻辑，只是不经 SuperServer。
            AppLog.logI("AppInitializer 系统签名模式，使用 APP 进程内 MyUserService")
            UserServiceClient.prewarm(appContext)
        } else {
            // 启动常驻特权服务进程，供 ShizukuBinderWrapper / UserService 使用。
            MySuperServerClient.startAsync(appContext)
            // 后台预热 UserService，避免首次打开副屏窗口时等待冷启动并触发超时。
            UserServiceClient.prewarm(appContext)
        }
        AnalyticsTracker.init(appContext)
        // 在后台预热已安装应用缓存，使下次启动时快捷启动栏可以直接从磁盘渲染。
        AppRepository.get(appContext).warmUp()
        initUmeng(appContext)
        WeChatAuthManager.init(appContext)
        MySpeedMonitor.start(appContext)
        AppLog.logI("AppInitializer 初始化完成（用户已同意隐私协议）")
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
                    AppLog.logW("AppInitializer 友盟初始化失败：${it.message}")
                }
                AnalyticsTracker.track("app_start")
            }.start()
        }.onFailure {
            AppLog.logW("AppInitializer 友盟预初始化失败：${it.message}")
        }
    }
}
