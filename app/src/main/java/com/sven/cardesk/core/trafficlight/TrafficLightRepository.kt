package com.sven.cardesk.core.trafficlight

import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.member.MemberApi
import com.sven.cardesk.member.MemberConfig
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.member.TrafficActiveData
import com.sven.cardesk.member.TrafficActiveRequest

/**
 * 红绿灯领航服务配置与激活。
 *
 * 配置优先读取 `my_car_config.trafficLight`；该字段为空时回退读取历史
 * `car_common_config`，避免切换配置 key 后老设备 / 新装设备丢失授权 key。
 */
object TrafficLightRepository {

    private const val LEGACY_CONFIG_KEY = "car_common_config"

//    suspend fun loadConfig(): MemberConfig? {
//        val config = MemberRepository.loadConfig()
//        if (!config?.trafficLight.isNullOrBlank()) {
//            return config
//        }
//        val legacyKey = runCatching {
//            MemberRepository.loadConfigByKey(LEGACY_CONFIG_KEY)?.trafficLight
//        }.getOrNull()?.trim().orEmpty()
//        if (legacyKey.isEmpty()) {
//            return config
//        }
//        AppLog.i("TrafficLightRepository 使用 car_common_config 中的红绿灯 key")
//        return config?.copy(trafficLight = legacyKey)
//            ?: MemberConfig(trafficLight = legacyKey)
//    }

    suspend fun activate(deviceUUID: String): TrafficActiveData? {
        if (deviceUUID.isBlank()) return null
        val envelope = runCatching {
            MemberApi.create().activeTraffic(TrafficActiveRequest(deviceUUID))
        }.onFailure {
            AppLog.w("TrafficLightRepository 激活红绿灯服务失败：${it.message}")
        }.getOrNull()
        val data = envelope?.takeIf { it.code == 200 }?.data
        if (data == null) {
            AppLog.w(
                "TrafficLightRepository 激活红绿灯服务无效：" +
                        "code=${envelope?.code} msg=${envelope?.msg}"
            )
        } else {
            AppLog.i(
                "TrafficLightRepository 红绿灯服务激活成功：" +
                        "deviceId=${data.deviceId} expireTime=${data.expireTime}"
            )
        }
        return data
    }
}
