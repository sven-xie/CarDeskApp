package com.sven.cardesk.data

data class OrderAssistantNewOrderWarnEvent(val status: Int) : BaseBean()

/** 登录态变化（登录成功 / 登录失效被清理）。 */
data class LoginStateChangedEvent(val loggedIn: Boolean) : BaseBean()

/**
 * 窗口中的第三方应用进程被系统回收 / 强制休眠。
 * 由 MySuperServer 通过 IMyAppService.sendMsg 通知，APP 在对应窗口展示恢复入口。
 */
data class WindowAppSleepEvent(
    val packageName: String,
    val displayId: Int
) : BaseBean()