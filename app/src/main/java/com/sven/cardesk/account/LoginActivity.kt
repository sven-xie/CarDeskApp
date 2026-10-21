package com.sven.cardesk.account

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sven.cardesk.R
import com.sven.cardesk.databinding.ActivityLoginBinding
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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).hide(
            WindowInsetsCompat.Type.systemBars()
        )
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.loginBack.setOnClickListener { finish() }
        binding.loginWechatButton.setOnClickListener {
            ensureAgreement { performWechatLogin() }
        }
        binding.loginQrButton.setOnClickListener {
            ensureAgreement {
                qrLauncher.launch(Intent(this, LoginQrActivity::class.java))
            }
        }
        WeChatAuthManager.listener = { code ->
            runOnUiThread {
                hideLoading()
                if (!code.isNullOrBlank()) {
                    loginWithCode(code)
                } else {
                    Toast.makeText(this, R.string.login_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        WeChatAuthManager.clearListener()
    }

    private fun performWechatLogin() {
        if (!WeChatAuthManager.sendAuth()) {
            Toast.makeText(this, R.string.login_wechat_not_installed, Toast.LENGTH_SHORT).show()
            return
        }
        showLoading(getString(R.string.login_loading))
    }

    private fun loginWithCode(code: String) {
        showLoading(getString(R.string.login_loading))
        lifecycleScope.launch {
            val data = LoginRepository.login(this@LoginActivity, code)
            hideLoading()
            if (data?.token.isNullOrBlank()) {
                Toast.makeText(this@LoginActivity, R.string.login_failed, Toast.LENGTH_SHORT).show()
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
            Toast.makeText(this@LoginActivity, R.string.login_success, Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun ensureAgreement(action: () -> Unit) {
        if (binding.agreementCheck.isChecked) {
            action()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.login_agreement)
            .setMessage(R.string.login_agreement)
            .setPositiveButton(R.string.login_agree_continue) { _, _ ->
                binding.agreementCheck.isChecked = true
                action()
            }
            .setNegativeButton(R.string.login_disagree, null)
            .show()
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
