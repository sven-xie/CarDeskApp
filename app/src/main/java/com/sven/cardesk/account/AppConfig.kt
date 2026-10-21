package com.sven.cardesk.account

object AppConfig {
    /**
     * 微信开放平台 AppID。
     * 扫码登录使用网站应用 AppID；微信客户端登录还需要在开放平台把
     * com.sven.cardesk 与平台签名登记为对应移动应用。
     */
    const val WECHAT_APP_ID = "wx16bfa9a29ac8fa00"
    const val WECHAT_SCOPE = "snsapi_userinfo"
    const val LOGIN_BASE_URL = "https://www.imycar.cn/"
}
