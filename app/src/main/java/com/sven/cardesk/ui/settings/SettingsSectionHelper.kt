package com.sven.cardesk.ui.settings

import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils

/**
 * 设置页子模块 Helper 基类。
 *
 * 每个设置分组（账号 / 订单助手 / 快捷应用 / 桌面 / 外观 / 顶栏 / Dock / 关于）
 * 都由独立的 Helper 负责自身的视图绑定、状态读取与交互逻辑，
 * [SettingsActivity] 只负责装配各 Helper 并转发生命周期。
 */
abstract class SettingsSectionHelper(protected val activity: SettingsActivity) {

    protected val preferences: DesktopPreferences
        get() = activity.preferences

    protected fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    protected fun toast(message: String) {
        ToastUtils.show(activity, message)
    }
}
