package com.sven.cardesk.core.transport

import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.network.ApiClient
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST

/** 航班 / 列车到站查询请求。type：flight / train。 */
data class TransportArrivalRequest(
    val city: String,
    val type: String,
    /** 指定机场 / 车站，例如“浦东机场”“厦门北站”；为空时用当前城市默认地点。 */
    val place: String? = null
) : BaseBean()

data class TransportArrivalEnvelope(
    val code: Int?,
    val msg: String?,
    val data: TransportArrivalData?
) : BaseBean()

data class TransportArrivalData(
    val city: String? = null,
    val type: String? = null,
    /** airlabs / opensky / 12306。 */
    val source: String? = null,
    /** arrivals：机场到达大屏。 */
    val boardType: String? = null,
    /** 实际查询的机场 / 车站展示名，例如 上海浦东、厦门北站。 */
    val placeName: String? = null,
    /** 实际查询的地点编码：航班 IATA，列车 12306 站名。 */
    val placeCode: String? = null,
    /** 机场三字码，例如 PVG。 */
    val airportCode: String? = null,
    /** 机场中文名，例如 上海浦东。 */
    val airportName: String? = null,
    val updatedAt: Long = 0L,
    val items: List<TransportArrivalItem>? = null
) : BaseBean()

data class TransportArrivalItem(
    /** 航班号 / 车次。 */
    val title: String? = null,
    /** 航线 / 车站、始发地等副标题。 */
    val subtitle: String? = null,
    /** 预计 / 实际到站时间。 */
    val arrivalTime: String? = null,
    /** 准点、延误、取消等状态。 */
    val status: String? = null,
    /** 大屏第二行明细：计划时间 · 航站楼 · 到达口 · 行李转盘。 */
    val detail: String? = null,
    /** 原始状态：scheduled / active / landed / cancelled。 */
    val statusCode: String? = null,
    val airline: String? = null,
    val airlineCode: String? = null,
    val origin: String? = null,
    val originCode: String? = null,
    val destination: String? = null,
    val destinationCode: String? = null,
    /** 计划到达 HH:mm。 */
    val scheduledTime: String? = null,
    /** 预计到达 HH:mm。 */
    val estimatedTime: String? = null,
    /** 实际到达 HH:mm。 */
    val actualTime: String? = null,
    val terminal: String? = null,
    val gate: String? = null,
    /** 行李转盘。 */
    val baggage: String? = null,
    val delayedMinutes: Int? = null
) : BaseBean()

interface TransportArrivalApi {

    @POST("cardesk/car/getTransportArrival")
    suspend fun getTransportArrival(
        @Header("token") token: String,
        @Body request: TransportArrivalRequest
    ): TransportArrivalEnvelope

    companion object {
        private const val READ_TIMEOUT_SECONDS = 15L

        fun create(): TransportArrivalApi = ApiClient.retrofit(
            baseUrl = AppConfig.LOGIN_BASE_URL,
            readTimeoutSeconds = READ_TIMEOUT_SECONDS
        ).create(TransportArrivalApi::class.java)
    }
}
