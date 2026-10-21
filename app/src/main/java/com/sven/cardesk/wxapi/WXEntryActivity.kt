package com.sven.cardesk.wxapi

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.sven.cardesk.R
import com.sven.cardesk.account.WeChatAuthManager
import com.tencent.mm.opensdk.constants.ConstantsAPI
import com.tencent.mm.opensdk.modelbase.BaseReq
import com.tencent.mm.opensdk.modelbase.BaseResp
import com.tencent.mm.opensdk.modelmsg.SendAuth
import com.tencent.mm.opensdk.openapi.IWXAPIEventHandler

class WXEntryActivity : AppCompatActivity(), IWXAPIEventHandler {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WeChatAuthManager.api.handleIntent(intent, this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        WeChatAuthManager.api.handleIntent(intent, this)
    }

    override fun onReq(req: BaseReq) = Unit

    override fun onResp(resp: BaseResp) {
        if (resp.type == ConstantsAPI.COMMAND_SENDAUTH) {
            when (resp.errCode) {
                BaseResp.ErrCode.ERR_OK -> {
                    val code = (resp as? SendAuth.Resp)?.code
                    WeChatAuthManager.deliverCode(code)
                }

                BaseResp.ErrCode.ERR_USER_CANCEL -> {
                    Toast.makeText(this, R.string.login_wechat_cancel, Toast.LENGTH_SHORT).show()
                    WeChatAuthManager.deliverCode(null)
                }

                else -> {
                    Toast.makeText(this, R.string.login_failed, Toast.LENGTH_SHORT).show()
                    WeChatAuthManager.deliverCode(null)
                }
            }
        }
        finish()
    }
}
