package com.sven.cardesk.ui.settings

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import com.sven.cardesk.R
import com.sven.cardesk.databinding.SettingsSectionVoiceAssistantBinding
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.voice.VoiceAssistantService

/**
 * 语音助手设置分组：开关、唤醒应答与悬浮窗权限。
 */
class VoiceAssistantSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionVoiceAssistantBinding
) : SettingsSectionHelper(activity) {

    private val requestMicrophone = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            VoiceAssistantService.start(activity)
        } else {
            preferences.voiceAssistantEnabled = false
            binding.voiceAssistantSwitch.isChecked = false
            toast(activity.getString(R.string.settings_voice_assistant_mic_missing))
        }
    }

    fun setup() {
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled
        binding.voiceAssistantTtsSwitch.isChecked = preferences.voiceAssistantTtsReply

        binding.voiceAssistantSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.voiceAssistantEnabled = checked
            if (checked) {
                if (VoiceAssistantService.hasMicPermission(activity)) {
                    VoiceAssistantService.start(activity)
                } else {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
            } else {
                VoiceAssistantService.stop(activity)
            }
        }
        binding.voiceAssistantTtsSwitch.setOnCheckedChangeListener { _, checked ->
            preferences.voiceAssistantTtsReply = checked
        }
        binding.voiceAssistantOverlayButton.setOnClickListener {
            openOverlayPermission()
        }
        updateOverlayUi()
    }

    fun onResume() {
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled
        binding.voiceAssistantTtsSwitch.isChecked = preferences.voiceAssistantTtsReply
        updateOverlayUi()
    }

    private fun updateOverlayUi() {
        val granted = Settings.canDrawOverlays(activity)
        binding.voiceAssistantOverlayStatus.setText(
            if (granted) R.string.settings_voice_assistant_overlay_granted
            else R.string.settings_voice_assistant_overlay_denied
        )
        binding.voiceAssistantOverlayButton.visibility =
            if (granted) View.GONE else View.VISIBLE
    }

    private fun openOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${activity.packageName}")
        )
        runCatching { activity.startActivity(intent) }
            .onFailure {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                }.onFailure {
                    toast(activity.getString(R.string.settings_voice_assistant_overlay_denied))
                }
            }
    }
}
