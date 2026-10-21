package com.sven.cardesk.account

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
        if (!api.isWXAppInstalled) return false
        val request = SendAuth.Req().apply {
            scope = AppConfig.WECHAT_SCOPE
            state = "mycardesk_wechat_login"
        }
        return api.sendReq(request)
    }

    fun deliverCode(code: String?) {
        listener?.invoke(code)
    }

    fun clearListener() {
        listener = null
    }
}
