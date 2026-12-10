package com.sven.cardesk.ui.settings

import android.Manifest
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.SettingsSectionVoiceAssistantBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.member.MemberAccess
import com.sven.cardesk.member.MemberPurchaseActivity
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.member.MemberStore
import com.sven.cardesk.media.MediaKeyRouter
import com.sven.cardesk.utils.ToastUtils
import com.k2fsa.sherpa.kws.SherpaKwsEngine
import com.sven.cardesk.voice.VoiceAssistantConfig
import com.sven.cardesk.voice.VoiceAssistantService
import com.sven.cardesk.voice.tts.SystemTtsSupport
import com.sven.cardesk.voice.tts.TtsPackageConfig
import com.sven.cardesk.voice.tts.TtsPackageDownloadService
import com.sven.cardesk.voice.tts.TtsPackageManifest
import com.sven.cardesk.voice.tts.TtsPackagePrompter
import com.sven.cardesk.voice.tts.TtsPackageRepository
import com.sven.cardesk.voice.tts.TtsPackageState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 语音助手设置分组：总开关、离线语音包、唤醒灵敏度与自定义唤醒词。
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
            if (!MemberAccess.canUseVoiceAssistant(activity)) {
                preferences.voiceAssistantEnabled = false
                bindingProvider()?.voiceAssistantSwitch?.isChecked = false
                updateOptionsEnabled()
                showMemberRequired()
                MediaKeyRouter.syncConfig(activity)
                return@registerForActivityResult
            }
            VoiceAssistantService.start(activity)
            TtsPackagePrompter.promptIfNeeded(activity)
            MediaKeyRouter.syncConfig(activity)
        } else {
            preferences.voiceAssistantEnabled = false
            bindingProvider()?.voiceAssistantSwitch?.isChecked = false
            toast(activity.getString(R.string.settings_voice_assistant_mic_missing))
            updateOptionsEnabled()
            MediaKeyRouter.syncConfig(activity)
        }
    }

    private var ttsPackageJob: Job? = null
    private var ttsManifest: TtsPackageManifest? = null

    /**
     * 绑定当前视图并注册交互监听。
     *
     * 设置页只调用一次；桌面快捷设置弹窗每次打开时调用，绑定到新 inflate 的视图。
     */
    fun setup() {
        val binding = bindingProvider() ?: return
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled

        binding.voiceAssistantSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !MemberAccess.canUseVoiceAssistant(activity)) {
                preferences.voiceAssistantEnabled = false
                binding.voiceAssistantSwitch.isChecked = false
                updateOptionsEnabled()
                showMemberRequired()
                return@setOnCheckedChangeListener
            }
            preferences.voiceAssistantEnabled = checked
            if (checked) {
                if (VoiceAssistantService.hasMicPermission(activity)) {
                    VoiceAssistantService.start(activity)
                    // 首次开启时引导下载语音包：唤醒与识别可用，但语音播报需要离线模型。
                    TtsPackagePrompter.promptIfNeeded(activity)
                } else {
                    requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
            } else {
                VoiceAssistantService.stop(activity)
            }
            updateOptionsEnabled()
            MediaKeyRouter.syncConfig(activity)
        }
        binding.voiceAssistantWakeWordEdit.setOnClickListener { editWakeWord() }
        // 总开关关闭时整块设置区变灰且不可操作，点击时统一提示先打开总开关。
        binding.voiceAssistantOptions.setOnClickListener {
            if (!preferences.voiceAssistantEnabled) {
                toast(activity.getString(R.string.settings_voice_assistant_enable_first))
            }
        }
        setupSensitivity(binding)
        setupTtsPackage(binding)
        updateWakeWordUi()
        updateOptionsEnabled()
    }

    fun onResume() {
        val binding = bindingProvider() ?: return
        // 会员到期 / 后台切换为需要购买会员时，自动关闭语音助手。
        if (preferences.voiceAssistantEnabled && !MemberAccess.canUseVoiceAssistant(activity)) {
            preferences.voiceAssistantEnabled = false
            VoiceAssistantService.stop(activity)
            MediaKeyRouter.syncConfig(activity)
        }
        binding.voiceAssistantSwitch.isChecked = preferences.voiceAssistantEnabled
        updateWakeWordUi()
        binding.voiceAssistantSensitivitySeek.progress =
            preferences.voiceAssistantWakeSensitivity
        updateSensitivityLabel(preferences.voiceAssistantWakeSensitivity)
        // 设备自带系统 TTS 时直接使用系统 TTS，不展示也不需要下载离线语音包。
        if (!applySystemTtsAvailability()) {
            TtsPackageRepository.refresh(activity)
            renderTtsPackage()
            refreshTtsManifest()
        }
        updateOptionsEnabled()
        // 后台可能刚把 showPayStatus 改为 1，刷新配置后再次校验会员权益。
        activity.lifecycleScope.launch {
            MemberRepository.refreshShowPayStatus(activity)
            if (preferences.voiceAssistantEnabled && !MemberAccess.canUseVoiceAssistant(activity)) {
                preferences.voiceAssistantEnabled = false
                VoiceAssistantService.stop(activity)
                bindingProvider()?.voiceAssistantSwitch?.isChecked = false
                updateOptionsEnabled()
                MediaKeyRouter.syncConfig(activity)
            }
        }
    }

    /** 快捷设置弹窗关闭时释放状态订阅。 */
    fun release() {
        ttsPackageJob?.cancel()
        ttsPackageJob = null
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
        setSettingEnabled(binding.voiceTtsPackageAction, enabled)
    }

    private fun setSettingEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
    }

    /** 需要购买会员才能使用语音助手时给出明确引导。 */
    private fun showMemberRequired() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_voice_assistant_member_required_title),
                message = activity.getString(R.string.settings_voice_assistant_member_required_message),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.settings_member_buy)
            ),
            onConfirm = {
                MemberPurchaseActivity.start(
                    activity,
                    MemberStore.isPaid(MemberStore.get(activity))
                )
            }
        )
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

    // ---------------------------------------------------------------- 离线语音包

    private fun setupTtsPackage(binding: SettingsSectionVoiceAssistantBinding) {
        binding.voiceTtsPackageAction.setOnClickListener { handleTtsPackageAction() }
        ttsPackageJob?.cancel()
        ttsPackageJob = activity.lifecycleScope.launch {
            TtsPackageRepository.state.collect { renderTtsPackage(it) }
        }
        // 设备自带系统 TTS 时直接使用系统 TTS，不展示也不需要下载离线语音包。
        if (applySystemTtsAvailability()) return
        TtsPackageRepository.refresh(activity)
        renderTtsPackage()
        refreshTtsManifest()
    }

    /** 系统 TTS 可用时隐藏离线语音包下载入口；返回是否使用系统 TTS。 */
    private fun applySystemTtsAvailability(): Boolean {
        val useSystemTts = SystemTtsSupport.isAvailable(activity)
        bindingProvider()?.voiceTtsPackageSection?.visibility =
            if (useSystemTts) View.GONE else View.VISIBLE
        return useSystemTts
    }

    /** 拉取清单只用于显示“有新版本”和最新版本号，失败不影响本地已安装状态。 */
    private fun refreshTtsManifest() {
        activity.lifecycleScope.launch {
            ttsManifest = runCatching { TtsPackageRepository.fetchManifest() }.getOrNull()
            renderTtsPackage()
        }
    }

    private fun renderTtsPackage(state: TtsPackageState = TtsPackageRepository.state.value) {
        val binding = bindingProvider() ?: return
        val progress = binding.voiceTtsPackageProgress
        val action = binding.voiceTtsPackageAction
        progress.visibility = if (state.isBusy) View.VISIBLE else View.GONE
        progress.isIndeterminate = state !is TtsPackageState.Downloading
        when (state) {
            TtsPackageState.NotInstalled -> {
                binding.voiceTtsPackageStatus.text = activity.getString(
                    R.string.settings_voice_tts_package_status_missing,
                    TtsPackageRepository.formatSize(TtsPackageConfig.ESTIMATED_SIZE_BYTES)
                )
                action.setText(R.string.settings_voice_tts_package_download)
            }

            is TtsPackageState.Downloading -> {
                progress.progress = state.percent
                binding.voiceTtsPackageStatus.text = activity.getString(
                    R.string.settings_voice_tts_package_status_downloading,
                    state.percent,
                    TtsPackageRepository.formatSize(state.downloadedBytes),
                    TtsPackageRepository.formatSize(state.totalBytes)
                )
                action.setText(R.string.settings_voice_tts_package_cancel)
            }

            TtsPackageState.Verifying -> {
                binding.voiceTtsPackageStatus.text =
                    activity.getString(R.string.settings_voice_tts_package_status_verifying)
                action.setText(R.string.settings_voice_tts_package_cancel)
            }

            is TtsPackageState.Unpacking -> {
                binding.voiceTtsPackageStatus.text =
                    activity.getString(R.string.settings_voice_tts_package_status_unpacking)
                action.setText(R.string.settings_voice_tts_package_cancel)
            }

            is TtsPackageState.Installed -> {
                val manifest = ttsManifest
                if (manifest != null && manifest.version != state.version) {
                    binding.voiceTtsPackageStatus.text = activity.getString(
                        R.string.settings_voice_tts_package_status_update,
                        state.version,
                        manifest.version
                    )
                    action.setText(R.string.settings_voice_tts_package_update)
                } else {
                    binding.voiceTtsPackageStatus.text = activity.getString(
                        R.string.settings_voice_tts_package_status_installed,
                        TtsPackageRepository.formatSize(state.sizeBytes)
                    )
                    action.setText(R.string.settings_voice_tts_package_delete)
                }
            }

            is TtsPackageState.Failed -> {
                binding.voiceTtsPackageStatus.text = if (state.cancelled) {
                    activity.getString(R.string.settings_voice_tts_package_status_cancelled)
                } else {
                    activity.getString(
                        R.string.settings_voice_tts_package_status_failed,
                        state.message
                    )
                }
                action.setText(R.string.settings_voice_tts_package_download)
            }
        }
        action.isEnabled = preferences.voiceAssistantEnabled
    }

    private fun handleTtsPackageAction() {
        if (applySystemTtsAvailability()) return
        when (val state = TtsPackageRepository.state.value) {
            is TtsPackageState.Downloading,
            TtsPackageState.Verifying,
            is TtsPackageState.Unpacking -> TtsPackageDownloadService.cancel(activity)

            is TtsPackageState.Installed -> {
                val update = ttsManifest?.takeIf { it.version != state.version }
                if (update != null) {
                    TtsPackagePrompter.confirmAndDownload(activity)
                } else {
                    confirmDeleteTtsPackage()
                }
            }

            else -> TtsPackagePrompter.confirmAndDownload(activity)
        }
    }

    private fun confirmDeleteTtsPackage() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_voice_tts_package_delete_title),
                message = activity.getString(R.string.settings_voice_tts_package_delete_message),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(R.string.settings_voice_tts_package_delete),
                widthDp = 520
            ),
            onConfirm = {
                TtsPackageRepository.delete(activity)
                ttsManifest = null
                renderTtsPackage()
                toast(activity.getString(R.string.settings_voice_tts_package_deleted))
            }
        )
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
