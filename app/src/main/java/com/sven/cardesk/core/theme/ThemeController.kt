package com.sven.cardesk.core.theme

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences

object ThemeController {

    fun applyStoredTheme(context: Context) {
        val dark = DesktopPreferences(context).isDarkTheme
        AppLog.logI("ThemeController 应用已保存主题：${if (dark) "深色" else "浅色"}")
        AppCompatDelegate.setDefaultNightMode(
            if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    fun setDarkTheme(context: Context, dark: Boolean) {
        AppLog.logI("ThemeController 切换主题：${if (dark) "深色" else "浅色"}")
        DesktopPreferences(context).isDarkTheme = dark
        AppCompatDelegate.setDefaultNightMode(
            if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }
}
