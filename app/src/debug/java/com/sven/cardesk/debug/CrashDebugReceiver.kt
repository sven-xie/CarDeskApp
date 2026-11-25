package com.sven.cardesk.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sven.cardesk.core.log.BuglyCrashReporter

/**
 * 仅 debug 包：用于验证 Bugly 崩溃上报链路。
 *
 * - adb shell am broadcast -a com.sven.cardesk.DEBUG_CRASH_JAVA -p com.sven.cardesk
 * - adb shell am broadcast -a com.sven.cardesk.DEBUG_CRASH_NATIVE -p com.sven.cardesk
 * - adb shell am broadcast -a com.sven.cardesk.DEBUG_CRASH_ANR -p com.sven.cardesk
 */
class CrashDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "收到 Bugly 崩溃自测广播：$action")
        when (action) {
            ACTION_JAVA -> BuglyCrashReporter.testJavaCrash()
            ACTION_NATIVE -> BuglyCrashReporter.testNativeCrash()
            ACTION_ANR -> BuglyCrashReporter.testAnrCrash()
        }
    }

    private companion object {
        const val TAG = "CrashDebugReceiver"
        const val ACTION_JAVA = "com.sven.cardesk.DEBUG_CRASH_JAVA"
        const val ACTION_NATIVE = "com.sven.cardesk.DEBUG_CRASH_NATIVE"
        const val ACTION_ANR = "com.sven.cardesk.DEBUG_CRASH_ANR"
    }
}
