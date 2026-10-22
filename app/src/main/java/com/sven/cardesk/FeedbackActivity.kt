package com.sven.cardesk

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.sven.cardesk.core.log.AnalyticsTracker
import com.sven.cardesk.core.log.LogReporter
import com.sven.cardesk.databinding.ActivityFeedbackBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FeedbackActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFeedbackBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        binding = ActivityFeedbackBinding.inflate(layoutInflater)
        setContentView(binding.root)

        AnalyticsTracker.track("feedback_show")
        binding.feedbackToolbar.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        binding.feedbackSubmit.setOnClickListener { submit() }
    }

    private fun submit() {
        val content = binding.feedbackContent.text?.toString()?.trim().orEmpty()
        if (content.isBlank()) {
            toast(getString(R.string.about_feedback_empty))
            return
        }
        val contact = binding.feedbackContact.text?.toString()?.trim().orEmpty()
        binding.feedbackSubmit.isEnabled = false
        AnalyticsTracker.track(
            "feedback_submit",
            mapOf("has_contact" to contact.isNotBlank())
        )
        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                LogReporter.buildReport(this@FeedbackActivity, content, contact)
            }
            if (report == null) {
                binding.feedbackSubmit.isEnabled = true
                toast(getString(R.string.about_feedback_failed))
                AnalyticsTracker.track("feedback_report_failed")
                return@launch
            }
            val launched = LogReporter.shareReport(
                this@FeedbackActivity,
                report,
                content,
                contact
            )
            if (launched) {
                toast(getString(R.string.about_feedback_ready))
                AnalyticsTracker.track("feedback_report_ready")
                finish()
            } else {
                binding.feedbackSubmit.isEnabled = true
                toast(getString(R.string.about_feedback_no_app, report.absolutePath))
                AnalyticsTracker.track("feedback_report_no_app")
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
