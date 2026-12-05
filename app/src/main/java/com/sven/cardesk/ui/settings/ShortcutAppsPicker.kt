package com.sven.cardesk.ui.settings

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.data.AppInfo
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch

/**
 * 快捷启动 APP 选择器。
 *
 * 设置页与桌面操作栏长按快捷 APP 共用同一份选择弹窗、标题、摘要与持久化逻辑。
 */
class ShortcutAppsPicker(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val appList: SettingsAppListHelper,
    private val onApplied: () -> Unit
) {

    fun show() {
        val existing = appList.apps
        val dialog = if (existing.isNotEmpty()) {
            createPicker(existing).also { it.show() }
        } else {
            ToastUtils.show(activity, activity.getString(R.string.apps_loading))
            null
        }

        // 每次打开都刷新，确保新安装的应用能出现在选择器中。
        activity.lifecycleScope.launch {
            val refreshed = appList.refresh()
            if (refreshed.isEmpty()) return@launch
            if (dialog == null) {
                createPicker(refreshed).show()
            } else if (dialog.isShowing) {
                dialog.submitApps(refreshed)
            }
        }
    }

    private fun createPicker(apps: List<AppInfo>): MultiAppPickerDialog =
        MultiAppPickerDialog(
            activity,
            apps,
            preferences.quickLaunchApps(),
            maxSelection = DesktopPreferences.QUICK_LAUNCH_APP_COUNT,
            title = activity.getString(R.string.settings_shortcut_app_title),
            summaryPrefix = activity.getString(R.string.settings_shortcut_choose_app)
        ) { selectedPackages ->
            repeat(DesktopPreferences.QUICK_LAUNCH_APP_COUNT) { index ->
                preferences.setCommonApp(index, selectedPackages.getOrNull(index))
            }
            onApplied()
        }
}
