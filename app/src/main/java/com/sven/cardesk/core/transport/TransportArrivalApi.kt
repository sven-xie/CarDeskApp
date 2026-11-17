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
    val type: String
) : BaseBean()

data class TransportArrivalEnvelope(
    val code: Int?,
    val msg: String?,
    val data: TransportArrivalData?
) : BaseBean()

data class TransportArrivalData(
    val city: String? = null,
    val type: String? = null,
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
    val status: String? = null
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
