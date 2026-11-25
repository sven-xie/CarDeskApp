package com.sven.cardesk.ui.settings

import android.content.Intent
import android.text.InputType
import android.view.View
import android.widget.EditText
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppExit
import com.sven.cardesk.databinding.SettingsSectionAboutBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.ui.FeedbackActivity
import com.sven.cardesk.ui.SettingsActivity
import com.sven.cardesk.ui.WebViewActivity
import com.sven.cardesk.update.AppUpdatePrompt
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 关于设置分组：版本信息、检查更新、反馈、使用帮助、官网、协议与调试服务器。
 */
class AboutSettingsHelper(
    activity: SettingsActivity,
    private val binding: SettingsSectionAboutBinding
) : SettingsSectionHelper(activity) {

    fun setup() {
        val version = runCatching {
            @Suppress("DEPRECATION")
            activity.packageManager.getPackageInfo(activity.packageName, 0)
        }.getOrNull()?.versionName ?: "1.0"
        binding.versionText.text =
            activity.getString(R.string.settings_version_edition, version)
        updateLastUpdateText()
        setupTestServerSetting()

        binding.checkUpdateButton.setOnClickListener { checkForUpdate() }
        binding.betaUpdateButton.setOnClickListener { confirmBetaUpdate() }
        binding.feedbackButton.setOnClickListener {
            AnalyticsTracker.track("about_feedback_click")
            activity.startActivity(Intent(activity, FeedbackActivity::class.java))
        }
        binding.howToButton.setOnClickListener {
            AnalyticsTracker.track("about_how_to_click")
            showHowTo()
        }
        binding.aboutWebsite.isClickable = true
        binding.aboutWebsite.setOnClickListener {
            AnalyticsTracker.track("about_website_click")
            WebViewActivity.start(
                activity,
                activity.getString(R.string.app_name),
                activity.getString(R.string.about_website_url)
            )
        }
        binding.agreementUser.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_user,
                R.string.settings_agreement_user_url,
                "user"
            )
        }
        binding.agreementPrivacy.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_privacy,
                R.string.settings_agreement_privacy_url,
                "privacy"
            )
        }
        binding.agreementMember.setOnClickListener {
            openAgreement(
                R.string.settings_agreement_member,
                R.string.settings_agreement_member_url,
                "member"
            )
        }
        binding.btnQuitApp.setOnClickListener {
            exitApp()
        }
        AnalyticsTracker.track("about_show")
    }

    private fun setupTestServerSetting() {
        if (!BuildConfig.DEBUG) {
            binding.testServerRow.visibility = View.GONE
            return
        }
        binding.testServerRow.visibility = View.VISIBLE
        updateTestServerValue()
        binding.testServerRow.setOnClickListener { showTestServerDialog() }
    }

    private fun updateTestServerValue() {
        binding.testServerValue.text = preferences.testServerAddress.ifBlank {
            activity.getString(R.string.settings_test_server_empty)
        }
    }

    private fun showTestServerDialog() {
        var inputView: EditText? = null
        AppDialogManager.showCustom(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_test_server),
                message = activity.getString(R.string.settings_test_server_summary),
                cancelText = activity.getString(android.R.string.cancel),
                confirmText = activity.getString(android.R.string.ok),
                widthDp = 480
            ),
            content = { inflater, parent ->
                val view = inflater.inflate(R.layout.dialog_settings_input, parent, false)
                val input = view.findViewById<EditText>(R.id.settingsInputEdit)
                input.setText(preferences.testServerAddress)
                input.setSelection(input.text.length)
                input.hint = activity.getString(R.string.settings_test_server_hint)
                input.inputType =
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                input.setSingleLine()
                inputView = input
                view
            },
            onConfirm = {
                preferences.testServerAddress =
                    inputView?.text?.toString()?.trim().orEmpty()
                updateTestServerValue()
                toast(activity.getString(R.string.settings_test_server_saved))
            }
        )
    }

    private fun checkForUpdate() {
        AnalyticsTracker.track("about_check_update_click")
        AppLog.logI("SettingsActivity 开始手动检查更新")
        toast(activity.getString(R.string.about_checking_update))
        binding.checkUpdateButton.isEnabled = false
        activity.lifecycleScope.launch {
            val result = AppUpdatePrompt.checkAndPrompt(activity, manual = true)
            updateLastUpdateText()
            when (result) {
                AppUpdatePrompt.Result.NO_UPDATE -> {
                    toast(activity.getString(R.string.about_update_latest))
                    AnalyticsTracker.track(
                        "about_update_result",
                        mapOf("result" to "latest")
                    )
                }

                AppUpdatePrompt.Result.FAILED -> {
                    toast(activity.getString(R.string.about_update_failed))
                    AnalyticsTracker.track(
                        "about_update_result",
                        mapOf("result" to "failed")
                    )
                }

                AppUpdatePrompt.Result.PROMPTED -> {
                    AnalyticsTracker.track(
                        "about_update_result",
                        mapOf("result" to "prompted")
                    )
                }
            }
            binding.checkUpdateButton.isEnabled = true
        }
    }

    /**
     * 内测更新入口：先提示内测版本风险，用户确认后再检查内测版本。
     * 字段来源：my_car_config.update 的 bateVersionCode / bateDownloadUrl / bateChangelog。
     */
    private fun confirmBetaUpdate() {
        AnalyticsTracker.track("about_beta_update_click")
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.about_beta_update_warning_title),
                message = activity.getString(R.string.about_beta_update_warning_message),
                cancelText = activity.getString(R.string.about_beta_update_cancel),
                confirmText = activity.getString(R.string.about_beta_update_continue)
            ),
            onConfirm = { checkBetaUpdate() }
        )
    }

    private fun checkBetaUpdate() {
        AnalyticsTracker.track("about_beta_update_check")
        AppLog.logI("SettingsActivity 开始手动检查内测版本更新")
        toast(activity.getString(R.string.about_beta_update_checking))
        binding.betaUpdateButton.isEnabled = false
        activity.lifecycleScope.launch {
            val result = AppUpdatePrompt.checkAndPrompt(activity, manual = true, beta = true)
            updateLastUpdateText()
            when (result) {
                AppUpdatePrompt.Result.NO_UPDATE -> {
                    toast(activity.getString(R.string.about_beta_update_latest))
                    AnalyticsTracker.track(
                        "about_beta_update_result",
                        mapOf("result" to "latest")
                    )
                }

                AppUpdatePrompt.Result.FAILED -> {
                    toast(activity.getString(R.string.about_beta_update_failed))
                    AnalyticsTracker.track(
                        "about_beta_update_result",
                        mapOf("result" to "failed")
                    )
                }

                AppUpdatePrompt.Result.PROMPTED -> {
                    AnalyticsTracker.track(
                        "about_beta_update_result",
                        mapOf("result" to "prompted")
                    )
                }
            }
            binding.betaUpdateButton.isEnabled = true
        }
    }

    private fun updateLastUpdateText() {
        val last = preferences.lastUpdateCheckAt
        binding.lastUpdateText.text = if (last <= 0L) {
            activity.getString(R.string.about_last_update_never)
        } else {
            activity.getString(
                R.string.about_last_update,
                SimpleDateFormat("MM月dd日 HH:mm", Locale.getDefault()).format(Date(last))
            )
        }
    }

    private fun showHowTo() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.about_help_title),
                message = activity.getString(R.string.about_help_message),
                confirmText = activity.getString(R.string.about_ok)
            )
        )
    }

    private fun openAgreement(titleRes: Int, urlRes: Int, type: String) {
        AnalyticsTracker.track("about_agreement_click", mapOf("type" to type))
        WebViewActivity.start(activity, activity.getString(titleRes), activity.getString(urlRes))
    }


    private fun exitApp() {
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.common_dialog_title),
                message = activity.getString(R.string.setting_about_quit_content),
                confirmText = activity.getString(R.string.common_dialog_confirm_text),
                cancelText = activity.getString(R.string.common_dialog_cancel_text),
            ),
            onConfirm = {
                AppExit.exit(activity)
            }
        )
    }
}
