package com.sven.cardesk.ui.settings

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionVoiceAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.widget.MaxHeightScrollView

/**
 * 桌面底部操作栏的语音助手快捷设置弹窗。
 *
 * 直接复用设置页的 `settings_section_voice_assistant.xml` 与
 * [VoiceAssistantSettingsHelper]，因此弹窗内的内容和交互逻辑与设置页完全一致；
 * 仅在外层去掉设置页卡片的多余背景、描边和内边距，避免与弹窗自身卡片叠加。
 */
class VoiceAssistantQuickSettingsDialog(
    private val activity: AppCompatActivity,
    preferences: DesktopPreferences
) {

    private var binding: SettingsSectionVoiceAssistantBinding? = null

    private val panel = VoiceAssistantSettingsHelper(
        activity,
        preferences,
        { binding }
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
                val section = SettingsSectionVoiceAssistantBinding.inflate(
                    inflater,
                    scroll,
                    false
                )
                stripSettingsCardStyle(section)
                hideVoiceprintSection(section)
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

    /** 从系统设置等页面返回时刷新弹窗状态。 */
    fun onResume() {
        if (binding != null) {
            panel.onResume()
        }
    }

    /**
     * 设置页的语音助手是独立卡片；放进弹窗后由弹窗卡片承担背景 / 描边 / 内边距，
     * 这里只移除重复的外层样式，内部标题、开关、滑块与按钮布局保持不变。
     */
    private fun stripSettingsCardStyle(section: SettingsSectionVoiceAssistantBinding) {
        section.root.apply {
            setCardBackgroundColor(Color.TRANSPARENT)
            strokeWidth = 0
            radius = 0f
            cardElevation = 0f
            (layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin = 0
            (getChildAt(0) as? View)?.setPadding(0, 0, 0, 0)
        }
    }

    /** 快捷设置弹窗不提供声纹录入与声纹唤醒，设置页仍保留该分组。 */
    private fun hideVoiceprintSection(section: SettingsSectionVoiceAssistantBinding) {
        section.voiceAssistantVoiceprintSection.visibility = View.GONE
        section.voiceAssistantVoiceprintDivider.visibility = View.GONE
    }

    /** 与应用选择弹窗保持一致：屏幕宽度的 85%。 */
    private fun appPickerWidthDp(): Int {
        val metrics = activity.resources.displayMetrics
        return (metrics.widthPixels * APP_PICKER_WIDTH_RATIO / metrics.density).toInt()
    }

    private companion object {
        const val MAX_HEIGHT_RATIO = 0.7f
        const val APP_PICKER_WIDTH_RATIO = 0.85f
    }
}
