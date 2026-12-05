package com.sven.cardesk.account

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.ActivityLoginQrBinding
import com.sven.cardesk.ui.PrivacyGuard
import com.sven.cardesk.utils.DisplayUtils
import com.sven.cardesk.utils.ToastUtils
import com.tencent.mm.opensdk.diffdev.DiffDevOAuthFactory
import com.tencent.mm.opensdk.diffdev.IDiffDevOAuth
import com.tencent.mm.opensdk.diffdev.OAuthErrCode
import com.tencent.mm.opensdk.diffdev.OAuthListener
import kotlinx.coroutines.launch

class LoginQrActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginQrBinding
    private var auth: IDiffDevOAuth? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!PrivacyGuard.ensureAgreed(this)) return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).hide(
            WindowInsetsCompat.Type.systemBars()
        )
        binding = ActivityLoginQrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyResponsiveLayout()
        binding.loginBack.setOnClickListener { finish() }
        binding.qrPageTitle.setOnClickListener { finish() }
        binding.qrRetry.setOnClickListener { loadTicket() }
        loadTicket()
    }

    override fun onDestroy() {
        super.onDestroy()
        auth?.removeAllListeners()
        auth?.stopAuth()
        auth?.detach()
        auth = null
    }

    private fun applyResponsiveLayout() {
        val metrics = resources.displayMetrics
        val maxSize = minOf(
            dp(320),
            metrics.widthPixels - dp(68),
            metrics.heightPixels - dp(104)
        ).coerceAtLeast(dp(140))
        binding.qrCard.layoutParams = binding.qrCard.layoutParams.apply {
            width = maxSize
            height = maxSize
        }
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    private fun loadTicket() {
        AppLog.logI("LoginQrActivity 开始加载扫码登录 ticket")
        showLoading()
        lifecycleScope.launch {
            val result = LoginRepository.getTicket()
            val ticket = result.data
            if (ticket?.ticketStr.isNullOrBlank() ||
                ticket?.nonceStr.isNullOrBlank() ||
                ticket?.timestamp == null
            ) {
                AppLog.logW("LoginQrActivity ticket 数据不完整，展示重试：${result.error}")
                if (!result.error.isNullOrBlank()) {
                    ToastUtils.show(this@LoginQrActivity, result.error)
                }
                showError()
                return@launch
            }
            startAuth(ticket!!)
        }
    }

    private fun startAuth(ticket: TicketData) {
        auth?.removeAllListeners()
        auth?.stopAuth()
        auth?.detach()
        val oauth = DiffDevOAuthFactory.getDiffDevOAuth()
        auth = oauth
        oauth.auth(
            AppConfig.WECHAT_APP_ID,
            AppConfig.WECHAT_SCOPE,
            ticket.nonceStr!!,
            ticket.timestamp.toString(),
            ticket.ticketStr!!,
            object : OAuthListener {
                override fun onAuthGotQrcode(s: String?, bytes: ByteArray?) {
                    if (bytes == null) {
                        AppLog.logW("LoginQrActivity 未获取到二维码图片数据")
                        runOnUiThread { showError() }
                        return
                    }
                    AppLog.logI("LoginQrActivity 二维码加载成功")
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        binding.qrImage.setImageBitmap(bitmap)
                        binding.qrLoading.visibility = View.GONE
                        binding.qrError.visibility = View.GONE
                    }
                }

                override fun onQrcodeScanned() = Unit

                override fun onAuthFinish(errCode: OAuthErrCode?, code: String?) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (errCode == OAuthErrCode.WechatAuth_Err_OK && !code.isNullOrBlank()) {
                            AppLog.logI("LoginQrActivity 扫码授权成功")
                            loginWithCode(code)
                        } else {
                            // -1(NormalErr) 常见原因：服务端 sdk_ticket 为空/过期导致签名不匹配，
                            // 或该 AppID 未开通扫码登录能力；可结合服务端日志排查。
                            AppLog.logW(
                                "LoginQrActivity 扫码授权失败：$errCode（code=${errCode?.code}）" +
                                    "，请检查服务端 sdk_ticket 与签名"
                            )
                            showError()
                        }
                    }
                }
            }
        )
    }

    private fun loginWithCode(code: String) {
        AppLog.logI("LoginQrActivity 使用扫码授权码登录")
        showLoading(R.string.login_logging_in)
        lifecycleScope.launch {
            val data = LoginRepository.login(this@LoginQrActivity, code)
            if (data?.token.isNullOrBlank()) {
                AppLog.logW("LoginQrActivity 登录失败：未获取到登录凭证")
                showError()
                ToastUtils.show(this@LoginQrActivity, R.string.login_failed)
                return@launch
            }
            LoginStore.save(
                context = this@LoginQrActivity,
                token = data.token!!,
                unionId = data.unionId,
                openId = data.openId,
                nickname = data.nickname,
                avatar = data.headimgurl
            )
            AppLog.logI("LoginQrActivity 扫码登录成功，返回上一页")
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun showLoading(textRes: Int = R.string.login_qr_loading) {
        binding.qrLoadingText.setText(textRes)
        binding.qrLoading.visibility = View.VISIBLE
        binding.qrError.visibility = View.GONE
        binding.qrImage.setImageBitmap(null)
    }

    private fun showError() {
        binding.qrLoading.visibility = View.GONE
        binding.qrError.visibility = View.VISIBLE
    }
}
