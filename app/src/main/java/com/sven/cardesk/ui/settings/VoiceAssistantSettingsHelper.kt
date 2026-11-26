package com.sven.cardesk.ui.settings

import android.Manifest
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionVoiceAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.utils.ToastUtils
import com.k2fsa.sherpa.kws.SherpaKwsEngine
import com.sven.cardesk.voice.VoiceAssistantConfig
import com.sven.cardesk.voice.VoiceAssistantService

/**
 * 语音助手设置分组：开关、自定义唤醒词与唤醒灵敏度。
 *
 * 该 Helper 同时被设置页和桌面底部操作栏的快捷设置弹窗复用：
 * - 设置页通过 `settings_section_voice_assistant.xml` 绑定；
 * - 桌面弹窗直接复用同一份布局和 Binding，保证两处 UI 与逻辑完全一致。
 * 视图销毁后各更新方法会自动跳过，弹窗关闭后不会持有失效的 Binding。
 */
class VoiceAssistantSettingsHelper(
    private val activity: AppCompatActivity,
    private val preferences: DesktopPreferences,
    private val bindingProvider: () -> SettingsSectionVoiceAssistantBinding?
) {

    private val requestMicrophone = activity.registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            VoiceAssistantService.start(activity)
        } else {
            preferences.voiceAssistantEnabled = false
            bindingProvider()?.voiceAssistantSwitch?.isChecked = false
            toast(activity.getString(R.string.settings_voice_assistant_mic_missing))
            updateOptionsEnabled()
        }
    }

    /**
     * 绑定当前视图并注册交互监听。
     *
     * 设置页只调用一次；桌面快捷设置弹窗每次打开时调用，绑定到新 inflate 的视图。
     */
    fun setup() {
        val binding = bindingProvider() ?: return
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled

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
            updateOptionsEnabled()
        }
        binding.voiceAssistantWakeWordEdit.setOnClickListener { editWakeWord() }
        // 总开关关闭时整块设置区变灰且不可操作，点击时统一提示先打开总开关。
        binding.voiceAssistantOptions.setOnClickListener {
            if (!preferences.voiceAssistantEnabled) {
                toast(activity.getString(R.string.settings_voice_assistant_enable_first))
            }
        }
        setupSensitivity(binding)
        updateWakeWordUi()
        updateOptionsEnabled()
    }

    fun onResume() {
        val binding = bindingProvider() ?: return
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled
        updateWakeWordUi()
        binding.voiceAssistantSensitivitySeek.progress =
            preferences.voiceAssistantWakeSensitivity
        updateSensitivityLabel(preferences.voiceAssistantWakeSensitivity)
        updateOptionsEnabled()
    }

    /**
     * 总开关关闭时：整块设置区变灰，交互控件同时禁用并取消 clickable。
     *
     * 取消 clickable 后点击事件会冒泡到 `voiceAssistantOptions` 容器，
     * 由容器统一提示“请先打开语音助手总开关”。
     */
    private fun updateOptionsEnabled() {
        val binding = bindingProvider() ?: return
        val enabled = preferences.voiceAssistantEnabled
        binding.voiceAssistantOptions.alpha =
            if (enabled) 1f else DISABLED_OPTIONS_ALPHA
        binding.voiceAssistantMasterHint.visibility =
            if (enabled) View.GONE else View.VISIBLE
        setSettingEnabled(binding.voiceAssistantWakeWordEdit, enabled)
        setSettingEnabled(binding.voiceAssistantSensitivitySeek, enabled)
    }

    private fun setSettingEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
    }

    // ---------------------------------------------------------------- 唤醒词

    private fun editWakeWord() {
        var inputView: EditText? = null
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_voice_assistant_wake_word_dialog_title),
                message = activity.getString(R.string.settings_voice_assistant_wake_word_input_hint),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(android.R.string.ok),
                widthDp = 480
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_settings_input, parent, false)
                val input = view.findViewById<EditText>(R.id.settingsInputEdit)
                input.setText(preferences.voiceAssistantWakeWord)
                // 默认全选原唤醒词，用户直接输入即可替换，避免在旧词后面追加导致校验失败。
                input.selectAll()
                input.requestFocus()
                input.postDelayed({
                    activity.getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }, WAKE_WORD_KEYBOARD_DELAY_MS)
                input.hint = activity.getString(R.string.settings_voice_assistant_wake_word_input_hint)
                input.setSingleLine()
                inputView = input
                view
            },
            onConfirm = {
                val wakeWord = SherpaKwsEngine.sanitizeWakeWord(inputView?.text?.toString().orEmpty())
                if (wakeWord.length < MIN_WAKE_WORD_LENGTH ||
                    wakeWord.length > MAX_WAKE_WORD_LENGTH
                ) {
                    toast(activity.getString(R.string.settings_voice_assistant_wake_word_invalid))
                    return@showCustom
                }
                if (!SherpaKwsEngine.isWakeWordSupported(activity, wakeWord)) {
                    toast(
                        activity.getString(
                            R.string.settings_voice_assistant_wake_word_unsupported
                        )
                    )
                    return@showCustom
                }
                preferences.voiceAssistantWakeWord = wakeWord
                updateWakeWordUi()
                reloadAssistant()
                toast(activity.getString(R.string.settings_voice_assistant_wake_word_saved))
            }
        )
    }

    private fun updateWakeWordUi() {
        bindingProvider()?.voiceAssistantWakeWordValue?.text = preferences.voiceAssistantWakeWord
    }

    // ---------------------------------------------------------------- 灵敏度

    private fun setupSensitivity(binding: SettingsSectionVoiceAssistantBinding) {
        binding.voiceAssistantSensitivitySeek.apply {
            min = VoiceAssistantConfig.MIN_WAKE_SENSITIVITY
            max = VoiceAssistantConfig.MAX_WAKE_SENSITIVITY
            progress = preferences.voiceAssistantWakeSensitivity
            updateSensitivityLabel(progress)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    updateSensitivityLabel(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    val level = seekBar.progress.coerceIn(
                        VoiceAssistantConfig.MIN_WAKE_SENSITIVITY,
                        VoiceAssistantConfig.MAX_WAKE_SENSITIVITY
                    )
                    if (level == preferences.voiceAssistantWakeSensitivity) return
                    preferences.voiceAssistantWakeSensitivity = level
                    reloadAssistant()
                }
            })
        }
    }

    private fun updateSensitivityLabel(level: Int) {
        bindingProvider()?.voiceAssistantSensitivityValue?.text =
            activity.getString(R.string.settings_voice_assistant_sensitivity_value, level)
    }

    // ---------------------------------------------------------------- 公共

    private fun reloadAssistant() {
        if (preferences.voiceAssistantEnabled &&
            VoiceAssistantService.hasMicPermission(activity)
        ) {
            VoiceAssistantService.reload(activity)
        }
    }

    private fun toast(message: String) {
        ToastUtils.show(activity, message)
    }

    private companion object {
        const val MIN_WAKE_WORD_LENGTH = 2
        const val MAX_WAKE_WORD_LENGTH = 12
        const val WAKE_WORD_KEYBOARD_DELAY_MS = 250L
        const val DISABLED_OPTIONS_ALPHA = 0.4f
    }
}
