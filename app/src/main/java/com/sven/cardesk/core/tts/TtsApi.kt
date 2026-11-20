package com.sven.cardesk.core.tts

import com.sven.cardesk.account.AppConfig
import com.sven.cardesk.data.BaseBean
import com.sven.cardesk.network.ApiClient
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST

/** Qwen3-TTS-Flash 语音合成请求，服务端负责调用 Qwen 并返回音频 URL。 */
data class TtsRequest(
    val text: String,
    val voice: String? = null
) : BaseBean()

data class TtsEnvelope(
    val code: Int?,
    val msg: String?,
    val data: TtsData?
) : BaseBean()

data class TtsData(
    /** Qwen 返回的音频 URL，24 小时内有效。 */
    val url: String? = null,
    val expiresAt: Long = 0L,
    val characters: Int = 0,
    val voice: String? = null
) : BaseBean()

interface TtsApi {

    @POST("cardesk/car/getTts")
    suspend fun getTts(
        @Header("token") token: String,
        @Body request: TtsRequest
    ): TtsEnvelope

    companion object {
        private const val READ_TIMEOUT_SECONDS = 20L

        fun create(): TtsApi = ApiClient.retrofit(
            baseUrl = AppConfig.LOGIN_BASE_URL,
            readTimeoutSeconds = READ_TIMEOUT_SECONDS
        ).create(TtsApi::class.java)
    }
}
