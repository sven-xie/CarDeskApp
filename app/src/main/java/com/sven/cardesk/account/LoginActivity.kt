package com.sven.cardesk.account

import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.ActivityLoginBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.ui.PrivacyGuard
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils
import kotlinx.coroutines.launch

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            setResult(RESULT_OK)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!PrivacyGuard.ensureAgreed(this)) return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).hide(
            WindowInsetsCompat.Type.systemBars()
        )
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyResponsiveLayout()

        binding.loginBack.setOnClickListener { finish() }
        binding.loginTitle.setOnClickListener { finish() }
        binding.loginWechatButton.setOnClickListener {
            ensureAgreement { performWechatLogin() }
        }
        binding.loginQrButton.setOnClickListener {
            ensureAgreement {
                AppLog.logI("LoginActivity 打开扫码登录页")
                qrLauncher.launch(Intent(this, LoginQrActivity::class.java))
            }
        }
        WeChatAuthManager.listener = { code ->
            runOnUiThread {
                hideLoading()
                if (!code.isNullOrBlank()) {
                    loginWithCode(code)
                } else {
                    AppLog.logW("LoginActivity 微信授权未返回授权码，登录取消")
                    ToastUtils.show(this, R.string.login_failed)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        WeChatAuthManager.clearListener()
    }

    private fun applyResponsiveLayout() {
        val metrics = resources.displayMetrics
        val compact = metrics.heightPixels < dp(450)
        val horizontalPadding = if (compact) dp(16) else dp(24)
        val verticalPadding = if (compact) dp(12) else dp(24)
        binding.loginContainer.setPadding(
            horizontalPadding,
            verticalPadding,
            horizontalPadding,
            verticalPadding
        )
        val cardWidth = minOf(
            dp(520),
            metrics.widthPixels - horizontalPadding * 2 - dp(8)
        ).coerceAtLeast(dp(280))
        binding.loginCard.layoutParams = binding.loginCard.layoutParams.apply {
            width = cardWidth
        }
        val contentPadding = if (compact) dp(20) else dp(32)
        binding.loginContent.setPadding(
            contentPadding,
            contentPadding,
            contentPadding,
            contentPadding
        )
        setSize(
            binding.loginIconBox,
            if (compact) dp(52) else dp(72),
            if (compact) dp(52) else dp(72)
        )
        binding.loginTitle.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (compact) 24f else 30f
        )
        binding.loginSubtitle.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (compact) 13f else 14f
        )
        binding.loginWechatButton.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (compact) 14f else 15f
        )
        binding.loginQrButton.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (compact) 14f else 15f
        )
        binding.agreementCheck.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            if (compact) 11f else 12f
        )
        setHeight(binding.loginWechatButton, if (compact) dp(48) else dp(54))
        setHeight(binding.loginQrButton, if (compact) dp(48) else dp(54))
        setTopMargin(binding.loginTitle, if (compact) dp(10) else dp(16))
        setTopMargin(binding.loginSubtitle, if (compact) dp(4) else dp(6))
        setTopMargin(binding.loginWechatButton, if (compact) dp(16) else dp(26))
        setTopMargin(binding.loginQrButton, if (compact) dp(8) else dp(12))
        setTopMargin(binding.agreementCheck, if (compact) dp(10) else dp(14))
        setTopMargin(binding.loginLoading, if (compact) dp(6) else dp(8))
    }

    private fun setSize(view: View, width: Int, height: Int) {
        view.layoutParams = view.layoutParams.apply {
            this.width = width
            this.height = height
        }
    }

    private fun setHeight(view: View, height: Int) {
        view.layoutParams = view.layoutParams.apply {
            this.height = height
        }
    }

    private fun setTopMargin(view: View, margin: Int) {
        val params = view.layoutParams as ViewGroup.MarginLayoutParams
        params.topMargin = margin
        view.layoutParams = params
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    private fun performWechatLogin() {
        AppLog.logI("LoginActivity 用户选择微信客户端登录")
        if (!WeChatAuthManager.sendAuth()) {
            AppLog.logW("LoginActivity 微信客户端登录不可用")
            ToastUtils.show(this, R.string.login_wechat_not_installed)
            return
        }
        showLoading(getString(R.string.login_loading))
    }

    private fun loginWithCode(code: String) {
        AppLog.logI("LoginActivity 使用微信授权码登录")
        showLoading(getString(R.string.login_loading))
        lifecycleScope.launch {
            val data = LoginRepository.login(this@LoginActivity, code)
            hideLoading()
            if (data?.token.isNullOrBlank()) {
                AppLog.logW("LoginActivity 登录失败：未获取到登录凭证")
                ToastUtils.show(this@LoginActivity, R.string.login_failed)
                return@launch
            }
            LoginStore.save(
                context = this@LoginActivity,
                token = data.token!!,
                unionId = data.unionId,
                openId = data.openId,
                nickname = data.nickname,
                avatar = data.headimgurl
            )
            ToastUtils.show(this@LoginActivity, R.string.login_success)
            AppLog.logI("LoginActivity 登录成功，返回设置页")
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun ensureAgreement(action: () -> Unit) {
        if (binding.agreementCheck.isChecked) {
            action()
            return
        }
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.login_agreement),
                message = getString(R.string.login_agreement),
                cancelText = getString(R.string.login_disagree),
                confirmText = getString(R.string.login_agree_continue)
            ),
            onConfirm = {
                binding.agreementCheck.isChecked = true
                action()
            }
        )
    }

    private fun showLoading(text: String) {
        binding.loginLoadingText.text = text
        binding.loginLoading.visibility = View.VISIBLE
        binding.loginWechatButton.isEnabled = false
        binding.loginQrButton.isEnabled = false
    }

    private fun hideLoading() {
        binding.loginLoading.visibility = View.GONE
        binding.loginWechatButton.isEnabled = true
        binding.loginQrButton.isEnabled = true
    }
}
