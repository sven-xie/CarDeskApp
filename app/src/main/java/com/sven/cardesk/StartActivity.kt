package com.sven.cardesk

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sven.cardesk.core.AppInitializer
import com.sven.cardesk.data.DesktopPreferences
import com.sven.cardesk.databinding.ActivityStartBinding
import com.sven.cardesk.widget.PrivacyDialog

class StartActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStartBinding
    private lateinit var preferences: DesktopPreferences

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
            proceed()
        } else {
            binding.startRoot.post { showPrivacyDialog() }
        }
    }

    private fun showPrivacyDialog() {
        if (isFinishing || isDestroyed) return
        PrivacyDialog(
            this,
            onAgree = {
                preferences.privacyAgreed = true
                proceed()
            },
            onDisagree = {
                finishAffinity()
            }
        ).show()
    }

    private fun proceed() {
        AppInitializer.initialize(this)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
