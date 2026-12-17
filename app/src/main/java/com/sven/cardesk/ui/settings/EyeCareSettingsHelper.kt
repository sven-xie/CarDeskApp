package com.sven.cardesk.ui.settings

import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.core.eyecare.EyeCareController
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionEyeCareBinding

/**
 * 护眼模式设置面板。
 *
 * 桌面操作栏的护眼快捷弹窗复用该 Helper；设置页外观分组已改为窗口分辨率设置。
 */
class EyeCareSettingsHelper(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val bindingProvider: () -> SettingsSectionEyeCareBinding?
) {

    fun setup() {
        val binding = bindingProvider() ?: return
        binding.appearanceTitle.setText(R.string.settings_eye_care)
        setupEyeCare()
    }

    fun onResume() {
        refreshEyeCareUi()
    }

    fun onPause() = Unit

    fun release() = Unit

    private fun setupEyeCare() {
        val binding = bindingProvider() ?: return
        binding.eyeCareSeekBar.max = 100
        binding.eyeCareSwitch.setOnClickListener {
            preferences.eyeCareEnabled = binding.eyeCareSwitch.isChecked
            AppLog.logI(
                "SettingsActivity 护眼模式：${if (preferences.eyeCareEnabled) "开启" else "关闭"}"
            )
            refreshEyeCareUi()
            EyeCareController.notifyChanged()
        }
        binding.eyeCareSeekBar.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    preferences.eyeCareIntensity = progress
                    updateEyeCareIntensityLabel(progress)
                    EyeCareController.notifyChanged()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            }
        )
        binding.eyeCareAutoTimeSwitch.setOnClickListener {
            if (!preferences.eyeCareEnabled) {
                // 未开启护眼模式时不允许单独开启定时切换。
                binding.eyeCareAutoTimeSwitch.isChecked = false
                return@setOnClickListener
            }
            preferences.eyeCareAutoTimeEnabled = binding.eyeCareAutoTimeSwitch.isChecked
            AppLog.logI(
                "SettingsActivity 护眼定时切换：${if (preferences.eyeCareAutoTimeEnabled) "开启" else "关闭"}"
            )
            refreshEyeCareUi()
            EyeCareController.notifyChanged()
        }
        binding.eyeCareStartTimeGroup.setOnClickListener {
            if (!canEditEyeCareTime()) return@setOnClickListener
            showEyeCareTimePicker(sunrise = true)
        }
        binding.eyeCareEndTimeGroup.setOnClickListener {
            if (!canEditEyeCareTime()) return@setOnClickListener
            showEyeCareTimePicker(sunrise = false)
        }
        refreshEyeCareUi()
    }

    private fun canEditEyeCareTime(): Boolean =
        preferences.eyeCareEnabled && preferences.eyeCareAutoTimeEnabled

    private fun refreshEyeCareUi() {
        val binding = bindingProvider() ?: return
        val enabled = preferences.eyeCareEnabled
        val autoTime = preferences.eyeCareAutoTimeEnabled
        val intensity = preferences.eyeCareIntensity

        binding.eyeCareSwitch.isChecked = enabled
        binding.eyeCareSwitch.jumpDrawablesToCurrentState()

        binding.eyeCareOptions.alpha = if (enabled) 1f else 0.4f
        binding.eyeCareSeekBar.isEnabled = enabled
        binding.eyeCareSeekBar.progress = intensity
        updateEyeCareIntensityLabel(intensity)

        binding.eyeCareAutoTimeSwitch.isEnabled = enabled
        binding.eyeCareAutoTimeSwitch.isChecked = enabled && autoTime

        val timeEditable = enabled && autoTime
        binding.eyeCareTimeRow.alpha = if (timeEditable) 1f else 0.4f
        binding.eyeCareStartTimeGroup.isEnabled = timeEditable
        binding.eyeCareEndTimeGroup.isEnabled = timeEditable
        binding.eyeCareStartTime.text = preferences.eyeCareSunriseTime
        binding.eyeCareEndTime.text = preferences.eyeCareSunsetTime

        binding.eyeCareSummary.text = when {
            !enabled -> activity.getString(R.string.settings_eye_care_summary)
            autoTime -> activity.getString(R.string.settings_eye_care_summary_auto)
            else -> activity.getString(R.string.settings_eye_care_summary_active, intensity)
        }
    }

    private fun updateEyeCareIntensityLabel(progress: Int) {
        val binding = bindingProvider() ?: return
        binding.eyeCareIntensityValue.text =
            activity.getString(R.string.settings_eye_care_intensity_value, progress)
    }

    private fun showEyeCareTimePicker(sunrise: Boolean) {
        val titleRes = if (sunrise) {
            R.string.settings_eye_care_sunrise
        } else {
            R.string.settings_eye_care_sunset
        }
        val current = if (sunrise) {
            preferences.eyeCareSunriseTime
        } else {
            preferences.eyeCareSunsetTime
        }
        val invalidRes = if (sunrise) {
            R.string.settings_eye_care_sunrise_invalid
        } else {
            R.string.settings_eye_care_sunset_invalid
        }
        EyeCareTimePickerDialog(
            context = activity,
            title = activity.getString(titleRes),
            initialTime = current,
            validate = { hour, minute ->
                val time = EyeCareController.formatTime(hour, minute)
                if (sunrise) {
                    EyeCareController.isSunriseTimeValid(time)
                } else {
                    EyeCareController.isSunsetTimeValid(time)
                }
            },
            invalidMessage = activity.getString(invalidRes),
            onConfirm = { time ->
                AppLog.logI("SettingsActivity 护眼${activity.getString(titleRes)} -> $time")
                if (sunrise) {
                    preferences.eyeCareSunriseTime = time
                } else {
                    preferences.eyeCareSunsetTime = time
                }
                refreshEyeCareUi()
                EyeCareController.notifyChanged()
            }
        ).show()
    }
}
