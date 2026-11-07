package com.sven.cardesk.account

import com.google.gson.annotations.SerializedName
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.network.ApiClient
import retrofit2.http.Body
import retrofit2.http.POST

data class TicketRequest(
    val appId: String
) : BaseBean()

data class TicketEnvelope(
    val code: Int?,
    val msg: String?,
    val data: TicketData?
) : BaseBean()

data class TicketData(
    val ticketStr: String?,
    val nonceStr: String?,
    val timestamp: Long?
) : BaseBean()

data class LoginRequest(
    val code: String,
    val appId: String,
    val phoneId: String
) : BaseBean()

data class LoginEnvelope(
    val code: Int?,
    val msg: String?,
    val data: LoginData?
) : BaseBean()

data class LoginData(
    val token: String?,
    val unionId: String?,
    val openId: String?,
    val nickname: String?,
    val headimgurl: String?,
    @SerializedName("userUid") val userUid: Long?
) : BaseBean()

interface LoginApi {

    @POST("cardesk/car/getWxTicketInfo")
    suspend fun getTicket(@Body request: TicketRequest): TicketEnvelope

    @POST("cardesk/car/login")
    suspend fun login(@Body request: LoginRequest): LoginEnvelope

    companion object {
        fun create(): LoginApi = ApiClient.retrofit(AppConfig.LOGIN_BASE_URL)
            .create(LoginApi::class.java)
    }
}
