package com.sven.cardesk.widget

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.sven.cardesk.R
import com.sven.cardesk.WebViewActivity
import com.sven.cardesk.databinding.DialogPrivacyBinding
import java.util.regex.Pattern

class PrivacyDialog(
    context: Context,
    private val onAgree: () -> Unit,
    private val onDisagree: () -> Unit
) : Dialog(context) {

    private val binding = DialogPrivacyBinding.inflate(LayoutInflater.from(context))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.6f)
            val metrics = context.resources.displayMetrics
            setLayout(
                (metrics.widthPixels * 0.46f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        setCanceledOnTouchOutside(false)
        setCancelable(false)
        setOnKeyListener { _, keyCode, _ -> keyCode == KeyEvent.KEYCODE_BACK }

        binding.privacyContent.text = buildContent()
        binding.privacyContent.movementMethod = LinkMovementMethod.getInstance()
        binding.privacyDisagree.setOnClickListener {
            dismiss()
            onDisagree()
        }
        binding.privacyAgree.setOnClickListener {
            dismiss()
            onAgree()
        }
    }

    private fun buildContent(): CharSequence {
        val text = SpannableString(context.getString(R.string.privacy_dialog_content))
        addLink(text, "《隐私政策》", R.string.settings_agreement_privacy,
            R.string.settings_agreement_privacy_url)
        addLink(text, "《用户协议》", R.string.settings_agreement_user,
            R.string.settings_agreement_user_url)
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
            val start = matcher.start()
            val end = matcher.end()
            text.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) {
                        WebViewActivity.start(
                            context,
                            context.getString(titleRes),
                            context.getString(urlRes)
                        )
                    }

                    override fun updateDrawState(ds: TextPaint) {
                        super.updateDrawState(ds)
                        ds.isUnderlineText = false
                        ds.color = ContextCompat.getColor(context, R.color.accent_cyan)
                    }
                },
                start,
                end,
                SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }
}
