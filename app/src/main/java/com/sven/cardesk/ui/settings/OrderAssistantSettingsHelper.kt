package com.sven.cardesk.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.databinding.SettingsSectionOrderAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderTypes
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch

/**
 * 订单助手设置分组。
 *
 * 负责各类开关、顶部提示样式、欢迎语、屏蔽应用、无障碍服务状态与帮助入口。
 */
class OrderAssistantSettingsHelper(
    activity: SettingsActivity,
    bindingProvider: () -> SettingsSectionOrderAssistantBinding,
    private val appList: SettingsAppListHelper
) : SettingsSectionHelper(activity) {

    private val binding: SettingsSectionOrderAssistantBinding by lazy(bindingProvider)

    private val requestMicrophone =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                preferences.orderAssistantVoiceInput = binding.orderAssistantVoiceSwitch.isChecked
            } else {
                preferences.orderAssistantVoiceInput = false
                binding.orderAssistantVoiceSwitch.isChecked = false
                toast(activity.getString(R.string.order_assistant_mic_denied))
            }
            updateUi()
        }

    fun setup() {
        binding.orderAssistantSwitch.isChecked = preferences.orderAssistantEnabled
        binding.orderAssistantAutoManageSwitch.isChecked =
            preferences.orderAssistantAutoManage
        binding.orderAssistantVoiceSwitch.isChecked = preferences.orderAssistantVoiceInput
        binding.orderAssistantAutoConfirmPhoneSwitch.isChecked =
            preferences.orderAssistantAutoConfirmPhone
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips
        binding.orderAssistantMediaKeySwitch.isChecked =
            preferences.orderAssistantMediaKeyCompat

        if (BuildConfig.DEBUG) {
            binding.newOrderWarnContainer.visibility = View.VISIBLE
        } else {
            binding.newOrderWarnContainer.visibility = View.GONE
        }


        binding.orderAssistantSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantEnabled = checked
            if (checked) {
                if (preferences.orderAssistantVoiceInput && !hasMicrophonePermission()) {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
                OrderAccessibilityHelper.ensureEnabled(activity)
                toast(activity.getString(R.string.order_assistant_enabled_toast))
            } else {
                OrderAssistantEngine.onAssistantDisabled()
                toast(activity.getString(R.string.order_assistant_disabled_toast))
            }
            OrderAssistantEngine.refreshConfig()
            updateUi()
            binding.root.postDelayed({ updateUi() }, SWITCH_REFRESH_DELAY_MS)
        }

        binding.orderAssistantAutoManageSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantAutoManage = checked
        }

        binding.orderAssistantVoiceSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (!hasMicrophonePermission()) {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    preferences.orderAssistantVoiceInput = true
                    updateUi()
                }
            } else {
                preferences.orderAssistantVoiceInput = false
                updateUi()
            }
        }

        binding.orderAssistantAutoConfirmPhoneSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantAutoConfirmPhone = checked
        }

        binding.orderAssistantTtsSwitch.setOnCheckedChangeListener { _, checked ->
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips = checked
        }

        binding.orderAssistantMediaKeySwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantMediaKeyCompat = checked
        }

        binding.orderAssistantTopTipStyleButton.setOnClickListener {
            showTopTipStyleDialog()
        }
        binding.orderAssistantEditWelcome.setOnClickListener { editWelcome() }
        binding.orderAssistantChooseDisabled.setOnClickListener {
            showDisabledAppPicker()
        }
        binding.orderAssistantAccessibilityButton.setOnClickListener {
            OrderAccessibilityHelper.ensureEnabled(activity)
            if (!OrderAccessibilityHelper.isEnabled(activity)) {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            binding.root.postDelayed({ updateUi() }, ACCESSIBILITY_REFRESH_DELAY_MS)
        }
        binding.orderAssistantHelp.setOnClickListener { showHelp() }

        updateUi()
        appList.observe { updateUi() }
    }

    fun onResume() {
        updateUi()
    }

    private fun updateUi() {
        val enabled = preferences.orderAssistantEnabled
        val accessibilityEnabled = OrderAccessibilityHelper.isEnabled(activity)
        binding.orderAssistantAutoManageSwitch.isEnabled = enabled
        binding.orderAssistantVoiceSwitch.isEnabled = enabled
        binding.orderAssistantAutoConfirmPhoneSwitch.isEnabled =
            enabled && preferences.orderAssistantVoiceInput
        binding.orderAssistantTtsSwitch.isEnabled = enabled
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips
        binding.orderAssistantMediaKeySwitch.isEnabled = enabled
        binding.orderAssistantTopTipStyleButton.isEnabled = enabled
        binding.orderAssistantTopTipStyleButton.text =
            topTipStyleLabels()[preferences.orderAssistantTopTipStyle]
        binding.orderAssistantEditWelcome.isEnabled = enabled
        binding.orderAssistantChooseDisabled.isEnabled = enabled
        binding.orderAssistantWelcomeValue.text =
            preferences.orderAssistantWelcomeText.ifBlank {
                activity.getString(R.string.order_assistant_welcome_disabled)
            }
        binding.orderAssistantAccessibilityStatus.text = activity.getString(
            if (accessibilityEnabled) {
                R.string.order_assistant_accessibility_enabled
            } else {
                R.string.order_assistant_accessibility_disabled
            }
        )
        binding.orderAssistantAccessibilityButton.isEnabled = !accessibilityEnabled

        val disabled = preferences.orderAssistantDisabledPackages().toList()
        binding.orderAssistantDisabledValue.text = if (disabled.isEmpty()) {
            activity.getString(R.string.order_assistant_disabled_apps_none)
        } else {
            activity.getString(R.string.order_assistant_disabled_apps_count, disabled.size) +
                    "：" + disabled.joinToString("、") { appList.labelOf(it) }
        }
    }

    private fun topTipStyleLabels(): Array<String> = arrayOf(
        activity.getString(R.string.order_assistant_top_tip_style_detailed),
        activity.getString(R.string.order_assistant_top_tip_style_simple),
        activity.getString(R.string.order_assistant_top_tip_style_off)
    )

    private fun showTopTipStyleDialog() {
        var styleGroup: RadioGroup? = null
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.order_assistant_top_tip_style),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(android.R.string.ok),
                widthDp = 420
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(
                    R.layout.dialog_order_assistant_top_tip_style,
                    parent,
                    false
                )
                val group = view.findViewById<RadioGroup>(R.id.topTipStyleGroup)
                group.check(TOP_TIP_STYLE_IDS[preferences.orderAssistantTopTipStyle])
                styleGroup = group
                view
            },
            onConfirm = {
                styleGroup?.let { group ->
                    val index = TOP_TIP_STYLE_IDS.indexOf(group.checkedRadioButtonId)
                    if (index >= 0) {
                        preferences.orderAssistantTopTipStyle = index
                        OrderAssistantEngine.refreshTopTipStyle()
                        updateUi()
                    }
                }
            }
        )
    }

    private fun editWelcome() {
        var inputView: EditText? = null
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.order_assistant_welcome_dialog_title),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(android.R.string.ok),
                widthDp = 480
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_settings_input, parent, false)
                val input = view.findViewById<EditText>(R.id.settingsInputEdit)
                input.setText(preferences.orderAssistantWelcomeText)
                input.setSelection(input.text.length)
                input.inputType =
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                input.minLines = 2
                input.maxLines = 4
                inputView = input
                view
            },
            onConfirm = {
                preferences.orderAssistantWelcomeText =
                    inputView?.text?.toString()?.trim().orEmpty()
                updateUi()
            }
        )
    }

    private fun showDisabledAppPicker() {
        val driverApps = appList.apps.filter { OrderTypes.isDriverApp(it.packageName) }
        if (driverApps.isEmpty()) {
            toast(activity.getString(R.string.apps_loading))
            activity.lifecycleScope.launch {
                val refreshed = appList.refresh()
                if (refreshed.isNotEmpty()) {
                    showDisabledAppPicker()
                }
            }
            return
        }
        MultiAppPickerDialog(
            activity,
            driverApps,
            preferences.orderAssistantDisabledPackages().toList(),
            Int.MAX_VALUE
        ) { selected ->
            preferences.setOrderAssistantDisabledPackages(selected.toSet())
            OrderAssistantEngine.refreshStatusBars()
            updateUi()
        }.show()
    }

    private fun showHelp() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.order_assistant_teach_title),
                message = activity.getString(R.string.order_assistant_teach_message),
                confirmText = activity.getString(R.string.about_ok)
            )
        )
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private companion object {
        const val SWITCH_REFRESH_DELAY_MS = 500L
        const val ACCESSIBILITY_REFRESH_DELAY_MS = 400L

        val TOP_TIP_STYLE_IDS = intArrayOf(
            R.id.topTipStyleDetailed,
            R.id.topTipStyleSimple,
            R.id.topTipStyleOff
        )
    }
}
