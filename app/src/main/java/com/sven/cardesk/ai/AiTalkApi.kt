package com.sven.cardesk.ai

import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.network.ApiClient
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST

/** /car/getAiTalk 请求体。 */
data class AiTalkRequest(
    val text: String,
    val userId: String,
    val sessionId: String? = null,
    val city: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null
) : BaseBean()

data class AiTalkEnvelope(
    val code: Int?,
    val msg: String?,
    val data: AiTalkData?
) : BaseBean()

/** 服务端 AiTalkVo。 */
data class AiTalkData(
    val reply: String? = null,
    val sessionId: String? = null
) : BaseBean()

interface AiTalkApi {

    @POST("cardesk/car/getAiTalk")
    suspend fun getAiTalk(
        @Header("token") token: String,
        @Body request: AiTalkRequest
    ): AiTalkEnvelope

    companion object {
        /** 大模型推理耗时可能超过普通接口，读超时放宽到 30 秒。 */
        private const val READ_TIMEOUT_SECONDS = 30L

        fun create(): AiTalkApi = ApiClient.retrofit(
            baseUrl = AppConfig.LOGIN_BASE_URL,
            readTimeoutSeconds = READ_TIMEOUT_SECONDS
        ).create(AiTalkApi::class.java)
    }
}
