package com.sven.cardesk

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.core.AppInitializer
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityStartBinding
import com.sven.cardesk.widget.PrivacyDialog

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
            AppLog.i("StartActivity 已同意隐私协议，直接进入桌面")
            proceed()
        } else {
            AppLog.i("StartActivity 首次启动，展示隐私协议弹窗")
            binding.startRoot.post { showPrivacyDialog() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppLog.i("StartActivity onNewIntent 复用已有入口")
        // 应用已在后台时，从桌面图标再次进入不应重建页面。
        if (preferences.privacyAgreed) {
            proceed()
        }
    }

    private fun showPrivacyDialog() {
        if (isFinishing || isDestroyed) return
        PrivacyDialog(
            this,
            onAgree = {
                preferences.privacyAgreed = true
                AppLog.i("StartActivity 用户同意隐私协议")
                proceed()
            },
            onDisagree = {
                AppLog.i("StartActivity 用户拒绝隐私协议，退出应用")
                finishAffinity()
            }
        ).show()
    }

    private fun proceed() {
        if (proceeding) return
        proceeding = true
        AppLog.i("StartActivity 开始初始化并跳转主页")
        AppInitializer.initialize(this)
        // MainActivity 使用 singleTask：已存在时会被复用到前台，不会重建页面。
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
