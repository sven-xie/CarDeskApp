package com.sven.cardesk.update

import com.sven.cardesk.account.AppConfig

object UpdateConfig {
    fun manifestUrl(): String = AppConfig.LOGIN_BASE_URL + "yunphone/mycar/appVersion"
    const val CHECK_INTERVAL_MS = 60L * 60L * 1000L
    const val RETRY_INTERVAL_MS = 30L * 60L * 1000L
    const val INITIAL_DELAY_MS = 15_000L
    const val APK_NAME = "mycardesk-update.apk"
}
