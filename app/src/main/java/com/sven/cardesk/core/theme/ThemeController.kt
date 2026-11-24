package com.sven.cardesk.core.theme

import androidx.appcompat.app.AppCompatDelegate
import com.sven.cardesk.core.log.AppLog

/**
 * 主题控制。
 *
 * 产品固定使用深色模式：设置页不再提供深浅色切换，
 * 所有页面始终按深色主题资源渲染。
 */
object ThemeController {

    fun applyFixedDarkTheme() {
        AppLog.logI("ThemeController 应用固定深色主题")
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
    }
}
