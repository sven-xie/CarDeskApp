package com.sven.cardesk.account

import android.content.Context
import android.content.Intent
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.core.privacy.PrivacyConsent
import com.sven.cardesk.utils.Utils
import com.tencent.mm.opensdk.modelmsg.SendAuth
import com.tencent.mm.opensdk.openapi.IWXAPI
import com.tencent.mm.opensdk.openapi.IWXAPIEventHandler
import com.tencent.mm.opensdk.openapi.WXAPIFactory

object WeChatAuthManager {

    @Volatile
    private var wxApi: IWXAPI? = null

    /**
     * 初始化微信 SDK。
     * 全局准则：必须在隐私协议同意后调用；未同意时直接跳过。
     */
    fun init(context: Context) {
        if (wxApi != null) return
        val appContext = context.applicationContext
        if (!PrivacyConsent.canInitialize(appContext, "WeChatAuthManager")) return
        runCatching {
            wxApi = WXAPIFactory.createWXAPI(appContext, AppConfig.WECHAT_APP_ID, false).apply {
                registerApp(AppConfig.WECHAT_APP_ID)
            }
            AppLog.logI("WeChatAuthManager 初始化完成")
        }.onFailure {
            AppLog.logW("WeChatAuthManager 初始化失败：${it.message}")
        }
    }

    private fun requireApi(): IWXAPI? {
        if (wxApi == null) {
            // 兜底：正常情况下 AppInitializer 已经初始化；这里再检查一次隐私状态。
            init(Utils.getContext())
        }
        return wxApi
    }

    var listener: ((String?) -> Unit)? = null

    @Volatile
    private var payListener: ((Int) -> Unit)? = null

    /** 把微信回调 Intent 交给 SDK 处理。 */
    fun handleIntent(intent: Intent?, handler: IWXAPIEventHandler) {
        val api = requireApi() ?: return
        if (intent == null) return
        api.handleIntent(intent, handler)
    }

    fun sendAuth(): Boolean {
        val api = requireApi()
        if (api == null) {
            AppLog.logW("WeChatAuthManager 微信 SDK 未初始化")
            return false
        }
        if (!api.isWXAppInstalled) {
            AppLog.logW("WeChatAuthManager 未安装微信客户端，无法发起授权")
            return false
        }
        val request = SendAuth.Req().apply {
            scope = AppConfig.WECHAT_SCOPE
            state = "mycardesk_wechat_login"
        }
        val sent = api.sendReq(request)
        if (sent) {
            AppLog.logI("WeChatAuthManager 已发起微信授权请求")
        } else {
            AppLog.logW("WeChatAuthManager 微信授权请求发送失败")
        }
        return sent
    }

    fun deliverCode(code: String?) {
        if (code.isNullOrBlank()) {
            AppLog.logW("WeChatAuthManager 微信授权回调未携带授权码")
        } else {
            AppLog.logI("WeChatAuthManager 收到微信授权回调")
        }
        listener?.invoke(code)
    }

    fun clearListener() {
        AppLog.logI("WeChatAuthManager 清除授权回调监听")
        listener = null
    }

    /** 发起微信支付请求，支付结果（BaseResp.errCode）通过 [deliverPayResult] 回调。 */
    fun sendPay(request: com.tencent.mm.opensdk.modelpay.PayReq, listener: (Int) -> Unit): Boolean {
        val api = requireApi()
        if (api == null) {
            AppLog.logW("WeChatAuthManager 微信 SDK 未初始化，无法发起支付")
            return false
        }
        if (!api.isWXAppInstalled) {
            AppLog.logW("WeChatAuthManager 未安装微信客户端，无法发起支付")
            return false
        }
        payListener = listener
        val sent = api.sendReq(request)
        if (sent) {
            AppLog.logI("WeChatAuthManager 已发起微信支付请求")
        } else {
            AppLog.logW("WeChatAuthManager 微信支付请求发送失败")
            payListener = null
        }
        return sent
    }

    fun deliverPayResult(errCode: Int) {
        AppLog.logI("WeChatAuthManager 微信支付回调：errCode=$errCode")
        val callback = payListener
        payListener = null
        callback?.invoke(errCode)
    }

    fun clearPayListener() {
        payListener = null
    }
}
