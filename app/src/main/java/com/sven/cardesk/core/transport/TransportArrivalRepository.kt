package com.sven.cardesk.core.transport

import android.content.Context
import com.sven.cardesk.account.LoginStore
import com.sven.cardesk.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 航班 / 列车到站信息仓库。
 *
 * 第三方数据接口统一由服务端代理（避免把 AppKey 下发到车机），
 * 客户端只传当前城市和类型。
 */
object TransportArrivalRepository {

    const val TYPE_FLIGHT = "flight"
    const val TYPE_TRAIN = "train"

    suspend fun fetch(
        context: Context,
        city: String,
        type: String,
        place: String? = null
    ): Result<TransportArrivalData> = withContext(Dispatchers.IO) {
        runCatching {
            val token = LoginStore.token(context).orEmpty()
            val envelope = TransportArrivalApi.create().getTransportArrival(
                token = token,
                request = TransportArrivalRequest(
                    city = city,
                    type = type,
                    place = place?.takeIf { it.isNotBlank() }
                )
            )
            if (envelope.code != 200) {
                error(envelope.msg?.takeIf { it.isNotBlank() } ?: "获取到站信息失败")
            }
            val data = envelope.data
                ?: error("获取到站信息失败：服务端未返回数据")
            if (data.items.isNullOrEmpty()) {
                error("暂无${if (type == TYPE_FLIGHT) "航班" else "列车"}到站信息")
            }
            data
        }.onFailure {
            AppLog.logW("TransportArrivalRepository 获取${type}失败：${it.message}")
        }
    }
}
