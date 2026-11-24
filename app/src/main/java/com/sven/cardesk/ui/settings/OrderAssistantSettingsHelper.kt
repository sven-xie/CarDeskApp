package com.sven.cardesk.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionOrderAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.orderassistant.OrderAccessibilityHelper
import com.sven.cardesk.orderassistant.OrderAssistantEngine
import com.sven.cardesk.orderassistant.OrderTypes
import com.sven.cardesk.utils.ToastUtils
import com.sven.cardesk.widget.MultiAppPickerDialog
import kotlinx.coroutines.launch

/**
 * 接单助手设置分组。
 *
 * 负责各类开关、顶部提示样式、欢迎语、屏蔽应用、无障碍服务状态与帮助入口。
 * 该 Helper 同时被设置页和桌面底部操作栏的快捷设置弹窗复用：
 * - 设置页通过 `settings_section_order_assistant.xml` 绑定；
 * - 桌面弹窗直接复用同一份布局和 Binding，保证两处 UI 与逻辑完全一致。
 *
 * 为避免在弹窗反复打开时重复注册监听，[setup] 会重新绑定当前视图，
 * 但应用列表监听只注册一次；视图销毁后 [updateUi] 会自动跳过。
 */
class OrderAssistantSettingsHelper(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val bindingProvider: () -> SettingsSectionOrderAssistantBinding?,
    private val appList: SettingsAppListHelper
) {

    private var observingAppList = false
    private var pendingMicrophoneResult: ((Boolean) -> Unit)? = null

    private val requestMicrophone =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            pendingMicrophoneResult?.invoke(granted)
            pendingMicrophoneResult = null
        }

    /**
     * 绑定当前视图并注册交互监听。
     *
     * 设置页只调用一次；桌面快捷设置弹窗每次打开时调用，绑定到新 inflate 的视图。
     */
    fun setup() {
        if (!observingAppList) {
            observingAppList = true
            appList.observe { updateUi() }
        }
        val binding = bindingProvider() ?: return

        binding.orderAssistantSwitch.isChecked = preferences.orderAssistantEnabled
        binding.orderAssistantAutoManageSwitch.isChecked =
            preferences.orderAssistantAutoManage
        binding.orderAssistantVoiceSwitch.isChecked = preferences.orderAssistantVoiceInput
        binding.orderAssistantAutoConfirmPhoneSwitch.isChecked =
            preferences.orderAssistantAutoConfirmPhone
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips

        binding.newOrderWarnContainer.visibility =
            if (BuildConfig.DEBUG) View.VISIBLE else View.GONE

        binding.orderAssistantSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.orderAssistantEnabled = checked
            if (checked) {
                if (preferences.orderAssistantVoiceInput && !hasMicrophonePermission()) {
                    requestMicrophonePermission()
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
                    requestMicrophonePermission()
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

        binding.orderAssistantTopTipStyleButton.setOnClickListener {
            showTopTipStyleDialog()
        }
        binding.orderAssistantEditWelcome.setOnClickListener { editWelcome() }
        binding.orderAssistantChooseDisabled.setOnClickListener {
            showDisabledAppPicker()
        }
        // 总开关关闭时整块设置区变灰且不可操作，点击时统一提示先打开总开关。
        binding.orderAssistantOptions.setOnClickListener {
            if (!preferences.orderAssistantEnabled) {
                toast(activity.getString(R.string.order_assistant_enable_first))
            }
        }

        updateUi()
    }

    fun onResume() {
        updateUi()
    }

    private fun updateUi() {
        val binding = bindingProvider() ?: return
        val enabled = preferences.orderAssistantEnabled
        binding.orderAssistantOptions.alpha =
            if (enabled) 1f else DISABLED_OPTIONS_ALPHA
        binding.orderAssistantMasterHint.visibility =
            if (enabled) View.GONE else View.VISIBLE
        setSettingEnabled(binding.orderAssistantAutoManageSwitch, enabled)
        setSettingEnabled(binding.orderAssistantVoiceSwitch, enabled)
        setSettingEnabled(
            binding.orderAssistantAutoConfirmPhoneSwitch,
            enabled && preferences.orderAssistantVoiceInput
        )
        setSettingEnabled(binding.orderAssistantTtsSwitch, enabled)
        binding.orderAssistantTtsSwitch.isChecked =
            OrderAccessibilityHelper.orderAssistantNewOrderWarnTips
        setSettingEnabled(binding.orderAssistantTopTipStyleButton, enabled)
        binding.orderAssistantTopTipStyleButton.text =
            topTipStyleLabels()[preferences.orderAssistantTopTipStyle]
        setSettingEnabled(binding.orderAssistantEditWelcome, enabled)
        setSettingEnabled(binding.orderAssistantChooseDisabled, enabled)
        binding.orderAssistantWelcomeValue.text =
            preferences.orderAssistantWelcomeText.ifBlank {
                activity.getString(R.string.order_assistant_welcome_disabled)
            }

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

    private fun requestMicrophonePermission() {
        pendingMicrophoneResult = { granted ->
            if (granted) {
                preferences.orderAssistantVoiceInput = true
            } else {
                preferences.orderAssistantVoiceInput = false
                bindingProvider()?.orderAssistantVoiceSwitch?.isChecked = false
                toast(activity.getString(R.string.order_assistant_mic_denied))
            }
            updateUi()
        }
        requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    /**
     * 总开关关闭时：控件同时置灰并取消 clickable。
     *
     * 取消 clickable 后，点击事件会冒泡到 `orderAssistantOptions` 容器，
     * 由容器统一提示“请先打开接单助手总开关”，而不是毫无反应。
     */
    private fun setSettingEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    private companion object {
        const val SWITCH_REFRESH_DELAY_MS = 500L
        const val DISABLED_OPTIONS_ALPHA = 0.4f

        val TOP_TIP_STYLE_IDS = intArrayOf(
            R.id.topTipStyleDetailed,
            R.id.topTipStyleSimple,
            R.id.topTipStyleOff
        )
    }
}
