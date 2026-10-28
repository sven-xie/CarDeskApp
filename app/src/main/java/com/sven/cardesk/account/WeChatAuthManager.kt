package com.sven.cardesk.account

import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.utils.Utils
import com.tencent.mm.opensdk.modelmsg.SendAuth
import com.tencent.mm.opensdk.openapi.IWXAPI
import com.tencent.mm.opensdk.openapi.WXAPIFactory

object WeChatAuthManager {

    val api: IWXAPI by lazy {
        WXAPIFactory.createWXAPI(Utils.getContext(), AppConfig.WECHAT_APP_ID, false).apply {
            registerApp(AppConfig.WECHAT_APP_ID)
        }
    }

    var listener: ((String?) -> Unit)? = null

    fun sendAuth(): Boolean {
        if (!api.isWXAppInstalled) {
            AppLog.w("WeChatAuthManager 未安装微信客户端，无法发起授权")
            return false
        }
        val request = SendAuth.Req().apply {
            scope = AppConfig.WECHAT_SCOPE
            state = "mycardesk_wechat_login"
        }
        val sent = api.sendReq(request)
        if (sent) {
            AppLog.i("WeChatAuthManager 已发起微信授权请求")
        } else {
            AppLog.w("WeChatAuthManager 微信授权请求发送失败")
        }
        return sent
    }

    fun deliverCode(code: String?) {
        if (code.isNullOrBlank()) {
            AppLog.w("WeChatAuthManager 微信授权回调未携带授权码")
        } else {
            AppLog.i("WeChatAuthManager 收到微信授权回调")
        }
        listener?.invoke(code)
    }

    fun clearListener() {
        AppLog.i("WeChatAuthManager 清除授权回调监听")
        listener = null
    }
}
