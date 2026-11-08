package com.sven.cardesk.ui.settings

import com.sven.cardesk.R
import com.sven.cardesk.core.display.SecondaryDisplayManager
import com.sven.cardesk.databinding.SettingsSectionDesktopBinding
import com.sven.cardesk.ui.SettingsActivity

/**
 * 桌面 / 副屏设置分组：展示虚拟窗口数量与副屏连接状态。
 */
class DesktopSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionDesktopBinding
) : SettingsSectionHelper(activity) {

    fun refresh() {
        val info = SecondaryDisplayManager.getDisplayInfo(activity)
        val virtualWindows = activity.getString(
            R.string.settings_virtual_windows,
            preferences.windowCount
        )
        binding.secondaryStatusText.text = if (info == null) {
            virtualWindows
        } else {
            virtualWindows + "\n" + activity.getString(
                R.string.settings_secondary_status,
                activity.getString(
                    R.string.settings_secondary_connected_size,
                    info.width,
                    info.height
                )
            )
        }
    }
}
