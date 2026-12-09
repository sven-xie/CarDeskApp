package com.sven.cardesk.member

import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.network.ApiClient
import com.sven.cardesk.order.MyRobotOrderRuleBean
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
    /**
     * 是否展示购买会员入口：
     * 0（默认）- 不显示，非会员使用语音助手时按每日次数限制；
     * 1 - 显示，语音助手为会员专属功能。
     */
    val showPayStatus: Int = 0,
    /** APP 更新配置（与会员价格同属 my_car_config）。 */
    val update: UpdateConfigInfo? = null,
    val robotOrderRules: List<MyRobotOrderRuleBean>? = null,
    val driverApps: List<String>? = null,
) : BaseBean()

/**
 * 服务端 my_car_config 中的 update 节点。
 *
 * forceVersionCode：当前版本小于该值时强制更新（弹窗不可取消）。
 */
data class UpdateConfigInfo(
    val versionCode: Long = 0,
    val downloadUrl: String? = null,
    val changelog: String? = null,
    val forceVersionCode: Long = 0,
    val fileSize: String? = null,
    val bateVersionCode: Long = 0,
    val bateDownloadUrl: String? = null,
    val bateChangelog: String? = null,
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
    val configKey: String = "my_car_config"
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
        fun create(baseUrl: String = AppConfig.LOGIN_BASE_URL): MemberApi =
            ApiClient.retrofit(baseUrl).create(MemberApi::class.java)
    }
}
