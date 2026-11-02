package com.sven.cardesk.member

import android.graphics.Color
import android.text.Html
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alipay.sdk.app.PayTask
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.sven.cardesk.R
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.account.WeChatAuthManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.databinding.DialogMemberPurchaseBinding
import com.sven.cardesk.dialog.AppDialogConfig
import com.sven.cardesk.dialog.AppDialogManager
import com.sven.cardesk.utils.ToastUtils
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelpay.PayReq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 购买会员底部面板。
 * 交互参考 CarPhoneExtention 的 dialog_pay：价格档位 + 支付宝/微信支付 + 协议勾选。
 */
class MemberPurchaseDialog(
    private val activity: FragmentActivity,
    private val isMember: Boolean,
    private val onUpdated: (MemberInfo?) -> Unit
) {

    private val binding =
        DialogMemberPurchaseBinding.inflate(LayoutInflater.from(activity))
    private val dialog = BottomSheetDialog(activity)

    private var selectedPrice: MemberPrice? = null
    private var payType = PAY_TYPE_ALIPAY
    private var agentStatus = 0
    private var paying = false

    fun show() {
        binding.memberPurchaseTitle.setText(
            if (isMember) R.string.settings_member_renew_title
            else R.string.settings_member_purchase_title
        )
        setupPayMethods()
        setupPriceList()
        binding.memberAgreementCheck.isChecked = false
        binding.memberPayButton.setOnClickListener { pay() }

        dialog.setContentView(binding.root)
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<FrameLayout>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            bottomSheet.setBackgroundColor(Color.TRANSPARENT)
            BottomSheetBehavior.from(bottomSheet).apply {
                isFitToContents = false
                state = BottomSheetBehavior.STATE_EXPANDED
                skipCollapsed = true
            }
        }
        dialog.setOnDismissListener {
            WeChatAuthManager.clearPayListener()
        }
        dialog.show()
        loadPrices()
    }

    private fun setupPriceList() {
        binding.memberPriceList.layoutManager =
            LinearLayoutManager(activity, RecyclerView.HORIZONTAL, false)
        binding.memberPriceList.itemAnimator = null
    }

    private fun setupPayMethods() {
        val info = MemberStore.get(activity)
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
        activity.lifecycleScope.launch {
            val config = MemberRepository.loadConfig()
            val info = MemberStore.get(activity)
            // 被推荐用户使用服务端下发的代理价；否则使用普通价格配置。
            val agentPrices = info?.agentPrices
            val useAgentPrices = info?.payStatus == -1 && !agentPrices.isNullOrEmpty()
            val list = if (useAgentPrices) agentPrices else config?.prices
            if (list.isNullOrEmpty()) {
                if (!dialog.isShowing) return@launch
                binding.memberPriceLoading.setText(R.string.settings_member_config_failed)
                binding.memberPriceList.visibility = View.GONE
                binding.memberPayButton.isEnabled = false
                return@launch
            }
            if (!dialog.isShowing) return@launch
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
        binding.memberPayButton.text = activity.getString(
            R.string.settings_member_pay_now,
            price.price.orEmpty()
        )
    }

    private fun pay() {
        if (paying) return
        val price = selectedPrice
        if (price == null) {
            ToastUtils.show(activity, R.string.settings_member_config_failed)
            return
        }
        if (!binding.memberAgreementCheck.isChecked) {
            showAgreementDialog()
            return
        }
        if (LoginStore.token(activity).isNullOrBlank() || LoginStore.userName(activity).isNullOrBlank()) {
            ToastUtils.show(activity, R.string.settings_member_login_required)
            return
        }

        paying = true
        binding.memberPayButton.isEnabled = false
        binding.memberPayButton.setText(R.string.settings_member_paying)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        activity.lifecycleScope.launch {
            val order = MemberRepository.createOrder(activity, price, payType, agentStatus)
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
            AppLog.w("MemberPurchaseDialog 支付宝支付串为空")
            onPayFailed(R.string.settings_member_order_failed)
            return
        }
        activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { PayTask(activity).payV2(orderStr, true) }
                    .onFailure { AppLog.w("MemberPurchaseDialog 支付宝支付异常：${it.message}") }
                    .getOrNull()
            }
            when (result?.get("resultStatus")) {
                "9000" -> onPaySuccess()
                "6001" -> onPayFailed(R.string.settings_member_pay_cancel)
                else -> {
                    AppLog.w("MemberPurchaseDialog 支付宝支付失败：${result?.get("resultStatus")}")
                    onPayFailed(R.string.settings_member_pay_failed)
                }
            }
        }
    }

    private fun payWithWechat(order: MemberOrderData) {
        if (order.prepayId.isNullOrBlank() || order.sign.isNullOrBlank()) {
            AppLog.w("MemberPurchaseDialog 微信支付参数不完整")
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
            activity.runOnUiThread {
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
            activity.getString(R.string.settings_member_agree_message),
            Html.FROM_HTML_MODE_LEGACY
        )
        AppDialogManager.showConfirm(
            activity,
            AppDialogConfig(
                title = activity.getString(R.string.settings_member_agree_title),
                message = message,
                cancelText = activity.getString(R.string.settings_member_agree_cancel),
                confirmText = activity.getString(R.string.settings_member_agree_continue)
            ),
            onConfirm = {
                binding.memberAgreementCheck.isChecked = true
                pay()
            }
        )
    }

    private fun onPaySuccess() {
        paying = false
        ToastUtils.show(activity, R.string.settings_member_pay_success)
        activity.lifecycleScope.launch {
            // 支付回调可能比客户端结果稍晚，最多重试两次拉取最新会员时间。
            delay(1500)
            var info = MemberRepository.refresh(activity)
            if (info == null) {
                delay(2000)
                info = MemberRepository.refresh(activity)
            }
            if (dialog.isShowing) {
                dialog.dismiss()
            }
            onUpdated(info)
        }
    }

    private fun onPayFailed(messageRes: Int) {
        paying = false
        binding.memberPayButton.isEnabled = true
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        updatePayButton()
        ToastUtils.show(activity, messageRes)
    }

    companion object {
        private const val PAY_TYPE_ALIPAY = 0
        private const val PAY_TYPE_WECHAT = 1
    }
}
