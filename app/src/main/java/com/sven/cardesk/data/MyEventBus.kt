package com.sven.cardesk.data

data class OrderAssistantNewOrderWarnEvent(val status: Int) : BaseBean()

/** 登录态变化（登录成功 / 登录失效被清理）。 */
data class LoginStateChangedEvent(val loggedIn: Boolean) : BaseBean()