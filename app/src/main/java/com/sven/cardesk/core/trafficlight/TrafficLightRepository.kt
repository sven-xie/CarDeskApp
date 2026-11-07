package com.sven.cardesk.core.trafficlight

import com.sven.cardesk.account.AuthExpiredHandler
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.member.MemberApi
import com.sven.cardesk.member.MemberConfig
import com.sven.cardesk.member.MemberRepository
import com.sven.cardesk.member.TrafficActiveData
import com.sven.cardesk.member.TrafficActiveRequest

/**
 * 红绿灯领航服务配置与激活。
 *
 * 配置来自 cardesk/car/getConfigByKey 返回的 trafficLight 授权 key；
 * 激活复用 cardesk/car/activeTraffic，返回服务端分配的 deviceId。
 */
object TrafficLightRepository {

    suspend fun loadConfig(): MemberConfig? = MemberRepository.loadConfig()

    suspend fun activate(deviceUUID: String): TrafficActiveData? {
        if (deviceUUID.isBlank()) return null
        val envelope = runCatching {
            MemberApi.create().activeTraffic(TrafficActiveRequest(deviceUUID))
        }.onFailure {
            AppLog.w("TrafficLightRepository 激活红绿灯服务失败：${it.message}")
        }.getOrNull()
        if (AuthExpiredHandler.handle(envelope?.code, envelope?.msg)) {
            return null
        }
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
