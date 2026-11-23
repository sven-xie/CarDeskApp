package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionOrderAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.widget.MaxHeightScrollView

/**
 * 桌面底部操作栏的接单助手快捷设置弹窗。
 *
 * 直接复用设置页的 `settings_section_order_assistant.xml` 与
 * [OrderAssistantSettingsHelper]，因此弹窗内的内容和交互逻辑与设置页完全一致；
 * 仅在外层去掉设置页卡片的多余背景、描边和内边距，避免与弹窗自身卡片叠加。
 */
class OrderAssistantQuickSettingsDialog(
    private val activity: AppCompatActivity,
    preferences: DesktopPreferences
) {

    private var binding: SettingsSectionOrderAssistantBinding? = null

    private val appList = SettingsAppListHelper(activity)
    private val panel = OrderAssistantSettingsHelper(
        activity,
        preferences,
        { binding },
        appList
    )

    fun show() {
        appList.load()
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                cancelText = activity.getString(R.string.apps_close),
                widthDp = appPickerWidthDp()
            ),
            content = { inflater, _ ->
                val scroll = MaxHeightScrollView(activity).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    maxHeight =
                        (activity.resources.displayMetrics.heightPixels * MAX_HEIGHT_RATIO).toInt()
                }
                val section = SettingsSectionOrderAssistantBinding.inflate(
                    inflater,
                    scroll,
                    false
                )
                stripSettingsCardStyle(section)
                scroll.addView(section.root)
                binding = section
                panel.setup()
                scroll
            },
            onDismiss = {
                binding = null
            }
        )
    }

    /** 从无障碍等系统设置页返回时刷新弹窗内的服务状态。 */
    fun onResume() {
        if (binding != null) {
            panel.onResume()
        }
    }

    /**
     * 设置页的接单助手是独立卡片；放进弹窗后由弹窗卡片承担背景 / 描边 / 内边距，
     * 这里只移除重复的外层样式，内部标题、开关与按钮布局保持不变。
     */
    private fun stripSettingsCardStyle(section: SettingsSectionOrderAssistantBinding) {
        section.root.apply {
            setCardBackgroundColor(Color.TRANSPARENT)
            strokeWidth = 0
            radius = 0f
            cardElevation = 0f
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = 0
            (getChildAt(0) as? View)?.setPadding(0, 0, 0, 0)
        }
    }

    private fun appPickerWidthDp(): Int {
        val metrics = activity.resources.displayMetrics
        return (metrics.widthPixels * APP_PICKER_WIDTH_RATIO / metrics.density).toInt()
    }

    private companion object {
        const val MAX_HEIGHT_RATIO = 0.7f
        const val APP_PICKER_WIDTH_RATIO = 0.85f
    }
}
