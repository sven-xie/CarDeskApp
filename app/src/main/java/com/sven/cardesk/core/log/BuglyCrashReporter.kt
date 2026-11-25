package com.sven.cardesk.core.log

import android.content.Context
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.utils.DeviceIdUtil
import com.tencent.bugly.crashreport.CrashReport

/**
 * Bugly 崩溃上报统一入口。
 *
 * 优化点：
 * - 隐私协议同意后，Application 启动即初始化，避免只在 StartActivity 之后才注册
 *   崩溃处理器，导致启动阶段 / 二次启动的崩溃漏报；
 * - debug 包同样初始化（isDebug = true），本地测试产生的崩溃会立即上报并输出 Bugly 日志；
 * - 显式开启 Java、Native、ANR 监控，并允许崩溃发生后立即尝试上传（uploadSpotCrash），
 *   避免车机把进程回收后、用户长时间不再打开 APP 导致报告一直留在本地；
 * - 设置稳定的设备 ID 与渠道，便于在 Bugly 控制台区分设备与构建。
 */
object BuglyCrashReporter {

    /** 车小伴在 Bugly 控制台注册的 AppID（可用 local.properties 的 bugly.appId 覆盖）。 */
    private val APP_ID = BuildConfig.BUGLY_APP_ID

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        if (!PrivacyConsent.canInitialize(appContext, "BuglyCrashReporter")) return
        synchronized(this) {
            if (initialized) return
            runCatching {
                val strategy = CrashReport.UserStrategy(appContext).apply {
                    appVersion = BuildConfig.VERSION_NAME
                    appChannel = buildChannel()
                    appPackageName = appContext.packageName
                    isEnableNativeCrashMonitor = true
                    isEnableANRCrashMonitor = true
                    isEnableCatchAnrTrace = true
                    isEnableRecordAnrMainStack = true
                    isUploadProcess = true
                    isUploadSpotCrash = true
                    appReportDelay = 0L
                }
                CrashReport.initCrashReport(appContext, APP_ID, BuildConfig.DEBUG, strategy)
                runCatching {
                    CrashReport.setDeviceId(appContext, DeviceIdUtil.getAndroidId())
                }.onFailure {
                    AppLog.logW("BuglyCrashReporter 设置设备 ID 失败：${it.message}")
                }
                initialized = true
                AppLog.logI(
                    "BuglyCrashReporter 初始化完成 appId=$APP_ID " +
                            "version=${BuildConfig.VERSION_NAME} channel=${buildChannel()} " +
                            "debug=${BuildConfig.DEBUG}"
                )
            }.onFailure {
                AppLog.logE("BuglyCrashReporter 初始化失败", it)
            }
        }
    }

    /** debug 包崩溃自测：抛出未捕获的 Java 异常。 */
    fun testJavaCrash() {
        if (!BuildConfig.DEBUG) return
        CrashReport.testJavaCrash()
    }

    /** debug 包崩溃自测：触发 Native 崩溃。 */
    fun testNativeCrash() {
        if (!BuildConfig.DEBUG) return
        CrashReport.testNativeCrash()
    }

    /** debug 包崩溃自测：触发 ANR。 */
    fun testAnrCrash() {
        if (!BuildConfig.DEBUG) return
        CrashReport.testANRCrash()
    }

    private fun buildChannel(): String =
        if (BuildConfig.DEBUG) {
            "${BuildConfig.UMENG_CHANNEL}_debug"
        } else {
            BuildConfig.UMENG_CHANNEL
        }
}
