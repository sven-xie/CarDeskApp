package com.sven.cardesk.wxapi

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.account.WeChatAuthManager
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.utils.ToastUtils
import com.tencent.mm.opensdk.constants.ConstantsAPI
import com.tencent.mm.opensdk.modelbase.BaseReq
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelmsg.SendAuth
import com.tencent.mm.opensdk.openapi.IWXAPIEventHandler

class WXEntryActivity : AppCompatActivity(), IWXAPIEventHandler {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WeChatAuthManager.handleIntent(intent, this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        WeChatAuthManager.handleIntent(intent, this)
    }

    override fun onReq(req: BaseReq) = Unit

    override fun onResp(resp: BaseResp) {
        AppLog.logI("WXEntryActivity 收到微信回调：type=${resp.type} errCode=${resp.errCode}")
        if (resp.type == ConstantsAPI.COMMAND_PAY_BY_WX) {
            WeChatAuthManager.deliverPayResult(resp.errCode)
            finish()
            return
        }
        if (resp.type == ConstantsAPI.COMMAND_SENDAUTH) {
            when (resp.errCode) {
                BaseResp.ErrCode.ERR_OK -> {
                    AppLog.logI("WXEntryActivity 微信授权成功")
                    val code = (resp as? SendAuth.Resp)?.code
                    WeChatAuthManager.deliverCode(code)
                }

                BaseResp.ErrCode.ERR_USER_CANCEL -> {
                    AppLog.logI("WXEntryActivity 用户取消微信授权")
                    ToastUtils.show(this, R.string.login_wechat_cancel)
                    WeChatAuthManager.deliverCode(null)
                }

                else -> {
                    AppLog.logW("WXEntryActivity 微信授权失败：errCode=${resp.errCode}")
                    ToastUtils.show(this, R.string.login_failed)
                    WeChatAuthManager.deliverCode(null)
                }
            }
        }
        finish()
    }
}
