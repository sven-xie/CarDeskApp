package com.sven.cardesk.account

import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.R
import com.sven.cardesk.databinding.ActivityLoginQrBinding
import com.sven.cardesk.utils.DisplayUtils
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).hide(
            WindowInsetsCompat.Type.systemBars()
        )
        binding = ActivityLoginQrBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyResponsiveLayout()
        binding.loginBack.setOnClickListener { finish() }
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
            metrics.widthPixels - dp(48),
            metrics.heightPixels - dp(94)
        ).coerceAtLeast(dp(140))
        binding.qrCard.layoutParams = binding.qrCard.layoutParams.apply {
            width = maxSize
            height = maxSize
        }
    }

    private fun dp(value: Int): Int = DisplayUtils.dip2px(value.toFloat())

    private fun loadTicket() {
        showLoading()
        lifecycleScope.launch {
            val ticket = LoginRepository.getTicket()
            if (ticket?.ticketStr.isNullOrBlank() ||
                ticket?.nonceStr.isNullOrBlank() ||
                ticket?.timestamp == null
            ) {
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
                        runOnUiThread { showError() }
                        return
                    }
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
                            loginWithCode(code)
                        } else {
                            showError()
                        }
                    }
                }
            }
        )
    }

    private fun loginWithCode(code: String) {
        showLoading()
        lifecycleScope.launch {
            val data = LoginRepository.login(this@LoginQrActivity, code)
            if (data?.token.isNullOrBlank()) {
                showError()
                Toast.makeText(this@LoginQrActivity, R.string.login_failed, Toast.LENGTH_SHORT)
                    .show()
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
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun showLoading() {
        binding.qrLoading.visibility = View.VISIBLE
        binding.qrError.visibility = View.GONE
        binding.qrImage.setImageBitmap(null)
    }

    private fun showError() {
        binding.qrLoading.visibility = View.GONE
        binding.qrError.visibility = View.VISIBLE
    }
}
