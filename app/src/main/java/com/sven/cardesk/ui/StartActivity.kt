package com.sven.cardesk.ui

import android.content.Intent
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.R
import com.sven.cardesk.core.AppInitializer
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.system.AppExit
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityStartBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import java.util.regex.Pattern

class StartActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStartBinding
    private lateinit var preferences: DesktopPreferences
    private var proceeding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        binding = ActivityStartBinding.inflate(layoutInflater)
        setContentView(binding.root)
        preferences = DesktopPreferences(this)

        if (preferences.privacyAgreed) {
            AppLog.logI("StartActivity 已同意隐私协议，直接进入桌面")
            proceed()
        } else {
            AppLog.logI("StartActivity 首次启动，展示隐私协议弹窗")
            binding.startRoot.post { showPrivacyDialog() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppLog.logI("StartActivity onNewIntent 复用已有入口")
        // 应用已在后台时，从桌面图标再次进入不应重建页面。
        if (preferences.privacyAgreed) {
            proceed()
        }
    }

    private fun showPrivacyDialog() {
        if (isFinishing || isDestroyed) return
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.privacy_dialog_title),
                message = buildPrivacyContent(),
                cancelText = getString(R.string.privacy_dialog_disagree),
                confirmText = getString(R.string.privacy_dialog_agree),
                dismissOnTouchOutside = false,
                dismissOnBack = false
            ),
            onCancel = {
                AppLog.logI("StartActivity 用户拒绝隐私协议，退出应用")
                AppExit.exit(this)
            },
            onConfirm = {
                preferences.privacyAgreed = true
                AppLog.logI("StartActivity 用户同意隐私协议")
                proceed()
            }
        )
    }

    private fun buildPrivacyContent(): CharSequence {
        val text = SpannableString(getString(R.string.privacy_dialog_content))
        addLink(
            text,
            "《隐私政策》",
            R.string.settings_agreement_privacy,
            R.string.settings_agreement_privacy_url
        )
        addLink(
            text,
            "《用户协议》",
            R.string.settings_agreement_user,
            R.string.settings_agreement_user_url
        )
        return text
    }

    private fun addLink(
        text: SpannableString,
        marker: String,
        titleRes: Int,
        urlRes: Int
    ) {
        val matcher = Pattern.compile(Pattern.quote(marker)).matcher(text)
        while (matcher.find()) {
            text.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        WebViewActivity.start(
                            this@StartActivity,
                            getString(titleRes),
                            getString(urlRes)
                        )
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        super.updateDrawState(ds)
                        ds.isUnderlineText = false
                        ds.color = ContextCompat.getColor(
                            this@StartActivity,
                            R.color.accent_blue
                        )
                    }
                },
                matcher.start(),
                matcher.end(),
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun proceed() {
        if (proceeding) return
        proceeding = true
        AppLog.logI("StartActivity 开始初始化并跳转主页")
        AppInitializer.initialize(this)
        // MainActivity 使用 singleTask：已存在时会被复用到前台，不会重建页面。
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
