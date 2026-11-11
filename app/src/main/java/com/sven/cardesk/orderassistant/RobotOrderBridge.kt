package com.sven.cardesk.orderassistant

import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.order.RemoteRobotOrderHelper

/**
 * 把桌面端订单助手设置桥接到复制过来的 CarPhoneExtention 辅助类。
 *
 * `RemoteRobotOrderHelper` 只有在其开启标记被置位时才运行，`OpenGLRunner` 在挂载到窗口时
 * 会读取该标记。
 */
object RobotOrderBridge {

    fun syncSettings(enabled: Boolean, disabledPackages: Set<String>) {
        AppLog.logI("RobotOrderBridge 同步开关设置 enabled=$enabled，禁用包数量=${disabledPackages.size}")
        RemoteRobotOrderHelper.getInstance().dealWithCommonSettingFromCar(
            enabled,
            disabledPackages.joinToString(",")
        )
    }
}