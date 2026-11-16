package com.sven.cardesk.core.trafficlight

import com.sven.cardesk.data.BaseBean

/**
 * 单个车流方向的灯态。
 *
 * state：0 未知 / 1 红灯 / 2 绿灯 / 3 黄灯 / 4 黄闪。
 * remainingSeconds：倒计时秒数，-1 表示暂无数据。
 */
data class TrafficLightSignal(
    val state: Int = 0,
    val remainingSeconds: Int = -1
) : BaseBean()

/**
 * 首页顶部标题栏使用的红绿灯领航状态。
 */
data class TrafficLightUiState(
    /** 本次红绿灯领航累计巡航里程，单位 km。 */
    val distanceKm: Double = 0.0,
    /** 距离前方红绿灯的距离，单位米；-1 表示暂无数据。 */
    val distanceMeters: Int = -1,
    val left: TrafficLightSignal = TrafficLightSignal(),
    val straight: TrafficLightSignal = TrafficLightSignal(),
    val right: TrafficLightSignal = TrafficLightSignal(),
    /** 服务是否已经成功初始化并产生有效数据。 */
    val active: Boolean = false
) : BaseBean()

/** 原生 SDK 返回的十字路口红绿灯信息。 */
internal data class TrafficLightBean(
    val status: Int = -1,
    val dist: Int = -1,
    val list: MutableList<TrafficLightItemBean>? = null
)

internal data class TrafficLightItemBean(
    val flowDir: Int = 0,
    val curState: Int = 0,
    val nextState: Int = 0,
    val curEndTime: Int = -1,
    val nextEndTime: Int = -1
)
