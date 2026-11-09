package com.sven.cardesk.network

import com.google.gson.Gson
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * 业务接口统一 Retrofit 客户端。
 *
 * 所有需要登录态的车机业务接口都应通过这里创建 Retrofit，
 * 以便 [TokenInvalidInterceptor] 集中处理 code=1001 登录失效。
 */
object ApiClient {

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(TokenInvalidInterceptor())
            .build()
    }

    /** 默认读超时（秒）。普通业务接口沿用 OkHttp 默认值语义。 */
    private const val DEFAULT_READ_TIMEOUT_SECONDS = 10L

    /**
     * @param readTimeoutSeconds 读超时；AI 对话等耗时接口可单独放宽。
     */
    fun retrofit(
        baseUrl: String,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_SECONDS
    ): Retrofit {
        val client = if (readTimeoutSeconds <= DEFAULT_READ_TIMEOUT_SECONDS) {
            okHttpClient
        } else {
            okHttpClient.newBuilder()
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                .build()
        }
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create(Gson()))
            .build()
    }
}
