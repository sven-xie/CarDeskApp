package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionAppearanceBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.widget.MaxHeightScrollView

/**
 * 桌面操作栏的护眼模式 / 外观快捷设置弹窗。
 *
 * 直接复用设置页的 `settings_section_appearance.xml` 与
 * [AppearanceSettingsHelper]，保证弹窗和设置页共用同一套外观配置与交互逻辑。
 */
class AppearanceQuickSettingsDialog(
    private val activity: AppCompatActivity,
    preferences: DesktopPreferences
) {

    private var binding: SettingsSectionAppearanceBinding? = null

    private val panel = AppearanceSettingsHelper(
        activity,
        preferences,
        bindingProvider = { binding },
        showBackground = false
    )

    fun show() {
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
                val section = SettingsSectionAppearanceBinding.inflate(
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
                panel.release()
                binding = null
            }
        )
    }

    fun onResume() {
        if (binding != null) {
            panel.onResume()
        }
    }

    fun onPause() {
        if (binding != null) {
            panel.onPause()
        }
    }

    /** 弹窗由自己的卡片提供背景，去掉设置页卡片的重复样式。 */
    private fun stripSettingsCardStyle(section: SettingsSectionAppearanceBinding) {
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
        const val MAX_HEIGHT_RATIO = 0.82f
        const val APP_PICKER_WIDTH_RATIO = 0.85f
    }
}
