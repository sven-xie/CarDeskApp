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

/**
 * 窗口虚拟屏的最上层 Activity 发生变化。
 *
 * 由 MySuperServer 中的 UserProcessLifeChecker 在 onForegroundActivitiesChanged
 * 后查询任务栈并 push 过来，用于点击“打乘客电话”后确认是否真的跳到了拨号 /
 * 通话页面，不再依赖固定延迟轮询。
 */
data class WindowTopActivityEvent(
    val packageName: String,
    val displayId: Int,
    val topActivity: String?
) : BaseBean()