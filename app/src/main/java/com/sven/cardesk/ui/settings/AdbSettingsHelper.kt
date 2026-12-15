package com.sven.cardesk.ui.settings

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.adb.AdbActivationManager
import com.sven.cardesk.adb.AdbPairService
import com.sven.cardesk.adb.AdbSystemSettings
import com.sven.cardesk.databinding.SettingsSectionAdbBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.ui.SettingsActivity

/**
 * 设置页 ADB 设置分组。
 *
 * 负责展示 ADB 5555 / SuperServer 状态、三步引导、启动与取消激活流程、
 * 手动配对兜底入口以及通知权限提示。
 */
class AdbSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionAdbBinding
) : SettingsSectionHelper(activity) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateListener: () -> Unit = { updateUi() }
    private val periodicRefresh = object : Runnable {
        override fun run() {
            if (activity.isFinishing || activity.isDestroyed) return
            AdbActivationManager.refreshStatus(activity)
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }
    private var resumed = false

    fun setup() {
        binding.adbActivateButton.setOnClickListener { onPrimaryButtonClick() }
        binding.adbOpenSettingsButton.setOnClickListener { openWirelessSettings() }
        binding.adbStartServerButton.setOnClickListener {
            AdbActivationManager.startSuperServerAsync(activity)
        }
        binding.adbNotificationButton.setOnClickListener {
            AdbSystemSettings.openNotificationSettings(activity)
        }
        binding.adbManualPairButton.setOnClickListener { showManualPairDialog() }
        updateUi()
    }

    fun onResume() {
        if (!resumed) {
            resumed = true
            AdbActivationManager.addListener(stateListener)
        }
        mainHandler.removeCallbacks(periodicRefresh)
        mainHandler.post(periodicRefresh)
    }

    fun onPause() {
        if (resumed) {
            resumed = false
            AdbActivationManager.removeListener(stateListener)
        }
        mainHandler.removeCallbacks(periodicRefresh)
    }

    // ---------------------------------------------------------------- 交互

    private fun onPrimaryButtonClick() {
        if (!AdbSystemSettings.isSupported()) {
            toast(activity.getString(R.string.settings_adb_unsupported))
            return
        }
        if (AdbActivationManager.isFlowBusy()) {
            AdbPairService.cancel(activity)
            binding.root.postDelayed({ AdbActivationManager.refreshStatus(activity) }, 300L)
            return
        }
        if (AdbActivationManager.isStartingServer()) return
        if (AdbActivationManager.stage == AdbActivationManager.Stage.PAIRED) {
            AdbPairService.startActivate5555(activity)
            return
        }
        startActivationFlow()
    }

    private fun startActivationFlow() {
        if (!AdbSystemSettings.isDeveloperOptionsEnabled(activity)) {
            showGuideDialog(
                titleRes = R.string.settings_adb_need_dev_options_title,
                messageRes = R.string.settings_adb_need_dev_options_message,
                onOpen = { AdbSystemSettings.openDeviceInfoSettings(activity) }
            )
            return
        }
        if (!AdbSystemSettings.isUsbDebuggingEnabled(activity)) {
            showGuideDialog(
                titleRes = R.string.settings_adb_need_usb_debug_title,
                messageRes = R.string.settings_adb_need_usb_debug_message,
                onOpen = { AdbSystemSettings.openDeveloperSettings(activity) }
            )
            return
        }
        if (!AdbSystemSettings.areNotificationsEnabled(activity, AdbPairService.CHANNEL_ID)) {
            toast(activity.getString(R.string.settings_adb_need_notification))
            AdbSystemSettings.openNotificationSettings(activity)
            return
        }
        // 先弹出常驻通知，再打开无线调试页面；通知会持续引导用户开启无线调试并输入配对码。
        AdbPairService.start(activity)
        val opened = AdbSystemSettings.openWirelessDebugging(activity)
        if (!opened) {
            toast(activity.getString(R.string.settings_adb_not_open_settings))
        }
    }

    private fun showGuideDialog(titleRes: Int, messageRes: Int, onOpen: () -> Boolean) {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(titleRes),
                message = activity.getString(messageRes),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.settings_adb_guide_confirm),
                widthDp = 480
            ),
            onConfirm = {
                if (!onOpen()) {
                    toast(activity.getString(R.string.settings_adb_not_open_settings))
                }
            }
        )
    }

    private fun openWirelessSettings() {
        if (!AdbSystemSettings.isSupported()) {
            toast(activity.getString(R.string.settings_adb_unsupported))
            return
        }
        val developerEnabled = AdbSystemSettings.isDeveloperOptionsEnabled(activity)
        if (!AdbSystemSettings.openWirelessDebugging(activity)) {
            toast(activity.getString(R.string.settings_adb_not_open_settings))
        } else if (!developerEnabled) {
            toast(activity.getString(R.string.settings_adb_dev_options_off))
        }
    }

    private fun showManualPairDialog() {
        if (!AdbSystemSettings.isSupported()) {
            toast(activity.getString(R.string.settings_adb_unsupported))
            return
        }
        var portEdit: EditText? = null
        var codeEdit: EditText? = null
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_adb_manual_dialog_title),
                message = activity.getString(R.string.settings_adb_manual_dialog_message),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.adb_notification_pair_action),
                widthDp = 500
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_adb_manual_pair, parent, false)
                portEdit = view.findViewById(R.id.adbManualPortEdit)
                codeEdit = view.findViewById(R.id.adbManualCodeEdit)
                view
            },
            onConfirm = {
                val port = portEdit?.text?.toString()?.trim()?.toIntOrNull() ?: -1
                val code = codeEdit?.text?.toString()?.trim().orEmpty()
                if (port !in 1..65535 || !code.matches(Regex("\\d{6}"))) {
                    toast(activity.getString(R.string.settings_adb_manual_invalid))
                    return@showCustom
                }
                AdbPairService.submitManualPairing(activity, port, code)
                toast(activity.getString(R.string.settings_adb_manual_submitted))
            }
        )
    }

    // ---------------------------------------------------------------- 状态渲染

    private fun updateUi() {
        val supported = AdbSystemSettings.isSupported()
        val notificationsEnabled =
            AdbSystemSettings.areNotificationsEnabled(activity, AdbPairService.CHANNEL_ID)
        val busyFlow = AdbActivationManager.isFlowBusy()
        val startingServer = AdbActivationManager.isStartingServer()
        val active = AdbActivationManager.adb5555Active
        val server = AdbActivationManager.superServerConnected
        val stage = AdbActivationManager.stage
        val message = AdbActivationManager.message

        binding.adbUnsupportedHint.visibility = if (supported) View.GONE else View.VISIBLE
        binding.adbNotificationWarning.visibility =
            if (!notificationsEnabled && supported) View.VISIBLE else View.GONE

        if (!supported) {
            renderBadge(
                activity.getString(R.string.settings_adb_badge_idle),
                R.color.accent_gray
            )
            binding.adbStatusTitle.setText(R.string.settings_adb_unsupported)
            binding.adbStatusDetail.setText(R.string.settings_adb_status_idle_detail)
            showPrimaryButton(
                text = activity.getString(R.string.settings_adb_btn_start),
                enabled = false,
                danger = false
            )
            binding.adbStartServerButton.visibility = View.GONE
            binding.adbOpenSettingsButton.isEnabled = false
            binding.adbOpenSettingsButton.alpha = DISABLED_ALPHA
            binding.adbManualPairButton.visibility = View.GONE
            return
        }

        binding.adbOpenSettingsButton.isEnabled = true
        binding.adbOpenSettingsButton.alpha = 1f

        when {
            startingServer -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_running),
                    R.color.accent_blue
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_starting_server)
                binding.adbStatusDetail.setText(R.string.settings_adb_status_starting_server_detail)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_starting_server),
                    enabled = false,
                    danger = false
                )
                binding.adbStartServerButton.visibility = View.GONE
                binding.adbManualPairButton.visibility = View.GONE
            }

            busyFlow -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_running),
                    R.color.accent_blue
                )
                renderFlowStage(stage, message)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_cancel),
                    enabled = true,
                    danger = true
                )
                binding.adbStartServerButton.visibility = View.GONE
                binding.adbManualPairButton.visibility = View.VISIBLE
            }

            stage == AdbActivationManager.Stage.PAIRED -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_paired),
                    R.color.accent_cyan
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_paired)
                binding.adbStatusDetail.setText(R.string.settings_adb_status_paired_detail)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_activate_5555),
                    enabled = true,
                    danger = false
                )
                binding.adbStartServerButton.visibility = View.GONE
                binding.adbManualPairButton.visibility = View.GONE
            }

            stage == AdbActivationManager.Stage.FAILED && !(active && server) -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_failed),
                    R.color.accent_red
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_failed)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_failed_detail)
                }
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_restart),
                    enabled = true,
                    danger = false
                )
                binding.adbStartServerButton.visibility =
                    if (active && !server) View.VISIBLE else View.GONE
                binding.adbStartServerButton.isEnabled = active && !server
                binding.adbManualPairButton.visibility =
                    if (active) View.GONE else View.VISIBLE
            }

            active && server -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_active),
                    R.color.order_status_green
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_active)
                binding.adbStatusDetail.setText(R.string.settings_adb_status_active_detail)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_restart),
                    enabled = true,
                    danger = false
                )
                binding.adbStartServerButton.visibility = View.GONE
                binding.adbManualPairButton.visibility = View.GONE
            }

            active && !server -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_active),
                    R.color.accent_blue
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_port_only)
                binding.adbStatusDetail.setText(R.string.settings_adb_status_port_only_detail)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_restart),
                    enabled = true,
                    danger = false
                )
                binding.adbStartServerButton.visibility = View.VISIBLE
                binding.adbStartServerButton.isEnabled = true
                binding.adbManualPairButton.visibility = View.GONE
            }

            else -> {
                renderBadge(
                    activity.getString(R.string.settings_adb_badge_idle),
                    R.color.accent_gray
                )
                binding.adbStatusTitle.setText(R.string.settings_adb_status_idle)
                binding.adbStatusDetail.setText(R.string.settings_adb_status_idle_detail)
                showPrimaryButton(
                    text = activity.getString(R.string.settings_adb_btn_start),
                    enabled = true,
                    danger = false
                )
                binding.adbStartServerButton.visibility = View.GONE
                binding.adbManualPairButton.visibility = View.VISIBLE
            }
        }
    }

    private fun renderFlowStage(stage: AdbActivationManager.Stage, message: String) {
        when (stage) {
            AdbActivationManager.Stage.WAITING_CODE -> {
                binding.adbStatusTitle.setText(R.string.settings_adb_status_waiting_code)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_waiting_code_detail)
                }
            }

            AdbActivationManager.Stage.PAIRING -> {
                binding.adbStatusTitle.setText(R.string.settings_adb_status_pairing)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_pairing_detail)
                }
            }

            AdbActivationManager.Stage.ACTIVATING_PORT -> {
                binding.adbStatusTitle.setText(R.string.settings_adb_status_activating)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_activating_detail)
                }
            }

            AdbActivationManager.Stage.STARTING_SERVER -> {
                binding.adbStatusTitle.setText(R.string.settings_adb_status_starting_server)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_starting_server_detail)
                }
            }

            else -> {
                binding.adbStatusTitle.setText(R.string.settings_adb_status_waiting_settings)
                binding.adbStatusDetail.text = message.ifBlank {
                    activity.getString(R.string.settings_adb_status_waiting_settings_detail)
                }
            }
        }
    }

    private fun renderBadge(text: String, colorRes: Int) {
        val color = ContextCompat.getColor(activity, colorRes)
        binding.adbStatusBadge.text = text
        binding.adbStatusBadge.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun showPrimaryButton(text: String, enabled: Boolean, danger: Boolean) {
        binding.adbActivateButton.apply {
            this.text = text
            isEnabled = enabled
            alpha = if (enabled) 1f else DISABLED_ALPHA
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(
                    activity,
                    if (danger) R.color.accent_red else R.color.common_main_btn_bg
                )
            )
        }
    }

    private companion object {
        const val REFRESH_INTERVAL_MS = 5_000L
        const val DISABLED_ALPHA = 0.5f
    }
}
