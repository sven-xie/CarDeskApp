package com.sven.cardesk.ui.main

import com.sven.cardesk.data.BaseBean

/** 顶部标题栏 WiFi / 蓝牙 / 通讯信号状态。 */
data class ConnectivityStatus(
    val wifiAvailable: Boolean = false,
    val wifiConnected: Boolean = false,
    val wifiLevel: Int = 0,
    val bluetoothAvailable: Boolean = false,
    val bluetoothConnected: Boolean = false,
    val cellularAvailable: Boolean = false,
    val cellularActive: Boolean = false,
    val cellularLevel: Int = 0
) : BaseBean()

/** 顶部标题栏 GPS 信号状态。 */
data class GpsStatus(
    val level: Int = 0,
    val normal: Boolean = false
) : BaseBean()

/** 顶部标题栏性能仪表数据。 */
data class PerformanceStatus(
    val cpuPercent: Int? = null,
    val memoryPercent: Int? = null,
    val temperatureC: Int? = null
) : BaseBean()

/** 顶部标题栏电量状态。 */
data class BatteryStatus(
    val level: Int = 0,
    val charging: Boolean = false
) : BaseBean()
