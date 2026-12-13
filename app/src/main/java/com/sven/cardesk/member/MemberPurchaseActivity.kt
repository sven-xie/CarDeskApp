package com.sven.cardesk.member

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.text.Html
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import com.alipay.sdk.app.PayTask
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.account.WeChatAuthManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.ActivityMemberPurchaseBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.ui.WebViewActivity
import com.sven.cardesk.utils.ToastUtils
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelpay.PayReq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 会员购买页（原底部支付弹窗改为独立页面）。
 *
 * 左侧以瀑布流展示会员权益，右侧为套餐、支付方式与支付按钮；
 * 支付逻辑沿用原底部支付面板。
 */
class MemberPurchaseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMemberPurchaseBinding

    private var selectedPrice: MemberPrice? = null
    private var payType = PAY_TYPE_ALIPAY
    private var agentStatus = 0
    private var paying = false
    private var isMember = false

    private lateinit var backCallback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityMemberPurchaseBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyOrientationLayout()
        isMember = intent.getBooleanExtra(EXTRA_IS_MEMBER, false)
        binding.memberPurchaseTitle.setText(
            if (isMember) R.string.settings_member_renew_title
            else R.string.settings_member_purchase_title
        )
        binding.memberPurchaseBack.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        binding.memberPurchaseTitle.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        binding.memberStatusText.text = getString(
            R.string.member_page_status,
            MemberStore.memberTimeText(this, MemberStore.get(this))
        )

        setupBackCallback()
        setupBenefits()
        setupPriceList()
        setupPayMethods()
        setupAgreement()
        binding.memberPayButton.setOnClickListener { pay() }
        loadPrices()
    }

    /** 协议文字中的“用户协议 / 购买协议”可点击，使用内置 WebView 打开对应链接。 */
    private fun setupAgreement() {
        binding.memberAgreementCheck.isChecked = false
        val fullText = getString(R.string.settings_member_agreement)
        val spannable = SpannableString(fullText)
        val linkColor = ContextCompat.getColor(this, R.color.accent_blue)

        addAgreementLink(
            spannable,
            fullText,
            getString(R.string.settings_agreement_user),
            getString(R.string.settings_agreement_user),
            getString(R.string.settings_agreement_user_url),
            linkColor
        )
        addAgreementLink(
            spannable,
            fullText,
            getString(R.string.settings_agreement_purchase),
            getString(R.string.settings_agreement_purchase),
            getString(R.string.settings_agreement_member_url),
            linkColor
        )

        binding.memberAgreementText.text = spannable
        binding.memberAgreementText.movementMethod = LinkMovementMethod.getInstance()
        binding.memberAgreementText.highlightColor = Color.TRANSPARENT
        // 点击非链接文字也等同于勾选 / 取消勾选协议。
        binding.memberAgreementText.setOnClickListener {
            binding.memberAgreementCheck.toggle()
        }
    }

    private fun addAgreementLink(
        spannable: SpannableString,
        fullText: String,
        label: String,
        title: String,
        url: String,
        linkColor: Int
    ) {
        val start = fullText.indexOf(label)
        if (start < 0) return
        val end = start + label.length
        spannable.setSpan(
            object : ClickableSpan() {
                override fun onClick(widget: View) {
                    WebViewActivity.start(this@MemberPurchaseActivity, title, url)
                }

                override fun updateDrawState(ds: TextPaint) {
                    super.updateDrawState(ds)
                    ds.color = linkColor
                    ds.isUnderlineText = false
                }
            },
            start,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    private fun setupBackCallback() {
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (paying) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    private fun setupBenefits() {
        val benefits = listOf(
            MemberBenefit(
                getString(R.string.member_benefit_single_window_title),
                getString(R.string.member_benefit_single_window_desc),
                R.drawable.ic_voice_assistant,
                R.color.accent_purple
            ),
            MemberBenefit(
                getString(R.string.member_benefit_multi_window_title),
                getString(R.string.member_benefit_multi_window_desc),
                R.drawable.ic_order_assistant_robot,
                R.color.accent_purple
            ),
            MemberBenefit(
                getString(R.string.member_benefit_no_ads_title),
                getString(R.string.member_benefit_no_ads_desc),
                R.drawable.ic_member_no_ads,
                R.color.accent_blue
            )
        )
        binding.memberBenefitList.layoutManager = StaggeredGridLayoutManager(
            2,
            StaggeredGridLayoutManager.VERTICAL
        )
        binding.memberBenefitList.itemAnimator = null
        binding.memberBenefitList.adapter = MemberBenefitAdapter(benefits)
    }

    private fun setupPriceList() {
        binding.memberPriceList.layoutManager = GridLayoutManager(this, 2)
        binding.memberPriceList.itemAnimator = null
    }

    private fun setupPayMethods() {
        val info = MemberStore.get(this)
        val onlyWechat = info?.payStatus == -1
        if (onlyWechat) {
            payType = PAY_TYPE_WECHAT
            binding.memberPayAlipay.visibility = View.GONE
        }
        binding.memberPayAlipay.setOnClickListener {
            payType = PAY_TYPE_ALIPAY
            updatePayMethodUi()
        }
        binding.memberPayWechat.setOnClickListener {
            payType = PAY_TYPE_WECHAT
            updatePayMethodUi()
        }
        updatePayMethodUi()
    }

    private fun updatePayMethodUi() {
        val alipaySelected = payType == PAY_TYPE_ALIPAY
        binding.memberPayAlipay.setBackgroundResource(
            if (alipaySelected) R.drawable.bg_pay_method_selected else R.drawable.bg_pay_method
        )
        binding.memberPayWechat.setBackgroundResource(
            if (alipaySelected) R.drawable.bg_pay_method else R.drawable.bg_pay_method_selected
        )
        binding.memberPayAlipayCheck.setImageResource(
            if (alipaySelected) R.drawable.ic_multi_check_checked
            else R.drawable.bg_multi_check_unchecked
        )
        binding.memberPayWechatCheck.setImageResource(
            if (alipaySelected) R.drawable.bg_multi_check_unchecked
            else R.drawable.ic_multi_check_checked
        )
    }

    private fun loadPrices() {
        lifecycleScope.launch {
            val config = MemberRepository.loadMemberConfig()
            val info = MemberStore.get(this@MemberPurchaseActivity)
            // 被推荐用户使用服务端下发的代理价；否则使用普通价格配置。
            val agentPrices = info?.agentPrices
            val useAgentPrices = info?.payStatus == -1 && !agentPrices.isNullOrEmpty()
            val list = if (useAgentPrices) agentPrices else config?.prices
            if (isFinishing || isDestroyed) return@launch
            if (list.isNullOrEmpty()) {
                binding.memberPriceLoading.setText(R.string.settings_member_config_failed)
                binding.memberPriceList.visibility = View.GONE
                binding.memberPayButton.isEnabled = false
                return@launch
            }
            agentStatus = if (useAgentPrices) 1 else (config?.agentStatus ?: 0)
            selectedPrice = list.first()
            binding.memberPriceLoading.visibility = View.GONE
            binding.memberPriceList.visibility = View.VISIBLE
            binding.memberPriceList.adapter = MemberPriceAdapter(list, 0) { price ->
                selectedPrice = price
                updatePayButton()
            }
            binding.memberPayButton.isEnabled = true
            updatePayButton()
        }
    }

    private fun updatePayButton() {
        val price = selectedPrice ?: return
        binding.memberPayButton.text = getString(
            R.string.settings_member_pay_now,
            price.price.orEmpty()
        )
    }

    private fun pay() {
        if (paying) return
        val price = selectedPrice
        if (price == null) {
            ToastUtils.show(this, R.string.settings_member_config_failed)
            return
        }
        if (!binding.memberAgreementCheck.isChecked) {
            showAgreementDialog()
            return
        }
        if (LoginStore.token(this).isNullOrBlank() || LoginStore.userName(this).isNullOrBlank()) {
            ToastUtils.show(this, R.string.settings_member_login_required)
            return
        }

        paying = true
        backCallback.isEnabled = true
        binding.memberPayButton.isEnabled = false
        binding.memberPayButton.setText(R.string.settings_member_paying)

        lifecycleScope.launch {
            val order = MemberRepository.createOrder(
                this@MemberPurchaseActivity,
                price,
                payType,
                agentStatus
            )
            if (order == null) {
                onPayFailed(R.string.settings_member_order_failed)
                return@launch
            }
            if (payType == PAY_TYPE_ALIPAY) {
                payWithAlipay(order)
            } else {
                payWithWechat(order)
            }
        }
    }

    private fun payWithAlipay(order: MemberOrderData) {
        val orderStr = order.orderId
        if (orderStr.isNullOrBlank()) {
            AppLog.logW("MemberPurchaseActivity 支付宝支付串为空")
            onPayFailed(R.string.settings_member_order_failed)
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { PayTask(this@MemberPurchaseActivity).payV2(orderStr, true) }
                    .onFailure { AppLog.logW("MemberPurchaseActivity 支付宝支付异常：${it.message}") }
                    .getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            when (result?.get("resultStatus")) {
                "9000" -> onPaySuccess()
                "6001" -> onPayFailed(R.string.settings_member_pay_cancel)
                else -> {
                    AppLog.logW(
                        "MemberPurchaseActivity 支付宝支付失败：${result?.get("resultStatus")}"
                    )
                    onPayFailed(R.string.settings_member_pay_failed)
                }
            }
        }
    }

    private fun payWithWechat(order: MemberOrderData) {
        if (order.prepayId.isNullOrBlank() || order.sign.isNullOrBlank()) {
            AppLog.logW("MemberPurchaseActivity 微信支付参数不完整")
            onPayFailed(R.string.settings_member_order_failed)
            return
        }
        val request = PayReq().apply {
            appId = order.appId
            partnerId = order.partnerId
            prepayId = order.prepayId
            packageValue = order.packageValue
            nonceStr = order.nonceStr
            timeStamp = order.timeStamp
            sign = order.sign
        }
        val sent = WeChatAuthManager.sendPay(request) { errCode ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (errCode) {
                    BaseResp.ErrCode.ERR_OK -> onPaySuccess()
                    BaseResp.ErrCode.ERR_USER_CANCEL ->
                        onPayFailed(R.string.settings_member_pay_cancel)

                    else -> onPayFailed(R.string.settings_member_pay_failed)
                }
            }
        }
        if (!sent) {
            onPayFailed(R.string.settings_member_pay_failed)
        }
    }

    private fun showAgreementDialog() {
        val message = Html.fromHtml(
            getString(R.string.settings_member_agree_message),
            Html.FROM_HTML_MODE_LEGACY
        )
        AppDialogManager.showConfirm(
            this,
            AppDialogConfig(
                title = getString(R.string.settings_member_agree_title),
                message = message,
                cancelText = getString(R.string.settings_member_agree_cancel),
                confirmText = getString(R.string.settings_member_agree_continue)
            ),
            onConfirm = {
                binding.memberAgreementCheck.isChecked = true
                pay()
            }
        )
    }

    private fun onPaySuccess() {
        paying = false
        backCallback.isEnabled = false
        ToastUtils.show(this, R.string.settings_member_pay_success)
        lifecycleScope.launch {
            // 支付回调可能比客户端结果稍晚，最多重试两次拉取最新会员时间。
            delay(1500)
            var info = MemberRepository.refresh(this@MemberPurchaseActivity)
            if (info == null) {
                delay(2000)
                info = MemberRepository.refresh(this@MemberPurchaseActivity)
            }
            if (isFinishing || isDestroyed) return@launch
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun onPayFailed(messageRes: Int) {
        paying = false
        backCallback.isEnabled = false
        binding.memberPayButton.isEnabled = true
        updatePayButton()
        ToastUtils.show(this, messageRes)
    }

    /**
     * 竖屏时把“会员权益 / 套餐支付”从左右分栏改为上下排列，避免两栏在窄屏下
     * 被压得过窄；横屏恢复原来的 4:3 左右分栏。
     */
    private fun applyOrientationLayout() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        val content = binding.memberPurchaseContent
        content.orientation =
            if (portrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        val contentPadding = dp(if (portrait) 16 else 24)
        content.setPadding(contentPadding, contentPadding, contentPadding, contentPadding)

        val benefits = binding.memberBenefitsScroll
        val pay = binding.memberPayScroll
        val benefitsParams = benefits.layoutParams as LinearLayout.LayoutParams
        val payParams = pay.layoutParams as LinearLayout.LayoutParams
        if (portrait) {
            benefitsParams.width = LinearLayout.LayoutParams.MATCH_PARENT
            benefitsParams.height = 0
            benefitsParams.weight = 1f
            payParams.width = LinearLayout.LayoutParams.MATCH_PARENT
            payParams.height = 0
            payParams.weight = 1f
            benefits.setPadding(0, 0, 0, dp(16))
        } else {
            benefitsParams.width = 0
            benefitsParams.height = LinearLayout.LayoutParams.MATCH_PARENT
            benefitsParams.weight = 4f
            payParams.width = 0
            payParams.height = LinearLayout.LayoutParams.MATCH_PARENT
            payParams.weight = 3f
            benefits.setPadding(0, 0, dp(24), 0)
        }
        benefits.layoutParams = benefitsParams
        pay.layoutParams = payParams
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationLayout()
    }

    override fun onDestroy() {
        super.onDestroy()
        WeChatAuthManager.clearPayListener()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_IS_MEMBER = "extra_is_member"
        private const val PAY_TYPE_ALIPAY = 0
        private const val PAY_TYPE_WECHAT = 1

        fun start(context: Context, isMember: Boolean) {
            context.startActivity(
                Intent(context, MemberPurchaseActivity::class.java)
                    .putExtra(EXTRA_IS_MEMBER, isMember)
            )
        }
    }
}
