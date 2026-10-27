package com.sven.cardesk.orderassistant

import com.sven.cardesk.order.RemoteRobotOrderHelper

/**
 * Bridges the desktop order-assistant settings to the copied CarPhoneExtention helpers.
 *
 * `RemoteRobotOrderHelper` only runs while it is flagged open, and `OpenGLRunner` reads that flag
 * when it is attached to a window.
 */
object RobotOrderBridge {

    fun syncSettings(enabled: Boolean, disabledPackages: Set<String>) {
        RemoteRobotOrderHelper.getInstance().dealWithCommonSettingFromCar(
            enabled,
            disabledPackages.joinToString(",")
        )
    }
}