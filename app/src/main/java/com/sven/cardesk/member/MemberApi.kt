package com.sven.cardesk.member

import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST

data class MemberCheckRequest(
    val id: Int = 0,
    val deviceNo: String = "",
    val userName: String,
    val phoneId: String,
    val bindStatus: Int = 0,
    val castStatus: Int = 0
) : BaseBean()

data class MemberCheckEnvelope(
    val code: Int?,
    val msg: String?,
    val data: MemberInfo?
) : BaseBean()

/**
 * 服务端 CarMemberInfoVo。
 * memberTime / currentTime 均为毫秒时间戳。
 */
data class MemberInfo(
    val memberTime: Long = 0,
    val payMemberTime: Long = 0,
    val currentTime: Long = 0,
    val bandTime: Long = 0,
    val bandPhoneId: String? = null,
    val payStatus: Int = 0,
    val partnerStatus: Int = 0,
    val bindStatus: Int = 0,
    val agentPhoneNumber: String? = null,
    val agentPrices: List<MemberPrice>? = null
) : BaseBean()

data class MemberConfigEnvelope(
    val code: Int?,
    val msg: String?,
    val data: String?
) : BaseBean()

/**
 * car/getConfigByKey 返回的 data 是一段 JSON 字符串，需要二次解析。
 */
data class MemberConfig(
    val prices: List<MemberPrice>? = null,
    val agentStatus: Int = 0,
    /** 红绿灯领航原生 SDK 的授权 key；为空表示服务端未开通该功能。 */
    val trafficLight: String? = null
) : BaseBean()

data class MemberPrice(
    val id: String? = null,
    val useTime: String? = null,
    val price: String? = null,
    val oldPrice: String? = null
) : BaseBean()

data class MemberOrderRequest(
    val body: String,
    val userName: String,
    val priceId: String,
    val type: Int,
    val agentStatus: Int
) : BaseBean()

data class MemberOrderEnvelope(
    val code: Int?,
    val msg: String?,
    val data: MemberOrderData?
) : BaseBean()

/**
 * 支付宝订单返回 orderId（支付串）；微信订单返回预支付参数。
 */
data class MemberOrderData(
    val orderId: String? = null,
    val sign: String? = null,
    val prepayId: String? = null,
    val partnerId: String? = null,
    val appId: String? = null,
    val packageValue: String? = null,
    val timeStamp: String? = null,
    val nonceStr: String? = null
) : BaseBean()

/** /car/getConfigByKey 请求体。 */
data class ConfigRequest(
    val configKey: String = "car_common_config"
) : BaseBean()

/** /car/logout 请求体。 */
data class LogoutRequest(
    val userName: String
) : BaseBean()

data class LogoutEnvelope(
    val code: Int?,
    val msg: String?
) : BaseBean()

data class TrafficActiveRequest(
    val deviceUUID: String
) : BaseBean()

data class TrafficActiveEnvelope(
    val code: Int?,
    val msg: String?,
    val data: TrafficActiveData?
) : BaseBean()

/**
 * 服务端 MyTrafficLightVo。
 * deviceId 是服务端 car_user_info 的自增 ID，原生 SDK 初始化时使用。
 */
data class TrafficActiveData(
    val sn: String? = null,
    val deviceId: Long = 0L,
    val expireTime: Long = 0L,
    val activeTime: Long = 0L,
    val activeExpireTime: Long = 0L,
    val status: Int = 0
) : BaseBean()

interface MemberApi {

    @POST("cardesk/car/getMemberInfo")
    suspend fun checkMember(
        @Header("token") token: String,
        @Body request: MemberCheckRequest
    ): MemberCheckEnvelope

    @POST("cardesk/car/getConfigByKey")
    suspend fun getConfig(@Body request: ConfigRequest): MemberConfigEnvelope

    @POST("cardesk/mycar/alipay/createOrder")
    suspend fun createOrder(
        @Header("token") token: String,
        @Body request: MemberOrderRequest
    ): MemberOrderEnvelope

    @POST("cardesk/car/activeTraffic")
    suspend fun activeTraffic(
        @Header("token") token: String?,
        @Body request: TrafficActiveRequest
    ): TrafficActiveEnvelope

    @POST("cardesk/car/logout")
    suspend fun logout(
        @Header("token") token: String,
        @Body request: LogoutRequest
    ): LogoutEnvelope

    @POST("cardesk/car/deleteAccount")
    suspend fun deleteAccount(
        @Header("token") token: String,
        @Body request: LogoutRequest
    ): LogoutEnvelope

    companion object {
        fun create(): MemberApi = Retrofit.Builder()
            .baseUrl(AppConfig.LOGIN_BASE_URL)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MemberApi::class.java)
    }
}
